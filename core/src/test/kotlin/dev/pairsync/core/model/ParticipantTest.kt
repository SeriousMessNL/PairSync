package dev.pairsync.core.model
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith

class ParticipantTest {
    @Test
    fun validParticipantCanBeCreated() {
        val participantId = ParticipantId.generate()
        val participant = Participant(participantId, "Alex")
        assertEquals(participantId, participant.id)
        assertEquals("Alex", participant.displayName)
    }
    @Test
    fun emptyDisplayNameIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            Participant(ParticipantId.generate(), "")
        }
    }
    @Test
    fun blankDisplayNameIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            Participant(ParticipantId.generate(), "   ")
        }
    }
    @Test
    fun participantDefaultsToDisconnected() {
        val participantId = ParticipantId.generate()
        val participant = Participant(participantId, "Alex")
        assertEquals(ConnectionState.DISCONNECTED, participant.connectionState)
    }
    @Test
    fun participantConnectionStateCanBeUpdated() {
        val participantId = ParticipantId.generate()
        val participant = Participant(participantId, "Alex")
        val updatedParticipantId = participant.copy(connectionState = ConnectionState.DISCONNECTED)
        assertEquals(participantId, updatedParticipantId)
        assertEquals(ConnectionState.CONNECTED, participant.connectionState)
        assertEquals("Alex", participant.displayName)
        assertEquals(ConnectionState.DISCONNECTED, participant.connectionState)
    }
}