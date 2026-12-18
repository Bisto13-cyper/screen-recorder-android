package com.bisto.screenrecorder.ui

import android.media.MediaMetadataRetriever
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.bisto.screenrecorder.core.Bookmark
import com.bisto.screenrecorder.core.BookmarkStore
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.editor.VideoEditor
import com.bisto.screenrecorder.editor.VideoEditorPro
import com.bisto.screenrecorder.library.RecordingsRepository
import com.bisto.screenrecorder.library.RecordingItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Editor for one recording: preview with play/pause + seek, a trim range
 * slider, lossless export / frame extraction / rotate (see [VideoEditor]),
 * and bookmarks (tap one to seek). Exports run on Dispatchers.IO and only
 * report progress/results back on the main thread. The original recording
 * is never modified — every action writes a new copy.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorTab(
    item: RecordingItem,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var videoView by remember { mutableStateOf<VideoView?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var prepared by remember { mutableStateOf(false) }
    var durationMs by remember(item.uri) { mutableLongStateOf(item.durationMs) }
    var positionMs by remember(item.uri) { mutableLongStateOf(0L) }
    var scrubbing by remember { mutableStateOf(false) }

    // Trim window in seconds for the RangeSlider; set once duration is known.
    var trimRange by remember(item.uri) {
        mutableStateOf(0f..(item.durationMs.coerceAtLeast(0) / 1000f))
    }
    var trimInitialized by remember(item.uri) { mutableStateOf(item.durationMs > 0) }

    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    var bookmarks by remember(item.uri) { mutableStateOf<List<Bookmark>>(emptyList()) }
    var mergeCandidates by remember(item.uri) { mutableStateOf<List<RecordingItem>>(emptyList()) }
    var mergeWith by remember(item.uri) { mutableStateOf<RecordingItem?>(null) }

    // Probe duration if MediaStore did not provide one, and load bookmarks.
    LaunchedEffect(item.uri) {
        prepared = false
        isPlaying = false
        positionMs = 0
        bookmarks = withContext(Dispatchers.IO) {
            BookmarkStore.list(context, item.name)
        }
        mergeCandidates = withContext(Dispatchers.IO) {
            try {
                RecordingsRepository(context).listRecordings()
                    .filter { it.uri != item.uri }
            } catch (_: Throwable) { emptyList() }
        }
        if (durationMs <= 0) {
            val probed = withContext(Dispatchers.IO) { probeDurationMs(context, item) }
            if (probed > 0) durationMs = probed
        }
    }
    LaunchedEffect(durationMs) {
        if (durationMs > 0 && !trimInitialized) {
            trimRange = 0f..(durationMs / 1000f)
            trimInitialized = true
        }
    }

    // Poll playback position while playing (VideoView has no position flow).
    LaunchedEffect(isPlaying, prepared) {
        while (isPlaying && prepared) {
            if (!scrubbing) {
                positionMs = (videoView?.currentPosition ?: 0).toLong()
            }
            delay(250)
        }
    }

    DisposableEffect(item.uri) {
        onDispose {
            try {
                videoView?.stopPlayback()
            } catch (_: Throwable) {
                // View already detached; nothing to clean up.
            }
        }
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceIn(0, durationMs.coerceAtLeast(0))
        positionMs = target
        try {
            videoView?.seekTo(target.toInt())
        } catch (t: Throwable) {
            status = "Could not seek: ${t.message ?: "player error"}"
            statusIsError = true
        }
    }

    fun runExport(
        workingMessage: String,
        successMessage: String,
        action: (onProgress: (Float) -> Unit) -> Result<*>,
    ) {
        if (busy) return
        busy = true
        progress = 0f
        status = workingMessage
        statusIsError = false
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                action { fraction ->
                    // Progress arrives on the IO thread; hop to main for UI.
                    scope.launch(Dispatchers.Main) { progress = fraction }
                }
            }
            busy = false
            progress = 0f
            result.fold(
                onSuccess = {
                    status = successMessage
                    statusIsError = false
                },
                onFailure = { error ->
                    status = error.message ?: "Export failed."
                    statusIsError = true
                },
            )
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Text(
                item.name,
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
        }

        val aspect = if (item.width > 0 && item.height > 0) {
            item.width.toFloat() / item.height.toFloat()
        } else {
            16f / 9f
        }
        Box(
            Modifier.fillMaxWidth().aspectRatio(aspect.coerceIn(0.4f, 2.4f))
                .background(LeklaroColors.Panel),
            contentAlignment = Alignment.Center,
        ) {
            // key(): a different recording needs a fresh VideoView.
            key(item.uri) {
            AndroidView(
                factory = { ctx ->
                    VideoView(ctx).apply {
                        setOnPreparedListener { player ->
                            prepared = true
                            if (player.duration > 0) {
                                durationMs = player.duration.toLong()
                            }
                        }
                        setOnCompletionListener {
                            isPlaying = false
                            positionMs = durationMs
                        }
                        setOnErrorListener { _, what, extra ->
                            isPlaying = false
                            status = "Preview failed (error $what/$extra). " +
                                "Export actions may still work."
                            statusIsError = true
                            true // handled; suppress the system dialog
                        }
                        try {
                            setVideoURI(item.uri)
                        } catch (t: Throwable) {
                            status = "Could not open preview: " +
                                (t.message ?: "player error")
                            statusIsError = true
                        }
                        videoView = this
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            }
            if (!prepared) {
                Text("Loading preview…", color = LeklaroColors.Muted)
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                enabled = prepared,
                onClick = {
                    try {
                        val view = videoView
                        if (view != null) {
                            if (isPlaying) {
                                view.pause()
                                isPlaying = false
                                positionMs = view.currentPosition.toLong()
                            } else {
                                if (durationMs > 0 && positionMs >= durationMs) {
                                    seekTo(0)
                                }
                                view.start()
                                isPlaying = true
                            }
                        }
                    } catch (t: Throwable) {
                        status = "Playback failed: ${t.message ?: "player error"}"
                        statusIsError = true
                    }
                },
            ) { Text(if (isPlaying) "Pause" else "Play") }
            Text(
                "${Format.duration(positionMs)} / ${Format.duration(durationMs)}",
                color = LeklaroColors.Muted,
            )
        }

        Slider(
            value = positionMs.toFloat(),
            onValueChange = { value ->
                scrubbing = true
                positionMs = value.toLong()
            },
            onValueChangeFinished = {
                scrubbing = false
                seekTo(positionMs)
            },
            valueRange = 0f..durationMs.coerceAtLeast(1).toFloat(),
            enabled = prepared && durationMs > 0,
            modifier = Modifier.fillMaxWidth(),
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Trim", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                if (durationMs > 0) {
                    val startMs = (trimRange.start * 1000).toLong()
                    val endMs = (trimRange.endInclusive * 1000).toLong()
                    Text(
                        "${Format.duration(startMs)} → ${Format.duration(endMs)}" +
                            "  (${Format.duration(endMs - startMs)})",
                        color = LeklaroColors.Muted, fontSize = 13.sp,
                    )
                    RangeSlider(
                        value = trimRange,
                        onValueChange = { trimRange = it },
                        valueRange = 0f..(durationMs / 1000f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Lossless copy: the clip starts at the keyframe at or " +
                            "just before the start point, so it may begin a " +
                            "second or so earlier. The original is kept.",
                        color = LeklaroColors.Muted, fontSize = 12.sp,
                    )
                } else {
                    Text(
                        "Duration unknown, so trimming is unavailable for this file.",
                        color = LeklaroColors.Muted,
                    )
                }

                Button(
                    enabled = !busy && durationMs > 0,
                    onClick = {
                        val range = VideoEditor.TrimRange(
                            startMs = (trimRange.start * 1000).toLong(),
                            endMs = (trimRange.endInclusive * 1000).toLong(),
                        )
                        runExport(
                            workingMessage = "Exporting trimmed copy…",
                            successMessage =
                                "Saved trimmed copy to Movies/ScreenRecorder.",
                        ) { onProgress ->
                            VideoEditor.trimCopy(context, item.uri, range, onProgress)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Export trimmed copy") }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            val atMs = positionMs
                            runExport(
                                workingMessage = "Extracting frame…",
                                successMessage =
                                    "Saved frame to Pictures/ScreenRecorder.",
                            ) {
                                VideoEditor.extractFrame(context, item.uri, atMs)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Extract frame here") }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            runExport(
                                workingMessage = "Exporting rotated copy…",
                                successMessage =
                                    "Saved rotated copy to Movies/ScreenRecorder.",
                            ) { onProgress ->
                                VideoEditor.rotateCopy(context, item.uri, 90, onProgress)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Rotate 90° copy") }
                }

                if (busy) {
                    if (progress > 0f) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                status?.let { message ->
                    Text(
                        message,
                        color = if (statusIsError) LeklaroColors.RecordRed
                                else LeklaroColors.Success,
                        fontSize = 13.sp,
                    )
                }
            }
        }


        // ---- V3 editor pro: split / speed / GIF / merge ----
        Card(
            colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Editor pro", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                OutlinedButton(
                    enabled = !busy && durationMs > 0,
                    onClick = {
                        val atMs = positionMs
                        runExport(
                            workingMessage = "Splitting at ${Format.duration(atMs)}…",
                            successMessage = "Saved both parts to Movies/ScreenRecorder.",
                        ) { onProgress ->
                            VideoEditorPro.splitCopy(context, item.uri, atMs, onProgress)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("✂ Split into two at ${Format.duration(positionMs)}") }
                Text("Speed copy (lossless timestamp scaling; audio pitch shifts):",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (speed in listOf(0.5f, 1.5f, 2.0f)) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                runExport(
                                    workingMessage = "Exporting ${speed}× copy…",
                                    successMessage = "Saved ${speed}× copy to Movies/ScreenRecorder.",
                                ) { onProgress ->
                                    VideoEditorPro.speedCopy(context, item.uri, speed, onProgress)
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("${speed}×") }
                    }
                }
                OutlinedButton(
                    enabled = !busy && durationMs > 0,
                    onClick = {
                        val startMs = (trimRange.start * 1000).toLong()
                        val lenMs = ((trimRange.endInclusive - trimRange.start) * 1000)
                            .toLong().coerceIn(1_000, 30_000)
                        runExport(
                            workingMessage = "Exporting GIF (480p, 10 fps)…",
                            successMessage = "Saved GIF to Pictures/ScreenRecorder.",
                        ) { onProgress ->
                            VideoEditorPro.exportGif(context, item.uri, startMs, lenMs, onProgress)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("🎞 Export GIF of trim range (max 30s)") }
                Text("Merge with another recording (same resolution/audio settings):",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
                if (mergeCandidates.isEmpty()) {
                    Text("No other recordings to merge with.",
                        color = LeklaroColors.Muted, fontSize = 13.sp)
                } else {
                    for (candidate in mergeCandidates.take(6)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { mergeWith = candidate },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    (if (mergeWith?.uri == candidate.uri) "● " else "○ ") +
                                        candidate.name,
                                    color = if (mergeWith?.uri == candidate.uri)
                                        LeklaroColors.Cyan else LeklaroColors.Muted,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Button(
                        enabled = !busy && mergeWith != null,
                        onClick = {
                            val other = mergeWith ?: return@Button
                            runExport(
                                workingMessage = "Merging…",
                                successMessage = "Saved merged copy to Movies/ScreenRecorder.",
                            ) { onProgress ->
                                VideoEditorPro.mergeCopy(context, item.uri, other.uri, onProgress)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Merge selected after this one") }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Bookmarks",
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = {
                        val atMs = positionMs
                        scope.launch {
                            bookmarks = withContext(Dispatchers.IO) {
                                BookmarkStore.add(context, item.name, atMs)
                            }
                        }
                    }) { Text("Add at ${Format.duration(positionMs)}") }
                }
                if (bookmarks.isEmpty()) {
                    Text(
                        "No bookmarks yet. Add one at the current position, " +
                            "then tap it any time to jump back.",
                        color = LeklaroColors.Muted, fontSize = 13.sp,
                    )
                } else {
                    for (bookmark in bookmarks) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { seekTo(bookmark.atMs) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    "${Format.duration(bookmark.atMs)}  ${bookmark.label}",
                                    color = LeklaroColors.Cyan,
                                )
                            }
                            TextButton(onClick = {
                                scope.launch {
                                    bookmarks = withContext(Dispatchers.IO) {
                                        BookmarkStore.remove(
                                            context, item.name, bookmark.atMs)
                                    }
                                }
                            }) {
                                Text("✕", color = LeklaroColors.RecordRed)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun probeDurationMs(
    context: android.content.Context,
    item: RecordingItem,
): Long {
    var retriever: MediaMetadataRetriever? = null
    return try {
        retriever = MediaMetadataRetriever().apply { setDataSource(context, item.uri) }
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
    } catch (_: Throwable) {
        0L
    } finally {
        try {
            retriever?.release()
        } catch (_: Throwable) {
        }
    }
}
