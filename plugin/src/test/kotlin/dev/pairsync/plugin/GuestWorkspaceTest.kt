package dev.pairsync.plugin

import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.pairsync.protocol.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

class GuestWorkspaceTest : BasePlatformTestCase() {
    override fun runInDispatchThread() = false

    fun testCreateMoveRenameDeleteAndKeepLocalConflicts() = runBlocking {
        val root = Files.createTempDirectory("pairsync-structure-").toRealPath()
        try {
            val data = byteArrayOf(7)
            val original = ProjectEntry("old.bin", newFileId(), ProjectEntryKind.BINARY, data.size, sha256(data))
            val initial = ProjectManifest(1, listOf(original))
            Files.write(root.resolve(original.path), data)
            val workspace = GuestWorkspace(project, root, initial)
            val directory = ProjectEntry("src", newFileId(), ProjectEntryKind.DIRECTORY)
            val moved = original.copy(path = "src/moved.bin")
            val added = original.copy(path = "new.bin", fileId = newFileId())
            val second = ProjectManifest(2, listOf(added, directory, moved))
            suspend fun download(path: Path, entry: ProjectEntry) = downloadProjectFile(path, entry, { data }, {})
            val collision = Files.writeString(root.resolve("NEW.BIN"), "local copy")
            assertTrue(runCatching { workspace.apply(second, ::download) {} }.isFailure)
            assertEquals("local copy", Files.readString(collision))
            Files.delete(collision)
            workspace.apply(second, ::download) {}
            assertEquals(2, workspace.revision)
            assertFalse(Files.exists(root.resolve(original.path)))
            assertEquals(7, Files.readAllBytes(root.resolve(moved.path)).single().toInt())
            assertTrue(Files.isRegularFile(root.resolve(added.path)))
            val third = ProjectManifest(3, listOf(directory))
            val local = root.resolve(moved.path)
            Files.write(local, byteArrayOf(9))
            assertTrue(runCatching { workspace.apply(third, ::download) {} }.isFailure)
            assertEquals(9, Files.readAllBytes(local).single().toInt())
            Files.write(local, data)
            workspace.apply(third, ::download) {}
            workspace.apply(ProjectManifest(4, emptyList()), ::download) {}
            assertTrue(Files.newDirectoryStream(root).use { !it.iterator().hasNext() })
        } finally {
            deleteStaging(root)
        }
    }

    fun testUnsavedCachedDocumentPreventsStructuralDeletion() = runBlocking {
        val root = Files.createTempDirectory("pairsync-unsaved-").toRealPath()
        try {
            val path = Files.writeString(root.resolve("main.txt"), "disk")
            val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            val entry = ProjectEntry("main.txt", newFileId(), ProjectEntryKind.BINARY, 4, sha256("disk".encodeToByteArray()))
            val workspace = GuestWorkspace(project, root, ProjectManifest(1, listOf(entry)))
            val document = withContext(Dispatchers.EDT) {
                checkNotNull(FileDocumentManager.getInstance().getDocument(file)).also {
                    WriteCommandAction.runWriteCommandAction(project) { it.setText("unsaved") }
                }
            }
            try {
                assertTrue(runCatching { workspace.apply(ProjectManifest(2, emptyList()), { _, _ -> error("download") }) {} }.isFailure)
                assertEquals("disk", Files.readString(path))
                assertEquals("unsaved", document.immutableCharSequence.toString())
            } finally {
                withContext(Dispatchers.EDT) {
                    WriteCommandAction.runWriteCommandAction(project) { document.setText("disk") }
                    FileDocumentManager.getInstance().saveDocument(document)
                }
            }
        } finally {
            deleteStaging(root)
        }
    }
}
