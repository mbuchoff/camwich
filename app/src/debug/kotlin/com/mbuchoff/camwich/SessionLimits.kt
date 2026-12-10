package com.mbuchoff.camwich

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger

internal object SessionLimits {
    @Volatile var idleMs = 600_000L
    @Volatile var reconnectAfter = 0L
    val skipFrames = AtomicInteger()

    fun canConnect() = SystemClock.elapsedRealtime() >= reconnectAfter

    fun keepRecordingFrame() = skipFrames.getAndUpdate { (it - 1).coerceAtLeast(0) } == 0
}
