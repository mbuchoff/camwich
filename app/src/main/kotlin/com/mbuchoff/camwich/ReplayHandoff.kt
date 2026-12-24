package com.mbuchoff.camwich

internal enum class ReplayHandoff { PREPARING, CATCH_UP, WAIT, SHOW_FULL }

internal fun replayHandoff(instantUs: Long, fullUs: Long, frameReady: Boolean): ReplayHandoff {
    if (!frameReady) return ReplayHandoff.PREPARING
    val differenceUs = fullUs - instantUs
    return when {
        differenceUs < -35_000 -> ReplayHandoff.CATCH_UP
        differenceUs > 35_000 -> ReplayHandoff.WAIT
        else -> ReplayHandoff.SHOW_FULL
    }
}
