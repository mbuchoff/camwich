package com.mbuchoff.camwich.link

internal class ReconnectWindow {
    private var startedAt: Long? = null

    fun begin(now: Long) {
        startedAt = now
    }

    fun linked() {
        startedAt = null
    }

    fun linkLost(now: Long) {
        if (startedAt == null) begin(now)
    }

    fun canRestart(now: Long): Boolean = startedAt?.let { now - it >= 5_000L } ?: true
}
