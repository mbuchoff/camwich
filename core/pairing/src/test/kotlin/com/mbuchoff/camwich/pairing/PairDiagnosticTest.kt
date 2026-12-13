package com.mbuchoff.camwich.pairing

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PairDiagnosticTest {
    private val camera = Phone("1a2b3c4d", "Camera", "A".repeat(43))
    private val remote = Phone("5e6f7a8b", "Remote", "B".repeat(43))

    @Test
    fun `both phones keep their shared pair metadata fingerprint through Swap`() {
        val accepted = Tap.respond(camera, null, Tap.request(remote, null), accepting = true, recording = false)
        val hosted = checkNotNull(accepted.pair)
        val joined = Tap.readReply(remote, camera.hello(null), null, accepted.response)
        val initial = hosted.diagnosticFingerprint(camera)

        assertEquals(initial, joined.diagnosticFingerprint(remote))
        assertEquals(initial, hosted.withRole(Role.REMOTE, 1).diagnosticFingerprint(camera))
        assertEquals(initial, joined.withRole(Role.CAMERA, 1).diagnosticFingerprint(remote))
        assertTrue(initial.matches(Regex("[0-9a-f]{16}")))
    }

    @Test
    fun `the pair metadata fingerprint excludes the password and display names`() {
        val response = Tap.respond(camera, null, Tap.request(remote, null), accepting = true, recording = false)
        val hosted = checkNotNull(response.pair)
        val first = if (hosted.password.first() == 'A') 'B' else 'A'
        val updated = Pairing(hosted.id, hosted.peer.copy(name = "New remote name"), hosted.network,
            first + hosted.password.drop(1), true, Role.CAMERA)

        assertEquals(hosted.diagnosticFingerprint(camera), updated.diagnosticFingerprint(camera.copy(name = "New camera name")))
    }

    @Test
    fun `a disagreement about the network host changes the pair metadata fingerprint`() {
        val response = Tap.respond(camera, null, Tap.request(remote, null), accepting = true, recording = false)
        val hosted = checkNotNull(response.pair)
        val wrong = Pairing(hosted.id, camera, hosted.network, hosted.password, true, Role.REMOTE)

        assertNotEquals(hosted.diagnosticFingerprint(camera), wrong.diagnosticFingerprint(remote))
    }
}
