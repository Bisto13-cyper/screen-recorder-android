package com.bisto.screenrecorder

import android.util.Log
import kotlin.math.sqrt

/**
 * JNI bridge to the Rust `recorder-core` crate (rust/recorder-core).
 *
 * Every function has a pure-Kotlin fallback: if librecorder_core.so is
 * missing (e.g. someone built the APK without running scripts/build-rust.sh)
 * the app still records, just without the native fast path.
 */
object NativeCore {
    private const val TAG = "NativeCore"

    val isNativeLoaded: Boolean = try {
        System.loadLibrary("recorder_core")
        true
    } catch (t: Throwable) {
        // Logging must never break class init (e.g. plain-JVM unit tests
        // where android.util.Log is a stub).
        try {
            Log.w(TAG, "librecorder_core.so not loaded, using Kotlin fallback", t)
        } catch (_: Throwable) {
        }
        false
    }

    // The Rust side exports Java_..._NativeCore_mixPcm etc. (JNI binds by
    // name), so the private external funs at the bottom carry those exact
    // names; the public *Safe wrappers add the Kotlin fallback.

    /** Mix two PCM16 streams with gains; soft-clipped, length = max of inputs. */
    fun mixPcmSafe(a: ShortArray, b: ShortArray, gainA: Float, gainB: Float): ShortArray {
        if (isNativeLoaded) {
            try {
                mixPcm(a, b, gainA, gainB)?.let { return it }
            } catch (t: Throwable) {
                Log.w(TAG, "native mixPcm failed, falling back", t)
            }
        }
        return mixPcmFallback(a, b, gainA, gainB)
    }

    /** RMS level, 0.0..1.0. */
    fun levelRmsSafe(samples: ShortArray): Float {
        if (isNativeLoaded) {
            try {
                return levelRms(samples)
            } catch (t: Throwable) {
                Log.w(TAG, "native levelRms failed, falling back", t)
            }
        }
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) {
            val v = s / 32768.0
            sum += v * v
        }
        return sqrt(sum / samples.size).toFloat().coerceIn(0f, 1f)
    }

    /** Peak level, 0.0..1.0. */
    fun levelPeakSafe(samples: ShortArray): Float {
        if (isNativeLoaded) {
            try {
                return levelPeak(samples)
            } catch (t: Throwable) {
                Log.w(TAG, "native levelPeak failed, falling back", t)
            }
        }
        var peak = 0
        for (s in samples) {
            val v = kotlin.math.abs(s.toInt())
            if (v > peak) peak = v
        }
        return (peak / 32768f).coerceIn(0f, 1f)
    }

    /** Estimated file size in bytes for a duration and video/audio bitrates. */
    fun estimateBytesSafe(durationSec: Double, videoBps: Long, audioBps: Long): Long {
        if (isNativeLoaded) {
            try {
                return estimateBytes(durationSec, videoBps, audioBps)
            } catch (t: Throwable) {
                Log.w(TAG, "native estimateBytes failed, falling back", t)
            }
        }
        if (durationSec <= 0) return 0
        return ((videoBps + audioBps) * durationSec / 8).toLong()
    }

    /**
     * Recommended video bitrate (bps); quality 0=low, 1=medium, 2=high.
     * 0 if invalid. Scales to 4K/120 fps (capped at 100 Mbit/s, fps
     * discounted above 60); see RecordingSettings.fallbackBitrate.
     */
    fun recommendedBitrateSafe(width: Int, height: Int, fps: Int, quality: Int): Int {
        if (isNativeLoaded) {
            try {
                return recommendedBitrate(width, height, fps, quality)
            } catch (t: Throwable) {
                Log.w(TAG, "native recommendedBitrate failed, falling back", t)
            }
        }
        return 0 // caller uses RecordingSettings.fallbackBitrate
    }

    /** Make a name safe as a single file name; never empty ("recording" fallback). */
    fun sanitizeFilenameSafe(name: String): String {
        if (isNativeLoaded) {
            try {
                sanitizeFilename(name)?.let { if (it.isNotEmpty()) return it }
            } catch (t: Throwable) {
                Log.w(TAG, "native sanitizeFilename failed, falling back", t)
            }
        }
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .trim().trim('.')
        return cleaned.ifEmpty { "recording" }
    }

    internal fun mixPcmFallback(a: ShortArray, b: ShortArray, gainA: Float, gainB: Float): ShortArray {
        val n = maxOf(a.size, b.size)
        val out = ShortArray(n)
        for (i in 0 until n) {
            val va = if (i < a.size) a[i] * gainA else 0f
            val vb = if (i < b.size) b[i] * gainB else 0f
            // Soft clip (tanh-like) so loud mixes saturate instead of wrapping.
            val mixed = (va + vb) / 32768f
            val clipped = mixed / (1f + kotlin.math.abs(mixed))
            out[i] = (clipped * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    // --- exact JNI names expected by the Rust crate ---
    private external fun mixPcm(a: ShortArray, b: ShortArray, gainA: Float, gainB: Float): ShortArray?

    private external fun levelRms(samples: ShortArray): Float

    private external fun levelPeak(samples: ShortArray): Float

    private external fun estimateBytes(durationSec: Double, videoBps: Long, audioBps: Long): Long

    private external fun recommendedBitrate(width: Int, height: Int, fps: Int, quality: Int): Int

    private external fun sanitizeFilename(name: String): String?
}
