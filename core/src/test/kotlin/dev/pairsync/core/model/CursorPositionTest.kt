package dev.pairsync.core.model

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class CursorPositionTest {
    @Test
    fun acceptsZeroAndPositiveOffsets() {
        assertEquals(0, CursorPosition(0).offset)
        assertEquals(42, CursorPosition(42).offset)
        assertEquals(Int.MAX_VALUE, CursorPosition(Int.MAX_VALUE).offset)
        assertEquals(CursorPosition(42), CursorPosition(42))
        assertNotEquals(CursorPosition(0), CursorPosition(42))
    }

    @Test
    fun rejectsNegativeOffsets() {
        assertFailsWith<IllegalArgumentException> { CursorPosition(-1) }
        assertFailsWith<IllegalArgumentException> { CursorPosition(Int.MIN_VALUE) }
    }
}
