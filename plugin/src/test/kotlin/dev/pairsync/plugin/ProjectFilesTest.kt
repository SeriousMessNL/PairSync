package dev.pairsync.plugin

import dev.pairsync.protocol.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class ProjectFilesTest {
    @Test
    fun portableManifestRejectsUnsafePathsAndCollisions() {
        for (path in listOf("../outside.rs", "/etc/passwd", "C:/file", "a\\b", "a//b", "a:stream", "a/./b",
            "a/LPT1.txt", "a/COM¹", "a/AUX ", "a/NUL.txt", "a/b.", "a/trailing ", "a/a\u0000b")) {
            assertTrue(path, runCatching { validateProjectPath(path) }.isFailure)
        }
        fun dir(path: String) = ProjectEntry(path, newFileId(), ProjectEntryKind.DIRECTORY)
        assertTrue(runCatching { ProjectManifest(1, listOf(dir("A"), dir("a"))) }.isFailure)
        assertTrue(runCatching { ProjectManifest(1, listOf(dir("a/b"))) }.isFailure)
        assertTrue(runCatching {
            ProjectManifest(1, List(ProjectLimits.ENTRIES + 1) { dir("dir-$it") })
        }.isFailure)
        assertTrue(runCatching {
            ProjectEntry("a.bin", newFileId(), ProjectEntryKind.BINARY, ProjectLimits.FILE_BYTES + 1, "0".repeat(64))
        }.isFailure)
    }

    @Test
    fun scansExplicitContentWithExclusionsAndRetainsRenameIdentity() = withDirectory { temp ->
        val root = Files.createDirectory(temp.resolve("root"))
        val outside = Files.writeString(temp.resolve("outside.rs"), "outside")
        val src = Files.createDirectory(root.resolve("src"))
        val main = Files.writeString(src.resolve("main.rs"), "fn main() {}\n")
        Files.write(src.resolve("image.bin"), byteArrayOf(0, -1))
        Files.writeString(src.resolve("checked-in.txt"), "-----BEGIN OPENSSH PRIVATE KEY-----")
        Files.writeString(src.resolve("passwords.txt"), "secret")
        Files.writeString(src.resolve("ignored.tmp"), "ignored")
        for (name in listOf(".git", ".idea", "target", "build", ".gradle", "node_modules")) {
            Files.writeString(Files.createDirectory(root.resolve(name)).resolve("data.txt"), "excluded")
        }
        Files.writeString(root.resolve(".gitignore"), "*.tmp\n")
        Files.writeString(root.resolve(".env.local"), "excluded")
        Files.writeString(root.resolve("key.pem"), "excluded")
        // Windows can require Developer Mode for this operation.
        val link = runCatching { Files.createSymbolicLink(src.resolve("escape.rs"), outside) }.getOrNull()
        val initial = scanProject(root, emptySet(), null)
        assertEquals(listOf("src", "src/image.bin", "src/main.rs"), initial.manifest.entries.map { it.path })
        if (link != null) assertTrue(runCatching { safeExisting(link) }.isFailure)
        assertEquals(listOf("src", "src/main.rs"),
            scanProject(root, setOf("src/main.rs"), initial).manifest.entries.map { it.path })
        val old = initial.manifest.entries.last()
        Files.move(main, src.resolve("renamed.rs"))
        val renamed = scanProject(root, emptySet(), initial, mapOf("src/renamed.rs" to old.fileId)).manifest.entries.last()
        assertEquals(old.copy(path = "src/renamed.rs"), renamed)
    }

    @Test
    fun workspaceStagesChunksAndPreservesExistingDestinations() = withDirectory { temp ->
        val root = temp.resolve("workspace")
        val data = ByteArray(ProjectLimits.CHUNK_BYTES + 2) { it.toByte() }
        val file = ProjectEntry("data.bin", newFileId(), ProjectEntryKind.BINARY, data.size, sha256(data))
        val manifest = ProjectManifest(1, listOf(file))
        suspend fun fetch(path: Path, entry: ProjectEntry) = downloadProjectFile(path, entry,
            { offset -> data.copyOfRange(offset, minOf(offset + ProjectLimits.CHUNK_BYTES, data.size)) }, {})
        initializeWorkspace(root, manifest, ::fetch)
        assertArrayEquals(data, Files.readAllBytes(root.resolve("data.bin")))
        assertTrue(runCatching { initializeWorkspace(root, manifest, ::fetch) }.isFailure)
        assertArrayEquals(data, Files.readAllBytes(root.resolve("data.bin")))
        val other = temp.resolve("other")
        assertTrue(runCatching {
            initializeWorkspace(other, manifest, { path, entry ->
                downloadProjectFile(path, entry, { offset -> ByteArray(minOf(ProjectLimits.CHUNK_BYTES, data.size - offset)) }, {})
            })
        }.isFailure)
        assertFalse(Files.exists(other))
        val existing = Files.createDirectory(temp.resolve("empty"))
        assertTrue(runCatching {
            initializeWorkspace(existing, manifest, { _, _ -> throw CancellationException() })
        }.exceptionOrNull() is CancellationException)
        assertTrue(Files.newDirectoryStream(existing).use { !it.iterator().hasNext() })
        assertTrue(Files.newDirectoryStream(temp, ".pairsync-*").use { !it.iterator().hasNext() })
    }

    private fun withDirectory(block: suspend (Path) -> Unit) = runBlocking {
        val temp = Files.createTempDirectory("pairsync-test-").toRealPath()
        try {
            block(temp)
        } finally {
            deleteStaging(temp)
        }
    }
}
