package com.mbuchoff.camwich.link

import android.content.Context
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
import java.io.EOFException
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
    private val event: (String) -> Unit
) {
    private val network = directPlatform(context, event)
    private val change = Mutex()
    private var current: Pairing? = null
    private var job: Job? = null
    private var sockets = SocketOwnership()
    private val reconnect = ReconnectWindow()
    private var recovery = DirectRecovery(::directNow)
    private var generation = 0
    private var previousFailure: String? = null
    private var previousFailureAt = 0L

    suspend fun usePair(pair: Pairing?, tapped: Boolean = false): Boolean = change.withLock {
        val previous = current
        val sameNetwork = previous != null && pair != null && pair.id == previous.id
        val running = job?.isActive == true
        if (sameNetwork && running && (!tapped || !reconnect.canRestart(directNow()))) {
            return@withLock false
        }
        if (previous == null && pair == null) return@withLock false
        stopAttempt(departing = !sameNetwork)
        if (!sameNetwork) {
            network.leave(previous)
            recovery = DirectRecovery(::directNow)
        }
        current = pair
        if (pair != null) {
            val fingerprint = pair.diagnosticFingerprint(identity.phone)
            event("Direct pair fingerprint=$fingerprint host=${pair.host} source=${if (tapped) "tap" else "saved"}")
            val owner = SocketOwnership()
            sockets = owner
            val gen = generation
            reconnect.begin(directNow())
            job = scope.launch {
                var unreachableAttempts = 0
                while (isActive) {
                    while (!canConnect()) delay(150)
                    val enabled = network.wifiEnabled
                    onWaiting(enabled)
                    if (enabled && !pair.host && !recovery.recoverJoin {
                            network.cancelJoin()
                            network.resetJoinChannel(pair)
                        }
                    ) {
                        delay(350)
                        continue
                    }
                    val attempt = if (enabled) {
                        network.establish(pair)
                    } else {
                        DirectAttempt.Retry
                    }
                    if (attempt is DirectAttempt.Ready) {
                        val reachedSocket = serve(pair, attempt.address, owner, gen)
                        unreachableAttempts = if (reachedSocket) 0 else unreachableAttempts + 1
                        if (!pair.host && unreachableAttempts >= 2) {
                            // Android can report the last group after the host has restarted.
                            event("Direct host socket repeatedly unreachable")
                            network.leave(pair)
                            unreachableAttempts = 0
                        }
                    } else {
                        unreachableAttempts = 0
                    }
                    if (!pair.host) {
                        recovery.observeJoin(attempt)
                        network.cancelJoin()
                    }
                    delay(350)
                }
            }
        }
        true
    }

    suspend fun close() {
        try {
            change.withLock {
                stopAttempt(departing = true)
                network.leave(current, drain = true)
                current = null
            }
        } finally {
            sockets.close()
            network.close()
        }
    }

    private suspend fun stopAttempt(departing: Boolean) {
        generation++
        val interrupted = job
        if (interrupted != null) {
            sockets.close()
            interrupted.cancelAndJoin()
            job = null
            current?.takeUnless { it.host }?.let { network.cancelJoin(it.takeIf { departing }) }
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
                    connect(socket, gen, pair)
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
                    connect(socket, gen, pair)
                } finally {
                    owner.release(socket)
                }
            } catch (_: java.io.IOException) {
                // The group is usable before the host starts accepting connections.
                false
            } finally {
                owner.release(raw)
            }
        }
    }

    private suspend fun connect(socket: SSLSocket, gen: Int, pair: Pairing): Boolean {
        val connection = PeerConnection(socket)
        var authenticated = false
        try {
            connection.run(
                hello(),
                { packet ->
                    withContext(Dispatchers.Main.immediate) {
                        val linked = generation == gen && canConnect() && onHello(connection, packet)
                        if (linked) {
                            authenticated = true
                            network.authenticated(pair)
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
        } catch (error: Exception) {
            if (connection.stage != ConnectionStage.PACKET || error !is EOFException) {
                reportFailure(connection.stage, error)
            }
        } finally {
            if (generation == gen) reconnect.linkLost(directNow())
            onDisconnected(connection)
        }
        return authenticated
    }

    fun commandFailed(error: Exception) = reportFailure(ConnectionStage.COMMAND, error)

    private fun reportFailure(stage: ConnectionStage, error: Exception) {
        val failure = redactedConnectionFailure(stage, error)
        val now = directNow()
        if (failure != previousFailure || now - previousFailureAt >= 5_000) {
            event(failure)
            previousFailure = failure
            previousFailureAt = now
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

internal fun redactedConnectionFailure(stage: ConnectionStage, error: Exception): String =
    "Direct connection ended stage=${stage.name.lowercase()} type=${error.javaClass.simpleName.take(64)}"
