package com.mbuchoff.camwich

import com.mbuchoff.camwich.camera.ClipLibrary
import java.io.InputStream

internal object ClipInput {
    fun page(library: ClipLibrary, before: String?, limit: Int) = library.page(before, limit)

    fun read(input: InputStream, limit: Int): ByteArray = input.readNBytes(limit)
}
