package com.mbuchoff.camwich

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import com.mbuchoff.camwich.link.PinnedTls
import com.mbuchoff.camwich.pairing.Identity
import com.mbuchoff.camwich.pairing.Pairing
import com.mbuchoff.camwich.pairing.Role
import com.mbuchoff.camwich.pairing.Tap
import com.mbuchoff.camwich.protocol.LiveFrame
import com.mbuchoff.camwich.protocol.ClipData
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** A scripted peer at the normal TLS and Wire boundary, on an emulator's loopback interface. */
internal class LocalPeerFixture(name: String) : AutoCloseable {
    private val key = FixtureIdentity(name)
    private val address = InetAddress.getLoopbackAddress()
    private data class Received(val packet: Wire.Packet, val atMs: Long)
    private val received = ArrayBlockingQueue<Received>(128)
    @Volatile private var scope: CoroutineScope? = null
    @Volatile private var server: SSLServerSocket? = null
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var helloSent = false
    @Volatile private var status = "closed"
    private var pairing: Pairing? = null
    private var frameNumber = 0

    fun tap(app: CamwichSession, appReads: Boolean): JSONObject {
        if (appReads) {
            val select = Tap.respond(key.phone, pairing, Tap.SELECT, accepting = true, recording = false)
            val offer = checkNotNull(app.readerOffer(select.response))
            val reply = Tap.respond(key.phone, pairing, offer.command, accepting = true, recording = false)
            check(reply.pair != null || reply.samePair)
            pairing = reply.pair ?: pairing
            app.finishRead(offer, reply.response)
        } else {
            val hello = Tap.body(app.card(Tap.SELECT))
            val reply = app.card(Tap.request(key.phone, pairing))
            pairing = Tap.readReply(key.phone, hello, pairing, reply)
        }
        return info()
    }

    fun info() = JSONObject().put("phone", key.phone.id).put("pair", pairing?.id)
        .put("role", pairing?.role?.wire).put("swaps", pairing?.swaps).put("status", status)

    fun open(context: Context, holdHello: Boolean, version: Int) {
        val pair = checkNotNull(pairing)
        disconnect()
        val attempt = CoroutineScope(Dispatchers.IO)
        scope = attempt
        status = "opening"
        attempt.launch {
            try {
                val app = Identity.open(context)
                val tls = PinnedTls(key.key, app.phone.key)
                val peer = if (pair.host) accept(tls) else connect(tls)
                peer.use {
                    if (!isActive) return@launch
                    socket = peer
                    peer.tcpNoDelay = true
                    peer.soTimeout = 4_000
                    peer.startHandshake()
                    val stream = DataOutputStream(peer.outputStream.buffered())
                    output = stream
                    status = "authenticated"
                    if (!holdHello) hello(version)
                    val ping = launch {
                        try {
                            while (isActive) {
                                delay(350)
                                sendHeartbeat(stream)
                            }
                        } catch (_: IOException) {
                            // Losing the fixture socket ends both its reader and heartbeat.
                            runCatching { peer.close() }
                        }
                    }
                    try {
                        val input = DataInputStream(peer.inputStream.buffered())
                        while (isActive) {
                            val packet = Wire.read(input)
                            if (packet.type != null && packet.type != Wire.Type.PING && packet.type != Wire.Type.FRAME) {
                                val arrival = Received(packet, SystemClock.elapsedRealtime())
                                if (!received.offer(arrival)) {
                                    received.poll()
                                    received.offer(arrival)
                                }
                            }
                        }
                    } finally {
                        ping.cancel()
                    }
                }
            } catch (failure: Exception) {
                if (isActive) status = "closed ${failure.javaClass.simpleName}"
            } finally {
                if (scope === attempt) {
                    output = null
                    socket = null
                    helloSent = false
                }
            }
        }
    }

    private fun accept(tls: PinnedTls): SSLSocket =
        tls.listen(address, Wire.PORT).use { listening ->
            server = listening
            try {
                listening.soTimeout = 5_000
                listening.accept() as SSLSocket
            } finally {
                if (server === listening) server = null
            }
        }

    private suspend fun connect(tls: PinnedTls): SSLSocket {
        repeat(20) {
            val client = Socket()
            try {
                return tls.connect(client, address, Wire.PORT)
            } catch (_: java.io.IOException) {
                client.close()
                delay(150)
            }
        }
        throw SocketTimeoutException("Local Camwich host did not open its listener")
    }

    fun hello(version: Int, role: Role? = null, swaps: Long? = null) {
        val pair = checkNotNull(pairing)
        check(!helloSent)
        val body = JSONObject().put("v", version).put("app", "Fixture version $version")
            .put("name", key.phone.name).put("role", (role ?: pair.role).wire)
            .put("swaps", swaps ?: pair.swaps)
        send(Wire.packet(Wire.Type.HELLO, body))
        helloSent = true
    }

    fun rememberRole(role: Role, swaps: Long) {
        pairing = checkNotNull(pairing).withRole(role, swaps)
    }

    @Synchronized
    fun send(packet: Wire.Packet) {
        Wire.write(checkNotNull(output) { "Peer is not authenticated" }, packet)
    }

    @Synchronized
    private fun sendHeartbeat(stream: DataOutputStream) {
        if (output === stream && helloSent) Wire.write(stream, Wire.ping)
    }

    fun drain(): JSONArray {
        val packets = mutableListOf<Received>()
        received.drainTo(packets)
        return JSONArray(packets.map { arrival ->
            val packet = arrival.packet
            val data = if (packet.type == Wire.Type.CLIP_DATA) {
                val clip = ClipData.decode(packet)
                JSONObject().put("size", packet.data.size).put("clip", clip.clip).put("total", clip.total)
                    .put("offset", clip.offset).put("bytes", clip.data.size)
            } else packet.json()
            JSONObject().put("type", packet.type?.name).put("body", data).put("atMs", arrival.atMs)
        })
    }

    suspend fun frames(count: Int, recording: Boolean, initialTimeUs: Long, skip: Int = 0) {
        frameNumber += skip
        repeat(count) { step ->
            val seq = ++frameNumber
            val bitmap = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
            val jpeg = try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.rgb(17, 60, 95))
                val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 64f }
                canvas.drawText(seq.toString(), 55f, 110f, ink)
                ByteArrayOutputStream().use { bytes ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, bytes))
                    bytes.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
            send(LiveFrame(seq, initialTimeUs + step * 66_667L, recording, jpeg).packet())
            if (step < count - 1) delay(66)
        }
    }

    fun disconnect() {
        scope?.cancel()
        scope = null
        server?.close()
        socket?.close()
        server = null
        socket = null
        output = null
        helloSent = false
        received.clear()
        status = "closed"
    }

    override fun close() {
        disconnect()
        key.close()
    }
}
