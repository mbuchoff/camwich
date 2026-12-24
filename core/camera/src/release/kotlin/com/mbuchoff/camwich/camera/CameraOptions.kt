package com.mbuchoff.camwich.camera

import androidx.camera.core.CameraInfo

internal object CameraOptions {
    fun <T> bind(lens: Lens, bind: () -> T): T = bind()
    fun prepareUseCases() = Unit
    fun interruptRecording() = false
    suspend fun recordingStage(stage: String) = Unit
    fun freeBytes(library: ClipLibrary): Long = library.freeBytes
    fun publishClip(update: () -> Int) = update()
    fun <T> queryClipItem(query: () -> T): T = query()
    fun profile(id: String, info: CameraInfo): CameraProfile? = null
    fun startOrientation(consumer: (Int) -> Unit) = Unit
    fun stopOrientation(consumer: (Int) -> Unit) = Unit
    fun acceptSensorOrientation() = true
}
