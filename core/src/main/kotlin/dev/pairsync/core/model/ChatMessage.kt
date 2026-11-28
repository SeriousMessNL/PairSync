package dev.pairsync.core.model

import java.time.Instant

data class ChatMessage(
    val id: ChatMessageId,
    val senderId: ParticipantId,
    val text: String,
    val sentAt: Instant,
) {
    init {
        require(text.isNotBlank()) { "text cannot be blank" }
    }
}
