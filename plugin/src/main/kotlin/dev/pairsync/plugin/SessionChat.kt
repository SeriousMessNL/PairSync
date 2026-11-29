package dev.pairsync.plugin

import dev.pairsync.core.model.ChatMessage
import dev.pairsync.core.model.ChatMessageId
import dev.pairsync.core.model.Participant
import dev.pairsync.core.model.ParticipantId

internal data class ChatEntry(val message: ChatMessage, val sender: Participant)
internal data class ChatView(
    val entries: List<ChatEntry> = emptyList(),
    val unread: Int = 0,
    val sending: Boolean = false,
    val status: String = "",
    val accepted: Long = 0,
)

/** One in-memory transcript per session. Sender records survive roster changes until the transcript clears. */
internal class SessionChat(private val self: ParticipantId) {
    private val entries = ArrayDeque<ChatEntry>()
    private val seen = linkedSetOf<ChatMessageId>()
    var visible = false
        private set
    private var unread = 0

    fun receive(message: ChatMessage, sender: Participant, limit: Int): Boolean {
        if (!seen.add(message.id)) return false
        if (seen.size > 1024) seen.remove(seen.first())
        entries.addLast(ChatEntry(message, sender))
        val hidden = !visible && sender.id != self
        if (hidden) unread = (unread + 1).coerceAtMost(999)
        trim(limit)
        return hidden
    }

    fun trim(limit: Int) {
        while (entries.size > limit) entries.removeFirst()
    }

    fun setReading(value: Boolean) {
        visible = value
        if (value) unread = 0
    }

    fun clear() {
        entries.clear()
        unread = 0
    }

    fun view(previous: ChatView) = previous.copy(entries = entries.toList(), unread = unread)
}

