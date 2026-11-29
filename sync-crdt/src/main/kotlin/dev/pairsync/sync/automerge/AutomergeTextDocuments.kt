package dev.pairsync.sync.automerge

import dev.pairsync.core.model.DocumentId
import dev.pairsync.sync.*
import java.io.ByteArrayOutputStream
import java.util.HexFormat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.automerge.AmValue
import org.automerge.Cursor
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType

data class ReplicaLimits(
    val maxTextUnits: Int = 1_000_000,
    val maxChangeBytes: Int = 4 * 1024 * 1024,
    val maxHistoryBytes: Int = 8 * 1024 * 1024,
    val maxChanges: Int = 32_768,
    val maxPendingChanges: Int = 64,
    val maxPendingBytes: Int = 512 * 1024,
    val maxDependenciesPerChange: Int = 256,
) {
    init {
        require(listOf(maxTextUnits, maxChangeBytes, maxHistoryBytes, maxChanges, maxPendingChanges,
            maxPendingBytes, maxDependenciesPerChange).all { it > 0 })
    }
}

class AutomergeTextDocuments internal constructor(
    private val limits: ReplicaLimits,
    private val actorIds: (() -> ByteArray)?,
) : TextDocumentFactory {
    @JvmOverloads
    constructor(limits: ReplicaLimits = ReplicaLimits()) : this(limits, null)

    private fun newDocument(): Document = actorIds?.let { Document(it()) } ?: Document()

    override fun create(id: DocumentId, initialText: String): TextDocument = withNativeLoader {
        checkTextLength(initialText.length.toLong(), limits)
        require(initialText.validUnicode()) { "Unpaired UTF-16 surrogate" }
        val doc = newDocument()
        try {
            doc.startTransaction().use { tx ->
                tx.set(ObjectId.ROOT, "documentId", id.value.toString())
                val body = tx.set(ObjectId.ROOT, "text", ObjectType.TEXT)
                if (initialText.isNotEmpty()) tx.spliceText(body, 0, 0, initialText)
                tx.commit()
            }
            val bytes = doc.encodeChangesSince(emptyArray())
            checkHistory(bytes.size.toLong(), 1, limits)
            val genesis = ChangeChunk.readAll(bytes, limits, maxChunks = 1)
            return Replica(id, doc, doc.bodyId(id), genesis, limits, ChangeOrigin.INITIAL)
        } catch (error: Throwable) {
            doc.free()
            throw error
        }
    }

    override fun restore(id: DocumentId, snapshot: SyncBytes): TextDocument = withNativeLoader {
        checkHistory(snapshot.size.toLong(), 0, limits)
        val bytes = snapshot.toByteArray()
        val chunks = ChangeChunk.readAll(bytes, limits)
        val seen = mutableSetOf<String>()
        val heads = mutableSetOf<String>()
        for (chunk in chunks) {
            if (chunk.dependencies.isEmpty() != seen.isEmpty() || !seen.containsAll(chunk.dependencies) ||
                !seen.add(chunk.hash)
            ) throw InvalidSyncData("Snapshot requires one complete, ordered history")
            heads.removeAll(chunk.dependencies)
            heads.add(chunk.hash)
        }
        val doc = newDocument()
        try {
            // Bind the text object to the genesis even when restoring a multi-change checkpoint.
            val genesis = chunks.first()
            nativeRead { doc.applyEncodedChanges(genesis.bytes) }
            val body = doc.bodyId(id)
            if (chunks.size > 1) nativeRead { doc.applyEncodedChanges(bytes.copyOfRange(genesis.bytes.size, bytes.size)) }
            if (doc.headHashes() != heads) throw InvalidSyncData("Incomplete snapshot")
            return Replica(id, doc, body, chunks, limits, ChangeOrigin.RESTORED)
        } catch (error: Throwable) {
            doc.free()
            throw error
        }
    }
}

// JNI resolves returned Java classes through the calling thread's context loader.
// IDE and coroutine-pool threads may arrive with a different loader.
private inline fun <T> withNativeLoader(action: () -> T): T {
    val thread = Thread.currentThread()
    val previous = thread.contextClassLoader
    val loader = Document::class.java.classLoader
    if (previous === loader) return action()
    thread.contextClassLoader = loader
    try {
        return action()
    } finally {
        thread.contextClassLoader = previous
    }
}

private fun Document.headHashes(): Set<String> = heads.mapTo(mutableSetOf()) { HexFormat.of().formatHex(it.bytes) }

private fun Document.bodyId(id: DocumentId): ObjectId {
    val rootId = (get(ObjectId.ROOT, "documentId").orElse(null) as? AmValue.Str)?.value
    if (rootId != id.value.toString()) throw InvalidSyncData("Wrong document identity")
    return (get(ObjectId.ROOT, "text").orElse(null) as? AmValue.Text)?.id
        ?: throw InvalidSyncData("Missing collaborative text object")
}

private inline fun <T> nativeRead(action: () -> T): T = try {
    action()
} catch (_: RuntimeException) {
    throw InvalidSyncData("Automerge rejected the change data")
}

private fun checkHistory(bytes: Long, count: Int, limits: ReplicaLimits) {
    if (bytes > limits.maxHistoryBytes || count > limits.maxChanges) throw SyncLimitExceeded("Document history limit")
}

private fun checkTextLength(length: Long, limits: ReplicaLimits) {
    if (length > limits.maxTextUnits) throw SyncLimitExceeded("Document text limit")
}

private fun String.boundary(index: Int) = index == 0 || index == length || !this[index].isLowSurrogate()

private fun String.validUnicode(): Boolean {
    var i = 0
    while (i < length) {
        val char = this[i++]
        if (char.isHighSurrogate()) {
            if (i == length || !this[i++].isLowSurrogate()) return false
        } else if (char.isLowSurrogate()) return false
    }
    return true
}

private class Replica(
    override val id: DocumentId,
    private var doc: Document,
    private val body: ObjectId,
    chunks: List<ChangeChunk>,
    private val limits: ReplicaLimits,
    origin: ChangeOrigin,
) : TextDocument, RelativeTextPositions {
    private val history = chunks.associateByTo(linkedMapOf(), ChangeChunk::hash)
    private var historySize = chunks.sumOf { it.bytes.size }
    private val pending = linkedMapOf<String, ChangeChunk>()
    private var pendingSize = 0
    private val current = MutableStateFlow(TextView(materialize(), 0, origin, ReplicaState.READY))
    override val view = current.asStateFlow()

    private fun materialize(): String {
        if (doc.bodyId(id) != body) throw InvalidSyncData("Text object was replaced")
        checkTextLength(doc.length(body), limits)
        val text = doc.text(body).orElseThrow { InvalidSyncData("Missing text") }
        checkTextLength(text.length.toLong(), limits)
        return text
    }

    private fun requireOpen() = check(current.value.state != ReplicaState.CLOSED) { "Document is closed" }

    @Synchronized
    override fun positionHeads(): List<String> = withNativeLoader {
        requireOpen()
        doc.headHashes().sorted()
    }

    @Synchronized
    override fun containsPositionHeads(heads: List<String>): Boolean =
        current.value.state == ReplicaState.READY && heads.isNotEmpty() && history.keys.containsAll(heads)

    @Synchronized
    override fun anchorAt(offset: Int): String? = withNativeLoader {
        requireOpen()
        val text = current.value.text
        if (offset !in 0..text.length || !text.boundary(offset)) return null
        // Java exposes index-based creation only. Use Automerge's serialized end cursor at EOF.
        if (offset == text.length) return "e"
        doc.makeCursor(body, text.codePointCount(0, offset).toLong()).toString()
    }

    @Synchronized
    override fun resolveAnchor(anchor: String): Int? = withNativeLoader {
        requireOpen()
        try {
            val index = doc.lookupCursorIndex(body, Cursor.fromString(anchor))
            val text = current.value.text
            if (index !in 0..text.length.toLong()) return null
            text.offsetByCodePoints(0, index.toInt())
        } catch (_: RuntimeException) {
            // An invalid or unresolvable cursor has no safe absolute fallback.
            null
        }
    }

    @Synchronized
    override fun replace(start: Int, endExclusive: Int, text: String): SyncBytes? = withNativeLoader {
        requireOpen()
        check(pending.isEmpty()) { "Missing change dependencies" }
        val previous = current.value.text
        require(start in 0..endExclusive && endExclusive <= previous.length) { "Invalid text range" }
        require(previous.boundary(start) && previous.boundary(endExclusive) && text.validUnicode()) {
            "Edit must preserve UTF-16 surrogate pairs"
        }
        val removed = endExclusive - start
        checkTextLength(previous.length.toLong() - removed + text.length, limits)
        if (removed == text.length && previous.regionMatches(start, text, 0, removed)) return null
        val heads = doc.heads
        val index = previous.codePointCount(0, start)
        val count = previous.codePointCount(start, endExclusive)
        val change = transactional {
            doc.startTransaction().use { tx ->
                tx.spliceText(body, index.toLong(), count.toLong(), text)
                tx.commit()
            }
            val bytes = doc.encodeChangesSince(heads)
            checkHistory(historySize.toLong() + bytes.size, history.size + 1, limits)
            ChangeChunk.readAll(bytes, limits, maxChunks = 1).single()
        }
        remember(change)
        current.value = TextView(previous.replaceRange(start, endExclusive, text), current.value.revision + 1,
            ChangeOrigin.LOCAL, ReplicaState.READY)
        return SyncBytes.from(change.bytes)
    }

    @Synchronized
    override fun apply(update: SyncBytes): ApplyResult = withNativeLoader {
        requireOpen()
        if (update.size > limits.maxChangeBytes) throw SyncLimitExceeded("Change byte limit")
        val change = ChangeChunk.readAll(update.toByteArray(), limits, maxChunks = 1).single()
        if (change.hash in history) return ApplyResult.DUPLICATE
        if (change.hash in pending) return ApplyResult.WAITING_FOR_DEPENDENCIES
        if (change.dependencies.isEmpty()) throw InvalidSyncData("Independent document history")
        checkHistory(historySize.toLong() + pendingSize + update.size, history.size + pending.size + 1, limits)
        if (!history.keys.containsAll(change.dependencies)) {
            if (pending.size == limits.maxPendingChanges || pendingSize.toLong() + update.size > limits.maxPendingBytes) {
                throw SyncLimitExceeded("Missing dependency buffer limit")
            }
            pending[change.hash] = change
            pendingSize += update.size
            current.value = current.value.copy(state = ReplicaState.WAITING_FOR_DEPENDENCIES)
            return ApplyResult.WAITING_FOR_DEPENDENCIES
        }

        val ready = linkedMapOf(change.hash to change)
        do {
            val before = ready.size
            for ((hash, waiting) in pending) {
                if (hash !in ready && waiting.dependencies.all { it in history || it in ready }) ready[hash] = waiting
            }
        } while (before != ready.size)
        val updated = transactional {
            for (next in ready.values) {
                nativeRead { doc.applyEncodedChanges(next.bytes) }
                if (next.hash !in doc.headHashes()) throw InvalidSyncData("Change was not integrated")
            }
            materialize()
        }
        for (next in ready.values) {
            if (pending.remove(next.hash) != null) pendingSize -= next.bytes.size
            remember(next)
        }
        val state = if (pending.isEmpty()) ReplicaState.READY else ReplicaState.WAITING_FOR_DEPENDENCIES
        current.value = TextView(updated, current.value.revision + ready.size, ChangeOrigin.REMOTE, state)
        return ApplyResult.APPLIED
    }

    /** Keep the last accepted history authoritative if the native decoder or post-edit checks fail. */
    private inline fun <T> transactional(action: () -> T): T {
        try {
            return action()
        } catch (error: RuntimeException) {
            val restored = Document(doc.actorId)
            try {
                restored.applyEncodedChanges(historyBytes())
            } catch (restoreError: Throwable) {
                restored.free()
                close()
                throw restoreError
            }
            doc.free()
            doc = restored
            throw error
        }
    }

    private fun remember(change: ChangeChunk) {
        history[change.hash] = change
        historySize += change.bytes.size
    }

    private fun historyBytes(): ByteArray = ByteArrayOutputStream(historySize).use { out ->
        history.values.forEach { out.write(it.bytes) }
        out.toByteArray()
    }

    @Synchronized
    override fun snapshot(): SyncBytes {
        requireOpen()
        check(pending.isEmpty()) { "Snapshot requires a complete history" }
        return SyncBytes.from(historyBytes())
    }

    @Synchronized
    override fun close(): Unit = withNativeLoader {
        if (current.value.state == ReplicaState.CLOSED) return
        doc.free()
        history.clear()
        pending.clear()
        current.value = current.value.copy(text = "", state = ReplicaState.CLOSED)
    }
}
