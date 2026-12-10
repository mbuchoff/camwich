package com.mbuchoff.camwich

import com.mbuchoff.camwich.protocol.ClipData
import com.mbuchoff.camwich.protocol.ClipPart
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClipCopiesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `reopening a partial copy resumes at its saved offset`() {
        val directory = temp.newFolder()
        val ref = ClipRef("pair-phone", "first")
        val first = ClipCopies(directory) { 500_000_000 }
        val prefix = byteArrayOf(12, 34, 56)
        val suffix = byteArrayOf(78, 50)
        assertNull(first.append(ref, part(ref, 0, 5, prefix)).file)
        val restarted = ClipCopies(directory) { 500_000_000 }
        val offset = restarted.resume(ref)
        assertEquals(3L, offset)
        val file = assertNotNull(restarted.append(ref, part(ref, offset, 5, suffix)).file)
        assertContentEquals(prefix + suffix, file.readBytes())
    }

    @Test
    fun `opening an older cached clip keeps it when the next copy evicts a clip`() {
        val copies = ClipCopies(temp.newFolder()) { 500_000_000 }
        val recent = List(5) { ClipRef("a", "clip-$it") }
        recent.forEachIndexed { i, ref ->
            val file = assertNotNull(copies.append(ref, part(ref, 0, 1, byteArrayOf(i.toByte()))).file)
            assertTrue(file.setLastModified(100_000L + i))
        }
        assertNotNull(copies.cached(recent[0]))
        val newest = ClipRef("a", "clip-5")
        assertNotNull(copies.append(newest, part(newest, 0, 1, byteArrayOf(5))).file)
        assertTrue(copies.has(recent[0]))
        assertFalse(copies.has(recent[1]))
        assertEquals(5, (recent + newest).count(copies::has))
    }

    @Test
    fun `a large clip resumes past two GiB and its temporary copy is removed when the viewer closes`() {
        val directory = temp.newFolder()
        val copies = ClipCopies(directory) { 5_000_000_000 }
        val ordinary = ClipRef("a", "small")
        assertNotNull(copies.append(ordinary, part(ordinary, 0, 1, byteArrayOf(32))).file)
        val large = ClipRef("a", "large")
        val total = 3_000_000_000L
        copies.append(large, part(large, 0, total, byteArrayOf(14)))
        val partial = directory.listFiles().orEmpty().single { it.extension == "part" }
        RandomAccessFile(partial, "rw").use { it.setLength(total - 1) }
        assertEquals(total - 1, copies.resume(large))
        val target = assertNotNull(copies.append(large, part(large, total - 1, total, byteArrayOf(87))).file)
        assertEquals(total, target.length())
        copies.releaseViewer(large)
        assertFalse(target.exists())
        assertTrue(copies.has(ordinary))
    }

    @Test
    fun `too little space for a large clip reports the problem without discarding the cache`() {
        val copies = ClipCopies(temp.newFolder()) { 500_000_000 }
        val ordinary = ClipRef("a", "small")
        copies.append(ordinary, part(ordinary, 0, 1, byteArrayOf(32)))
        val large = ClipRef("a", "large")
        val result = copies.append(large, part(large, 0, 3_000_000_000, byteArrayOf(42)))
        assertEquals("Not enough space on this phone", result.error)
        assertEquals(0L, copies.resume(large))
        assertTrue(copies.has(ordinary))
    }

    private fun part(ref: ClipRef, from: Long, total: Long, data: ByteArray) =
        ClipData(ref.id, ClipPart.VIDEO, from, total, data)
}
