package com.bisto.screenrecorder.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.bisto.screenrecorder.NativeCore
import com.bisto.screenrecorder.core.AudioSource
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.core.ModePreset
import com.bisto.screenrecorder.core.Quality
import com.bisto.screenrecorder.core.RecorderPhase
import com.bisto.screenrecorder.core.RecorderUiState
import com.bisto.screenrecorder.core.RecordingSettings
import com.bisto.screenrecorder.core.Resolution
import kotlin.concurrent.thread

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // ---- status / big record button ----
        Card(
            colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(20.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (recorderState.phase) {
                    RecorderPhase.COUNTDOWN -> Text(
                        "Starting in ${recorderState.countdownLeftSec}…",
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
                            OutlinedButton(onClick = onPauseResumeClick) {
                                Text(
                                    if (recorderState.phase == RecorderPhase.PAUSED)
                                        "Resume" else "Pause"
                                )
                            }
                            Button(
                                onClick = onStopClick,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = LeklaroColors.RecordRed),
                            ) { Text("■ Stop") }
                        }
                    }
                    RecorderPhase.STOPPING -> Text("Saving…", fontSize = 20.sp)
                    else -> {
                        Button(
                            onClick = onRecordClick,
                            shape = CircleShape,
                            modifier = Modifier.size(104.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = LeklaroColors.RecordRed),
                        ) {
                            Text("●\nRecord", fontSize = 17.sp,
                                fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color.White)
                        }
                        Text(
                            "Android will ask for screen-capture consent every session.",
                            color = LeklaroColors.Muted, fontSize = 13.sp,
                        )
                    }
                }
                recorderState.errorMessage?.let { error ->
                    Text(error, color = LeklaroColors.Warning, fontSize = 14.sp)
                }
                recorderState.lastSavedName?.let { name ->
                    if (!active) {
                        Text("Last saved: $name", color = LeklaroColors.Success,
                            fontSize = 13.sp)
                    }
                }
            }
        }

        // ---- mode presets ----
        SectionTitle("Mode")
        val presets = ModePreset.entries
        for (row in presets.chunked(2)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (preset in row) {
                    val selected = settings.mode == preset
                    Card(
                        onClick = { if (!active) onSettingsChange(settings.applyPreset(preset)) },
                        modifier = Modifier.weight(1f),
                        colors = CardDefaults.cardColors(
                            containerColor = if (selected) LeklaroColors.Panel2
                            else LeklaroColors.Panel),
                        border = if (selected)
                            androidx.compose.foundation.BorderStroke(1.dp, LeklaroColors.Cyan)
                        else null,
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(preset.label, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(preset.description, color = LeklaroColors.Muted,
                                fontSize = 12.sp)
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }

        CustomModesSection(settings, onSettingsChange)

        // ---- audio source ----
        SectionTitle("Audio")
        Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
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
                            Text(source.description, color = LeklaroColors.Muted,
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
        SectionTitle("Capture")
        ChipRow(
            label = "Resolution",
            options = Resolution.entries.map { it.label },
            selectedIndex = Resolution.entries.indexOf(settings.resolution),
            enabled = !active,
        ) { onSettingsChange(settings.copy(resolution = Resolution.entries[it])) }
        ChipRow(
            label = "Frame rate",
            options = RecordingSettings.FPS_OPTIONS.map { "$it fps" },
            selectedIndex = RecordingSettings.FPS_OPTIONS.indexOf(settings.fps),
            enabled = !active,
        ) { onSettingsChange(settings.copy(fps = RecordingSettings.FPS_OPTIONS[it])) }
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
        val metrics = context.resources.displayMetrics
        val (encW, encH) = settings.encodeSize(metrics.widthPixels, metrics.heightPixels)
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
        Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Output: ${encW}×${encH} • ${settings.fps} fps • " +
                    Format.bitrate(bitrate))
                Text("Estimated size: ≈ ${Format.bytes(perMinute)} per minute",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
                Text("Free storage: ${Format.bytes(freeBytes)} • " +
                    "Saves to Movies/ScreenRecorder",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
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
        Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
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
                    color = LeklaroColors.Muted, fontSize = 13.sp)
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
        color = LeklaroColors.Cyan,
    )
}

@Composable
internal fun ChipRow(
    label: String,
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = LeklaroColors.Muted, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEachIndexed { index, option ->
                FilterChip(
                    selected = index == selectedIndex,
                    onClick = { onSelect(index) },
                    enabled = enabled,
                    label = { Text(option) },
                )
            }
        }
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
            var record: AudioRecord? = null
            val worker = thread(name = "mic-level-test", isDaemon = true) {
                try {
                    val minBuf = AudioRecord.getMinBufferSize(
                        44100, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT)
                    record = AudioRecord(
                        MediaRecorder.AudioSource.MIC, 44100,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, 4096))
                    if (record?.state == AudioRecord.STATE_INITIALIZED) {
                        record?.startRecording()
                        val buffer = ShortArray(1024)
                        while (!Thread.currentThread().isInterrupted) {
                            val n = record?.read(buffer, 0, buffer.size) ?: -1
                            if (n > 0) {
                                level = NativeCore.levelRmsSafe(buffer.copyOf(n))
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Level stays at 0; user sees no movement.
                }
            }
            onDispose {
                worker.interrupt()
                try { record?.stop() } catch (_: Throwable) {}
                try { record?.release() } catch (_: Throwable) {}
                level = 0f
            }
        }
    }

    Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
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
                trackColor = LeklaroColors.Panel2,
            )
            Text(
                if (testing) "Speak — the bar should move without hitting red."
                else "Check your mic level before recording.",
                color = LeklaroColors.Muted, fontSize = 12.sp,
            )
        }
    }
}
