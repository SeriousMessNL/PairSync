package dev.pairsync.sync.session

import dev.pairsync.core.model.DocumentId
import dev.pairsync.core.model.SessionId
import dev.pairsync.protocol.*
import dev.pairsync.sync.TextDocumentFactory
import dev.pairsync.transport.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*

data class SessionSyncLimits(
    val maxOpenDocuments: Int = 16,
    val maxUnconfirmedEdits: Int = 64,
    val maxBufferedUpdates: Int = 64,
    val maxBufferedBytes: Int = 2 * 1024 * 1024,
    val checkpointInterval: Int = 32,
) {
    init {
        require(listOf(maxOpenDocuments, maxUnconfirmedEdits, maxBufferedUpdates, maxBufferedBytes, checkpointInterval)
            .all { it > 0 })
    }
}

/** Owns the connection's single incoming collector. The caller retains ownership of the connection. */
class DocumentSyncSession(
    private val connection: TransportConnection,
    private val sessionId: SessionId,
    private val factory: TextDocumentFactory,
    parentScope: CoroutineScope,
    private val limits: SessionSyncLimits = SessionSyncLimits(),
    private val onEvent: suspend (ProtocolEnvelope) -> Unit = {},
) {
    init {
        require(((connection.state.value as? TransportState.Connected)?.version ?: 0) >= 3) {
            "Document synchronization requires a negotiated v3 or newer connection"
        }
    }

    private val documents = mutableMapOf<DocumentId, SharedText>()
    private var closed = false
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private class Owner : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Owner>
    }
    private val owner = Owner()
    private val scope = CoroutineScope(parentScope.coroutineContext + job + owner)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                connection.incoming.collect { envelope ->
                    when (val message = envelope.message) {
                        is SyncPayload -> {
                            val document = if (message.sessionId == sessionId) {
                                synchronized(documents) { documents[message.documentId] }
                            } else null
                            if (document == null) onEvent(envelope) else document.receive(message)
                        }
                        is SessionEnded -> {
                            if (message.sessionId == sessionId) releaseAll()
                            onEvent(envelope)
                        }
                        else -> onEvent(envelope)
                    }
                }
            } finally {
                try {
                    val open = releaseAll()
                    if (connection.state.value is TransportState.Connected) {
                        withContext(NonCancellable) { open.forEach { it.unsubscribe() } }
                    }
                } finally {
                    job.cancel()
                }
            }
        }
    }

    suspend fun initialize(id: DocumentId, initialText: String): SharedText = open(id, initialText, true)

    /** A host reopening an existing document can resume publication of periodic checkpoints. */
    suspend fun subscribe(id: DocumentId, maintainCheckpoints: Boolean = false): SharedText =
        open(id, null, maintainCheckpoints)

    private suspend fun open(id: DocumentId, initialText: String?, maintainCheckpoints: Boolean): SharedText {
        val document = synchronized(documents) {
            check(!closed && job.isActive) { "Session is closed" }
            check(id !in documents) { "Document already open" }
            check(documents.size < limits.maxOpenDocuments) { "Open document limit" }
            SharedText(id, sessionId, connection, factory, scope, limits, maintainCheckpoints)
                .also { documents[id] = it }
        }
        try {
            document.open(initialText)
            return document
        } catch (error: Throwable) {
            withContext(NonCancellable) { detach(document) }
            throw error
        }
    }

    suspend fun unsubscribe(id: DocumentId) {
        val document = synchronized(documents) { documents[id] } ?: return
        detach(document)
    }

    private suspend fun detach(document: SharedText) {
        try {
            document.unsubscribe()
        } finally {
            synchronized(documents) { documents.remove(document.id, document) }
        }
    }

    private fun releaseAll(): List<SharedText> = synchronized(documents) {
        closed = true
        documents.values.toList().also { values ->
            documents.clear()
            values.forEach { it.release() }
        }
    }

    suspend fun close() {
        val calledFromSession = currentCoroutineContext()[Owner] === owner
        withContext(NonCancellable) {
            val open = releaseAll()
            try {
                coroutineScope { open.forEach { launch { it.unsubscribe() } } }
            } finally {
                job.cancel()
                // An event handler can close its own session, including from a dispatcher switch.
                if (!calledFromSession) job.join()
            }
        }
    }
}
