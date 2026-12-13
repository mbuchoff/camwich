package com.mbuchoff.camwich

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.mbuchoff.camwich.pairing.Role
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun LiveScreen(state: SessionState, media: MediaState, modifier: Modifier = Modifier) {
    val bitmap by produceState<ImageBitmap?>(null) {
        decodeLivePreview(
            CamwichSession.frame,
            decode = { data ->
                withContext(Dispatchers.Default) {
                    BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap()
                }
            },
            display = { value = it }
        )
    }
    val canZoom = state.role == Role.REMOTE && state.lens != "front" && state.zoomMin < state.zoomMax
    val current by rememberUpdatedState(state)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(if (state.role == Role.CAMERA) "Camera" else "Remote", style = MaterialTheme.typography.titleLarge)
            state.peer?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
        Box(
            Modifier.fillMaxWidth().weight(1f).background(Color.Black).then(
                if (canZoom) Modifier.pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var zoom = current.zoom
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } >= 2) {
                                zoom = (zoom * event.calculateZoom()).coerceIn(current.zoomMin, current.zoomMax)
                                CamwichSession.active?.action("zoom", zoom = zoom)
                                event.changes.forEach { it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                } else Modifier
            ),
            contentAlignment = Alignment.Center
        ) {
            bitmap?.let {
                Image(
                    it, "Live camera", Modifier.fillMaxSize().then(livePreviewPresentation(state)),
                    contentScale = ContentScale.Fit
                )
            }
            if (bitmap == null) Text(state.error ?: "Waiting for live picture…", color = Color.White)
            if (state.recording) {
                Text(
                    "● REC  ${recordingTime(state.recMs)}",
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp).background(Color.Black).padding(6.dp),
                    color = Color(0xFFFF7777)
                )
            }
        }
        if (bitmap != null) state.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (state.lensButtons.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.lensButtons.forEach { lens ->
                    FilterChip(
                        selected = state.lens == lens.id,
                        onClick = { CamwichSession.active?.action("lens", lens = lens.id) },
                        label = { Text(lens.label) },
                        enabled = !state.recording || (state.lens == "front") == (lens.id == "front")
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { CamwichSession.active?.action(if (state.recording) "stop" else "rec") },
                enabled = state.recording || state.cameraReady
            ) { Text(if (state.recording) "STOP" else "REC") }
            AssistChip(onClick = { CamwichSession.active?.action("swap") }, label = { Text("Swap") }, enabled = !state.recording)
            if (state.role == Role.REMOTE) {
                AssistChip(onClick = { CamwichSession.active?.openLatestClip() }, label = { Text("Replay") }, enabled = media.recent != null)
                AssistChip(onClick = { CamwichSession.active?.openClips() }, label = { Text("Clips") })
            }
        }
    }
}

internal fun recordingTime(millis: Long): String {
    val seconds = millis / 1_000
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}
