package dev.pairsync.sync.session

import dev.pairsync.core.model.DocumentId
import dev.pairsync.core.model.SessionId
import dev.pairsync.protocol.*
import dev.pairsync.sync.*
import dev.pairsync.transport.TransportConnection
import dev.pairsync.transport.TransportException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class DocumentPhase { OPENING, READY, LOCAL_CHANGES, SENDING, RECOVERING, RECOVERY_REQUIRED, CLOSED }

data class SharedTextView(
    val text: String,
    val phase: DocumentPhase,
    val relayRevision: Int,
    val unconfirmedEdits: Int,
    val origin: ChangeOrigin?,
)

class SharedText internal constructor(
    val id: DocumentId,
    private val sessionId: SessionId,
    private val connection: TransportConnection,
    private val factory: TextDocumentFactory,
    private val scope: CoroutineScope,
    private val limits: SessionSyncLimits,
    private val maintainCheckpoints: Boolean,
) {
    // Network operations serialize with each other. The event reader can still deliver during any request.
    private val operation = Mutex()
    private val monitor = Any()
    private var replica: TextDocument? = null
    private val unsent = ArrayDeque<SyncBytes>()
    private val duringInstall = mutableListOf<SyncPayload>()
    private var bufferedBytes = 0L
    private var bufferOverflow = false
    private var installing = true
    private var sending = false
    private var needsRecovery = false
    private var retryRecoveryOnDelivery = false
    private var recoveryScheduled = false
    private var latestDelivery = 0
    private var closed = false
    private var subscribed = false
    private var revision = 0
    private var acknowledged = 0
    private var checkpointRevision = 0
    private var checkpointScheduled = false
    private val current = MutableStateFlow(SharedTextView("", DocumentPhase.OPENING, 0, 0, null))
    val state = current.asStateFlow()
    val text: String get() = current.value.text

    internal suspend fun open(initial: String?) = operation.withLock {
        if (initial != null) {
            val bytes = withContext(Dispatchers.Default) { factory.create(id, initial).use { it.snapshot() } }
            val reply = connection.request(PublishDocumentSnapshot(sessionId, id, bytes.binary())).message
            check(reply is SyncAcknowledgement && reply.revision == 0) { "Expected document initialization" }
        }
        refresh()
    }

    fun insert(offset: Int, text: String) = replace(offset, offset, text)
    fun delete(start: Int, endExclusive: Int) = replace(start, endExclusive, "")

    /** Capture the exact causal history a separately editable view is about to display. */
    fun forkView(): TextDocument = synchronized(monitor) {
        check(!closed && !installing && !needsRecovery)
        factory.restore(id, checkNotNull(replica).snapshot())
    }

    /** Merge a change authored against a displayed fork even when a remote delivery raced the editor. */
    fun submitViewEdit(change: SyncBytes) = synchronized(monitor) {
        check(!closed && !installing && !needsRecovery) { "Document is unavailable for editing" }
        check(unsent.size < limits.maxUnconfirmedEdits) { "Unconfirmed edit limit" }
        check(checkNotNull(replica).apply(change) == ApplyResult.APPLIED) { "Invalid editor history" }
        unsent.addLast(change)
        notifyView()
    }

    fun replace(start: Int, endExclusive: Int, text: String): Unit = synchronized(monitor) {
        check(!closed && !installing && !needsRecovery) { "Document is unavailable for editing" }
        check(unsent.size < limits.maxUnconfirmedEdits) { "Unconfirmed edit limit" }
        val update = checkNotNull(replica).replace(start, endExclusive, text) ?: return
        unsent.addLast(update)
        notifyView()
    }

    /** Only locally generated transactions enter this outbox. It survives rejection and uncertain delivery. */
    suspend fun flush(): Unit = operation.withLock {
        synchronized(monitor) {
            check(!closed && !needsRecovery && !installing) { "Recover before sending changes" }
            sending = true
            notifyView()
        }
        try {
            while (true) {
                val update = synchronized(monitor) {
                    check(!closed && !needsRecovery)
                    unsent.firstOrNull()
                } ?: break
                val reply = connection.request(SyncPayload(sessionId, id, update.binary())).message
                check(reply is SyncAcknowledgement && reply.revision != null) { "Missing accepted revision" }
                synchronized(monitor) {
                    check(!closed)
                    unsent.removeFirst()
                    acknowledged = maxOf(acknowledged, checkNotNull(reply.revision))
                }
            }
        } catch (error: Exception) {
            synchronized(monitor) { needsRecovery = true }
            throw error
        } finally {
            synchronized(monitor) { sending = false; notifyView() }
        }
    }

    /** Resubscribe at an atomic snapshot boundary and reconcile unconfirmed local transactions by change hash. */
    suspend fun recover(): Unit = operation.withLock { refresh() }

    private suspend fun refresh() {
        synchronized(monitor) {
            check(!closed)
            installing = true
            duringInstall.clear()
            bufferedBytes = 0
            bufferOverflow = false
            // An interrupted subscribe may still have reached the relay.
            subscribed = true
            notifyView()
        }
        var candidate: TextDocument? = null
        try {
            val received = fetch()
            // The temporary document stays owned here even if the caller is cancelled during a dispatcher switch.
            withContext(Dispatchers.Default) { candidate = restore(received) }
            val next = checkNotNull(candidate)
            synchronized(monitor) {
                check(!closed && !bufferOverflow) { "Snapshot installation interrupted or buffer full" }
                var through = checkNotNull(received.baseRevision) + received.updates.size
                for (event in duringInstall) {
                    val sequence = checkNotNull(event.revision)
                    if (sequence <= through) continue
                    check(sequence.toLong() == through.toLong() + 1) { "Gap after snapshot" }
                    next.apply(event.payload.syncBytes())
                    through = sequence
                }
                check(through >= maxOf(revision, acknowledged)) { "Snapshot precedes accepted changes" }
                val retry = unsent.filter { next.apply(it) != ApplyResult.DUPLICATE }
                check(next.view.value.state == ReplicaState.READY) { "Snapshot is missing change dependencies" }
                replica?.close()
                replica = next
                candidate = null
                unsent.clear()
                unsent.addAll(retry)
                revision = through
                checkpointRevision = checkNotNull(received.baseRevision)
                acknowledged = through
                needsRecovery = false
                retryRecoveryOnDelivery = false
                // Go live under the same lock that drains the last buffered event.
                finishInstall()
                scheduleCheckpointIfDue()
            }
        } catch (error: Exception) {
            synchronized(monitor) {
                needsRecovery = true
                finishInstall()
            }
            throw error
        } finally {
            candidate?.close()
        }
    }

    private fun finishInstall() {
        installing = false
        duringInstall.clear()
        bufferedBytes = 0
        notifyView()
    }

    /** Publish a checkpoint of exactly the acknowledged relay history. A racing edit makes this return false. */
    suspend fun checkpoint(): Boolean = operation.withLock {
        synchronized(monitor) { check(!closed) }
        val received = fetch()
        val through = checkNotNull(received.baseRevision) + received.updates.size
        val snapshot = withContext(Dispatchers.Default) { restore(received).use { it.snapshot() } }
        try {
            val ack = connection.request(PublishDocumentSnapshot(sessionId, id, snapshot.binary(), through)).message
            check(ack is SyncAcknowledgement && ack.revision == through) { "Invalid checkpoint acknowledgement" }
            synchronized(monitor) { checkpointRevision = through }
            true
        } catch (error: TransportException) {
            if (error.protocolCode != ProtocolErrorCode.REVISION_CONFLICT) throw error
            false
        }
    }

    private suspend fun fetch(): DocumentSnapshot {
        val snapshot = connection.request(DocumentSubscribe(sessionId, id)).message
        check(snapshot is DocumentSnapshot && snapshot.baseRevision != null) { "Expected a revisioned snapshot" }
        return snapshot
    }

    private fun restore(received: DocumentSnapshot): TextDocument {
        val document = factory.restore(id, received.payload.syncBytes())
        try {
            for (update in received.updates) document.apply(update.syncBytes())
            return document
        } catch (error: Throwable) {
            document.close()
            throw error
        }
    }

    internal fun receive(event: SyncPayload): Unit = synchronized(monitor) {
        if (closed) return
        latestDelivery = maxOf(latestDelivery, event.revision ?: 0)
        if (installing) {
            if (bufferOverflow) return
            if (duringInstall.size >= limits.maxBufferedUpdates ||
                bufferedBytes + event.payload.byteSize > limits.maxBufferedBytes
            ) {
                bufferOverflow = true
            } else {
                duringInstall.add(event)
                bufferedBytes += event.payload.byteSize
            }
            return
        }
        if (needsRecovery) {
            scheduleRecoveryIfNeeded()
            return
        }
        val sequence = event.revision
        if (sequence != null && sequence <= revision) return
        try {
            check(sequence != null && sequence.toLong() == revision.toLong() + 1)
            val result = checkNotNull(replica).apply(event.payload.syncBytes())
            check(result != ApplyResult.WAITING_FOR_DEPENDENCIES)
            revision = sequence
        } catch (_: RuntimeException) {
            needsRecovery = true
            retryRecoveryOnDelivery = true
            notifyView()
            scheduleRecoveryIfNeeded()
            return
        }
        notifyView()
        scheduleCheckpointIfDue()
    }

    private fun scheduleRecoveryIfNeeded() {
        if (closed || recoveryScheduled || !needsRecovery || !retryRecoveryOnDelivery) return
        recoveryScheduled = true
        val scheduledAt = latestDelivery
        scope.launch {
            try {
                operation.withLock {
                    if (synchronized(monitor) { needsRecovery && !closed }) refresh()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Stay in RECOVERY_REQUIRED until a new delivery or an explicit retry.
            } finally {
                synchronized(monitor) {
                    recoveryScheduled = false
                    if (latestDelivery > scheduledAt) scheduleRecoveryIfNeeded()
                }
            }
        }
    }

    private fun scheduleCheckpointIfDue() {
        if (!maintainCheckpoints || closed || checkpointScheduled || revision - checkpointRevision < limits.checkpointInterval) return
        checkpointScheduled = true
        val scheduledAt = revision
        scope.launch {
            try {
                checkpoint()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The relay still owns the previous checkpoint and complete tail.
            } finally {
                synchronized(monitor) {
                    checkpointScheduled = false
                    if (revision > scheduledAt) scheduleCheckpointIfDue()
                }
            }
        }
    }

    internal suspend fun unsubscribe(): Unit = withContext(NonCancellable) {
        operation.withLock {
            release()
            if (subscribed) {
                subscribed = false
                try {
                    connection.request(DocumentUnsubscribe(sessionId, id))
                } catch (_: TransportException) {
                    // Disconnect or session departure also removes this subscription on the relay.
                }
            }
        }
    }

    internal fun release(): Unit = synchronized(monitor) {
        if (closed) return
        closed = true
        notifyView()
        replica?.close()
        replica = null
        unsent.clear()
        duringInstall.clear()
    }

    private fun notifyView() {
        if (current.value.phase == DocumentPhase.CLOSED) return
        val phase = when {
            closed -> DocumentPhase.CLOSED
            installing && replica == null -> DocumentPhase.OPENING
            installing -> DocumentPhase.RECOVERING
            needsRecovery -> DocumentPhase.RECOVERY_REQUIRED
            sending || acknowledged > revision -> DocumentPhase.SENDING
            unsent.isNotEmpty() -> DocumentPhase.LOCAL_CHANGES
            else -> DocumentPhase.READY
        }
        val view = replica?.view?.value
        current.value = SharedTextView(view?.text ?: "", phase, revision, unsent.size, view?.origin)
    }

    private fun SyncBytes.binary() = BinaryPayload.fromBytes(toByteArray())
    private fun BinaryPayload.syncBytes() = SyncBytes.from(toByteArray())
}
