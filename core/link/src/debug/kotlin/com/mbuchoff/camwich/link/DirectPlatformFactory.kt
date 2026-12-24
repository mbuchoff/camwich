package com.mbuchoff.camwich.link

import android.content.Context
import android.os.SystemClock
import com.mbuchoff.camwich.pairing.Pairing
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

internal fun directPlatform(context: Context, event: (String) -> Unit): DirectPlatform =
    if (LocalDirectFixture.enabled) LocalDirectNetwork(event) else DebugDirectNetwork(DirectNetwork(context, event), event)

internal fun directNow(): Long = LocalDirectFixture.clock ?: SystemClock.elapsedRealtime()

object LocalDirectFixture {
    // Enable before starting the foreground service. Only Android's group discovery is replaced.
    var enabled = false
    var clock: Long? = null
    val absentJoinAttempts = AtomicInteger()
    private var gate: CompletableDeferred<Unit>? = null
    private var inFlight = 0
    private var maximum = 0
    private var starts = 0
    private var acknowledged = 0
    private var cancellations = 0

    fun holdGroups() {
        check(inFlight == 0)
        gate = CompletableDeferred()
    }

    fun releaseGroups() {
        gate?.complete(Unit)
        gate = null
    }

    fun reset() {
        check(inFlight == 0)
        releaseGroups()
        clock = null
        starts = 0
        acknowledged = 0
        cancellations = 0
        maximum = 0
    }

    fun status() = JSONObject().put("starts", starts).put("inFlight", inFlight)
        .put("maximum", maximum).put("acknowledged", acknowledged).put("cancellations", cancellations)

    internal suspend fun group(): DirectAttempt {
        starts++
        inFlight++
        maximum = maxOf(inFlight, maximum)
        try {
            gate?.await()
            acknowledged++
            return DirectAttempt.Ready(InetAddress.getLoopbackAddress())
        } finally {
            inFlight--
        }
    }

    internal fun cancel() { cancellations++ }
}

private class LocalDirectNetwork(private val event: (String) -> Unit) : DirectPlatform {
    override val wifiEnabled = true

    override suspend fun establish(pair: Pairing): DirectAttempt {
        event("Local group requested host=${pair.host} elapsedMs=${directNow()}")
        val result = LocalDirectFixture.group()
        event("Local group ready host=${pair.host} elapsedMs=${directNow()}")
        return result
    }

    override suspend fun cancelJoin() {
        LocalDirectFixture.cancel()
        event("Local group cancellation acknowledged elapsedMs=${directNow()}")
    }

    override suspend fun hostGroup(pair: Pairing, address: InetAddress) = DirectHostGroup.OCCUPIED
    override suspend fun resetJoinChannel(pair: Pairing) = true
    override suspend fun recycleEmptyHostGroup(pair: Pairing, onAttempt: () -> Unit) = false
    override suspend fun clearLeftovers() = Unit
    override suspend fun recycleUnreachableGroup(pair: Pairing) = Unit
    override fun close() = Unit
}

private class DebugDirectNetwork(private val platform: DirectPlatform, private val event: (String) -> Unit) : DirectPlatform by platform {
    override suspend fun establish(pair: Pairing): DirectAttempt {
        if (pair.host || LocalDirectFixture.absentJoinAttempts.getAndUpdate { (it - 1).coerceAtLeast(0) } == 0) {
            return platform.establish(pair)
        }
        platform.recycleUnreachableGroup(pair)
        event("Direct join simulated absent group")
        awaitDirectGroupAddress { DirectGroupProgress(null, matchingJoiner = false) }
        event("Direct join timed out")
        return DirectAttempt.GroupAbsentTimeout
    }
}
