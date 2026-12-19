package com.bisto.screenrecorder.library

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import com.bisto.screenrecorder.core.BookmarkStore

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
        private const val PREFS_NAME = "library_prefs"
        private const val KEY_FAVORITES = "favorites"
    }

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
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
            val name = displayName(uri)
            val deleted = context.contentResolver.delete(uri, null, null) > 0
            if (deleted && name != null) {
                // Don't let a future recording with the same name inherit
                // this one's favorite flag or bookmarks.
                setFavorite(name, false)
                BookmarkStore.clear(context, name)
                com.bisto.screenrecorder.core.TapEventStore.clear(context, name)
            }
            deleted
        } catch (_: Throwable) {
            false
        }

    // ---- Favorites ----
    // Stored by recording *name*: stable enough across restarts and
    // MediaStore re-scans, unlike row ids. Renaming inside the app
    // migrates the flag (see rename); renaming elsewhere orphans it.

    /** Names of all favorited recordings. */
    fun favorites(): Set<String> = try {
        // Copy: the set returned by SharedPreferences must not be mutated.
        prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()
    } catch (_: Throwable) {
        emptySet()
    }

    fun isFavorite(name: String): Boolean = name in favorites()

    /** Flip the favorite flag for [name]; returns the new state. */
    fun toggleFavorite(name: String): Boolean {
        val nowFavorite = !isFavorite(name)
        setFavorite(name, nowFavorite)
        return nowFavorite
    }

    private fun setFavorite(name: String, favorite: Boolean) {
        try {
            val updated = favorites().toMutableSet()
            if (favorite) updated += name else updated -= name
            prefs.edit().putStringSet(KEY_FAVORITES, updated).apply()
        } catch (_: Throwable) {
            // Favorites are best-effort; never crash the library over them.
        }
    }

    /**
     * Rename a recording via MediaStore DISPLAY_NAME. A ".mp4" suffix is
     * added when missing and path separators are stripped. The favorite
     * flag and bookmarks follow the new name. Returns false on a blank
     * name or any MediaStore failure. Note MediaStore may de-duplicate a
     * colliding name by appending " (1)", in which case the stored name
     * differs slightly from [newName].
     */
    fun rename(uri: Uri, newName: String): Boolean {
        val cleaned = newName.trim().replace('/', '_').replace('\\', '_')
        if (cleaned.isBlank()) return false
        val displayName =
            if (cleaned.endsWith(".mp4", ignoreCase = true)) cleaned else "$cleaned.mp4"
        return try {
            val oldName = displayName(uri)
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            }
            val updated = context.contentResolver.update(uri, values, null, null) > 0
            if (updated && oldName != null && oldName != displayName) {
                if (isFavorite(oldName)) {
                    setFavorite(oldName, false)
                    setFavorite(displayName, true)
                }
                BookmarkStore.renameRecording(context, oldName, displayName)
                com.bisto.screenrecorder.core.SmartStore.renameRecording(context, oldName, displayName)
                com.bisto.screenrecorder.core.TapEventStore.renameRecording(context, oldName, displayName)
            }
            updated
        } catch (_: Throwable) {
            false
        }
    }

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: Throwable) {
        null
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
