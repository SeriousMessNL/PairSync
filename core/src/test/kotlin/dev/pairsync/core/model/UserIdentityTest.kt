package dev.pairsync.core.model

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class UserIdentityTest {
    private val userId = UserId.generate()

    @Test
    fun identityPreservesIdAndDisplayName() {
        val identity = UserIdentity(userId, " Zoë Lee ")

        assertEquals(userId, identity.id)
        assertEquals(" Zoë Lee ", identity.displayName)
        assertEquals(UserIdentity(userId, " Zoë Lee "), identity)
        assertNotEquals(UserIdentity(UserId.generate(), identity.displayName), identity)
    }

    @Test
    fun blankDisplayNamesAreRejected() {
        for (name in listOf("", " \t\n")) {
            assertFailsWith<IllegalArgumentException> { UserIdentity(userId, name) }
        }
    }

    @Test
    fun copyingIdentityCanChangeDisplayNameWithoutChangingId() {
        val original = UserIdentity(userId, "Alex")
        val renamed = original.copy(displayName = "Alex Lee")

        assertEquals(userId, renamed.id)
        assertEquals("Alex Lee", renamed.displayName)
        assertEquals("Alex", original.displayName)
        assertFailsWith<IllegalArgumentException> { original.copy(displayName = " ") }
    }
}
