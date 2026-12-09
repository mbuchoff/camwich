package com.mbuchoff.camwich.camera

import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.util.Size
import android.view.Surface

object CameraFixtures {
    @Volatile var pattern = false
}

internal class FrameInput {
    private var input: Input? = null

    private class Input(val texture: Int, val buffer: SurfaceTexture, val surface: Surface, val size: Size)

    fun texture(renderer: PreviewGl, original: Int, size: Size, timeUs: Long): Int {
        if (!CameraFixtures.pattern) return original
        val current = input?.takeIf { it.size == size } ?: newInput(renderer, size)
        val canvas = current.surface.lockCanvas(null)
        try {
            val width = size.width.toFloat()
            val height = size.height.toFloat()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            canvas.drawColor(Color.BLACK)
            val w = width / 4
            val h = height / 4
            paint.color = Color.RED
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.color = Color.GREEN
            canvas.drawRect(width - w, 0f, width, h, paint)
            paint.color = Color.BLUE
            canvas.drawRect(0f, height - h, w, height, paint)
            paint.color = Color.YELLOW
            canvas.drawRect(width - w, height - h, width, height, paint)
            paint.color = Color.WHITE
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = height / 8
            canvas.drawText("TOP ↑", width / 2, height / 3, paint)
            canvas.drawText((timeUs / 1_000).toString(), width / 2, height * 2 / 3, paint)
        } finally {
            current.surface.unlockCanvasAndPost(canvas)
        }
        current.buffer.updateTexImage()
        return current.texture
    }

    private fun newInput(renderer: PreviewGl, size: Size): Input {
        close(renderer)
        val texture = renderer.newTexture()
        val buffer = SurfaceTexture(texture).apply { setDefaultBufferSize(size.width, size.height) }
        return Input(texture, buffer, Surface(buffer), size).also { input = it }
    }

    fun close(renderer: PreviewGl) {
        val current = input ?: return
        input = null
        current.surface.release()
        current.buffer.release()
        renderer.deleteTexture(current.texture)
    }
}
