package com.mbuchoff.camwich.camera

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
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

class ClipLibrary(private val context: Context, private val phoneName: String) {
    private val resolver = context.contentResolver
    private val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    val freeBytes: Long
        get() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    class RecordingTarget(val uri: Uri, val descriptor: ParcelFileDescriptor)

    fun begin(requestedAt: Long? = null): RecordingTarget = synchronized(activeRecordings) {
        recover()
        val time = requestedAt ?: System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(time))
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "camwich_$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, PATH)
            put(MediaStore.Video.Media.DATE_TAKEN, time)
            // The video scanner derives DATE_TAKEN from the file and leaves DESCRIPTION intact.
            requestedAt?.let { put(MediaStore.Video.Media.DESCRIPTION, "$RECORDING_TIME_PREFIX$it") }
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(collection, values)) { "Could not create the recording" }
        try {
            val descriptor = checkNotNull(resolver.openFileDescriptor(uri, "rw"))
            activeRecordings.add(uri)
            RecordingTarget(uri, descriptor)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    fun finish(target: RecordingTarget, save: Boolean, durationMs: Long): Clip? = synchronized(activeRecordings) {
        try {
            target.descriptor.close()
            if (!save) {
                resolver.delete(target.uri, null, null)
                return@synchronized null
            }
            val id = ContentUris.parseId(target.uri)
            val dates = resolver.query(target.uri, DATE_COLUMNS, null, null, null)?.use {
                if (!it.moveToFirst()) return@use null
                val added = it.getLong(0) * 1_000
                added to recordingTime(it.getLong(1), it.getString(2), added)
            }
            val (added, time) = checkNotNull(dates)
            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            check(resolver.update(target.uri, values, null, null) == 1) { "Could not publish the recording" }
            val bytes = runCatching { resolver.openAssetFileDescriptor(target.uri, "r")?.use { it.length } }.getOrNull() ?: 0
            Clip(clipId(added, id), time, durationMs, bytes, phoneName)
        } finally {
            activeRecordings.remove(target.uri)
        }
    }

    fun recover(): Unit = synchronized(activeRecordings) {
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            putString("android:query-arg-sql-selection", "$OWNED_PATH AND ${MediaStore.Video.Media.IS_PENDING} = 1")
            putStringArray("android:query-arg-sql-selection-args", arrayOf(PATH, context.packageName))
        }
        val unfinished = checkNotNull(resolver.query(collection, arrayOf(MediaStore.Video.Media._ID), query, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(ContentUris.withAppendedId(collection, cursor.getLong(0)))
            }
        }
        for (uri in unfinished) {
            if (uri in activeRecordings) continue
            check(resolver.delete(uri, null, null) == 1) { "Could not remove an unfinished recording" }
        }
    }

    fun page(before: String?, limit: Int): List<Clip> {
        require(limit in 1..201)
        val position = before?.let(::parseId)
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
        if (position != null) arguments.addAll(listOf((position.first / 1_000).toString(), (position.first / 1_000).toString(), position.second.toString()))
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
                    add(Clip(clipId(added, cursor.getLong(3)), time, cursor.getLong(4), cursor.getLong(5), phoneName))
                }
            }
        } ?: throw IOException("Clip catalog unavailable")
    }

    fun uri(id: String): Uri? {
        val (time, row) = parseId(id) ?: return null
        if (clipId(time, row) != id) return null
        val uri = ContentUris.withAppendedId(collection, row)
        return resolver.query(
            uri, arrayOf(MediaStore.Video.Media.DATE_ADDED),
            "$OWNED_PATH AND ${MediaStore.Video.Media.IS_PENDING} = 0",
            arrayOf(PATH, context.packageName), null
        )?.use { if (it.moveToFirst() && it.getLong(0) * 1_000 == time) uri else null }
    }

    fun open(id: String): AssetFileDescriptor? = uri(id)?.let { resolver.openAssetFileDescriptor(it, "r") }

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
        private val DATE_COLUMNS = arrayOf(
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DESCRIPTION
        )
        private val activeRecordings = mutableSetOf<Uri>()

        fun recordingTime(modifiedSeconds: Long, description: String?, added: Long): Long =
            description?.takeIf { it.startsWith(RECORDING_TIME_PREFIX) }
                ?.removePrefix(RECORDING_TIME_PREFIX)?.toLongOrNull()?.takeIf { it >= 0 }
                ?: modifiedSeconds.takeIf { it > 0 }?.times(1_000)
                ?: added

        fun clipId(time: Long, row: Long) = "$time-$row"

        fun parseId(id: String): Pair<Long, Long>? {
            val time = id.substringBefore('-').toLongOrNull() ?: return null
            val row = id.substringAfter('-', "").toLongOrNull() ?: return null
            return if (time >= 0 && row >= 0) time to row else null
        }
    }
}
