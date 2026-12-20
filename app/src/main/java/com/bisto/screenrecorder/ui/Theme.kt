package com.bisto.screenrecorder.ui

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.bisto.screenrecorder.core.AppThemeMode
import com.bisto.screenrecorder.core.StrKey
import com.bisto.screenrecorder.core.Strings
import com.bisto.screenrecorder.core.UiPrefs

/**
 * Leklaro brand palette (deep navy / logo blue / cyan). Kept as constants
 * because the editor and semantic colors (record red, success, warning)
 * reference them directly; themed surfaces should use
 * `MaterialTheme.colorScheme` so Light/AMOLED/accent choices apply.
 */
object LeklaroColors {
    val Navy = Color(0xFF04101F)
    val Panel = Color(0xFF07182E)
    val Panel2 = Color(0xFF0B2340)
    val Border = Color(0xFF173A5E)
    val Blue = Color(0xFF1288C9)
    val DeepBlue = Color(0xFF0B5FA5)
    val Cyan = Color(0xFF22D3EE)
    val Text = Color(0xFFEAF6FF)
    val Muted = Color(0xFF9DBFDD)
    val RecordRed = Color(0xFFFB7185)
    val Success = Color(0xFF34D399)
    val Warning = Color(0xFFFBBF24)
}

/** Current UI preferences, provided by [LeklaroTheme]. */
val LocalUiPrefs = compositionLocalOf { UiPrefs() }

/** Spacing tokens scaled by the user's density choice (dp values). */
data class UiSpacing(val screen: Int, val section: Int, val card: Int, val item: Int)

val LocalUiSpacing = compositionLocalOf { UiSpacing(16, 16, 14, 8) }

fun spacingFor(prefs: UiPrefs): UiSpacing {
    val s = prefs.density.spacingScale
    fun scaled(base: Int) = (base * s).toInt().coerceAtLeast(4)
    return UiSpacing(scaled(16), scaled(16), scaled(14), scaled(8))
}

/** Localized core-UI string for the chosen language (see core/Strings.kt). */
@Composable
fun tr(key: StrKey): String = Strings.tr(LocalUiPrefs.current.language, key)

/**
 * Haptic tick honoring the user's toggle: `val haptic = rememberHaptic()`
 * then call `haptic()` inside click handlers.
 */
@Composable
fun rememberHaptic(): () -> Unit {
    val enabled = LocalUiPrefs.current.hapticsEnabled
    val feedback = LocalHapticFeedback.current
    return remember(enabled, feedback) {
        { if (enabled) feedback.performHapticFeedback(HapticFeedbackType.LongPress) }
    }
}

/**
 * Material3 scheme for [prefs]: Leklaro blue (default) / Dark / Light /
 * AMOLED, with the accent driving primary + containers.
 */
fun colorSchemeFor(prefs: UiPrefs): ColorScheme {
    val p = prefs.normalized()
    val accent = Color(p.accentArgb)
    val onAccent = Color(UiPrefs.onColorArgb(p.accentArgb))
    return when (p.theme) {
        AppThemeMode.LEKLARO -> darkColorScheme(
            primary = accent, onPrimary = onAccent,
            primaryContainer = lerp(LeklaroColors.DeepBlue, accent, 0.35f),
            onPrimaryContainer = LeklaroColors.Text,
            secondary = LeklaroColors.Blue, onSecondary = Color.White,
            background = LeklaroColors.Navy, onBackground = LeklaroColors.Text,
            surface = LeklaroColors.Panel, onSurface = LeklaroColors.Text,
            surfaceVariant = LeklaroColors.Panel2,
            onSurfaceVariant = LeklaroColors.Muted,
            outline = LeklaroColors.Border, error = LeklaroColors.RecordRed,
        )
        AppThemeMode.DARK -> darkColorScheme(
            primary = accent, onPrimary = onAccent,
            primaryContainer = lerp(Color(0xFF1F2937), accent, 0.35f),
            onPrimaryContainer = Color(0xFFF3F4F6),
            background = Color(0xFF111318), onBackground = Color(0xFFE5E7EB),
            surface = Color(0xFF1A1D24), onSurface = Color(0xFFE5E7EB),
            surfaceVariant = Color(0xFF262B36),
            onSurfaceVariant = Color(0xFF9CA3AF),
            outline = Color(0xFF374151), error = LeklaroColors.RecordRed,
        )
        AppThemeMode.AMOLED -> darkColorScheme(
            primary = accent, onPrimary = onAccent,
            primaryContainer = lerp(Color(0xFF0A0A0A), accent, 0.30f),
            onPrimaryContainer = Color(0xFFF5F5F5),
            background = Color.Black, onBackground = Color(0xFFF5F5F5),
            surface = Color(0xFF0A0A0A), onSurface = Color(0xFFF5F5F5),
            surfaceVariant = Color(0xFF161616),
            onSurfaceVariant = Color(0xFFA3A3A3),
            outline = Color(0xFF262626), error = LeklaroColors.RecordRed,
        )
        AppThemeMode.LIGHT -> lightColorScheme(
            primary = accent, onPrimary = onAccent,
            primaryContainer = lerp(Color(0xFFE0F2FE), accent, 0.25f),
            onPrimaryContainer = Color(0xFF082F49),
            secondary = LeklaroColors.DeepBlue, onSecondary = Color.White,
            background = Color(0xFFF4F8FC), onBackground = Color(0xFF0B2239),
            surface = Color.White, onSurface = Color(0xFF0B2239),
            surfaceVariant = Color(0xFFE3EEF7),
            onSurfaceVariant = Color(0xFF47617A),
            outline = Color(0xFFB9CFE2), error = Color(0xFFDC2645),
        )
    }
}

fun shapesFor(prefs: UiPrefs): Shapes {
    val r = prefs.normalized().cornerRadiusDp.dp
    return Shapes(
        extraSmall = RoundedCornerShape(r / 2),
        small = RoundedCornerShape(r * 0.75f),
        medium = RoundedCornerShape(r),
        large = RoundedCornerShape(r * 1.25f),
        extraLarge = RoundedCornerShape(r * 1.5f),
    )
}

/**
 * App theme. Font scale is deliberately untouched — Compose `sp` already
 * follows the system font-size setting, and density only scales spacing
 * tokens ([LocalUiSpacing]), never text. Arabic flips
 * [LocalLayoutDirection] to RTL for the whole tree.
 */
@Composable
fun LeklaroTheme(prefs: UiPrefs = UiPrefs(), content: @Composable () -> Unit) {
    val scheme = remember(prefs) { colorSchemeFor(prefs) }
    val shapes = remember(prefs.cornerRadiusDp) { shapesFor(prefs) }
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        window.statusBarColor = scheme.background.toArgb()
        window.navigationBarColor = scheme.background.toArgb()
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !prefs.theme.isDark
            isAppearanceLightNavigationBars = !prefs.theme.isDark
        }
    }
    CompositionLocalProvider(
        LocalUiPrefs provides prefs,
        LocalUiSpacing provides spacingFor(prefs),
        LocalLayoutDirection provides
            if (prefs.language.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
    ) {
        MaterialTheme(colorScheme = scheme, shapes = shapes, content = content)
    }
}

/** Shared empty state (library, search, favorites…). */
@Composable
fun EmptyState(glyph: String, title: String, body: String, modifier: Modifier = Modifier) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(24.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(glyph, fontSize = 40.sp, color = MaterialTheme.colorScheme.primary)
            Text(title, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        }
    }
}
