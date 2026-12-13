package com.mbuchoff.camwich

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals

class LivePreviewFramesTest {
    @Test
    fun `new JPEGs do not cancel the first preview decode and the next decode uses the newest JPEG`() = runBlocking {
        val frames = MutableStateFlow<ByteArray?>(byteArrayOf(1))
        val finishFirstDecode = CompletableDeferred<Unit>()
        val images = Channel<Int?>(Channel.UNLIMITED)
        val livePreview = launch(start = CoroutineStart.UNDISPATCHED) {
            decodeLivePreview(
                frames,
                decode = { jpeg ->
                    val frame = jpeg.single().toInt()
                    if (frame == 1) finishFirstDecode.await()
                    frame
                },
                display = { images.trySend(it) }
            )
        }
        try {
            frames.value = byteArrayOf(2)
            frames.value = byteArrayOf(3)
            finishFirstDecode.complete(Unit)

            withTimeout(1_000L) {
                assertEquals(1, images.receive())
                assertEquals(3, images.receive())
            }
        } finally {
            livePreview.cancelAndJoin()
        }
    }
}
