package com.mbuchoff.camwich

import android.os.SystemClock
import com.mbuchoff.camwich.link.ControlChannel
import com.mbuchoff.camwich.pairing.Pairing
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal class SessionCommands(
    private val currentPair: () -> Pairing?,
    private val applySwap: suspend (Pairing) -> CommandResult,
    private val runLocal: suspend (JSONObject, Long) -> CommandResult,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val reconcile: (ControlChannel) -> Unit = {},
    private val admitStop: () -> (suspend () -> CommandResult) = { { CommandResult() } },
    private val recordingActive: () -> Boolean = { false }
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
    private var incomingSwap: ControlChannel? = null
    private var lastZoom = -100L
    private var lastZoomRatio: Float? = null
    private var zoomRequest = 0L
    val swapping get() = incomingSwap != null || outstanding.values.any { it.action == "swap" }

    fun open(connection: ControlChannel) {
        peer = connection
        incomingSwap = null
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
        incomingSwap = null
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
                if (finalZoom && zoom == lastZoomRatio) return CommandResult(skipped = true)
                while (true) {
                    val now = nowMs()
                    val remaining = 100 - (now - lastZoom)
                    if (remaining <= 0) {
                        lastZoom = now
                        lastZoomRatio = zoom
                        break
                    }
                    if (!finalZoom) return CommandResult(skipped = true)
                    delay(remaining)
                    if (peer !== connection || request != zoomRequest) return CommandResult(skipped = true)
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
            answer ?: CommandResult(if (action == "stop") "STOP not confirmed" else "Command not confirmed")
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
            Wire.Type.COMMAND -> coroutineScope {
                if (peer !== connection) return@coroutineScope
                val fresh = commandId > highestReceived
                if (fresh) highestReceived = commandId
                val action = body.optString("do")
                // Admit recording operations before waiting for earlier replies. REC reserves its
                // attempt before suspending; STOP captures that attempt even across a relink.
                val rec = if (fresh && action == "rec") {
                    async(start = CoroutineStart.UNDISPATCHED) { runLocal(body, receivedAt) }
                } else null
                val stop = if (fresh && action == "stop") admitStop() else null
                val swap = fresh && action == "swap"
                val swapError = when {
                    swap && recordingActive() -> "Stop recording before swapping"
                    swap && incomingSwap != null -> "Wait for Swap to finish"
                    else -> null
                }
                val ownSwap = swap && swapError == null
                if (ownSwap) incomingSwap = connection
                try {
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
                        val result = when {
                            rec != null -> rec.await()
                            stop != null -> stop()
                            swapError != null -> CommandResult(swapError)
                            else -> runLocal(body, receivedAt)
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
                } finally {
                    if (ownSwap && incomingSwap === connection) incomingSwap = null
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
    val afterReply: (() -> Unit)? = null,
    val skipped: Boolean = false
)
