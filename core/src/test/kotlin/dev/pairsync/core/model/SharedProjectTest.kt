package dev.pairsync.core.model

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class SharedProjectTest {
    private val projectId = ProjectId.generate()

    @Test
    fun projectPreservesIdAndName() {
        val project = SharedProject(projectId, "PairSync Demo")

        assertEquals(projectId, project.id)
        assertEquals("PairSync Demo", project.name)
        assertEquals(SharedProject(projectId, "PairSync Demo"), project)
        assertNotEquals(SharedProject(ProjectId.generate(), project.name), project)
    }

    @Test
    fun blankProjectNamesAreRejected() {
        for (name in listOf("", " \t\n")) {
            assertFailsWith<IllegalArgumentException> { SharedProject(projectId, name) }
        }
    }

    @Test
    fun copyingProjectCanRenameItWithoutChangingId() {
        val original = SharedProject(projectId, "PairSync")
        val renamed = original.copy(name = "PairSync Demo")

        assertEquals(projectId, renamed.id)
        assertEquals("PairSync Demo", renamed.name)
        assertEquals("PairSync", original.name)
        assertFailsWith<IllegalArgumentException> { original.copy(name = "") }
    }
}
