package com.mbuchoff.camwich

import android.os.StatFs
import com.mbuchoff.camwich.camera.Clip
import com.mbuchoff.camwich.camera.ClipLibrary
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object ClipInput {
    @Volatile var failNextRead = false
    @Volatile var readPauseMs = 0L
    @Volatile var copyBytes: Long? = null
    @Volatile var appendGate: CountDownLatch? = null
    @Volatile var appendHeld = false
    val unavailablePage = AtomicReference<String?>()

    fun page(library: ClipLibrary, before: String?, limit: Int): List<Clip> {
        val armed = unavailablePage.get()
        if (armed != null && armed == before.orEmpty() && unavailablePage.compareAndSet(armed, null)) {
            throw IOException("Fixture catalog query unavailable")
        }
        return library.page(before, limit)
    }

    fun read(input: InputStream, limit: Int): ByteArray {
        if (readPauseMs > 0) Thread.sleep(readPauseMs)
        if (failNextRead) {
            failNextRead = false
            throw IOException("Fixture read interrupted")
        }
        return input.readNBytes(limit)
    }

    fun availableBytes(directory: File): Long = copyBytes ?: StatFs(directory.path).availableBytes

    fun beforeAppend() {
        val gate = appendGate ?: return
        appendHeld = true
        try {
            check(gate.await(10, TimeUnit.SECONDS)) { "Fixture append gate was not released" }
        } finally {
            appendHeld = false
        }
    }
}
