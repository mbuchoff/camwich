package com.mbuchoff.camwich

import java.io.IOException
import java.io.InputStream

internal object ClipInput {
    @Volatile var failNextRead = false

    fun read(input: InputStream, limit: Int): ByteArray {
        if (failNextRead) {
            failNextRead = false
            throw IOException("Fixture read interrupted")
        }
        return input.readNBytes(limit)
    }
}
