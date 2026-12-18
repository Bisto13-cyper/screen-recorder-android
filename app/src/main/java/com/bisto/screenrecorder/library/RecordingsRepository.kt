package com.bisto.screenrecorder.library

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size

data class RecordingItem(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val width: Int,
    val height: Int,
)

enum class LibrarySort(val label: String) {
    NEWEST("Newest first"),
    OLDEST("Oldest first"),
    LARGEST("Largest first"),
    LONGEST("Longest first"),
    NAME("Name A–Z"),
}

/**
 * Recordings live in the public Movies/ScreenRecorder collection via
 * MediaStore: visible to gallery apps, survive uninstall, no storage
 * permission needed on API 29+. Local only — nothing is uploaded anywhere.
 */
class RecordingsRepository(private val context: Context) {

    companion object {
        const val RELATIVE_PATH = "Movies/ScreenRecorder"
    }

    /** Insert a pending (invisible) item to record into. */
    fun createPendingRecording(displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
        )
    }

    /** Make a finished recording visible to other apps. */
    fun publishRecording(uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        context.contentResolver.update(uri, values, null, null)
    }

    fun listRecordings(): List<RecordingItem> {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
        )
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$RELATIVE_PATH%")
        val sort = "${MediaStore.Video.Media.DATE_ADDED} DESC"
        val items = mutableListOf<RecordingItem>()
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection, selection, args, sort
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
            val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                items += RecordingItem(
                    uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                    name = cursor.getString(nameCol) ?: "Recording",
                    durationMs = cursor.getLong(durCol),
                    sizeBytes = cursor.getLong(sizeCol),
                    dateAddedSec = cursor.getLong(dateCol),
                    width = cursor.getInt(widthCol),
                    height = cursor.getInt(heightCol),
                )
            }
        }
        return items
    }

    fun thumbnail(uri: Uri): Bitmap? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.contentResolver.loadThumbnail(uri, Size(384, 384), null)
        } else {
            null
        }
    } catch (_: Throwable) {
        null
    }

    /** Delete one of our own recordings (no extra consent needed for own media). */
    fun delete(uri: Uri): Boolean =
        try {
            context.contentResolver.delete(uri, null, null) > 0
        } catch (_: Throwable) {
            false
        }
}

fun List<RecordingItem>.sortedBy(sort: LibrarySort): List<RecordingItem> = when (sort) {
    LibrarySort.NEWEST -> sortedByDescending { it.dateAddedSec }
    LibrarySort.OLDEST -> sortedBy { it.dateAddedSec }
    LibrarySort.LARGEST -> sortedByDescending { it.sizeBytes }
    LibrarySort.LONGEST -> sortedByDescending { it.durationMs }
    LibrarySort.NAME -> sortedBy { it.name.lowercase() }
}

fun List<RecordingItem>.searched(query: String): List<RecordingItem> =
    if (query.isBlank()) this
    else filter { it.name.contains(query.trim(), ignoreCase = true) }
