package dev.pairsync.sync

import kotlin.test.*

class SyncBytesTest {
    @Test
    fun immutableBinaryDataHasContentEqualityAndOwnsEveryExportedArray() {
        val source = byteArrayOf(1, 2, 3)
        val bytes = SyncBytes.from(source)
        val same = SyncBytes.from(source)
        source.fill(0)
        bytes.toByteArray().fill(0)
        assertContentEquals(byteArrayOf(1, 2, 3), bytes.toByteArray())
        assertEquals(3, bytes.size)
        assertEquals(same, bytes)
        assertEquals(same.hashCode(), bytes.hashCode())
        assertNotEquals(SyncBytes.from(source), bytes)
    }
}
