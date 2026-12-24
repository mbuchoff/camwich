package com.mbuchoff.camwich

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.asStateFlow

internal interface SessionUiActions {
    fun action(name: String, lens: String? = null, zoom: Float? = null, finalZoom: Boolean = false)
    fun openLatestClip()
    fun openClips()
    fun leaveMedia()
    fun showPrompt()
    fun retryClips()
    fun retryReplay()
    fun selectClip(ref: ClipRef)
    fun nextClips()
    fun thumbnail(ref: ClipRef)
    suspend fun availableOffline(ref: ClipRef): Boolean
    fun dismissStopWarning()
}

private object ActiveSessionActions : SessionUiActions {
    private val session get() = CamwichSession.active

    override fun action(name: String, lens: String?, zoom: Float?, finalZoom: Boolean) {
        session?.action(name, lens, zoom, finalZoom)
    }
    override fun openLatestClip() { session?.openLatestClip() }
    override fun openClips() { session?.openClips() }
    override fun leaveMedia() { session?.leaveMedia() }
    override fun showPrompt() { session?.showPrompt() }
    override fun retryClips() { session?.retryClips() }
    override fun retryReplay() { session?.retryReplay() }
    override fun selectClip(ref: ClipRef) { session?.selectClip(ref) }
    override fun nextClips() { session?.nextClips() }
    override fun thumbnail(ref: ClipRef) { session?.thumbnail(ref) }
    override suspend fun availableOffline(ref: ClipRef) = session?.availableOffline(ref) == true
    override fun dismissStopWarning() { session?.dismissStopWarning() }
}

internal class SessionViewModel : ViewModel(), SessionUiActions by ActiveSessionActions {
    val session = CamwichSession.state.asStateFlow()
    val media = CamwichSession.mediaState.asStateFlow()
    val frames = CamwichSession.frame.asStateFlow()
    val fill = CamwichSession.fillPreview.asStateFlow()

    fun toggleFill() {
        CamwichSession.fillPreview.value = !fill.value
    }

    fun forgetTarget(): String? = CamwichSession.active?.forgetTarget()

    fun forgetPairing(target: String): String? {
        val session = CamwichSession.active ?: return "Could not forget pairing. Try again."
        return session.forgetPairing(target)
    }
}
