package com.mbuchoff.camwich

import com.mbuchoff.camwich.link.ControlChannel
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RemoteStopTest {
    @Test
    fun `the Camera keeps a Remote STOP received during REC preparation when the link drops`() = runBlocking {
        val fixture = Fixture()
        val rec = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(10, "rec") }
        val stale = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(9, "stop") }
        val oldLink = ControlChannel { error("Reply on stale link") }
        val wrongLink = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(11, "stop", oldLink) }
        assertEquals(0, fixture.stopRequests)

        val stop = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(11, "stop") }
        fixture.commands.close(fixture.link)
        fixture.releasePreparation.complete(Unit)
        rec.join()
        stale.join()
        wrongLink.join()
        stop.join()

        assertEquals(1, fixture.stopRequests)
        assertTrue(fixture.answers.isEmpty())
    }

    @Test
    fun `duplicate Remote STOP commands during REC preparation resolve to the same saved clip ID`() = runBlocking {
        val fixture = Fixture()
        val rec = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(1, "rec") }
        val stop = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(2, "stop") }
        val duplicate = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(2, "stop") }
        val requestsWhilePreparing = fixture.stopRequests
        fixture.releasePreparation.complete(Unit)
        rec.join()
        stop.join()
        duplicate.join()

        assertEquals(1, requestsWhilePreparing)
        assertEquals(1, fixture.stopRequests)
        val replies = fixture.answers.filter { it.getLong("id") == 2L }
        assertEquals(listOf("saved-1", "saved-1"), replies.map { it.getString("clip") })
    }

    private class Fixture {
        val releasePreparation = CompletableDeferred<Unit>()
        val answers = mutableListOf<JSONObject>()
        val link = ControlChannel { answers.add(it.json()) }
        var stopRequests = 0
            private set
        private val saved = CompletableDeferred<CommandResult>()
        val commands = SessionCommands(
            { null }, { error("Unexpected Swap") },
            runLocal = { body, _ ->
                when (body.getString("do")) {
                    "rec" -> {
                        releasePreparation.await()
                        saved.complete(CommandResult(clip = "saved-1"))
                        CommandResult()
                    }
                    "stop" -> requestStop()()
                    else -> error("Unexpected command")
                }
            },
            failure = { error(it) },
            latchStop = ::requestStop
        ).also { it.open(link) }

        private fun requestStop(): suspend () -> CommandResult {
            stopRequests++
            return { saved.await() }
        }

        suspend fun receive(id: Long, action: String, connection: ControlChannel = link) {
            commands.receive(connection, Wire.packet(Wire.Type.COMMAND, JSONObject().put("id", id).put("do", action)))
        }
    }
}
