@file:Suppress("DEPRECATION") // requestNetworkInfo still exposes the Wi-Fi Direct negotiation state.

package com.mbuchoff.camwich.link

import android.annotation.SuppressLint
import android.content.Context
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import com.mbuchoff.camwich.pairing.Pairing
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import kotlin.coroutines.resume

internal sealed interface DirectAttempt {
    data class Ready(val address: InetAddress) : DirectAttempt
    data object GroupAbsentTimeout : DirectAttempt
    data object Retry : DirectAttempt
}

internal enum class DirectHostGroup { LOST, EMPTY, OCCUPIED }

internal interface DirectPlatform {
    val wifiEnabled: Boolean
    fun close()
    suspend fun establish(pair: Pairing): DirectAttempt
    suspend fun resetJoinChannel(pair: Pairing)
    suspend fun hostGroup(pair: Pairing, address: InetAddress): DirectHostGroup
    suspend fun recycleEmptyHostGroup(pair: Pairing, onAttempt: () -> Unit): Boolean
    suspend fun cancelJoin()
    suspend fun leave(pair: Pairing?)
}

@SuppressLint("MissingPermission")
internal class DirectNetwork(private val context: Context, private val event: (String) -> Unit) : DirectPlatform {
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var channelGeneration = 0
    private var lastState: String? = null
    private val join = DirectJoinCallbacks()

    init {
        openChannel()
    }

    override val wifiEnabled get() = (wifi?.isWifiEnabled == true).also { if (!it) join.resolved() }

    private fun openChannel() {
        val generation = ++channelGeneration
        channel?.close()
        channel = manager?.initialize(context, context.mainLooper) {
            if (channelGeneration == generation) {
                event("Direct manager channel disconnected")
                channel = null
                openChannel()
            }
        }
        lastState = null
    }

    override fun close() {
        channelGeneration++
        channel?.close()
        channel = null
    }

    override suspend fun establish(pair: Pairing): DirectAttempt {
        val operation = if (pair.host) "Direct host" else "Direct join"
        val initial = observe(pair, operation)
        initial.address?.let {
            if (!pair.host) join.resolved()
            return DirectAttempt.Ready(it)
        }
        if (initial.group == Group.MATCHING) {
            val address = awaitDirectGroupAddress { observe(pair, operation).progress }
            if (address != null) {
                if (!pair.host) join.resolved()
                return DirectAttempt.Ready(address)
            }
            return DirectAttempt.Retry
        }
        if (initial.group != Group.ABSENT) return DirectAttempt.Retry
        if (!pair.host && join.outstanding) {
            val ch = channel
            if (ch != null) {
                // Android can have no group while it is still negotiating. Its network state
                // becomes IDLE when that negotiation ends, even if cancel never replied.
                join.reconcileAbsentGroup { reply ->
                    manager.requestNetworkInfo(ch) { reply(it?.detailedState == NetworkInfo.DetailedState.IDLE) }
                }
            }
            if (!join.outstanding) event("Direct join idle with no group")
            return if (join.outstanding) DirectAttempt.GroupAbsentTimeout else DirectAttempt.Retry
        }

        // The credentials exchanged by NFC let the joiner skip the system peer picker and confirmation.
        val config = WifiP2pConfig.Builder().setNetworkName(pair.network).setPassphrase(pair.password).build()
        event("$operation requested")
        val await = if (pair.host) ::awaitDirectAction else join::connect
        val success = action(operation, await) { ch, cb ->
            if (pair.host) {
                manager.createGroup(ch, config, cb)
            } else {
                manager.connect(ch, config, cb)
            }
        }
        if (!success) return DirectAttempt.Retry
        var sawOnlyAbsentGroup = initial.group != Group.MATCHING
        var lastGroup: Group? = null
        val established = awaitDirectGroupAddress(
            onSettling = { event("$operation waiting for the matching group's owner address") },
            observe = {
                val observation = observe(pair, operation)
                lastGroup = observation.group
                if (observation.group != Group.ABSENT) sawOnlyAbsentGroup = false
                observation.progress
            }
        )
        if (established != null) {
            if (!pair.host) join.resolved()
            event("$operation group ready")
            return DirectAttempt.Ready(established)
        }
        event("$operation timed out")
        event("$operation timeout group=${lastGroup?.name?.lowercase() ?: "unavailable"}")
        return if (!pair.host && sawOnlyAbsentGroup && lastGroup == Group.ABSENT) {
            DirectAttempt.GroupAbsentTimeout
        } else {
            DirectAttempt.Retry
        }
    }

    override suspend fun resetJoinChannel(pair: Pairing) {
        val observation = observe(pair, "Direct join")
        if (observation.group != Group.ABSENT) {
            event("Direct join recovery skipped group=${observation.group.name.lowercase()}")
            return
        }
        openChannel()
        event("Direct join recovery channelReady=${channel != null}")
    }

    override suspend fun hostGroup(pair: Pairing, address: InetAddress): DirectHostGroup {
        val observation = observe(pair, "Direct host")
        return when {
            observation.address != address -> DirectHostGroup.LOST
            observation.ownedEmptyGroup -> DirectHostGroup.EMPTY
            else -> DirectHostGroup.OCCUPIED
        }
    }

    override suspend fun recycleEmptyHostGroup(pair: Pairing, onAttempt: () -> Unit): Boolean {
        val current = group()?.value ?: return false
        if (current.networkName != pair.network || !current.isGroupOwner ||
            current.passphrase != pair.password || current.clientList.isNotEmpty()
        ) return false
        onAttempt()
        event("Direct host recovery removing matching empty group")
        if (!action("Direct host recovery group removal") { ch, cb -> manager.removeGroup(ch, cb) }) return false
        val removed = withTimeoutOrNull(3_000) {
            while (true) {
                val current = group()
                if (current != null && current.value?.networkName != pair.network) break
                delay(150)
            }
            true
        } == true
        event("Direct host recovery groupRemoved=$removed")
        return removed
    }

    private suspend fun observe(pair: Pairing, operation: String): Observation {
        val result = group()
        val network = result?.value
        val group = when {
            result == null -> Group.UNAVAILABLE
            network == null -> Group.ABSENT
            network.networkName == pair.network -> Group.MATCHING
            else -> Group.OTHER
        }
        val connection = if (group == Group.MATCHING) info() else null
        val address = connection?.groupOwnerAddress?.takeIf {
            connection.groupFormed && connection.isGroupOwner == pair.host && network?.isGroupOwner == pair.host
        }
        val ownedCredentials = pair.host && group == Group.MATCHING && network?.isGroupOwner == true &&
            network.passphrase == pair.password
        val state = buildString {
            append("$operation state group=${group.name.lowercase()}")
            if (network != null) {
                val clients = network.clientList
                append(" owner=${network.isGroupOwner} ownerStatus=${network.owner?.status}")
                append(" clients=${clients.size} clientStatuses=${clients.map { it.status }.sorted()}")
                append(" frequencyMHz=${network.frequency}")
                if (pair.host && group == Group.MATCHING && network.isGroupOwner) {
                    append(" credentialsMatch=$ownedCredentials")
                }
            }
            if (group == Group.MATCHING) {
                if (connection == null) {
                    append(" info=unavailable")
                } else {
                    append(" formed=${connection.groupFormed} infoOwner=${connection.isGroupOwner}")
                    append(" addressPresent=${connection.groupOwnerAddress != null}")
                }
            }
        }
        if (state != lastState) {
            event(state)
            lastState = state
        }
        val matchingJoiner = !pair.host && group == Group.MATCHING && network?.isGroupOwner == false
        return Observation(
            group, DirectGroupProgress(address, matchingJoiner),
            ownedCredentials && network?.clientList?.isEmpty() == true
        )
    }

    override suspend fun cancelJoin() {
        if (join.outstanding &&
            action("Direct join cancellation", join::cancel) { ch, cb -> manager.cancelConnect(ch, cb) }
        ) {
            event("Direct join cancellation acknowledged")
        }
    }

    override suspend fun leave(pair: Pairing?) {
        if (pair != null && group()?.value?.networkName == pair.network) {
            action("Direct group removal") { ch, cb -> manager.removeGroup(ch, cb) }
        }
    }

    private suspend fun group(): GroupReply? = withTimeoutOrNull(1_000) {
        val ch = channel ?: return@withTimeoutOrNull null
        suspendCancellableCoroutine { continuation ->
            manager.requestGroupInfo(ch) { continuation.resume(GroupReply(it)) }
        }
    }

    private suspend fun info(): WifiP2pInfo? = withTimeoutOrNull(1_000) {
        val ch = channel ?: return@withTimeoutOrNull null
        suspendCancellableCoroutine { continuation ->
            manager.requestConnectionInfo(ch) { continuation.resume(it) }
        }
    }

    private suspend fun action(
        operation: String,
        await: suspend (DirectAction) -> DirectActionReply? = ::awaitDirectAction,
        call: (WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit
    ): Boolean {
        val ch = channel
        if (ch == null) {
            event("$operation callback channel unavailable")
            return false
        }
        val outcome = await { reply ->
            call(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = reply(DirectActionReply())
                override fun onFailure(reason: Int) = reply(DirectActionReply(reason))
            })
        }
        if (outcome == null) {
            event("$operation callback timed out")
            return false
        }
        outcome.failure?.let {
            val reason = when (it) {
                WifiP2pManager.ERROR -> "ERROR"
                WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED"
                WifiP2pManager.BUSY -> "BUSY"
                WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS"
                else -> "UNKNOWN"
            }
            event("$operation callback failure reason=$it code=$reason")
            return false
        }
        return true
    }

    private enum class Group { UNAVAILABLE, ABSENT, MATCHING, OTHER }
    private data class Observation(val group: Group, val progress: DirectGroupProgress, val ownedEmptyGroup: Boolean) {
        val address get() = progress.address
    }
    private class GroupReply(val value: WifiP2pGroup?)
}
