package com.mbuchoff.camwich

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.unit.dp
import com.mbuchoff.camwich.pairing.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LivePictureTest {
    @get:Rule
    val compose = createComposeRule()

    private val picture get() = compose.onNodeWithContentDescription("Live camera")
    private val zoomCommands = mutableListOf<Float>()

    @Test
    fun doubleTapSwitchesTheRemoteBetweenFillAndWholeShotDuringRecordingWithoutSendingZoomCommands() {
        showPicture(role = Role.REMOTE, width = 150, height = 225)

        assertEquals(Color.Black, pixel(0.8f, 0.1f))
        assertEquals(Color.Red, pixel(0.1f, 0.5f))
        picture.performTouchInput { doubleClick(center) }
        assertEquals(Color.Green, pixel(0.8f, 0.1f))
        assertEquals(Color.Green, pixel(0.1f, 0.5f))

        picture.performTouchInput { doubleClick(center) }
        assertEquals(Color.Black, pixel(0.8f, 0.1f))
        assertEquals(Color.Red, pixel(0.1f, 0.5f))
        assertTrue(zoomCommands.isEmpty())
    }

    @Test
    fun pinchingTheRemoteLiveViewZoomsTheCameraInBothDisplayModes() {
        showPicture(role = Role.REMOTE, width = 150, height = 225)
        pinchOut()
        assertTrue(zoomCommands.any { it > 1f })
        assertEquals(Color.Black, pixel(0.8f, 0.1f))

        picture.performTouchInput { doubleClick(center) }
        val commandsBeforePinch = zoomCommands.size
        pinchOut()
        assertTrue(zoomCommands.drop(commandsBeforePinch).any { it > 1f })
        assertEquals(Color.Green, pixel(0.8f, 0.1f))
    }

    @Test
    fun doubleTapFillsTheRemoteLiveViewInALandscapeLayoutWithTheFrontLens() {
        showPicture(role = Role.REMOTE, lens = "front", width = 225, height = 90)

        assertEquals(Color.Black, pixel(0.02f, 0.5f))
        picture.performTouchInput { doubleClick(center) }
        assertEquals(Color.Red, pixel(0.02f, 0.5f))
    }

    @Test
    fun doubleTapOnTheCameraPhonesLivePictureKeepsTheWholeShot() {
        showPicture(role = Role.CAMERA, width = 150, height = 225)

        picture.performTouchInput { doubleClick(center) }
        assertEquals(Color.Black, pixel(0.8f, 0.1f))
    }

    private fun showPicture(role: Role, width: Int, height: Int, lens: String = "main") {
        val frame = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.GREEN)
            canvas.drawRect(0f, 0f, 25f, 90f, Paint().apply { color = android.graphics.Color.RED })
        }.asImageBitmap()
        val state = SessionState(role = role, lens = lens, zoomMin = 1f, zoomMax = 5f, recording = true)
        compose.setContent {
            var fill by remember { mutableStateOf(false) }
            LivePicture(frame, state, fill, { fill = !fill }, { zoomCommands += it }, Modifier.size(width.dp, height.dp))
        }
    }

    private fun pinchOut() {
        picture.performTouchInput {
            pinch(
                start0 = center - Offset(width * 0.1f, 0f),
                end0 = center - Offset(width * 0.3f, 0f),
                start1 = center + Offset(width * 0.1f, 0f),
                end1 = center + Offset(width * 0.3f, 0f)
            )
        }
        compose.waitForIdle()
    }

    private fun pixel(x: Float, y: Float): Color {
        val pixels = picture.captureToImage().toPixelMap()
        return pixels[(pixels.width * x).toInt(), (pixels.height * y).toInt()]
    }
}
