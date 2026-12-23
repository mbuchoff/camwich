package com.mbuchoff.camwich.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Range
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import org.json.JSONObject
import kotlin.math.hypot

data class VideoMode(val width: Int, val height: Int, val fps: Int) {
    fun json() = JSONObject().put("w", width).put("h", height).put("fps", fps)
}

internal data class CameraProfile(val quality: Quality, val size: android.util.Size, val source: Int)

data class Lens(
    val id: String,
    val label: String,
    val back: Boolean,
    val zoom: Float,
    val mode: VideoMode,
    internal val physicalCamera: String?,
    internal val quality: Quality,
    internal val capabilitiesSource: Int = Recorder.VIDEO_CAPABILITIES_SOURCE_CAMCORDER_PROFILE
) {
    fun json() = JSONObject().put("id", id).put("label", label).put("zoom", zoom).put("video", mode.json())

    internal val selector
        get() = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
}

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal class Lenses(context: Context) {
    private val cameras = context.getSystemService(CameraManager::class.java)
    private val saved = context.getSharedPreferences("lenses", Context.MODE_PRIVATE)

    fun currentId() = saved.getString("last", "main") ?: "main"

    fun select(id: String) {
        saved.edit().putString("last", id).apply()
    }

    fun calibrate(physicalId: String, zoom: Float) {
        saved.edit().putFloat("zoom:$physicalId", zoom).apply()
    }

    fun available(infos: List<CameraInfo>): List<Lens> = buildList {
        for ((selector, back) in listOf(CameraSelector.DEFAULT_BACK_CAMERA to true, CameraSelector.DEFAULT_FRONT_CAMERA to false)) {
            val info = selector.filter(infos).firstOrNull() ?: continue
            val id = Camera2CameraInfo.from(info).cameraId
            val chars = cameras.getCameraCharacteristics(id)
            val qualities = Recorder.getVideoCapabilities(info).getSupportedQualities(DynamicRange.SDR)
            val quality = listOf(Quality.FHD, Quality.HD, Quality.SD).firstOrNull { it in qualities } ?: continue
            val defaultSize = QualitySelector.getResolution(info, quality) ?: continue
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            val fps = fpsRanges.filter { it.lower <= 30 }.maxOfOrNull { minOf(it.upper, 30) } ?: 30
            fun lens(id: String, label: String, zoom: Float, physicalId: String?): Lens {
                val profile = CameraOptions.profile(id, info)
                val size = profile?.size ?: defaultSize
                return Lens(id, label, back, zoom, VideoMode(size.width, size.height, fps), physicalId,
                    profile?.quality ?: quality, profile?.source ?: Recorder.VIDEO_CAPABILITIES_SOURCE_CAMCORDER_PROFILE)
            }
            if (!back) {
                add(lens("front", "Front", 1f, null))
                continue
            }
            val base = equivalentFocalLength(chars)
            val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
            val physical = chars.physicalCameraIds.mapNotNull { physicalId ->
                equivalentFocalLength(cameras.getCameraCharacteristics(physicalId))?.let { physicalId to it }
            }.sortedBy { it.second }
            if (base == null || physical.isEmpty()) {
                add(lens("main", "Back", 1f, null))
                continue
            }
            for ((physicalId, focalLength) in physical) {
                val nominal = zoomRange.clamp(focalLength / base)
                val zoom = zoomRange.clamp(saved.getFloat("zoom:$physicalId", nominal))
                val (lensId, label) = when {
                    nominal < 0.8f -> "ultrawide" to "Ultrawide"
                    nominal < 1.5f -> "main" to "Main"
                    else -> "telephoto" to "Telephoto"
                }
                add(lens(lensId, label, zoom, physicalId))
            }
        }
    }.distinctBy { it.id }

    private fun equivalentFocalLength(camera: CameraCharacteristics): Float? {
        val lens = camera.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = camera.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        return lens * 43.27f / hypot(sensor.width, sensor.height)
    }
}
