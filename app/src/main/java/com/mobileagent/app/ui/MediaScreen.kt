package com.mobileagent.app.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.mobileagent.app.comfy.Studio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Library > Media: every image and video made by the agent or the studio, newest first. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaScreen(onOpen: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val version by Studio.version.collectAsState()
    var filter by rememberSaveable { mutableStateOf(0) } // 0 all, 1 images, 2 videos
    var selected by remember { mutableStateOf<File?>(null) }
    var confirmDelete by remember { mutableStateOf<File?>(null) }
    val all by produceState<List<File>?>(null, version) { value = withContext(Dispatchers.IO) { Studio.media() } }
    val shown = all.orEmpty().filter {
        when (filter) {
            1 -> Studio.isImage(it)
            2 -> Studio.isVideo(it)
            else -> true
        }
    }

    fun share(f: File) {
        try {
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
            val type = if (Studio.isVideo(f)) "video/*" else "image/*"
            val i = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(i, "Share ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(ctx, "Could not share", Toast.LENGTH_SHORT).show()
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill("All", filter == 0) { filter = 0 }
                    Pill("Images", filter == 1) { filter = 1 }
                    Pill("Videos", filter == 2) { filter = 2 }
                }
                val n = shown.size
                Text(
                    if (all == null) "Loading" else "$n ${if (n == 1) "item" else "items"} · tap to open, hold for more",
                    style = MetaStyle,
                )
            }
        }
        if (all != null && shown.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                GlassPanel {
                    Text("Nothing here yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Images and videos you make in the Image and Video tabs, or that the agent makes in chat, show up here.",
                        style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("Make an image", false) { onOpen(Screen.IMAGE) }
                        Pill("Make a video", false) { onOpen(Screen.VIDEO) }
                    }
                }
            }
        }
        items(shown, key = { it.absolutePath }) { f ->
            MediaThumb(
                f,
                Modifier.aspectRatio(1f).combinedClickable(onClick = { openWithApp(ctx, f) }, onLongClick = { selected = f }),
                onClick = null,
            )
        }
    }

    selected?.let { f ->
        AlertDialog(
            onDismissRequest = { selected = null },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            title = { Text(f.name, style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(f.parentFile?.name ?: "", style = MetaStyle)
                    Spacer(Modifier.size(4.dp))
                    MenuRow("Open") { selected = null; openWithApp(ctx, f) }
                    MenuRow("Share") { selected = null; share(f) }
                    if (Studio.isImage(f)) MenuRow("Animate in Video") {
                        selected = null
                        Studio.videoStart.value = f.absolutePath
                        onOpen(Screen.VIDEO)
                    }
                    MenuRow("Delete", danger = true) { selected = null; confirmDelete = f }
                }
            },
            confirmButton = { TextButton(onClick = { selected = null }) { Text("Close", color = AgentColors.Text2) } },
        )
    }

    confirmDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            title = { Text("Delete ${f.name}?", style = MaterialTheme.typography.titleMedium) },
            text = { Text("The file is removed from your phone. This cannot be undone.", style = MaterialTheme.typography.bodyMedium, color = AgentColors.Text2) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    if (!f.delete()) Toast.makeText(ctx, "Could not delete", Toast.LENGTH_SHORT).show()
                    Studio.changed()
                }) { Text("Delete", color = AgentColors.Negative) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel", color = AgentColors.Text2) } },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MenuRow(label: String, danger: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.bodyLarge,
        color = if (danger) AgentColors.Negative else AgentColors.Text,
        modifier = Modifier.fillMaxWidth()
            .background(AgentColors.Raised.copy(alpha = 0.5f), ControlShape)
            .border(1.dp, AgentColors.Hairline, ControlShape)
            .combinedClickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    )
}
