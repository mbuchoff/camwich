package com.mbuchoff.camwich.camera

import kotlin.test.Test
import kotlin.test.assertEquals

class RecordingStopTest {
    @Test
    fun `STOP during recording preparation stops the capture as soon as it starts`() {
        val recording = RecordingStop()
        var stops = 0

        recording.request()
        recording.install { stops++ }

        assertEquals(1, stops)
    }
}
