package com.mbuchoff.camwich

import com.mbuchoff.camwich.protocol.ClipData

/** Owns the one requested video. Ordinary copies can outlive the Replay screen. */
internal class ClipDownload(private val copies: ClipCopies) {
    var active: ClipRef? = null
        private set
    private var temporary = false
    private var nextOffset = 0L
    private var selectedAt = 0L

    fun start(ref: ClipRef) {
        if (active == ref) return
        cancel()
        copies.prepare(ref)
        active = ref
        selectedAt = System.currentTimeMillis()
        nextOffset = copies.resume(ref)
    }

    fun requestFrom(offset: Long) {
        nextOffset = offset
    }

    fun viewed(ref: ClipRef) {
        if (active == ref) selectedAt = System.currentTimeMillis()
    }

    fun receive(ref: ClipRef, chunk: ClipData, viewing: Boolean, activeViewer: () -> ClipRef? = { null }): ClipCopies.Progress? {
        if (active != ref || chunk.offset != nextOffset) return null
        temporary = copies.isTemporary(chunk.total)
        if (temporary && !viewing) {
            cancel()
            return null
        }

        val progress = runCatching { copies.append(ref, chunk, selectedAt, activeViewer) }.getOrElse {
            copies.discardPartial(ref)
            ClipCopies.Progress(error = "Could not copy this clip")
        }
        if (progress.file != null || progress.error != null || progress.percent == 100) {
            active = null
            temporary = false
        } else {
            nextOffset += chunk.data.size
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
