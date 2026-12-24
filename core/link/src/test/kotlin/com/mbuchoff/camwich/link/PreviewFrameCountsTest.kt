package com.mbuchoff.camwich.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PreviewFrameCountsTest {
    @Test
    fun `logging late preserves the per-second totals of preview frames sent and received`() {
        var clock = 600L
        val counts = PreviewFrameCounts { clock }
        counts.sent()
        clock = 1_999L
        counts.sent()
        clock = 2_000L
        counts.received()
        clock = 4_500L

        assertEquals(
            listOf(
                PreviewFrameCounts.Sample(1L, sent = 1, received = 0),
                PreviewFrameCounts.Sample(2L, sent = 0, received = 1),
                PreviewFrameCounts.Sample(3L, sent = 0, received = 0)
            ),
            counts.drain()
        )
        assertTrue(counts.drain().isEmpty())
    }
}
