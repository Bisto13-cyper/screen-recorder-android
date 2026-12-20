package com.bisto.screenrecorder.core

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.bisto.screenrecorder.NativeCore
import kotlin.math.roundToInt

/** Where the soundtrack comes from. */
enum class AudioSource(val label: String, val description: String) {
    NONE("No audio", "Silent video. Nothing is captured from mic or apps."),
    MICROPHONE("Microphone", "Your voice / room sound via the microphone."),
    INTERNAL("Internal audio", "Sound from apps (games, media) via Android playback capture. Android asks for microphone permission for this too, but the mic itself is not recorded. Some apps block capture; those stay silent."),
    BOTH("Internal + microphone", "App sound mixed with your voice. Best for tutorials and gameplay commentary."),
}

/**
 * What the MediaProjection consent covers.
 *
 * [SINGLE_APP] uses Android 14+ (API 34) partial screen sharing: the system
 * dialog lets the user pick one app window instead of the whole display, so
 * notifications and other apps stay private. The user can still choose
 * "entire screen" in that dialog; the app cannot force (or reliably detect)
 * which one was picked. Below API 34 there is no single-app capture and the
 * setting falls back to [ENTIRE_SCREEN].
 */
enum class CaptureScope(val label: String, val description: String) {
    ENTIRE_SCREEN(
        "Entire screen",
        "Everything on the display is recorded, including notifications " +
            "and the floating controls.",
    ),
    SINGLE_APP(
        "Single app",
        "Android 14+ only. You pick one app in the system dialog; " +
            "notifications and other apps stay private.",
    ),
}

/** Capture resolution presets; NATIVE keeps the display size. Presets never
 *  upscale: 4K on a 1080p display records at the display size. */
enum class Resolution(val label: String, val longEdge: Int) {
    NATIVE("Native", 0),
    P2160("4K", 3840),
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
    val captureScope: CaptureScope = CaptureScope.ENTIRE_SCREEN,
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
    // ---- 1.5.0 bubble visibility (see core/BubbleVisibility.kt) ----
    /**
     * Floating-controls behaviour. [overlayEnabled] stays the master
     * switch: when it is off there is no bubble in any mode (drawing,
     * facecam, watermark and captions are independent of both).
     */
    val bubbleMode: BubbleMode = BubbleMode.AUTO_HIDE,
    /** Idle seconds before AUTO_HIDE shrinks / a woken bubble re-hides. */
    val bubbleIdleSeconds: Int = BubbleConfig.DEFAULT_IDLE_SECONDS,
    /** Edge the auto-hide dot hugs. */
    val bubbleEdge: BubbleEdge = BubbleEdge.RIGHT,
    /** Bubble size in dp (edge dot is ~half, clamped tappable). */
    val bubbleSizeDp: Int = BubbleConfig.DEFAULT_SIZE_DP,
    /** Bubble opacity 0.30–1.0. */
    val bubbleOpacity: Float = BubbleConfig.DEFAULT_OPACITY,
    /** Bubble background, opaque ARGB; opacity applied separately. */
    val bubbleColorArgb: Int = BubbleConfig.DEFAULT_COLOR_ARGB,
    /** Buttons shown in the expanded bubble (any subset, may be empty). */
    val bubbleButtons: Set<BubbleButton> = BubbleButton.entries.toSet(),
    /**
     * Opt-in: a firm shake wakes a dot/hidden bubble. Off by default so
     * existing shake-to-stop behaviour is unchanged; when both are on,
     * the first shake wakes and a later shake (bubble visible) stops.
     */
    val bubbleShakeWake: Boolean = false,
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
        val FPS_OPTIONS = listOf(24, 30, 60, 90, 120)

        /** API level that introduced single-app (partial) screen sharing. */
        const val SINGLE_APP_MIN_SDK = 34

        /** Pure check so the UI, consent flow and tests agree. */
        fun captureScopeSupported(scope: CaptureScope, sdkInt: Int): Boolean =
            scope == CaptureScope.ENTIRE_SCREEN || sdkInt >= SINGLE_APP_MIN_SDK

        /** The scope that will actually be used on [sdkInt]. */
        fun effectiveCaptureScope(scope: CaptureScope, sdkInt: Int): CaptureScope =
            if (captureScopeSupported(scope, sdkInt)) scope
            else CaptureScope.ENTIRE_SCREEN

        /**
         * Encoder fallback ladder for a failed/unsupported start, most
         * preferred first: requested -> same resolution at 60 fps ->
         * 1080p (fps capped at 60) -> 1080p30 -> 720p30 -> 480p30.
         * Rungs that are not strictly cheaper than the request are dropped,
         * so a 720p30 request yields just itself. Audio is untouched by
         * the ladder; only resolution/fps step down.
         */
        fun fallbackLadder(
            resolution: Resolution,
            fps: Int,
        ): List<Pair<Resolution, Int>> {
            fun cost(r: Resolution, f: Int): Long {
                // NATIVE is display-sized; treat it as up-to-4K for ordering.
                val edge = if (r.longEdge == 0) Resolution.P2160.longEdge else r.longEdge
                return edge.toLong() * f
            }
            val requested = resolution to fps
            val candidates = listOf(
                resolution to 60,
                Resolution.P1080 to minOf(fps, 60),
                Resolution.P1080 to 30,
                Resolution.P720 to 30,
                Resolution.P480 to 30,
            )
            return listOf(requested) + candidates
                .filter { cost(it.first, it.second) < cost(resolution, fps) }
                .distinct()
        }

        /**
         * Heat/storage warning for heavy capture settings, or null when the
         * settings are ordinary. [encodeWidth]/[encodeHeight] are the real
         * (display-capped) size, so "4K" on a 1080p phone does not warn
         * about pixels that will never be encoded.
         */
        fun highLoadWarning(
            resolution: Resolution,
            fps: Int,
            encodeWidth: Int,
            encodeHeight: Int,
        ): String? {
            val heavyPixels = maxOf(encodeWidth, encodeHeight) > 2560
            val heavyFps = fps >= 90
            if (!heavyPixels && !heavyFps) return null
            val what = when {
                heavyPixels && heavyFps -> "4K at $fps fps"
                heavyPixels -> "4K"
                else -> "$fps fps"
            }
            return "⚠ $what is heavy: expect noticeable heat and battery " +
                "drain, possible thermal throttling on long recordings, " +
                "and large files (see the per-minute estimate below). " +
                "If the encoder rejects it, recording steps down " +
                "automatically (1080p/60 → 720p/30) with the same audio."
        }
        val COUNTDOWN_OPTIONS = listOf(0, 3, 5, 10)
        val SAMPLE_RATE_OPTIONS = listOf(44_100, 48_000)
        val AUDIO_BITRATE_OPTIONS = listOf(64_000, 128_000, 192_000)
        val STOP_AFTER_OPTIONS = listOf(0, 5, 15, 30, 60)
        val START_DELAY_OPTIONS = listOf(0, 10, 30, 60)
        const val AUDIO_BITRATE = 128_000
        const val AUDIO_SAMPLE_RATE = 44_100

        /**
         * ~0.10–0.25 bits/pixel/frame depending on quality, clamped to
         * 400 kbit/s..100 Mbit/s (the cap was raised from 50 Mbit/s so
         * 4K30/60 is not starved). Above 60 fps temporal redundancy means
         * each extra frame needs fewer bits, so fps is discounted
         * (90 -> 78 effective, 120 -> 96) instead of scaling linearly.
         * Mirrors `recommended_bitrate` in the Rust core.
         */
        fun fallbackBitrate(width: Int, height: Int, fps: Int, quality: Quality): Int {
            if (width <= 0 || height <= 0 || fps <= 0) return 0
            val bpp = when (quality) {
                Quality.LOW -> 0.10
                Quality.BALANCED -> 0.16
                Quality.HIGH -> 0.25
            }
            val cappedFps = fps.coerceAtMost(120)
            val effectiveFps = if (cappedFps <= 60) cappedFps.toDouble()
            else 60.0 + (cappedFps - 60) * 0.6
            val bps = width.toDouble() * height * effectiveFps * bpp
            return bps.roundToInt().coerceIn(400_000, 100_000_000)
        }
    }
}

/** One encoder performance point: it can sustain [width]x[height] at [fps]. */
data class EncoderPerformancePoint(val width: Int, val height: Int, val fps: Int) {
    /**
     * Approximation of MediaCodec's PerformancePoint.covers(): the point
     * covers a request when neither the frame size nor the pixel rate
     * exceeds the point's. (The platform version works in macroblocks;
     * pixels are proportional, so the verdict matches except at exact
     * macroblock boundaries.)
     */
    fun covers(width: Int, height: Int, fps: Int): Boolean =
        width.toLong() * height <= this.width.toLong() * this.height &&
            width.toLong() * height * fps <=
            this.width.toLong() * this.height * this.fps
}

/** Verdict of [EncoderCapability.supports]; [reason] explains a "no". */
data class CapabilityVerdict(val supported: Boolean, val reason: String? = null)

/**
 * Pure snapshot of the device's H.264 encoder limits (filled in by
 * [EncoderCapabilityQuery], unit-tested without Android). A null capability
 * (query failed / unknown device) must never block recording: callers treat
 * "unknown" as supported and rely on the fallback ladder.
 */
data class EncoderCapability(
    val encoderName: String?,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFrameRate: Int,
    val performancePoints: List<EncoderPerformancePoint> = emptyList(),
) {
    fun supports(width: Int, height: Int, fps: Int): CapabilityVerdict {
        if (width <= 0 || height <= 0 || fps <= 0) {
            return CapabilityVerdict(false, "Invalid size ${width}x$height @ $fps fps")
        }
        // Encoders report landscape maxima; a portrait request swaps axes.
        val fitsSize = (width <= maxWidth && height <= maxHeight) ||
            (width <= maxHeight && height <= maxWidth)
        if (!fitsSize) {
            return CapabilityVerdict(
                false,
                "Encoder ${encoderName ?: ""} max size is ${maxWidth}x$maxHeight",
            )
        }
        if (fps > maxFrameRate) {
            return CapabilityVerdict(
                false, "Encoder max frame rate is $maxFrameRate fps")
        }
        // Empty points = device did not declare any; ranges above decide.
        if (performancePoints.isNotEmpty() &&
            performancePoints.none { it.covers(width, height, fps) }) {
            val best = performancePoints.maxByOrNull {
                it.width.toLong() * it.height * it.fps
            }
            return CapabilityVerdict(
                false,
                "Encoder can't sustain ${width}x$height @ $fps fps" +
                    (best?.let { " (best: ${it.width}x${it.height} @ ${it.fps} fps)" }
                        ?: ""),
            )
        }
        return CapabilityVerdict(true)
    }
}

/**
 * Reads the best (hardware-preferred) AVC encoder's limits via
 * [MediaCodecList]. Returns null on any failure — unknown capability must
 * not disable options or block recording. Cheap enough to call once per
 * screen/session; callers cache the result.
 */
object EncoderCapabilityQuery {
    fun queryAvc(): EncoderCapability? = try {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder }
            .filter { info ->
                info.supportedTypes.any {
                    it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                }
            }
        // Prefer a hardware encoder; software AVC (e.g. c2.android.avc)
        // advertises tiny limits and is not what MediaRecorder would pick
        // for screen capture on real hardware.
        val chosen = codecs.firstOrNull {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && it.isHardwareAccelerated
        } ?: codecs.firstOrNull()
        val video = chosen?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            ?.videoCapabilities
        if (chosen == null || video == null) {
            null
        } else {
            // PerformancePoint exposes no width/height/fps getters, only
            // covers(). So probe a grid of the sizes/rates we actually
            // offer and keep the grid points the encoder declares it can
            // sustain; EncoderCapability.supports() then interpolates.
            // This is an approximation for in-between display sizes — the
            // service's fallback ladder covers any miss.
            val points = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val declared = video.supportedPerformancePoints
                if (declared.isNullOrEmpty()) {
                    emptyList()
                } else {
                    val gridSizes = listOf(
                        3840 to 2160, 2560 to 1440, 1920 to 1080,
                        1280 to 720, 854 to 480,
                    )
                    gridSizes.flatMap { (w, h) ->
                        RecordingSettings.FPS_OPTIONS.map { fps ->
                            EncoderPerformancePoint(w, h, fps)
                        }
                    }.filter { grid ->
                        declared.any { point ->
                            point.covers(
                                android.media.MediaCodecInfo.VideoCapabilities
                                    .PerformancePoint(grid.width, grid.height, grid.fps))
                        }
                    }
                }
            } else {
                emptyList()
            }
            EncoderCapability(
                encoderName = chosen.name,
                maxWidth = video.supportedWidths.upper,
                maxHeight = video.supportedHeights.upper,
                maxFrameRate = video.supportedFrameRates.upper,
                performancePoints = points,
            )
        }
    } catch (_: Throwable) {
        null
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
            fps = prefs.getInt("fps", d.fps).coerceIn(1, 120),
            captureScope = enum("captureScope", CaptureScope.entries.toTypedArray(), d.captureScope),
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
            bubbleMode = enum("bubbleMode", BubbleMode.entries.toTypedArray(), d.bubbleMode),
            bubbleIdleSeconds = prefs.getInt("bubbleIdleSeconds", d.bubbleIdleSeconds)
                .coerceIn(BubbleConfig.MIN_IDLE_SECONDS, BubbleConfig.MAX_IDLE_SECONDS),
            bubbleEdge = enum("bubbleEdge", BubbleEdge.entries.toTypedArray(), d.bubbleEdge),
            bubbleSizeDp = prefs.getInt("bubbleSizeDp", d.bubbleSizeDp)
                .coerceIn(BubbleConfig.MIN_SIZE_DP, BubbleConfig.MAX_SIZE_DP),
            bubbleOpacity = prefs.getFloat("bubbleOpacity", d.bubbleOpacity)
                .let { if (it.isNaN()) d.bubbleOpacity else it }
                .coerceIn(BubbleConfig.MIN_OPACITY, BubbleConfig.MAX_OPACITY),
            bubbleColorArgb = prefs.getInt("bubbleColorArgb", d.bubbleColorArgb),
            // Missing key (pre-1.5.0 prefs) = all buttons; "" = none.
            bubbleButtons = BubbleConfig.parseButtons(
                if (prefs.contains("bubbleButtons")) prefs.getString("bubbleButtons", "")
                else null,
            ),
            bubbleShakeWake = prefs.getBoolean("bubbleShakeWake", d.bubbleShakeWake),
        )
    }

    fun save(s: RecordingSettings) {
        prefs.edit()
            .putString("mode", s.mode.name)
            .putString("audio", s.audioSource.name)
            .putString("resolution", s.resolution.name)
            .putInt("fps", s.fps)
            .putString("captureScope", s.captureScope.name)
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
            .putString("bubbleMode", s.bubbleMode.name)
            .putInt("bubbleIdleSeconds", s.bubbleIdleSeconds)
            .putString("bubbleEdge", s.bubbleEdge.name)
            .putInt("bubbleSizeDp", s.bubbleSizeDp)
            .putFloat("bubbleOpacity", s.bubbleOpacity)
            .putInt("bubbleColorArgb", s.bubbleColorArgb)
            .putString("bubbleButtons", BubbleConfig.encodeButtons(s.bubbleButtons))
            .putBoolean("bubbleShakeWake", s.bubbleShakeWake)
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
