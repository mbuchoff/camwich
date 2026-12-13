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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Clip(val id: String, val time: Long, val durationMs: Long, val bytes: Long, val phone: String) {
    fun json() = JSONObject().put("id", id).put("time", time).put("durMs", durationMs).put("bytes", bytes).put("phone", phone)

    companion object {
        fun decode(json: JSONObject) = Clip(
            json.getString("id"), json.getLong("time"), json.getLong("durMs"), json.getLong("bytes"), json.getString("phone")
        )
    }
}

class ClipLibrary(private val context: Context, private val phoneName: String) {
    private val resolver = context.contentResolver
    private val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val pending = context.getSharedPreferences("pending-clips", Context.MODE_PRIVATE)

    val freeBytes: Long
        get() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    class RecordingTarget(val uri: Uri, val descriptor: ParcelFileDescriptor)

    fun begin(time: Long = System.currentTimeMillis()): RecordingTarget {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(time))
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "camwich_$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, PATH)
            put(MediaStore.Video.Media.DATE_TAKEN, time)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(collection, values)) { "Could not create the recording" }
        try {
            check(pending.edit().putString(PENDING, uri.toString()).commit())
            val descriptor = checkNotNull(resolver.openFileDescriptor(uri, "rw"))
            return RecordingTarget(uri, descriptor)
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            pending.edit().remove(PENDING).commit()
            throw error
        }
    }

    fun finish(target: RecordingTarget, save: Boolean, durationMs: Long): Clip? {
        target.descriptor.close()
        if (!save) {
            resolver.delete(target.uri, null, null)
            pending.edit().remove(PENDING).commit()
            return null
        }
        val id = ContentUris.parseId(target.uri)
        val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        check(resolver.update(target.uri, values, null, null) == 1) { "Could not publish the recording" }
        pending.edit().remove(PENDING).commit()
        val bytes = resolver.openAssetFileDescriptor(target.uri, "r")?.use { it.length } ?: 0
        val created = resolver.query(target.uri, arrayOf(MediaStore.Video.Media.DATE_ADDED), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else null }
        val time = checkNotNull(created) * 1_000
        return Clip(clipId(time, id), time, durationMs, bytes, phoneName)
    }

    fun recover() {
        val uri = pending.getString(PENDING, null)?.let(Uri::parse) ?: return
        val state = resolver.query(
            uri, arrayOf(MediaStore.Video.Media.IS_PENDING),
            Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) }, null
        )?.use { if (it.moveToFirst()) it.getInt(0) else null }
        if (state == 1) resolver.delete(uri, null, null)
        pending.edit().remove(PENDING).commit()
    }

    fun page(before: String?, limit: Int): List<Clip> {
        require(limit in 1..201)
        val position = before?.let(::parseId)
        require(before == null || position != null)
        // The scanner may rewrite DATE_TAKEN from MP4 metadata after publication.
        val time = MediaStore.Video.Media.DATE_ADDED
        val id = MediaStore.Video.Media._ID
        val where = buildString {
            append("${MediaStore.Video.Media.RELATIVE_PATH} = ?")
            append(" AND ${MediaStore.Video.Media.IS_PENDING} = 0")
            if (position != null) append(" AND ($time < ? OR ($time = ? AND $id < ?))")
        }
        val arguments = mutableListOf(PATH)
        if (position != null) arguments.addAll(listOf((position.first / 1_000).toString(), (position.first / 1_000).toString(), position.second.toString()))
        val columns = arrayOf(id, time, MediaStore.Video.Media.DURATION, MediaStore.Video.Media.SIZE)
        val query = Bundle().apply {
            putString("android:query-arg-sql-selection", where)
            putStringArray("android:query-arg-sql-selection-args", arguments.toTypedArray())
            putString("android:query-arg-sql-sort-order", "$time DESC, $id DESC")
            putInt("android:query-arg-limit", limit)
        }
        return resolver.query(collection, columns, query, null)?.use { cursor ->
            buildList {
                while (size < limit && cursor.moveToNext()) {
                    val timestamp = cursor.getLong(1) * 1_000
                    add(Clip(clipId(timestamp, cursor.getLong(0)), timestamp, cursor.getLong(2), cursor.getLong(3), phoneName))
                }
            }
        }.orEmpty()
    }

    fun uri(id: String): Uri? {
        val (_, row) = parseId(id) ?: return null
        val uri = ContentUris.withAppendedId(collection, row)
        return resolver.query(
            uri, arrayOf(MediaStore.Video.Media._ID),
            "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.IS_PENDING} = 0",
            arrayOf(PATH), null
        )?.use { if (it.moveToFirst()) uri else null }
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
        private const val PENDING = "recording"

        fun clipId(time: Long, row: Long) = "$time-$row"

        fun parseId(id: String): Pair<Long, Long>? {
            val time = id.substringBefore('-').toLongOrNull() ?: return null
            val row = id.substringAfter('-', "").toLongOrNull() ?: return null
            return if (time >= 0 && row >= 0) time to row else null
        }
    }
}
