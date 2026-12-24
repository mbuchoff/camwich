package com.mbuchoff.camwich

import com.mbuchoff.camwich.camera.Clip
import com.mbuchoff.camwich.camera.ClipLibrary
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference

internal object ClipInput {
    @Volatile var failNextRead = false
    @Volatile var readPauseMs = 0L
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
}
