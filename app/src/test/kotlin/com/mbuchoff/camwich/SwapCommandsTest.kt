package com.mbuchoff.camwich

import com.mbuchoff.camwich.link.ControlChannel
import com.mbuchoff.camwich.pairing.Pairing
import com.mbuchoff.camwich.pairing.Phone
import com.mbuchoff.camwich.pairing.Role
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SwapCommandsTest {
    @Test
    fun `disconnect reports lost connection for pending REC and unconfirmed STOP`() = runBlocking {
        val failures = mutableListOf<String>()
        val link = ControlChannel { true }
        val commands = SessionCommands({ null }, { error("Unexpected Swap") }, { _, _ -> error("Unexpected incoming command") }, failures::add)
        commands.open(link)
        val stop = async(Dispatchers.Unconfined) { commands.send("stop") }
        val record = async(Dispatchers.Unconfined) { commands.send("rec") }

        commands.close(link)

        assertEquals("STOP not confirmed", stop.await().error)
        assertEquals("Connection lost", record.await().error)
    }

    @Test
    fun `the phone becoming remote sends its Swap answer before requesting clips`() = runBlocking {
        val packets = mutableListOf<Wire.Packet>()
        val link = ControlChannel { packets.add(it) }
        val commands = SessionCommands({ null }, { error("Unexpected outgoing Swap") }, { _, _ ->
            CommandResult(afterReply = { link.sendControl(Wire.packet(Wire.Type.LIST, JSONObject())) })
        }, { error(it) })
        commands.open(link)
        val swap = Wire.packet(Wire.Type.COMMAND, JSONObject().put("id", 42).put("do", "swap"))

        commands.receive(link, swap)
        commands.receive(link, swap)

        assertEquals(listOf(Wire.Type.ANSWER, Wire.Type.LIST, Wire.Type.ANSWER), packets.map { it.type })
        assertEquals(42L, packets[0].json().getLong("id"))
    }

    @Test
    fun `receiving the Swap answer makes the initiating remote the camera`() = runBlocking {
        val original = Pairing("pair", Phone("partner", "Partner", "pin"), "network", "fixture", false, Role.REMOTE)
        var role = original.role
        val outgoing = mutableListOf<Wire.Packet>()
        val link = ControlChannel { outgoing.add(it) }
        val commands = SessionCommands({ original }, {
            role = it.role.other()
            CommandResult()
        }, { _, _ -> error("Unexpected incoming command") }, { error(it) })
        commands.open(link)
        val sending = async(start = CoroutineStart.UNDISPATCHED) { commands.send("swap") }
        val id = outgoing.single().json().getLong("id")

        commands.receive(link, Wire.packet(Wire.Type.ANSWER, JSONObject().put("id", id).put("ok", true)))

        assertEquals(Role.CAMERA, role)
        assertNull(sending.await().error)
    }
}
