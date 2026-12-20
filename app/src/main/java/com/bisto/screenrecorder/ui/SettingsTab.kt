package com.bisto.screenrecorder.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.bisto.screenrecorder.NativeCore
import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.CrashLog
import com.bisto.screenrecorder.core.ModePreset
import com.bisto.screenrecorder.core.Quality
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.Resolution
import com.bisto.screenrecorder.core.UiPrefs
import com.bisto.screenrecorder.overlay.OverlayController

@Composable
fun SettingsTab(
    settings: RecordingSettings,
    onSettingsChange: (RecordingSettings) -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    uiPrefs: UiPrefs = UiPrefs(),
    onUiPrefsChange: (UiPrefs) -> Unit = {},
) {
    val context = LocalContext.current
    val micGranted = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val notificationsGranted = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    val overlayGranted = OverlayController.canDraw(context)

    val spacing = LocalUiSpacing.current
    Column(
        modifier = Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(spacing.screen.dp),
        verticalArrangement = Arrangement.spacedBy(spacing.section.dp),
    ) {
        AppearanceSection(uiPrefs, onUiPrefsChange)
        LanguageSection(uiPrefs, onUiPrefsChange)
        BubbleSection(settings, onSettingsChange)

        SectionTitle("Default recording setup")
        Text(
            "These defaults are used every time you open the app; " +
                "you can still change them per recording on the Record tab.",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
        )
        ChipRow(
            label = "Default mode",
            options = ModePreset.entries.map { it.label },
            selectedIndex = ModePreset.entries.indexOf(settings.mode),
        ) { onSettingsChange(settings.applyPreset(ModePreset.entries[it])) }
        ChipRow(
            label = "Default audio",
            options = AudioSource.entries.map { it.label },
            selectedIndex = AudioSource.entries.indexOf(settings.audioSource),
        ) { onSettingsChange(settings.copy(audioSource = AudioSource.entries[it])) }
        ChipRow(
            label = "Default resolution",
            options = Resolution.entries.map { it.label },
            selectedIndex = Resolution.entries.indexOf(settings.resolution),
        ) { onSettingsChange(settings.copy(resolution = Resolution.entries[it])) }
        ChipRow(
            label = "Default frame rate",
            options = RecordingSettings.FPS_OPTIONS.map { "$it fps" },
            selectedIndex = RecordingSettings.FPS_OPTIONS.indexOf(settings.fps),
        ) { onSettingsChange(settings.copy(fps = RecordingSettings.FPS_OPTIONS[it])) }
        ChipRow(
            label = "Default quality",
            options = Quality.entries.map { it.label },
            selectedIndex = Quality.entries.indexOf(settings.quality),
        ) { onSettingsChange(settings.copy(quality = Quality.entries[it])) }
        ChipRow(
            label = "Countdown",
            options = RecordingSettings.COUNTDOWN_OPTIONS.map {
                if (it == 0) "Off" else "${it}s"
            },
            selectedIndex = RecordingSettings.COUNTDOWN_OPTIONS.indexOf(settings.countdownSec),
        ) {
            onSettingsChange(settings.copy(
                countdownSec = RecordingSettings.COUNTDOWN_OPTIONS[it]))
        }

        SectionTitle("Audio mix gains")
        GainSlider(
            label = "Microphone gain",
            value = settings.micGain,
        ) { onSettingsChange(settings.copy(micGain = it)) }
        GainSlider(
            label = "Internal audio gain",
            value = settings.internalGain,
        ) { onSettingsChange(settings.copy(internalGain = it)) }
        Text(
            "Gains apply when mixing internal + microphone (soft-clipped in the Rust core).",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
        )

        SectionTitle("Floating controls")
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Overlay bubble", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Draggable timer with Pause/Stop while recording. " +
                                "The notification controls always stay available.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                        )
                    }
                    Switch(
                        checked = settings.overlayEnabled,
                        onCheckedChange = {
                            onSettingsChange(settings.copy(overlayEnabled = it))
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Facecam overlay", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Front-camera window burned into the recording. " +
                                "Needs camera permission and the overlay bubble. " +
                                "Toggle any time from the bubble's 🎥 Face button.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                        )
                    }
                    Switch(
                        checked = settings.facecamEnabled,
                        onCheckedChange = {
                            onSettingsChange(settings.copy(facecamEnabled = it))
                        },
                    )
                }
                if (settings.overlayEnabled && !overlayGranted) {
                    OutlinedButton(onClick = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    }) { Text("Allow display over other apps") }
                }
            }
        }

        CaptionsSection(settings, onSettingsChange)
        AdvancedAudioSection(settings, onSettingsChange)
        OverlayProSection(settings, onSettingsChange)
        StorageSection(settings, onSettingsChange)
        AppLockSection()
        BackupSection()

        SectionTitle("Permissions")
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PermissionRow(
                    name = "Microphone",
                    granted = micGranted,
                    why = "Only used for mic audio sources and the mic test.",
                    onRequest = onRequestMicPermission,
                )
                PermissionRow(
                    name = "Notifications",
                    granted = notificationsGranted,
                    why = "The persistent recording indicator with Pause/Stop.",
                    onRequest = onRequestNotificationPermission,
                )
                PermissionRow(
                    name = "Display over other apps",
                    granted = overlayGranted,
                    why = "Optional floating controls bubble.",
                    onRequest = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    },
                )
                Text(
                    "Screen capture itself is approved per session in Android's " +
                        "own dialog — it is not a standing permission.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                )
            }
        }

        SectionTitle("Privacy")
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("• Local only: this app has no internet permission and uploads nothing.")
                Text("• Recordings save to Movies/ScreenRecorder; delete them any time from Library or your gallery.")
                Text("• Recording is always visible: system consent dialog, persistent notification, optional overlay bubble.")
                Text("• Internal audio follows Android's playback-capture rules; apps that opt out stay silent.")
                Text("• Live captions (optional): speech recognition runs on-device when Android offers it; this app has no internet permission, so nothing is uploaded by the app. Transcripts stay in app storage until you share/export them.")
                Text("• Touch indicator (optional, off by default): an accessibility service that only draws tap ripples while recording; it uses only the tapped element's position (Android requires window-content access for that), never reads text or typed input, and while recording saves tap time + position app-privately for editor auto-zoom.")
            }
        }

        SectionTitle("Diagnostics")
        DiagnosticsCard()

        SectionTitle("About")
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Leklaro Recorder 1.5.0", fontWeight = FontWeight.SemiBold)
                Text(
                    if (NativeCore.isNativeLoaded)
                        "Rust recorder-core: loaded (native audio mixing)"
                    else
                        "Rust recorder-core: not loaded (Kotlin fallback active)",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                )
                Text("Kotlin + Compose • Rust audio core • MediaProjection",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun GainSlider(label: String, value: Float, onChange: (Float) -> Unit) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            Text("%.2f×".format(value), fontSize = 13.sp)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = 0f..2f,
            steps = 39,
        )
    }
}

@Composable
private fun PermissionRow(
    name: String,
    granted: Boolean,
    why: String,
    onRequest: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "$name — ${if (granted) "allowed ✓" else "not allowed"}",
                fontWeight = FontWeight.SemiBold,
                color = if (granted) LeklaroColors.Success else LeklaroColors.Warning,
            )
            Text(why, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        if (!granted) {
            OutlinedButton(onClick = onRequest) { Text("Allow") }
        }
    }
}


@Composable
private fun DiagnosticsCard() {
    val context = LocalContext.current
    var refreshKey by remember { mutableStateOf(0) }
    val lastEntry = remember(refreshKey) { CrashLog.lastEntry(context) }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Last error / crash log", fontWeight = FontWeight.SemiBold)
            Text(
                lastEntry?.take(1200)
                    ?: "No errors recorded yet. If recording fails, the exact " +
                        "error will appear here — share it when reporting a bug.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    enabled = lastEntry != null,
                    onClick = {
                        val log = CrashLog.read(context)?.takeLast(50_000) ?: ""
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Leklaro Recorder crash log")
                            putExtra(Intent.EXTRA_TEXT, log)
                        }
                        context.startActivity(
                            Intent.createChooser(send, "Share crash log"))
                    },
                ) { Text("Share log") }
                OutlinedButton(onClick = { refreshKey++ }) { Text("Refresh") }
                OutlinedButton(
                    enabled = lastEntry != null,
                    onClick = {
                        CrashLog.clear(context)
                        refreshKey++
                    },
                ) { Text("Clear") }
            }
            Text(
                "Stored only on this device (filesDir/crash-log.txt); " +
                    "nothing is uploaded automatically.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
            )
        }
    }
}
