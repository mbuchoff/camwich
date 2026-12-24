package com.mbuchoff.camwich

import com.mbuchoff.camwich.pairing.Role

internal enum class SessionScreen { PROMPT, LIVE, CLIPS, REPLAY }

internal fun sessionScreen(state: SessionState, media: MediaState, nearby: Boolean): SessionScreen = when {
    state.role == Role.REMOTE && media.screen == RemoteScreen.REPLAY && media.viewing != null -> SessionScreen.REPLAY
    state.role == Role.REMOTE && media.screen == RemoteScreen.CLIPS -> SessionScreen.CLIPS
    nearby && state.linked && !state.needsCamera -> SessionScreen.LIVE
    else -> SessionScreen.PROMPT
}
