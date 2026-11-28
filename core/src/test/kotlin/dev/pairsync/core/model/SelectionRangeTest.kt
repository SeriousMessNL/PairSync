package dev.pairsync.core.model

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SelectionRangeTest {
    @Test
    fun rangePreservesHalfOpenEndpoints() {
        val range = SelectionRange(CursorPosition(0), CursorPosition(7))

        assertEquals(CursorPosition(0), range.start)
        assertEquals(CursorPosition(7), range.endExclusive)
        assertEquals(range, SelectionRange(CursorPosition(0), CursorPosition(7)))
    }

    @Test
    fun equalEndpointsAreValidForEmptySelections() {
        for (position in listOf(CursorPosition(0), CursorPosition(7))) {
            val range = SelectionRange(position, position)

            assertEquals(position, range.start)
            assertEquals(position, range.endExclusive)
        }
    }

    @Test
    fun startAfterEndIsRejectedOnConstructionAndCopy() {
        val range = SelectionRange(CursorPosition(2), CursorPosition(7))

        assertFailsWith<IllegalArgumentException> {
            SelectionRange(CursorPosition(7), CursorPosition(2))
        }
        assertFailsWith<IllegalArgumentException> {
            range.copy(endExclusive = CursorPosition(1))
        }
    }
}
