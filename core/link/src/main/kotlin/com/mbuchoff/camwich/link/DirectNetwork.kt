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

    val wifiEnabled get() = wifi?.isWifiEnabled == true

    private fun openChannel(context: Context): WifiP2pManager.Channel? =
        manager?.initialize(context, context.mainLooper) { channel = openChannel(context) }

    suspend fun establish(pair: Pairing): InetAddress? {
        currentAddress(pair)?.let { return it }
        val existing = group()
        if (existing != null && existing.networkName != pair.network) return null
        val config = WifiP2pConfig.Builder().setNetworkName(pair.network).setPassphrase(pair.password).build()
        val operation = if (pair.host) "Direct host" else "Direct join"
        event("$operation requested")
        val success = action { ch, cb ->
            if (pair.host) manager.createGroup(ch, config, cb) else manager.connect(ch, config, cb)
        }
        if (!success) {
            event("$operation refused")
            return null
        }
        val established = withTimeoutOrNull(7_000) {
            var address = currentAddress(pair)
            while (address == null) {
                delay(150)
                address = currentAddress(pair)
            }
            address
        }
        event(if (established == null) "$operation timed out" else "$operation group ready")
        return established
    }

    suspend fun valid(pair: Pairing, address: InetAddress): Boolean = currentAddress(pair) == address

    private suspend fun currentAddress(pair: Pairing): InetAddress? {
        val network = group() ?: return null
        if (network.networkName != pair.network || network.isGroupOwner != pair.host) return null
        val info = info() ?: return null
        return info.groupOwnerAddress.takeIf { info.groupFormed && info.isGroupOwner == pair.host }
    }

    suspend fun cancelJoin() {
        if (action { ch, cb -> manager.cancelConnect(ch, cb) }) event("Direct join cancellation acknowledged")
    }

    suspend fun leave(pair: Pairing?) {
        if (pair != null && group()?.networkName == pair.network) {
            action { ch, cb -> manager.removeGroup(ch, cb) }
        }
    }

    private suspend fun group(): WifiP2pGroup? = withTimeoutOrNull(1_000) {
        val ch = channel ?: return@withTimeoutOrNull null
        suspendCancellableCoroutine { continuation ->
            manager.requestGroupInfo(ch) { continuation.resume(it) }
        }
    }

    private suspend fun info(): WifiP2pInfo? = withTimeoutOrNull(1_000) {
        val ch = channel ?: return@withTimeoutOrNull null
        suspendCancellableCoroutine { continuation ->
            manager.requestConnectionInfo(ch) { continuation.resume(it) }
        }
    }

    private suspend fun action(
        call: (WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit
    ): Boolean = withTimeoutOrNull(1_500) {
        val ch = channel ?: return@withTimeoutOrNull false
        suspendCancellableCoroutine { continuation ->
            call(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = continuation.resume(true)
                override fun onFailure(reason: Int) = continuation.resume(false)
            })
        }
    } ?: false
}
