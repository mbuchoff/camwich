package com.mbuchoff.camwich.camera

import android.annotation.SuppressLint
import android.database.StaleDataException
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.util.Size
import androidx.camera.core.CameraInfo
import androidx.camera.core.DynamicRange
import androidx.camera.video.Recorder
import java.io.IOException

internal object CameraOptions {
    fun <T> bind(lens: Lens, bind: () -> T): T {
        check(lens.id != CameraFixtures.rejectedLens && lens.mode.height != CameraFixtures.rejectedHeight)
        return bind()
    }

    fun prepareUseCases() {
        if (CameraFixtures.failCameraConstruction) {
            CameraFixtures.failCameraConstruction = false
            error("Fixture use case construction failed")
        }
    }

    fun lensChoices(lenses: List<Lens>): List<Lens> {
        if (!CameraFixtures.virtualTelephoto || lenses.any { it.id == "telephoto" }) return lenses
        val back = lenses.firstOrNull { it.back } ?: return lenses
        return lenses + back.copy(id = "telephoto", label = "Telephoto", zoom = 2f, physicalCamera = "fixture-unavailable")
    }

    fun interruptRecording(): Boolean = CameraFixtures.interruptRecording.also { CameraFixtures.interruptRecording = false }
    fun trackOpened(opened: () -> Unit) { CameraFixtures.opened = opened }
    fun untrackOpened(opened: () -> Unit) {
        if (CameraFixtures.opened === opened) CameraFixtures.opened = null
    }

    suspend fun recordingStage(stage: String) = CameraFixtures.recordingStage(stage)
    fun freeBytes(library: ClipLibrary): Long = if (CameraFixtures.storageFull) 0 else library.freeBytes
    fun markClipComplete(write: () -> Boolean): Boolean {
        if (!CameraFixtures.failCompletionMarker) return write()
        CameraFixtures.failCompletionMarker = false
        return false
    }

    fun deletePendingClip(uri: Uri, delete: () -> Int): Int {
        if (uri.toString() == CameraFixtures.failingRecoveryRow) throw IOException("Fixture pending row unavailable")
        return delete()
    }

    fun publishClip(uri: Uri, update: () -> Int): Int {
        if (uri.toString() == CameraFixtures.failingPublicationRow) {
            throw IllegalStateException("Fixture publication rename failed")
        }
        if (CameraFixtures.failClipPublication) {
            CameraFixtures.failClipPublication = false
            throw IOException("Fixture publication unavailable")
        }
        return update()
    }

    fun <T> queryPublishedClip(uri: Uri, query: () -> T): T {
        if (uri.toString() == CameraFixtures.failingPublishedMetadata) {
            throw SQLiteException("Fixture published clip metadata unavailable")
        }
        return queryClipItem(query)
    }

    fun <T> queryClipItem(query: () -> T): T {
        val failure = CameraFixtures.clipQueryFailure
        CameraFixtures.clipQueryFailure = null
        when (failure) {
            "sqlite" -> throw SQLiteException("Fixture item query unavailable")
            "stale" -> throw StaleDataException("Fixture cursor unavailable")
        }
        return query()
    }

    @SuppressLint("RestrictedApi")
    fun profile(id: String, info: CameraInfo): CameraProfile? {
        val cap = CameraFixtures.qualityCap ?: return null
        if (id != cap.first) return null
        // Emulator cameras can support SD through the codec even with only an HD camcorder profile.
        val source = Recorder.VIDEO_CAPABILITIES_SOURCE_CODEC_CAPABILITIES
        val capabilities = Recorder.getVideoCapabilities(info, source)
        val video = capabilities.getProfiles(cap.second, DynamicRange.SDR)?.defaultVideoProfile
        val size = video?.let { Size(it.width, it.height) } ?: if (cap.second == androidx.camera.video.Quality.FHD) {
            Size(1920, 1080)
        } else return null
        return CameraProfile(cap.second, size, source)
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
