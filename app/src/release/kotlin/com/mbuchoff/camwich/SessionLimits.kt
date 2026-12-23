package com.mbuchoff.camwich

internal object SessionLimits {
    const val idleMs = 600_000L

    fun canConnect() = true

    fun consumeAbsentJoin() = false

    fun keepRecordingFrame() = true

    fun pairingFeedback(event: (String) -> Unit) = Unit
}
