package com.mbuchoff.camwich

import java.io.InputStream

internal object ClipInput {
    fun read(input: InputStream, limit: Int): ByteArray = input.readNBytes(limit)
}
