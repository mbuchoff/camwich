package com.mbuchoff.camwich.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.media.ImageReader
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.roundToInt

internal class PreviewEffect(
    private val frame: (Long, ByteArray) -> Unit,
    private val failed: () -> Unit
) : SurfaceProcessor, AutoCloseable {
    private val thread = HandlerThread("Camwich preview").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private var gl: PreviewGl? = null
    private val frameInput = FrameInput()
    private var closed = false
    private var rotation = 0
    private var lastFrame = 0L
    private val outputs = mutableMapOf<SurfaceOutput, EGLSurface>()
    private val inputs = mutableSetOf<SurfaceTexture>()
    private val drains = mutableSetOf<ImageReader>()

    val cameraEffect = object : CameraEffect(PREVIEW, executor, this, { failed() }) {}

    fun provideSurface(request: SurfaceRequest) {
        executor.execute {
            if (closed) {
                request.willNotProvideSurface()
                return@execute
            }
            val size = request.resolution
            val drain = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 2)
            drains.add(drain)
            drain.setOnImageAvailableListener({ reader -> reader.acquireLatestImage()?.close() }, handler)
            request.setTransformationInfoListener(executor) { rotation = it.rotationDegrees }
            request.provideSurface(drain.surface, executor) {
                drains.remove(drain)
                drain.close()
                request.clearTransformationInfoListener()
            }
        }
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (closed) {
            request.willNotProvideSurface()
            return
        }
        runCatching {
            val renderer = renderer()
            val texture = renderer.newTexture()
            val input = SurfaceTexture(texture)
            inputs.add(input)
            input.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            input.setOnFrameAvailableListener({ consume(renderer, it, texture, request.resolution) }, handler)
            val surface = Surface(input)
            request.provideSurface(surface, executor) {
                inputs.remove(input)
                surface.release()
                input.release()
                if (!closed) renderer.deleteTexture(texture)
            }
        }.onFailure {
            request.willNotProvideSurface()
            failed()
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (closed) {
            surfaceOutput.close()
            return
        }
        runCatching {
            val renderer = renderer()
            val surface = surfaceOutput.getSurface(executor) {
                outputs.remove(surfaceOutput)?.let(renderer::destroySurface)
                surfaceOutput.close()
            }
            outputs[surfaceOutput] = renderer.window(surface)
        }.onFailure {
            surfaceOutput.close()
            failed()
        }
    }

    private fun consume(renderer: PreviewGl, input: SurfaceTexture, texture: Int, inputSize: Size) {
        if (closed || input !in inputs) return
        runCatching {
            renderer.bindPbuffer()
            input.updateTexImage()
            val original = FloatArray(16)
            val matrix = FloatArray(16)
            input.getTransformMatrix(original)
            val time = input.timestamp
            val source = frameInput.texture(renderer, texture, inputSize, time / 1_000)
            var capture = time - lastFrame >= 66_000_000L || lastFrame == 0L
            for ((output, surface) in outputs) {
                val size = output.size
                output.updateTransformMatrix(matrix, original)
                renderer.draw(surface, size.width, size.height, source, matrix)
                renderer.publish(surface, time)
                if (capture) {
                    frame(time / 1_000, renderer.jpeg(size.width, size.height, source, matrix, rotation))
                    lastFrame = time
                    capture = false
                }
            }
        }.onFailure { failed() }
    }

    private fun renderer(): PreviewGl = gl ?: PreviewGl().also { gl = it }

    override fun close() {
        executor.execute {
            if (closed) return@execute
            closed = true
            outputs.forEach { (output, surface) ->
                gl?.destroySurface(surface)
                output.close()
            }
            outputs.clear()
            inputs.forEach { it.setOnFrameAvailableListener(null) }
            gl?.let { renderer -> frameInput.close(renderer); renderer.close() }
            handler.postDelayed({
                drains.forEach(ImageReader::close)
                drains.clear()
                thread.quitSafely()
            }, 2_000)
        }
    }
}

internal class PreviewGl {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: android.opengl.EGLContext
    private val pbuffer: EGLSurface
    private val program: Int
    private val geometry = ByteBuffer.allocateDirect(16 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
        }
    private val pixels = ByteBuffer.allocateDirect(640 * 640 * 4).order(ByteOrder.nativeOrder())

    init {
        check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
        val found = arrayOfNulls<EGLConfig>(1)
        check(EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT or EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE
        ), 0, found, 0, 1, IntArray(1), 0))
        config = checkNotNull(found[0])
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        pbuffer = EGL14.eglCreatePbufferSurface(display, config,
            intArrayOf(EGL14.EGL_WIDTH, 640, EGL14.EGL_HEIGHT, 640, EGL14.EGL_NONE), 0)
        bindPbuffer()
        val vertex = shader(GLES20.GL_VERTEX_SHADER, """
            attribute vec4 position;
            attribute vec2 uv;
            uniform mat4 transform;
            varying vec2 sampleAt;
            void main() {
                gl_Position = position;
                sampleAt = (transform * vec4(uv, 0.0, 1.0)).xy;
            }
        """.trimIndent())
        val fragment = shader(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES image;
            varying vec2 sampleAt;
            void main() { gl_FragColor = texture2D(image, sampleAt); }
        """.trimIndent())
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
    }

    private val position by lazy { GLES20.glGetAttribLocation(program, "position") }
    private val uv by lazy { GLES20.glGetAttribLocation(program, "uv") }
    private val transform by lazy { GLES20.glGetUniformLocation(program, "transform") }

    fun newTexture(): Int {
        bindPbuffer()
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val type = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(type, textures[0])
        GLES20.glTexParameteri(type, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(type, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(type, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(type, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return textures[0]
    }

    fun deleteTexture(texture: Int) {
        bindPbuffer()
        GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    }

    fun window(surface: Surface): EGLSurface = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        .also { check(it != EGL14.EGL_NO_SURFACE) }

    fun bindPbuffer() = bind(pbuffer)

    private fun bind(surface: EGLSurface) {
        check(EGL14.eglMakeCurrent(display, surface, surface, context))
    }

    fun draw(surface: EGLSurface, width: Int, height: Int, texture: Int, matrix: FloatArray) {
        bind(surface)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0)
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, geometry.position(0))
        GLES20.glEnableVertexAttribArray(uv)
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 16, geometry.position(2))
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun jpeg(width: Int, height: Int, texture: Int, matrix: FloatArray, rotation: Int): ByteArray {
        val scale = 640.0 / maxOf(width, height)
        val w = (width * scale).roundToInt().coerceAtLeast(1)
        val h = (height * scale).roundToInt().coerceAtLeast(1)
        draw(pbuffer, w, h, texture, matrix)
        pixels.clear()
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        val source = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        source.copyPixelsFromBuffer(pixels)
        val oriented = Bitmap.createBitmap(source, 0, 0, w, h, Matrix().apply {
            postScale(1f, -1f)
            postRotate(rotation.toFloat())
        }, true)
        return try {
            ByteArrayOutputStream().use {
                check(oriented.compress(Bitmap.CompressFormat.JPEG, 70, it))
                it.toByteArray()
            }
        } finally {
            if (source !== oriented) oriented.recycle()
            source.recycle()
        }
    }

    fun publish(surface: EGLSurface, time: Long) {
        android.opengl.EGLExt.eglPresentationTimeANDROID(display, surface, time)
        check(EGL14.eglSwapBuffers(display, surface))
    }

    fun destroySurface(surface: EGLSurface) {
        bindPbuffer()
        EGL14.eglDestroySurface(display, surface)
    }

    fun close() {
        bindPbuffer()
        GLES20.glDeleteProgram(program)
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, pbuffer)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }

    private fun shader(type: Int, code: String): Int = GLES20.glCreateShader(type).also { shader ->
        GLES20.glShaderSource(shader, code)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE)
    }
}
