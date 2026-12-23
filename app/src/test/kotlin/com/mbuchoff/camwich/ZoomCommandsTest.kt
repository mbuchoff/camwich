package com.mbuchoff.camwich

import com.mbuchoff.camwich.link.ControlChannel
import com.mbuchoff.camwich.protocol.Wire
import org.json.JSONObject
import org.junit.Test
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZoomCommandsTest {
    @Test
    fun `zoom requests every eight milliseconds send ten zoom commands in each complete second`() = runBlocking {
        var now = 0L
        val sent = mutableListOf<Pair<Long, Wire.Packet>>()
        val link = ControlChannel { sent.add(now to it) }
        val commands = SessionCommands({ null }, { error("Unexpected Swap") }, { error("Unexpected inbound command") },
            failure = { error(it) }, nowMs = { now })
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
