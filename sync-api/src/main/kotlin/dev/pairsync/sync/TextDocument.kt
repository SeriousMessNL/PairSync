package dev.pairsync.sync

import dev.pairsync.core.model.DocumentId
import kotlinx.coroutines.flow.StateFlow

/** Immutable binary data. Neither the input array nor an exported array aliases its storage. */
class SyncBytes private constructor(private val bytes: ByteArray) {
    val size: Int get() = bytes.size
    fun toByteArray(): ByteArray = bytes.copyOf()
    override fun equals(other: Any?): Boolean = other is SyncBytes && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
    override fun toString(): String = "SyncBytes($size bytes)"

    companion object {
        fun from(bytes: ByteArray) = SyncBytes(bytes.copyOf())
    }
}

enum class ChangeOrigin { INITIAL, RESTORED, LOCAL, REMOTE }
enum class ReplicaState { READY, WAITING_FOR_DEPENDENCIES, CLOSED }
enum class ApplyResult { APPLIED, DUPLICATE, WAITING_FOR_DEPENDENCIES }

data class TextView(
    val text: String,
    val revision: Long,
    val origin: ChangeOrigin,
    val state: ReplicaState,
)

interface TextDocumentFactory {
    fun create(id: DocumentId, initialText: String): TextDocument
    fun restore(id: DocumentId, snapshot: SyncBytes): TextDocument
}

interface TextDocument : AutoCloseable {
    val id: DocumentId
    /** Latest materialized state. Slow observers may skip intermediate revisions. */
    val view: StateFlow<TextView>
    val text: String get() = view.value.text

    /** Half-open UTF-16 range. A no-op returns null. Only these local edits produce outgoing bytes. */
    fun replace(start: Int, endExclusive: Int, text: String): SyncBytes?
    fun insert(offset: Int, text: String): SyncBytes? = replace(offset, offset, text)
    fun delete(start: Int, endExclusive: Int): SyncBytes? = replace(start, endExclusive, "")
    fun apply(update: SyncBytes): ApplyResult
    fun snapshot(): SyncBytes
    override fun close()
}

/** Sequence anchors use UTF-16 at this boundary and opaque CRDT identifiers on the wire. */
interface RelativeTextPositions {
    fun positionHeads(): List<String>
    fun containsPositionHeads(heads: List<String>): Boolean
    fun anchorAt(offset: Int): String?
    fun resolveAnchor(anchor: String): Int?
}

class InvalidSyncData(message: String) : IllegalArgumentException(message)
class SyncLimitExceeded(message: String) : IllegalStateException(message)
