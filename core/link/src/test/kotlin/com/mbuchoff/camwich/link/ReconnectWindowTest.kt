package com.mbuchoff.camwich.link

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReconnectWindowTest {
    @Test
    fun `tapping the same partner less than five seconds after link loss does not restart the reconnect`() {
        val reconnect = ReconnectWindow()
        reconnect.begin(100)
        reconnect.linked()

        reconnect.linkLost(60_000)

        assertFalse(reconnect.canRestart(60_665))
        assertFalse(reconnect.canRestart(64_999))
        assertTrue(reconnect.canRestart(65_000))
    }

    @Test
    fun `a failed retry does not delay when a tap can restart the reconnect`() {
        val reconnect = ReconnectWindow()
        reconnect.begin(60_000)
        reconnect.linkLost(64_000)
        assertTrue(reconnect.canRestart(65_000))
    }

    @Test
    fun `the current partner can request a reconnect when none is in progress`() {
        val reconnect = ReconnectWindow()
        assertTrue(reconnect.canRestart(70_000))
    }
}
