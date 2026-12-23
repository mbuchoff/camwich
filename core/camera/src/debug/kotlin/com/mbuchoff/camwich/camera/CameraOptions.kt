package com.mbuchoff.camwich.camera

import android.annotation.SuppressLint
import android.util.Size
import androidx.camera.core.CameraInfo
import androidx.camera.core.DynamicRange
import androidx.camera.video.Recorder

internal object CameraOptions {
    @SuppressLint("RestrictedApi")
    fun profile(id: String, info: CameraInfo): CameraProfile? {
        val cap = CameraFixtures.qualityCap ?: return null
        if (id != cap.first) return null
        // Emulator cameras can support SD through the codec even with only an HD camcorder profile.
        val source = Recorder.VIDEO_CAPABILITIES_SOURCE_CODEC_CAPABILITIES
        val capabilities = Recorder.getVideoCapabilities(info, source)
        val video = capabilities.getProfiles(cap.second, DynamicRange.SDR)?.defaultVideoProfile ?: return null
        return CameraProfile(cap.second, Size(video.width, video.height), source)
    }

    fun startOrientation(consumer: (Int) -> Unit) {
        CameraFixtures.orientationConsumer = consumer
        CameraFixtures.orientation?.let(consumer)
    }

    fun stopOrientation(consumer: (Int) -> Unit) {
        if (CameraFixtures.orientationConsumer === consumer) CameraFixtures.orientationConsumer = null
    }

    fun acceptSensorOrientation() = CameraFixtures.orientation == null
}
