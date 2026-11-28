package dev.pairsync.demo

import dev.pairsync.core.model.DocumentId
import dev.pairsync.protocol.*
import dev.pairsync.relay.RelayConfig
import dev.pairsync.sync.InvalidSyncData
import dev.pairsync.sync.SyncBytes
import dev.pairsync.sync.automerge.AutomergeTextDocuments
import dev.pairsync.sync.session.*
import dev.pairsync.transport.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class DocumentSyncIntegrationTest {
    private val id = DocumentId.generate()

    @Test
    fun concurrentAuthorsAndLateSubscriberKeepBothEditsWithoutFeedback() = scenario {
        val host = connect("host")
        val guest = connect("guest")
        val room = create(host)
        join(guest, room)
        val sent = AtomicInteger()
        val counted = object : TransportConnection by guest {
            override suspend fun request(message: CorrelatedMessage, timeout: Duration?): ProtocolEnvelope {
                if (message is SyncPayload) sent.incrementAndGet()
                return guest.request(message, timeout)
            }
        }
        val a = documents(host, room).initialize(id, "[]")
        val b = documents(counted, room).subscribe(id)
        a.insert(1, "Alex😀")
        b.insert(1, "Sam")
        coroutineScope {
            launch { a.flush() }
            launch { b.flush() }
        }
        val text = a.readyAt(2)
        assertEquals(text, b.readyAt(2))
        assertTrue(text in setOf("[Alex😀Sam]", "[SamAlex😀]"))
        val late = connect("late")
        join(late, room)
        val c = documents(late, room).subscribe(id)
        assertEquals(text, c.readyAt(2))
        c.insert(text.length, "!")
        c.flush()
        for (doc in listOf(a, b, c)) assertEquals("$text!", doc.readyAt(3))
        assertEquals(1, sent.get())
    }

    @Test
    fun initializationIsHostOnlyAndCannotReplaceAnExistingHistory() = scenario {
        val host = connect("host")
        val room = create(host)
        val guest = connect("guest")
        join(guest, room)
        val b = documents(guest, room)
        assertEquals(ProtocolErrorCode.DOCUMENT_NOT_FOUND,
            assertFailsWith<TransportException> { b.subscribe(id) }.protocolCode)
        assertEquals(ProtocolErrorCode.NOT_AUTHORIZED,
            assertFailsWith<TransportException> { b.initialize(id, "independent history") }.protocolCode)
        val manager = documents(host, room)
        val a = manager.initialize(id, "one")
        a.insert(3, " history")
        a.flush()
        manager.unsubscribe(id)
        assertEquals(DocumentPhase.CLOSED, a.state.value.phase)
        assertEquals(ProtocolErrorCode.REVISION_CONFLICT,
            assertFailsWith<TransportException> { manager.initialize(id, "one") }.protocolCode)
        assertEquals("one history", b.subscribe(id).readyAt(1))
        val legacy = connect("legacy", version = 2)
        assertEquals(ProtocolErrorCode.UNSUPPORTED_VERSION,
            assertFailsWith<TransportException> { join(legacy, room) }.protocolCode)
    }

    @Test
    fun liveChangeDuringInitialSnapshotInstallationIsAppliedExactlyOnce() = scenario {
        val host = connect("host")
        val room = create(host)
        val a = documents(host, room).initialize(id, "base")
        val guest = connect("guest")
        join(guest, room)
        val paused = PausedSubscription(guest, throughRevision = 1)
        val manager = documents(paused, room)
        coroutineScope {
            val opening = async { manager.subscribe(id) }
            paused.captured.await()
            a.insert(4, "+during")
            a.flush()
            paused.eventsDelivered.await()
            paused.install.complete(Unit)
            val b = opening.await()
            assertEquals("base+during", b.readyAt(1))
            assertEquals(0, b.state.value.unconfirmedEdits)
        }
    }

    @Test
    fun aFullInstallationBufferFailsExplicitlyAndAFreshSubscriptionReplaysEveryChange() = scenario {
        val host = connect("host")
        val room = create(host)
        val a = documents(host, room).initialize(id, "base")
        val guest = connect("guest")
        join(guest, room)
        val paused = PausedSubscription(guest, throughRevision = 2)
        val manager = documents(paused, room, SessionSyncLimits(maxBufferedUpdates = 1))
        coroutineScope {
            val opening = async { assertFailsWith<IllegalStateException> { manager.subscribe(id) } }
            paused.captured.await()
            a.insert(4, "1")
            a.insert(5, "2")
            a.flush()
            paused.eventsDelivered.await()
            paused.install.complete(Unit)
            assertContains(opening.await().message.orEmpty(), "buffer full")
        }
        assertEquals("base12", manager.subscribe(id).readyAt(2))
    }

    @Test
    fun gapInLiveStreamAutomaticallyRecoversBothAcceptedChanges() = scenario {
        val host = connect("host")
        val room = create(host)
        val a = documents(host, room, SessionSyncLimits(maxUnconfirmedEdits = 2)).initialize(id, "")
        val guest = connect("guest")
        join(guest, room)
        val withGap = object : TransportConnection by guest {
            override val incoming = guest.incoming.filter { (it.message as? SyncPayload)?.revision != 1 }
        }
        val b = documents(withGap, room).subscribe(id)
        a.insert(0, "one")
        a.insert(3, " two")
        assertFailsWith<IllegalStateException> { a.insert(0, "over limit") }
        a.flush()
        assertEquals("one two", b.readyAt(2))
        b.replace(0, 3, "1")
        b.flush()
        assertEquals("1 two", a.readyAt(3))
    }

    @Test
    fun missingCausalPredecessorSurfacesAndCanBeRecoveredFromRelayHistory() = scenario {
        val host = connect("publisher")
        val room = create(host)
        val guest = connect("reader")
        join(guest, room)
        val recoveryFetched = CompletableDeferred<Unit>()
        val subscriptions = AtomicInteger()
        val observed = object : TransportConnection by guest {
            override suspend fun request(message: CorrelatedMessage, timeout: Duration?): ProtocolEnvelope {
                val reply = guest.request(message, timeout)
                if (message is DocumentSubscribe && subscriptions.incrementAndGet() == 2) recoveryFetched.complete(Unit)
                return reply
            }
        }
        val manager = documents(observed, room)
        AutomergeTextDocuments().create(id, "start").use { author ->
            host.request(PublishDocumentSnapshot(room.session.id, id, author.snapshot().binary()))
            host.request(DocumentSubscribe(room.session.id, id))
            val b = manager.subscribe(id)
            val first = author.insert(5, " A")!!
            val second = author.insert(7, " B")!!
            host.request(SyncPayload(room.session.id, id, second.binary()))
            // Replay still lacks the prerequisite. Editing the incomplete replica must fail.
            recoveryFetched.await()
            assertFails { b.recover() }
            assertEquals(DocumentPhase.RECOVERY_REQUIRED, b.state.value.phase)
            assertFailsWith<IllegalStateException> { b.insert(0, "!") }
            host.request(SyncPayload(room.session.id, id, first.binary()))
            assertEquals(author.text, b.readyAt(2))
            assertEquals("start A B", b.text)
        }
    }

    @Test
    fun acceptedChangeWithLostReplyIsReconciledWithoutResubmission() = scenario {
        val host = connect("host")
        val room = create(host)
        val guest = connect("guest")
        join(guest, room)
        val attempts = AtomicInteger()
        val uncertain = object : TransportConnection by guest {
            override suspend fun request(message: CorrelatedMessage, timeout: Duration?): ProtocolEnvelope {
                val reply = guest.request(message, timeout)
                if (message is SyncPayload && attempts.incrementAndGet() == 1) {
                    throw TransportException(TransportError.REQUEST_TIMEOUT)
                }
                return reply
            }
        }
        val a = documents(host, room).initialize(id, "a")
        val b = documents(uncertain, room).subscribe(id)
        b.insert(1, "b")
        assertEquals(TransportError.REQUEST_TIMEOUT, assertFailsWith<TransportException> { b.flush() }.error)
        assertEquals(1, b.state.value.unconfirmedEdits)
        assertEquals(DocumentPhase.RECOVERY_REQUIRED, b.state.value.phase)
        b.recover()
        b.flush()
        assertEquals(1, attempts.get())
        assertEquals("ab", a.readyAt(1))
        assertEquals("ab", b.readyAt(1))
    }

    @Test
    fun boundedRelayRejectsBeforeAcceptanceAndCheckpointPreservesPendingWork() =
        scenario(RelayConfig(port = 0, maxUpdatesPerDocument = 1)) {
            val host = connect("host")
            val room = create(host)
            val guest = connect("guest")
            join(guest, room)
            val a = documents(host, room).initialize(id, "a")
            val b = documents(guest, room).subscribe(id)
            a.insert(1, "b")
            a.flush()
            a.insert(2, "c")
            assertEquals(ProtocolErrorCode.RESOURCE_LIMIT, assertFailsWith<TransportException> { a.flush() }.protocolCode)
            assertEquals("ab", b.readyAt(1))
            assertEquals("abc", a.text)
            assertEquals(1, a.state.value.unconfirmedEdits)
            assertTrue(a.checkpoint())
            val checkpoint = host.request(DocumentSubscribe(room.session.id, id)).message as DocumentSnapshot
            assertEquals(1, checkpoint.baseRevision)
            assertTrue(checkpoint.updates.isEmpty())
            val stale = PublishDocumentSnapshot(room.session.id, id, checkpoint.payload, expectedRevision = 0)
            assertEquals(ProtocolErrorCode.REVISION_CONFLICT,
                assertFailsWith<TransportException> { host.request(stale) }.protocolCode)
            a.recover()
            assertEquals(DocumentPhase.LOCAL_CHANGES, a.state.value.phase)
            a.flush()
            assertEquals("abc", a.readyAt(2))
            assertEquals("abc", b.readyAt(2))
            val late = connect("late")
            join(late, room)
            assertEquals("abc", documents(late, room).subscribe(id).readyAt(2))
        }

    @Test
    fun revisionCompareAndSetProtectsAChangeArrivingDuringCheckpoint() = scenario {
        val host = connect("host")
        val room = create(host)
        val guest = connect("guest")
        join(guest, room)
        val captured = CompletableDeferred<Unit>()
        val publish = CompletableDeferred<Unit>()
        val paused = object : TransportConnection by host {
            override suspend fun request(message: CorrelatedMessage, timeout: Duration?): ProtocolEnvelope {
                if (message is PublishDocumentSnapshot && message.expectedRevision != null) {
                    captured.complete(Unit)
                    publish.await()
                }
                return host.request(message, timeout)
            }
        }
        val a = documents(paused, room).initialize(id, "base")
        val b = documents(guest, room).subscribe(id)
        coroutineScope {
            val checkpoint = async { a.checkpoint() }
            captured.await()
            b.insert(4, "+edit")
            b.flush()
            publish.complete(Unit)
            assertFalse(checkpoint.await())
        }
        val late = connect("late")
        join(late, room)
        assertEquals("base+edit", documents(late, room).subscribe(id).readyAt(1))
    }

    @Test
    fun hostCheckpointsAutomaticallyAndHostDepartureClosesGuestReplica() = scenario {
        val host = connect("host")
        val room = create(host)
        val published = CompletableDeferred<Unit>()
        val observed = object : TransportConnection by host {
            override suspend fun request(message: CorrelatedMessage, timeout: Duration?): ProtocolEnvelope {
                val reply = host.request(message, timeout)
                if (message is PublishDocumentSnapshot && message.expectedRevision == 1) published.complete(Unit)
                return reply
            }
        }
        val a = documents(observed, room, SessionSyncLimits(checkpointInterval = 1)).initialize(id, "")
        val guest = connect("guest")
        join(guest, room)
        val b = documents(guest, room).subscribe(id)
        b.insert(0, "first")
        b.flush()
        published.await()
        val snap = guest.request(DocumentSubscribe(room.session.id, id)).message as DocumentSnapshot
        assertEquals(1, snap.baseRevision)
        assertTrue(snap.updates.isEmpty())
        assertEquals("first", a.readyAt(1))
        host.close()
        b.state.first { it.phase == DocumentPhase.CLOSED }
        assertFailsWith<IllegalStateException> { b.insert(0, "!") }
    }

    @Test
    fun cancellingSessionScopeReleasesSubscriptionWhileConnectionStaysUsable() = scenario {
        val host = connect("host")
        val room = create(host)
        documents(host, room).initialize(id, "base")
        val guest = connect("guest")
        join(guest, room)
        val lifetime = Job(currentCoroutineContext()[Job])
        try {
            val manager = DocumentSyncSession(guest, room.session.id, AutomergeTextDocuments(),
                CoroutineScope(currentCoroutineContext() + lifetime))
            val doc = manager.subscribe(id)
            lifetime.cancelAndJoin()
            assertEquals(DocumentPhase.CLOSED, doc.state.value.phase)
            val change = SyncPayload(room.session.id, id, BinaryPayload.fromBytes(byteArrayOf(1)))
            assertEquals(ProtocolErrorCode.NOT_AUTHORIZED, assertFailsWith<TransportException> { guest.request(change) }.protocolCode)
            assertEquals(Pong, guest.request(Ping).message)
            manager.close()
        } finally {
            lifetime.cancelAndJoin()
        }
    }

    @Test
    fun sessionCanCloseFromItsOwnEventHandler() = scenario {
        val host = connect("host")
        val room = create(host)
        documents(host, room).initialize(id, "baseline")
        val guest = connect("guest")
        join(guest, room)
        val finished = CompletableDeferred<Unit>()
        lateinit var manager: DocumentSyncSession
        manager = DocumentSyncSession(guest, room.session.id, AutomergeTextDocuments(), CoroutineScope(currentCoroutineContext())) {
            if (it.message is SessionEnded) {
                try {
                    withContext(Dispatchers.Default) { manager.close() }
                } finally {
                    finished.complete(Unit)
                }
            }
        }
        try {
            val doc = manager.subscribe(id)
            host.close()
            finished.await()
            assertEquals(DocumentPhase.CLOSED, doc.state.value.phase)
            assertEquals(Pong, guest.request(Ping).message)
        } finally {
            manager.close()
        }
    }

    @Test
    fun receivedInvalidPayloadLeavesLastGoodTextAndReportsRecoveryFailure() = scenario {
        val host = connect("publisher")
        val room = create(host)
        val guest = connect("subscriber")
        join(guest, room)
        val baseline = AutomergeTextDocuments().create(id, "good").use { it.snapshot().binary() }
        host.request(PublishDocumentSnapshot(room.session.id, id, baseline))
        host.request(DocumentSubscribe(room.session.id, id))
        val b = documents(guest, room).subscribe(id)
        host.request(SyncPayload(room.session.id, id, BinaryPayload.fromBytes(byteArrayOf(1, 2))))
        assertFailsWith<InvalidSyncData> { b.recover() }
        assertEquals("good", b.text)
        // The publisher knows the only retained event was invalid and can repair this revision from its trusted copy.
        host.request(PublishDocumentSnapshot(room.session.id, id, baseline, expectedRevision = 1))
        b.recover()
        assertEquals("good", b.readyAt(1))
    }

    @Test
    fun replayStaysWithinFrameBudgetAndClientCannotAssignRevision() =
        scenario(RelayConfig(port = 0, maxMessageBytes = 2000)) {
            val host = connect("publisher")
            val room = create(host)
            val base = BinaryPayload.fromBytes(ByteArray(64))
            host.request(PublishDocumentSnapshot(room.session.id, id, base))
            val initial = host.request(DocumentSubscribe(room.session.id, id))
            val roomForBase64 = 2000 - ProtocolCodec.encode(initial).encodeToByteArray().size - 15
            val fits = BinaryPayload.fromBytes(ByteArray(roomForBase64 / 4 * 3))
            val update = SyncPayload(room.session.id, id, fits)
            assertEquals(ProtocolErrorCode.INVALID_REQUEST,
                assertFailsWith<TransportException> { host.request(update.copy(revision = 8)) }.protocolCode)
            host.request(update)
            val extra = SyncPayload(room.session.id, id, BinaryPayload.fromBytes(byteArrayOf(1)))
            assertEquals(ProtocolErrorCode.RESOURCE_LIMIT,
                assertFailsWith<TransportException> { host.request(extra) }.protocolCode)
            val replay = host.request(DocumentSubscribe(room.session.id, id))
            assertTrue(ProtocolCodec.encode(replay).encodeToByteArray().size in 1997..2000)
            assertEquals(listOf(fits), (replay.message as DocumentSnapshot).updates)
        }

    private suspend fun SharedText.readyAt(revision: Int): String =
        state.first { it.relayRevision == revision && it.phase == DocumentPhase.READY }.text

    private fun SyncBytes.binary() = BinaryPayload.fromBytes(toByteArray())

    private class PausedSubscription(private val socket: TransportConnection, throughRevision: Int) : TransportConnection by socket {
        val captured = CompletableDeferred<Unit>()
        val eventsDelivered = CompletableDeferred<Unit>()
        val install = CompletableDeferred<Unit>()
        override val incoming = socket.incoming.transform { envelope ->
            emit(envelope)
            if ((envelope.message as? SyncPayload)?.revision == throughRevision) eventsDelivered.complete(Unit)
        }

        override suspend fun request(message: CorrelatedMessage, timeout: Duration?): ProtocolEnvelope {
            val reply = socket.request(message, timeout)
            if (message is DocumentSubscribe && captured.complete(Unit)) install.await()
            return reply
        }
    }

    private fun scenario(config: RelayConfig = RelayConfig(port = 0), block: suspend LocalCollaboration.() -> Unit) =
        runBlocking { withTimeout(20.seconds) { withLocalRelay(config, block) } }
}
