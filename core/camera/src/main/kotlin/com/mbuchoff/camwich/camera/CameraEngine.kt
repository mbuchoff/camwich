package com.mbuchoff.camwich.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraState
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.AudioStats
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.mbuchoff.camwich.protocol.LiveFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class CameraStatus(
    val recording: Boolean = false,
    val recordingMs: Long = 0,
    val lens: String = "",
    val zoom: Float = 1f,
    val lastClip: Clip? = null,
    val error: String? = null,
    val ready: Boolean = false
)

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class CameraEngine(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val scope: CoroutineScope,
    val clips: ClipLibrary,
    private val onStatus: (CameraStatus) -> Unit,
    private val onLenses: (List<Lens>, Float, Float) -> Unit,
    private val onFrame: (LiveFrame) -> Unit,
    private val recordEvent: (String) -> Unit
) {
    private val main = ContextCompat.getMainExecutor(context)
    private val library = Lenses(context)
    private var available = emptyList<Lens>()
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var recorder: Recorder? = null
    private var preview: Preview? = null
    private var video: VideoCapture<Recorder>? = null
    private var processor: PreviewEffect? = null
    private var activeLens: Lens? = null
    private var status = CameraStatus()
    private var target: ClipLibrary.RecordingTarget? = null
    @Volatile private var finishing: CompletableDeferred<ClipLibrary.PublishedRecording?>? = null
    private var recordingStop = RecordingStop()
    private var recordingStopWarning: String? = null
    private var calibration: Job? = null
    private var timer: Job? = null
    private var binding = false
    private var stopped = false
    private var rotation = Surface.ROTATION_0
    private var frameSeq = 0
    @Volatile private var firstFrameUs = Long.MAX_VALUE
    @Volatile private var physical: String? = null
    private val applyOrientation: (Int) -> Unit = ::orientationChanged
    private val orientation = object : OrientationEventListener(context) {
        override fun onOrientationChanged(angle: Int) {
            if (CameraOptions.acceptSensorOrientation()) orientationChanged(angle)
        }
    }

    private fun orientationChanged(angle: Int) {
        if (angle == OrientationEventListener.ORIENTATION_UNKNOWN) return
        rotation = when (angle) {
            in 45..134 -> Surface.ROTATION_270
            in 135..224 -> Surface.ROTATION_180
            in 225..314 -> Surface.ROTATION_90
            else -> Surface.ROTATION_0
        }
        if (finishing == null) updateRotation()
    }

    suspend fun open(refreshSavedClip: Boolean = false) {
        if (binding || stopped) return
        if (camera != null) {
            if (refreshSavedClip) {
                val previous = status.lastClip
                readLatestClip().onSuccess { clip ->
                    if (!stopped && status.lastClip == previous) publish(status.copy(lastClip = clip))
                }
            }
            return
        }
        binding = true
        try {
            CameraOptions.recordingStage("camera-open")
            val newest = readLatestClip().getOrNull()
            val instance = getProvider()
            if (stopped) return
            if (status.lastClip == null) publish(status.copy(lastClip = newest))
            provider = instance
            available = library.available(instance.availableCameraInfos)
            CameraOptions.startOrientation(applyOrientation)
            val lens = available.firstOrNull { it.id == library.currentId() } ?: available.firstOrNull()
            if (lens == null || !bind(lens)) publish(status.copy(error = "Camera is unavailable"))
            orientation.enable()
        } catch (_: Exception) {
            if (!stopped) publish(status.copy(error = "Camera is unavailable"))
        } finally {
            binding = false
        }
    }

    private suspend fun readLatestClip(): Result<Clip?> = withContext(Dispatchers.IO) {
        runCatching { clips.page(null, 1).firstOrNull() }
    }

    private suspend fun getProvider(): ProcessCameraProvider = suspendCancellableCoroutine { continuation ->
        val ready = ProcessCameraProvider.getInstance(context)
        ready.addListener({
            runCatching { ready.get() }.fold(continuation::resume, continuation::resumeWithException)
        }, main)
    }

    private fun bind(lens: Lens): Boolean {
        val instance = provider ?: return false
        val previous = activeLens
        unbind()
        publish(status.copy(ready = false))
        if (bindSupportedModes(instance, lens)) return true
        if (previous != null && previous.back != lens.back) bindSupportedModes(instance, previous)
        return false
    }

    private fun bindSupportedModes(instance: ProcessCameraProvider, requested: Lens): Boolean {
        val info = requested.selector.filter(instance.availableCameraInfos).firstOrNull() ?: return false
        for (candidate in library.captureModes(requested, info)) {
            if (bindCandidate(instance, candidate)) {
                val bound = requireNotNull(activeLens)
                available = available.map { lens ->
                    if (lens.back == candidate.back && lens.quality == requested.quality) {
                        lens.copy(mode = bound.mode, quality = bound.quality)
                    } else lens
                }
                applyLensZoom(bound)
                return true
            }
        }
        return false
    }

    private fun bindCandidate(instance: ProcessCameraProvider, lens: Lens): Boolean {
        val effect = PreviewEffect(
            frame = { time, jpeg -> onFrame(LiveFrame(++frameSeq, time, time >= firstFrameUs, jpeg)) },
            failed = { main.execute {
                if (!stopped) publish(status.copy(error = "Camera preview is unavailable"))
            } }
        )
        var useCases: Pair<Preview, VideoCapture<Recorder>>? = null
        val opened = try {
            CameraOptions.prepareUseCases()
            val previewBuilder = Preview.Builder()
                .setTargetRotation(rotation)
                .setTargetFrameRate(Range(lens.mode.fps, lens.mode.fps))
                .setResolutionSelector(ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy(AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                    .setResolutionStrategy(ResolutionStrategy(Size(640, 360), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build())
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    val id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                    if (physical != id) {
                        physical = id
                        if (id != null) recordEvent("active camera $id")
                    }
                }
            })
            val live = previewBuilder.build().apply { setSurfaceProvider(effect::provideSurface) }
            val capture = Recorder.Builder()
                .setVideoCapabilitiesSource(lens.capabilitiesSource)
                .setQualitySelector(QualitySelector.from(lens.quality))
                .build()
            val recordingUseCase = VideoCapture.Builder(capture)
                .setTargetRotation(rotation)
                .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                .setTargetFrameRate(Range(lens.mode.fps, lens.mode.fps))
                .build()
            val group = UseCaseGroup.Builder().addUseCase(live).addUseCase(recordingUseCase).addEffect(effect.cameraEffect).build()
            useCases = live to recordingUseCase
            CameraOptions.bind(lens) { instance.bindToLifecycle(owner, lens.selector, group) }
        } catch (_: Exception) {
            useCases?.let { (live, recording) -> runCatching { instance.unbind(live, recording) } }
            effect.close()
            return false
        }
        val (live, recordingUseCase) = checkNotNull(useCases)
        camera = opened
        preview = live
        video = recordingUseCase
        recorder = recordingUseCase.output
        processor = effect
        activeLens = lens
        opened.cameraInfo.cameraState.observe(owner) { cameraState ->
            if (camera !== opened || stopped) return@observe
            when {
                cameraState.error != null -> {
                    cameraLost()
                }
                cameraState.type == CameraState.Type.OPEN -> publish(status.copy(
                    ready = true, error = recordingStopWarning.takeIf { finishing != null }
                ))
            }
        }
        return true
    }

    private fun cameraLost() {
        val warning = "Camera in use by another app"
        if (finishing != null) recordingStopWarning = warning
        publish(status.copy(ready = false, error = warning))
        if (finishing != null) scope.launch { stopRecording() }
    }

    fun select(id: String): String? {
        val lens = available.firstOrNull { it.id == id } ?: return "This lens is unavailable"
        if (finishing != null && lens.back != activeLens?.back) return "Can't switch to the front camera while recording"
        if (camera == null || activeLens?.back != lens.back) {
            if (!bind(lens)) return "This lens is unavailable"
        } else {
            activeLens = lens
            applyLensZoom(lens)
        }
        library.select(lens.id)
        return null
    }

    private fun applyLensZoom(lens: Lens) {
        val opened = camera ?: return
        calibration?.cancel()
        setRatio(lens.zoom, lens.id)
        val expected = lens.physicalCamera ?: return
        if (lens.zoom < 1.5f) return
        calibration = scope.launch {
            var ratio = lens.zoom
            delay(850)
            while (physical != expected && ratio + 0.25f <= lens.zoom * 1.3f) {
                ratio += 0.25f
                if (!setRatio(ratio, lens.id)) return@launch
                delay(450)
            }
            if (physical == expected && ratio != lens.zoom && opened === camera) {
                library.calibrate(expected, ratio)
                available = available.map { if (it.physicalCamera == expected) it.copy(zoom = ratio) else it }
                sendLenses()
            }
        }
    }

    fun zoom(ratio: Float): String? {
        if (activeLens?.back != true) return "Zoom is available on the back camera"
        if (!ratio.isFinite()) return "Invalid zoom"
        calibration?.cancel()
        val closest = available.filter { it.back && it.zoom <= ratio }.maxByOrNull { it.zoom }
            ?: available.firstOrNull { it.back } ?: return "Camera is unavailable"
        if (!setRatio(ratio, closest.id)) return "Camera is unavailable"
        if (activeLens?.id != closest.id) {
            activeLens = closest
            library.select(closest.id)
        }
        return null
    }

    private fun setRatio(request: Float, lensId: String): Boolean {
        val opened = camera ?: return false
        val limits = opened.cameraInfo.zoomState.value
        val ratio = if (limits != null) request.coerceIn(limits.minZoomRatio, limits.maxZoomRatio) else request
        opened.cameraControl.setZoomRatio(ratio)
        publish(status.copy(zoom = ratio, lens = lensId))
        sendLenses()
        return true
    }

    fun sendLenses() {
        val limits = camera?.cameraInfo?.zoomState?.value
        onLenses(available, limits?.minZoomRatio ?: 1f, limits?.maxZoomRatio ?: 1f)
    }

    @SuppressLint("MissingPermission")
    suspend fun startRecording(requestedAt: Long): String? = withContext(NonCancellable) {
        if (finishing != null) return@withContext null
        val capture = recorder ?: return@withContext "Camera is unavailable"
        if (!status.ready || stopped) return@withContext "Camera is unavailable"
        val completion = CompletableDeferred<ClipLibrary.PublishedRecording?>()
        finishing = completion
        recordingStop = RecordingStop()
        recordingStopWarning = null
        firstFrameUs = Long.MAX_VALUE
        try {
            CameraOptions.recordingStage("preparation")
            val output = withContext(Dispatchers.IO) {
                if (CameraOptions.freeBytes(clips) < MIN_FREE) null else clips.begin(requestedAt)
            }
            if (output == null) {
                finishing = null
                if (!stopped) publish(status.copy(error = "Storage full"))
                completion.complete(null)
                return@withContext "Storage full"
            }
            target = output
            check(!stopped)
            val started = capture.prepareRecording(context, FileDescriptorOutputOptions.Builder(output.descriptor).build())
                .withAudioEnabled()
                .start(main, ::onRecordingEvent)
            recordingStop.install(started::stop)
        } catch (_: Exception) {
            target?.let { unfinished ->
                withContext(Dispatchers.IO) { runCatching { clips.finish(unfinished, false, 0) } }
            }
            target = null
            finishing = null
            if (!stopped) publish(status.copy(error = "Could not start recording"))
            completion.complete(null)
            return@withContext "Could not start recording"
        }
        null
    }

    private fun onRecordingEvent(event: VideoRecordEvent) {
        val elapsed = event.recordingStats.recordedDurationNanos / 1_000_000
        val warning = if (event.recordingStats.audioStats.audioState == AudioStats.AUDIO_STATE_ACTIVE) null
            else "Microphone interrupted · still filming"
        when (event) {
            is VideoRecordEvent.Start -> {
                if (stopped) return
                firstFrameUs = SystemClock.elapsedRealtimeNanos() / 1_000
                publish(status.copy(recording = true, recordingMs = 0, error = warning))
                timer = scope.launch {
                    while (finishing != null) {
                        delay(1_000)
                        if (withContext(Dispatchers.IO) { CameraOptions.freeBytes(clips) } < MIN_FREE) {
                            if (recordingStopWarning == null) recordingStopWarning = "Storage full"
                            if (!stopped) publish(status.copy(error = recordingStopWarning))
                            stopRecording()
                            break
                        }
                    }
                }
            }
            is VideoRecordEvent.Status -> if (!stopped) {
                if (CameraOptions.interruptRecording()) cameraLost()
                publish(status.copy(recording = true, recordingMs = elapsed, error = recordingStopWarning ?: warning))
            }
            is VideoRecordEvent.Finalize -> {
                // The recorder can finalize after the service has released its camera and link.
                CoroutineScope(Dispatchers.Main.immediate).launch {
                    CameraOptions.recordingStage("finalize")
                    firstFrameUs = Long.MAX_VALUE
                    val output = target
                    target = null
                    timer?.cancel()
                    timer = null
                    val save = elapsed > 0 && event.error in setOf(
                        VideoRecordEvent.Finalize.ERROR_NONE, VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
                        VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE, VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED
                    )
                    val completion = finishing
                    CameraOptions.recordingStage("publication")
                    val published = withContext(Dispatchers.IO) {
                        output?.let { runCatching { clips.finish(it, save, elapsed) }.getOrNull() }
                    }
                    val reason = recordingStopWarning
                    val error = when {
                        reason != null && published == null -> "$reason · could not save recording"
                        published == null -> "Could not save recording"
                        reason != null -> reason
                        event.error == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "Storage full"
                        event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> "Camera in use by another app"
                        else -> null
                    }
                    finishing = null
                    if (!stopped) {
                        updateRotation()
                        val lastClip = if (published == null) status.lastClip else published.clip
                        publish(status.copy(recording = false, recordingMs = 0, lastClip = lastClip, error = error))
                    }
                    completion?.complete(published)
                }
            }
        }
    }

    fun requestRecordingStop(): Deferred<ClipLibrary.PublishedRecording?>? {
        val pending = finishing ?: return null
        recordingStop.request()
        return pending
    }

    suspend fun stopRecording() {
        requestRecordingStop()?.await()
    }

    fun currentStatus() = status
    fun isRecording() = finishing != null

    suspend fun close() {
        stopped = true
        try {
            stopRecording()
        } finally {
            orientation.disable()
            CameraOptions.stopOrientation(applyOrientation)
            unbind()
        }
    }

    private fun unbind() {
        calibration?.cancel()
        camera?.cameraInfo?.cameraState?.removeObservers(owner)
        preview?.let { provider?.unbind(it) }
        video?.let { provider?.unbind(it) }
        processor?.close()
        processor = null
        camera = null
        recorder = null
        preview = null
        video = null
        activeLens = null
        physical = null
    }

    private fun publish(next: CameraStatus) {
        if (status == next) return
        status = next
        onStatus(next)
    }

    private fun updateRotation() {
        preview?.targetRotation = rotation
        video?.targetRotation = rotation
    }

    private companion object {
        const val MIN_FREE = 500L * 1024 * 1024
    }
}
