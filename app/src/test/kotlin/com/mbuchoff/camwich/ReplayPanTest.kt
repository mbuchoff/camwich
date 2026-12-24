package com.mbuchoff.camwich

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Test
import kotlin.test.assertEquals

class ReplayPanTest {
    @Test
    fun `a zoomed portrait Replay stays visible when panned to either edge of a landscape display`() {
        val bounds = replayPanBounds(IntSize(1200, 600), 0.5f, 3f)
        assertEquals(Offset(0f, 600f), bounds)
        assertEquals(Offset(0f, -600f), Offset(-900f, -900f).boundedBy(bounds))
        assertEquals(Offset(0f, 600f), Offset(900f, 900f).boundedBy(bounds))
    }

    @Test
    fun `rotating a zoomed Replay immediately brings its pan within the new display bounds`() {
        val initial = replayPanBounds(IntSize(1200, 600), 2f, 2f)
        val rotated = replayPanBounds(IntSize(600, 1200), 2f, 2f)
        val offset = Offset(1_000f, -1_000f).boundedBy(initial)
        assertEquals(Offset(600f, -300f), offset)
        assertEquals(Offset(300f, 0f), offset.boundedBy(rotated))
    }
}
