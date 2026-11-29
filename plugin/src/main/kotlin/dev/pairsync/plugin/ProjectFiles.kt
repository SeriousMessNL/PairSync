package dev.pairsync.plugin

import dev.pairsync.protocol.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import kotlin.io.path.useLines

internal fun newFileId(): String = UUID.randomUUID().toString()

internal fun isSharingExcluded(path: String, exclusions: Set<String>) =
    exclusions.any { path.equals(it, ignoreCase = true) || path.startsWith("$it/", ignoreCase = true) }

internal fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)

internal fun safeExisting(path: Path): BasicFileAttributes {
    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    require(!attributes.isSymbolicLink && !attributes.isOther && path.toRealPath() == path) {
        "Unsafe link or redirected workspace path"
    }
    return attributes
}

internal fun resolveProjectPath(root: Path, relative: String): Path {
    validateProjectPath(relative)
    var result = root
    require(safeExisting(root).isDirectory)
    for (part in relative.split('/').dropLast(1)) {
        result = result.resolve(part)
        require(safeExisting(result).isDirectory) { "Missing workspace parent directory" }
    }
    return result.resolve(relative.substringAfterLast('/'))
}

private val excludedNames = setOf("target", "build", "out", "dist", "node_modules", "vendor", "deps",
    "cache", "caches", "__pycache__", "env", "venv", "bower_components", "secrets", "credentials", "private", "keystore", "id_rsa", "id_dsa",
    "id_ed25519", "id_ecdsa", "cargo_home", "gradle", "coverage", "generated", "tmp", "temp")
private val excludedExtensions = setOf("pem", "key", "ppk", "pfx", "p12", "jks", "keystore", "kdbx",
    "env", "der", "p8", "p7b", "class", "o", "obj", "exe", "dll", "so", "dylib", "jar", "log", "iml")
private val textExtensions = setOf("rs", "toml", "lock", "md", "txt", "json", "yaml", "yml", "xml", "html",
    "css", "js", "ts", "kt", "kts", "java", "py", "c", "cc", "cpp", "h", "hpp", "go", "sql", "sh", "ps1",
    "bat", "cmd", "ini", "cfg", "properties", "gradle")

private fun secretBytes(bytes: ByteArray): Boolean {
    val text = bytes.decodeToString()
    return "PRIVATE KEY-----" in text || "PuTTY-User-Key-File-" in text
}

private fun excluded(name: String): Boolean {
    val lower = name.lowercase(Locale.ROOT)
    return lower.startsWith('.') || lower in excludedNames || lower.substringAfterLast('.') in excludedExtensions ||
        lower.startsWith("env.") || "credential" in lower || "secret" in lower || "private_key" in lower ||
        "password" in lower || lower.startsWith("access_token") || lower.startsWith("api_key")
}

private fun textKind(path: String, bytes: ByteArray): ProjectEntryKind {
    val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
    if (bytes.size > ProjectLimits.TEXT_BYTES ||
        (name.substringAfterLast('.') !in textExtensions && name !in setOf("license", "readme", "makefile"))
    ) return ProjectEntryKind.BINARY
    val text = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
    } catch (_: CharacterCodingException) {
        return ProjectEntryKind.BINARY
    }
    return if (text.none { it.isISOControl() && it !in "\r\n\t" }) ProjectEntryKind.TEXT else ProjectEntryKind.BINARY
}

internal data class ProjectSnapshot(
    val manifest: ProjectManifest,
    val contents: Map<String, ByteArray>,
    val identities: Map<String, Any>,
)

internal suspend fun scanProject(root: Path, includes: Set<String>, previous: ProjectSnapshot?,
    knownPaths: Map<String, String> = emptyMap(),
    legacyIds: Map<String, dev.pairsync.core.model.DocumentId> = emptyMap(),
    excludedPaths: Set<String> = emptySet(),
): ProjectSnapshot {
    require(safeExisting(root).isDirectory)
    includes.forEach { validateProjectPath(it) }
    // Root .gitignore covers common globs. Exclusions always win over negation.
    val ignoreFile = root.resolve(".gitignore")
    val ignores = if (Files.isRegularFile(ignoreFile, NOFOLLOW_LINKS) &&
        safeExisting(ignoreFile).size() <= 32 * 1024
    ) ignoreFile.useLines { lines ->
        lines.take(256).mapNotNull { raw ->
            val rule = raw.trim().trimEnd('/')
            if (rule.isEmpty() || rule.startsWith('#') || rule.startsWith('!')) null
            else runCatching { root.fileSystem.getPathMatcher("glob:${rule.trimStart('/')}") }
                .getOrNull()?.let { matcher -> (rule.startsWith('/') || '/' in rule) to matcher }
        }.toList()
    } else emptyList()

    data class Candidate(val path: String, val kind: ProjectEntryKind, val data: ByteArray?, val key: Any?) {
        val hash = data?.let(::sha256)
    }

    val candidates = mutableListOf<Candidate>()
    var visited = 0
    var total = 0L
    suspend fun walk(directory: Path, prefix: String) {
        Files.newDirectoryStream(directory).use { children ->
            for (child in children) {
                currentCoroutineContext().ensureActive()
                require(++visited <= 10_000) { "Project scan limit reached. Select a smaller set of paths." }
                val name = child.fileName.toString()
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                if (excluded(name) || isSharingExcluded(path, excludedPaths) || includes.isNotEmpty() && includes.none {
                        path == it || path.startsWith("$it/") || it.startsWith("$path/")
                    }
                ) continue
                if (ignores.any { (anchored, matcher) -> matcher.matches(Path.of(if (anchored) path else name)) }) continue
                if (runCatching { validateProjectPath(path) }.isFailure) continue
                val attributes = try { safeExisting(child) } catch (_: IllegalArgumentException) { continue }
                if (attributes.isDirectory) {
                    candidates.add(Candidate(path, ProjectEntryKind.DIRECTORY, null, attributes.fileKey()))
                    walk(child, path)
                } else if (attributes.isRegularFile && attributes.size() <= ProjectLimits.FILE_BYTES) {
                    val bytes = Files.newInputStream(child, READ, NOFOLLOW_LINKS).use {
                        it.readNBytes(ProjectLimits.FILE_BYTES + 1)
                    }
                    val after = safeExisting(child)
                    require(after.size() == bytes.size.toLong() && bytes.size <= ProjectLimits.FILE_BYTES &&
                        after.lastModifiedTime() == attributes.lastModifiedTime() && after.fileKey() == attributes.fileKey()
                    ) { "Project changed during scanning. Scan again." }
                    if (secretBytes(bytes)) continue
                    total += bytes.size
                    require(total <= ProjectLimits.TOTAL_BYTES) { "Shared project exceeds the total size limit" }
                    candidates.add(Candidate(path, textKind(path, bytes), bytes, attributes.fileKey()))
                }
                require(candidates.size <= ProjectLimits.ENTRIES) { "Too many entries. Select a smaller set of paths." }
            }
        }
    }
    walk(root, "")
    require(includes.all { include -> candidates.any { it.path == include } }) {
        "A selected path is missing, excluded or unsafe"
    }
    val old = previous?.manifest?.entries.orEmpty()
    val oldAtPath = old.associateBy { it.path }
    val oldById = old.associateBy { it.fileId }
    val occupied = candidates.mapTo(hashSetOf()) { it.path }
    val claimed = hashSetOf<String>()
    val content = mutableMapOf<String, ByteArray>()
    val identities = mutableMapOf<String, Any>()
    val entries = candidates.sortedBy { it.path }.map { item ->
        val byPath = oldAtPath[item.path]?.takeIf { it.kind == item.kind }
        // Preserve identity through a VFS rename or an unambiguous filesystem identity.
        val movedInVfs = oldById[knownPaths[item.path]]?.takeIf { it.kind == item.kind && it.path !in occupied }
        val moved = if (byPath == null) movedInVfs ?: old.filter {
            it.path !in occupied && it.kind == item.kind && item.key != null &&
                previous?.identities?.get(it.fileId) == item.key && candidates.count { it.key == item.key } == 1
        }.singleOrNull() else null
        val retained = (byPath ?: moved)?.takeIf { claimed.add(it.fileId) }
        val id = retained?.fileId ?: newFileId()
        item.data?.let { content[id] = it }
        item.key?.let { identities[id] = it }
        ProjectEntry(item.path, id, item.kind, item.data?.size ?: 0, item.hash,
            if (item.kind == ProjectEntryKind.TEXT) retained?.documentId ?: legacyIds[item.path] ?: dev.pairsync.core.model.DocumentId.generate() else null)
    }
    val revision = Math.incrementExact(previous?.manifest?.revision ?: 0)
    return ProjectSnapshot(ProjectManifest(revision, entries), content, identities)
}

internal suspend fun downloadProjectFile(
    path: Path, entry: ProjectEntry,
    chunk: suspend (Int) -> ByteArray,
    progress: (Int) -> Unit,
) {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newOutputStream(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { output ->
        var offset = 0
        while (offset < entry.bytes) {
            currentCoroutineContext().ensureActive()
            val data = chunk(offset)
            check(data.size == minOf(ProjectLimits.CHUNK_BYTES, entry.bytes - offset)) { "Invalid transfer chunk length" }
            output.write(data)
            digest.update(data)
            offset += data.size
            progress(data.size)
        }
        check(hex(digest.digest()) == entry.sha256) { "Transferred file failed integrity verification" }
    }
}

internal fun destination(root: Path): Boolean {
    val parent = checkNotNull(root.parent) { "Choose a workspace below an existing directory" }
    require(safeExisting(parent).isDirectory)
    if (Files.notExists(root, NOFOLLOW_LINKS)) return false
    require(safeExisting(root).isDirectory && Files.newDirectoryStream(root).use { !it.iterator().hasNext() }) {
        "Choose an empty or new workspace directory"
    }
    return true
}

internal fun ensureAvailable(path: Path) {
    val key = projectPathKey(path.fileName.toString())
    require(Files.newDirectoryStream(path.parent).use { children ->
        children.none { projectPathKey(it.fileName.toString()) == key }
    }) { "A local file or directory conflicts with the shared path" }
}

internal fun deleteStaging(stage: Path) {
    Files.walk(stage).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

internal fun installWorkspace(stage: Path, root: Path) {
    val existed = destination(root)
    if (existed) Files.delete(root) else ensureAvailable(root)
    try {
        Files.move(stage, root)
    } catch (error: IOException) {
        if (existed) runCatching { Files.createDirectory(root) }
        throw error
    }
}
