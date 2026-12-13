package com.mbuchoff.camwich

internal class SessionIdle {
    private var idleSince: Long? = null

    fun expired(nowMs: Long, linked: Boolean, recording: Boolean, visible: Boolean, intervalMs: Long = 600_000): Boolean {
        if (linked || recording || visible) {
            idleSince = null
            return false
        }
        val began = idleSince ?: nowMs.also { idleSince = it }
        return nowMs - began >= intervalMs
    }
}
