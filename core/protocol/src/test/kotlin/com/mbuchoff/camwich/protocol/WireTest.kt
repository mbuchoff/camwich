package com.mbuchoff.camwich.protocol

import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WireTest {
    @Test
    fun `a phone skips an unknown message and reads the following heartbeat`() {
        val bytes = byteArrayOf('Z'.code.toByte(), 0, 0, 0, 2, 0x80.toByte(), 0xFF.toByte(), 'P'.code.toByte(), 0, 0, 0, 0)
        val stream = DataInputStream(ByteArrayInputStream(bytes))
        assertNull(Wire.read(stream).type)
        assertEquals(Wire.Type.PING, Wire.read(stream).type)
    }

    @Test
    fun `a payload over 256 KiB is refused before any payload bytes are read`() {
        val header = byteArrayOf('F'.code.toByte(), 0, 4, 0, 1)
        assertFailsWith<IllegalArgumentException> { Wire.read(DataInputStream(ByteArrayInputStream(header))) }
    }

    @Test
    fun `encoding and decoding clip data preserves a resume byte offset beyond four GiB`() {
        val store = ByteArrayOutputStream()
        Wire.write(DataOutputStream(store),
            ClipData("abc", ClipPart.VIDEO, 0x1_0102_0304L, 0x1_0203_0405L, byteArrayOf(11, 22, 33)).packet())
        val bytes = store.toByteArray()
        assertContentEquals(
            byteArrayOf('D'.code.toByte(), 0, 0, 0, 24, 3, 97, 98, 99, 1, 0, 0, 0, 1, 1, 2, 3, 4),
            bytes.copyOfRange(0, 18)
        )
        val decoded = ClipData.decode(Wire.read(DataInputStream(ByteArrayInputStream(bytes))))
        assertEquals(0x1_0102_0304L, decoded.offset)
        assertEquals(0x1_0203_0405L, decoded.total)
        assertContentEquals(byteArrayOf(11, 22, 33), decoded.data)
    }

    @Test
    fun `a live frame keeps its recording flag and microsecond timestamp`() {
        val frame = LiveFrame(36, 9_876_543L, true, byteArrayOf(1, 2, 3))
        val observed = LiveFrame.decode(frame.packet())
        assertTrue(observed.recording)
        assertEquals(9_876_543L, observed.timeUs)
        assertContentEquals(byteArrayOf(1, 2, 3), observed.jpeg)
    }
}
