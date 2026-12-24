package com.mbuchoff.camwich.link

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class DirectDepartureTest {
    private val first = DirectGroupName("DIRECT-aa-Camwich", host = false)
    private val second = DirectGroupName("DIRECT-bb-Camwich", host = false)
    private val third = DirectGroupName("DIRECT-cc-Camwich", host = true)

    @Test
    fun `Camwich disconnects from the original Wi-Fi Direct group when the user changes partners twice before Android removes it`() = runTest {
        val departure = DirectDeparture<DirectGroupName>({ it })
        var group: DirectGroupName? = first
        val observe = { DirectGroupReply(group) }
        val removals = mutableListOf<DirectGroupName>()

        val interrupted = async(start = CoroutineStart.UNDISPATCHED) {
            departure.clearLeftovers(second, observe) {
                removals += checkNotNull(group)
                awaitCancellation()
            }
        }
        interrupted.cancelAndJoin()
        assertEquals(first, group)
        val next = departure.clearLeftovers(third, observe) {
            removals += checkNotNull(group)
            group = null
        }

        assertNull(assertNotNull(next).value)
        assertEquals(listOf(first, first), removals)
    }

    @Test
    fun `relaunching Camwich clears the old Wi-Fi Direct group when Android refused to remove it during Stop after a partner change`() = runTest {
        for (savedPair in listOf(null, second)) {
            val departure = DirectDeparture<DirectGroupName>({ it })
            var group: DirectGroupName? = first
            val observe = { DirectGroupReply(group) }
            assertNull(departure.clearLeftovers(second, observe) { })
            val stopped = mutableListOf<DirectGroupName>()
            assertNull(departure.clearLeftovers(null, observe) { stopped += checkNotNull(group) })

            val reopened = mutableListOf<DirectGroupName>()
            val fresh = DirectDeparture<DirectGroupName>({ it }).clearLeftovers(savedPair, observe) {
                reopened += checkNotNull(group)
                group = null
            }

            assertEquals(List(3) { first }, stopped)
            assertEquals(listOf(first), reopened)
            assertNull(assertNotNull(fresh).value)
        }
    }

    @Test
    fun `Forget pairing retries leaving the pair's Wi-Fi Direct group when Android does not answer which group is connected`() = runTest {
        var reads = 0
        var removals = 0
        var group: DirectGroupName? = first
        val finished = DirectDeparture<DirectGroupName>({ it }).clearLeftovers(null, {
            if (++reads == 1) null else DirectGroupReply(group)
        }) {
            removals++
            if (removals == 2) group = null
        }

        assertEquals(4, reads)
        assertEquals(2, removals)
        assertNull(assertNotNull(finished).value)
    }

    @Test
    fun `relinking keeps the Wi-Fi Direct group when its name and whether this phone hosts it both match the pair`() = runTest {
        val departure = DirectDeparture<DirectGroupName>({ it })
        for (group in listOf(first, first.copy(host = true))) {
            val kept = departure.clearLeftovers(group, { DirectGroupReply(group) }) {
                error("The current pair's Wi-Fi Direct group must stay connected")
            }
            assertEquals(group, kept?.value)
        }
    }

    @Test
    fun `when linking, Camwich disconnects the old group with the pair's name if this phone is hosting and needs to join`() = runTest {
        var group: DirectGroupName? = first.copy(host = true)
        val ready = DirectDeparture<DirectGroupName>({ it }).clearLeftovers(first, { DirectGroupReply(group) }) {
            group = null
        }

        assertNull(assertNotNull(ready).value)
        assertNull(group)
    }

    @Test
    fun `Camwich keeps unrelated Wi-Fi Direct groups with names outside the DIRECT-xx-Camwich pattern`() = runTest {
        val departure = DirectDeparture<DirectGroupName>({ it })
        val otherNames = listOf("DIRECT-aa-Other", "DIRECT-aaa-Camwich", "DIRECT-aa-camwich")
        for (name in otherNames) {
            val group = DirectGroupName(name, host = false)
            for (savedPair in listOf(null, first)) {
                val observed = departure.clearLeftovers(savedPair, { DirectGroupReply(group) }) {
                    error("Another app's differently named group must stay connected")
                }
                assertEquals(group, observed?.value)
            }
        }
    }

    @Test
    fun `Camwich waits to join until Android reports the old Wi-Fi Direct group is gone`() = runTest {
        val changes = mutableListOf<String>()
        var reads = 0
        val ready = DirectDeparture<DirectGroupName>({ it }).clearLeftovers(second, {
            changes += "read"
            reads++
            if (reads == 3) DirectGroupReply(null) else DirectGroupReply(first)
        }) {
            changes += "leave"
        }

        assertEquals(listOf("read", "leave", "read", "leave", "read"), changes)
        assertNull(assertNotNull(ready).value)
    }

    @Test
    fun `Camwich keeps the new join on hold after three unsuccessful requests to leave the old Wi-Fi Direct group`() = runTest {
        var exhausted = 0
        val removalTimes = mutableListOf<Long>()
        val available = DirectDeparture<DirectGroupName>({ it }) { exhausted++ }
            .clearLeftovers(second, { DirectGroupReply(first) }) { removalTimes += currentTime }

        assertEquals(listOf(0L, 150L, 300L), removalTimes)
        assertEquals(1, exhausted)
        assertNull(available)
    }

    @Test
    fun `after its host becomes unreachable, Camwich disconnects the group only if its name and this phone's Wi-Fi Direct role match the pair`() = runTest {
        val departure = DirectDeparture<DirectGroupName>({ it })
        var group: DirectGroupName? = first
        var removals = 0
        val observe = { DirectGroupReply(group) }
        val remove: suspend () -> Unit = { removals++; group = null }
        departure.recycle(second, observe, remove)
        assertEquals(first, group)
        departure.recycle(first.copy(host = true), observe, remove)
        assertEquals(first, group)

        departure.recycle(first, observe, remove)

        assertEquals(1, removals)
        assertNull(group)
    }
}
