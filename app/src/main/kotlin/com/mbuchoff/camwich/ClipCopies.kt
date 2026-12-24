package com.mbuchoff.camwich

import com.mbuchoff.camwich.protocol.ClipData
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

internal class ClipCopies(
    private val directory: File,
    private val maxBytes: Long = MAX_BYTES,
    private val maxClips: Int = MAX_CLIPS,
    private val rename: (File, File) -> Boolean = File::renameTo,
    private val availableBytes: () -> Long = { ClipInput.availableBytes(directory) }
) {
    init {
        directory.mkdirs()
        directory.listFiles()?.filter { it.name.startsWith("temporary-") }?.forEach(File::delete)
        prune(watching = null)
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

    fun isTemporary(total: Long) = total > maxBytes

    fun fits(total: Long, offset: Long) =
        total - offset <= (availableBytes() - RESERVE).coerceAtLeast(0)

    fun append(
        ref: ClipRef, chunk: ClipData, selectedAt: Long = System.currentTimeMillis(),
        activeViewer: () -> ClipRef? = { null }
    ): Progress {
        val temporary = isTemporary(chunk.total)
        val (file, partial) = paths(ref, temporary)
        if (chunk.total == 0L) {
            discardPartial(ref)
            return Progress(error = "This clip was deleted")
        }
        if (file.isFile) return Progress(file = file)
        require(partial.length() == chunk.offset) { "Copy offset changed" }
        if (!fits(chunk.total, chunk.offset)) {
            return Progress(error = "Not enough space on this phone", retry = true)
        }
        ClipInput.beforeAppend()
        RandomAccessFile(partial, "rw").use { output ->
            output.seek(chunk.offset)
            output.write(chunk.data)
        }
        val received = chunk.offset + chunk.data.size
        if (received != chunk.total) return Progress(percent = (received.toDouble() / chunk.total * 100).toInt())
        check(partial.setLastModified(selectedAt))
        check(rename(partial, file))
        if (!temporary) prune(activeViewer()?.let { paths(it, temporary = false).first })
        return Progress(file = file.takeIf(File::isFile), percent = 100)
    }

    private fun prune(watching: File?) {
        var count = 0
        var size = 0L
        val files = directory.listFiles().orEmpty()
            .filter { it.name.startsWith("copy-") && it.extension == "mp4" }
            .sortedWith(compareByDescending<File> { it == watching }.thenByDescending(File::lastModified))
        for (file in files) {
            val extra = file.length()
            if (count >= maxClips || extra > maxBytes - size) {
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

    data class Progress(val file: File? = null, val percent: Int = 0, val error: String? = null, val retry: Boolean = false)

    companion object {
        private const val MAX_BYTES = 2_000_000_000L
        private const val MAX_CLIPS = 5
        private const val RESERVE = 64L * 1024 * 1024
    }
}
