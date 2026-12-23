package com.mbuchoff.camwich.link

import android.content.Context
import android.os.SystemClock

internal fun directPlatform(context: Context, event: (String) -> Unit): DirectPlatform =
    DirectNetwork(context, event)

internal fun directNow(): Long = SystemClock.elapsedRealtime()
