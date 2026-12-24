package com.mbuchoff.camwich

import android.os.SystemClock
import android.content.Context
import com.mbuchoff.camwich.link.LocalDirectFixture
import com.mbuchoff.camwich.pairing.Identity
import java.util.concurrent.atomic.AtomicInteger

internal object SessionLimits {
    @Volatile var idleMs = 600_000L
    @Volatile var reconnectAfter = 0L
    val skipFrames = AtomicInteger()
    @Volatile var identityFailure: String? = null

    fun openIdentity(context: Context): Identity {
        val failure = identityFailure
        identityFailure = null
        when (failure) {
            "provider" -> throw java.security.ProviderException("Fixture identity provider failure")
            "io" -> throw java.io.IOException("Fixture identity storage unavailable")
        }
        return Identity.open(context)
    }

    fun canConnect() = SystemClock.elapsedRealtime() >= reconnectAfter

    fun keepRecordingFrame() = skipFrames.getAndUpdate { (it - 1).coerceAtLeast(0) } == 0

    fun pairingFeedback(event: (String) -> Unit) {
        if (LocalDirectFixture.enabled) {
            event("Local tap vibration requested elapsedMs=${LocalDirectFixture.clock ?: SystemClock.elapsedRealtime()}")
        }
    }
}
