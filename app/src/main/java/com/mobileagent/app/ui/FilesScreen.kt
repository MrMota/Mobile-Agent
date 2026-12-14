package com.mobileagent.app.ui

import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.mobileagent.app.AgentApp
import com.mobileagent.app.data.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesScreen(onBack: (() -> Unit)? = null, onAskAgent: () -> Unit) {
    val ctx = LocalContext.current
    val app = AgentApp.instance
    val scope = rememberCoroutineScope()
    val root = remember { Workspace.root(ctx) }
    var dir by remember { mutableStateOf(root) }
    var reload by remember { mutableIntStateOf(0) }
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var viewing by remember { mutableStateOf<Pair<File, String>?>(null) }
    var confirmDelete by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(dir, reload) {
        entries = withContext(Dispatchers.IO) {
            (dir.listFiles()?.toList() ?: emptyList())
                .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
        }
    }

    val canGoUp = dir.absolutePath != "/" && dir.parentFile != null
    BackHandler(enabled = dir != root && canGoUp) { dir = dir.parentFile ?: root }

    fun open(f: File) = openWithApp(ctx, f)

    @Suppress("unused")
    fun openLegacy(f: File) {
        try {
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
            val ext = f.extension.lowercase()
            val type = if (ext == "apk") "application/vnd.android.package-archive"
            else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(Intent.createChooser(i, f.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(ctx, "No app can open this file", Toast.LENGTH_SHORT).show()
        }
    }

    fun share(f: File) {
        try {
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
            val i = Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(i, "Share ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(ctx, "Could not share", Toast.LENGTH_SHORT).show()
        }
    }

    fun tap(f: File) {
        if (f.isDirectory) {
            dir = f
            return
        }
        val textLike = f.length() < 512 * 1024 && f.extension.lowercase() in setOf(
            "txt", "md", "json", "xml", "kt", "java", "py", "sh", "js", "ts", "html", "css", "csv", "log",
            "yml", "yaml", "toml", "gradle", "kts", "properties", "conf", "ini", "c", "cpp", "h", "rs", "go",
        )
        if (textLike) {
            scope.launch {
                val text = withContext(Dispatchers.IO) { runCatching { f.readText() }.getOrElse { "Cannot read: ${it.message}" } }
                viewing = f to text
            }
        } else {
            open(f)
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                title = {
                    Column {
                        Text(if (dir == root) "Workspace" else dir.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        Text(dir.absolutePath, style = MetaStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = AgentColors.Text2) } },
                actions = {
                    IconButton(onClick = { dir = root }) { Icon(Icons.Outlined.Home, "Workspace home", tint = AgentColors.Text2) }
                    IconButton(onClick = { reload++ }) { Icon(Icons.Outlined.Refresh, "Refresh", tint = AgentColors.Text2) }
                },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(vertical = 4.dp)) {
            if (canGoUp && dir != root) {
                item {
                    FileRow(name = "..", detail = "Up one folder", isDir = true, onClick = { dir = dir.parentFile ?: root }, menu = null)
                }
            }
            if (entries.isEmpty()) {
                item { Text("Empty folder", color = AgentColors.Muted, modifier = Modifier.padding(20.dp)) }
            }
            items(entries, key = { it.absolutePath }) { f ->
                val detail = if (f.isDirectory) "folder" else Workspace.humanSize(f.length()) + " · " +
                    SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(f.lastModified()))
                FileRow(
                    name = f.name, detail = detail, isDir = f.isDirectory, onClick = { tap(f) },
                    menu = { close ->
                        if (f.isFile) {
                            DropdownMenuItem(text = { Text("Open with…") }, onClick = { close(); open(f) })
                            DropdownMenuItem(text = { Text("Share") }, onClick = { close(); share(f) })
                        }
                        DropdownMenuItem(
                            text = { Text("Ask the agent about this") },
                            leadingIcon = { PromptGlyph() },
                            onClick = {
                                close()
                                app.controller.setDraft("[${Workspace.display(ctx, f)}] ")
                                onAskAgent()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete", color = AgentColors.Negative) },
                            leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = AgentColors.Negative, modifier = Modifier.size(18.dp)) },
                            onClick = { close(); confirmDelete = f },
                        )
                    },
                )
            }
        }
    }

    viewing?.let { (f, text) ->
        AlertDialog(
            onDismissRequest = { viewing = null },
            title = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge) },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            text = {
                Box(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                    Text(text, style = CodeStyle, color = AgentColors.Text2)
                }
            },
            confirmButton = { TextButton(onClick = { viewing = null }) { Text("Close") } },
            dismissButton = { TextButton(onClick = { open(f) }) { Text("Open with…") } },
        )
    }

    confirmDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${f.name}?", style = MaterialTheme.typography.titleLarge) },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            text = { Text(if (f.isDirectory) "This folder and everything in it will be permanently deleted." else "This file will be permanently deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { if (f.isDirectory) f.deleteRecursively() else f.delete() }
                        reload++
                    }
                    confirmDelete = null
                }) { Text("Delete", color = AgentColors.Negative) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun FileRow(
    name: String,
    detail: String,
    isDir: Boolean,
    onClick: () -> Unit,
    menu: (@Composable (close: () -> Unit) -> Unit)?,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp).heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (isDir) Icons.Outlined.Folder else Icons.Outlined.Description, null,
                tint = AgentColors.Text2, modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Text(detail, style = MetaStyle)
            }
            if (menu != null) {
                Box {
                    IconButton(onClick = { expanded = true }) { Icon(Icons.Outlined.MoreVert, "More", tint = AgentColors.Muted, modifier = Modifier.size(18.dp)) }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        menu { expanded = false }
                    }
                }
            }
        }
        HorizontalDivider(color = AgentColors.Hairline)
    }
}
