package com.mbuchoff.camwich

import android.os.SystemClock
import com.mbuchoff.camwich.link.LocalDirectFixture
import java.util.concurrent.atomic.AtomicInteger

internal object SessionLimits {
    @Volatile var idleMs = 600_000L
    @Volatile var reconnectAfter = 0L
    val skipFrames = AtomicInteger()
    val absentJoinAttempts = AtomicInteger()

    fun canConnect() = SystemClock.elapsedRealtime() >= reconnectAfter

    fun consumeAbsentJoin() = absentJoinAttempts.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0

    fun keepRecordingFrame() = skipFrames.getAndUpdate { (it - 1).coerceAtLeast(0) } == 0

    fun pairingFeedback(event: (String) -> Unit) {
        if (LocalDirectFixture.enabled) {
            event("Local tap vibration requested elapsedMs=${LocalDirectFixture.clock ?: SystemClock.elapsedRealtime()}")
        }
    }
}
