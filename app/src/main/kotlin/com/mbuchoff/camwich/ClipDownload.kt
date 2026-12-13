package com.mbuchoff.camwich

import com.mbuchoff.camwich.protocol.ClipData

/** Owns the one requested video. Ordinary copies can outlive the Replay screen. */
internal class ClipDownload(private val copies: ClipCopies) {
    var active: ClipRef? = null
        private set
    private var temporary = false

    fun start(ref: ClipRef) {
        if (active == ref) return
        cancel()
        copies.prepare(ref)
        active = ref
    }

    fun receive(ref: ClipRef, chunk: ClipData, viewing: Boolean): ClipCopies.Progress? {
        if (active != ref) return null
        temporary = copies.isTemporary(chunk.total)
        if (temporary && !viewing) {
            cancel()
            return null
        }

        val progress = runCatching { copies.append(ref, chunk) }.getOrElse {
            copies.discardPartial(ref)
            ClipCopies.Progress(error = "Could not copy this clip")
        }
        if (progress.file != null || progress.error != null) {
            active = null
            temporary = false
        }
        return progress
    }

    fun leaveViewer(ref: ClipRef) {
        if (active == ref && temporary) cancel()
        copies.releaseViewer(ref)
    }

    fun cancel() {
        active?.let(copies::discardPartial)
        active = null
        temporary = false
    }
}
