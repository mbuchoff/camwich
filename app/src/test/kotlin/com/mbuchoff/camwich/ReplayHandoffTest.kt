package com.mbuchoff.camwich

import org.junit.Test
import kotlin.test.assertEquals

class ReplayHandoffTest {
    @Test
    fun `instant replay stays visible while the full decoder prepares its first frame`() {
        assertEquals(
            ReplayHandoff.PREPARING,
            replayHandoff(instantUs = 6_400_000, fullUs = 6_400_000, frameReady = false)
        )
    }

    @Test
    fun `full playback catches up to the running instant replay before taking over`() {
        assertEquals(
            ReplayHandoff.CATCH_UP,
            replayHandoff(instantUs = 6_400_000, fullUs = 6_101_000, frameReady = true)
        )
        assertEquals(
            ReplayHandoff.SHOW_FULL,
            replayHandoff(instantUs = 7_000_000, fullUs = 6_981_000, frameReady = true)
        )
    }

    @Test
    fun `the hidden full player pauses when it gets ahead of instant replay`() {
        assertEquals(
            ReplayHandoff.WAIT,
            replayHandoff(instantUs = 6_400_000, fullUs = 6_480_000, frameReady = true)
        )
    }
}
