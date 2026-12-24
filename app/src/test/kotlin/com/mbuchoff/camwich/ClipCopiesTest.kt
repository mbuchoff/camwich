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
    fun `reopening the Remote clip cache keeps the most recently viewed copies that fit its limits`() {
        val directory = temp.newFolder()
        val beforeCrash = ClipCopies(directory, maxBytes = 100, maxClips = 10) { 500_000_000 }
        val clips = List(6) { ClipRef("phone", "clip-$it") }
        clips.forEachIndexed { index, ref ->
            val bytes = ByteArray(if (index == 3) 5 else 2)
            val file = assertNotNull(beforeCrash.append(ref, part(ref, 0, bytes.size.toLong(), bytes)).file)
            assertTrue(file.setLastModified(100_000L + index))
        }
        val byteLimited = ClipCopies(directory, maxBytes = 6, maxClips = 6) { 500_000_000 }
        assertEquals(listOf(clips[2], clips[4], clips[5]), clips.filter(byteLimited::has))
        val countLimited = ClipCopies(directory, maxBytes = 100, maxClips = 2) { 500_000_000 }
        assertEquals(clips.takeLast(2), clips.filter(countLimited::has))
        assertEquals(4L, directory.listFiles().orEmpty().sumOf { it.length() })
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
    fun `low space during a large Replay copy preserves its resume offset and other cached clips`() {
        var available = 5_000_000_000L
        val copies = ClipCopies(temp.newFolder()) { available }
        val first = ClipRef("a", "small")
        val second = ClipRef("b", "small")
        copies.append(first, part(first, 0, 1, byteArrayOf(32)))
        copies.append(second, part(second, 0, 1, byteArrayOf(33)))
        val large = ClipRef("a", "large")
        copies.append(large, part(large, 0, 3_000_000_000, byteArrayOf(41)))
        assertEquals(1L, copies.resume(large))
        available = 500_000_000
        val result = copies.append(large, part(large, 1, 3_000_000_000, byteArrayOf(42)))
        assertEquals("Not enough space on this phone", result.error)
        assertTrue(result.retry)
        assertEquals(1L, copies.resume(large))
        assertContentEquals(byteArrayOf(32), assertNotNull(copies.cached(first)).readBytes())
        assertContentEquals(byteArrayOf(33), assertNotNull(copies.cached(second)).readBytes())
    }

    @Test
    fun `reopening an over-limit cache after a background copy stops just after rename keeps the more recently viewed clip`() {
        val directory = temp.newFolder()
        val first = ClipRef("phone", "viewed")
        val second = ClipRef("phone", "background")
        val copies = ClipCopies(directory) { 500_000_000 }
        copies.append(first, part(first, 0, 1, byteArrayOf(1)), selectedAt = 200_000)
        val interrupted = ClipCopies(directory, rename = { partial, finished ->
            assertTrue(partial.renameTo(finished))
            false
        }) { 500_000_000 }
        kotlin.test.assertFailsWith<IllegalStateException> {
            interrupted.append(second, part(second, 0, 1, byteArrayOf(2)), selectedAt = 100_000)
        }
        val restarted = ClipCopies(directory, maxClips = 1) { 500_000_000 }
        assertTrue(restarted.has(first))
        assertFalse(restarted.has(second))
    }

    private fun part(ref: ClipRef, from: Long, total: Long, data: ByteArray) =
        ClipData(ref.id, ClipPart.VIDEO, from, total, data)
}
