package dev.pairsync.core.model

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SharedFileTest {
    private val fileId = FileId.generate()
    private val projectId = ProjectId.generate()

    @Test
    fun filePreservesIdsAndProjectRelativePath() {
        val rootFile = SharedFile(fileId, projectId, "Cargo.toml")
        val nestedFile = SharedFile(fileId, projectId, "src/équipe demo/main.rs")
        val hiddenFile = SharedFile(fileId, projectId, ".gitignore")

        assertEquals(fileId, rootFile.id)
        assertEquals(projectId, rootFile.projectId)
        assertEquals("Cargo.toml", rootFile.relativePath)
        assertEquals("src/équipe demo/main.rs", nestedFile.relativePath)
        assertEquals(".gitignore", hiddenFile.relativePath)
        assertEquals(SharedFile(fileId, projectId, "Cargo.toml"), rootFile)
    }

    @Test
    fun rejectsBlankAbsoluteAndNonCanonicalPaths() {
        val invalidPaths = listOf(
            "", " \t", "/src/main.rs", "//server/share/main.rs", "C:/src/main.rs",
            "c:main.rs", "src\\main.rs", "src//main.rs", "src/main.rs/",
            ".", "..", "./main.rs", "../main.rs", "src/./main.rs", "src/../main.rs", "src/\u0000.rs",
        )

        for (path in invalidPaths) {
            assertFailsWith<IllegalArgumentException>("Accepted invalid path: " + path) {
                SharedFile(fileId, projectId, path)
            }
        }
    }

    @Test
    fun copyingFileCanMoveItWithinItsProjectWithoutChangingId() {
        val original = SharedFile(fileId, projectId, "src/main.rs")
        val moved = original.copy(relativePath = "src/bin/main.rs")

        assertEquals(fileId, moved.id)
        assertEquals(projectId, moved.projectId)
        assertEquals("src/bin/main.rs", moved.relativePath)
        assertEquals("src/main.rs", original.relativePath)
        assertFailsWith<IllegalArgumentException> { original.copy(relativePath = "../main.rs") }
    }
}
