package com.mbuchoff.camwich

import com.mbuchoff.camwich.pairing.Role
import org.junit.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RecordingCommandTest {
    @Test
    fun `the Camera phone requires a link to allow REC`() {
        val camera = SessionState(role = Role.CAMERA, linked = true)
        assertNull(camera.recordingStartError())
        assertNotNull(camera.copy(linked = false).recordingStartError())
    }

    @Test
    fun `the Remote requires a Status message on the current link to allow REC`() {
        val remote = SessionState(role = Role.REMOTE, linked = true, remoteStatusFresh = true)
        assertNull(remote.recordingStartError())
        assertNotNull(remote.copy(remoteStatusFresh = false).recordingStartError())
        assertNotNull(remote.copy(linked = false).recordingStartError())
    }
}
