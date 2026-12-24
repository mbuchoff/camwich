package com.mbuchoff.camwich

import com.mbuchoff.camwich.protocol.LiveFrame
import java.io.File
import java.io.RandomAccessFile

internal class InstantReplay(private val directory: File) : AutoCloseable {
    data class Picture(val timeUs: Long, val offset: Long, val size: Int)
    class Movie internal constructor(private val file: File, val pictures: List<Picture>) : AutoCloseable {
        fun jpeg(index: Int): ByteArray {
            val frame = pictures[index]
            return RandomAccessFile(file, "r").use {
                it.seek(frame.offset)
                ByteArray(frame.size).also(it::readFully)
            }
        }

        override fun close() {
            file.delete()
        }
    }

    private var file: File? = null
    private var output: RandomAccessFile? = null
    private var index = ArrayList<Picture>()
    @Volatile private var partial = false
    private var firstTimestamp = 0L

    init {
        directory.mkdirs()
        directory.listFiles()?.forEach(File::delete)
    }

    fun begin(completeBeginning: Boolean) {
        close()
        partial = !completeBeginning
    }

    fun lostLink() {
        partial = true
    }

    @Synchronized
    fun frame(frame: LiveFrame) {
        if (!frame.recording || partial) return
        var stream = output
        if (stream == null) {
            val target = File.createTempFile("recording-", ".mjpeg", directory)
            file = target
            stream = RandomAccessFile(target, "rw")
            output = stream
            firstTimestamp = frame.timeUs
        }
        val timestamp = (frame.timeUs - firstTimestamp).coerceAtLeast(0)
        if (index.lastOrNull()?.timeUs?.let { timestamp <= it } == true) return
        val offset = stream.filePointer
        stream.write(frame.jpeg)
        index.add(Picture(timestamp, offset, frame.jpeg.size))
    }

    @Synchronized
    fun finish(): Movie? {
        output?.close()
        output = null
        val recording = file
        val pictures = index
        file = null
        index = ArrayList()
        if (recording == null) return null
        if (partial || pictures.isEmpty()) {
            recording.delete()
            return null
        }
        return Movie(recording, pictures)
    }

    @Synchronized
    override fun close() {
        output?.close()
        output = null
        file?.delete()
        file = null
        index = ArrayList()
    }
}
