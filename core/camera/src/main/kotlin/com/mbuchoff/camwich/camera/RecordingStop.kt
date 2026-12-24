package com.mbuchoff.camwich.camera

internal class RecordingStop {
    private var stop: (() -> Unit)? = null
    private var requested = false

    fun install(stop: () -> Unit) {
        if (requested) stop() else this.stop = stop
    }

    fun request() {
        requested = true
        val action = stop
        stop = null
        action?.invoke()
    }
}
