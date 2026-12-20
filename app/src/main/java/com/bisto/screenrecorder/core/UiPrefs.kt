package com.bisto.screenrecorder.core

import android.content.Context
import kotlin.math.pow

/**
 * Recorder 1.5.0 UI / customization preferences (appearance, language,
 * onboarding, haptics, floating-bubble look & behaviour).
 *
 * Bubble look & behaviour are NOT duplicated here: the bubble fields landed
 * in [RecordingSettings] (`bubbleMode`, `bubbleIdleSeconds`, `bubbleEdge`,
 * `bubbleSizeDp`, `bubbleOpacity`, `bubbleColorArgb`, `bubbleButtons`,
 * `bubbleShakeWake`; enums in core/BubbleVisibility.kt) and the bubble
 * customization UI edits those directly.
 *
 * Everything except [UiPrefsStore] is pure Kotlin so it is unit-testable
 * without Android (see UiPrefsTest).
 */

enum class AppThemeMode(val label: String, val isDark: Boolean) {
    /** Default: Leklaro deep-navy / logo-blue brand theme. */
    LEKLARO("Leklaro blue", isDark = true),
    DARK("Dark", isDark = true),
    LIGHT("Light", isDark = false),
    /** Pure-black background for OLED panels. */
    AMOLED("AMOLED black", isDark = true),
}

enum class UiDensity(val label: String, val spacingScale: Float) {
    COMPACT("Compact", 0.75f),
    COMFORTABLE("Comfortable", 1.0f),
    SPACIOUS("Spacious", 1.3f),
}

enum class AppLanguage(val label: String, val code: String, val isRtl: Boolean) {
    ENGLISH("English", "en", isRtl = false),
    ARABIC("العربية", "ar", isRtl = true),
    GERMAN("Deutsch", "de", isRtl = false),
}


data class UiPrefs(
    val theme: AppThemeMode = AppThemeMode.LEKLARO,
    /** Accent (primary) color as ARGB. Default = Leklaro cyan. */
    val accentArgb: Int = DEFAULT_ACCENT_ARGB,
    /** Card / control corner radius in dp. */
    val cornerRadiusDp: Int = 16,
    val density: UiDensity = UiDensity.COMFORTABLE,
    val hapticsEnabled: Boolean = true,
    val language: AppLanguage = AppLanguage.ENGLISH,
    val onboardingDone: Boolean = false,
) {
    /** Clamp every value into its supported range (bad prefs never crash UI). */
    fun normalized(): UiPrefs = copy(
        accentArgb = accentArgb or OPAQUE_ALPHA,
        cornerRadiusDp = cornerRadiusDp.coerceIn(0, 32),
    )

    companion object {
        const val DEFAULT_ACCENT_ARGB: Int = 0xFF22D3EE.toInt() // Leklaro cyan
        private const val OPAQUE_ALPHA: Int = 0xFF000000.toInt()

        val CORNER_OPTIONS = listOf(0, 8, 16, 24, 32)
        val BUBBLE_IDLE_OPTIONS = listOf(2, 3, 5, 10, 15, 30)
        val BUBBLE_SIZE_OPTIONS = listOf(44, 52, 56, 64, 72)

        /** Accent swatches: display name to ARGB. First = brand default. */
        val ACCENT_SWATCHES: List<Pair<String, Int>> = listOf(
            "Leklaro cyan" to 0xFF22D3EE.toInt(),
            "Leklaro blue" to 0xFF1288C9.toInt(),
            "Violet" to 0xFF8B5CF6.toInt(),
            "Magenta" to 0xFFEC4899.toInt(),
            "Record red" to 0xFFFB7185.toInt(),
            "Orange" to 0xFFF97316.toInt(),
            "Amber" to 0xFFFBBF24.toInt(),
            "Green" to 0xFF34D399.toInt(),
            "Teal" to 0xFF2DD4BF.toInt(),
            "Slate" to 0xFF94A3B8.toInt(),
        )

        /**
         * Parse a user-typed hex color: `#RGB`, `#RRGGBB` or `#AARRGGBB`
         * (the `#` is optional). Returns opaque ARGB, or null if invalid.
         * Alpha from an 8-digit value is kept only if fully opaque-ish
         * input is expected for accents, so alpha is forced opaque.
         */
        fun parseHexColor(input: String): Int? {
            val hex = input.trim().removePrefix("#").trim()
            if (hex.isEmpty() || hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                return null
            }
            val rgb: Long = when (hex.length) {
                3 -> {
                    val r = hex[0].digitToInt(16)
                    val g = hex[1].digitToInt(16)
                    val b = hex[2].digitToInt(16)
                    ((r * 17).toLong() shl 16) or ((g * 17).toLong() shl 8) or (b * 17).toLong()
                }
                6 -> hex.toLongOrNull(16) ?: return null
                8 -> (hex.toLongOrNull(16) ?: return null) and 0xFFFFFFL
                else -> return null
            }
            return (OPAQUE_ALPHA.toLong() or rgb).toInt()
        }

        /** `#RRGGBB` display form of an ARGB color. */
        fun formatHexColor(argb: Int): String = "#%06X".format(argb and 0xFFFFFF)

        /** Relative luminance (WCAG) of an ARGB color, 0..1. */
        fun luminance(argb: Int): Double {
            fun channel(shift: Int): Double {
                val c = ((argb shr shift) and 0xFF) / 255.0
                return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
        }

        /** Readable foreground (black/white ARGB) to put on top of [argb]. */
        fun onColorArgb(argb: Int): Int =
            if (luminance(argb) > 0.35) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()

    }
}

/** SharedPreferences persistence for [UiPrefs] (`ui_prefs` file). */
class UiPrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE)

    fun load(): UiPrefs {
        val d = UiPrefs()
        fun <T : Enum<T>> enum(key: String, values: Array<T>, fallback: T): T =
            values.firstOrNull { it.name == prefs.getString(key, null) } ?: fallback
        return UiPrefs(
            theme = enum("theme", AppThemeMode.entries.toTypedArray(), d.theme),
            accentArgb = prefs.getInt("accentArgb", d.accentArgb),
            cornerRadiusDp = prefs.getInt("cornerRadiusDp", d.cornerRadiusDp),
            density = enum("density", UiDensity.entries.toTypedArray(), d.density),
            hapticsEnabled = prefs.getBoolean("haptics", d.hapticsEnabled),
            language = enum("language", AppLanguage.entries.toTypedArray(), d.language),
            onboardingDone = prefs.getBoolean("onboardingDone", d.onboardingDone),
        ).normalized()
    }

    fun save(p: UiPrefs) {
        val n = p.normalized()
        prefs.edit()
            .putString("theme", n.theme.name)
            .putInt("accentArgb", n.accentArgb)
            .putInt("cornerRadiusDp", n.cornerRadiusDp)
            .putString("density", n.density.name)
            .putBoolean("haptics", n.hapticsEnabled)
            .putString("language", n.language.name)
            .putBoolean("onboardingDone", n.onboardingDone)
            .apply()
    }
}
