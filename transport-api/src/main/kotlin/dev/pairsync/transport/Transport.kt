package dev.pairsync.transport

import dev.pairsync.protocol.ClientHandshake
import dev.pairsync.protocol.CorrelatedMessage
import dev.pairsync.protocol.ProtocolEnvelope
import dev.pairsync.protocol.ProtocolErrorCode
import dev.pairsync.protocol.ProtocolMessage
import java.net.URI
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

interface Transport {
    /** Cancelling this call during setup closes the partially opened connection. */
    suspend fun connect(endpoint: URI, handshake: ClientHandshake): TransportConnection
}

interface TransportConnection {
    val state: StateFlow<TransportState>
    val roundTripMillis: Flow<Long> get() = emptyFlow()

    /** One consumer. Durable events stay ordered. v5 presence may be coalesced or arrive ahead of a document update. */
    val incoming: Flow<ProtocolEnvelope>

    /** Queues an uncorrelated event. v5 presence replaces the previous pending presence value. */
    suspend fun send(message: ProtocolMessage)

    /** Sends a request and waits for its matching reply. Null uses the transport default. */
    suspend fun request(message: CorrelatedMessage, timeout: Duration? = null): ProtocolEnvelope

    /** Drains queued writes and closes the connection within the shutdown deadline. */
    suspend fun close()
}

sealed interface TransportState {
    data object Connecting : TransportState
    data class Connected(val version: Int) : TransportState
    data object Closing : TransportState
    data class Disconnected(val reason: DisconnectReason) : TransportState
}

data class DisconnectReason(val error: TransportError? = null, val remote: Boolean = false)

enum class TransportError {
    CONNECTION_FAILED,
    CONNECTION_CLOSED,
    HANDSHAKE_TIMEOUT,
    HEARTBEAT_TIMEOUT,
    REQUEST_TIMEOUT,
    BACKPRESSURE,
    MESSAGE_TOO_LARGE,
    INVALID_MESSAGE,
    REMOTE_REJECTION,
}

class TransportException(
    val error: TransportError,
    val protocolCode: ProtocolErrorCode? = null,
    val supportedVersions: List<Int>? = null,
) : IllegalStateException(protocolCode?.name ?: error.name)
