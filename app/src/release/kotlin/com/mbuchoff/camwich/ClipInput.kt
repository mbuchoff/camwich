package com.mbuchoff.camwich

import android.os.StatFs
import com.mbuchoff.camwich.camera.ClipLibrary
import java.io.File
import java.io.InputStream

internal object ClipInput {
    fun page(library: ClipLibrary, before: String?, limit: Int) = library.page(before, limit)

    fun read(input: InputStream, limit: Int): ByteArray = input.readNBytes(limit)
    fun availableBytes(directory: File): Long = StatFs(directory.path).availableBytes
    fun beforeAppend() = Unit
}
