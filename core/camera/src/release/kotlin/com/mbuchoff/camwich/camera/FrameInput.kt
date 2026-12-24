package com.mbuchoff.camwich.camera

import android.util.Size

internal class FrameInput {
    fun texture(renderer: PreviewGl, original: Int, size: Size, timeUs: Long): Int = original
    fun close(renderer: PreviewGl) = Unit
}
