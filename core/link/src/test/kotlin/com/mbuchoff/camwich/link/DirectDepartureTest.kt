package com.mbuchoff.camwich.link

import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectDepartureTest {
    private data class Group(val name: String, val localNetworkId: Int)

    @Test
    fun `Wi-Fi Direct departure succeeds on its second removal after an unavailable group lookup`() = runBlocking {
        val old = Group("Camwich group", 14)
        val departure = DirectDeparture<Group> { error("Departure exhausted its retries") }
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
        assertNull(group)
    }
}
