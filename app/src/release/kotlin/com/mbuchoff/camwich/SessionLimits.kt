package com.mbuchoff.camwich

import android.content.Context
import com.mbuchoff.camwich.pairing.Identity

internal object SessionLimits {
    const val idleMs = 600_000L

    fun canConnect() = true

    fun openIdentity(context: Context) = Identity.open(context)

    fun keepRecordingFrame() = true

    fun pairingFeedback(event: (String) -> Unit) = Unit
}
