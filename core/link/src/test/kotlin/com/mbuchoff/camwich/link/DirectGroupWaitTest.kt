package com.mbuchoff.camwich.link

import java.net.InetAddress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class DirectGroupWaitTest {
    private val owner = InetAddress.getByAddress(byteArrayOf(10, 2, 3, 4))

    @Test
    fun `a join returns the owner address after seven seconds when its matching group is still forming`() = runTest {
        val address = awaitDirectGroupAddress {
            when {
                testScheduler.currentTime >= 7_400 -> DirectGroupProgress(owner, matchingJoiner = true)
                testScheduler.currentTime >= 6_850 -> DirectGroupProgress(null, matchingJoiner = true)
                else -> DirectGroupProgress(null, matchingJoiner = false)
            }
        }

        assertEquals(owner, address)
        assertEquals(7_450L, testScheduler.currentTime)
    }

    @Test
    fun `a join times out at seven seconds if Android reports no matching group`() = runTest {
        val address = awaitDirectGroupAddress { DirectGroupProgress(null, matchingJoiner = false) }

        assertNull(address)
        assertEquals(7_000L, testScheduler.currentTime)
    }

    @Test
    fun `a join times out after nine seconds if the matching group still has no owner address`() = runTest {
        val address = awaitDirectGroupAddress { DirectGroupProgress(null, matchingJoiner = true) }

        assertNull(address)
        assertEquals(9_000L, testScheduler.currentTime)
    }

    @Test
    fun `a join stops waiting for an address when the matching group disappears during the extension`() = runTest {
        val address = awaitDirectGroupAddress {
            DirectGroupProgress(null, matchingJoiner = testScheduler.currentTime < 7_100)
        }

        assertNull(address)
        assertEquals(7_150L, testScheduler.currentTime)
    }
}
