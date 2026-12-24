package com.mbuchoff.camwich.link

import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectJoinDepartureTest {
    @Test
    fun `shutdown resumes verified Wi-Fi Direct removal after Forget pairing clears the pair`() = runBlocking {
        val ownership = DirectJoinOwnership<Int>()
        val callbacks = DirectJoinCallbacks()
        ownership.observe("old pair", present = false, matchingJoiner = false, key = null, formed = false)
        ownership.connect("old pair", callbacks) { it(DirectActionReply()) }
        ownership.observe("old pair", present = true, matchingJoiner = true, key = 14, formed = true)

        val departure = DirectDeparture<Int>()
        var group: Int? = 14
        val removed = mutableListOf<Int>()
        suspend fun observe() = DirectGroupReply(group)
        suspend fun remove() {
            removed.add(checkNotNull(group))
            if (removed.size > 1) group = null
        }

        departure.leave({ ownership.owns("old pair", it) }, false, { null }, ::remove)
        assertTrue(removed.isEmpty())
        departure.leave(null, true, ::observe, ::remove)
        assertEquals(listOf(14, 14), removed)
        assertEquals(null, group)
    }

    @Test
    fun `the app cannot remove a pre-existing Wi-Fi Direct group before authenticating the link`() {
        val ownership = DirectJoinOwnership<Int>()
        ownership.observe("old pair", present = true, matchingJoiner = true, key = 14, formed = true)
        assertFalse(ownership.owns("old pair", 14))
    }

    @Test
    fun `rechecking the group before removal preserves a different group and clears the old removal request`() = runBlocking {
        val ownership = DirectJoinOwnership<Int>()
        ownership.observe("old pair", present = false, matchingJoiner = false, key = null, formed = false)
        ownership.connect("old pair", DirectJoinCallbacks()) { it(DirectActionReply()) }
        ownership.observe("old pair", present = true, matchingJoiner = true, key = 14, formed = true)
        assertTrue(ownership.owns("old pair", 14))

        val departure = DirectDeparture<Int>()
        departure.leave({ ownership.owns("old pair", it) }, false, { DirectGroupReply(22) }) {
            error("Removed a different Wi-Fi Direct group")
        }
        departure.leave(null, true, { DirectGroupReply(14) }) {
            error("Retained authority after observing a different group")
        }
    }
}
