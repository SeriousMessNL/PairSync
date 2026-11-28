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
        val updatedParticipant = participant.copy(connectionState = ConnectionState.CONNECTED)
        assertEquals(participant.id, updatedParticipant.id)
        assertEquals(participant.displayName, updatedParticipant.displayName)
        assertEquals(ConnectionState.CONNECTED, updatedParticipant.connectionState)
        assertEquals(ConnectionState.DISCONNECTED, participant.connectionState)
    }
}