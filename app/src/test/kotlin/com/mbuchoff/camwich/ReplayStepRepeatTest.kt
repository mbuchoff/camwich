package com.mbuchoff.camwich

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReplayStepRepeatTest {
    @Test
    fun `a short press on a replay step button moves exactly one frame`() {
        assertEquals(listOf(0L to 1), press(durationMs = 120, wakeupLagMs = 0))
    }

    @Test
    fun `holding a replay step button for two seconds moves 19 frames even when repeats run late`() {
        val steps = press(durationMs = 2_000, wakeupLagMs = 25)

        assertEquals(19, steps.sumOf { it.second })
        assertTrue(steps.last().first < 2_000)
    }

    @Test
    fun `when the repeat timer runs late during a hold it applies the missed frame steps together`() {
        val steps = press(durationMs = 2_000, wakeupLagMs = 220)

        assertEquals(420L to 3, steps[1])
        assertTrue(steps.sumOf { it.second } in 18..22)
    }

    private fun press(durationMs: Long, wakeupLagMs: Long): List<Pair<Long, Int>> = runBlocking {
        var timeMs = 0L
        val steps = mutableListOf<Pair<Long, Int>>()
        try {
            repeatReplaySteps(
                nowMs = { timeMs },
                waitMs = { delayMs ->
                    timeMs += delayMs + wakeupLagMs
                    if (timeMs >= durationMs) throw CancellationException("Released")
                }
            ) { count -> steps += timeMs to count }
        } catch (_: CancellationException) {
            // Releasing the button cancels its repeat coroutine.
        }
        steps
    }
}
