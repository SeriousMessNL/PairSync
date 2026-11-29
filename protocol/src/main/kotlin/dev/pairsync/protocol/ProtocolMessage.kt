package dev.pairsync.protocol

import java.util.Collections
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
    const val PRESENCE = 5
    const val PROJECT_NAME = 6
    const val CURRENT = PROJECT_NAME
    val supportedVersions: Set<Int> = Collections.unmodifiableSet(linkedSetOf(2, 3, 4, PRESENCE, CURRENT))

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
        if (version == 2) {
            require(when (message) {
                is DocumentSnapshot -> message.baseRevision == null && message.updates.isEmpty()
                is PublishDocumentSnapshot -> message.expectedRevision == null
                is SyncPayload -> message.revision == null
                is SyncAcknowledgement -> message.revision == null
                is ProtocolError -> message.code != ProtocolErrorCode.REVISION_CONFLICT
                else -> true
            }) { "Revisioned document synchronization requires protocol v3" }
        }
        require(message !is ProjectMessage || version >= 4) { "Project sharing requires protocol v4" }
        require((message !is PresenceUpdate && message !is PresenceUpdated) || version >= ProtocolVersion.PRESENCE) {
            "Relative presence requires protocol v5"
        }
        if (version < ProtocolVersion.PROJECT_NAME) {
            require((message !is CreateSessionResponse || message.projectName == null) &&
                (message !is JoinSessionResponse || message.projectName == null)) { "Project names require protocol v6" }
        }
        if (version >= 3) {
            require(message !is DocumentSnapshot || message.baseRevision != null) { "Snapshot requires a base revision" }
            require(message !is SyncAcknowledgement || message.revision != null) { "Acknowledgement requires a revision" }
        }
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
