package com.mbuchoff.camwich

import android.os.SystemClock
import com.mbuchoff.camwich.link.ControlChannel
import com.mbuchoff.camwich.pairing.Pairing
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal class SessionCommands(
    private val currentPair: () -> Pairing?,
    private val applySwap: suspend (Pairing) -> CommandResult,
    private val runLocal: suspend (JSONObject, Long) -> CommandResult,
    private val failure: (String) -> Unit,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val reconcile: (ControlChannel) -> Unit = {},
    private val latchStop: () -> (suspend () -> CommandResult)? = { null }
) {
    private class Pending(
        val action: String,
        val swapFrom: Pairing?,
        val result: CompletableDeferred<CommandResult>
    )
    private val outstanding = mutableMapOf<Long, Pending>()
    private val answered = LinkedHashMap<Long, Wire.Packet>()
    private val incoming = Mutex()
    private var peer: ControlChannel? = null
    private var id = 0L
    private var highestReceived = 0L
    private var preparingRecOn: ControlChannel? = null
    private var lastZoom = -100L
    private var lastZoomRatio: Float? = null
    private var zoomRequest = 0L
    val swapping get() = outstanding.values.any { it.action == "swap" }

    fun open(connection: ControlChannel) {
        peer = connection
        answered.clear()
        lastZoom = -100
        invalidatePendingZoom()
        highestReceived = 0
    }

    fun invalidatePendingZoom() {
        zoomRequest++
        lastZoomRatio = null
    }

    fun close(connection: ControlChannel) {
        if (peer !== connection) return
        peer = null
        answered.clear()
        val pending = outstanding.values.toList()
        outstanding.clear()
        pending.forEach {
            val text = if (it.action == "stop") "STOP not confirmed" else "Connection lost"
            it.result.complete(CommandResult(text))
        }
    }

    suspend fun send(action: String, lens: String? = null, zoom: Float? = null, finalZoom: Boolean = false): CommandResult {
        val connection = peer ?: return CommandResult("Connection lost")
        when (action) {
            "zoom" -> {
                val request = ++zoomRequest
                if (finalZoom && zoom == lastZoomRatio) return CommandResult()
                while (true) {
                    val now = nowMs()
                    val remaining = 100 - (now - lastZoom)
                    if (remaining <= 0) {
                        lastZoom = now
                        lastZoomRatio = zoom
                        break
                    }
                    if (!finalZoom) return CommandResult()
                    delay(remaining)
                    if (peer !== connection || request != zoomRequest) return CommandResult()
                }
            }
            "lens" -> invalidatePendingZoom()
            "swap" -> {
                if (swapping) return CommandResult()
                invalidatePendingZoom()
            }
        }
        val commandId = ++id
        val command = JSONObject().put("id", commandId).put("do", action)
        lens?.let { command.put("lens", it) }
        zoom?.let { command.put("zoom", it.toDouble()) }
        val snapshot = if (action == "swap") currentPair() else null
        val result = CompletableDeferred<CommandResult>()
        outstanding[commandId] = Pending(action, snapshot, result)
        return try {
            val transmitted = connection.sendControl(Wire.packet(Wire.Type.COMMAND, command))
            val answer = if (transmitted) withTimeoutOrNull(2_000) { result.await() } else null
            if (answer == null && action == "swap" && peer === connection) reconcile(connection)
            val confirmed = answer ?: CommandResult(if (action == "stop") "STOP not confirmed" else "Command not confirmed")
            confirmed.error?.let(failure)
            confirmed
        } finally {
            outstanding.remove(commandId)
        }
    }

    suspend fun receive(
        connection: ControlChannel,
        packet: Wire.Packet,
        receivedAt: Long = System.currentTimeMillis(),
        stopConfirmed: (String) -> Unit = {}
    ) {
        val body = packet.json()
        val commandId = body.getLong("id")
        require(commandId > 0)
        when (packet.type) {
            Wire.Type.COMMAND -> {
                if (peer !== connection) return
                val fresh = commandId > highestReceived
                if (fresh) highestReceived = commandId
                val action = body.optString("do")
                // A STOP received during REC preparation must survive the link closing.
                // Capture the result of that recording so the queued reply cannot stop a later one.
                val stop = if (fresh && action == "stop" && preparingRecOn === connection) latchStop() else null
                incoming.withLock {
                    if (peer !== connection) return@withLock
                    answered[commandId]?.let {
                        connection.sendControl(it)
                        return@withLock
                    }
                    if (!fresh) {
                        val expired = JSONObject().put("id", commandId).put("ok", false).put("error", "Command expired")
                        connection.sendControl(Wire.packet(Wire.Type.ANSWER, expired))
                        return@withLock
                    }
                    val result = if (stop != null) stop() else {
                        if (action == "rec") preparingRecOn = connection
                        try {
                            runLocal(body, receivedAt)
                        } finally {
                            preparingRecOn = null
                        }
                    }
                    if (peer !== connection) return@withLock
                    val answer = JSONObject().put("id", commandId).put("ok", result.error == null)
                    result.error?.let { answer.put("error", it) }
                    result.clip?.let { answer.put("clip", it) }
                    val reply = Wire.packet(Wire.Type.ANSWER, answer)
                    answered[commandId] = reply
                    if (answered.size > 256) answered.remove(answered.keys.first())
                    connection.sendControl(reply)
                    result.afterReply?.invoke()
                }
            }
            Wire.Type.ANSWER -> {
                if (peer !== connection) return
                val pending = outstanding[commandId] ?: return
                if (pending.result.isCompleted) return
                val error = if (body.getBoolean("ok")) null else body.optString("error", "Command refused")
                val clip = if (body.isNull("clip")) null else body.getString("clip")
                if (pending.action == "stop" && error == null && clip != null) stopConfirmed(clip)
                val swapFrom = pending.swapFrom
                val result = if (error == null && swapFrom != null) applySwap(swapFrom) else CommandResult(error, clip)
                result.afterReply?.invoke()
                if (error == null && swapFrom != null && result.error != null && peer === connection) reconcile(connection)
                pending.result.complete(result)
            }
            else -> Unit
        }
    }
}

internal data class CommandResult(
    val error: String? = null,
    val clip: String? = null,
    val afterReply: (() -> Unit)? = null
)
