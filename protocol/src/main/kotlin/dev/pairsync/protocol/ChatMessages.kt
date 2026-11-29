@file:UseSerializers(SessionIdSerializer::class, ChatMessageSerializer::class)

package dev.pairsync.protocol

import dev.pairsync.core.model.ChatMessage
import dev.pairsync.core.model.SessionId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

const val MAX_CHAT_UNITS = 4_000

@Serializable
@SerialName("chat_submit")
data class ChatSubmit(val sessionId: SessionId, val text: String) : CorrelatedMessage {
    init {
        require(text.isNotBlank()) { "text cannot be blank" }
    }
}

@Serializable
@SerialName("chat_broadcast")
data class ChatBroadcast(val sessionId: SessionId, val message: ChatMessage) : ProtocolMessage
