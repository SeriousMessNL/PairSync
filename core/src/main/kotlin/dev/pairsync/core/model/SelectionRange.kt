package dev.pairsync.core.model

/** A half-open range of offsets within one document. Equal endpoints represent an empty selection. */
data class SelectionRange(val start: CursorPosition, val endExclusive: CursorPosition) {
    init {
        require(start.offset <= endExclusive.offset) { "start cannot be after endExclusive" }
    }
}
