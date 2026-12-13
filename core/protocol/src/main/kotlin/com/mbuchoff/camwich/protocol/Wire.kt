package com.mbuchoff.camwich.protocol

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Wire {
    const val VERSION = 1
    const val PORT = 8765
    const val MAX_PAYLOAD = 256 * 1024
    const val MAX_CLIP_CHUNK = 64 * 1024

    enum class Type(val code: Char) {
        PING('P'), HELLO('H'), CAMERA_INFO('I'), STATUS('S'), COMMAND('C'), ANSWER('A'),
        FRAME('F'), LIST('L'), CLIPS('M'), GET('G'), CLIP_DATA('D');

        companion object {
            private val byCode = entries.associateBy { it.code.code }
            fun from(code: Int) = byCode[code]
        }
    }

    class Packet(val type: Type?, val data: ByteArray) {
        fun json() = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
    }

    fun packet(type: Type, body: JSONObject) = Packet(type, body.toString().encodeToByteArray())
    val ping = Packet(Type.PING, ByteArray(0))

    fun read(input: DataInputStream): Packet {
        val code = input.readUnsignedByte()
        val size = input.readInt()
        require(size in 0..MAX_PAYLOAD) { "Invalid message length" }
        val type = Type.from(code)
        if (type == null) {
            input.skipNBytes(size.toLong())
            return Packet(null, ByteArray(0))
        }
        return Packet(type, ByteArray(size).also(input::readFully))
    }

    fun write(output: DataOutputStream, packet: Packet) {
        require(packet.data.size <= MAX_PAYLOAD)
        output.writeByte(requireNotNull(packet.type).code.code)
        output.writeInt(packet.data.size)
        output.write(packet.data)
        output.flush()
    }
}

class LiveFrame(val sequence: Int, val timeUs: Long, val recording: Boolean, val jpeg: ByteArray) {
    fun packet(): Wire.Packet {
        require(jpeg.isNotEmpty() && jpeg.size <= Wire.MAX_PAYLOAD - HEADER)
        val buffer = ByteBuffer.allocate(HEADER + jpeg.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(sequence).putLong(timeUs).put(if (recording) 1 else 0).put(jpeg)
        return Wire.Packet(Wire.Type.FRAME, buffer.array())
    }

    companion object {
        private const val HEADER = 13
        fun decode(packet: Wire.Packet): LiveFrame {
            require(packet.type == Wire.Type.FRAME && packet.data.size > HEADER)
            val input = ByteBuffer.wrap(packet.data).order(ByteOrder.BIG_ENDIAN)
            return LiveFrame(input.int, input.long, input.get().toInt() and 1 != 0, ByteArray(input.remaining()).also { input.get(it) })
        }
    }
}

enum class ClipPart(val code: Int, val wire: String) {
    THUMB(0, "thumb"), VIDEO(1, "video");
}

class ClipData(val clip: String, val part: ClipPart, val offset: Long, val total: Long, val data: ByteArray) {
    fun packet(): Wire.Packet {
        val id = clip.encodeToByteArray()
        require(id.size in 1..255 && data.size <= Wire.MAX_CLIP_CHUNK)
        require(offset >= 0 && total >= 0 && (total == 0L && data.isEmpty() || offset <= total - data.size))
        val output = ByteBuffer.allocate(18 + id.size + data.size).order(ByteOrder.BIG_ENDIAN)
        output.put(id.size.toByte()).put(id).put(part.code.toByte()).putLong(offset).putLong(total).put(data)
        return Wire.Packet(Wire.Type.CLIP_DATA, output.array())
    }

    companion object {
        fun decode(packet: Wire.Packet): ClipData {
            require(packet.type == Wire.Type.CLIP_DATA && packet.data.size >= 19)
            val input = ByteBuffer.wrap(packet.data).order(ByteOrder.BIG_ENDIAN)
            val length = input.get().toInt() and 255
            require(length > 0 && input.remaining() >= length + 17)
            val clip = ByteArray(length).also { input.get(it) }.decodeToString(throwOnInvalidSequence = true)
            val partCode = input.get().toInt() and 255
            val part = ClipPart.entries.first { it.code == partCode }
            val offset = input.long
            val total = input.long
            require(input.remaining() <= Wire.MAX_CLIP_CHUNK)
            require(offset >= 0 && total >= 0 && (total == 0L && !input.hasRemaining() || offset <= total - input.remaining()))
            return ClipData(clip, part, offset, total, ByteArray(input.remaining()).also { input.get(it) })
        }
    }
}
