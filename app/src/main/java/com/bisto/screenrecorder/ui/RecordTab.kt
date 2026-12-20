package com.bisto.screenrecorder.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.bisto.screenrecorder.NativeCore
import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.CaptureScope
import com.bisto.screenrecorder.core.EncoderCapabilityQuery
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.core.ModePreset
import com.bisto.screenrecorder.core.Quality
import com.bisto.screenrecorder.core.RecorderPhase
import com.bisto.screenrecorder.core.RecorderUiState
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.Resolution
import com.bisto.screenrecorder.core.StrKey
import kotlin.concurrent.thread

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecordTab(
    settings: RecordingSettings,
    recorderState: RecorderUiState,
    onSettingsChange: (RecordingSettings) -> Unit,
    onRecordClick: () -> Unit,
    onPauseResumeClick: () -> Unit,
    onStopClick: () -> Unit,
    onRequestMicPermission: () -> Unit,
) {
    val context = LocalContext.current
    val active = recorderState.isActive
    val spacing = LocalUiSpacing.current
    val haptic = rememberHaptic()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(spacing.screen.dp),
        verticalArrangement = Arrangement.spacedBy(spacing.section.dp),
    ) {
        // ---- status / big record button ----
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(20.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (recorderState.phase) {
                    RecorderPhase.COUNTDOWN -> Text(
                        tr(StrKey.STARTING_IN).format(recorderState.countdownLeftSec),
                        fontSize = 22.sp, fontWeight = FontWeight.Bold,
                    )
                    RecorderPhase.RECORDING, RecorderPhase.PAUSED -> {
                        Text(
                            if (recorderState.phase == RecorderPhase.PAUSED)
                                "⏸ ${Format.duration(recorderState.elapsedMs)}"
                            else "● ${Format.duration(recorderState.elapsedMs)}",
                            fontSize = 34.sp, fontWeight = FontWeight.Bold,
                            color = if (recorderState.phase == RecorderPhase.PAUSED)
                                LeklaroColors.Warning else LeklaroColors.RecordRed,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(onClick = { haptic(); onPauseResumeClick() }) {
                                Text(tr(
                                    if (recorderState.phase == RecorderPhase.PAUSED)
                                        StrKey.RESUME else StrKey.PAUSE))
                            }
                            Button(
                                onClick = { haptic(); onStopClick() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = LeklaroColors.RecordRed),
                            ) { Text("■ " + tr(StrKey.STOP)) }
                        }
                    }
                    RecorderPhase.STOPPING -> Text(tr(StrKey.SAVING), fontSize = 20.sp)
                    else -> {
                        // Big record button: outer ring + red core.
                        Box(
                            Modifier.size(132.dp).clip(CircleShape)
                                .border(3.dp, LeklaroColors.RecordRed.copy(alpha = 0.45f),
                                    CircleShape)
                                .clickable { haptic(); onRecordClick() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.size(108.dp).clip(CircleShape)
                                    .background(LeklaroColors.RecordRed),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("●", fontSize = 30.sp,
                                        color = androidx.compose.ui.graphics.Color.White)
                                    Text(tr(StrKey.RECORD), fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = androidx.compose.ui.graphics.Color.White)
                                }
                            }
                        }
                        Text(
                            tr(StrKey.RECORD_HINT),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 13.sp,
                        )
                        // At-a-glance summary of what will be recorded.
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SummaryChip(settings.mode.label)
                            SummaryChip("${settings.resolution.label} · ${settings.fps}fps")
                            SummaryChip(settings.audioSource.label)
                        }
                    }
                }
                recorderState.errorMessage?.let { error ->
                    Text(error, color = LeklaroColors.Warning, fontSize = 14.sp)
                }
                recorderState.lastSavedName?.let { name ->
                    if (!active) {
                        Text(tr(StrKey.LAST_SAVED).format(name),
                            color = LeklaroColors.Success,
                            fontSize = 13.sp)
                    }
                }
            }
        }

        // ---- mode presets ----
        SectionTitle(tr(StrKey.MODE))
        val presets = ModePreset.entries
        for (row in presets.chunked(2)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (preset in row) {
                    val selected = settings.mode == preset
                    Card(
                        onClick = { if (!active) { haptic()
                            onSettingsChange(settings.applyPreset(preset)) } },
                        modifier = Modifier.weight(1f),
                        colors = CardDefaults.cardColors(
                            containerColor = if (selected) MaterialTheme.colorScheme.surfaceVariant
                            else MaterialTheme.colorScheme.surface),
                        border = if (selected)
                            androidx.compose.foundation.BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        else null,
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Row(Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(modeGlyph(preset), fontSize = 20.sp)
                                if (selected) Text("✓",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold)
                            }
                            Text(preset.label, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(preset.description, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp)
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }

        // ---- quick toggles ----
        SectionTitle(tr(StrKey.QUICK_TOGGLES))
        Card(colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 4.dp)) {
                QuickToggle(tr(StrKey.BUBBLE_TOGGLE), "◉", settings.overlayEnabled, !active) {
                    onSettingsChange(settings.copy(overlayEnabled = it))
                }
                QuickToggle(tr(StrKey.FACECAM), "🎥", settings.facecamEnabled, !active) {
                    onSettingsChange(settings.copy(facecamEnabled = it))
                }
                QuickToggle(tr(StrKey.CAPTIONS), "💬", settings.captionsEnabled, !active) {
                    onSettingsChange(settings.copy(captionsEnabled = it))
                }
                QuickToggle(tr(StrKey.TOUCH_INDICATOR), "👆",
                    settings.touchIndicatorEnabled, !active) {
                    onSettingsChange(settings.copy(touchIndicatorEnabled = it))
                }
            }
        }

        CustomModesSection(settings, onSettingsChange)

        // ---- audio source ----
        SectionTitle(tr(StrKey.AUDIO))
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 6.dp)) {
                for (source in AudioSource.entries) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = settings.audioSource == source,
                            onClick = {
                                if (!active) onSettingsChange(
                                    settings.copy(audioSource = source))
                            },
                            enabled = !active,
                        )
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text(source.label, fontWeight = FontWeight.SemiBold)
                            Text(source.description, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        if (settings.audioSource == AudioSource.MICROPHONE ||
            settings.audioSource == AudioSource.BOTH) {
            MicLevelTest(onRequestMicPermission = onRequestMicPermission)
        }

        // ---- capture options ----
        SectionTitle(tr(StrKey.CAPTURE))

        // Capture scope: entire screen vs single app (Android 14+).
        val singleAppSupported = RecordingSettings.captureScopeSupported(
            CaptureScope.SINGLE_APP, Build.VERSION.SDK_INT)
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 6.dp)) {
                for (scope in CaptureScope.entries) {
                    val scopeEnabled = !active &&
                        (scope == CaptureScope.ENTIRE_SCREEN || singleAppSupported)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = settings.captureScope == scope,
                            onClick = {
                                if (scopeEnabled) onSettingsChange(
                                    settings.copy(captureScope = scope))
                            },
                            enabled = scopeEnabled,
                        )
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text(scope.label, fontWeight = FontWeight.SemiBold)
                            Text(scope.description, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp)
                            if (scope == CaptureScope.SINGLE_APP &&
                                !singleAppSupported) {
                                Text("Unavailable: needs Android 14 or newer " +
                                    "(this device is Android " +
                                    "${Build.VERSION.RELEASE}). Entire-screen " +
                                    "capture is used instead.",
                                    color = LeklaroColors.Warning, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
        if (settings.captureScope == CaptureScope.SINGLE_APP &&
            singleAppSupported) {
            Card(colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Single-app capture — please note",
                        fontWeight = FontWeight.SemiBold)
                    Text("• Android asks which app to record; you can still " +
                        "choose the entire screen there instead.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    Text("• Notifications and other apps stay private — " +
                        "they are not in the video.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    Text("• The floating bubble, drawing, facecam, live " +
                        "captions and watermark are separate windows: they " +
                        "still work as controls, but may NOT appear in a " +
                        "single-app recording.",
                        color = LeklaroColors.Warning, fontSize = 13.sp)
                    Text("• If the app is hidden or resized, recording " +
                        "continues at the original size; frames may freeze " +
                        "while it is in the background.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                }
            }
        }

        // Encoder capability (null = unknown: nothing is disabled, the
        // service's fallback ladder still protects the start).
        val capability = remember { EncoderCapabilityQuery.queryAvc() }
        val metrics = context.resources.displayMetrics
        fun encodeSizeFor(resolution: Resolution): Pair<Int, Int> =
            settings.copy(resolution = resolution)
                .encodeSize(metrics.widthPixels, metrics.heightPixels)
        val (currentEncW, currentEncH) = encodeSizeFor(settings.resolution)
        // Resolution chips are judged at up to 60 fps and fps chips at the
        // current size, so one axis never disables the whole other row.
        val resolutionVerdicts = Resolution.entries.map { resolution ->
            val (w, h) = encodeSizeFor(resolution)
            capability?.supports(w, h, minOf(settings.fps, 60))
        }
        val fpsVerdicts = RecordingSettings.FPS_OPTIONS.map { fps ->
            capability?.supports(currentEncW, currentEncH, fps)
        }
        ChipRow(
            label = "Resolution",
            options = Resolution.entries.map { it.label },
            selectedIndex = Resolution.entries.indexOf(settings.resolution),
            enabled = !active,
            optionEnabled = resolutionVerdicts.map { it?.supported ?: true },
        ) { onSettingsChange(settings.copy(resolution = Resolution.entries[it])) }
        CapabilityReasons(
            labels = Resolution.entries.map { it.label },
            verdicts = resolutionVerdicts,
        )
        if (settings.resolution == Resolution.P2160 &&
            maxOf(metrics.widthPixels, metrics.heightPixels) < 3840) {
            Text("Your display is ${metrics.widthPixels}×${metrics.heightPixels}, " +
                "so 4K records at that size — capture is never upscaled.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        }
        ChipRow(
            label = "Frame rate",
            options = RecordingSettings.FPS_OPTIONS.map { "$it fps" },
            selectedIndex = RecordingSettings.FPS_OPTIONS.indexOf(settings.fps),
            enabled = !active,
            optionEnabled = fpsVerdicts.map { it?.supported ?: true },
        ) { onSettingsChange(settings.copy(fps = RecordingSettings.FPS_OPTIONS[it])) }
        CapabilityReasons(
            labels = RecordingSettings.FPS_OPTIONS.map { "$it fps" },
            verdicts = fpsVerdicts,
        )
        val currentVerdict = capability?.supports(
            currentEncW, currentEncH, settings.fps)
        if (currentVerdict?.supported == false) {
            Text("⚠ ${settings.resolution.label} at ${settings.fps} fps: " +
                "${currentVerdict.reason}. Recording will step down " +
                "automatically (1080p/60 → 720p/30), same audio.",
                color = LeklaroColors.Warning, fontSize = 13.sp)
        }
        ChipRow(
            label = "Quality",
            options = Quality.entries.map { it.label },
            selectedIndex = Quality.entries.indexOf(settings.quality),
            enabled = !active,
        ) { onSettingsChange(settings.copy(quality = Quality.entries[it])) }
        ChipRow(
            label = "Countdown",
            options = RecordingSettings.COUNTDOWN_OPTIONS.map {
                if (it == 0) "Off" else "${it}s"
            },
            selectedIndex = RecordingSettings.COUNTDOWN_OPTIONS.indexOf(settings.countdownSec),
            enabled = !active,
        ) {
            onSettingsChange(settings.copy(
                countdownSec = RecordingSettings.COUNTDOWN_OPTIONS[it]))
        }

        ChipRow(
            label = "Delayed start (consent dialog appears after the delay)",
            options = RecordingSettings.START_DELAY_OPTIONS.map {
                if (it == 0) "Off" else "${it}s"
            },
            selectedIndex = RecordingSettings.START_DELAY_OPTIONS
                .indexOf(settings.startDelaySec).coerceAtLeast(0),
            enabled = !active,
        ) {
            onSettingsChange(settings.copy(
                startDelaySec = RecordingSettings.START_DELAY_OPTIONS[it]))
        }
        ChipRow(
            label = "Auto-stop after",
            options = RecordingSettings.STOP_AFTER_OPTIONS.map {
                if (it == 0) "Off" else "$it min"
            },
            selectedIndex = RecordingSettings.STOP_AFTER_OPTIONS
                .indexOf(settings.stopAfterMin).coerceAtLeast(0),
            enabled = !active,
        ) {
            onSettingsChange(settings.copy(
                stopAfterMin = RecordingSettings.STOP_AFTER_OPTIONS[it]))
        }

        // ---- storage / estimate ----
        val (encW, encH) = currentEncW to currentEncH
        val bitrate = settings.videoBitrate(encW, encH)
        val perMinute = NativeCore.estimateBytesSafe(
            60.0, bitrate.toLong(),
            if (settings.audioSource == AudioSource.NONE) 0
            else settings.audioBitrate.toLong(),
        )
        val freeBytes = remember {
            try {
                val stat = StatFs(Environment.getExternalStorageDirectory().path)
                stat.availableBytes
            } catch (_: Throwable) {
                -1L
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Output: ${encW}×${encH} • ${settings.fps} fps • " +
                    Format.bitrate(bitrate))
                Text("Estimated size: ≈ ${Format.bytes(perMinute)} per minute",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Text("Free storage: ${Format.bytes(freeBytes)} • " +
                    "Saves to Movies/ScreenRecorder",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                RecordingSettings.highLoadWarning(
                    settings.resolution, settings.fps, encW, encH)?.let { warning ->
                    Text(warning, color = LeklaroColors.Warning, fontSize = 13.sp)
                }
                if (settings.freeWarnMb > 0 && freeBytes in 0 until
                    settings.freeWarnMb.toLong() * 1024 * 1024) {
                    Text("⚠ Free space is below your ${settings.freeWarnMb} MB " +
                        "warning threshold — consider cleaning up in " +
                        "Settings → Storage manager.",
                        color = LeklaroColors.Warning, fontSize = 13.sp)
                }
            }
        }

        // ---- permissions explained ----
        SectionTitle("Permissions & privacy")
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("• Screen capture: Android asks every session; nothing records without your approval.")
                Text("• Microphone: only for mic audio sources.")
                Text("• Notifications: the always-visible recording indicator with Pause/Stop.")
                Text("• Display over apps (optional): floating controls bubble.")
                Text("• No internet permission: recordings stay on this device.",
                    color = LeklaroColors.Success)
                Text("Protected content (DRM apps) appears black, exactly as Android enforces.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
internal fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
    )
}

private fun modeGlyph(preset: ModePreset): String = when (preset) {
    ModePreset.GAMING -> "🎮"
    ModePreset.TUTORIAL -> "🎓"
    ModePreset.PRESENTATION -> "📊"
    ModePreset.SILENT -> "🔇"
}

@Composable
private fun SummaryChip(text: String) {
    Box(
        Modifier.clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun QuickToggle(
    label: String,
    glyph: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val haptic = rememberHaptic()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(glyph, fontSize = 18.sp)
        Spacer(Modifier.size(12.dp))
        Text(label, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
        Switch(
            checked = checked, enabled = enabled,
            onCheckedChange = { haptic(); onChange(it) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChipRow(
    label: String,
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean = true,
    optionEnabled: List<Boolean> = options.map { true },
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        // FlowRow: resolution (5) and fps (5) rows wrap instead of
        // overflowing narrow screens.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            options.forEachIndexed { index, option ->
                FilterChip(
                    selected = index == selectedIndex,
                    onClick = { onSelect(index) },
                    enabled = enabled && optionEnabled.getOrElse(index) { true },
                    label = { Text(option) },
                )
            }
        }
    }
}

/** Why some chips above are disabled (encoder limits), if any. */
@Composable
private fun CapabilityReasons(
    labels: List<String>,
    verdicts: List<com.bisto.screenrecorder.core.CapabilityVerdict?>,
) {
    val disabled = labels.zip(verdicts)
        .filter { (_, verdict) -> verdict?.supported == false }
    for ((label, verdict) in disabled) {
        Text("$label unavailable: ${verdict?.reason}",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}

/** Live mic level meter so users can test before recording. */
@SuppressLint("MissingPermission")
@Composable
private fun MicLevelTest(onRequestMicPermission: () -> Unit) {
    val context = LocalContext.current
    var testing by remember { mutableStateOf(false) }
    var level by remember { mutableFloatStateOf(0f) }
    val hasPermission = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    DisposableEffect(testing) {
        if (!testing || !hasPermission) {
            onDispose { }
        } else {
            // The worker owns the AudioRecord end to end: dispose only
            // flags + interrupts, because releasing from here raced
            // worker creation (record still null -> leaked recorder
            // holding the mic) and read() on a released recorder.
            val disposed = java.util.concurrent.atomic.AtomicBoolean(false)
            val worker = thread(name = "mic-level-test", isDaemon = true) {
                var record: AudioRecord? = null
                try {
                    val minBuf = AudioRecord.getMinBufferSize(
                        44100, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT)
                    val recorder = AudioRecord(
                        MediaRecorder.AudioSource.MIC, 44100,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, 4096))
                    record = recorder
                    if (!disposed.get() &&
                        recorder.state == AudioRecord.STATE_INITIALIZED) {
                        recorder.startRecording()
                        val buffer = ShortArray(1024)
                        while (!disposed.get() &&
                            !Thread.currentThread().isInterrupted) {
                            val n = recorder.read(buffer, 0, buffer.size)
                            if (n > 0 && !disposed.get()) {
                                level = NativeCore.levelRmsSafe(buffer.copyOf(n))
                            } else if (n < 0) {
                                break // read error; stop spinning
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Level stays at 0; user sees no movement.
                } finally {
                    try { record?.stop() } catch (_: Throwable) {}
                    try { record?.release() } catch (_: Throwable) {}
                }
            }
            onDispose {
                disposed.set(true)
                worker.interrupt()
                level = 0f
            }
        }
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Microphone test", fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = {
                    if (!hasPermission) onRequestMicPermission()
                    else testing = !testing
                }) {
                    Text(when {
                        !hasPermission -> "Allow mic"
                        testing -> "Stop test"
                        else -> "Test mic"
                    })
                }
            }
            LinearProgressIndicator(
                progress = { level.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(10.dp),
                color = if (level > 0.85f) LeklaroColors.RecordRed
                else LeklaroColors.Success,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Text(
                if (testing) "Speak — the bar should move without hitting red."
                else "Check your mic level before recording.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
            )
        }
    }
}
