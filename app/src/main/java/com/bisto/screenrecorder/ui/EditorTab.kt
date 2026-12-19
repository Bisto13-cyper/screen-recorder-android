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
import android.content.Intent
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import com.bisto.screenrecorder.core.Chapter
import com.bisto.screenrecorder.core.ChapterHeuristic
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.core.SmartMeta
import com.bisto.screenrecorder.core.SmartStore
import com.bisto.screenrecorder.core.TapEvent
import com.bisto.screenrecorder.core.TapEventStore
import com.bisto.screenrecorder.core.TranscriptCodec
import com.bisto.screenrecorder.core.TranscriptSegment
import com.bisto.screenrecorder.editor.AutoZoom
import com.bisto.screenrecorder.editor.CropAspect
import com.bisto.screenrecorder.editor.Transcode
import com.bisto.screenrecorder.editor.ZoomKeyframe
import com.bisto.screenrecorder.editor.ZoomKeyframeSource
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
    // V4 smart: transcript, chapters/tags/energy, crop choice, cancel flag.
    var segments by remember(item.uri) { mutableStateOf<List<TranscriptSegment>>(emptyList()) }
    var smartMeta by remember(item.uri) { mutableStateOf(SmartMeta(emptyList(), emptyList(), emptyList())) }
    var cropAspect by remember(item.uri) { mutableStateOf(CropAspect.VERTICAL_9_16) }
    var cropMaxEdge by remember(item.uri) { mutableStateOf(0) }
    var exportCancelled by remember { mutableStateOf(false) }
    var editingSegment by remember { mutableStateOf<TranscriptSegment?>(null) }
    // Auto-zoom: captured tap markers + manual keyframes (session only).
    var tapEvents by remember(item.uri) { mutableStateOf<List<TapEvent>>(emptyList()) }
    var manualKeyframes by remember(item.uri) {
        mutableStateOf<List<ZoomKeyframe>>(emptyList())
    }
    var zoomLevel by remember(item.uri) { mutableFloatStateOf(2f) }
    var zoomHoldMs by remember(item.uri) {
        mutableLongStateOf(AutoZoom.DEFAULT_HOLD_MS)
    }
    var manualX by remember(item.uri) { mutableFloatStateOf(0.5f) }
    var manualY by remember(item.uri) { mutableFloatStateOf(0.5f) }
    var newTag by remember(item.uri) { mutableStateOf("") }
    var mergeWith by remember(item.uri) { mutableStateOf<RecordingItem?>(null) }

    // Probe duration if MediaStore did not provide one, and load bookmarks.
    LaunchedEffect(item.uri) {
        prepared = false
        isPlaying = false
        positionMs = 0
        bookmarks = withContext(Dispatchers.IO) {
            BookmarkStore.list(context, item.name)
        }
        segments = withContext(Dispatchers.IO) {
            SmartStore.loadTranscript(context, item.name)
        }
        smartMeta = withContext(Dispatchers.IO) {
            SmartStore.loadMeta(context, item.name)
        }
        tapEvents = withContext(Dispatchers.IO) {
            TapEventStore.loadForRecording(context, item.name, item.dateAddedSec)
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
        exportCancelled = false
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
                    OutlinedButton(onClick = { exportCancelled = true }) {
                        Text("Cancel export")
                    }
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


        // ---- V4 smart: chapters, transcript, tags, crop, silence trim ----
        Card(
            colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Smart (V4)", fontWeight = FontWeight.Bold, fontSize = 16.sp)

                val chapters: List<Chapter> = smartMeta.chapters.ifEmpty {
                    if (durationMs > 0) ChapterHeuristic.chapters(
                        segments, smartMeta.energy, durationMs)
                    else emptyList()
                }
                Text("Chapters & highlights", fontWeight = FontWeight.SemiBold)
                if (chapters.isEmpty()) {
                    Text("No chapters yet — record with captions / smart " +
                        "analysis on, or a longer recording with pauses.",
                        color = LeklaroColors.Muted, fontSize = 13.sp)
                } else {
                    for (chapter in chapters) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { seekTo(chapter.atMs) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("${Format.duration(chapter.atMs)}  " +
                                    (if (chapter.kind == "highlight") "🔥 " else "📑 ") +
                                    chapter.title, color = LeklaroColors.Cyan)
                            }
                            TextButton(onClick = {
                                scope.launch {
                                    bookmarks = withContext(Dispatchers.IO) {
                                        BookmarkStore.add(context, item.name,
                                            chapter.atMs, chapter.title)
                                    }
                                    status = "Added chapter as bookmark."
                                    statusIsError = false
                                }
                            }) { Text("🔖") }
                        }
                    }
                }

                Text("Transcript", fontWeight = FontWeight.SemiBold)
                if (segments.isEmpty()) {
                    Text("No transcript. Enable Settings → Smart features → " +
                        "Live captions and record with microphone audio.",
                        color = LeklaroColors.Muted, fontSize = 13.sp)
                } else {
                    for (segment in segments.take(200)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { seekTo(segment.startMs) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("${Format.duration(segment.startMs)}  " +
                                    segment.text, color = LeklaroColors.Cyan)
                            }
                            TextButton(onClick = { editingSegment = segment }) {
                                Text("✎")
                            }
                        }
                    }
                    if (segments.size > 200) {
                        Text("… ${segments.size - 200} more segments",
                            color = LeklaroColors.Muted, fontSize = 12.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                try {
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT,
                                            item.name.removeSuffix(".mp4") + ".srt")
                                        putExtra(Intent.EXTRA_TEXT,
                                            TranscriptCodec.toSrt(segments))
                                    }
                                    context.startActivity(Intent.createChooser(
                                        send, "Share SRT subtitles"))
                                } catch (t: Throwable) {
                                    status = "Could not share SRT: ${t.message}"
                                    statusIsError = true
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Share SRT") }
                        OutlinedButton(
                            onClick = {
                                try {
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT,
                                            item.name.removeSuffix(".mp4") + " transcript")
                                        putExtra(Intent.EXTRA_TEXT,
                                            TranscriptCodec.toPlainText(segments))
                                    }
                                    context.startActivity(Intent.createChooser(
                                        send, "Share transcript"))
                                } catch (t: Throwable) {
                                    status = "Could not share transcript: ${t.message}"
                                    statusIsError = true
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Share TXT") }
                    }
                }

                Text("Tags", fontWeight = FontWeight.SemiBold)
                if (smartMeta.tags.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (tag in smartMeta.tags.take(8)) {
                            FilterChip(
                                selected = true,
                                onClick = {
                                    val updated = smartMeta.tags - tag
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            SmartStore.updateTags(context, item.name, updated)
                                        }
                                        smartMeta = smartMeta.copy(tags = updated)
                                    }
                                },
                                label = { Text("#$tag ✕") },
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newTag, onValueChange = { newTag = it },
                        label = { Text("Add tag") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        enabled = newTag.isNotBlank(),
                        onClick = {
                            val tag = newTag.trim().lowercase().removePrefix("#")
                            val updated = (smartMeta.tags + tag).distinct()
                            newTag = ""
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    SmartStore.updateTags(context, item.name, updated)
                                }
                                smartMeta = smartMeta.copy(tags = updated)
                            }
                        },
                    ) { Text("Add") }
                }

                Text("Crop / resize export (transcode)", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (aspect in CropAspect.entries) {
                        FilterChip(
                            selected = cropAspect == aspect,
                            onClick = { cropAspect = aspect },
                            label = { Text(aspect.label) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((label, edge) in listOf("Full" to 0, "720" to 720, "480" to 480)) {
                        FilterChip(
                            selected = cropMaxEdge == edge,
                            onClick = { cropMaxEdge = edge },
                            label = { Text(label) },
                        )
                    }
                }
                Button(
                    enabled = !busy,
                    onClick = {
                        val aspect = cropAspect
                        val edge = cropMaxEdge
                        val outName = item.name.removeSuffix(".mp4") +
                            "_" + aspect.label.replace(":", "x") +
                            (if (edge > 0) "_$edge" else "") + ".mp4"
                        runExport(
                            workingMessage = "Transcoding crop/resize…",
                            successMessage = "Saved $outName to Movies/ScreenRecorder.",
                        ) { onProgress ->
                            Transcode.cropResize(
                                context, item.uri, aspect, edge, outName,
                                onProgress, isCancelled = { exportCancelled })
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Export cropped/resized copy") }

                OutlinedButton(
                    enabled = !busy && durationMs > 0 &&
                        (segments.isNotEmpty() || smartMeta.energy.isNotEmpty()),
                    onClick = {
                        val remove = ChapterHeuristic.silenceRanges(
                            segments, smartMeta.energy, durationMs)
                        val keep = ChapterHeuristic.keepRanges(durationMs, remove)
                        if (remove.isEmpty() || keep.isEmpty()) {
                            status = "No long silences detected to remove."
                            statusIsError = false
                        } else {
                            val outName = item.name.removeSuffix(".mp4") +
                                "_nosilence.mp4"
                            runExport(
                                workingMessage = "Removing ${remove.size} silence(s)…",
                                successMessage = "Saved $outName to Movies/ScreenRecorder.",
                            ) { onProgress ->
                                Transcode.silenceTrim(
                                    context, item.uri, keep, outName,
                                    onProgress, isCancelled = { exportCancelled })
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("🔇 Export without long silences") }
            }
        }

        // ---- Auto-zoom on taps ----
        Card(
            colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Auto-zoom on taps", fontWeight = FontWeight.Bold,
                    fontSize = 16.sp)
                Text(
                    "Export a copy that smoothly zooms into each tap (and " +
                        "manual keyframe), holds, then zooms back out. " +
                        "Nearby taps pan instead of zooming out and in. " +
                        "The preview above does not show the zoom; the " +
                        "original is kept.",
                    color = LeklaroColors.Muted, fontSize = 13.sp,
                )

                if (tapEvents.isEmpty() && manualKeyframes.isEmpty()) {
                    Text(
                        "No tap markers for this recording. Enable the " +
                            "touch indicator before recording (Settings " +
                            "→ touch indicator, plus the accessibility " +
                            "service) so taps are captured — or add " +
                            "manual keyframes below.",
                        color = LeklaroColors.Muted, fontSize = 13.sp,
                    )
                } else {
                    Text(
                        "${tapEvents.size} tap marker(s), " +
                            "${manualKeyframes.size} manual keyframe(s). " +
                            "Tap one to seek.",
                        color = LeklaroColors.Muted, fontSize = 13.sp,
                    )
                    for (tap in tapEvents.take(50)) {
                        TextButton(onClick = { seekTo(tap.timeMs) }) {
                            Text(
                                "👆 ${Format.duration(tap.timeMs)}  " +
                                    "x ${(tap.xNorm * 100).toInt()}% · " +
                                    "y ${(tap.yNorm * 100).toInt()}%",
                                color = LeklaroColors.Cyan,
                            )
                        }
                    }
                    if (tapEvents.size > 50) {
                        Text("… ${tapEvents.size - 50} more tap markers",
                            color = LeklaroColors.Muted, fontSize = 12.sp)
                    }
                }

                Text("Zoom level", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (level in AutoZoom.ZOOM_LEVELS) {
                        FilterChip(
                            selected = zoomLevel == level,
                            onClick = { zoomLevel = level },
                            label = { Text("${level}×") },
                        )
                    }
                }
                Text("Hold at each tap", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((label, hold) in listOf(
                        "0.6s" to 600L, "0.9s" to 900L,
                        "1.5s" to 1_500L, "2.5s" to 2_500L,
                    )) {
                        FilterChip(
                            selected = zoomHoldMs == hold,
                            onClick = { zoomHoldMs = hold },
                            label = { Text(label) },
                        )
                    }
                }

                Text("Manual keyframe position", fontWeight = FontWeight.SemiBold)
                // 3x3 quick-pick grid, then fine X/Y sliders.
                for ((rowY, rowLabels) in listOf(
                    0.25f to listOf("↖", "↑", "↗"),
                    0.5f to listOf("←", "●", "→"),
                    0.75f to listOf("↙", "↓", "↘"),
                )) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((colX, label) in listOf(0.25f, 0.5f, 0.75f)
                            .zip(rowLabels)) {
                            FilterChip(
                                selected = manualX == colX && manualY == rowY,
                                onClick = { manualX = colX; manualY = rowY },
                                label = { Text(label) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                Text("X ${(manualX * 100).toInt()}%",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
                Slider(
                    value = manualX,
                    onValueChange = { manualX = it },
                    valueRange = 0f..1f,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Y ${(manualY * 100).toInt()}%",
                    color = LeklaroColors.Muted, fontSize = 13.sp)
                Slider(
                    value = manualY,
                    onValueChange = { manualY = it },
                    valueRange = 0f..1f,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        val keyframe = ZoomKeyframe(
                            timeMs = positionMs,
                            centerX = manualX,
                            centerY = manualY,
                            zoom = zoomLevel,
                            holdMs = zoomHoldMs,
                            source = ZoomKeyframeSource.MANUAL,
                        )
                        // One manual keyframe per moment: re-adding at
                        // the same playhead replaces the old one.
                        manualKeyframes = (manualKeyframes.filter {
                            it.timeMs != keyframe.timeMs
                        } + keyframe).sortedBy { it.timeMs }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("＋ Add keyframe at ${Format.duration(positionMs)}")
                }
                for (keyframe in manualKeyframes) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = { seekTo(keyframe.timeMs) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                "🎯 ${Format.duration(keyframe.timeMs)}  " +
                                    "x ${(keyframe.centerX * 100).toInt()}% · " +
                                    "y ${(keyframe.centerY * 100).toInt()}% · " +
                                    "${keyframe.zoom}×",
                                color = LeklaroColors.Cyan,
                            )
                        }
                        TextButton(onClick = {
                            manualKeyframes =
                                manualKeyframes.filter { it !== keyframe }
                        }) {
                            Text("✕", color = LeklaroColors.RecordRed)
                        }
                    }
                }
                if (manualKeyframes.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = { manualKeyframes = emptyList() }) {
                            Text("Clear manual keyframes")
                        }
                        Text(
                            "Manual keyframes are kept for this editing " +
                                "session only.",
                            color = LeklaroColors.Muted, fontSize = 12.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Button(
                    enabled = !busy &&
                        (tapEvents.isNotEmpty() || manualKeyframes.isNotEmpty()),
                    onClick = {
                        val plan = AutoZoom.plan(
                            taps = tapEvents,
                            manual = manualKeyframes,
                            zoom = zoomLevel,
                            holdMs = zoomHoldMs,
                        )
                        val outName = item.name.removeSuffix(".mp4") +
                            "_autozoom.mp4"
                        runExport(
                            workingMessage = "Exporting auto-zoom copy…",
                            successMessage =
                                "Saved $outName to Movies/ScreenRecorder.",
                        ) { onProgress ->
                            Transcode.autoZoom(
                                context, item.uri, plan, outName,
                                onProgress = onProgress,
                                isCancelled = { exportCancelled })
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("🔍 Export auto-zoom copy") }

                if (busy) {
                    if (progress > 0f) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    OutlinedButton(onClick = { exportCancelled = true }) {
                        Text("Cancel export")
                    }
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

    editingSegment?.let { segment ->
        var edited by remember(segment) { mutableStateOf(segment.text) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { editingSegment = null },
            title = { Text("Edit caption at ${Format.duration(segment.startMs)}") },
            text = {
                OutlinedTextField(
                    value = edited, onValueChange = { edited = it },
                    label = { Text("Text") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val updated = segments.map {
                        if (it === segment || (it.startMs == segment.startMs &&
                                it.endMs == segment.endMs)) it.copy(text = edited.trim())
                        else it
                    }.filter { it.text.isNotBlank() }
                    editingSegment = null
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            SmartStore.saveTranscript(context, item.name, updated)
                        }
                        segments = updated
                    }
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { editingSegment = null }) { Text("Cancel") }
            },
        )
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
