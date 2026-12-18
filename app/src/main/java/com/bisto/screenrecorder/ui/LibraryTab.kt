package com.bisto.screenrecorder.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bisto.screenrecorder.core.Format
import com.bisto.screenrecorder.library.LibrarySort
import com.bisto.screenrecorder.library.RecordingItem
import com.bisto.screenrecorder.library.RecordingsRepository
import com.bisto.screenrecorder.library.searched
import com.bisto.screenrecorder.library.sortedBy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LibraryTab(refreshKey: Any?) {
    val context = LocalContext.current
    val repository = remember { RecordingsRepository(context) }
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(LibrarySort.NEWEST) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var reloadCounter by remember { mutableStateOf(0) }
    var confirmDelete by remember { mutableStateOf<RecordingItem?>(null) }

    var items by remember { mutableStateOf<List<RecordingItem>?>(null) }
    LaunchedEffect(refreshKey, reloadCounter) {
        items = withContext(Dispatchers.IO) { repository.listRecordings() }
    }
    val visible = items?.searched(query)?.sortedBy(sort)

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
                label = { Text("Search recordings") },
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

        when {
            visible == null -> Text("Loading…", color = LeklaroColors.Muted)
            visible.isEmpty() -> Card(
                colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("No recordings yet", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Text(
                        "Recordings you make appear here and in Movies/ScreenRecorder, " +
                            "visible to your gallery app.",
                        color = LeklaroColors.Muted,
                    )
                }
            }
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(visible, key = { it.uri.toString() }) { item ->
                    RecordingRow(
                        item = item,
                        repository = repository,
                        onPlay = {
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(item.uri, "video/mp4")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(
                                Intent.createChooser(intent, "Play recording"))
                        },
                        onShare = {
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "video/mp4"
                                putExtra(Intent.EXTRA_STREAM, item.uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(
                                Intent.createChooser(intent, "Share recording"))
                        },
                        onDelete = { confirmDelete = item },
                    )
                }
            }
        }
    }

    confirmDelete?.let { item ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete recording?") },
            text = { Text("${item.name} will be permanently deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    val target = item
                    confirmDelete = null
                    Thread {
                        repository.delete(target.uri)
                    }.start()
                    reloadCounter++
                }) { Text("Delete", color = LeklaroColors.RecordRed) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun RecordingRow(
    item: RecordingItem,
    repository: RecordingsRepository,
    onPlay: () -> Unit,
    onShare: () -> Unit,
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
    Card(colors = CardDefaults.cardColors(containerColor = LeklaroColors.Panel),
        modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
                Text(item.name, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(
                    "${Format.duration(item.durationMs)} • ${Format.bytes(item.sizeBytes)}" +
                        if (item.width > 0) " • ${item.width}×${item.height}" else "",
                    color = LeklaroColors.Muted, fontSize = 13.sp,
                )
                Text(dateText, color = LeklaroColors.Muted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onPlay) { Text("Play") }
                    TextButton(onClick = onShare) { Text("Share") }
                    TextButton(onClick = onDelete) {
                        Text("Delete", color = LeklaroColors.RecordRed)
                    }
                }
            }
        }
    }
}
