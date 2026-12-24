package com.mbuchoff.camwich.link

import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectDepartureTest {
    private data class Group(val name: String, val localNetworkId: Int)

    @Test
    fun `a replacement pair retries a failed Wi-Fi Direct group lookup and removal until the old group is gone`() = runBlocking {
        val old = Group("Camwich group", 14)
        val departure = DirectDeparture<Group>()
        departure.begin { it == old }
        var attempts = 0
        var group: Group? = old
        var lookupUnavailable = true
        suspend fun observe(): DirectGroupReply<Group>? {
            if (!lookupUnavailable) return DirectGroupReply(group)
            lookupUnavailable = false
            return null
        }
        suspend fun remove() {
            attempts++
            if (attempts == 2) group = null
        }

        repeat(3) { assertFalse(departure.advance(::observe, ::remove)) }
        assertTrue(departure.advance(::observe, ::remove))
        assertEquals(2, attempts)
    }

    @Test
    fun `switching pairs preserves an unrelated Wi-Fi Direct group with the previous group's exact name`() = runBlocking {
        val old = Group("Camwich group", 14)
        val departure = DirectDeparture<Group>()
        departure.begin { it == old }
        assertTrue(departure.advance({ DirectGroupReply(old.copy(localNetworkId = 22)) }) {
            error("Unrelated group was removed")
        })
    }
}
