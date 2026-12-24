package com.mbuchoff.camwich

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize

internal fun replayPanBounds(viewport: IntSize, aspect: Float, zoom: Float): Offset {
    val width = viewport.width.toFloat()
    val height = viewport.height.toFloat()
    val fittedWidth = minOf(width, height * aspect)
    val fittedHeight = minOf(height, width / aspect)
    return Offset(((fittedWidth * zoom - width) / 2).coerceAtLeast(0f),
        ((fittedHeight * zoom - height) / 2).coerceAtLeast(0f))
}

internal fun Offset.boundedBy(bounds: Offset): Offset =
    Offset(if (bounds.x == 0f) 0f else x.coerceIn(-bounds.x, bounds.x),
        if (bounds.y == 0f) 0f else y.coerceIn(-bounds.y, bounds.y))
