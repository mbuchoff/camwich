package com.mbuchoff.camwich

import com.mbuchoff.camwich.link.ControlChannel
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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

    @Test
    fun `a STOP from the replacement link requests one stop during preparation even if that link drops`() = runBlocking {
        val fixture = Fixture()
        val rec = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(10, "rec") }
        fixture.commands.close(fixture.link)
        val replacement = ControlChannel { fixture.answers.add(it.json()) }
        fixture.commands.open(replacement)
        val stop = launch(start = CoroutineStart.UNDISPATCHED) { fixture.receive(1, "stop", replacement) }
        assertEquals(1, fixture.stopRequests)
        fixture.commands.close(replacement)
        fixture.releasePreparation.complete(Unit)
        rec.join()
        stop.join()

        assertEquals(1, fixture.stopRequests)
        assertTrue(fixture.answers.isEmpty())
    }

    @Test
    fun `STOP can target the active attempt across links and Swap is accepted only when no attempt is active`() = runBlocking {
        val events = Step.entries.toList()
        for (order in orders(events)) {
            fun index(step: Step) = order.indexOf(step)
            val rec = index(Step.REC)
            val end = index(Step.FINALIZE)
            val stop = index(Step.STOP)
            val swap = index(Step.SWAP)
            val drop = index(Step.DROP)
            val relink = index(Step.RELINK)
            val dropReplacement = index(Step.DROP_REPLACEMENT)
            fun linked(at: Int) = at < drop || at in relink until dropReplacement
            if (!(rec < index(Step.PREPARE) && index(Step.PREPARE) < end &&
                    drop < relink && relink < dropReplacement && linked(rec) && linked(swap))) continue

            for (localRec in listOf(false, true)) for (source in StopSource.entries) coroutineScope {
                val timeline = Timeline(this)
                order.forEach { timeline.apply(it, localRec, source) }
                val expectedStart = swap > rec
                val expectedStop = expectedStart && stop in rec until end && when (source) {
                    StopSource.LOCAL -> true
                    StopSource.CURRENT -> linked(stop)
                    StopSource.ORIGINAL -> stop < drop
                }
                val situation = "$order local REC=$localRec STOP=$source"
                assertEquals(if (expectedStart) 1 else 0, timeline.recordings, situation)
                assertEquals(if (expectedStop) 1 else 0, timeline.encoderStops, situation)
                assertEquals(if (expectedStart) 1 else 0, timeline.saved, situation)
                assertEquals(swap !in rec until end, timeline.swapped, situation)
            }
        }
    }

    @Test
    fun `an idle STOP requests no stop and overlapping REC reserves only one attempt while a lens reply waits`() = runBlocking {
        val timeline = Timeline(this)
        val releaseReply = CompletableDeferred<Unit>()
        timeline.blockCommand = releaseReply
        timeline.send("lens")
        timeline.send("stop")
        timeline.send("rec")
        timeline.apply(Step.PREPARE, false, StopSource.CURRENT)
        assertEquals(0, timeline.encoderStops)
        timeline.send("stop")
        timeline.send("rec")
        timeline.apply(Step.FINALIZE, false, StopSource.CURRENT)
        releaseReply.complete(Unit)
        yield()

        assertEquals(1, timeline.encoderStops)
        assertEquals(1, timeline.recordings)
        assertEquals(1, timeline.saved)
    }

    private enum class Step { REC, PREPARE, STOP, DROP, RELINK, DROP_REPLACEMENT, SWAP, FINALIZE }
    private enum class StopSource { LOCAL, CURRENT, ORIGINAL }

    private fun orders(steps: List<Step>): Sequence<List<Step>> = sequence {
        if (steps.isEmpty()) yield(emptyList())
        for (step in steps) for (rest in orders(steps - step)) yield(listOf(step) + rest)
    }

    private class Timeline(private val scope: CoroutineScope) {
        private class Capture {
            val prepared = CompletableDeferred<Unit>()
            val published = CompletableDeferred<CommandResult>()
            var stopRequested = false
        }

        private val original = ControlChannel { true }
        private val replacement = ControlChannel { true }
        private var peer: ControlChannel? = original
        private var capture: Capture? = null
        private var id = 0L
        var blockCommand: CompletableDeferred<Unit>? = null
        var recordings = 0
            private set
        var encoderStops = 0
            private set
        var saved = 0
            private set
        var swapped = false
            private set
        private val commands = SessionCommands(
            { null }, { error("Unexpected outgoing Swap") },
            runLocal = { body, _ ->
                when (body.getString("do")) {
                    "rec" -> start()
                    "swap" -> {
                        check(capture == null)
                        swapped = true
                        CommandResult()
                    }
                    "lens" -> {
                        checkNotNull(blockCommand).await()
                        CommandResult()
                    }
                    else -> error("Unexpected command")
                }
            },
            admitStop = ::stop,
            recordingActive = { capture != null }
        ).also { it.open(original) }

        private suspend fun start(): CommandResult {
            if (swapped) return CommandResult("This phone is the remote")
            if (capture != null) return CommandResult()
            recordings++
            val attempt = Capture()
            capture = attempt
            attempt.prepared.await()
            return CommandResult()
        }

        private fun stop(): suspend () -> CommandResult {
            val attempt = capture ?: return { CommandResult() }
            if (!attempt.stopRequested) {
                attempt.stopRequested = true
                if (attempt.prepared.isCompleted) encoderStops++
            }
            return { attempt.published.await() }
        }

        fun send(action: String, link: ControlChannel = checkNotNull(peer)): kotlinx.coroutines.Job {
            val packet = Wire.packet(Wire.Type.COMMAND, JSONObject().put("id", ++id).put("do", action))
            return scope.launch(start = CoroutineStart.UNDISPATCHED) { commands.receive(link, packet) }
        }

        suspend fun apply(step: Step, localRec: Boolean, source: StopSource) {
            when (step) {
                Step.REC -> if (localRec) scope.launch(start = CoroutineStart.UNDISPATCHED) { start() } else send("rec")
                Step.PREPARE -> capture?.let {
                    it.prepared.complete(Unit)
                    if (it.stopRequested) encoderStops++
                }
                Step.STOP -> when (source) {
                    StopSource.LOCAL -> stop()
                    StopSource.CURRENT -> peer?.let { send("stop", it) }
                    StopSource.ORIGINAL -> send("stop", original)
                }
                Step.DROP, Step.DROP_REPLACEMENT -> {
                    commands.close(checkNotNull(peer))
                    peer = null
                }
                Step.RELINK -> {
                    peer = replacement
                    commands.open(replacement)
                }
                Step.SWAP -> {
                    val ticket = send("swap")
                    if (capture == null) ticket.join()
                }
                Step.FINALIZE -> capture?.let {
                    capture = null
                    saved++
                    it.published.complete(CommandResult(clip = "saved-$saved"))
                }
            }
            yield()
        }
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
            admitStop = ::requestStop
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
