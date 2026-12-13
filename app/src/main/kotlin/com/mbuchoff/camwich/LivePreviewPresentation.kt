package com.mbuchoff.camwich

import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalView

@Composable
internal fun livePreviewPresentation(state: SessionState): Modifier {
    val view = LocalView.current
    val session = CamwichSession.active
    val role = state.role?.wire
    val epoch = state.previewEpoch
    val draw = remember(view, session, role, epoch) { PreviewDraw() }

    DisposableEffect(view, draw) {
        val observer = view.viewTreeObserver
        var disposed = false
        val callback = Runnable {
            val committedAt = SystemClock.elapsedRealtime()
            view.post {
                if (!disposed && draw.elapsedMs != null) {
                    session?.recordUi("first live frame committed role=$role epoch=$epoch " +
                        "focused=${view.hasWindowFocus()} commitElapsedMs=$committedAt")
                }
            }
        }
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (observer.isAlive && view.hasWindowFocus()) {
                    observer.removeOnPreDrawListener(this)
                    observer.registerFrameCommitCallback(callback)
                }
                return true
            }
        }
        if (view.isHardwareAccelerated && observer.isAlive) observer.addOnPreDrawListener(listener)
        onDispose {
            disposed = true
            if (observer.isAlive) {
                observer.removeOnPreDrawListener(listener)
                observer.unregisterFrameCommitCallback(callback)
            }
        }
    }

    return Modifier.drawWithContent {
        drawContent()
        if (draw.elapsedMs == null && size.width > 0 && size.height > 0) {
            val drawnAt = SystemClock.elapsedRealtime()
            draw.elapsedMs = drawnAt
            val focused = view.hasWindowFocus()
            view.post {
                session?.recordUi("first live frame drawn role=$role epoch=$epoch focused=$focused drawElapsedMs=$drawnAt")
            }
        }
    }
}

private class PreviewDraw {
    var elapsedMs: Long? = null
}
