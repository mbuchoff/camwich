package com.mbuchoff.camwich

import com.mbuchoff.camwich.protocol.LiveFrame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class InstantReplayTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `an instant replay can read the previous frame at the end of a forty-minute routine`() {
        InstantReplay(temp.newFolder()).use { replay ->
            replay.begin(completeBeginning = true)
            repeat(36_000) { index ->
                replay.frame(LiveFrame(index, 6_543_210L + 66_667L * index, true, byteArrayOf((index % 127).toByte())))
            }
            assertNotNull(replay.finish()).use { movie ->
                assertEquals(36_000, movie.pictures.size)
                assertEquals(2_399_945_333L, movie.pictures.last().timeUs)
                assertContentEquals(byteArrayOf((35_998 % 127).toByte()), movie.jpeg(35_998))
            }
        }
    }

    @Test
    fun `a dropped link during the next recording leaves the selected replay frame available`() {
        InstantReplay(temp.newFolder()).use { replay ->
            replay.begin(completeBeginning = true)
            replay.frame(LiveFrame(0, 10, true, byteArrayOf(7)))
            assertNotNull(replay.finish()).use { selected ->
                replay.begin(completeBeginning = true)
                replay.frame(LiveFrame(1, 100, true, byteArrayOf(8)))
                replay.lostLink()
                assertNull(replay.finish())
                assertContentEquals(byteArrayOf(7), selected.jpeg(0))
            }
        }
    }
}
