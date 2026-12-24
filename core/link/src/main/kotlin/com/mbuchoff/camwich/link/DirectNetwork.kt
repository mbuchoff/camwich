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
    data object JoinSettling : DirectAttempt
    data object Retry : DirectAttempt
}

internal enum class DirectHostGroup { LOST, EMPTY, OCCUPIED }

internal interface DirectPlatform {
    val wifiEnabled: Boolean
    fun close()
    suspend fun establish(pair: Pairing): DirectAttempt
    suspend fun resetJoinChannel(pair: Pairing): Boolean
    fun authenticated(pair: Pairing) = Unit
    suspend fun hostGroup(pair: Pairing, address: InetAddress): DirectHostGroup
    suspend fun recycleEmptyHostGroup(pair: Pairing, onAttempt: () -> Unit): Boolean
    suspend fun cancelJoin(departing: Pairing? = null)
    suspend fun leave(pair: Pairing?, drain: Boolean = false)
}

@SuppressLint("MissingPermission")
internal class DirectNetwork(private val context: Context, private val event: (String) -> Unit) : DirectPlatform {
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var channelGeneration = 0
    private var lastState: String? = null
    private val join = DirectJoinCallbacks()
    private val departure = DirectDeparture<WifiP2pGroup> { event("Direct group departure retries exhausted") }
    private val ownership = DirectJoinOwnership<GroupKey>()

    init {
        openChannel()
    }

    override val wifiEnabled get() = (wifi?.isWifiEnabled == true).also {
        if (!it) {
            join.resolved()
            ownership.wifiDisabled()
        }
    }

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
        if (!finishDeparture()) return DirectAttempt.Retry
        val operation = if (pair.host) "Direct host" else "Direct join"
        val initial = observe(pair, operation)
        initial.address?.let {
            if (!pair.host) settleJoin()
            return DirectAttempt.Ready(it)
        }
        if (initial.group == Group.MATCHING) {
            val address = awaitDirectGroupAddress { observe(pair, operation).progress }
            if (address != null) {
                if (!pair.host) settleJoin()
                return DirectAttempt.Ready(address)
            }
            return DirectAttempt.Retry
        }
        if (initial.group != Group.ABSENT) return DirectAttempt.Retry
        if (!pair.host && join.outstanding) {
            reconcileAbsentJoin()
            return DirectAttempt.JoinSettling
        }

        // The credentials exchanged by NFC let the joiner skip the system peer picker and confirmation.
        val config = WifiP2pConfig.Builder().setNetworkName(pair.network).setPassphrase(pair.password).build()
        event("$operation requested")
        val await: suspend (DirectAction) -> DirectActionReply? = if (pair.host) ::awaitDirectAction
            else { dispatch -> ownership.connect(pair.id, join, dispatch) }
        val success = action(operation, await) { ch, cb ->
            if (pair.host) {
                manager.createGroup(ch, config, cb)
            } else {
                manager.connect(ch, config, cb)
            }
        }
        if (!success) {
            return if (!pair.host && join.outstanding && observe(pair, operation).group == Group.ABSENT) {
                DirectAttempt.GroupAbsentTimeout
            } else DirectAttempt.Retry
        }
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
            if (!pair.host) settleJoin()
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

    override suspend fun resetJoinChannel(pair: Pairing): Boolean {
        val observation = observe(pair, "Direct join")
        if (observation.group == Group.UNAVAILABLE) return false
        if (observation.group != Group.ABSENT) {
            event("Direct join recovery skipped group=${observation.group.name.lowercase()}")
            return true
        }
        if (join.outstanding) {
            reconcileAbsentJoin()
            return false
        }
        openChannel()
        event("Direct join recovery channelReady=${channel != null}")
        return true
    }

    private suspend fun reconcileAbsentJoin() {
        val ch = channel ?: return
        // Android can report no group while negotiating. IDLE indicates settlement even
        // when a cancellation callback never arrived.
        join.reconcileAbsentGroup { reply ->
            manager.requestNetworkInfo(ch) { reply(it?.detailedState == NetworkInfo.DetailedState.IDLE) }
        }
        if (!join.outstanding) {
            ownership.negotiationEnded()
            event("Direct join idle with no group")
        }
    }

    private fun settleJoin() {
        join.resolved()
        ownership.negotiationEnded()
    }

    override fun authenticated(pair: Pairing) {
        if (!pair.host) ownership.authenticated(pair.id)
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
        val matchingJoiner = !pair.host && group == Group.MATCHING && network?.isGroupOwner == false
        if (!pair.host && result != null) {
            ownership.observe(pair.id, network != null, matchingJoiner, network?.groupKey(),
                formed = connection?.groupFormed == true && !connection.isGroupOwner)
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
        return Observation(
            group, DirectGroupProgress(address, matchingJoiner),
            ownedCredentials && network?.clientList?.isEmpty() == true
        )
    }

    override suspend fun cancelJoin(departing: Pairing?) {
        if (departing != null && ownership.awaitsGroup(departing.id)) {
            observe(departing, "Direct join departure")
        }
        if (join.outstanding &&
            action("Direct join cancellation", join::cancel) { ch, cb -> manager.cancelConnect(ch, cb) }
        ) {
            ownership.negotiationEnded()
            event("Direct join cancellation acknowledged")
        }
    }

    override suspend fun leave(pair: Pairing?, drain: Boolean) {
        if (pair != null && ownership.awaitsGroup(pair.id)) {
            observe(pair, "Direct join departure")
            ownership.negotiationEnded()
        }
        val matches: ((WifiP2pGroup) -> Boolean)? = pair?.let {
            { group ->
                val matching = group.networkName == pair.network && group.isGroupOwner == pair.host
                val verified = matching && if (pair.host) group.passphrase == pair.password
                    else ownership.owns(pair.id, group.groupKey())
                if (matching && !verified) event("Direct group removal blocked by unverified ownership")
                verified
            }
        }
        departure.leave(matches, drain, ::group, ::removeGroup)
    }

    private suspend fun finishDeparture(): Boolean = departure.advance(::group, ::removeGroup)

    private suspend fun removeGroup() {
        action("Direct group removal") { ch, cb -> manager.removeGroup(ch, cb) }
    }

    private fun WifiP2pGroup.groupKey(): GroupKey? {
        val ownerAddress = owner?.deviceAddress?.takeUnless { it == "02:00:00:00:00:00" }
        if (networkId < 0 && ownerAddress.isNullOrBlank()) return null
        return GroupKey(networkId, getInterface(), ownerAddress)
    }

    private suspend fun group(): DirectGroupReply<WifiP2pGroup>? = withTimeoutOrNull(1_000) {
        val ch = channel ?: return@withTimeoutOrNull null
        suspendCancellableCoroutine { continuation ->
            manager.requestGroupInfo(ch) { continuation.resume(DirectGroupReply(it)) }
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
    private data class GroupKey(val id: Int, val interfaceName: String?, val ownerAddress: String?)
}
