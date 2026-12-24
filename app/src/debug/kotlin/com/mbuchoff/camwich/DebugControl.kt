package com.mbuchoff.camwich

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.mbuchoff.camwich.camera.CameraFixtures
import com.mbuchoff.camwich.link.LocalDirectFixture
import com.mbuchoff.camwich.pairing.Tap
import com.mbuchoff.camwich.pairing.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Base64

class DebugControl : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.mbuchoff.camwich.DEBUG") return
        val session = CamwichSession.active
        val action = intent.getStringExtra("operation")
        if (action?.startsWith("virtual-") == true) {
            val completion = goAsync()
            CoroutineScope(Dispatchers.Main.immediate).launch {
                try {
                    completion.resultData = LocalFixtureControl.handle(context, intent, action)
                } catch (error: Exception) {
                    android.util.Log.w("CamwichLocalFixture", "Operation failed: $action", error)
                    completion.resultData = "refused: ${error.javaClass.simpleName}"
                } finally {
                    completion.finish()
                }
            }
            return
        }
        if (action == "tls-loopback" || action == "tls-reject") {
            val completion = goAsync()
            Thread {
                val result = runCatching { TlsFixture.run(context, reject = action == "tls-reject") }
                completion.resultData = result.getOrElse {
                    android.util.Log.w("CamwichTlsFixture", "Loopback client failed", it)
                    "failed: ${it.javaClass.simpleName}"
                }
                completion.finish()
            }.start()
            return
        }
        resultData = runCatching {
            val active = checkNotNull(session) { "no active session" }
            when (action) {
                "select" -> encode(active.card(Tap.SELECT))
                "pair" -> encode(active.card(decode(intent)))
                "request" -> {
                    val next = checkNotNull(active.readerOffer(decode(intent))) { "reader unavailable" }
                    offer = next
                    encode(next.command)
                }
                "finish" -> {
                    val pending = checkNotNull(offer) { "no pending exchange" }
                    offer = null
                    active.finishRead(pending, decode(intent))
                    "ok"
                }
                "camera-fixture" -> {
                    check(CamwichSession.state.value.nfcReady)
                    CamwichSession.state.value = CamwichSession.state.value.copy(linked = true, role = Role.CAMERA, waitingForTap = false)
                    active.refreshCameraPermission()
                    "ok"
                }
                "remote-fixture" -> {
                    check(CamwichSession.state.value.nfcReady)
                    CamwichSession.state.value = CamwichSession.state.value.copy(linked = true, role = Role.REMOTE, waitingForTap = false)
                    active.refreshCameraPermission()
                    "ok"
                }
                "test-pattern" -> {
                    CameraFixtures.pattern = intent.getBooleanExtra("enabled", true)
                    "ok"
                }
                "dump-frame" -> {
                    val jpeg = checkNotNull(CamwichSession.frame.value)
                    val file = checkNotNull(context.getExternalFilesDir(null)).resolve("debug-live.jpg")
                    file.writeBytes(jpeg)
                    "ok"
                }
                "hold-link" -> {
                    val delay = intent.getIntExtra("seconds", 20).coerceIn(1, 120)
                    SessionLimits.reconnectAfter = SystemClock.elapsedRealtime() + delay * 1_000L
                    active.closeConnection()
                    "ok"
                }
                "simulate-absent-join" -> {
                    val count = intent.getIntExtra("count", 5).coerceIn(0, 15)
                    check(count == 0 || (active.isDirectJoiner() && CamwichSession.state.value.linked))
                    LocalDirectFixture.absentJoinAttempts.set(count)
                    if (count > 0) active.closeConnection()
                    "ok"
                }
                "drop-first-frames" -> {
                    SessionLimits.skipFrames.set(intent.getIntExtra("count", 5).coerceIn(0, 100))
                    "ok"
                }
                "idle-timeout" -> {
                    SessionLimits.idleMs = intent.getIntExtra("seconds", 20).coerceIn(1, 600) * 1_000L
                    "ok"
                }
                "offline-fixture" -> {
                    val state = CamwichSession.state.value
                    check(state.role == Role.REMOTE)
                    CamwichSession.state.value = state.copy(linked = false, headline = "Reconnecting…", waitingForTap = true)
                    "ok"
                }
                "rec", "stop" -> {
                    active.action(action)
                    "ok"
                }
                "delete-test-clip" -> {
                    val id = requireNotNull(intent.getStringExtra("clip"))
                    val uri = checkNotNull(active.savedClipUri(id))
                    check(context.contentResolver.delete(uri, null, null) == 1)
                    "ok"
                }
                "state" -> {
                    val state = CamwichSession.state.value
                    "ready=${state.cameraReady} role=${state.role?.wire} rec=${state.recording} ms=${state.recMs} " +
                        "lens=${state.lens} jpeg=${CamwichSession.frame.value?.size ?: 0} clip=${state.lastClip} error=${state.error}"
                }
                "lens-state" -> {
                    val state = CamwichSession.state.value
                    val choices = state.lensButtons.joinToString("|") { "${it.id}:${it.label}:${it.zoom}" }
                    "lens=${state.lens} zoom=${state.zoom} choices=$choices"
                }
                else -> "unknown operation"
            }
        }.getOrElse { "refused: ${it.javaClass.simpleName}" }
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    private fun decode(intent: Intent): ByteArray = Base64.getDecoder().decode(requireNotNull(intent.getStringExtra("apdu")))

    private companion object {
        var offer: CamwichSession.ReaderOffer? = null
    }
}
