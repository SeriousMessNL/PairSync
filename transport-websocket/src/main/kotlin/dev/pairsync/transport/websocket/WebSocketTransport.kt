package dev.pairsync.transport.websocket

import dev.pairsync.core.model.ParticipantId
import dev.pairsync.protocol.*
import dev.pairsync.transport.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.url
import io.ktor.websocket.*
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.sync.Semaphore

data class WebSocketTransportConfig(
    val maxMessageBytes: Int = 262_144,
    val queueCapacity: Int = 16,
    val maxPendingRequests: Int = 32,
    val connectTimeout: Duration = 10.seconds,
    val requestTimeout: Duration = 5.seconds,
    val heartbeatInterval: Duration = 15.seconds,
    val heartbeatTimeout: Duration = 5.seconds,
    val closeTimeout: Duration = 2.seconds,
) {
    init {
        require(maxMessageBytes > 0 && queueCapacity > 0 && maxPendingRequests > 0)
        require(listOf(connectTimeout, requestTimeout, heartbeatInterval, heartbeatTimeout, closeTimeout)
            .all { it.isFinite() && it.isPositive() })
    }
}

class WebSocketTransport(private val config: WebSocketTransportConfig = WebSocketTransportConfig()) : Transport {
    override suspend fun connect(endpoint: URI, handshake: ClientHandshake): TransportConnection {
        require(endpoint.scheme in setOf("ws", "wss") && endpoint.host != null &&
            endpoint.userInfo == null && endpoint.fragment == null)
        val connection = WebSocketConnection(config, endpoint, handshake.copy(supportedVersions = handshake.supportedVersions.toList()))
        try {
            connection.ready.await()
            currentCoroutineContext().ensureActive()
            return connection
        } catch (error: CancellationException) {
            connection.abort()
            throw error
        }
    }
}

private class WebSocketConnection(
    private val config: WebSocketTransportConfig,
    endpoint: URI,
    handshake: ClientHandshake,
) : TransportConnection {
    private data class Pending(val request: CorrelatedMessage, val reply: CompletableDeferred<ProtocolEnvelope>)

    private class PeerClosed(val error: TransportError?) : IllegalStateException()

    private val status = MutableStateFlow<TransportState>(TransportState.Connecting)
    override val state = status.asStateFlow()
    private val roundTrip = MutableStateFlow<Long?>(null)
    override val roundTripMillis = roundTrip.filterNotNull()
    private val events = LatestStateMailbox<ParticipantId, ProtocolEnvelope>(config.queueCapacity, 64)
    override val incoming = flow {
        while (true) emit(events.receive() ?: break)
    }
    private val writes = LatestStateMailbox<Unit, Frame.Text>(config.queueCapacity, 1)
    private val pending = ConcurrentHashMap<RequestId, Pending>()
    private val requestSlots = Semaphore(config.maxPendingRequests)
    val ready = CompletableDeferred<Unit>()
    private val worker = CoroutineScope(Dispatchers.IO).launch { run(endpoint, handshake) }

    override suspend fun send(message: ProtocolMessage) {
        require(message is PresenceUpdate || message is CursorUpdate || message is SelectionUpdate) {
            "Expected a client presence event"
        }
        val envelope = ProtocolEnvelope(message, version = connectedVersion())
        if (message is PresenceUpdate) writes.offer(Unit, encode(envelope)) else enqueue(envelope)
    }

    override suspend fun request(message: CorrelatedMessage, timeout: Duration?): ProtocolEnvelope {
        require(message is Ping || message is CreateSessionRequest || message is JoinSessionRequest ||
            message is LeaveSession || message is UpdateParticipant || message is DocumentSubscribe ||
            message is DocumentUnsubscribe || message is PublishDocumentSnapshot || message is SyncPayload ||
            message is ChatSubmit || message is GetProjectManifest || message is PublishProjectManifest ||
            message is GetProjectChunk || message is SupplyProjectChunk || message is CancelProjectTransfer) { "Expected a client request" }
        val deadline = timeout ?: config.requestTimeout
        require(deadline.isFinite() && deadline.isPositive())
        if (!requestSlots.tryAcquire()) throw TransportException(TransportError.BACKPRESSURE)
        try {
            return exchange(message, deadline)
        } finally {
            requestSlots.release()
        }
    }

    override suspend fun close(): Unit = withContext(NonCancellable) {
        val current = status.value
        if (current is TransportState.Connected && status.compareAndSet(current, TransportState.Closing)) {
            writes.close()
        }
        if (withTimeoutOrNull(config.closeTimeout) { worker.join(); true } == null) abort()
    }

    suspend fun abort() = withContext(NonCancellable) { worker.cancelAndJoin() }

    private fun connectedVersion(): Int = (status.value as? TransportState.Connected)?.version
        ?: throw TransportException(TransportError.CONNECTION_CLOSED)

    private suspend fun exchange(
        message: CorrelatedMessage,
        timeout: Duration,
        heartbeat: Boolean = false,
    ): ProtocolEnvelope {
        val id = RequestId.generate()
        val envelope = ProtocolEnvelope(message, id, connectedVersion())
        val entry = Pending(message, CompletableDeferred())
        pending[id] = entry
        try {
            return withTimeoutOrNull(timeout) {
                enqueue(envelope)
                entry.reply.await()
            } ?: throw TransportException(
                if (heartbeat) TransportError.HEARTBEAT_TIMEOUT else TransportError.REQUEST_TIMEOUT,
            )
        } finally {
            pending.remove(id, entry)
        }
    }

    private suspend fun enqueue(envelope: ProtocolEnvelope) {
        val frame = encode(envelope)
        try {
            writes.reliable.send(frame)
        } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
            throw TransportException(TransportError.CONNECTION_CLOSED)
        }
    }

    private suspend fun run(endpoint: URI, handshake: ClientHandshake) {
        var failure: TransportException? = null
        var remote = false
        var http: HttpClient? = null
        var socket: DefaultWebSocketSession? = null
        try {
            val client = HttpClient(CIO) {
                followRedirects = false
                install(WebSockets) {
                    maxFrameSize = config.maxMessageBytes.toLong()
                    channels {
                        incoming = bounded(config.queueCapacity)
                        outgoing = bounded(config.queueCapacity)
                    }
                }
            }
            http = client
            val version = withTimeoutOrNull(config.connectTimeout) {
                val session = client.webSocketSession { url(endpoint.toASCIIString()) }
                socket = session
                negotiate(session, handshake)
            } ?: throw TransportException(TransportError.HANDSHAKE_TIMEOUT)
            val session = checkNotNull(socket)
            status.value = TransportState.Connected(version)
            ready.complete(Unit)
            coroutineScope {
                val reader = launch { readEvents(session, version) }
                val heartbeat = launch {
                    while (true) {
                        delay(config.heartbeatInterval)
                        if (status.value !is TransportState.Connected) break
                        try {
                            val started = System.nanoTime()
                            exchange(Ping, config.heartbeatTimeout, heartbeat = true)
                            roundTrip.value = (System.nanoTime() - started) / 1_000_000
                        } catch (error: TransportException) {
                            if (status.value is TransportState.Closing) break
                            throw error
                        }
                    }
                }
                try {
                    while (true) {
                        val frame = writes.receive() ?: break
                        if (withTimeoutOrNull(config.requestTimeout) { session.send(frame); true } == null) {
                            throw TransportException(TransportError.BACKPRESSURE)
                        }
                    }
                    session.close(CloseReason(CloseReason.Codes.NORMAL, ""))
                    session.flush()
                } finally {
                    reader.cancel()
                    heartbeat.cancel()
                }
            }
        } catch (closed: PeerClosed) {
            remote = true
            failure = closed.error?.let(::TransportException)
        } catch (error: TransportException) {
            failure = error
        } catch (_: FrameTooBigException) {
            remote = true
            failure = TransportException(TransportError.MESSAGE_TOO_LARGE)
        } catch (cancelled: CancellationException) {
            if (status.value is TransportState.Closing) failure = TransportException(TransportError.CONNECTION_CLOSED)
            throw cancelled
        } catch (_: Exception) {
            failure = TransportException(
                if (status.value is TransportState.Connecting) TransportError.CONNECTION_FAILED
                else TransportError.CONNECTION_CLOSED,
            )
        } finally {
            socket?.cancel()
            http?.close()
            status.value = TransportState.Disconnected(DisconnectReason(failure?.error, remote))
            writes.close()
            events.close()
            val terminal = failure ?: TransportException(TransportError.CONNECTION_CLOSED)
            ready.completeExceptionally(terminal)
            pending.values.forEach { it.reply.completeExceptionally(terminal) }
        }
    }

    private suspend fun negotiate(socket: DefaultWebSocketSession, handshake: ClientHandshake): Int {
        val id = RequestId.generate()
        socket.send(encode(ProtocolEnvelope(handshake, id, ProtocolVersion.BOOTSTRAP)))
        val reply = receive(socket)
        if (reply.version != ProtocolVersion.BOOTSTRAP || reply.requestId != id) invalidMessage()
        return when (val message = reply.message) {
            is ProtocolError -> throw TransportException(TransportError.REMOTE_REJECTION, message.code)
            is ServerHandshake -> message.selectedVersion.also {
                if (it !in handshake.supportedVersions || it !in ProtocolVersion.supportedVersions) invalidMessage()
            }
            else -> invalidMessage()
        }
    }

    private suspend fun readEvents(socket: DefaultWebSocketSession, version: Int) {
        while (true) {
            val envelope = receive(socket)
            if (envelope.version != version) invalidMessage()
            val id = envelope.requestId
            when (val message = envelope.message) {
                Ping -> enqueue(ProtocolEnvelope(Pong, id, version))
                is SyncPayload -> {
                    if (version >= 3 && message.revision == null) invalidMessage()
                    publish(envelope)
                    enqueue(ProtocolEnvelope(SyncAcknowledgement(message.sessionId, message.documentId, message.revision), id, version))
                }
                is ProtocolError -> {
                    if (id == null) publish(envelope)
                    else pending[id]?.reply?.completeExceptionally(
                        TransportException(TransportError.REMOTE_REJECTION, message.code, message.supportedVersions),
                    )
                }
                is PresenceUpdated -> events.offer(message.participantId, envelope)
                is ParticipantLeft -> {
                    events.remove(message.participantId)
                    publish(envelope)
                }
                is ParticipantJoined, is ParticipantUpdated, is SessionEnded,
                is CursorUpdated, is SelectionUpdated, is ChatBroadcast, is ProjectManifestChanged, is ProjectChunkDemand,
                is ProjectDocumentNeeded -> publish(envelope)
                Pong, is CreateSessionResponse, is JoinSessionResponse, is DocumentSnapshot,
                is SyncAcknowledgement, is CommandAcknowledgement, is ProjectManifestReply, is ProjectChunkReply -> {
                    val waiting = pending[id] ?: continue // A reply may arrive after cancellation or expiry.
                    if (!matches(waiting.request, message)) invalidMessage()
                    waiting.reply.complete(envelope)
                }
                else -> invalidMessage()
            }
        }
    }

    private fun matches(request: CorrelatedMessage, reply: ProtocolMessage): Boolean = when (request) {
        Ping -> reply == Pong
        is CreateSessionRequest -> reply is CreateSessionResponse && reply.session.projectId == request.project.id
        is JoinSessionRequest -> reply is JoinSessionResponse && reply.session.id == request.sessionId
        is DocumentSubscribe -> reply is DocumentSnapshot &&
            reply.sessionId == request.sessionId && reply.documentId == request.documentId
        is SyncPayload -> reply is SyncAcknowledgement &&
            reply.sessionId == request.sessionId && reply.documentId == request.documentId
        is PublishDocumentSnapshot -> reply is SyncAcknowledgement &&
            reply.sessionId == request.sessionId && reply.documentId == request.documentId
        is LeaveSession -> reply is CommandAcknowledgement && reply.sessionId == request.sessionId
        is UpdateParticipant -> reply is CommandAcknowledgement && reply.sessionId == request.sessionId
        is DocumentUnsubscribe -> reply is CommandAcknowledgement && reply.sessionId == request.sessionId
        is ChatSubmit -> reply is CommandAcknowledgement && reply.sessionId == request.sessionId
        is GetProjectManifest -> reply is ProjectManifestReply && reply.sessionId == request.sessionId
        is PublishProjectManifest -> reply is CommandAcknowledgement && reply.sessionId == request.sessionId
        is SupplyProjectChunk -> reply is CommandAcknowledgement && reply.sessionId == request.sessionId
        is CancelProjectTransfer -> reply is CommandAcknowledgement && reply.sessionId == request.sessionId
        is GetProjectChunk -> reply is ProjectChunkReply && reply.sessionId == request.sessionId &&
            reply.chunk == request.chunk
        else -> false
    }

    private suspend fun publish(envelope: ProtocolEnvelope) {
        if (withTimeoutOrNull(config.requestTimeout) { events.reliable.send(envelope); true } == null) {
            throw TransportException(TransportError.BACKPRESSURE)
        }
    }

    private suspend fun receive(socket: DefaultWebSocketSession): ProtocolEnvelope {
        val result = socket.incoming.receiveCatching()
        result.exceptionOrNull()?.let { throw it }
        val frame = result.getOrNull()
        if (frame == null) {
            val reason = withTimeoutOrNull(config.closeTimeout) { socket.closeReason.await() }
            throw PeerClosed(when (reason?.code) {
                CloseReason.Codes.NORMAL.code, CloseReason.Codes.GOING_AWAY.code -> null
                CloseReason.Codes.TOO_BIG.code -> TransportError.MESSAGE_TOO_LARGE
                else -> TransportError.CONNECTION_CLOSED
            })
        }
        if (frame !is Frame.Text) invalidMessage()
        if (frame.data.size > config.maxMessageBytes) throw TransportException(TransportError.MESSAGE_TOO_LARGE)
        return try {
            ProtocolCodec.decode(frame.data.decodeToString(throwOnInvalidSequence = true))
        } catch (error: ProtocolDecodeException) {
            throw TransportException(TransportError.INVALID_MESSAGE, error.code)
        } catch (_: java.nio.charset.CharacterCodingException) {
            invalidMessage()
        }
    }

    private fun encode(envelope: ProtocolEnvelope): Frame.Text {
        val bytes = ProtocolCodec.encode(envelope).encodeToByteArray()
        if (bytes.size > config.maxMessageBytes) throw TransportException(TransportError.MESSAGE_TOO_LARGE)
        return Frame.Text(true, bytes)
    }

    private fun invalidMessage(): Nothing = throw TransportException(TransportError.INVALID_MESSAGE)
}
