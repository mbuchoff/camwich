package com.mbuchoff.camwich

import com.mbuchoff.camwich.protocol.ClipData
import com.mbuchoff.camwich.protocol.ClipPart
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ClipDownloadTest {
    @get:Rule val temp = TemporaryFolder()
    private val first = ClipRef("camera", "first")
    private val second = ClipRef("camera", "second")

    @Test
    fun `reselecting a clip ignores the delayed chunk from its canceled copy`() {
        val copies = ClipCopies(temp.newFolder()) { 5_000_000_000 }
        val download = ClipDownload(copies)
        download.start(first)
        download.receive(first, part(first, 0, 4, byteArrayOf(1, 2)), viewing = true)
        download.start(second)
        download.start(first)

        assertNull(download.receive(first, part(first, 2, 4, byteArrayOf(3, 4)), viewing = true))
        val done = assertNotNull(download.receive(first, part(first, 0, 4, byteArrayOf(1, 2, 3, 4)), viewing = true))
        assertContentEquals(byteArrayOf(1, 2, 3, 4), assertNotNull(done.file).readBytes())
    }

    @Test
    fun `completing a background copy preserves the older watched clip when the cache only fits one`() {
        val published = mutableListOf<ByteArray>()
        val copies = ClipCopies(temp.newFolder(), maxBytes = 6, rename = { part, finished ->
            published += part.readBytes()
            part.renameTo(finished)
        }) { 5_000_000_000 }
        val download = ClipDownload(copies)
        val watched = byteArrayOf(1, 2, 3, 4)
        val background = byteArrayOf(5, 6, 7, 8)
        copies.append(second, part(second, 0, 4, watched), selectedAt = 1_000)
        download.start(first)

        val result = assertNotNull(download.receive(first, part(first, 0, 4, background), viewing = false) { second })

        assertEquals(2, published.size)
        assertContentEquals(background, published[1])
        assertEquals(100, result.percent)
        assertNull(download.active)
        assertContentEquals(watched, assertNotNull(copies.cached(second)).readBytes())
        assertNull(copies.cached(first))
    }

    @Test
    fun `returning from Replay to Clips lets an in-progress cacheable copy finish`() {
        val copies = ClipCopies(temp.newFolder()) { 5_000_000_000 }
        val download = ClipDownload(copies)
        download.start(first)
        download.receive(first, part(first, 0, 4, byteArrayOf(1, 2)), viewing = true)

        download.leaveViewer(first)

        assertEquals(first, download.active)
        assertEquals(2L, copies.resume(first))
        val result = assertNotNull(download.receive(first, part(first, 2, 4, byteArrayOf(3, 4)), viewing = false))
        assertContentEquals(byteArrayOf(1, 2, 3, 4), assertNotNull(result.file).readBytes())
    }

    @Test
    fun `requesting another video removes the previous partial copy and ignores its later chunks`() {
        val copies = ClipCopies(temp.newFolder()) { 5_000_000_000 }
        val download = ClipDownload(copies)
        download.start(first)
        download.receive(first, part(first, 0, 4, byteArrayOf(1, 2)), viewing = true)

        download.start(second)

        assertEquals(second, download.active)
        assertEquals(0L, copies.resume(first))
        assertNull(download.receive(first, part(first, 2, 4, byteArrayOf(3, 4)), viewing = false))
    }

    @Test
    fun `leaving Replay cancels a video copy over 2 GB and removes its partial file`() {
        val copies = ClipCopies(temp.newFolder()) { 5_000_000_000 }
        val download = ClipDownload(copies)
        download.start(first)
        download.receive(first, part(first, 0, 3_000_000_000, byteArrayOf(1, 2)), viewing = true)

        download.leaveViewer(first)

        assertNull(download.active)
        assertEquals(0L, copies.resume(first))
    }

    @Test
    fun `a video over 2 GB arriving after Back does not create a temporary copy`() {
        val copies = ClipCopies(temp.newFolder()) { 5_000_000_000 }
        val download = ClipDownload(copies)
        download.start(first)
        download.leaveViewer(first)

        assertNull(download.receive(first, part(first, 0, 3_000_000_000, byteArrayOf(1, 2)), viewing = false))
        assertNull(download.active)
        assertEquals(0L, copies.resume(first))
    }

    private fun part(ref: ClipRef, offset: Long, total: Long, data: ByteArray) =
        ClipData(ref.id, ClipPart.VIDEO, offset, total, data)
}
