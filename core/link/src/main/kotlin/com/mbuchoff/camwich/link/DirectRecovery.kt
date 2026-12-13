package com.mbuchoff.camwich.link

internal class DirectRecovery(private val nowMs: () -> Long) {
    private var absentTimeouts = 0
    private var emptySince: Long? = null
    private var hostRecycles = 0

    fun joinTimedOut(groupAbsent: Boolean): Boolean {
        absentTimeouts = if (groupAbsent) absentTimeouts + 1 else 0
        if (absentTimeouts < 3) return false
        absentTimeouts = 0
        return true
    }

    fun hostGroupEmpty(empty: Boolean): Boolean {
        if (!empty) {
            emptySince = null
            return false
        }
        val interval = when (hostRecycles) {
            0 -> 30_000L
            1 -> 60_000L
            else -> return false
        }
        val now = nowMs()
        val began = emptySince ?: now.also { emptySince = it }
        return now - began >= interval
    }

    fun hostRecycleAttempted() {
        hostRecycles++
        emptySince = null
    }

    fun linked() {
        hostRecycles = 0
        emptySince = null
        absentTimeouts = 0
    }
}
