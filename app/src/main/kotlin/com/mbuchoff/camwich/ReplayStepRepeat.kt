package com.mbuchoff.camwich

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val FIRST_REPEAT_MS = 200L
private const val REPEAT_INTERVAL_MS = 100L

internal suspend fun repeatReplaySteps(
    nowMs: () -> Long,
    waitMs: suspend (Long) -> Unit,
    step: (Int) -> Unit
) {
    var next = nowMs() + FIRST_REPEAT_MS
    step(1)
    while (true) {
        waitMs((next - nowMs()).coerceAtLeast(0))
        currentCoroutineContext().ensureActive()
        val elapsed = nowMs() - next
        if (elapsed >= 0) {
            // A late wakeup moves directly to the frame due on the original schedule.
            val count = (elapsed / REPEAT_INTERVAL_MS + 1).toInt()
            next += count * REPEAT_INTERVAL_MS
            step(count)
        }
    }
}
