package com.mbuchoff.camwich.camera

import android.net.Uri
import androidx.camera.core.CameraInfo

internal object CameraOptions {
    fun <T> bind(lens: Lens, bind: () -> T): T = bind()
    fun prepareUseCases() = Unit
    fun lensChoices(lenses: List<Lens>) = lenses
    fun trackOpened(opened: () -> Unit) = Unit
    fun untrackOpened(opened: () -> Unit) = Unit
    fun interruptRecording() = false
    suspend fun recordingStage(stage: String) = Unit
    fun freeBytes(library: ClipLibrary): Long = library.freeBytes
    fun markClipComplete(write: () -> Boolean) = write()
    fun deletePendingClip(uri: Uri, delete: () -> Int) = delete()
    fun publishClip(uri: Uri, update: () -> Int) = update()
    fun <T> queryPublishedClip(uri: Uri, query: () -> T): T = query()
    fun <T> queryClipItem(query: () -> T): T = query()
    fun profile(id: String, info: CameraInfo): CameraProfile? = null
    fun startOrientation(consumer: (Int) -> Unit) = Unit
    fun stopOrientation(consumer: (Int) -> Unit) = Unit
    fun acceptSensorOrientation() = true
}
