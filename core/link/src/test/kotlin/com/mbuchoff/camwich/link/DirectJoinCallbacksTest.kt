package com.mbuchoff.camwich.link

import android.net.wifi.p2p.WifiP2pManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectJoinCallbacksTest {
    @Test
    fun `Camwich can retry a Wi-Fi Direct join after Android explicitly refuses to start setup`() = runTest {
        val platform = Platform(backgroundScope)
        val join = DirectJoinCallbacks()

        assertEquals(WifiP2pManager.ERROR, join.connect(platform::connect)?.failure)
        assertNull(join.cancel(platform::cancel), "A cancel after explicit refusal would get BUSY from idle Android")
        assertEquals(0, platform.cancelRequests)

        platform.peerAvailable = true
        assertEquals(DirectActionReply(), join.connect(platform::connect))
        assertEquals(2, platform.connectRequests)
        assertTrue(platform.negotiating)
    }

    @Test
    fun `Camwich can retry a Wi-Fi Direct join once Android reports idle after setup ends without a network`() = runTest {
        val platform = Platform(backgroundScope).apply {
            peerAvailable = true
            cancelCallbackAvailable = false
        }
        val join = DirectJoinCallbacks()

        assertEquals(DirectActionReply(), join.connect(platform::connect))
        assertNull(join.cancel(platform::cancel))
        join.reconcileAbsentGroup(platform::requestIdle)
        assertNull(join.connect(platform::connect))
        assertEquals(1, platform.connectRequests)

        platform.negotiating = false
        assertNull(join.cancel(platform::cancel))
        join.reconcileAbsentGroup(platform::requestIdle)
        assertEquals(DirectActionReply(), join.connect(platform::connect))
        assertEquals(2, platform.connectRequests)
    }

    @Test
    fun `Camwich waits for Android to report Wi-Fi Direct idle before retrying a join request that received no reply`() = runTest {
        val platform = Platform(backgroundScope).apply {
            peerAvailable = true
            connectCallbackAvailable = false
            idleCallbackAvailable = false
        }
        val join = DirectJoinCallbacks()

        assertNull(join.connect(platform::connect))
        assertNull(join.cancel(platform::cancel))
        join.reconcileAbsentGroup(platform::requestIdle)
        assertNull(join.connect(platform::connect))
        assertEquals(1, platform.connectRequests)

        platform.idleCallbackAvailable = true
        join.reconcileAbsentGroup(platform::requestIdle)
        assertTrue(join.outstanding)
        platform.negotiating = false
        assertEquals(WifiP2pManager.BUSY, join.cancel(platform::cancel)?.failure)
        assertTrue(join.outstanding)
        join.reconcileAbsentGroup(platform::requestIdle)
        assertFalse(join.outstanding)

        platform.connectCallbackAvailable = true
        assertEquals(DirectActionReply(), join.connect(platform::connect))
        assertEquals(2, platform.connectRequests)
    }

    private class Platform(private val callbacks: CoroutineScope) {
        var peerAvailable = false
        var negotiating = false
        var connectCallbackAvailable = true
        var cancelCallbackAvailable = true
        var idleCallbackAvailable = true
        var connectRequests = 0
            private set
        var cancelRequests = 0
            private set

        fun connect(reply: (DirectActionReply) -> Unit) {
            check(!negotiating) { "A second connect arrived during negotiation" }
            connectRequests++
            negotiating = peerAvailable
            if (connectCallbackAvailable) {
                val result = if (negotiating) DirectActionReply() else DirectActionReply(WifiP2pManager.ERROR)
                post { reply(result) }
            }
        }

        fun cancel(reply: (DirectActionReply) -> Unit) {
            cancelRequests++
            if (cancelCallbackAvailable && !negotiating) {
                post { reply(DirectActionReply(WifiP2pManager.BUSY)) }
            }
        }

        fun requestIdle(reply: (Boolean) -> Unit) {
            if (idleCallbackAvailable) post { reply(!negotiating) }
        }

        private fun post(callback: () -> Unit) {
            callbacks.launch {
                delay(25)
                callback()
            }
        }
    }
}
