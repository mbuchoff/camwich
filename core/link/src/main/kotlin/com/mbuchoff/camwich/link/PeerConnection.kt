package com.mbuchoff.camwich.link

import android.os.SystemClock
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket

fun interface ControlChannel {
    fun sendControl(packet: Wire.Packet): Boolean
}

internal enum class ConnectionStage { HANDSHAKE, HELLO, PACKET, COMMAND }

class PeerConnection internal constructor(private val socket: SSLSocket) : ControlChannel {
    private val controls = Channel<Wire.Packet>(64)
    private val clips = Channel<Wire.Packet>(1)
    private val frame = AtomicReference<Wire.Packet?>()
    private val outgoing = Channel<Unit>(Channel.CONFLATED)
    internal var receivedHello = false
        private set
    internal var stage = ConnectionStage.HANDSHAKE
        private set

    override fun sendControl(packet: Wire.Packet): Boolean {
        val accepted = controls.trySend(packet).isSuccess
        if (accepted) outgoing.trySend(Unit) else close()
        return accepted
    }

    fun sendFrame(packet: Wire.Packet) {
        frame.set(packet)
        outgoing.trySend(Unit)
    }

    suspend fun sendClip(packet: Wire.Packet) {
        clips.send(packet)
        outgoing.trySend(Unit)
    }

    fun close() {
        controls.close()
        clips.close()
        outgoing.close()
        runCatching { socket.close() }
    }

    internal suspend fun run(
        hello: Wire.Packet,
        onHello: suspend (Wire.Packet) -> Boolean,
        onPacket: suspend (Wire.Packet) -> Unit,
        onPreviewCounts: (second: Long, sent: Int, received: Int) -> Unit
    ) = withContext(Dispatchers.IO) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 3_000
            socket.startHandshake()
            check(socket.session.protocol == PinnedTls.PROTOCOL)
            stage = ConnectionStage.HELLO
            val input = DataInputStream(socket.inputStream.buffered())
            val output = DataOutputStream(socket.outputStream.buffered())
            Wire.write(output, hello)
            val received = Wire.read(input)
            require(received.type == Wire.Type.HELLO)
            receivedHello = true
            if (!onHello(received)) return@withContext
            stage = ConnectionStage.PACKET
            coroutineScope {
                val counts = PreviewFrameCounts(SystemClock::elapsedRealtime)
                val reporter = launch {
                    while (isActive) {
                        delay(1_000)
                        counts.drain().forEach { sample -> onPreviewCounts(sample.second, sample.sent, sample.received) }
                    }
                }
                val writer = launch {
                    try {
                        while (isActive) {
                            val packet = controls.tryReceive().getOrNull() ?: frame.getAndSet(null)
                                ?: clips.tryReceive().getOrNull()
                            if (packet != null) {
                                Wire.write(output, packet)
                                if (packet.type == Wire.Type.FRAME) counts.sent()
                            } else if (withTimeoutOrNull(400) { outgoing.receiveCatching() } == null) {
                                Wire.write(output, Wire.ping)
                            }
                        }
                    } finally {
                        close()
                    }
                }
                try {
                    while (isActive) {
                        val packet = Wire.read(input)
                        if (packet.type == Wire.Type.FRAME) counts.received()
                        if (packet.type != null && packet.type != Wire.Type.PING) onPacket(packet)
                    }
                } finally {
                    close()
                    writer.cancel()
                    reporter.cancel()
                }
            }
        } finally {
            close()
        }
    }
}
