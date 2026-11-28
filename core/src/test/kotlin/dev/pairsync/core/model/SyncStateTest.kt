package dev.pairsync.core.model

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SyncStateTest {
    @Test
    fun modelsTheFourSynchronizationStates() {
        assertEquals(
            setOf(SyncState.NOT_SYNCED, SyncState.SYNCING, SyncState.SYNCED, SyncState.FAILED),
            SyncState.entries.toSet(),
        )
    }
}
