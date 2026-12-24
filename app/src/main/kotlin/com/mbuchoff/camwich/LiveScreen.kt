package com.mbuchoff.camwich

import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material3.TextButton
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
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
internal fun LiveScreen(
    state: SessionState,
    media: MediaState,
    fillPreview: Boolean,
    togglePreviewFill: () -> Unit,
    modifier: Modifier = Modifier
) {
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
    val recording = state.recording && (state.role == Role.CAMERA || state.remoteStatusFresh)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(if (state.role == Role.CAMERA) "Camera" else "Remote", style = MaterialTheme.typography.titleLarge)
            state.peer?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
        LivePicture(
            bitmap, state, fillPreview, togglePreviewFill,
            onZoom = { CamwichSession.active?.action("zoom", zoom = it) },
            modifier = Modifier.fillMaxWidth().weight(1f),
            onZoomFinished = { CamwichSession.active?.action("zoom", zoom = it, finalZoom = true) }
        )
        SessionWarnings(state)
        if (state.lensButtons.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.lensButtons.forEach { lens ->
                    FilterChip(
                        selected = state.lens == lens.id,
                        onClick = { CamwichSession.active?.action("lens", lens = lens.id) },
                        label = { Text(lens.label) },
                        enabled = !recording || (state.lens == "front") == (lens.id == "front")
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { CamwichSession.active?.action(if (recording) "stop" else "rec") },
                enabled = state.linked && (state.role == Role.CAMERA || state.remoteStatusFresh) &&
                    (recording || state.cameraReady)
            ) { Text(if (recording) "STOP" else "REC") }
            AssistChip(onClick = { CamwichSession.active?.action("swap") }, label = { Text("Swap") }, enabled = !state.recording)
            if (state.role == Role.REMOTE) {
                AssistChip(onClick = { CamwichSession.active?.openLatestClip() }, label = { Text("Replay") }, enabled = media.recent != null)
                AssistChip(onClick = { CamwichSession.active?.openClips() }, label = { Text("Clips") })
            }
        }
    }
}

@Composable
internal fun LivePicture(
    bitmap: ImageBitmap?,
    state: SessionState,
    fillPreview: Boolean,
    togglePreviewFill: () -> Unit,
    onZoom: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onZoomFinished: (Float) -> Unit = onZoom
) {
    val isRemote = state.role == Role.REMOTE
    val canZoom = isRemote && state.lens != "front" && state.zoomMin < state.zoomMax
    val current by rememberUpdatedState(state)
    val sendZoom by rememberUpdatedState(onZoom)
    val finishZoom by rememberUpdatedState(onZoomFinished)
    val toggleFill by rememberUpdatedState(togglePreviewFill)
    val elapsed = recordingElapsed(state)
    Box(
        modifier.background(Color.Black).then(
            if (isRemote && bitmap != null) Modifier.pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { toggleFill() })
            } else Modifier
        ).then(
            if (canZoom) Modifier.pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var zoom = current.zoom
                    var changed = false
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } >= 2) {
                            val next = (zoom * event.calculateZoom()).coerceIn(current.zoomMin, current.zoomMax)
                            if (next != zoom) {
                                zoom = next
                                changed = true
                                sendZoom(zoom)
                            }
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    if (changed) finishZoom(zoom)
                }
            } else Modifier
        ),
        contentAlignment = Alignment.Center
    ) {
        bitmap?.let {
            Image(
                it, "Live camera", Modifier.fillMaxSize().then(livePreviewPresentation(state)),
                contentScale = if (isRemote && fillPreview) ContentScale.Crop else ContentScale.Fit
            )
        }
        if (bitmap == null) Text("Waiting for live picture…", color = Color.White)
        if (state.recording && (state.role == Role.CAMERA || state.remoteStatusFresh)) {
            Text(
                "● REC  ${recordingTime(elapsed)}",
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp).background(Color.Black).padding(6.dp),
                color = Color(0xFFFF7777)
            )
        }
    }
}

@Composable
internal fun SessionWarnings(state: SessionState) {
    listOfNotNull(state.error, state.commandError).distinct().forEach {
        Text(it, style = MaterialTheme.typography.bodyMedium)
    }
    if (state.stopUnconfirmed) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("STOP not confirmed", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { CamwichSession.active?.dismissStopWarning() }) { Text("Dismiss") }
        }
    }
}

@Composable
internal fun recordingElapsed(state: SessionState): Long {
    val elapsed by produceState(state.recMs, state.recMs, state.recReceivedAt, state.linked) {
        value = state.recMs
        val receipt = state.recReceivedAt ?: return@produceState
        if (!state.linked) return@produceState
        while (true) {
            value = state.recMs + (SystemClock.elapsedRealtime() - receipt).coerceAtLeast(0)
            delay(100)
        }
    }
    return elapsed
}

internal fun recordingTime(millis: Long): String {
    val seconds = millis / 1_000
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}
