package com.mbuchoff.camwich

import android.content.Context
import android.os.SystemClock
import java.io.File

internal class EventLog(context: Context) {
    private val file = context.getExternalFilesDir(null)?.resolve("camwich-events.log")

    @Synchronized
    fun write(event: String) {
        val target = file ?: return
        runCatching {
            if (target.length() > 256 * 1024) {
                val previous = File(target.parentFile, "camwich-events.previous.log")
                previous.delete()
                target.renameTo(previous)
            }
            target.appendText("${SystemClock.elapsedRealtime()} $event\n")
        }
    }
}
