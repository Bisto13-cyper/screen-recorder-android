package com.bisto.screenrecorder.ui

import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bisto.screenrecorder.core.AppLockStore
import com.bisto.screenrecorder.core.CustomMode
import com.bisto.screenrecorder.core.CustomModeStore
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.StoragePolicy
import com.bisto.screenrecorder.core.WatermarkPosition
import com.bisto.screenrecorder.core.applyTo
import com.bisto.screenrecorder.core.customModeFrom
import com.bisto.screenrecorder.library.RecordingItem
import com.bisto.screenrecorder.library.RecordingsRepository
import com.bisto.screenrecorder.service.TouchIndicatorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

// ---------- custom modes ----------

@Composable
fun CustomModesSection(
    settings: RecordingSettings,
    onSettingsChange: (RecordingSettings) -> Unit,
) {
    val context = LocalContext.current
    var modes by remember { mutableStateOf<List<CustomMode>>(emptyList()) }
    var showSave by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        modes = withContext(Dispatchers.IO) {
            try { CustomModeStore(context).list() } catch (_: Throwable) { emptyList() }
        }
    }
    SectionTitle("My modes")
    Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (modes.isEmpty()) {
                Text("Save the current setup (audio, resolution, fps, quality, " +
                    "countdown, overlay, facecam, touch indicator, watermark) " +
                    "as a named mode and re-apply it in one tap.",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
            }
            for (mode in modes) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(mode.name, fontWeight = FontWeight.SemiBold)
                        Text("${mode.audioSource} • ${mode.resolution} • ${mode.fps} fps",
                            color = LeklaroColors.Muted, fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = {
                        onSettingsChange(mode.applyTo(settings).copy(
                            touchIndicatorEnabled = mode.touchIndicatorEnabled,
                            watermarkEnabled = mode.watermarkEnabled,
                            watermarkText = mode.watermarkText,
                            watermarkPosition = WatermarkPosition.entries
                                .firstOrNull { it.name == mode.watermarkPosition }
                                ?: settings.watermarkPosition,
                        ))
                    }) { Text("Apply") }
                    TextButton(onClick = {
                        val store = CustomModeStore(context)
                        store.delete(mode.id)
                        modes = store.list()
                    }) { Text("✕", color = LeklaroColors.RecordRed) }
                }
            }
            OutlinedButton(onClick = { showSave = true }) {
                Text("＋ Save current setup as mode")
            }
        }
    }
    if (showSave) {
        AlertDialog(
            onDismissRequest = { showSave = false },
            title = { Text("Save mode") },
            text = {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("Mode name") }, singleLine = true,
                )
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank(),
                    onClick = {
                        val store = CustomModeStore(context)
                        store.save(customModeFrom(
                            name = name.trim(),
                            id = UUID.randomUUID().toString(),
                            settings = settings,
                            touch = settings.touchIndicatorEnabled,
                            watermarkEnabled = settings.watermarkEnabled,
                            watermarkText = settings.watermarkText,
                            watermarkPosition = settings.watermarkPosition.name,
                        ))
                        modes = store.list()
                        name = ""
                        showSave = false
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showSave = false }) { Text("Cancel") }
            },
        )
    }
}

// ---------- advanced audio ----------

@Composable
fun AdvancedAudioSection(
    settings: RecordingSettings,
    onSettingsChange: (RecordingSettings) -> Unit,
) {
    SectionTitle("Advanced audio")
    Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ToggleRow(
                title = "Noise suppression",
                desc = "Hardware effect on the microphone (device-dependent).",
                checked = settings.noiseSuppression,
            ) { onSettingsChange(settings.copy(noiseSuppression = it)) }
            ToggleRow(
                title = "Echo cancellation",
                desc = "Reduces speaker echo in mic recordings (device-dependent).",
                checked = settings.echoCancellation,
            ) { onSettingsChange(settings.copy(echoCancellation = it)) }
            ChipRow(
                label = "Sample rate",
                options = RecordingSettings.SAMPLE_RATE_OPTIONS.map { "${it / 1000.0} kHz" },
                selectedIndex = RecordingSettings.SAMPLE_RATE_OPTIONS
                    .indexOf(settings.audioSampleRate).coerceAtLeast(0),
            ) { onSettingsChange(settings.copy(
                audioSampleRate = RecordingSettings.SAMPLE_RATE_OPTIONS[it])) }
            ChipRow(
                label = "Audio bitrate",
                options = RecordingSettings.AUDIO_BITRATE_OPTIONS.map { "${it / 1000} kbps" },
                selectedIndex = RecordingSettings.AUDIO_BITRATE_OPTIONS
                    .indexOf(settings.audioBitrate).coerceAtLeast(0),
            ) { onSettingsChange(settings.copy(
                audioBitrate = RecordingSettings.AUDIO_BITRATE_OPTIONS[it])) }
            ChipRow(
                label = "Channels",
                options = listOf("Mono", "Stereo"),
                selectedIndex = if (settings.audioChannels == 1) 0 else 1,
            ) { onSettingsChange(settings.copy(audioChannels = it + 1)) }
        }
    }
}

// ---------- watermark / touch / shake ----------

@Composable
fun OverlayProSection(
    settings: RecordingSettings,
    onSettingsChange: (RecordingSettings) -> Unit,
) {
    val context = LocalContext.current
    var touchServiceOn by remember {
        mutableStateOf(try { TouchIndicatorService.isEnabled(context) }
            catch (_: Throwable) { false })
    }
    SectionTitle("Watermark & touch indicator")
    Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ToggleRow(
                title = "Text watermark",
                desc = "Burned into the recording at the chosen corner.",
                checked = settings.watermarkEnabled,
            ) { onSettingsChange(settings.copy(watermarkEnabled = it)) }
            if (settings.watermarkEnabled) {
                OutlinedTextField(
                    value = settings.watermarkText,
                    onValueChange = {
                        onSettingsChange(settings.copy(watermarkText = it.take(60)))
                    },
                    label = { Text("Watermark text") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ChipRow(
                    label = "Position",
                    options = WatermarkPosition.entries.map { it.label },
                    selectedIndex = WatermarkPosition.entries
                        .indexOf(settings.watermarkPosition),
                ) { onSettingsChange(settings.copy(
                    watermarkPosition = WatermarkPosition.entries[it])) }
                Text("Size ${settings.watermarkSizeSp.toInt()} sp",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
                Slider(
                    value = settings.watermarkSizeSp,
                    onValueChange = { onSettingsChange(settings.copy(watermarkSizeSp = it)) },
                    valueRange = 10f..40f,
                )
                Text("Opacity ${(settings.watermarkOpacity * 100).toInt()}%",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
                Slider(
                    value = settings.watermarkOpacity,
                    onValueChange = { onSettingsChange(settings.copy(watermarkOpacity = it)) },
                    valueRange = 0.2f..1f,
                )
            }
            ToggleRow(
                title = "Touch indicator",
                desc = "Ripple where you tap, only while recording. Uses an " +
                    "accessibility service that draws indicators only. " +
                    "Android requires window-content access to report tap " +
                    "position; the service uses only the tapped element's " +
                    "bounds, never reads text or what you type, stores " +
                    "nothing, and does nothing " +
                    "when you are not recording. Off by default; you enable " +
                    "it yourself in system settings.",
                checked = settings.touchIndicatorEnabled,
            ) { onSettingsChange(settings.copy(touchIndicatorEnabled = it)) }
            if (settings.touchIndicatorEnabled) {
                Text(
                    if (touchServiceOn) "Accessibility service: enabled ✓"
                    else "Accessibility service: not enabled yet",
                    color = if (touchServiceOn) LeklaroColors.Success
                    else LeklaroColors.Warning,
                    fontSize = 13.sp,
                )
                OutlinedButton(onClick = {
                    try { TouchIndicatorService.openSettings(context) }
                    catch (_: Throwable) {}
                    touchServiceOn = try {
                        TouchIndicatorService.isEnabled(context)
                    } catch (_: Throwable) { false }
                }) { Text("Open accessibility settings") }
            }
            ToggleRow(
                title = "Shake to stop",
                desc = "Shake the phone firmly 3 times to stop recording.",
                checked = settings.shakeToStop,
            ) { onSettingsChange(settings.copy(shakeToStop = it)) }
        }
    }
}

// ---------- storage manager ----------

@Composable
fun StorageSection(
    settings: RecordingSettings,
    onSettingsChange: (RecordingSettings) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<RecordingItem>>(emptyList()) }
    var confirmCleanup by remember { mutableStateOf<List<RecordingItem>?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    fun reload() {
        scope.launch {
            items = withContext(Dispatchers.IO) {
                try { RecordingsRepository(context).listRecordings() }
                catch (_: Throwable) { emptyList() }
            }
        }
    }
    LaunchedEffect(Unit) { reload() }
    val policyItems = items.map {
        StoragePolicy.Item(it.name, it.sizeBytes, it.dateAddedSec * 1000)
    }
    val freeBytes = remember(items) {
        try { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }
        catch (_: Throwable) { -1L }
    }
    SectionTitle("Storage manager")
    Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${items.size} recordings • ${Format.bytes(StoragePolicy.totalBytes(policyItems))} used",
                fontWeight = FontWeight.SemiBold)
            Text("Free space: ${Format.bytes(freeBytes)}",
                color = LeklaroColors.Muted, fontSize = 13.sp)
            val largest = StoragePolicy.largest(policyItems, 5)
            if (largest.isNotEmpty()) {
                Text("Largest:", color = LeklaroColors.Muted, fontSize = 13.sp)
                for (item in largest) {
                    Row(Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(item.name, fontSize = 13.sp, maxLines = 1,
                            modifier = Modifier.weight(1f))
                        Text(Format.bytes(item.sizeBytes), fontSize = 13.sp)
                    }
                }
            }
            ChipRow(
                label = "Auto-delete older than",
                options = listOf("Off", "7 days", "30 days", "90 days"),
                selectedIndex = listOf(0, 7, 30, 90).indexOf(settings.autoDeleteDays)
                    .coerceAtLeast(0),
            ) { onSettingsChange(settings.copy(
                autoDeleteDays = listOf(0, 7, 30, 90)[it])) }
            ChipRow(
                label = "Keep only newest",
                options = listOf("Off", "10", "25", "50"),
                selectedIndex = listOf(0, 10, 25, 50).indexOf(settings.keepLastN)
                    .coerceAtLeast(0),
            ) { onSettingsChange(settings.copy(keepLastN = listOf(0, 10, 25, 50)[it])) }
            ChipRow(
                label = "Warn when free space below",
                options = listOf("Off", "200 MB", "500 MB", "1 GB"),
                selectedIndex = listOf(0, 200, 500, 1000).indexOf(settings.freeWarnMb)
                    .coerceAtLeast(0),
            ) { onSettingsChange(settings.copy(
                freeWarnMb = listOf(0, 200, 500, 1000)[it])) }
            Text("Auto-delete never touches ★ favorites and only runs when " +
                "you tap Clean up now and confirm.",
                color = LeklaroColors.Muted, fontSize = 12.sp)
            OutlinedButton(
                enabled = settings.autoDeleteDays > 0 || settings.keepLastN > 0,
                onClick = {
                    scope.launch {
                        val repo = RecordingsRepository(context)
                        val favorites = withContext(Dispatchers.IO) {
                            try { repo.favorites() } catch (_: Throwable) { emptySet() }
                        }
                        val doomed = StoragePolicy.selectForAutoDelete(
                            policyItems,
                            olderThanDays = settings.autoDeleteDays.takeIf { it > 0 },
                            keepLastN = settings.keepLastN.takeIf { it > 0 },
                            nowMs = System.currentTimeMillis(),
                            favorites = favorites,
                        ).map { it.name }.toSet()
                        confirmCleanup = items.filter { it.name in doomed }
                    }
                },
            ) { Text("Clean up now") }
            status?.let { Text(it, color = LeklaroColors.Success, fontSize = 13.sp) }
        }
    }
    confirmCleanup?.let { doomed ->
        AlertDialog(
            onDismissRequest = { confirmCleanup = null },
            title = { Text("Delete ${doomed.size} recordings?") },
            text = {
                Text(if (doomed.isEmpty())
                    "Nothing matches the policy. Favorites are always kept."
                else doomed.joinToString("\n") {
                    "• ${it.name} (${Format.bytes(it.sizeBytes)})"
                })
            },
            confirmButton = {
                Button(
                    enabled = doomed.isNotEmpty(),
                    onClick = {
                        scope.launch {
                            val repo = RecordingsRepository(context)
                            val deleted = withContext(Dispatchers.IO) {
                                doomed.count { repo.delete(it.uri) }
                            }
                            status = "Deleted $deleted recordings."
                            confirmCleanup = null
                            reload()
                        }
                    },
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmCleanup = null }) { Text("Cancel") }
            },
        )
    }
}

// ---------- app lock ----------

@Composable
fun AppLockSection() {
    val context = LocalContext.current
    val store = remember { AppLockStore(context) }
    var pinSet by remember { mutableStateOf(store.isPinSet()) }
    var pin by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    SectionTitle("App lock")
    Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (pinSet) "PIN lock is on for Library & Settings. " +
                    "Record stays open so you never miss a moment."
                else "Protect Library & Settings with a PIN (stored salted + " +
                    "hashed, never in plain text). Biometric unlock is " +
                    "offered on the lock screen when available.",
                color = LeklaroColors.Muted, fontSize = 13.sp,
            )
            OutlinedTextField(
                value = pin,
                onValueChange = { pin = it.filter { c -> c.isDigit() }.take(8) },
                label = { Text(if (pinSet) "New PIN (4–8 digits)" else "PIN (4–8 digits)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = pin.length in 4..8,
                    onClick = {
                        store.setPin(pin)
                        pin = ""
                        pinSet = true
                        status = "PIN saved."
                    },
                ) { Text(if (pinSet) "Change PIN" else "Set PIN") }
                if (pinSet) {
                    OutlinedButton(onClick = {
                        store.clearPin()
                        pinSet = false
                        status = "PIN removed."
                    }) { Text("Remove PIN") }
                }
            }
            if (pinSet) {
                ToggleRow(
                    title = "Biometric unlock",
                    desc = "Fingerprint/face via Android BiometricPrompt, PIN as fallback.",
                    checked = store.biometricEnabled,
                ) { store.biometricEnabled = it }
                ChipRow(
                    label = "Re-lock after",
                    options = listOf("Immediately", "1 min", "5 min", "15 min"),
                    selectedIndex = listOf(0, 1, 5, 15).indexOf(store.lockTimeoutMin)
                        .coerceAtLeast(0),
                ) { store.lockTimeoutMin = listOf(0, 1, 5, 15)[it] }
            }
            status?.let { Text(it, color = LeklaroColors.Success, fontSize = 13.sp) }
        }
    }
}

@Composable
internal fun ToggleRow(
    title: String,
    desc: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(desc, color = LeklaroColors.Muted, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

// ---------- V4 smart features ----------

@Composable
fun CaptionsSection(
    settings: RecordingSettings,
    onSettingsChange: (RecordingSettings) -> Unit,
) {
    val languages = listOf("" to "Device", "en-US" to "English",
        "ar-EG" to "العربية", "de-DE" to "Deutsch", "fr-FR" to "Français",
        "es-ES" to "Español")
    SectionTitle("Smart features (V4)")
    Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ToggleRow(
                title = "Live captions & transcript",
                desc = "Speech-to-text while recording (microphone / both " +
                    "audio). Prefers Android's on-device recognizer; this " +
                    "app has no internet permission and uploads nothing. " +
                    "Transcript is saved on-device for search, chapters, " +
                    "smart titles/tags and SRT export. Note: the recognizer " +
                    "opens the mic separately, so on some phones it may be " +
                    "busy — recording continues either way.",
                checked = settings.captionsEnabled,
            ) { onSettingsChange(settings.copy(captionsEnabled = it)) }
            if (settings.captionsEnabled) {
                ToggleRow(
                    title = "Show captions on screen",
                    desc = "Live caption bar at the bottom — burned into " +
                        "the recording while shown.",
                    checked = settings.captionOverlay,
                ) { onSettingsChange(settings.copy(captionOverlay = it)) }
                ChipRow(
                    label = "Caption language",
                    options = languages.map { it.second },
                    selectedIndex = languages.indexOfFirst {
                        it.first == settings.captionLanguage
                    }.coerceAtLeast(0),
                ) { onSettingsChange(settings.copy(
                    captionLanguage = languages[it].first)) }
            }
            ToggleRow(
                title = "Auto chapters & highlights",
                desc = "Samples audio energy (internal/both path) and " +
                    "transcript gaps to mark chapters and loud moments " +
                    "after recording. On-device only.",
                checked = settings.smartAnalysis,
            ) { onSettingsChange(settings.copy(smartAnalysis = it)) }
        }
    }
}
