package com.mbuchoff.camwich.camera

import androidx.camera.core.CameraInfo

internal object CameraOptions {
    fun profile(id: String, info: CameraInfo): CameraProfile? = null
    fun startOrientation(consumer: (Int) -> Unit) = Unit
    fun stopOrientation(consumer: (Int) -> Unit) = Unit
    fun acceptSensorOrientation() = true
}
