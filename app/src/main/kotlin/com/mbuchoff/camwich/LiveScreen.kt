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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mbuchoff.camwich.pairing.Role
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

@Composable
internal fun LiveScreen(
    state: SessionState,
    media: MediaState,
    frames: StateFlow<ByteArray?>,
    actions: SessionUiActions,
    fillPreview: Boolean,
    togglePreviewFill: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bitmap by produceState<ImageBitmap?>(null) {
        decodeLivePreview(
            frames,
            decode = { data ->
                withContext(Dispatchers.Default) {
                    BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap()
                }
            },
            display = { value = it }
        )
    }
    val recording = state.recording && (state.role == Role.CAMERA || state.remoteStatusFresh)
    var viewOptions by rememberSaveable { mutableStateOf(false) }
    if (viewOptions && state.role == Role.REMOTE) {
        var selectedZoom by rememberSaveable(state.zoomMin, state.zoomMax) { mutableFloatStateOf(state.zoom) }
        AlertDialog(
            onDismissRequest = { viewOptions = false },
            title = { Text("Live view") },
            text = {
                Column {
                    TextButton(onClick = togglePreviewFill) { Text(if (fillPreview) "Fit picture" else "Fill screen") }
                    if (state.lens != "front" && state.zoomMin < state.zoomMax) {
                        Slider(
                            value = selectedZoom.coerceIn(state.zoomMin, state.zoomMax),
                            onValueChange = {
                                selectedZoom = it
                                actions.action("zoom", zoom = it)
                            },
                            onValueChangeFinished = { actions.action("zoom", zoom = selectedZoom, finalZoom = true) },
                            valueRange = state.zoomMin..state.zoomMax,
                            modifier = Modifier.semantics { contentDescription = "Camera zoom" }
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { viewOptions = false }) { Text("Done") } }
        )
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(if (state.role == Role.CAMERA) "Camera" else "Remote", style = MaterialTheme.typography.titleLarge)
            state.peer?.let { Text(it, Modifier.weight(1f).padding(horizontal = 8.dp), style = MaterialTheme.typography.bodyMedium) }
            if (state.role == Role.REMOTE && bitmap != null) {
                TextButton(onClick = { viewOptions = true }) { Text("View options") }
            }
        }
        LivePicture(
            bitmap, state, fillPreview, togglePreviewFill,
            onZoom = { actions.action("zoom", zoom = it) },
            modifier = Modifier.fillMaxWidth().weight(1f),
            onZoomFinished = { actions.action("zoom", zoom = it, finalZoom = true) }
        )
        SessionWarnings(state, actions::dismissStopWarning)
        if (state.lensButtons.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.lensButtons.forEach { lens ->
                    FilterChip(
                        selected = state.lens == lens.id,
                        onClick = { actions.action("lens", lens = lens.id) },
                        label = { Text(lens.label) },
                        enabled = !recording || (state.lens == "front") == (lens.id == "front")
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { actions.action(if (recording) "stop" else "rec") },
                enabled = state.linked && (state.role == Role.CAMERA || state.remoteStatusFresh) &&
                    (recording || state.cameraReady)
            ) { Text(if (recording) "STOP" else "REC") }
            AssistChip(onClick = { actions.action("swap") }, label = { Text("Swap") }, enabled = !state.recording)
            if (state.role == Role.REMOTE) {
                AssistChip(onClick = actions::openLatestClip, label = { Text("Replay") }, enabled = media.recent != null)
                AssistChip(onClick = actions::openClips, label = { Text("Clips") })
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
internal fun SessionWarnings(state: SessionState, dismissStopWarning: () -> Unit) {
    listOfNotNull(state.error, state.commandError).distinct().forEach {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
    }
    if (state.stopUnconfirmed) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("STOP not confirmed", Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = dismissStopWarning) { Text("Dismiss") }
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
