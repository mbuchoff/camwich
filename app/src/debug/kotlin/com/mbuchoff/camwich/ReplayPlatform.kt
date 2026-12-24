package com.mbuchoff.camwich

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.media3.common.MimeTypes
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import kotlinx.coroutines.CompletableDeferred
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

internal object ReplayFixture {
    @Volatile var enabled = false
    val mutedPcm = AtomicLong()
    val audiblePcm = AtomicLong()
    val volumeChanges = AtomicLong()
    @Volatile var volume = 0f
    var indexHold: CompletableDeferred<Unit>? = null

    fun holdIndex(hold: Boolean) {
        indexHold?.complete(Unit)
        indexHold = if (hold) CompletableDeferred() else null
    }

    fun reset() {
        mutedPcm.set(0)
        audiblePcm.set(0)
        volumeChanges.set(0)
    }

    fun status() = JSONObject().put("mutedPcm", mutedPcm.get()).put("audiblePcm", audiblePcm.get())
        .put("volumeChanges", volumeChanges.get()).put("volume", volume.toDouble())
}

internal suspend fun awaitReplayIndex() {
    ReplayFixture.indexHold?.await()
}

internal fun replayReceipt(source: String, clip: String, event: (String) -> Unit) {
    if (ReplayFixture.enabled) {
        event("instant replay receipt source=$source clip=$clip elapsedMs=${SystemClock.elapsedRealtime()}")
    }
}

@Composable
internal fun instantFramePresentation(ref: ClipRef): Modifier {
    if (!ReplayFixture.enabled) return Modifier
    val session = CamwichSession.active
    return framePresentation(ref) { at, focused ->
        session?.recordUi("first instant frame committed clip=${ref.id} focused=$focused elapsedMs=$at")
    }
}

@OptIn(UnstableApi::class)
internal fun replayPlayer(context: Context): ExoPlayer {
    if (!ReplayFixture.enabled) return ExoPlayer.Builder(context).build()
    val traced = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? =
            super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)?.let(::ReplayAudioSink)
    }
    return ExoPlayer.Builder(context, traced).build()
}

@OptIn(UnstableApi::class)
private class ReplayAudioSink(sink: AudioSink) : ForwardingAudioSink(sink) {
    private var gain = 1f
    private var pcm = false

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        pcm = inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    override fun setVolume(volume: Float) {
        gain = volume
        ReplayFixture.volume = volume
        ReplayFixture.volumeChanges.incrementAndGet()
        super.setVolume(volume)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val begin = buffer.position()
        val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (pcm && buffer.position() > begin) {
            val bytes = buffer.duplicate().apply { position(begin) }
            while (bytes.position() < buffer.position()) {
                if (bytes.get() != 0.toByte()) {
                    val count = if (gain == 0f) ReplayFixture.mutedPcm else ReplayFixture.audiblePcm
                    count.incrementAndGet()
                    break
                }
            }
        }
        return handled
    }
}
