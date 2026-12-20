package com.bisto.screenrecorder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bisto.screenrecorder.core.AppLanguage
import com.bisto.screenrecorder.core.AppThemeMode
import com.bisto.screenrecorder.core.BubbleButton
import com.bisto.screenrecorder.core.BubbleEdge
import com.bisto.screenrecorder.core.BubbleMode
import com.bisto.screenrecorder.core.StrKey
import com.bisto.screenrecorder.core.UiDensity
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.UiPrefs

/**
 * Recorder 1.5.0 customization sections, shown at the top of Settings:
 * appearance (theme/accent/custom hex/corner/density/haptics), language,
 * and floating-bubble look & behaviour with a live preview.
 * All state lives in [UiPrefs]; this file is pure UI.
 */

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppearanceSection(prefs: UiPrefs, onChange: (UiPrefs) -> Unit) {
    val haptic = rememberHaptic()
    SectionTitle(tr(StrKey.APPEARANCE))
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(tr(StrKey.THEME), fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (mode in AppThemeMode.entries) {
                    FilterChip(
                        selected = prefs.theme == mode,
                        onClick = { haptic(); onChange(prefs.copy(theme = mode)) },
                        label = { Text(mode.label) },
                    )
                }
            }

            Text(tr(StrKey.ACCENT), fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for ((name, argb) in UiPrefs.ACCENT_SWATCHES) {
                    val selected = prefs.accentArgb == argb
                    Box(
                        Modifier.size(40.dp).clip(CircleShape)
                            .background(Color(argb))
                            .border(
                                width = if (selected) 3.dp else 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.outline,
                                shape = CircleShape,
                            )
                            .clickable { haptic(); onChange(prefs.copy(accentArgb = argb)) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Text("✓", color = Color(UiPrefs.onColorArgb(argb)),
                                fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            CustomColorRow(
                label = tr(StrKey.CUSTOM_COLOR),
                currentArgb = prefs.accentArgb,
                applyLabel = tr(StrKey.APPLY),
            ) { argb -> onChange(prefs.copy(accentArgb = argb)) }

            Text(tr(StrKey.CORNER_RADIUS), fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (radius in UiPrefs.CORNER_OPTIONS) {
                    FilterChip(
                        selected = prefs.cornerRadiusDp == radius,
                        onClick = { onChange(prefs.copy(cornerRadiusDp = radius)) },
                        label = { Text("${radius}dp") },
                    )
                }
            }

            Text(tr(StrKey.DENSITY), fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (density in UiDensity.entries) {
                    FilterChip(
                        selected = prefs.density == density,
                        onClick = { onChange(prefs.copy(density = density)) },
                        label = { Text(density.label) },
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr(StrKey.HAPTICS), fontWeight = FontWeight.SemiBold)
                    Text(tr(StrKey.HAPTICS_DESC),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                Switch(
                    checked = prefs.hapticsEnabled,
                    onCheckedChange = { onChange(prefs.copy(hapticsEnabled = it)) },
                )
            }
            OutlinedButton(onClick = { onChange(prefs.copy(onboardingDone = false)) }) {
                Text(tr(StrKey.SHOW_ONBOARDING_AGAIN))
            }
        }
    }
}

@Composable
fun LanguageSection(prefs: UiPrefs, onChange: (UiPrefs) -> Unit) {
    SectionTitle(tr(StrKey.LANGUAGE))
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (language in AppLanguage.entries) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = prefs.language == language,
                        onClick = { onChange(prefs.copy(language = language)) },
                    )
                    Text(language.label, fontWeight = FontWeight.SemiBold)
                    if (language.isRtl) {
                        Text("  RTL", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp)
                    }
                }
            }
            Text(tr(StrKey.LANGUAGE_DESC),
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BubbleSection(settings: RecordingSettings, onChange: (RecordingSettings) -> Unit) {
    SectionTitle(tr(StrKey.BUBBLE))
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (mode in BubbleMode.entries) {
                Row(Modifier.fillMaxWidth()) {
                    RadioButton(
                        selected = settings.bubbleMode == mode,
                        onClick = { onChange(settings.copy(bubbleMode = mode)) },
                    )
                    Column(Modifier.padding(top = 10.dp)) {
                        Text(mode.label, fontWeight = FontWeight.SemiBold)
                        Text(mode.description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    }
                }
            }

            if (settings.bubbleMode != BubbleMode.ALWAYS) {
                // AUTO_HIDE shrinks to the dot and a woken HIDDEN bubble
                // re-hides, both after this idle timeout.
                Text("${tr(StrKey.BUBBLE_IDLE)} ${settings.bubbleIdleSeconds}s",
                    fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (seconds in UiPrefs.BUBBLE_IDLE_OPTIONS) {
                        FilterChip(
                            selected = settings.bubbleIdleSeconds == seconds,
                            onClick = { onChange(settings.copy(bubbleIdleSeconds = seconds)) },
                            label = { Text("${seconds}s") },
                        )
                    }
                }
            }

            Text("${tr(StrKey.BUBBLE_SIZE)}: ${settings.bubbleSizeDp}dp",
                fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (size in UiPrefs.BUBBLE_SIZE_OPTIONS) {
                    FilterChip(
                        selected = settings.bubbleSizeDp == size,
                        onClick = { onChange(settings.copy(bubbleSizeDp = size)) },
                        label = { Text("${size}dp") },
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${tr(StrKey.BUBBLE_OPACITY)}: ${(settings.bubbleOpacity * 100).toInt()}%",
                    Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            }
            Slider(
                value = settings.bubbleOpacity,
                onValueChange = { onChange(settings.copy(bubbleOpacity = it)) },
                valueRange = 0.3f..1.0f, steps = 13,
            )

            Text(tr(StrKey.BUBBLE_COLOR), fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for ((_, argb) in UiPrefs.ACCENT_SWATCHES) {
                    val selected = settings.bubbleColorArgb == argb
                    Box(
                        Modifier.size(36.dp).clip(CircleShape).background(Color(argb))
                            .border(
                                width = if (selected) 3.dp else 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.outline,
                                shape = CircleShape,
                            )
                            .clickable { onChange(settings.copy(bubbleColorArgb = argb)) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) Text("✓", color = Color(UiPrefs.onColorArgb(argb)),
                            fontWeight = FontWeight.Bold)
                    }
                }
            }
            CustomColorRow(
                label = tr(StrKey.CUSTOM_COLOR),
                currentArgb = settings.bubbleColorArgb,
                applyLabel = tr(StrKey.APPLY),
            ) { argb -> onChange(settings.copy(bubbleColorArgb = argb)) }

            Text(tr(StrKey.BUBBLE_EDGE), fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (edge in BubbleEdge.entries) {
                    FilterChip(
                        selected = settings.bubbleEdge == edge,
                        onClick = { onChange(settings.copy(bubbleEdge = edge)) },
                        label = { Text(edge.label) },
                    )
                }
            }

            Text(tr(StrKey.BUBBLE_BUTTONS), fontWeight = FontWeight.SemiBold)
            Text("At least one of Pause / Stop stays on, so the bubble " +
                "can always pause or end the recording.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            for (button in BubbleButton.entries) {
                // The last remaining Pause/Stop cannot be unchecked.
                val controlsOn = listOf(BubbleButton.PAUSE, BubbleButton.STOP)
                    .count { it in settings.bubbleButtons }
                val isLastControl = controlsOn <= 1 &&
                    button in settings.bubbleButtons &&
                    (button == BubbleButton.PAUSE ||
                        button == BubbleButton.STOP)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        enabled = !isLastControl,
                        checked = button in settings.bubbleButtons,
                        onCheckedChange = { checked ->
                            val next = if (checked) settings.bubbleButtons + button
                            else settings.bubbleButtons - button
                            onChange(settings.copy(bubbleButtons = next))
                        },
                    )
                    Text("${bubbleGlyph(button)}  ${button.label}")
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Shake to show controls", fontWeight = FontWeight.SemiBold)
                    Text("A firm shake brings back an auto-hidden or hidden bubble.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                Switch(
                    checked = settings.bubbleShakeWake,
                    onCheckedChange = { onChange(settings.copy(bubbleShakeWake = it)) },
                )
            }

            Text(tr(StrKey.BUBBLE_PREVIEW), fontWeight = FontWeight.SemiBold)
            BubblePreview(settings)
            Text(tr(StrKey.BUBBLE_NOTE),
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
    }
}

/** Live preview of the bubble at the chosen size/opacity/color/buttons. */
@Composable
private fun BubblePreview(settings: RecordingSettings) {
    val bubbleColor = Color(settings.bubbleColorArgb)
    val onBubble = Color(UiPrefs.onColorArgb(settings.bubbleColorArgb))
    Box(
        Modifier.fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(16.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = if (settings.bubbleEdge == BubbleEdge.LEFT)
                Arrangement.Start else Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (settings.bubbleMode == BubbleMode.HIDDEN) {
                Text("—", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Row(
                    Modifier.alpha(settings.bubbleOpacity)
                        .clip(CircleShape).background(bubbleColor)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier.size(settings.bubbleSizeDp.dp / 2).clip(CircleShape)
                            .background(LeklaroColors.RecordRed),
                        contentAlignment = Alignment.Center,
                    ) { Text("●", color = Color.White, fontSize = 12.sp) }
                    Text("00:42", color = onBubble, fontWeight = FontWeight.Bold)
                    for (button in BubbleButton.entries) {
                        if (button in settings.bubbleButtons) {
                            Text(bubbleGlyph(button), color = onBubble, fontSize = 15.sp)
                        }
                    }
                }
            }
        }
    }
}

private fun bubbleGlyph(button: BubbleButton): String = when (button) {
    BubbleButton.PAUSE -> "⏸"
    BubbleButton.STOP -> "■"
    BubbleButton.SCREENSHOT -> "📷"
    BubbleButton.DRAW -> "✎"
    BubbleButton.BOOKMARK -> "🔖"
    BubbleButton.FACECAM -> "🎥"
}

/** Hex input (`#RRGGBB`) with validation; invalid input never applies. */
@Composable
private fun CustomColorRow(
    label: String,
    currentArgb: Int,
    applyLabel: String,
    onApply: (Int) -> Unit,
) {
    var text by remember(currentArgb) { mutableStateOf(UiPrefs.formatHexColor(currentArgb)) }
    val parsed = UiPrefs.parseHexColor(text)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).clip(CircleShape)
                .background(Color(parsed ?: currentArgb))
                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
        )
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(label) },
            singleLine = true,
            isError = parsed == null,
            supportingText = if (parsed == null) {
                { Text("#RRGGBB") }
            } else null,
            modifier = Modifier.weight(1f),
        )
        Button(
            enabled = parsed != null,
            onClick = { parsed?.let(onApply) },
        ) { Text(applyLabel) }
    }
}
