@file:UseSerializers(UserIdentitySerializer::class, WireIntSerializer::class)

package dev.pairsync.protocol

import dev.pairsync.core.model.UserIdentity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

internal const val CLIENT_HANDSHAKE_TYPE = "client_handshake"
internal const val SERVER_HANDSHAKE_TYPE = "server_handshake"
internal const val PROTOCOL_ERROR_TYPE = "protocol_error"

/** The supplied identity is a claim made by the client. */
@Serializable
@SerialName(CLIENT_HANDSHAKE_TYPE)
data class ClientHandshake(
    val supportedVersions: List<Int>,
    val identity: UserIdentity,
) : CorrelatedMessage {
    init {
        requireValidVersions(supportedVersions)
    }
}

@Serializable
@SerialName(SERVER_HANDSHAKE_TYPE)
data class ServerHandshake(val selectedVersion: Int) : CorrelatedMessage {
    init {
        require(selectedVersion > 0) { "selectedVersion must be positive" }
    }
}

@Serializable
@SerialName("ping")
data object Ping : CorrelatedMessage

@Serializable
@SerialName("pong")
data object Pong : CorrelatedMessage

@Serializable
enum class ProtocolErrorCode {
    @SerialName("malformed_message") MALFORMED_MESSAGE,
    @SerialName("unknown_message_type") UNKNOWN_MESSAGE_TYPE,
    @SerialName("unsupported_version") UNSUPPORTED_VERSION,
    @SerialName("invalid_request") INVALID_REQUEST,
    @SerialName("not_authorized") NOT_AUTHORIZED,
    @SerialName("session_not_found") SESSION_NOT_FOUND,
    @SerialName("document_not_found") DOCUMENT_NOT_FOUND,
    @SerialName("internal_error") INTERNAL_ERROR,
    @SerialName("resource_limit") RESOURCE_LIMIT,
    @SerialName("revision_conflict") REVISION_CONFLICT,
}

@Serializable
@SerialName(PROTOCOL_ERROR_TYPE)
data class ProtocolError(
    val code: ProtocolErrorCode,
    val message: String,
    val supportedVersions: List<Int>? = null,
) : ProtocolMessage {
    init {
        require(message.isNotBlank()) { "error message cannot be blank" }
        if (supportedVersions != null) {
            require(code == ProtocolErrorCode.UNSUPPORTED_VERSION) {
                "supportedVersions is only valid for unsupported_version errors"
            }
            requireValidVersions(supportedVersions)
        }
    }
}

private fun requireValidVersions(versions: List<Int>) {
    require(versions.isNotEmpty() && versions.all { it > 0 } && versions.toSet().size == versions.size) {
        "supportedVersions must contain distinct positive versions"
    }
}
