package com.mbuchoff.camwich.link

import android.content.Context
import android.os.SystemClock
import com.mbuchoff.camwich.pairing.Identity
import com.mbuchoff.camwich.pairing.Pairing
import com.mbuchoff.camwich.protocol.Wire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLSocket

class DirectLink(
    context: Context,
    private val scope: CoroutineScope,
    private val identity: Identity,
    private val canConnect: () -> Boolean,
    private val onWaiting: (Boolean) -> Unit,
    private val hello: () -> Wire.Packet,
    private val onHello: (PeerConnection, Wire.Packet) -> Boolean,
    private val onPacket: suspend (PeerConnection, Wire.Packet) -> Unit,
    private val onDisconnected: (PeerConnection) -> Unit,
    private val onPreviewCounts: (second: Long, sent: Int, received: Int) -> Unit,
    private val event: (String) -> Unit,
    private val simulateAbsentJoin: () -> Boolean = { false }
) {
    private val network = DirectNetwork(context, event)
    private val change = Mutex()
    private var current: Pairing? = null
    private var job: Job? = null
    private var sockets = SocketOwnership()
    private val reconnect = ReconnectWindow()
    private var recovery = DirectRecovery(SystemClock::elapsedRealtime)
    private var generation = 0

    suspend fun usePair(pair: Pairing?, tapped: Boolean = false): Boolean = change.withLock {
        val previous = current
        val sameNetwork = previous != null && pair != null && pair.id == previous.id
        val running = job?.isActive == true
        if (sameNetwork && running && (!tapped || !reconnect.canRestart(SystemClock.elapsedRealtime()))) {
            return@withLock false
        }
        if (previous == null && pair == null) return@withLock false
        stopAttempt()
        if (!sameNetwork) {
            network.leave(previous)
            recovery = DirectRecovery(SystemClock::elapsedRealtime)
        }
        current = pair
        if (pair != null) {
            val fingerprint = pair.diagnosticFingerprint(identity.phone)
            event("Direct pair fingerprint=$fingerprint host=${pair.host} source=${if (tapped) "tap" else "saved"}")
            val owner = SocketOwnership()
            sockets = owner
            val gen = generation
            reconnect.begin(SystemClock.elapsedRealtime())
            job = scope.launch {
                var unreachableAttempts = 0
                while (isActive) {
                    while (!canConnect()) delay(150)
                    val enabled = network.wifiEnabled
                    onWaiting(enabled)
                    val attempt = if (enabled) {
                        network.establish(pair, simulateAbsent = !pair.host && simulateAbsentJoin())
                    } else {
                        DirectAttempt.Retry
                    }
                    if (attempt is DirectAttempt.Ready) {
                        val reachedSocket = serve(pair, attempt.address, owner, gen)
                        unreachableAttempts = if (reachedSocket) 0 else unreachableAttempts + 1
                        if (!pair.host && unreachableAttempts >= 2) {
                            // Android can report the last group after the host has restarted.
                            event("Dropping a Direct group whose host socket is unreachable")
                            network.leave(pair)
                            unreachableAttempts = 0
                        }
                    } else {
                        unreachableAttempts = 0
                    }
                    if (!pair.host) {
                        network.cancelJoin()
                        if (recovery.joinTimedOut(attempt == DirectAttempt.GroupAbsentTimeout)) {
                            network.resetJoinChannel(pair)
                        }
                    }
                    delay(350)
                }
            }
        }
        true
    }

    suspend fun close() = change.withLock {
        stopAttempt()
        network.leave(current)
        current = null
        network.close()
    }

    private suspend fun stopAttempt() {
        generation++
        val interrupted = job
        if (interrupted != null) {
            sockets.close()
            interrupted.cancelAndJoin()
            job = null
            if (current?.host == false) network.cancelJoin()
        }
    }

    private suspend fun serve(pair: Pairing, address: InetAddress, owner: SocketOwnership, gen: Int): Boolean {
        val tls = PinnedTls(identity.key, pair.peer.key)
        return if (pair.host) {
            val server = try {
                withContext(Dispatchers.IO) { owner.track(tls.listen(address, Wire.PORT)) }
            } catch (_: java.io.IOException) {
                return false
            }
            try {
                while (true) {
                    val group = network.hostGroup(pair, address)
                    if (group == DirectHostGroup.LOST) {
                        recovery.hostGroupEmpty(empty = false)
                        break
                    }
                    val enabled = canConnect()
                    val recycle = recovery.hostGroupEmpty(enabled && group == DirectHostGroup.EMPTY)
                    if (!enabled) {
                        delay(150)
                        continue
                    }
                    if (recycle && network.recycleEmptyHostGroup(pair, recovery::hostRecycleAttempted)) break
                    val socket = try {
                        withContext(Dispatchers.IO) { owner.track(server.accept() as SSLSocket) }
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: java.io.IOException) {
                        break
                    }
                    recovery.hostGroupEmpty(empty = false)
                    connect(socket, gen)
                    owner.release(socket)
                }
            } finally {
                owner.release(server)
            }
            true
        } else {
            val raw = owner.track(Socket())
            try {
                val socket = withContext(Dispatchers.IO) { owner.track(tls.connect(raw, address, Wire.PORT)) }
                try {
                    connect(socket, gen)
                } finally {
                    owner.release(socket)
                }
                true
            } catch (_: java.io.IOException) {
                // The group is usable before the host starts accepting connections.
                false
            } finally {
                owner.release(raw)
            }
        }
    }

    private suspend fun connect(socket: SSLSocket, gen: Int) {
        val connection = PeerConnection(socket)
        try {
            connection.run(
                hello(),
                { packet ->
                    withContext(Dispatchers.Main.immediate) {
                        val linked = generation == gen && canConnect() && onHello(connection, packet)
                        if (linked) {
                            reconnect.linked()
                            recovery.linked()
                        }
                        linked
                    }
                },
                { packet -> withContext(Dispatchers.Main.immediate) { if (generation == gen) onPacket(connection, packet) } },
                onPreviewCounts
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A bad handshake, malformed envelope, or missing heartbeat ends this connection.
        } finally {
            if (generation == gen) reconnect.linkLost(SystemClock.elapsedRealtime())
            onDisconnected(connection)
        }
    }

    private class SocketOwnership : Closeable {
        private val sockets = mutableSetOf<Closeable>()
        private var closed = false

        @Synchronized
        fun <T : Closeable> track(socket: T): T {
            if (closed) {
                runCatching { socket.close() }
                throw java.net.SocketException("Link attempt ended")
            }
            sockets.add(socket)
            return socket
        }

        @Synchronized
        fun release(socket: Closeable) {
            sockets.remove(socket)
            runCatching { socket.close() }
        }

        @Synchronized
        override fun close() {
            closed = true
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }
    }
}
