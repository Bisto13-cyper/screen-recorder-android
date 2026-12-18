package com.bisto.screenrecorder.core

import android.content.Context
import android.content.SharedPreferences
import com.bisto.screenrecorder.NativeCore
import kotlin.math.roundToInt

/** Where the soundtrack comes from. */
enum class AudioSource(val label: String, val description: String) {
    NONE("No audio", "Silent video. Nothing is captured from mic or apps."),
    MICROPHONE("Microphone", "Your voice / room sound via the microphone."),
    INTERNAL("Internal audio", "Sound from apps (games, media) via Android playback capture. Android asks for microphone permission for this too, but the mic itself is not recorded. Some apps block capture; those stay silent."),
    BOTH("Internal + microphone", "App sound mixed with your voice. Best for tutorials and gameplay commentary."),
}

/** Capture resolution presets; NATIVE keeps the display size. */
enum class Resolution(val label: String, val longEdge: Int) {
    NATIVE("Native", 0),
    P1080("1080p", 1920),
    P720("720p", 1280),
    P480("480p", 854),
}

enum class Quality(val label: String, val nativeIndex: Int) {
    LOW("Low (small file)", 0),
    BALANCED("Balanced", 1),
    HIGH("High (crisp)", 2),
}

/** One-tap mode presets from the product plan. They only set defaults;
 *  every value stays individually adjustable afterwards. */
enum class ModePreset(
    val label: String,
    val description: String,
    val audio: AudioSource,
    val resolution: Resolution,
    val fps: Int,
    val quality: Quality,
    val countdownSec: Int,
) {
    GAMING(
        "Gaming", "60 fps, internal audio, high quality",
        AudioSource.INTERNAL, Resolution.P1080, 60, Quality.HIGH, 3,
    ),
    TUTORIAL(
        "Tutorial", "Your voice over the screen, crisp text",
        AudioSource.BOTH, Resolution.P1080, 30, Quality.HIGH, 3,
    ),
    PRESENTATION(
        "Presentation", "Readable slides, balanced size",
        AudioSource.MICROPHONE, Resolution.P1080, 30, Quality.BALANCED, 3,
    ),
    SILENT(
        "Silent", "No audio at all",
        AudioSource.NONE, Resolution.P720, 30, Quality.BALANCED, 0,
    ),
}

enum class WatermarkPosition(val label: String) {
    TOP_LEFT("Top left"), TOP_RIGHT("Top right"),
    BOTTOM_LEFT("Bottom left"), BOTTOM_RIGHT("Bottom right"),
}

data class RecordingSettings(
    val mode: ModePreset = ModePreset.TUTORIAL,
    val audioSource: AudioSource = ModePreset.TUTORIAL.audio,
    val resolution: Resolution = ModePreset.TUTORIAL.resolution,
    val fps: Int = ModePreset.TUTORIAL.fps,
    val quality: Quality = ModePreset.TUTORIAL.quality,
    val countdownSec: Int = ModePreset.TUTORIAL.countdownSec,
    val overlayEnabled: Boolean = true,
    val facecamEnabled: Boolean = false,
    val micGain: Float = 1.0f,
    val internalGain: Float = 1.0f,
    // ---- V3 pro workflow ----
    val touchIndicatorEnabled: Boolean = false,
    val watermarkEnabled: Boolean = false,
    val watermarkText: String = "Leklaro",
    val watermarkPosition: WatermarkPosition = WatermarkPosition.BOTTOM_RIGHT,
    val watermarkSizeSp: Float = 16f,
    val watermarkOpacity: Float = 0.85f,
    val noiseSuppression: Boolean = false,
    val echoCancellation: Boolean = false,
    val audioSampleRate: Int = 44_100,
    val audioBitrate: Int = 128_000,
    val audioChannels: Int = 2,
    /** Auto-stop after this many minutes; 0 = off. */
    val stopAfterMin: Int = 0,
    /** Delayed start: wait this long before the consent dialog; 0 = off. */
    val startDelaySec: Int = 0,
    val shakeToStop: Boolean = false,
    /** Storage policy (opt-in): delete recordings older than N days; 0=off. */
    val autoDeleteDays: Int = 0,
    /** Storage policy (opt-in): keep only newest N recordings; 0=off. */
    val keepLastN: Int = 0,
    /** Warn before recording when free space below this many MB; 0=off. */
    val freeWarnMb: Int = 500,
    // ---- V4 smart features ----
    /** Live captions/transcription while recording (mic/both only). */
    val captionsEnabled: Boolean = false,
    /** Show live caption text as overlay (burned into recording). */
    val captionOverlay: Boolean = true,
    /** BCP-47 tag, "" = device default. */
    val captionLanguage: String = "",
    /** Energy sampling + auto chapters/highlights after recording. */
    val smartAnalysis: Boolean = true,
) {
    fun applyPreset(preset: ModePreset): RecordingSettings = copy(
        mode = preset,
        audioSource = preset.audio,
        resolution = preset.resolution,
        fps = preset.fps,
        quality = preset.quality,
        countdownSec = preset.countdownSec,
    )

    /**
     * Concrete encode size for a display of [displayWidth]x[displayHeight]:
     * scales the long edge to the preset (never upscales), keeps aspect,
     * rounds to even dimensions (H.264 requirement).
     */
    fun encodeSize(displayWidth: Int, displayHeight: Int): Pair<Int, Int> {
        require(displayWidth > 0 && displayHeight > 0) { "display size must be positive" }
        val longEdge = maxOf(displayWidth, displayHeight)
        val target = if (resolution.longEdge == 0) longEdge
        else minOf(resolution.longEdge, longEdge)
        val scale = target.toDouble() / longEdge
        fun even(v: Double): Int = maxOf(2, (v / 2).roundToInt() * 2)
        return even(displayWidth * scale) to even(displayHeight * scale)
    }

    /** Video bitrate via the Rust core, with a Kotlin fallback. */
    fun videoBitrate(width: Int, height: Int): Int =
        NativeCore.recommendedBitrateSafe(width, height, fps, quality.nativeIndex)
            .takeIf { it > 0 } ?: fallbackBitrate(width, height, fps, quality)

    companion object {
        val FPS_OPTIONS = listOf(24, 30, 60)
        val COUNTDOWN_OPTIONS = listOf(0, 3, 5, 10)
        val SAMPLE_RATE_OPTIONS = listOf(44_100, 48_000)
        val AUDIO_BITRATE_OPTIONS = listOf(64_000, 128_000, 192_000)
        val STOP_AFTER_OPTIONS = listOf(0, 5, 15, 30, 60)
        val START_DELAY_OPTIONS = listOf(0, 10, 30, 60)
        const val AUDIO_BITRATE = 128_000
        const val AUDIO_SAMPLE_RATE = 44_100

        /** ~0.10–0.25 bits/pixel/frame depending on quality, clamped. */
        fun fallbackBitrate(width: Int, height: Int, fps: Int, quality: Quality): Int {
            if (width <= 0 || height <= 0 || fps <= 0) return 0
            val bpp = when (quality) {
                Quality.LOW -> 0.10
                Quality.BALANCED -> 0.16
                Quality.HIGH -> 0.25
            }
            val bps = width.toDouble() * height * fps * bpp
            return bps.roundToInt().coerceIn(400_000, 50_000_000)
        }
    }
}

/** SharedPreferences persistence for [RecordingSettings]. */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("recorder_settings", Context.MODE_PRIVATE)

    fun load(): RecordingSettings {
        val d = RecordingSettings()
        fun <T : Enum<T>> enum(key: String, values: Array<T>, fallback: T): T =
            values.firstOrNull { it.name == prefs.getString(key, null) } ?: fallback
        return RecordingSettings(
            mode = enum("mode", ModePreset.entries.toTypedArray(), d.mode),
            audioSource = enum("audio", AudioSource.entries.toTypedArray(), d.audioSource),
            resolution = enum("resolution", Resolution.entries.toTypedArray(), d.resolution),
            fps = prefs.getInt("fps", d.fps),
            quality = enum("quality", Quality.entries.toTypedArray(), d.quality),
            countdownSec = prefs.getInt("countdown", d.countdownSec),
            overlayEnabled = prefs.getBoolean("overlay", d.overlayEnabled),
            facecamEnabled = prefs.getBoolean("facecam", d.facecamEnabled),
            micGain = prefs.getFloat("micGain", d.micGain),
            internalGain = prefs.getFloat("internalGain", d.internalGain),
            touchIndicatorEnabled = prefs.getBoolean("touchIndicator", d.touchIndicatorEnabled),
            watermarkEnabled = prefs.getBoolean("watermark", d.watermarkEnabled),
            watermarkText = prefs.getString("watermarkText", d.watermarkText) ?: d.watermarkText,
            watermarkPosition = enum("watermarkPos", WatermarkPosition.entries.toTypedArray(), d.watermarkPosition),
            watermarkSizeSp = prefs.getFloat("watermarkSize", d.watermarkSizeSp),
            watermarkOpacity = prefs.getFloat("watermarkOpacity", d.watermarkOpacity),
            noiseSuppression = prefs.getBoolean("noiseSuppression", d.noiseSuppression),
            echoCancellation = prefs.getBoolean("echoCancellation", d.echoCancellation),
            audioSampleRate = prefs.getInt("audioSampleRate", d.audioSampleRate),
            audioBitrate = prefs.getInt("audioBitrate", d.audioBitrate),
            audioChannels = prefs.getInt("audioChannels", d.audioChannels),
            stopAfterMin = prefs.getInt("stopAfterMin", d.stopAfterMin),
            startDelaySec = prefs.getInt("startDelaySec", d.startDelaySec),
            shakeToStop = prefs.getBoolean("shakeToStop", d.shakeToStop),
            autoDeleteDays = prefs.getInt("autoDeleteDays", d.autoDeleteDays),
            keepLastN = prefs.getInt("keepLastN", d.keepLastN),
            freeWarnMb = prefs.getInt("freeWarnMb", d.freeWarnMb),
            captionsEnabled = prefs.getBoolean("captions", d.captionsEnabled),
            captionOverlay = prefs.getBoolean("captionOverlay", d.captionOverlay),
            captionLanguage = prefs.getString("captionLanguage", d.captionLanguage) ?: d.captionLanguage,
            smartAnalysis = prefs.getBoolean("smartAnalysis", d.smartAnalysis),
        )
    }

    fun save(s: RecordingSettings) {
        prefs.edit()
            .putString("mode", s.mode.name)
            .putString("audio", s.audioSource.name)
            .putString("resolution", s.resolution.name)
            .putInt("fps", s.fps)
            .putString("quality", s.quality.name)
            .putInt("countdown", s.countdownSec)
            .putBoolean("overlay", s.overlayEnabled)
            .putBoolean("facecam", s.facecamEnabled)
            .putFloat("micGain", s.micGain)
            .putFloat("internalGain", s.internalGain)
            .putBoolean("touchIndicator", s.touchIndicatorEnabled)
            .putBoolean("watermark", s.watermarkEnabled)
            .putString("watermarkText", s.watermarkText)
            .putString("watermarkPos", s.watermarkPosition.name)
            .putFloat("watermarkSize", s.watermarkSizeSp)
            .putFloat("watermarkOpacity", s.watermarkOpacity)
            .putBoolean("noiseSuppression", s.noiseSuppression)
            .putBoolean("echoCancellation", s.echoCancellation)
            .putInt("audioSampleRate", s.audioSampleRate)
            .putInt("audioBitrate", s.audioBitrate)
            .putInt("audioChannels", s.audioChannels)
            .putInt("stopAfterMin", s.stopAfterMin)
            .putInt("startDelaySec", s.startDelaySec)
            .putBoolean("shakeToStop", s.shakeToStop)
            .putInt("autoDeleteDays", s.autoDeleteDays)
            .putInt("keepLastN", s.keepLastN)
            .putInt("freeWarnMb", s.freeWarnMb)
            .putBoolean("captions", s.captionsEnabled)
            .putBoolean("captionOverlay", s.captionOverlay)
            .putString("captionLanguage", s.captionLanguage)
            .putBoolean("smartAnalysis", s.smartAnalysis)
            .apply()
    }
}

/** Human formatting helpers (pure, unit-tested). */
object Format {
    fun duration(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    fun bytes(bytes: Long): String {
        if (bytes < 0) return "?"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var i = 0
        while (value >= 1024 && i < units.lastIndex) {
            value /= 1024
            i++
        }
        return if (i == 0) "$bytes B" else "%.1f %s".format(value, units[i])
    }

    fun bitrate(bps: Int): String = when {
        bps <= 0 -> "—"
        bps >= 1_000_000 -> "%.1f Mbps".format(bps / 1_000_000.0)
        else -> "${bps / 1000} kbps"
    }
}
