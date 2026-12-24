package com.mbuchoff.camwich

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

@Composable
internal fun ReplayScreen(session: SessionState, media: MediaState, actions: SessionUiActions, modifier: Modifier) {
    val viewing = media.viewing ?: return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MediaHeader("Replay", session, media, actions)
        if ((session.linked || viewing.local) && viewing.retry) {
            Button(onClick = actions::retryReplay) { Text("Retry full replay") }
        }
        key(viewing.ref) {
            if (viewing.full == null && viewing.instant == null) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text(
                        viewing.error ?: if (session.linked) "Loading full replay… ${viewing.percent}%"
                        else if (viewing.percent > 0) "Loading full replay… ${viewing.percent}%"
                        else "Available when reconnected"
                    )
                }
            } else {
                ReplayPlayer(viewing, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ReplayPlayer(viewing: ViewingClip, modifier: Modifier) {
    val context = LocalContext.current
    val uri = viewing.full
    val instant = viewing.instant
    val fullTimes by produceState<LongArray?>(null, uri) {
        if (uri != null) awaitReplayIndex()
        value = uri?.let { file ->
            withContext(Dispatchers.IO) { runCatching { presentationTimes(context, file) }.getOrDefault(LongArray(0)) }
        }
    }
    val instantTimes = remember(instant) { instant?.pictures.orEmpty().map { it.timeUs }.toLongArray() }
    var play by rememberSaveable { mutableStateOf(true) }
    var speaker by rememberSaveable { mutableStateOf(false) }
    var speed by rememberSaveable { mutableFloatStateOf(1f) }
    var timeUs by rememberSaveable { mutableLongStateOf(0L) }
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    var x by rememberSaveable { mutableFloatStateOf(0f) }
    var y by rememberSaveable { mutableFloatStateOf(0f) }
    var ratio by remember { mutableFloatStateOf(16f / 9f) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var viewOptions by rememberSaveable { mutableStateOf(false) }
    var instantSeek by remember { mutableLongStateOf(0L) }
    val player = remember(uri) { uri?.let { replayPlayer(context) } }
    var showingFull by remember(player) { mutableStateOf(instant == null) }
    var renderedVideo by remember(player) { mutableStateOf(false) }
    var videoError by remember(player) { mutableStateOf<String?>(null) }

    DisposableEffect(player, uri) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.height > 0) ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            }

            override fun onRenderedFirstFrame() {
                renderedVideo = true
            }

            override fun onPlayerError(error: PlaybackException) {
                videoError = "Could not play the full recording"
                if (instantTimes.isNotEmpty()) {
                    timeUs = timeUs.coerceAtMost(instantTimes.last())
                    showingFull = false
                } else {
                    play = false
                }
            }
        }
        player?.addListener(listener)
        if (player != null && uri != null) {
            player.setMediaItem(MediaItem.fromUri(uri), timeUs / 1_000)
            player.prepare()
        }
        onDispose {
            player?.removeListener(listener)
            player?.release()
        }
    }

    val instantIndex = if (showingFull) -1 else indexAt(instantTimes, timeUs)
    val instantImage by produceState<ImageBitmap?>(null, instant, instantIndex) {
        if (instant != null && instantIndex >= 0) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val jpeg = instant.jpeg(instantIndex)
                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap()
                }.getOrNull()
            }
        } else {
            value = null
        }
    }
    val stillIndex = if (play) -1 else fullTimes?.let { indexAt(it, timeUs) } ?: -1
    val fullStill by produceState<ReplayStill?>(null, uri, stillIndex) {
        if (uri != null && stillIndex >= 0) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    MediaMetadataRetriever().use { retriever ->
                        retriever.setDataSource(context, uri)
                        retriever.getFrameAtIndex(stillIndex)?.asImageBitmap()?.let { ReplayStill(stillIndex, it) }
                    }
                }.getOrNull()
            }
        } else {
            value = null
        }
    }

    LaunchedEffect(player, play, fullStill, stillIndex) {
        if (videoError != null || fullStill == null) return@LaunchedEffect
        val times = fullTimes ?: return@LaunchedEffect
        if (!showingFull && !play && fullStill?.index == indexAt(times, timeUs)) {
            player?.seekTo(timeUs / 1_000)
            showingFull = true
        }
    }

    LaunchedEffect(instant, showingFull, play, speed, instantSeek) {
        if (!showingFull && play && instantTimes.isNotEmpty()) {
            val origin = SystemClock.elapsedRealtimeNanos()
            val starting = timeUs
            val end = instantTimes.last()
            while (!showingFull && timeUs < end) {
                val elapsed = (SystemClock.elapsedRealtimeNanos() - origin) / 1_000
                timeUs = minOf(end, starting + (elapsed * speed).toLong())
                delay(16)
            }
            if (!showingFull) play = false
        }
    }

    LaunchedEffect(player, play, speed, speaker, instantSeek, videoError) {
        if (player == null || videoError != null) return@LaunchedEffect
        if (!play) {
            player.pause()
            player.volume = 0f
            return@LaunchedEffect
        }
        if (!showingFull) {
            // Keep Instant Replay running while the muted decoder catches up to its clock.
            player.volume = 0f
            player.seekTo(timeUs / 1_000)
            player.playbackParameters = PlaybackParameters(speed + 0.5f)
            player.play()
            val aligned = withTimeoutOrNull(3_000) {
                while (!showingFull) {
                    val fullUs = player.currentPosition * 1_000
                    val frameReady = renderedVideo && player.playbackState == Player.STATE_READY
                    when (replayHandoff(timeUs, fullUs, frameReady)) {
                        ReplayHandoff.PREPARING, ReplayHandoff.CATCH_UP -> player.play()
                        ReplayHandoff.WAIT -> player.pause()
                        ReplayHandoff.SHOW_FULL -> {
                            timeUs = fullUs
                            showingFull = true
                        }
                    }
                    if (!showingFull) delay(10)
                }
                true
            }
            if (aligned != true) {
                player.pause()
                videoError = "Could not switch to full replay"
                return@LaunchedEffect
            }
        }
        player.playbackParameters = PlaybackParameters(speed)
        player.volume = if (speaker && speed == 1f) 1f else 0f
        player.play()
        while (isActive) {
            if (player.playbackState == Player.STATE_ENDED) {
                timeUs = fullTimes?.lastOrNull() ?: (player.currentPosition * 1_000)
                play = false
                break
            }
            if (player.playbackState == Player.STATE_READY) timeUs = player.currentPosition * 1_000
            delay(20)
        }
    }

    val positions = if (showingFull) fullTimes else instantTimes
    val canStep = positions?.isNotEmpty() == true
    val maxTime = positions?.lastOrNull() ?: instantTimes.lastOrNull() ?: 0L
    val seek: (Long) -> Unit = { target ->
        timeUs = target.coerceIn(0, maxTime)
        if (showingFull) player?.seekTo(timeUs / 1_000) else instantSeek++
    }
    val step: (Int) -> Unit = { direction ->
        if (positions != null && positions.isNotEmpty()) {
            play = false
            val target = (indexAt(positions, timeUs) + direction).coerceIn(positions.indices)
            seek(positions[target])
        }
    }

    val picture = when {
        !showingFull -> instantImage
        !play -> fullStill?.image
        else -> null
    }
    val aspect = picture?.let { it.width.toFloat() / it.height } ?: ratio
    val gestureAspect by rememberUpdatedState(aspect)
    val bounds = replayPanBounds(viewport, aspect, zoom)
    val visiblePan = Offset(x, y).boundedBy(bounds)
    LaunchedEffect(bounds, viewport) {
        if (viewport != IntSize.Zero) {
            x = visiblePan.x
            y = visiblePan.y
        }
    }
    fun resetView() {
        zoom = 1f
        x = 0f
        y = 0f
    }
    fun panBy(dx: Float, dy: Float) {
        val target = (visiblePan + Offset(dx, dy)).boundedBy(bounds)
        x = target.x
        y = target.y
    }
    if (viewOptions) {
        AlertDialog(
            onDismissRequest = { viewOptions = false },
            title = { Text("Replay view") },
            text = {
                Column {
                    Slider(zoom, { zoom = it }, valueRange = 1f..6f,
                        modifier = Modifier.semantics { contentDescription = "Replay zoom" })
                    if (bounds.x > 0) Row {
                        TextButton(onClick = { panBy(-viewport.width / 4f, 0f) }) { Text("Pan left") }
                        TextButton(onClick = { panBy(viewport.width / 4f, 0f) }) { Text("Pan right") }
                    }
                    if (bounds.y > 0) Row {
                        TextButton(onClick = { panBy(0f, -viewport.height / 4f) }) { Text("Pan up") }
                        TextButton(onClick = { panBy(0f, viewport.height / 4f) }) { Text("Pan down") }
                    }
                    TextButton(onClick = ::resetView) { Text("Reset view") }
                }
            },
            confirmButton = { TextButton(onClick = { viewOptions = false }) { Text("Done") } }
        )
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier.fillMaxWidth().weight(1f).clipToBounds().background(Color.Black)
                .onSizeChanged { viewport = it }
                .pointerInput(viewing.ref) {
                    detectTransformGestures { center, pan, scale, _ ->
                        val next = (zoom * scale).coerceIn(1f, 6f)
                        val factor = next / zoom
                        val position = Offset(
                            x + pan.x + (center.x - size.width / 2f - x) * (1 - factor),
                            y + pan.y + (center.y - size.height / 2f - y) * (1 - factor)
                        ).boundedBy(replayPanBounds(size, gestureAspect, next))
                        x = position.x
                        y = position.y
                        zoom = next
                    }
                }
                .pointerInput(viewing.ref) {
                    detectTapGestures(onDoubleTap = { resetView() })
                },
            contentAlignment = Alignment.Center
        ) {
            val transform = Modifier.graphicsLayer {
                scaleX = zoom
                scaleY = zoom
                translationX = visiblePan.x
                translationY = visiblePan.y
            }
            if (player != null) {
                key(player) {
                    AndroidView(
                        factory = { TextureView(it).also(player::setVideoTextureView) },
                        modifier = Modifier.aspectRatio(ratio).then(transform)
                    )
                }
            }
            if (picture != null) {
                val presentation = if (!showingFull) instantFramePresentation(viewing.ref) else Modifier
                Box(Modifier.matchParentSize().background(Color.Black), contentAlignment = Alignment.Center) {
                    Image(
                        picture, "Replay frame",
                        Modifier.aspectRatio(picture.width.toFloat() / picture.height).then(transform).then(presentation),
                        contentScale = ContentScale.Fit
                    )
                }
            }
            if (!showingFull && instant != null) {
                Text(
                    "Instant replay · ${viewing.percent}%",
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp).background(Color.Black).padding(6.dp),
                    color = Color.White
                )
            }
        }
        val message = viewing.error ?: videoError ?: if (fullTimes?.isEmpty() == true) "Frame positions are unavailable" else null
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (maxTime > 0) {
            Slider(value = timeUs.coerceAtMost(maxTime).toFloat() / maxTime,
                onValueChange = { seek((it * maxTime).toLong()) },
                modifier = Modifier.semantics { contentDescription = "Replay timeline" })
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StepButton("Previous frame", canStep) { count -> step(-count) }
            Button(enabled = videoError == null || instantTimes.isNotEmpty(), onClick = {
                if (!play && (maxTime > 0 && timeUs >= maxTime || showingFull && player?.playbackState == Player.STATE_ENDED)) seek(0L)
                play = !play
            }) { Text(if (play) "Pause" else "Play") }
            StepButton("Next frame", canStep) { count -> step(count) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            for (rate in listOf(0.25f, 0.5f, 1f)) {
                FilterChip(
                    selected = speed == rate, onClick = { speed = rate },
                    label = { Text(String.format(Locale.ROOT, "%s×", if (rate == 1f) "1" else rate.toString())) }
                )
            }
            FilterChip(
                selected = speaker, onClick = { speaker = !speaker },
                enabled = showingFull && uri != null && speed == 1f,
                label = { Text(if (speaker) "Sound on" else "Sound off") }
            )
            Text(recordingTime(timeUs / 1_000))
            TextButton(onClick = { viewOptions = true }) { Text("View options") }
        }
    }
}

private data class ReplayStill(val index: Int, val image: ImageBitmap)

@Composable
private fun StepButton(label: String, enabled: Boolean, step: (Int) -> Unit) {
    val current by rememberUpdatedState(step)
    val scope = rememberCoroutineScope()
    var keyRepeat by remember { mutableStateOf<Job?>(null) }
    fun stopKeyRepeat() {
        keyRepeat?.cancel()
        keyRepeat = null
    }
    LaunchedEffect(enabled) { if (!enabled) stopKeyRepeat() }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.semantics(mergeDescendants = true) {
            role = Role.Button
            if (enabled) onClick(label) { current(1); true } else disabled()
        }.then(if (enabled) Modifier.onFocusChanged {
            if (!it.isFocused) stopKeyRepeat()
        }.onKeyEvent { event ->
            if (event.key != Key.Enter && event.key != Key.Spacebar && event.key != Key.DirectionCenter) false
            else {
                if (event.type == KeyEventType.KeyDown && keyRepeat == null) {
                    keyRepeat = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        repeatReplaySteps(SystemClock::uptimeMillis, { delay(it) }) { count -> current(count) }
                    }
                } else if (event.type == KeyEventType.KeyUp) stopKeyRepeat()
                true
            }
        }.focusable().pointerInput(Unit) {
            coroutineScope {
                detectTapGestures(onPress = {
                    val repeat = launch(start = CoroutineStart.UNDISPATCHED) {
                        repeatReplaySteps(SystemClock::uptimeMillis, { delay(it) }) { count -> current(count) }
                    }
                    try {
                        tryAwaitRelease()
                    } finally {
                        repeat.cancel()
                    }
                })
            }
        } else Modifier)
    ) {
        Text(label, Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
    }
}

private fun indexAt(positions: LongArray, timeUs: Long): Int {
    if (positions.isEmpty()) return -1
    val result = positions.binarySearch(timeUs)
    return if (result >= 0) result else (-result - 2).coerceAtLeast(0)
}

private fun presentationTimes(context: Context, uri: android.net.Uri): LongArray {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(context, uri, null)
        val track = (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: return LongArray(0)
        extractor.selectTrack(track)
        val times = ArrayList<Long>()
        while (extractor.sampleTime >= 0) {
            times.add(extractor.sampleTime)
            if (!extractor.advance()) break
        }
        val first = times.minOrNull() ?: return LongArray(0)
        return times.map { it - first }.sorted().toLongArray()
    } finally {
        extractor.release()
    }
}
