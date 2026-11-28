package dev.pairsync.protocol

import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
sealed interface ProtocolMessage

@Serializable
sealed interface CorrelatedMessage : ProtocolMessage

@JvmInline
value class RequestId(val value: UUID) {
    companion object {
        fun generate(): RequestId = RequestId(UUID.randomUUID())
    }
}

object ProtocolVersion {
    const val BOOTSTRAP = 1
    const val CURRENT = 2
    val supportedVersions: Set<Int> = setOf(CURRENT)

    fun negotiate(peerVersions: Iterable<Int>): Int? =
        peerVersions.asSequence().filter { it in supportedVersions }.maxOrNull()
}

data class ProtocolEnvelope(
    val message: ProtocolMessage,
    val requestId: RequestId? = null,
    val version: Int = if (message is ClientHandshake || message is ServerHandshake) {
        ProtocolVersion.BOOTSTRAP
    } else {
        ProtocolVersion.CURRENT
    },
) {
    init {
        require(version > 0) { "version must be positive" }
        if (message is ClientHandshake || message is ServerHandshake) {
            require(version == ProtocolVersion.BOOTSTRAP) { "handshakes use the bootstrap version" }
        }
        when (message) {
            is CorrelatedMessage -> require(requestId != null) { "message requires a requestId" }
            is ProtocolError -> Unit
            else -> require(requestId == null) { "message does not accept a requestId" }
        }
    }
}
