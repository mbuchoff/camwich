package com.mbuchoff.camwich

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mbuchoff.camwich.link.PinnedTls
import com.mbuchoff.camwich.pairing.Identity
import com.mbuchoff.camwich.pairing.Tap
import com.mbuchoff.camwich.pairing.Role
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class DebugControl : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.mbuchoff.camwich.DEBUG") return
        val session = CamwichSession.active
        val action = intent.getStringExtra("operation")
        if (action == "tls-loopback") {
            val completion = goAsync()
            Thread {
                val result = runCatching { tlsLoopback(context) }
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
                "rec", "stop" -> {
                    active.action(action)
                    "ok"
                }
                "state" -> {
                    val state = CamwichSession.state.value
                    "ready=${state.cameraReady} role=${state.role?.wire} rec=${state.recording} ms=${state.recMs} " +
                        "lens=${state.lens} jpeg=${CamwichSession.frame.value?.size ?: 0} clip=${state.lastClip} error=${state.error}"
                }
                else -> "unknown operation"
            }
        }.getOrElse { "refused: ${it.javaClass.simpleName}" }
    }

    private fun tlsLoopback(context: Context): String {
        val local = Identity.open(context)
        val loopback = InetAddress.getLoopbackAddress()
        val tls = PinnedTls(local.key, local.phone.key)
        tls.listen(loopback, 0).use { server ->
            server.soTimeout = 3_000
            val accepted = FutureTask {
                (server.accept() as SSLSocket).use { connection ->
                    connection.soTimeout = 3_000
                    connection.startHandshake()
                    check(connection.inputStream.read() == 42)
                    connection.outputStream.write(29)
                    connection.session.protocol
                }
            }
            Thread({
                accepted.run()
                runCatching { accepted.get() }.onFailure {
                    android.util.Log.w("CamwichTlsFixture", "Loopback server failed", it)
                }
            }, "Camwich TLS fixture").start()
            Socket().use { raw ->
                tls.connect(raw, loopback, server.localPort).use { connection ->
                    connection.soTimeout = 3_000
                    connection.startHandshake()
                    connection.outputStream.write(42)
                    check(connection.inputStream.read() == 29)
                    check(connection.session.protocol == accepted.get(3, TimeUnit.SECONDS))
                    return "ok: ${connection.session.protocol} mutual authentication"
                }
            }
        }
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    private fun decode(intent: Intent): ByteArray = Base64.getDecoder().decode(requireNotNull(intent.getStringExtra("apdu")))

    private companion object {
        var offer: CamwichSession.ReaderOffer? = null
    }
}
