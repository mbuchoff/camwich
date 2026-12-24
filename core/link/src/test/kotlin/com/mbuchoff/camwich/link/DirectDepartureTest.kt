package com.mbuchoff.camwich.link

import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectDepartureTest {
    private val pair = DirectGroupName("DIRECT-aa-Camwich", host = false)
    private val another = DirectGroupName("DIRECT-bb-Other", host = false)

    @Test
    fun `Forget pairing retries leaving the pair's Wi-Fi Direct group when Android does not answer which group is connected`() = runBlocking {
        val departure = DirectDeparture { error("Departure exhausted its retries") }
        var attempts = 0
        var group: DirectGroupName? = pair
        var lookupUnavailable = true
        suspend fun observe(): DirectGroupReply<DirectGroupName>? {
            if (!lookupUnavailable) return DirectGroupReply(group)
            lookupUnavailable = false
            return null
        }
        suspend fun remove() {
            attempts++
            if (attempts == 2) group = null
        }

        departure.leave(pair, preserve = null, drain = false, ::observe, ::remove)
        repeat(2) { assertFalse(departure.advance(::observe, ::remove)) }
        assertTrue(departure.advance(::observe, ::remove))
        assertEquals(2, attempts)
        assertNull(group)
    }

    @Test
    fun `Forget pairing stops retrying once Android reports the old group has gone or the phone is in a different group`() = runBlocking {
        for (replacement in listOf(null, another, pair.copy(host = true))) {
            val departure = DirectDeparture()
            var group: DirectGroupName? = pair
            var removals = 0
            val observe = { DirectGroupReply(group) }
            val remove: suspend () -> Unit = { removals++ }
            departure.leave(pair, preserve = null, drain = false, observe, remove)
            assertEquals(1, removals)

            group = replacement
            assertTrue(departure.advance(observe, remove))
            group = pair
            assertTrue(departure.advance(observe, remove))
            assertEquals(1, removals)
        }
    }

    @Test
    fun `Stop leaves the old pair's Wi-Fi Direct group when Android first reports it after Forget pairing`() = runBlocking {
        val departure = DirectDeparture()
        var group: DirectGroupName? = null
        var removals = 0
        val observe = { group?.let(::DirectGroupReply) }
        val remove: suspend () -> Unit = { removals++; group = null }
        departure.leave(pair, preserve = null, drain = false, observe, remove)
        assertEquals(0, removals)

        group = pair
        departure.leave(null, preserve = null, drain = true, { DirectGroupReply(group) }, remove)

        assertEquals(1, removals)
        assertNull(group)
    }

    @Test
    fun `replacing a pair keeps the group connected when the new pair uses the same Wi-Fi Direct name and host or joiner role`() = runBlocking {
        for (previous in listOf(null, pair)) {
            val departure = DirectDeparture()
            var group: DirectGroupName? = null
            val remove: suspend () -> Unit = { error("The replacement pair's group must stay connected") }
            val observe = { group?.let(::DirectGroupReply) }
            departure.leave(pair, preserve = null, drain = false, observe, remove)

            group = pair
            departure.leave(previous, preserve = pair, drain = false, observe, remove)
            assertTrue(departure.advance(observe, remove))
        }
    }

    @Test
    fun `Stop leaves a Wi-Fi Direct group only when the name and the phone's host or joiner role match the pair`() = runBlocking {
        for (departing in listOf(pair, pair.copy(host = true))) {
            for ((group, expected) in listOf(departing to 1, another to 0, departing.copy(host = !departing.host) to 0)) {
                var removals = 0
                DirectDeparture().leave(departing, preserve = null, drain = false, { DirectGroupReply(group) }) { removals++ }
                assertEquals(expected, removals, group.toString())
            }
        }
    }

    @Test
    fun `Stop gives up after three unsuccessful Wi-Fi Direct group removals`() = runBlocking {
        var exhausted = 0
        var removals = 0
        DirectDeparture { exhausted++ }.leave(pair, preserve = null, drain = true, { DirectGroupReply(pair) }) { removals++ }

        assertEquals(3, removals)
        assertEquals(1, exhausted)
    }
}
