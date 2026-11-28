package dev.pairsync.core.model
import org.junit.jupiter.api.Test
import kotlin.test.assertNotEquals
import java.util.UUID
import kotlin.test.assertEquals


class IdentifiersTest {
    @Test
    fun generatedParticipantIdsAreDifferent() {
        val first = ParticipantId.generate()
        val second = ParticipantId.generate()
        assertNotEquals(first, second)
    }
    @Test
    fun participantIdsWithSameUuidAreEqual() {
        val uuid = UUID.randomUUID()
        val first = ParticipantId(uuid)
        val second = ParticipantId(uuid)
        assertEquals(first, second)
    }
    @Test
    fun participantIdPreservesUuid() {
        val uuid = UUID.randomUUID()
        val first = ParticipantId(uuid)
        assertEquals(uuid, first.value)
    }
    @Test
    fun generatedSessionIdsAreDifferent() {
        val first = SessionId.generate()
        val second = SessionId.generate()
        assertNotEquals(first, second)
    }
    @Test
    fun generatedProjectIdsAreDifferent() {
        val first = ProjectId.generate()
        val second = ProjectId.generate()
        assertNotEquals(first, second)
    }
    @Test
    fun generatedFileIdsAreDifferent() {
        val first = FileId.generate()
        val second = FileId.generate()
        assertNotEquals(first, second)
    }
    @Test
    fun generatedDocumentIdsAreDifferent() {
        val first = DocumentId.generate()
        val second = DocumentId.generate()
        assertNotEquals(first, second)
    }

    @Test
    fun userIdsWrapUuidsAndGenerateDistinctValues() {
        val uuid = UUID.randomUUID()
        val id = UserId(uuid)

        assertEquals(uuid, id.value)
        assertEquals(UserId(uuid), id)
        assertNotEquals(UserId.generate(), UserId.generate())
    }

    @Test
    fun chatMessageIdsWrapUuidsAndGenerateDistinctValues() {
        val uuid = UUID.randomUUID()
        val id = ChatMessageId(uuid)

        assertEquals(uuid, id.value)
        assertEquals(ChatMessageId(uuid), id)
        assertNotEquals(ChatMessageId.generate(), ChatMessageId.generate())
    }
}
