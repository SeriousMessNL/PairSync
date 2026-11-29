package dev.pairsync.plugin

import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.pairsync.protocol.*
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

internal class GuestWorkspace(
    private val project: Project,
    val root: Path,
    initial: ProjectManifest,
) {
    private val installed = initial.entries.associateByTo(linkedMapOf()) { it.path }
    var revision = initial.revision
        private set

    fun entry(path: String): ProjectEntry? = installed[path]

    fun downloadSize(manifest: ProjectManifest): Int {
        val knownIds = installed.values.mapTo(hashSetOf()) { it.fileId }
        return manifest.entries.filter { it.fileId !in knownIds }.sumOf { it.bytes }
    }

    suspend fun apply(
        manifest: ProjectManifest,
        download: suspend (Path, ProjectEntry) -> Unit,
        checkRevision: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        val before = installed.values.toList()
        val wanted = manifest.entries.associateBy { it.path }
        val oldById = before.associateBy { it.fileId }
        val newById = manifest.entries.associateBy { it.fileId }
        val additions = manifest.entries.filter { it.kind != ProjectEntryKind.DIRECTORY && it.fileId !in oldById }
        val removals = before.filter { it.kind != ProjectEntryKind.DIRECTORY && it.fileId !in newById }
        require(before.size + manifest.entries.count { it.path !in installed } <= 2 * ProjectLimits.ENTRIES &&
            before.sumOf { it.bytes.toLong() } + additions.sumOf { it.bytes.toLong() } <= 2L * ProjectLimits.TOTAL_BYTES
        ) { "Resolve local workspace conflicts before applying a larger update" }
        val stage = Files.createTempDirectory(root.parent, ".pairsync-update-")
        try {
            for (entry in additions) download(stage.resolve(entry.fileId), entry)
            val deleted = removals.associateWith { entry ->
                val path = resolveProjectPath(root, entry.path)
                val stamp = safeExisting(path)
                require(stamp.isRegularFile && stamp.size() == entry.bytes.toLong()) {
                    "Local changes prevent removing ${entry.path}"
                }
                val bytes = Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes(entry.bytes + 1) }
                require(sha256(bytes) == entry.sha256) { "Local changes prevent removing ${entry.path}" }
                stamp
            }
            for (entry in manifest.entries.filter { it.kind == ProjectEntryKind.DIRECTORY }) {
                mutate {
                    checkRevision()
                    val existing = installed[entry.path]
                    if (existing?.kind == ProjectEntryKind.DIRECTORY) return@mutate
                    val path = resolveProjectPath(root, entry.path)
                    ensureAvailable(path)
                    Files.createDirectory(path)
                    installed[entry.path] = entry
                }
            }
            for (entry in manifest.entries.filter { it.kind != ProjectEntryKind.DIRECTORY }) {
                val old = oldById[entry.fileId]
                if (old?.path == entry.path) continue
                mutate {
                    checkRevision()
                    val target = resolveProjectPath(root, entry.path)
                    if (old == null) {
                        ensureAvailable(target)
                        Files.move(stage.resolve(entry.fileId), target)
                        installed[entry.path] = entry
                    } else {
                        val source = resolveProjectPath(root, old.path)
                        require(safeExisting(source).isRegularFile)
                        requireClosed(source, old.path)
                        ensureAvailable(target)
                        Files.move(source, target)
                        installed.remove(old.path)
                        installed[entry.path] = old.copy(path = entry.path)
                    }
                }
            }
            for ((entry, stamp) in deleted) {
                mutate {
                    checkRevision()
                    val path = resolveProjectPath(root, entry.path)
                    requireClosed(path, entry.path)
                    val now = safeExisting(path)
                    require(now.isRegularFile && now.size() == stamp.size() && now.fileKey() == stamp.fileKey() &&
                        now.lastModifiedTime() == stamp.lastModifiedTime()) { "Local changes prevent removing ${entry.path}" }
                    Files.delete(path)
                    installed.remove(entry.path)
                }
            }
            for (entry in before.asReversed()) {
                if (entry.kind != ProjectEntryKind.DIRECTORY || wanted[entry.path]?.kind == ProjectEntryKind.DIRECTORY) continue
                mutate {
                    checkRevision()
                    val path = resolveProjectPath(root, entry.path)
                    require(safeExisting(path).isDirectory)
                    Files.delete(path) // Fails if the guest added anything here.
                    installed.remove(entry.path)
                }
            }
            withContext(Dispatchers.EDT) {
                checkRevision()
                revision = manifest.revision
            }
        } finally {
            try {
                deleteStaging(stage)
            } finally {
                LocalFileSystem.getInstance().refreshNioFiles(listOf(root), true, true, null)
            }
        }
    }

    private suspend fun mutate(action: () -> Unit) = withContext(Dispatchers.EDT) {
        WriteCommandAction.writeCommandAction(project).withName("Apply PairSync project change").run<RuntimeException> {
            action()
        }
    }

    private fun requireClosed(path: Path, relative: String) {
        val file = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return
        val documents = FileDocumentManager.getInstance()
        val cached = documents.getCachedDocument(file)
        require(!FileEditorManager.getInstance(project).isFileOpen(file) &&
            (cached == null || !documents.isDocumentUnsaved(cached))) {
            "Close ${relative} and resolve any unsaved changes before applying project changes"
        }
    }
}

internal suspend fun initializeWorkspace(
    root: Path,
    manifest: ProjectManifest,
    download: suspend (Path, ProjectEntry) -> Unit,
    checkCurrent: suspend () -> Unit = {},
) = withContext(Dispatchers.IO) {
    destination(root)
    val stage = Files.createTempDirectory(root.parent, ".pairsync-workspace-")
    try {
        for (entry in manifest.entries) {
            ensureActive()
            val path = resolveProjectPath(stage, entry.path)
            if (entry.kind == ProjectEntryKind.DIRECTORY) Files.createDirectory(path)
            else download(path, entry)
        }
        checkCurrent()
        ensureActive()
        installWorkspace(stage, root)
    } finally {
        if (Files.exists(stage, NOFOLLOW_LINKS)) deleteStaging(stage)
    }
}
