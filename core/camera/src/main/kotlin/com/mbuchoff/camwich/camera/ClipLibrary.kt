package com.mbuchoff.camwich.camera

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.StaleDataException
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.util.Size
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

data class Clip(val id: String, val time: Long, val durationMs: Long, val bytes: Long, val phone: String) {
    val saveOrder = ClipSaveOrder.parse(id) ?: ClipSaveOrder(time, 0)

    fun json() = JSONObject().put("id", id)
        .put("time", Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        .put("durMs", durationMs).put("bytes", bytes).put("phone", phone)

    companion object {
        fun decode(json: JSONObject) = Clip(
            json.getString("id"), clipTime(json.get("time")), json.getLong("durMs"), json.getLong("bytes"), json.getString("phone")
        )

        private fun clipTime(value: Any): Long = when (value) {
            is Number -> value.toLong()
            is String -> OffsetDateTime.parse(value).toInstant().toEpochMilli()
            else -> error("Invalid clip time")
        }
    }
}

// MediaStore insertion time and its row break ties independently of the displayed REC time.
// The same key is available for pagination even if the boundary row has been deleted.
data class ClipSaveOrder(val insertedAt: Long, val row: Long) {
    override fun toString() = "$insertedAt-$row"

    companion object {
        fun parse(id: String): ClipSaveOrder? {
            val time = id.substringBefore('-').toLongOrNull() ?: return null
            val row = id.substringAfter('-', "").toLongOrNull() ?: return null
            val key = ClipSaveOrder(time, row)
            return key.takeIf { time >= 0 && row >= 0 && it.toString() == id }
        }
    }
}

class ClipLibrary(
    private val context: Context,
    private val phoneName: String,
    private val log: (String) -> Unit = {}
) {
    private val resolver = context.contentResolver
    private val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val completedClips = context.getSharedPreferences("completed-clips", Context.MODE_PRIVATE)

    val freeBytes: Long
        get() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    class RecordingTarget(val uri: Uri, val descriptor: ParcelFileDescriptor, internal val description: String?)
    data class PublishedRecording(val uri: Uri, val clip: Clip?)

    fun begin(requestedAt: Long? = null): RecordingTarget = synchronized(activeRecordings) {
        recover()
        val time = requestedAt ?: System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(time))
        val description = requestedAt?.let { "$RECORDING_TIME_PREFIX$it" }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "camwich_$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, PATH)
            put(MediaStore.Video.Media.DATE_TAKEN, time)
            // The video scanner derives DATE_TAKEN from the file and leaves DESCRIPTION intact.
            description?.let { put(MediaStore.Video.Media.DESCRIPTION, it) }
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(collection, values)) { "Could not create the recording" }
        try {
            val descriptor = checkNotNull(resolver.openFileDescriptor(uri, "rw"))
            activeRecordings.add(uri)
            RecordingTarget(uri, descriptor, description)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    fun finish(target: RecordingTarget, save: Boolean, durationMs: Long): PublishedRecording? = synchronized(activeRecordings) {
        try {
            target.descriptor.close()
            if (!save) {
                resolver.delete(target.uri, null, null)
                return@synchronized null
            }
            // Persist finalization before touching the provider again. Recovery can then
            // publish this file after a process restart.
            val marked = storageStep("completion marker") {
                CameraOptions.markClipComplete { completedClips.edit().putBoolean(target.uri.toString(), true).commit() }
            }
            if (marked != true) {
                log("recording completion marker unavailable")
                storageStep("provider completion marker") {
                    val description = target.description.orEmpty() + FINALIZED_MARKER
                    val values = ContentValues().apply { put(MediaStore.Video.Media.DESCRIPTION, description) }
                    if (resolver.update(target.uri, values, null, null) != 1) throw IOException("Marker update failed")
                }
            }
            publish(target.uri)
            PublishedRecording(target.uri, describePublished(target.uri, durationMs))
        } finally {
            activeRecordings.remove(target.uri)
        }
    }

    internal fun describePublished(uri: Uri, durationMs: Long): Clip? {
        val dates = runCatching {
            CameraOptions.queryPublishedClip(uri) {
                resolver.query(uri, DATE_COLUMNS, "$OWNED_PATH AND ${MediaStore.Video.Media.IS_PENDING} = 0",
                    arrayOf(PATH, context.packageName), null)?.use {
                    if (!it.moveToFirst()) return@use null
                    val added = it.getLong(0) * 1_000
                    added to recordingTime(it.getLong(1), it.getString(2), added)
                }
            }
        }.getOrNull() ?: return null
        val (added, time) = dates
        val bytes = runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: 0
        return Clip(ClipSaveOrder(added, ContentUris.parseId(uri)).toString(), time, durationMs, bytes, phoneName)
    }

    private fun publish(uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        val updated = try {
            CameraOptions.publishClip(uri) { resolver.update(uri, values, null, null) }
        } catch (error: IllegalStateException) {
            // MediaProvider can report a failed file move as IllegalStateException during publication.
            throw IOException("Could not publish the recording", error)
        }
        if (updated != 1) {
            throw IOException("Could not publish the recording")
        }
        completedClips.edit().remove(uri.toString()).apply()
    }

    fun recover(): Unit = synchronized(activeRecordings) {
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            putString("android:query-arg-sql-selection", "$OWNED_PATH AND ${MediaStore.Video.Media.IS_PENDING} = 1")
            putStringArray("android:query-arg-sql-selection-args", arrayOf(PATH, context.packageName))
        }
        val columns = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DESCRIPTION)
        val pending = storageStep<Map<Uri, Boolean>>("pending recordings query") {
            val result = resolver.query(collection, columns, query, null) ?: throw IOException("Pending query unavailable")
            result.use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        put(ContentUris.withAppendedId(collection, cursor.getLong(0)),
                            cursor.getString(1)?.endsWith(FINALIZED_MARKER) == true)
                    }
                }
            }
        } ?: return@synchronized
        val orphaned = completedClips.all.keys - pending.keys.map(Uri::toString).toSet()
        if (orphaned.isNotEmpty()) {
            val edit = completedClips.edit()
            orphaned.forEach(edit::remove)
            edit.apply()
        }
        for ((uri, finalized) in pending) {
            if (uri in activeRecordings) continue
            storageStep("pending recording recovery") {
                if (finalized || completedClips.contains(uri.toString())) {
                    publish(uri)
                } else if (CameraOptions.deletePendingClip(uri) { resolver.delete(uri, null, null) } != 1) {
                    throw IOException("Could not remove an unfinished recording")
                }
            }
        }
    }

    private fun <T> storageStep(operation: String, action: () -> T): T? = try {
        action()
    } catch (error: Exception) {
        if (error !is IOException && error !is SecurityException && error !is SQLiteException &&
            error !is StaleDataException && error !is IllegalArgumentException
        ) throw error
        log("$operation unavailable (${(error.cause ?: error).javaClass.simpleName})")
        null
    }

    fun page(before: String?, limit: Int): List<Clip> {
        require(limit in 1..201)
        val position = before?.let(ClipSaveOrder::parse)
        require(before == null || position != null)
        // Keep the cursor independent of the displayed recording time, even after its row is deleted.
        val time = MediaStore.Video.Media.DATE_ADDED
        val id = MediaStore.Video.Media._ID
        val where = buildString {
            append(OWNED_PATH)
            append(" AND ${MediaStore.Video.Media.IS_PENDING} = 0")
            if (position != null) append(" AND ($time < ? OR ($time = ? AND $id < ?))")
        }
        val arguments = mutableListOf(PATH, context.packageName)
        if (position != null) {
            val added = (position.insertedAt / 1_000).toString()
            arguments.addAll(listOf(added, added, position.row.toString()))
        }
        val columns = DATE_COLUMNS + arrayOf(id, MediaStore.Video.Media.DURATION, MediaStore.Video.Media.SIZE)
        val query = Bundle().apply {
            putString("android:query-arg-sql-selection", where)
            putStringArray("android:query-arg-sql-selection-args", arguments.toTypedArray())
            putString("android:query-arg-sql-sort-order", "$time DESC, $id DESC")
            putInt("android:query-arg-limit", limit)
        }
        return resolver.query(collection, columns, query, null)?.use { cursor ->
            buildList {
                while (size < limit && cursor.moveToNext()) {
                    val added = cursor.getLong(0) * 1_000
                    val time = recordingTime(cursor.getLong(1), cursor.getString(2), added)
                    val clipId = ClipSaveOrder(added, cursor.getLong(3)).toString()
                    add(Clip(clipId, time, cursor.getLong(4), cursor.getLong(5), phoneName))
                }
            }
        } ?: throw IOException("Clip catalog unavailable")
    }

    fun uri(id: String): Uri? {
        val (time, row) = ClipSaveOrder.parse(id) ?: return null
        val uri = ContentUris.withAppendedId(collection, row)
        return CameraOptions.queryClipItem {
            val cursor = resolver.query(
                uri, arrayOf(MediaStore.Video.Media.DATE_ADDED),
                "$OWNED_PATH AND ${MediaStore.Video.Media.IS_PENDING} = 0",
                arrayOf(PATH, context.packageName), null
            ) ?: throw IOException("Clip lookup unavailable")
            cursor.use { if (it.moveToFirst() && it.getLong(0) * 1_000 == time) uri else null }
        }
    }

    fun open(id: String): AssetFileDescriptor? = uri(id)?.let {
        resolver.openAssetFileDescriptor(it, "r") ?: throw IOException("Clip file unavailable")
    }

    fun thumbnail(id: String): ByteArray? {
        val uri = uri(id) ?: return null
        val image = resolver.loadThumbnail(uri, Size(240, 240), null)
        return ByteArrayOutputStream().use { bytes ->
            try {
                image.compress(Bitmap.CompressFormat.JPEG, 70, bytes)
                bytes.toByteArray()
            } finally {
                image.recycle()
            }
        }
    }

    private companion object {
        private const val PATH = "Movies/Camwich/"
        private const val OWNED_PATH = "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ?"
        private const val RECORDING_TIME_PREFIX = "camwich:rec-time:"
        private const val FINALIZED_MARKER = "\ncamwich:finalized"
        private val DATE_COLUMNS = arrayOf(
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DESCRIPTION
        )
        private val activeRecordings = mutableSetOf<Uri>()

        fun recordingTime(modifiedSeconds: Long, description: String?, added: Long): Long =
            description?.removeSuffix(FINALIZED_MARKER)?.takeIf { it.startsWith(RECORDING_TIME_PREFIX) }
                ?.removePrefix(RECORDING_TIME_PREFIX)?.toLongOrNull()?.takeIf { it >= 0 }
                ?: modifiedSeconds.takeIf { it > 0 }?.times(1_000)
                ?: added

    }
}
