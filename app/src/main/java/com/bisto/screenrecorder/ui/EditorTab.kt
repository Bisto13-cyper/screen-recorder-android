package com.bisto.screenrecorder.ui

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.provider.OpenableColumns
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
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
import com.bisto.screenrecorder.editor.AudioWaveform
import com.bisto.screenrecorder.editor.AutoZoom
import com.bisto.screenrecorder.editor.CaptionSize
import com.bisto.screenrecorder.editor.CaptionStyle
import com.bisto.screenrecorder.editor.CropAspect
import com.bisto.screenrecorder.editor.DraftStore
import com.bisto.screenrecorder.editor.EditOps
import com.bisto.screenrecorder.editor.EditSession
import com.bisto.screenrecorder.editor.ExportPreset
import com.bisto.screenrecorder.editor.ExportPresets
import com.bisto.screenrecorder.editor.FilterPreset
import com.bisto.screenrecorder.editor.TextOverlay
import com.bisto.screenrecorder.editor.TimelineThumb
import com.bisto.screenrecorder.editor.TimelineThumbnails
import com.bisto.screenrecorder.editor.Transcode
import com.bisto.screenrecorder.editor.UndoStack
import com.bisto.screenrecorder.editor.ZoomKeyframe
import com.bisto.screenrecorder.editor.ZoomKeyframeSource
import com.bisto.screenrecorder.editor.VideoEditor
import com.bisto.screenrecorder.editor.VideoEditorPro
import com.bisto.screenrecorder.library.RecordingsRepository
import com.bisto.screenrecorder.library.RecordingItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EditorTab(
    item: RecordingItem,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Accent/semantic colours that stay readable on light surfaces
    // (the raw Leklaro cyan/amber/green are tuned for navy panels).
    // Card/surface colours come from MaterialTheme.colorScheme below.
    val isDarkTheme = LocalUiPrefs.current.theme.isDark
    val editorAccent =
        if (isDarkTheme) LeklaroColors.Cyan else LeklaroColors.DeepBlue
    val editorWarning =
        if (isDarkTheme) LeklaroColors.Warning else Color(0xFFB45309)
    val editorSuccess =
        if (isDarkTheme) LeklaroColors.Success else Color(0xFF047857)
    val editorError = MaterialTheme.colorScheme.error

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
    // Transcript (+ smart meta) finished loading; caption burn-in
    // export must wait for this or it exports without captions.
    var segmentsLoaded by remember(item.uri) { mutableStateOf(false) }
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

    // ---- 1.5.0 editor efficiency: session, undo, timeline, draft ----
    val undoStack = remember(item.uri) { UndoStack(EditSession()) }
    var session by remember(item.uri) { mutableStateOf(EditSession()) }
    var draftLoaded by remember(item.uri) { mutableStateOf(false) }
    var thumbs by remember(item.uri) {
        mutableStateOf<List<TimelineThumb>>(emptyList())
    }
    var thumbBitmaps by remember(item.uri) {
        mutableStateOf<Map<Long, Bitmap>>(emptyMap())
    }
    var waveform by remember(item.uri) { mutableStateOf<FloatArray?>(null) }
    var waveformLoaded by remember(item.uri) { mutableStateOf(false) }
    var timelineStarted by remember(item.uri) { mutableStateOf(false) }
    var timelineCancelled by remember(item.uri) { mutableStateOf(false) }
    var lastScrubSeekAt by remember { mutableLongStateOf(0L) }
    // Text overlay composer.
    var overlayText by remember(item.uri) { mutableStateOf("") }
    var overlayY by remember(item.uri) { mutableFloatStateOf(0.15f) }
    var overlayDurationMs by remember(item.uri) { mutableLongStateOf(3_000L) }
    var editingOverlayId by remember(item.uri) { mutableStateOf<Long?>(null) }
    // Music volume slider locals (committed to the session on release).
    var musicVolLocal by remember(item.uri) { mutableFloatStateOf(0.5f) }
    var originalVolLocal by remember(item.uri) { mutableFloatStateOf(1f) }
    // Batch export queue selection.
    var batchSelection by remember(item.uri) {
        mutableStateOf(setOf(ExportPreset.WHATSAPP, ExportPreset.SHORTS))
    }

    // Draft save/clear intents run through one mutex on a scope that
    // outlives composition, so a clear can never be overtaken by an
    // in-flight autosave and dispose can flush the latest edit.
    val draftMutex = remember(item.uri) { Mutex() }
    val draftScope = remember(item.uri) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    fun applyEdit(next: EditSession) {
        // Never edit on top of the empty starting session before the
        // saved draft has loaded — the load would overwrite the edit
        // (or the autosave would wipe the draft).
        if (!draftLoaded) return
        session = undoStack.push(next)
    }

    // Music / voiceover picker (SAF). Persistable read permission so the
    // autosaved draft can still open the file in a later session.
    val pickMusic = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) {
            // Some providers do not offer persistable grants; the URI
            // still works for this session's export.
        }
        var name = "audio"
        try {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    name = cursor.getString(0) ?: name
                }
            }
        } catch (_: Throwable) {
        }
        applyEdit(EditOps.setMusic(undoStack.current, uri.toString(), name))
        status = "Music/voiceover: $name (mixed on export)."
        statusIsError = false
    }

    // Load the edit draft FIRST (edit/export controls stay gated on
    // draftLoaded until then), then the transcript, then the rest.
    LaunchedEffect(item.uri) {
        prepared = false
        isPlaying = false
        positionMs = 0
        val draft = withContext(Dispatchers.IO) {
            DraftStore.load(context, item.name)
        }
        if (draft != null && draft != EditSession()) {
            session = undoStack.reset(draft)
            status = "Restored autosaved edit draft."
            statusIsError = false
        }
        draftLoaded = true
        segments = withContext(Dispatchers.IO) {
            SmartStore.loadTranscript(context, item.name)
        }
        smartMeta = withContext(Dispatchers.IO) {
            SmartStore.loadMeta(context, item.name)
        }
        segmentsLoaded = true
        bookmarks = withContext(Dispatchers.IO) {
            BookmarkStore.list(context, item.name)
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

    // Timeline thumbnails + waveform: extracted once (cached in
    // cacheDir), filled in progressively as each thumb lands.
    LaunchedEffect(durationMs) {
        if (durationMs <= 0 || timelineStarted) return@LaunchedEffect
        timelineStarted = true
        val duration = durationMs
        launch(Dispatchers.IO) {
            TimelineThumbnails.load(
                context, item.uri, item.name, duration,
                isCancelled = { timelineCancelled },
            ) { thumb ->
                val bitmap = TimelineThumbnails.decode(thumb.file)
                scope.launch(Dispatchers.Main) {
                    thumbs = (thumbs.filter { it.timeMs != thumb.timeMs } +
                        thumb).sortedBy { it.timeMs }
                    if (bitmap != null) {
                        thumbBitmaps = thumbBitmaps + (thumb.timeMs to bitmap)
                    }
                }
            }
        }
        launch(Dispatchers.IO) {
            val peaks = AudioWaveform.peaks(
                context, item.uri, item.name, duration,
                isCancelled = { timelineCancelled })
            scope.launch(Dispatchers.Main) {
                waveform = peaks
                waveformLoaded = true
            }
        }
    }

    // Draft autosave: debounced, only after the initial draft load so
    // opening the editor can never wipe a saved draft with the empty
    // starting session.
    LaunchedEffect(session, draftLoaded) {
        if (!draftLoaded) return@LaunchedEffect
        delay(800)
        val toSave = session
        draftMutex.withLock {
            withContext(Dispatchers.IO) {
                if (toSave == EditSession()) {
                    DraftStore.clear(context, item.name)
                } else {
                    DraftStore.save(context, item.name, toSave)
                }
            }
        }
    }

    // Flush the latest edit on dispose (leaving inside the 800 ms
    // debounce used to lose it). draftScope outlives composition;
    // the mutex keeps the flush ordered against autosave/clear.
    val latestSession by rememberUpdatedState(session)
    val latestDraftLoaded by rememberUpdatedState(draftLoaded)
    DisposableEffect(item.uri) {
        onDispose {
            if (latestDraftLoaded) {
                val toSave = latestSession
                draftScope.launch {
                    draftMutex.withLock {
                        if (toSave == EditSession()) {
                            DraftStore.clear(context, item.name)
                        } else {
                            DraftStore.save(context, item.name, toSave)
                        }
                    }
                }
            }
        }
    }

    // Keep the trim slider and volume sliders in sync with the session
    // (undo/redo/draft restore move them; dragging commits on release).
    LaunchedEffect(session.trimStartMs, session.trimEndMs, durationMs) {
        if (durationMs > 0) {
            val window = session.trimWindow(durationMs)
            trimRange = (window.first / 1000f)..(window.last / 1000f)
            trimInitialized = true
        }
    }
    LaunchedEffect(session.musicVolume, session.originalVolume) {
        musicVolLocal = session.musicVolume
        originalVolLocal = session.originalVolume
    }

    DisposableEffect(item.uri) {
        onDispose { timelineCancelled = true }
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
        if (!draftLoaded) {
            status = "Loading edit draft — try again in a moment."
            statusIsError = false
            return
        }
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

        if (!draftLoaded) {
            Text("Loading edit draft…",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp)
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
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                enabled = prepared,
                onClick = { seekTo(positionMs - 5_000) },
            ) { Text("-5s") }
            OutlinedButton(
                enabled = prepared,
                onClick = { seekTo(positionMs + 5_000) },
            ) { Text("+5s") }
        }

        // Fast scrub: seek live while dragging (throttled so the player
        // is not flooded), with the nearest timeline thumbnail and the
        // preview time shown above the slider.
        if (scrubbing) {
            val nearest = thumbs.minByOrNull {
                kotlin.math.abs(it.timeMs - positionMs)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                nearest?.let { thumb ->
                    thumbBitmaps[thumb.timeMs]?.let { bitmap ->
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(width = 96.dp, height = 54.dp)
                                .border(1.dp, editorAccent),
                        )
                    }
                }
                Text(
                    Format.duration(positionMs),
                    fontWeight = FontWeight.Bold,
                    color = editorAccent,
                )
            }
        }
        Slider(
            value = positionMs.toFloat(),
            onValueChange = { value ->
                scrubbing = true
                positionMs = value.toLong()
                val now = System.currentTimeMillis()
                if (now - lastScrubSeekAt >= 90) {
                    lastScrubSeekAt = now
                    try {
                        videoView?.seekTo(value.toInt())
                    } catch (_: Throwable) {
                        // Preview seek is best-effort while scrubbing.
                    }
                }
            },
            onValueChangeFinished = {
                scrubbing = false
                seekTo(positionMs)
            },
            valueRange = 0f..durationMs.coerceAtLeast(1).toFloat(),
            enabled = prepared && durationMs > 0,
            modifier = Modifier.fillMaxWidth(),
        )


        // ---- 1.5.0 timeline: thumbnails, waveform, split/ripple, undo ----
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Timeline", fontWeight = FontWeight.Bold,
                        fontSize = 16.sp, modifier = Modifier.weight(1f))
                    OutlinedButton(
                        enabled = draftLoaded && undoStack.canUndo,
                        onClick = { session = undoStack.undo() },
                    ) { Text("↩ Undo") }
                    OutlinedButton(
                        enabled = draftLoaded && undoStack.canRedo,
                        onClick = { session = undoStack.redo() },
                    ) { Text("↪ Redo") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = draftLoaded && durationMs > 0,
                        onClick = {
                            val next = EditOps.addSplit(
                                session, positionMs, durationMs)
                            if (next == session) {
                                status = "Too close to an edge or another " +
                                    "split to split here."
                                statusIsError = false
                            } else {
                                applyEdit(next)
                                status = "Split at " +
                                    Format.duration(positionMs) + "."
                                statusIsError = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("✂ Split at playhead") }
                    OutlinedButton(
                        enabled = draftLoaded && durationMs > 0,
                        onClick = {
                            val next = EditOps.rippleDeleteSegmentAt(
                                session, positionMs, durationMs)
                            if (next == session) {
                                status = "Nothing to ripple-delete here " +
                                    "(split first; the last segment stays)."
                                statusIsError = false
                            } else {
                                applyEdit(next)
                                status = "Segment ripple-deleted; the rest " +
                                    "joins up on export."
                                statusIsError = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Ripple-delete segment") }
                }

                if (thumbs.isEmpty()) {
                    Text(
                        if (durationMs > 0) "Extracting timeline thumbnails…"
                        else "Timeline appears once the duration is known.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                } else {
                    val nearestThumb = thumbs.minByOrNull {
                        kotlin.math.abs(it.timeMs - positionMs)
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(thumbs, key = { it.timeMs }) { thumb ->
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(
                                    Modifier.size(width = 64.dp, height = 40.dp)
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .border(
                                            if (thumb == nearestThumb) 2.dp
                                            else 1.dp,
                                            if (thumb == nearestThumb)
                                                editorAccent
                                            else MaterialTheme.colorScheme.outline)
                                        .clickable { seekTo(thumb.timeMs) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val bitmap = thumbBitmaps[thumb.timeMs]
                                    if (bitmap != null) {
                                        Image(
                                            bitmap = bitmap.asImageBitmap(),
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        Text("…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Text(Format.duration(thumb.timeMs),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
                            }
                        }
                    }
                }

                val peaks = waveform
                val playheadColor = MaterialTheme.colorScheme.onSurface
                val waveformIdleColor =
                    MaterialTheme.colorScheme.onSurfaceVariant
                if (peaks != null && durationMs > 0) {
                    Canvas(
                        Modifier.fillMaxWidth().height(56.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .pointerInput(durationMs) {
                                detectTapGestures { offset ->
                                    val fraction = (offset.x / size.width)
                                        .coerceIn(0f, 1f)
                                    seekTo((fraction * durationMs).toLong())
                                }
                            }
                            .pointerInput(durationMs) {
                                detectHorizontalDragGestures { change, _ ->
                                    val fraction = (change.position.x / size.width)
                                        .coerceIn(0f, 1f)
                                    scrubbing = true
                                    positionMs = (fraction * durationMs).toLong()
                                    seekTo(positionMs)
                                    scrubbing = false
                                }
                            },
                    ) {
                        val barWidth = size.width / peaks.size
                        peaks.forEachIndexed { index, peak ->
                            val barHeight = (peak * size.height)
                                .coerceAtLeast(2f)
                            val centreMs = (index + 0.5f) / peaks.size *
                                durationMs
                            val deleted = session.deletedRanges.any {
                                centreMs >= it.startMs &&
                                    centreMs < it.endMs
                            }
                            drawRect(
                                color = when {
                                    deleted -> editorError
                                    centreMs <= positionMs -> editorAccent
                                    else -> waveformIdleColor
                                },
                                topLeft = Offset(
                                    index * barWidth,
                                    (size.height - barHeight) / 2f),
                                size = Size(
                                    (barWidth - 1f).coerceAtLeast(1f),
                                    barHeight),
                            )
                        }
                        for (split in session.splitPointsMs) {
                            val x = split.toFloat() / durationMs * size.width
                            drawLine(
                                color = editorWarning,
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = 2f,
                            )
                        }
                        val playheadX = positionMs.toFloat() / durationMs *
                            size.width
                        drawLine(
                            color = playheadColor,
                            start = Offset(playheadX, 0f),
                            end = Offset(playheadX, size.height),
                            strokeWidth = 2f,
                        )
                    }
                    Text("Tap or drag the waveform to seek. Red = " +
                        "ripple-deleted, yellow = split points.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                } else {
                    Text(
                        if (waveformLoaded) "No audio waveform for this recording."
                        else "Decoding audio waveform…",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                }

                if (durationMs > 0) {
                    val segmentsNow = session.segments(durationMs)
                    Text("Segments (${segmentsNow.size})",
                        fontWeight = FontWeight.SemiBold)
                    for ((index, segment) in segmentsNow.withIndex()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { seekTo(segment.startMs) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    "${index + 1}. " +
                                        "${Format.duration(segment.startMs)}–" +
                                        "${Format.duration(segment.endMs)}" +
                                        when {
                                            segment.deleted -> "  (deleted)"
                                            segment.partiallyDeleted ->
                                                "  (partly deleted)"
                                            else -> ""
                                        },
                                    color = if (segment.deleted)
                                        editorError
                                    else editorAccent,
                                )
                            }
                            if (segment.deleted || segment.partiallyDeleted) {
                                TextButton(
                                    enabled = draftLoaded,
                                    onClick = {
                                        applyEdit(EditOps.restoreSegmentAt(
                                            session, segment.startMs,
                                            durationMs))
                                    },
                                ) { Text("Restore") }
                            }
                            if (!segment.deleted && segmentsNow.size > 1) {
                                TextButton(
                                    enabled = draftLoaded,
                                    onClick = {
                                        applyEdit(
                                            EditOps.rippleDeleteSegmentAt(
                                                session, segment.startMs,
                                                durationMs))
                                    },
                                ) {
                                    Text("Delete", color = editorError)
                                }
                            }
                        }
                    }
                    for (split in session.splitPointsMs) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("✂ ${Format.duration(split)}",
                                color = editorWarning,
                                fontSize = 13.sp,
                                modifier = Modifier.weight(1f))
                            TextButton(
                                enabled = draftLoaded,
                                onClick = {
                                    applyEdit(EditOps.removeSplit(
                                        session, split))
                                },
                            ) { Text("Remove split") }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Edit draft autosaves for this recording.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                        modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = draftLoaded,
                        onClick = {
                            session = undoStack.reset(EditSession())
                            // Same mutex as autosave: an in-flight save
                            // of the old session finishes first, then
                            // this clear wins (no resurrection).
                            draftScope.launch {
                                draftMutex.withLock {
                                    DraftStore.clear(context, item.name)
                                }
                            }
                            status = "Draft and edits cleared."
                            statusIsError = false
                        },
                    ) { Text("Clear draft & edits") }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface),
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                    )
                    RangeSlider(
                        enabled = draftLoaded,
                        value = trimRange,
                        onValueChange = { trimRange = it },
                        onValueChangeFinished = {
                            applyEdit(EditOps.setTrim(
                                session,
                                (trimRange.start * 1000).toLong(),
                                (trimRange.endInclusive * 1000).toLong(),
                                durationMs))
                        },
                        valueRange = 0f..(durationMs / 1000f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Lossless copy: the clip starts at the keyframe at or " +
                            "just before the start point, so it may begin a " +
                            "second or so earlier. The original is kept.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                    )
                } else {
                    Text(
                        "Duration unknown, so trimming is unavailable for this file.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Button(
                    enabled = draftLoaded && !busy && durationMs > 0,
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
                        enabled = draftLoaded && !busy,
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
                        enabled = draftLoaded && !busy,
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
                        color = if (statusIsError) editorError
                                else editorSuccess,
                        fontSize = 13.sp,
                    )
                }
            }
        }


        // ---- V3 editor pro: split / speed / GIF / merge ----
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Editor pro", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                OutlinedButton(
                    enabled = draftLoaded && !busy && durationMs > 0,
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (speed in listOf(0.5f, 1.5f, 2.0f)) {
                        OutlinedButton(
                            enabled = draftLoaded && !busy,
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
                    enabled = draftLoaded && !busy && durationMs > 0,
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                if (mergeCandidates.isEmpty()) {
                    Text("No other recordings to merge with.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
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
                                        editorAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Button(
                        enabled = draftLoaded && !busy && mergeWith != null,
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
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface),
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                } else {
                    for (chapter in chapters) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { seekTo(chapter.atMs) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("${Format.duration(chapter.atMs)}  " +
                                    (if (chapter.kind == "highlight") "🔥 " else "📑 ") +
                                    chapter.title, color = editorAccent)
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                } else {
                    for (segment in segments.take(200)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { seekTo(segment.startMs) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("${Format.duration(segment.startMs)}  " +
                                    segment.text, color = editorAccent)
                            }
                            TextButton(onClick = { editingSegment = segment }) {
                                Text("✎")
                            }
                        }
                    }
                    if (segments.size > 200) {
                        Text("… ${segments.size - 200} more segments",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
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
                    enabled = draftLoaded && !busy,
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
                    enabled = draftLoaded && segmentsLoaded && !busy &&
                        durationMs > 0 &&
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
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface),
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                )

                if (tapEvents.isEmpty() && manualKeyframes.isEmpty()) {
                    Text(
                        "No tap markers for this recording. Enable the " +
                            "touch indicator before recording (Settings " +
                            "→ touch indicator, plus the accessibility " +
                            "service) so taps are captured — or add " +
                            "manual keyframes below.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                    )
                } else {
                    Text(
                        "${tapEvents.size} tap marker(s), " +
                            "${manualKeyframes.size} manual keyframe(s). " +
                            "Tap one to seek.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                    )
                    for (tap in tapEvents.take(50)) {
                        TextButton(onClick = { seekTo(tap.timeMs) }) {
                            Text(
                                "👆 ${Format.duration(tap.timeMs)}  " +
                                    "x ${(tap.xNorm * 100).toInt()}% · " +
                                    "y ${(tap.yNorm * 100).toInt()}%",
                                color = editorAccent,
                            )
                        }
                    }
                    if (tapEvents.size > 50) {
                        Text("… ${tapEvents.size - 50} more tap markers",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Slider(
                    value = manualX,
                    onValueChange = { manualX = it },
                    valueRange = 0f..1f,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Y ${(manualY * 100).toInt()}%",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Slider(
                    value = manualY,
                    onValueChange = { manualY = it },
                    valueRange = 0f..1f,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    enabled = draftLoaded && !busy,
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
                                color = editorAccent,
                            )
                        }
                        TextButton(onClick = {
                            manualKeyframes =
                                manualKeyframes.filter { it !== keyframe }
                        }) {
                            Text("✕", color = editorError)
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
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Button(
                    enabled = draftLoaded && !busy &&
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


        // ---- 1.5.0 effects: filter, caption burn-in, text, music ----
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Effects", fontWeight = FontWeight.Bold, fontSize = 16.sp)

                Text("Filter (applied on export)", fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (filter in FilterPreset.entries) {
                        FilterChip(
                            enabled = draftLoaded,
                            selected = session.filter == filter,
                            onClick = {
                                applyEdit(EditOps.setFilter(session, filter))
                            },
                            label = { Text(filter.label) },
                        )
                    }
                }

                Text("Caption burn-in", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        enabled = draftLoaded,
                        selected = session.caption.enabled,
                        onClick = {
                            applyEdit(EditOps.setCaption(session,
                                session.caption.copy(
                                    enabled = !session.caption.enabled)))
                        },
                        label = { Text("Burn captions into export") },
                    )
                    FilterChip(
                        enabled = draftLoaded,
                        selected = !session.caption.atBottom,
                        onClick = {
                            applyEdit(EditOps.setCaption(session,
                                session.caption.copy(
                                    atBottom = !session.caption.atBottom)))
                        },
                        label = { Text(
                            if (session.caption.atBottom) "Bottom" else "Top") },
                    )
                }
                if (session.caption.enabled && !segmentsLoaded) {
                    Text("Loading transcript…",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp)
                } else if (session.caption.enabled && segments.isEmpty()) {
                    Text("No transcript for this recording yet, so there " +
                        "are no captions to burn in.",
                        color = editorWarning, fontSize = 13.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (size in CaptionSize.entries) {
                        FilterChip(
                            enabled = draftLoaded,
                            selected = session.caption.size == size,
                            onClick = {
                                applyEdit(EditOps.setCaption(session,
                                    session.caption.copy(size = size)))
                            },
                            label = { Text("Size ${size.label}") },
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((label, argb) in CaptionStyle.TEXT_COLORS) {
                        FilterChip(
                            enabled = draftLoaded,
                            selected = session.caption.textColorArgb == argb,
                            onClick = {
                                applyEdit(EditOps.setCaption(session,
                                    session.caption.copy(textColorArgb = argb)))
                            },
                            label = { Text("Text $label") },
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((label, argb) in CaptionStyle.BACKGROUND_COLORS) {
                        FilterChip(
                            enabled = draftLoaded,
                            selected = session.caption.backgroundArgb == argb,
                            onClick = {
                                applyEdit(EditOps.setCaption(session,
                                    session.caption.copy(backgroundArgb = argb)))
                            },
                            label = { Text("Bg $label") },
                        )
                    }
                }

                Text("Text overlay", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    enabled = draftLoaded,
                    value = overlayText,
                    onValueChange = { overlayText = it },
                    label = { Text("Overlay text") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((label, y) in listOf(
                        "Top" to 0.15f, "Centre" to 0.5f, "Bottom" to 0.85f)) {
                        FilterChip(
                            enabled = draftLoaded,
                            selected = overlayY == y,
                            onClick = { overlayY = y },
                            label = { Text(label) },
                        )
                    }
                    for ((label, dur) in listOf(
                        "3s" to 3_000L, "5s" to 5_000L, "To end" to 0L)) {
                        FilterChip(
                            enabled = draftLoaded,
                            selected = overlayDurationMs == dur,
                            onClick = { overlayDurationMs = dur },
                            label = { Text(label) },
                        )
                    }
                }
                Button(
                    enabled = draftLoaded && overlayText.isNotBlank(),
                    onClick = {
                        val startMs = positionMs
                        val endMs = if (overlayDurationMs <= 0) 0L
                            else startMs + overlayDurationMs
                        val editingId = editingOverlayId
                        if (editingId != null) {
                            val existing = session.texts
                                .firstOrNull { it.id == editingId }
                            if (existing != null) {
                                applyEdit(EditOps.updateText(session,
                                    existing.copy(
                                        text = overlayText.trim(),
                                        yNorm = overlayY,
                                        startMs = startMs, endMs = endMs)))
                            }
                            editingOverlayId = null
                        } else {
                            applyEdit(EditOps.addText(session, TextOverlay(
                                id = System.currentTimeMillis(),
                                text = overlayText.trim(),
                                xNorm = 0.5f, yNorm = overlayY,
                                startMs = startMs, endMs = endMs)))
                        }
                        overlayText = ""
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (editingOverlayId != null)
                        "Save overlay at ${Format.duration(positionMs)}"
                    else "Add overlay at ${Format.duration(positionMs)}")
                }
                for (overlay in session.texts) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = { seekTo(overlay.startMs) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                "T ${Format.duration(overlay.startMs)}  " +
                                    overlay.text,
                                color = editorAccent, maxLines = 1)
                        }
                        TextButton(
                            enabled = draftLoaded,
                            onClick = {
                            editingOverlayId = overlay.id
                            overlayText = overlay.text
                            overlayY = overlay.yNorm
                            seekTo(overlay.startMs)
                            },
                        ) { Text("✎") }
                        TextButton(
                            enabled = draftLoaded,
                            onClick = {
                                applyEdit(EditOps.removeText(
                                    session, overlay.id))
                            },
                        ) {
                            Text("✕", color = editorError)
                        }
                    }
                }

                Text("Music / voiceover", fontWeight = FontWeight.SemiBold)
                Text(
                    if (session.musicUri == null)
                        "Pick an audio file to mix under/over the original " +
                            "sound on export. It plays from the start and " +
                            "is trimmed to the video length."
                    else "🎵 ${session.musicName}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = draftLoaded,
                        onClick = {
                            try {
                                pickMusic.launch(arrayOf("audio/*"))
                            } catch (t: Throwable) {
                                status = "Could not open audio picker: " +
                                    (t.message ?: "error")
                                statusIsError = true
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (session.musicUri == null) "Pick audio file"
                            else "Replace audio file")
                    }
                    if (session.musicUri != null) {
                        OutlinedButton(
                            enabled = draftLoaded,
                            onClick = {
                                applyEdit(EditOps.setMusic(session, null, ""))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Remove") }
                    }
                }
                if (session.musicUri != null) {
                    Text("Music volume ${(musicVolLocal * 100).toInt()}%",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    Slider(
                        enabled = draftLoaded,
                        value = musicVolLocal,
                        onValueChange = { musicVolLocal = it },
                        onValueChangeFinished = {
                            applyEdit(EditOps.setVolumes(
                                session, musicVolLocal, originalVolLocal))
                        },
                        valueRange = 0f..1.5f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("Original volume ${(originalVolLocal * 100).toInt()}%",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    Slider(
                        enabled = draftLoaded,
                        value = originalVolLocal,
                        onValueChange = { originalVolLocal = it },
                        onValueChangeFinished = {
                            applyEdit(EditOps.setVolumes(
                                session, musicVolLocal, originalVolLocal))
                        },
                        valueRange = 0f..1.5f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // ---- 1.5.0 export presets + batch queue ----
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Export", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text("One-tap preset (applies trim, ripple deletions, " +
                    "filter, captions, text and music):",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (preset in ExportPreset.entries) {
                        FilterChip(
                            enabled = draftLoaded,
                            selected = session.preset == preset,
                            onClick = {
                                applyEdit(EditOps.setPreset(session, preset))
                            },
                            label = { Text(preset.label) },
                        )
                    }
                }
                Text(session.preset.description +
                    if (session.preset == ExportPreset.ORIGINAL &&
                        !session.hasVisualEffects &&
                        session.musicUri == null)
                        " — this export stays lossless."
                    else " — re-encoded copy, original kept.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                Button(
                    enabled = draftLoaded && !busy && durationMs > 0 &&
                        (!session.caption.enabled || segmentsLoaded),
                    onClick = {
                        val preset = session.preset
                        val plan = ExportPresets.plan(preset, item.name, session)
                        val exportSession = session
                        val exportSegments = segments
                        val exportDuration = durationMs
                        runExport(
                            workingMessage = "Exporting ${preset.label}…",
                            successMessage = "Saved ${plan.outputName} to " +
                                "Movies/ScreenRecorder.",
                        ) { onProgress ->
                            Transcode.exportEdited(
                                context, item.uri, exportSession,
                                exportSegments, exportDuration,
                                plan.outputName, preset,
                                onProgress,
                                isCancelled = { exportCancelled })
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Export ${session.preset.label}") }

                Text("Batch export queue", fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (preset in ExportPreset.entries) {
                        FilterChip(
                            enabled = draftLoaded,
                            selected = preset in batchSelection,
                            onClick = {
                                batchSelection = if (preset in batchSelection)
                                    batchSelection - preset
                                else batchSelection + preset
                            },
                            label = { Text(preset.label) },
                        )
                    }
                }
                OutlinedButton(
                    enabled = draftLoaded && !busy && durationMs > 0 &&
                        batchSelection.isNotEmpty() &&
                        (!session.caption.enabled || segmentsLoaded),
                    onClick = {
                        if (!draftLoaded ||
                            (session.caption.enabled && !segmentsLoaded)) {
                            status = "Still loading — try again in a moment."
                            statusIsError = false
                            return@OutlinedButton
                        }
                        val queue = ExportPreset.entries
                            .filter { it in batchSelection }
                        val exportSession = session
                        val exportSegments = segments
                        val exportDuration = durationMs
                        exportCancelled = false
                        busy = true
                        progress = 0f
                        statusIsError = false
                        scope.launch {
                            val results = mutableListOf<String>()
                            for ((index, preset) in queue.withIndex()) {
                                if (exportCancelled) {
                                    results += "${preset.label}: cancelled"
                                    break
                                }
                                status = "Batch ${index + 1}/${queue.size}: " +
                                    "exporting ${preset.label}…"
                                val plan = ExportPresets.plan(
                                    preset, item.name, exportSession)
                                val result = withContext(Dispatchers.IO) {
                                    Transcode.exportEdited(
                                        context, item.uri, exportSession,
                                        exportSegments, exportDuration,
                                        plan.outputName, preset,
                                        onProgress = { fraction ->
                                            scope.launch(Dispatchers.Main) {
                                                progress = (index + fraction) /
                                                    queue.size
                                            }
                                        },
                                        isCancelled = { exportCancelled })
                                }
                                results += result.fold(
                                    onSuccess = {
                                        "${preset.label}: saved " +
                                            plan.outputName
                                    },
                                    onFailure = { error ->
                                        "${preset.label}: failed — " +
                                            (error.message ?: "error")
                                    },
                                )
                            }
                            busy = false
                            progress = 0f
                            status = "Batch done. " + results.joinToString(" · ")
                            statusIsError = results.any {
                                it.contains("failed")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Export queue (${batchSelection.size}) sequentially") }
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
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface),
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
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
                                    color = editorAccent,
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
                                Text("✕", color = editorError)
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
