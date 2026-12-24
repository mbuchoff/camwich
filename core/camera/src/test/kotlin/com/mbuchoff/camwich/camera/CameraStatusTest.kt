package com.mbuchoff.camwich.camera

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CameraStatusTest {
    @Test
    fun `Camera status reports Storage full alongside the previous save failure`() {
        val status = CameraStatus(ready = true, error = "Storage full", recordingOutcome = "Could not save recording")

        val warning = status.displayError()

        assertEquals(listOf("Storage full", "Could not save recording"), warning?.lines())
        assertTrue(CameraStatus.canStartFromPeer(warning))
        assertTrue(CameraStatus.saveFailed(warning))
    }

    @Test
    fun `Camera status keeps Remote REC unavailable and reports the previous save failure when another app uses the camera`() {
        val status = CameraStatus(error = "Camera in use by another app", recordingOutcome = "Could not save recording")

        val warning = status.displayError()

        assertEquals(listOf("Camera in use by another app", "Could not save recording"), warning?.lines())
        assertFalse(CameraStatus.canStartFromPeer(warning))
        assertTrue(CameraStatus.saveFailed(warning))
    }
}
