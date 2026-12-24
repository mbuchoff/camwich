package com.mbuchoff.camwich

import com.mbuchoff.camwich.link.ControlChannel
import com.mbuchoff.camwich.protocol.Wire
import org.json.JSONObject
import org.junit.Test
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZoomCommandsTest {
    @Test
    fun `the Remote sends the final pinch zoom when the 100 ms rate limit allows`() = runBlocking {
        var now = 0L
        val sent = Channel<Wire.Packet>(Channel.UNLIMITED)
        val link = ControlChannel { sent.trySend(it).isSuccess }
        val commands = SessionCommands({ null }, { error("Unexpected Swap") }, { _, _ -> error("Unexpected inbound command") },
            nowMs = { now })
        commands.open(link)
        suspend fun answer(packet: Wire.Packet) {
            commands.receive(link, Wire.packet(Wire.Type.ANSWER, JSONObject().put("id", packet.json().getLong("id")).put("ok", true)))
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { commands.send("zoom", zoom = 2f) }
        answer(sent.receive())
        first.await()
        now = 20
        val final = async(start = CoroutineStart.UNDISPATCHED) { commands.send("zoom", zoom = 2.5f, finalZoom = true) }
        assertTrue(sent.tryReceive().isFailure)
        now = 100
        val packet = withTimeout(1_000) { sent.receive() }
        assertEquals(2.5, packet.json().getDouble("zoom"))
        answer(packet)
        final.await()
        Unit
    }

    @Test
    fun `selecting a lens preset cancels the Remote's queued final pinch zoom`() = runBlocking {
        assertEquals(listOf("zoom", "lens"), commandsAfterPinch { it.send("lens", lens = "main") })
    }

    @Test
    fun `requesting Swap cancels the Remote's queued final pinch zoom`() = runBlocking {
        assertEquals(listOf("zoom", "swap"), commandsAfterPinch { it.send("swap") })
    }

    private suspend fun commandsAfterPinch(change: suspend (SessionCommands) -> Unit): List<String> = coroutineScope {
        var now = 0L
        val sent = mutableListOf<String>()
        val link = ControlChannel {
            sent.add(it.json().getString("do"))
            false
        }
        val commands = SessionCommands({ null }, { error("Unexpected Swap") }, { _, _ -> error("Unexpected inbound command") },
            nowMs = { now })
        commands.open(link)
        commands.send("zoom", zoom = 2f)
        now = 20
        val final = async(start = CoroutineStart.UNDISPATCHED) { commands.send("zoom", zoom = 2.5f, finalZoom = true) }
        change(commands)
        now = 100
        final.await()
        sent
    }

    @Test
    fun `ending a pinch without requesting a different zoom still shows the Camera phone's delayed refusal`() = runBlocking {
        val sent = mutableListOf<Wire.Packet>()
        val connection = ControlChannel { sent.add(it) }
        val commands = SessionCommands({ null }, { error("Unexpected Swap") }, { _, _ -> error("Unexpected inbound command") },
            nowMs = { 0L })
        val feedback = CommandFeedback()
        commands.open(connection)
        val first = async(start = CoroutineStart.UNDISPATCHED) { commands.send("zoom", zoom = 2f) }

        val final = commands.send("zoom", zoom = 2f, finalZoom = true)
        feedback.complete(2, "zoom", final.error, skipped = final.skipped)
        val id = sent.single().json().getLong("id")
        commands.receive(connection, Wire.packet(Wire.Type.ANSWER,
            JSONObject().put("id", id).put("ok", false).put("error", "Camera is unavailable")))
        val refusal = first.await()
        feedback.complete(1, "zoom", refusal.error, skipped = refusal.skipped)

        assertEquals("Camera is unavailable", feedback.message)
    }

    @Test
    fun `zoom requests every eight milliseconds send ten zoom commands in each complete second`() = runBlocking {
        var now = 0L
        val sent = mutableListOf<Pair<Long, Wire.Packet>>()
        val link = ControlChannel { sent.add(now to it) }
        val commands = SessionCommands({ null }, { error("Unexpected Swap") }, { _, _ -> error("Unexpected inbound command") },
            nowMs = { now })
        commands.open(link)

        repeat(250) { index ->
            now = index * 8L
            val before = sent.size
            val attempt = async(start = CoroutineStart.UNDISPATCHED) { commands.send("zoom", zoom = 2f) }
            if (sent.size != before) {
                val id = sent.last().second.json().getLong("id")
                commands.receive(link, Wire.packet(Wire.Type.ANSWER, JSONObject().put("id", id).put("ok", true)))
            }
            attempt.await()
        }

        assertEquals(setOf(0L, 1L), sent.groupBy { (time, _) -> time / 1_000 }.keys)
        assertTrue(sent.groupBy { (time, _) -> time / 1_000 }.values.all { it.size == 10 })
        assertTrue(sent.all { (_, packet) -> packet.json().getString("do") == "zoom" })
    }
}
