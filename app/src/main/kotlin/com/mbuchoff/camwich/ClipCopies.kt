package com.mbuchoff.camwich

import android.os.StatFs
import com.mbuchoff.camwich.protocol.ClipData
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

internal class ClipCopies(
    private val directory: File,
    private val availableBytes: () -> Long = { StatFs(directory.path).availableBytes }
) {
    init {
        directory.mkdirs()
        directory.listFiles()?.filter { it.name.startsWith("temporary-") }?.forEach(File::delete)
    }

    fun has(ref: ClipRef): Boolean = paths(ref, temporary = false).first.isFile

    fun cached(ref: ClipRef): File? = paths(ref, temporary = false).first.takeIf(File::isFile)?.apply {
        setLastModified(System.currentTimeMillis())
    }

    fun resume(ref: ClipRef): Long = listOf(false, true)
        .firstNotNullOfOrNull { paths(ref, it).second.takeIf(File::isFile) }?.length() ?: 0

    fun releaseViewer(ref: ClipRef) {
        val (finished, partial) = paths(ref, temporary = true)
        finished.delete()
        partial.delete()
    }

    fun discardPartial(ref: ClipRef) {
        paths(ref, temporary = false).second.delete()
        paths(ref, temporary = true).second.delete()
    }

    fun prepare(ref: ClipRef) {
        val expected = paths(ref, temporary = false).second
        directory.listFiles()?.filter {
            it.name.startsWith("copy-") && it.extension == "part" && it != expected
        }?.forEach(File::delete)
    }

    fun isTemporary(total: Long) = total > MAX_BYTES

    fun append(ref: ClipRef, chunk: ClipData): Progress {
        val temporary = isTemporary(chunk.total)
        val (file, partial) = paths(ref, temporary)
        if (chunk.total == 0L) {
            discardPartial(ref)
            return Progress(error = "This clip was deleted")
        }
        if (file.isFile) return Progress(file = file)
        require(partial.length() == chunk.offset) { "Copy offset changed" }
        val free = availableBytes()
        if (chunk.total - chunk.offset > (free - RESERVE).coerceAtLeast(0)) {
            partial.delete()
            return Progress(error = "Not enough space on this phone")
        }
        RandomAccessFile(partial, "rw").use { output ->
            output.seek(chunk.offset)
            output.write(chunk.data)
        }
        val received = chunk.offset + chunk.data.size
        if (received != chunk.total) return Progress(percent = (received.toDouble() / chunk.total * 100).toInt())
        check(partial.renameTo(file))
        file.setLastModified(System.currentTimeMillis())
        if (!temporary) prune(file)
        return Progress(file = file)
    }

    private fun prune(keep: File) {
        var count = 1
        var size = keep.length()
        val other = directory.listFiles().orEmpty()
            .filter { it != keep && it.name.startsWith("copy-") && it.extension == "mp4" }
            .sortedByDescending(File::lastModified)
        for (file in other) {
            val extra = file.length()
            if (count >= MAX_CLIPS || extra > MAX_BYTES - size) {
                file.delete()
            } else {
                count++
                size += extra
            }
        }
    }

    private fun paths(ref: ClipRef, temporary: Boolean): Pair<File, File> {
        val hash = MessageDigest.getInstance("SHA-256").digest("${ref.phoneId}:${ref.id}".encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        val name = (if (temporary) "temporary-" else "copy-") + hash
        return directory.resolve("$name.mp4") to directory.resolve("$name.part")
    }

    data class Progress(val file: File? = null, val percent: Int = 0, val error: String? = null)

    companion object {
        private const val MAX_BYTES = 2_000_000_000L
        private const val MAX_CLIPS = 5
        private const val RESERVE = 64L * 1024 * 1024
    }
}
