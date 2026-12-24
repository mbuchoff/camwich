package com.mbuchoff.camwich

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.media3.exoplayer.ExoPlayer

internal fun replayPlayer(context: Context): ExoPlayer = ExoPlayer.Builder(context).build()
internal fun replayReceipt(source: String, clip: String, event: (String) -> Unit) = Unit
internal suspend fun awaitReplayIndex() = Unit

@Composable
internal fun instantFramePresentation(ref: ClipRef): Modifier = Modifier
