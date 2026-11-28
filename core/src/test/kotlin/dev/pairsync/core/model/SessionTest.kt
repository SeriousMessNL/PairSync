package dev.pairsync.core.model

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionTest {
    private val sessionId = SessionId.generate()
    private val projectId = ProjectId.generate()
    private val host = Participant(ParticipantId.generate(), "Alex")
    private val guest = Participant(ParticipantId.generate(), "Sam")
    private val session = Session(sessionId, projectId, host.id, mapOf(host.id to host))

    @Test
    fun validSessionCanBeCreated() {
        val (id, project, hostId, participants) = session

        assertEquals(sessionId, id)
        assertEquals(projectId, project)
        assertEquals(host.id, hostId)
        assertEquals(mapOf(host.id to host), participants)
    }

    @Test
    fun sessionRequiresHostInParticipantMap() {
        assertFailsWith<IllegalArgumentException> {
            Session(sessionId, projectId, host.id, emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            Session(sessionId, projectId, host.id, mapOf(guest.id to guest))
        }
    }

    @Test
    fun participantMapKeysMustMatchParticipantIds() {
        val wrongKey = ParticipantId.generate()

        assertFailsWith<IllegalArgumentException> {
            Session(sessionId, projectId, host.id, mapOf(host.id to guest))
        }
        assertFailsWith<IllegalArgumentException> {
            Session(sessionId, projectId, host.id, mapOf(host.id to host, wrongKey to guest))
        }
    }

    @Test
    fun findsParticipantsAndIdentifiesHost() {
        val withGuest = session.addParticipant(guest)
        val unknownId = ParticipantId.generate()

        assertEquals(host, withGuest.getParticipant(host.id))
        assertEquals(guest, withGuest.getParticipant(guest.id))
        assertTrue(withGuest.hasParticipant(host.id))
        assertTrue(withGuest.hasParticipant(guest.id))
        assertNull(withGuest.getParticipant(unknownId))
        assertFalse(withGuest.hasParticipant(unknownId))
        assertTrue(withGuest.isHost(host.id))
        assertFalse(withGuest.isHost(guest.id))
        assertFalse(withGuest.isHost(unknownId))
    }

    @Test
    fun addingParticipantReturnsNewSession() {
        val sameNameGuest = guest.copy(displayName = host.displayName)
        val result = session.addParticipant(sameNameGuest)

        assertNotSame(session, result)
        assertEquals(sessionId, result.id)
        assertEquals(projectId, result.projectId)
        assertEquals(host.id, result.hostId)
        assertEquals(mapOf(host.id to host, guest.id to sameNameGuest), result.participants)
        assertEquals(mapOf(host.id to host), session.participants)
    }

    @Test
    fun addingDuplicateParticipantIdIsRejected() {
        val withGuest = session.addParticipant(guest)

        assertFailsWith<IllegalArgumentException> { withGuest.addParticipant(guest) }
        assertFailsWith<IllegalArgumentException> {
            withGuest.addParticipant(guest.copy(displayName = "Another name"))
        }
        assertFailsWith<IllegalArgumentException> { withGuest.addParticipant(host) }
        assertEquals(mapOf(host.id to host, guest.id to guest), withGuest.participants)
    }

    @Test
    fun removingGuestReturnsNewSession() {
        val withGuest = session.addParticipant(guest)
        val result = withGuest.removeParticipant(guest.id)

        assertNotSame(withGuest, result)
        assertEquals(session, result)
        assertEquals(mapOf(host.id to host, guest.id to guest), withGuest.participants)
    }

    @Test
    fun removingHostIsRejected() {
        val withGuest = session.addParticipant(guest)

        assertFailsWith<IllegalArgumentException> { withGuest.removeParticipant(host.id) }
        assertEquals(host, withGuest.getParticipant(host.id))
    }

    @Test
    fun removingUnknownParticipantIsRejected() {
        assertFailsWith<IllegalArgumentException> { session.removeParticipant(guest.id) }
        assertEquals(mapOf(host.id to host), session.participants)
    }

    @Test
    fun updatingGuestReplacesOnlyThatParticipantInNewSession() {
        val withGuest = session.addParticipant(guest)
        val updatedGuest = guest.copy(displayName = "Sam Lee", connectionState = ConnectionState.CONNECTED)
        val result = withGuest.updateParticipant(updatedGuest)

        assertNotSame(withGuest, result)
        assertEquals(sessionId, result.id)
        assertEquals(projectId, result.projectId)
        assertEquals(host.id, result.hostId)
        assertEquals(mapOf(host.id to host, guest.id to updatedGuest), result.participants)
        assertEquals(guest, withGuest.getParticipant(guest.id))
    }

    @Test
    fun updatingHostKeepsHostRole() {
        val updatedHost = host.copy(connectionState = ConnectionState.RECONNECTING)
        val result = session.updateParticipant(updatedHost)

        assertTrue(result.isHost(host.id))
        assertEquals(updatedHost, result.getParticipant(host.id))
        assertEquals(host, session.getParticipant(host.id))
    }

    @Test
    fun updatingUnknownParticipantIsRejected() {
        assertFailsWith<IllegalArgumentException> { session.updateParticipant(guest) }
        assertEquals(mapOf(host.id to host), session.participants)
    }

    @Test
    fun constructorTakesSnapshotOfMutableInput() {
        val input = linkedMapOf(host.id to host, guest.id to guest)
        val fromMutableMap = Session(sessionId, projectId, host.id, input)

        input.clear()

        assertEquals(mapOf(host.id to host, guest.id to guest), fromMutableMap.participants)
        assertEquals(listOf(host.id, guest.id), fromMutableMap.participants.keys.toList())
    }

    @Test
    fun exposedParticipantMapAndItsViewsRejectMutation() {
        val withGuest = session.addParticipant(guest)
        val exposed = withGuest.participants as MutableMap<ParticipantId, Participant>

        assertFailsWith<UnsupportedOperationException> { exposed.remove(host.id) }
        assertFailsWith<UnsupportedOperationException> { exposed.keys.remove(host.id) }
        assertFailsWith<UnsupportedOperationException> { exposed.values.remove(guest) }
        val iterator = exposed.entries.iterator()
        val entry = iterator.next()
        assertFailsWith<UnsupportedOperationException> { iterator.remove() }
        assertFailsWith<UnsupportedOperationException> { entry.setValue(guest) }
        assertEquals(mapOf(host.id to host, guest.id to guest), withGuest.participants)
    }

    @Test
    fun copyTakesSnapshotOfReplacementMap() {
        val input = mutableMapOf(host.id to host, guest.id to guest)
        val copy = session.copy(participants = input)

        input.remove(host.id)

        assertEquals(mapOf(host.id to host, guest.id to guest), copy.participants)
        assertEquals(mapOf(host.id to host), session.participants)
    }

    @Test
    fun copyValidatesHostAndParticipantKeys() {
        assertFailsWith<IllegalArgumentException> { session.copy(hostId = guest.id) }
        assertFailsWith<IllegalArgumentException> { session.copy(participants = mapOf(host.id to guest)) }
    }

    @Test
    fun equalSessionsHaveEqualHashCodesRegardlessOfParticipantOrder() {
        val withGuest = session.addParticipant(guest)
        val reversed = withGuest.copy(participants = mapOf(guest.id to guest, host.id to host))

        assertNotSame(withGuest, withGuest.copy())
        assertEquals(withGuest, withGuest.copy())
        assertEquals(withGuest, reversed)
        assertEquals(withGuest.hashCode(), reversed.hashCode())
        assertNotEquals(withGuest, withGuest.copy(id = SessionId.generate()))
        assertNotEquals(withGuest, withGuest.copy(projectId = ProjectId.generate()))
        assertNotEquals(withGuest, withGuest.copy(hostId = guest.id))
        assertNotEquals(withGuest, session)
    }
}
