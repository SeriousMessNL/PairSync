package dev.pairsync.core.model

import java.time.Instant
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class ChatMessageTest {
    private val messageId = ChatMessageId.generate()
    private val senderId = ParticipantId.generate()
    private val sentAt = Instant.parse("2026-01-02T03:04:05.123456789Z")

    @Test
    fun messagePreservesAuthorTextAndTimestamp() {
        val text = " Hi 👋\nReady to pair? "
        val message = ChatMessage(messageId, senderId, text, sentAt)

        assertEquals(messageId, message.id)
        assertEquals(senderId, message.senderId)
        assertEquals(text, message.text)
        assertEquals(sentAt, message.sentAt)
        assertEquals(ChatMessage(messageId, senderId, text, sentAt), message)
        assertNotEquals(ChatMessage(ChatMessageId.generate(), senderId, text, sentAt), message)
    }

    @Test
    fun blankMessagesAreRejectedOnConstructionAndCopy() {
        for (text in listOf("", " \t\r\n")) {
            assertFailsWith<IllegalArgumentException> { ChatMessage(messageId, senderId, text, sentAt) }
        }

        val message = ChatMessage(messageId, senderId, "Hello", sentAt)
        assertFailsWith<IllegalArgumentException> { message.copy(text = "\n") }
    }
}
