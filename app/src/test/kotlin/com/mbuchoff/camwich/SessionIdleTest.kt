package com.mbuchoff.camwich

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionIdleTest {
    @Test
    fun `a background session without a link or recording stops after ten minutes`() {
        val timeout = SessionIdle()
        assertFalse(timeout.expired(100, linked = false, recording = false, visible = false))
        assertFalse(timeout.expired(600_099, linked = false, recording = false, visible = false))
        assertTrue(timeout.expired(600_100, linked = false, recording = false, visible = false))
    }

    @Test
    fun `a relink, recording or visible screen starts a fresh idle interval`() {
        val situations = listOf(Triple(true, false, false), Triple(false, true, false), Triple(false, false, true))
        for ((link, recording, visible) in situations) {
            val timeout = SessionIdle()
            assertFalse(timeout.expired(0, linked = false, recording = false, visible = false))
            assertFalse(timeout.expired(650_000, linked = link, recording = recording, visible = visible))
            assertFalse(timeout.expired(660_000, linked = false, recording = false, visible = false))
            assertTrue(timeout.expired(1_260_000, linked = false, recording = false, visible = false))
        }
    }
}
