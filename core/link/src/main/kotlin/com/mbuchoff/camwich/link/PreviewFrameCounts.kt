package com.mbuchoff.camwich.link

internal class PreviewFrameCounts(private val elapsedMs: () -> Long) {
    data class Sample(val second: Long, val sent: Int, val received: Int)

    private var second = elapsedMs() / 1_000 + 1
    private var sent = 0
    private var received = 0
    private val completed = ArrayList<Sample>()

    @Synchronized
    fun sent() {
        val now = elapsedMs() / 1_000
        advanceTo(now)
        if (now == second) sent++
    }

    @Synchronized
    fun received() {
        val now = elapsedMs() / 1_000
        advanceTo(now)
        if (now == second) received++
    }

    @Synchronized
    fun drain(): List<Sample> {
        advanceTo(elapsedMs() / 1_000)
        return completed.toList().also { completed.clear() }
    }

    // Use fixed monotonic seconds so a delayed logging wakeup cannot shift frames between samples.
    private fun advanceTo(now: Long) {
        while (second < now) {
            completed.add(Sample(second, sent, received))
            second++
            sent = 0
            received = 0
        }
    }
}
