package com.mbuchoff.camwich

import kotlinx.coroutines.flow.StateFlow

internal suspend fun <Frame> decodeLivePreview(
    frames: StateFlow<ByteArray?>,
    decode: suspend (ByteArray) -> Frame?,
    display: (Frame?) -> Unit
) {
    // Let the current decode finish. StateFlow conflates inputs that arrive while it runs.
    frames.collect { jpeg -> display(jpeg?.let { decode(it) }) }
}
