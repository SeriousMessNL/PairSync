package dev.pairsync.plugin

import dev.pairsync.core.model.*
import dev.pairsync.sync.session.DocumentPhase
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class SessionChatTest {
    private val self = Participant(ParticipantId.generate(), "Self")
    private val peer = Participant(ParticipantId.generate(), "Peer")
    private val session = Session(SessionId.generate(), ProjectId.generate(), self.id, mapOf(self.id to self))
    private fun message(sender: Participant, text: String = "hello\n<plain text>") =
        ChatMessage(ChatMessageId.generate(), sender.id, text, Instant.EPOCH)

    @Test fun transcriptDeduplicatesBoundsHistoryAndCountsHiddenMessages() {
        val chat = SessionChat(self.id)
        val received = message(peer)
        assertTrue(chat.receive(received, peer, 25))
        assertFalse(chat.receive(received, peer, 25))
        assertFalse(chat.receive(message(self), self, 25))
        assertEquals(1, chat.view(ChatView()).unread)
        assertEquals(received.text, chat.view(ChatView()).entries.first().message.text)
        chat.setReading(true)
        repeat(30) { assertFalse(chat.receive(message(peer), peer, 25)) }
        assertEquals(25, chat.view(ChatView()).entries.size)
        assertEquals(0, chat.view(ChatView()).unread)
        chat.setReading(false)
        assertTrue(chat.receive(message(peer), peer, 25))
        chat.clear()
        assertEquals(ChatView(), chat.view(ChatView()))
        assertFalse(chat.receive(received, peer, 25))
    }

    @Test fun synchronizationSummaryNeverReportsPendingDocumentsAsCurrent() {
        assertEquals("Disconnected", CollaborationView().syncSummary())
        val connected = CollaborationView(session = session)
        assertEquals("No attached documents", connected.syncSummary())
        val path = "src/main.rs"
        val pending = connected.copy(sync = mapOf(path to DocumentProgress(DocumentPhase.READY, 2)))
        assertEquals("2 pending updates", pending.syncSummary())
        val recovering = connected.copy(sync = mapOf(path to DocumentProgress(DocumentPhase.RECOVERING)))
        assertEquals("Synchronizing…", recovering.syncSummary())
        val failed = connected.copy(sync = mapOf(path to DocumentProgress(DocumentPhase.RECOVERY_REQUIRED)))
        assertEquals("Out of sync", failed.syncSummary())
        val synced = connected.copy(sync = mapOf(path to DocumentProgress(DocumentPhase.READY)))
        assertEquals("All attached documents synchronized", synced.syncSummary())
    }
}

