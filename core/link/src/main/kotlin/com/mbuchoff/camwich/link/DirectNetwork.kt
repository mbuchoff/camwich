package com.mbuchoff.camwich.link

import android.annotation.SuppressLint
import android.content.Context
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

@SuppressLint("MissingPermission")
internal class DirectNetwork(context: Context, private val event: (String) -> Unit) {
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel = openChannel(context)
    private var lastState: String? = null

    val wifiEnabled get() = wifi?.isWifiEnabled == true

    private fun openChannel(context: Context): WifiP2pManager.Channel? =
        manager?.initialize(context, context.mainLooper) {
            event("Direct manager channel disconnected")
            channel = openChannel(context)
        }

    suspend fun establish(pair: Pairing): InetAddress? {
        val operation = if (pair.host) "Direct host" else "Direct join"
        val initial = observe(pair, operation)
        initial.address?.let { return it }
        if (initial.group == Group.OTHER) return null
        if (initial.group == Group.MATCHING) {
            // Android can publish the group before its connection information is ready.
            // A second createGroup/connect call would compete with that group.
            delay(150)
            val settled = observe(pair, operation)
            settled.address?.let { return it }
            if (settled.group == Group.OTHER) return null
        }

        // The credentials exchanged by NFC let the joiner skip the system peer picker and confirmation.
        val config = WifiP2pConfig.Builder().setNetworkName(pair.network).setPassphrase(pair.password).build()
        event("$operation requested")
        val success = action(operation) { ch, cb ->
            if (pair.host) manager.createGroup(ch, config, cb) else manager.connect(ch, config, cb)
        }
        if (!success) {
            event("$operation refused")
            return null
        }
        return awaitAddress(pair, operation)
    }

    private suspend fun awaitAddress(pair: Pairing, operation: String): InetAddress? {
        val established = awaitDirectGroupAddress(
            onSettling = { event("$operation waiting for the matching group's owner address") },
            observe = { observe(pair, operation).progress }
        )
        event(if (established == null) "$operation timed out" else "$operation group ready")
        return established
    }

    suspend fun valid(pair: Pairing, address: InetAddress): Boolean = observe(pair, "Direct host").address == address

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
        val state = buildString {
            append("$operation state group=${group.name.lowercase()}")
            if (network != null) {
                val clients = network.clientList
                append(" owner=${network.isGroupOwner} ownerStatus=${network.owner?.status}")
                append(" clients=${clients.size} clientStatuses=${clients.map { it.status }.sorted()}")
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
        return Observation(group, DirectGroupProgress(address, matchingJoiner))
    }

    suspend fun cancelJoin() {
        if (action("Direct join cancellation") { ch, cb -> manager.cancelConnect(ch, cb) }) {
            event("Direct join cancellation acknowledged")
        }
    }

    suspend fun leave(pair: Pairing?) {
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
        call: (WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit
    ): Boolean {
        val ch = channel
        if (ch == null) {
            event("$operation callback channel unavailable")
            return false
        }
        val outcome = withTimeoutOrNull(1_500) {
            suspendCancellableCoroutine { continuation ->
                call(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = continuation.resume(ActionResult())
                    override fun onFailure(reason: Int) = continuation.resume(ActionResult(reason))
                })
            }
        }
        if (outcome == null) {
            event("$operation callback timed out")
            return false
        }
        outcome.failure?.let {
            event("$operation callback failure reason=$it")
            return false
        }
        return true
    }

    private enum class Group { UNAVAILABLE, ABSENT, MATCHING, OTHER }
    private data class Observation(val group: Group, val progress: DirectGroupProgress) {
        val address get() = progress.address
    }
    private class GroupReply(val value: WifiP2pGroup?)
    private class ActionResult(val failure: Int? = null)
}
