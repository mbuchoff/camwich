package com.mbuchoff.camwich.pairing

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TapTest {
    private val camera = Phone("ad130aaa", "Camera", "A".repeat(43))
    private val remote = Phone("ed153ac1", "Remote", "B".repeat(43))

    @Test
    fun `tapping two unpaired phones makes the reader the remote and gives both phones the same pair`() {
        val tap = Tap.respond(camera, null, Tap.request(remote, null), accepting = true, recording = false)
        val cameraPair = assertNotNull(tap.pair)
        val remotePair = Tap.readReply(remote, camera.hello(null), null, tap.response)
        assertEquals(cameraPair.id, remotePair.id)
        assertEquals(cameraPair.network, remotePair.network)
        assertEquals(cameraPair.password, remotePair.password)
        assertEquals(camera.key, remotePair.peer.key)
        assertEquals(remote.key, cameraPair.peer.key)
        assertEquals(Role.CAMERA, cameraPair.role)
        assertEquals(Role.REMOTE, remotePair.role)
        assertTrue(cameraPair.host)
        assertFalse(remotePair.host)
    }

    @Test
    fun `tapping the same unlinked partner keeps the Wi-Fi network and leaves credentials out of the reply`() {
        val first = Tap.respond(camera, null, Tap.request(remote, null), accepting = true, recording = false)
        val cameraPair = assertNotNull(first.pair)
        val remotePair = Tap.readReply(remote, camera.hello(null), null, first.response)
        val tap = Tap.respond(camera, cameraPair, Tap.request(remote, remotePair), accepting = true, recording = false)
        assertTrue(tap.samePair)
        assertNull(tap.pair)
        val reply = Tap.body(tap.response)
        assertFalse(reply.has("ssid"))
        assertFalse(reply.has("pass"))
        assertEquals(remotePair, Tap.readReply(remote, camera.hello(cameraPair), remotePair, tap.response))
    }

    @Test
    fun `an unlinked reader with a changed identity key gets a fresh pair and Wi-Fi password`() {
        val first = Tap.respond(camera, null, Tap.request(remote, null), accepting = true, recording = false)
        val cameraPair = assertNotNull(first.pair)
        val remotePair = Tap.readReply(remote, camera.hello(null), null, first.response)
        val stranger = remote.copy(key = "C".repeat(43))
        val tap = Tap.respond(camera, cameraPair, Tap.request(stranger, remotePair), accepting = true, recording = false)
        val newPair = assertNotNull(tap.pair)
        assertNotEquals(cameraPair.id, newPair.id)
        assertNotEquals(cameraPair.password, newPair.password)
        assertEquals(stranger.key, newPair.peer.key)
    }

    @Test
    fun `an unlinked camera refuses a new partner while recording`() {
        val existing = Tap.respond(camera, null, Tap.request(remote, null), accepting = true, recording = false)
        val pair = assertNotNull(existing.pair)
        val otherPhone = Phone("214bbd09", "Other phone", "C".repeat(43))
        val result = Tap.respond(camera, pair, Tap.request(otherPhone, null), accepting = true, recording = true)
        assertNull(result.pair)
        assertTrue(Tap.CONDITIONS_NOT_SATISFIED.contentEquals(result.response))
    }

    @Test
    fun `the card refuses the NFC exchange when the phone is linked or Camwich is closed`() {
        for (command in listOf(Tap.SELECT, Tap.request(remote, null))) {
            val result = Tap.respond(camera, null, command, accepting = false, recording = false)
            assertNull(result.pair)
            assertTrue(Tap.CONDITIONS_NOT_SATISFIED.contentEquals(result.response))
        }
    }

    @Test
    fun `a reader name of 31 single-code-point emoji sends 30 in one NFC command`() {
        val phone = remote.copy(name = "🤸".repeat(31))
        val request = Tap.request(phone, null)
        val size = request[4].toInt() and 255
        assertEquals(request.size - 6, size)
        assertTrue(size <= 255)
        val result = Tap.respond(camera, null, request, accepting = true, recording = false)
        assertEquals("🤸".repeat(30), assertNotNull(result.pair).peer.name)
    }
}
