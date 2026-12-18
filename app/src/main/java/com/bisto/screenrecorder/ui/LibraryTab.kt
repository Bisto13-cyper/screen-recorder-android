package com.bisto.screenrecorder.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bisto.screenrecorder.core.BookmarkStore
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.core.SmartStore
import com.bisto.screenrecorder.core.SmartText
import com.bisto.screenrecorder.core.TranscriptSegment
import com.bisto.screenrecorder.library.LibrarySort
import com.bisto.screenrecorder.library.RecordingItem
import com.bisto.screenrecorder.library.RecordingsRepository
import com.bisto.screenrecorder.library.searched
import com.bisto.screenrecorder.library.sortedBy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Recording library: search, sort, favorites filter, star toggle, rename,
 * multi-select batch share/delete, and an Edit entry point per recording
 * ([onEdit] opens the editor; the caller owns navigation).
 * All MediaStore/SharedPreferences work runs on Dispatchers.IO; only UI
 * state is touched on the main thread.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryTab(
    refreshKey: Any?,
    onEdit: (RecordingItem) -> Unit = {},
) {
    val context = LocalContext.current
    val repository = remember { RecordingsRepository(context) }
    val scope = rememberCoroutineScope()

    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(LibrarySort.NEWEST) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var favoritesOnly by remember { mutableStateOf(false) }
    var reloadCounter by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }

    var confirmDelete by remember { mutableStateOf<RecordingItem?>(null) }
    var confirmBatchDelete by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<RecordingItem?>(null) }

    var selectMode by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }

    var items by remember { mutableStateOf<List<RecordingItem>?>(null) }
    var favorites by remember { mutableStateOf<Set<String>>(emptySet()) }
    // V4: transcripts + tags keyed by sanitized recording name.
    var transcripts by remember {
        mutableStateOf<Map<String, List<TranscriptSegment>>>(emptyMap())
    }
    var tagsByKey by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    var tagFilter by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(refreshKey, reloadCounter) {
        val loaded = withContext(Dispatchers.IO) { repository.listRecordings() }
        val favs = withContext(Dispatchers.IO) { repository.favorites() }
        transcripts = withContext(Dispatchers.IO) { SmartStore.allTranscripts(context) }
        tagsByKey = withContext(Dispatchers.IO) {
            loaded.associate {
                BookmarkStore.sanitizeFileName(it.name) to
                    SmartStore.loadMeta(context, it.name).tags
            }
        }
        items = loaded
        favorites = favs
        // Drop selections for recordings that no longer exist.
        val existing = loaded.map { it.uri.toString() }.toSet()
        selected = selected.intersect(existing)
    }

    fun keyOf(item: RecordingItem) = BookmarkStore.sanitizeFileName(item.name)
    val allTags = tagsByKey.values.flatten().distinct().sorted()
    val visible = items
        ?.let { list ->
            if (query.isBlank()) list else list.filter { item ->
                item.name.contains(query, ignoreCase = true) ||
                    SmartText.transcriptContains(
                        transcripts[keyOf(item)].orEmpty(), query) ||
                    tagsByKey[keyOf(item)].orEmpty()
                        .any { it.contains(query, ignoreCase = true) }
            }
        }
        ?.let { list ->
            if (favoritesOnly) list.filter { it.name in favorites } else list
        }
        ?.let { list ->
            val tag = tagFilter
            if (tag == null) list
            else list.filter { tag in tagsByKey[keyOf(it)].orEmpty() }
        }
        ?.sortedBy(sort)
    val selectedItems = items.orEmpty().filter { it.uri.toString() in selected }

    fun reload() {
        reloadCounter++
    }

    Column(Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search name, transcript, tags") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Box {
                OutlinedButton(onClick = { sortMenuOpen = true }) {
                    Text("Sort: ${sort.label}")
                }
                DropdownMenu(
                    expanded = sortMenuOpen,
                    onDismissRequest = { sortMenuOpen = false },
                ) {
                    for (option in LibrarySort.entries) {
                        DropdownMenuItem(
                            text = { Text(option.label) },
                            onClick = {
                                sort = option
                                sortMenuOpen = false
                            },
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = !favoritesOnly,
                onClick = { favoritesOnly = false },
                label = { Text("All") },
            )
            FilterChip(
                selected = favoritesOnly,
                onClick = { favoritesOnly = true },
                label = { Text("★ Favorites") },
            )
            Box(Modifier.weight(1f))
            OutlinedButton(onClick = {
                selectMode = !selectMode
                if (!selectMode) selected = emptySet()
            }) {
                Text(if (selectMode) "Done" else "Select")
            }
        }

        if (allTags.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = tagFilter == null,
                    onClick = { tagFilter = null },
                    label = { Text("All tags") },
                )
                for (tag in allTags.take(6)) {
                    FilterChip(
                        selected = tagFilter == tag,
                        onClick = { tagFilter = if (tagFilter == tag) null else tag },
                        label = { Text("#$tag") },
                    )
                }
            }
        }

        if (selectMode) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${selected.size} selected",
                    color = LeklaroColors.Muted,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    enabled = selectedItems.isNotEmpty(),
                    onClick = {
                        try {
                            val uris = ArrayList<Uri>(selectedItems.map { it.uri })
                            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                                type = "video/mp4"
                                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(
                                Intent.createChooser(intent, "Share recordings"))
                        } catch (t: Throwable) {
                            status = "Could not share: ${t.message ?: "no app available"}"
                        }
                    },
                ) { Text("Share") }
                Button(
                    enabled = selectedItems.isNotEmpty(),
                    onClick = { confirmBatchDelete = true },
                ) { Text("Delete") }
            }
        }

        status?.let { message ->
            Text(message, color = LeklaroColors.Warning, fontSize = 13.sp)
        }

        when {
            visible == null -> Text("Loading…", color = LeklaroColors.Muted)
            visible.isEmpty() -> Card(
                colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        when {
                            favoritesOnly -> "No favorites yet"
                            query.isNotBlank() -> "No matches"
                            else -> "No recordings yet"
                        },
                        fontWeight = FontWeight.Bold, fontSize = 17.sp,
                    )
                    Text(
                        when {
                            favoritesOnly ->
                                "Tap the ☆ on a recording to favorite it."
                            query.isNotBlank() ->
                                "Nothing matches \"$query\" in names, transcripts or tags."
                            else ->
                                "Recordings you make appear here and in " +
                                    "Movies/ScreenRecorder, visible to your gallery app."
                        },
                        color = LeklaroColors.Muted,
                    )
                }
            }
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(visible, key = { it.uri.toString() }) { item ->
                    val uriKey = item.uri.toString()
                    RecordingRow(
                        item = item,
                        repository = repository,
                        isFavorite = item.name in favorites,
                        hasTranscript = transcripts[keyOf(item)]
                            ?.isNotEmpty() == true,
                        tags = tagsByKey[keyOf(item)].orEmpty(),
                        selectMode = selectMode,
                        isSelected = uriKey in selected,
                        onToggleSelect = {
                            selected = if (uriKey in selected) {
                                selected - uriKey
                            } else {
                                selected + uriKey
                            }
                        },
                        onToggleFavorite = {
                            scope.launch {
                                val updated = withContext(Dispatchers.IO) {
                                    repository.toggleFavorite(item.name)
                                    repository.favorites()
                                }
                                favorites = updated
                            }
                        },
                        onPlay = {
                            try {
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(item.uri, "video/mp4")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    Intent.createChooser(intent, "Play recording"))
                            } catch (t: Throwable) {
                                status = "Could not play: ${t.message ?: "no player app"}"
                            }
                        },
                        onShare = {
                            try {
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "video/mp4"
                                    putExtra(Intent.EXTRA_STREAM, item.uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    Intent.createChooser(intent, "Share recording"))
                            } catch (t: Throwable) {
                                status = "Could not share: ${t.message ?: "no app available"}"
                            }
                        },
                        onEdit = { onEdit(item) },
                        onRename = { renameTarget = item },
                        onDelete = { confirmDelete = item },
                    )
                }
            }
        }
    }

    confirmDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete recording?") },
            text = { Text("${item.name} will be permanently deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    scope.launch {
                        val deleted = withContext(Dispatchers.IO) {
                            repository.delete(item.uri)
                        }
                        if (!deleted) status = "Could not delete ${item.name}."
                        reload()
                    }
                }) { Text("Delete", color = LeklaroColors.RecordRed) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
            },
        )
    }

    if (confirmBatchDelete) {
        AlertDialog(
            onDismissRequest = { confirmBatchDelete = false },
            title = { Text("Delete ${selectedItems.size} recordings?") },
            text = { Text("They will be permanently deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmBatchDelete = false
                    val targets = selectedItems
                    scope.launch {
                        val failures = withContext(Dispatchers.IO) {
                            targets.count { !repository.delete(it.uri) }
                        }
                        selected = emptySet()
                        selectMode = false
                        if (failures > 0) {
                            status = "Could not delete $failures recording(s)."
                        }
                        reload()
                    }
                }) { Text("Delete", color = LeklaroColors.RecordRed) }
            },
            dismissButton = {
                TextButton(onClick = { confirmBatchDelete = false }) { Text("Cancel") }
            },
        )
    }

    renameTarget?.let { item ->
        val suggestion = remember(item.uri) {
            val segs = transcripts[BookmarkStore.sanitizeFileName(item.name)]
                .orEmpty()
            if (segs.isEmpty()) null else SmartText.suggestTitle(
                segs, item.name.removeSuffix(".mp4"))
        }
        var newName by remember(item.uri) {
            mutableStateOf(suggestion ?: item.name.removeSuffix(".mp4"))
        }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename recording") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Name") },
                    singleLine = true,
                    suffix = { Text(".mp4") },
                    supportingText = if (suggestion != null) {
                        { Text("✨ Suggested from transcript") }
                    } else null,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newName.isNotBlank(),
                    onClick = {
                        val requested = newName
                        renameTarget = null
                        scope.launch {
                            val renamed = withContext(Dispatchers.IO) {
                                repository.rename(item.uri, requested)
                            }
                            status = if (renamed) null
                                     else "Could not rename ${item.name}."
                            reload()
                        }
                    },
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun RecordingRow(
    item: RecordingItem,
    repository: RecordingsRepository,
    isFavorite: Boolean,
    hasTranscript: Boolean = false,
    tags: List<String> = emptyList(),
    selectMode: Boolean,
    isSelected: Boolean,
    onToggleSelect: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onEdit: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var thumbnail by remember(item.uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(item.uri) {
        thumbnail = withContext(Dispatchers.IO) { repository.thumbnail(item.uri) }
    }
    val dateText = remember(item.dateAddedSec) {
        SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault())
            .format(Date(item.dateAddedSec * 1000))
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) LeklaroColors.Panel2
                             else LeklaroColors.Panel),
        modifier = Modifier.fillMaxWidth()
            .then(if (selectMode) Modifier.clickable { onToggleSelect() }
                  else Modifier),
    ) {
        Row(Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (selectMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { onToggleSelect() },
                )
            }
            Box(
                modifier = Modifier.size(width = 96.dp, height = 64.dp),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = thumbnail
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text("▶", fontSize = 26.sp, color = LeklaroColors.Cyan)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        item.name,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onToggleFavorite) {
                        Text(
                            if (isFavorite) "★" else "☆",
                            fontSize = 20.sp,
                            color = if (isFavorite) LeklaroColors.Warning
                                    else LeklaroColors.Muted,
                        )
                    }
                }
                Text(
                    "${Format.duration(item.durationMs)} • ${Format.bytes(item.sizeBytes)}" +
                        if (item.width > 0) " • ${item.width}×${item.height}" else "",
                    color = LeklaroColors.Muted, fontSize = 13.sp,
                )
                Text(dateText, color = LeklaroColors.Muted, fontSize = 12.sp)
                if (hasTranscript || tags.isNotEmpty()) {
                    Text(
                        (if (hasTranscript) "💬 transcript  " else "") +
                            tags.joinToString(" ") { "#$it" },
                        color = LeklaroColors.Cyan, fontSize = 12.sp, maxLines = 1,
                    )
                }
                if (!selectMode) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = onPlay) { Text("Play") }
                        TextButton(onClick = onShare) { Text("Share") }
                        TextButton(onClick = onEdit) { Text("Edit") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = onRename) { Text("Rename") }
                        TextButton(onClick = onDelete) {
                            Text("Delete", color = LeklaroColors.RecordRed)
                        }
                    }
                }
            }
        }
    }
}
