package com.bisto.screenrecorder.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Leklaro brand palette (deep navy / logo blue / cyan). */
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

private val LeklaroScheme = darkColorScheme(
    primary = LeklaroColors.Cyan,
    onPrimary = LeklaroColors.Navy,
    primaryContainer = LeklaroColors.DeepBlue,
    onPrimaryContainer = LeklaroColors.Text,
    secondary = LeklaroColors.Blue,
    onSecondary = Color.White,
    background = LeklaroColors.Navy,
    onBackground = LeklaroColors.Text,
    surface = LeklaroColors.Panel,
    onSurface = LeklaroColors.Text,
    surfaceVariant = LeklaroColors.Panel2,
    onSurfaceVariant = LeklaroColors.Muted,
    outline = LeklaroColors.Border,
    error = LeklaroColors.RecordRed,
)

@Composable
fun LeklaroTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = LeklaroScheme, content = content)
}
