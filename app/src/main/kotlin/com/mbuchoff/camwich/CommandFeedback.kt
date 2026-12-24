package com.mbuchoff.camwich

internal class CommandFeedback {
    private data class Refusal(val number: Long, val action: String, val message: String)

    private val completed = mutableMapOf<String, Long>()
    private var resetThrough = 0L
    private var refusal: Refusal? = null
    val message get() = refusal?.message

    fun complete(number: Long, action: String, error: String?) {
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
        if (refusal?.action == "rec") refusal = null
    }

    fun reset(number: Long) {
        resetThrough = number
        completed.clear()
        refusal = null
    }
}
