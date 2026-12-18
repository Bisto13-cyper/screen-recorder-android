package com.bisto.screenrecorder.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device diagnostics log (`filesDir/crash-log.txt`).
 *
 * The app has no INTERNET permission and uploads nothing; this file exists
 * so the user can open Settings → Diagnostics, read the last error, and
 * share the log manually when reporting a bug. Every handled recording
 * failure and every uncaught exception is appended with a timestamp,
 * device/Android version, app version and the settings in use.
 */
object CrashLog {
    private const val TAG = "CrashLog"
    private const val FILE_NAME = "crash-log.txt"
    private const val MAX_BYTES = 256 * 1024

    @Volatile private var appContext: Context? = null
    @Volatile private var handlerInstalled = false

    /** Call once from Application.onCreate. */
    @Synchronized
    fun init(context: Context) {
        appContext = context.applicationContext
        if (handlerInstalled) return
        handlerInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                append(
                    "UNCAUGHT on thread '${thread.name}'",
                    throwable,
                    contextInfo = null,
                )
            } catch (_: Throwable) {
                // Never mask the original crash.
            }
            // Chain to the platform handler so the process still dies
            // (and the system crash dialog / tombstone still happens).
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /** Record a handled failure (recording start/stop, pipeline, overlay…). */
    fun logError(where: String, throwable: Throwable?, contextInfo: String? = null) {
        Log.e(TAG, "$where: ${throwable?.message}", throwable)
        try {
            append(where, throwable, contextInfo)
        } catch (t: Throwable) {
            Log.w(TAG, "could not write crash log", t)
        }
    }

    fun logMessage(where: String, message: String, contextInfo: String? = null) {
        Log.w(TAG, "$where: $message")
        try {
            append("$where: $message", null, contextInfo)
        } catch (t: Throwable) {
            Log.w(TAG, "could not write crash log", t)
        }
    }

    @Synchronized
    private fun append(where: String, throwable: Throwable?, contextInfo: String?) {
        val context = appContext ?: return
        val file = File(context.filesDir, FILE_NAME)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val entry = buildString {
            appendLine("---- $stamp ----")
            appendLine("where: $where")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("app: ${appVersion(context)}")
            if (!contextInfo.isNullOrBlank()) appendLine("context: $contextInfo")
            if (throwable != null) {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                append(sw.toString())
            }
            appendLine()
        }
        try {
            // Keep the file bounded: if it grows past the cap, keep the tail.
            if (file.exists() && file.length() > MAX_BYTES) {
                val old = file.readText()
                file.writeText(old.takeLast(MAX_BYTES / 2))
            }
            file.appendText(entry)
        } catch (t: Throwable) {
            Log.w(TAG, "crash log write failed", t)
        }
    }

    private fun appVersion(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        "${info.versionName} ($code)"
    } catch (_: PackageManager.NameNotFoundException) {
        "unknown"
    } catch (_: Throwable) {
        "unknown"
    }

    /** Full log text, or null if nothing has been logged yet. */
    fun read(context: Context): String? = try {
        val file = File(context.filesDir, FILE_NAME)
        if (file.exists() && file.length() > 0) file.readText() else null
    } catch (_: Throwable) {
        null
    }

    /** Most recent entry only (for the Settings "last error" summary). */
    fun lastEntry(context: Context): String? {
        val text = read(context) ?: return null
        val marker = text.lastIndexOf("---- ")
        return if (marker >= 0) text.substring(marker).trim() else text.trim()
    }

    fun clear(context: Context) {
        try {
            File(context.filesDir, FILE_NAME).delete()
        } catch (_: Throwable) {
        }
    }
}
