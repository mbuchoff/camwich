package com.mbuchoff.camwich

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import com.mbuchoff.camwich.pairing.Role
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

class SessionControlsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun liveViewOptionsChangeTheFillButtonLabelAndDispatchZoomAndFinalZoom() {
        val actions = Actions()
        val bytes = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888)
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
            bitmap.recycle()
        }.toByteArray()
        val frames = MutableStateFlow<ByteArray?>(bytes)
        compose.setContent {
            var fill by remember { mutableStateOf(false) }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.35f)) {
                LiveScreen(
                    SessionState(linked = true, role = Role.REMOTE, lens = "main", zoom = 1f, zoomMin = 1f, zoomMax = 4f),
                    MediaState(), frames, actions, fill, { fill = !fill }
                )
            }
        }
        compose.onNodeWithText("View options").performClick()
        compose.onNodeWithText("Fill screen").performClick()
        compose.onNodeWithText("Fit picture").assertExists()
        assertTrue(actions.calls.isEmpty())
        compose.onNodeWithContentDescription("Camera zoom").performSemanticsAction(SemanticsActions.SetProgress) { it(2.5f) }
        assertEquals(listOf(Triple("zoom", 2.5f, false), Triple("zoom", 2.5f, true)), actions.calls)
    }

    @Test
    fun storageWarningAndUnconfirmedStopExposePoliteAndAssertiveLiveRegions() {
        compose.setContent {
            SessionWarnings(SessionState(error = "Storage full", stopUnconfirmed = true), {})
        }
        compose.onNodeWithText("Storage full").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        )
        compose.onNodeWithText("STOP not confirmed").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive)
        )
    }

    private class Actions : SessionUiActions {
        val calls = mutableListOf<Triple<String, Float?, Boolean>>()
        override fun action(name: String, lens: String?, zoom: Float?, finalZoom: Boolean) { calls += Triple(name, zoom, finalZoom) }
        override fun openLatestClip() = Unit
        override fun openClips() = Unit
        override fun leaveMedia() = Unit
        override fun showPrompt() = Unit
        override fun retryClips() = Unit
        override fun retryReplay() = Unit
        override fun selectClip(ref: ClipRef) = Unit
        override fun nextClips() = Unit
        override fun thumbnail(ref: ClipRef) = Unit
        override suspend fun availableOffline(ref: ClipRef) = false
        override fun dismissStopWarning() = Unit
    }
}
