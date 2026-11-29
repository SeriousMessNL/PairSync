package dev.pairsync.transport

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LatestStateMailboxTest {
    @Test
    fun rapidUpdatesReplacePendingStateAndReliableTrafficGoesFirst() = runBlocking {
        val mailbox = LatestStateMailbox<String, Int>(1, 2)
        repeat(10_000) { mailbox.offer("first", it) }
        mailbox.offer("second", 10_000)
        mailbox.reliable.send(10_001)
        assertEquals(10_001, mailbox.receive())
        assertEquals(9_999, mailbox.receive())
        assertEquals(10_000, mailbox.receive())
        mailbox.offer("leaving", 10_002)
        mailbox.remove("leaving")
        mailbox.offer("closing", 10_003)
        mailbox.close()
        assertNull(mailbox.receive())
    }
}
