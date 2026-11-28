package dev.pairsync.core.model

/** A zero-based UTF-16 offset in a document. */
@JvmInline
value class CursorPosition(val offset: Int) {
    init {
        require(offset >= 0) { "offset cannot be negative" }
    }
}
