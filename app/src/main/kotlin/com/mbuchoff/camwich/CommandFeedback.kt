package com.mbuchoff.camwich

import com.mbuchoff.camwich.camera.CameraStatus

internal class CommandFeedback {
    private data class Refusal(val number: Long, val action: String, val message: String)

    private val completed = mutableMapOf<String, Long>()
    private var resetThrough = 0L
    private var recordingStartedAt = 0L
    private var refusal: Refusal? = null
    val message get() = refusal?.message

    fun complete(number: Long, action: String, error: String?, skipped: Boolean = false) {
        if (skipped || (number <= recordingStartedAt && saveFailure(action, error))) return
        if (number <= maxOf(resetThrough, completed[action] ?: 0)) return
        completed[action] = number
        if (error == null) {
            if (refusal?.action == action) refusal = null
        } else if (number > (refusal?.number ?: 0)) {
            refusal = Refusal(number, action, error)
        }
    }

    fun recordingStarted(number: Long) {
        completed["rec"] = maxOf(number, completed["rec"] ?: 0)
        recordingStartedAt = number
        refusal?.let { if (it.action == "rec" || saveFailure(it.action, it.message)) refusal = null }
    }

    private fun saveFailure(action: String, error: String?) = action == "stop" && CameraStatus.saveFailed(error)

    fun reset(number: Long) {
        resetThrough = number
        completed.clear()
        refusal = null
    }
}
