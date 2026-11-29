package dev.pairsync.relay

import dev.pairsync.protocol.ProtocolCodec
import dev.pairsync.protocol.ProtocolDecodeException
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.*
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class RelayServer private constructor(
    val port: Int,
    private val registry: RelayRegistry,
    private val stopEngine: suspend () -> Unit,
) {
    private val shutdown = Mutex()
    private var stopped = false

    internal fun counts(): RelayCounts = registry.counts()

    suspend fun close() = withContext(NonCancellable) {
        shutdown.withLock {
            if (!stopped) {
                registry.shutdown()
                stopEngine()
                stopped = true
            }
        }
    }

    companion object {
        const val ENDPOINT = "/ws"

        suspend fun start(config: RelayConfig = RelayConfig()): RelayServer {
            val registry = RelayRegistry(config)
            val server = embeddedServer(CIO, host = config.host, port = config.port) {
                install(WebSockets) {
                    maxFrameSize = config.maxMessageBytes.toLong()
                    pingPeriodMillis = config.heartbeatInterval.inWholeMilliseconds
                    timeoutMillis = config.ioTimeout.inWholeMilliseconds
                    channels {
                        incoming = bounded(config.queueCapacity)
                        outgoing = bounded(config.queueCapacity)
                    }
                }
                routing {
                    webSocket(ENDPOINT) {
                        val peer = registry.open()
                        if (peer == null) {
                            withTimeoutOrNull(config.ioTimeout) {
                                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Connection limit"))
                            }
                        } else handleConnection(this, peer, registry, config)
                    }
                }
            }
            val graceMillis = config.shutdownTimeout.inWholeMilliseconds
            val stop: suspend () -> Unit = {
                withContext(Dispatchers.IO) { server.stop(graceMillis, graceMillis * 2) }
            }
            try {
                server.start(wait = false)
                return RelayServer(server.engine.resolvedConnectors().single().port, registry, stop)
            } catch (error: Exception) {
                withContext(NonCancellable) { stop() }
                throw error
            }
        }
    }
}

private suspend fun handleConnection(
    socket: DefaultWebSocketSession,
    peer: RelayPeer,
    registry: RelayRegistry,
    config: RelayConfig,
) {
    try {
        coroutineScope {
            val reader = launch {
                try {
                    val first = withTimeoutOrNull(config.handshakeTimeout) { socket.incoming.receiveCatching() }
                    when {
                        first == null -> registry.rejectFrame(peer, CloseReason.Codes.VIOLATED_POLICY, "Handshake timeout")
                        first.isSuccess -> {
                            handleFrame(first.getOrThrow(), peer, registry, config)
                            for (frame in socket.incoming) {
                                if (peer.closing != null) break
                                handleFrame(frame, peer, registry, config)
                            }
                        }
                        else -> first.exceptionOrNull()?.let { throw it }
                    }
                } catch (_: FrameTooBigException) {
                    registry.rejectFrame(peer, CloseReason.Codes.TOO_BIG, "Message too large")
                }
            }
            val writer = launch {
                try {
                    while (true) {
                        val bytes = peer.outgoing.receive() ?: break
                        val sent = withTimeoutOrNull(config.ioTimeout) {
                            socket.send(Frame.Text(true, bytes))
                            socket.flush()
                            true
                        }
                        if (sent == null) break
                    }
                } finally {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(config.ioTimeout) {
                            socket.close(peer.closing ?: CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Write timeout"))
                            socket.flush()
                        }
                        reader.cancel()
                    }
                }
            }
            reader.join()
            registry.disconnect(peer)
            writer.join()
        }
    } finally {
        registry.disconnect(peer)
        peer.outgoing.reliable.cancel()
    }
}

private fun handleFrame(frame: Frame, peer: RelayPeer, registry: RelayRegistry, config: RelayConfig) {
    if (frame.data.size > config.maxMessageBytes) {
        registry.rejectFrame(peer, CloseReason.Codes.TOO_BIG, "Message too large")
    } else if (frame !is Frame.Text) {
        registry.rejectFrame(peer, CloseReason.Codes.CANNOT_ACCEPT, "Expected a text message")
    } else {
        try {
            registry.receive(peer, ProtocolCodec.decode(frame.data.decodeToString(throwOnInvalidSequence = true)))
        } catch (error: ProtocolDecodeException) {
            registry.decodeFailure(peer, error)
        } catch (_: CharacterCodingException) {
            registry.rejectFrame(peer, CloseReason.Codes.NOT_CONSISTENT, "Invalid UTF-8")
        }
    }
}
