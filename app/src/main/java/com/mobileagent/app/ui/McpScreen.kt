package com.mobileagent.app.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.app.AgentApp
import com.mobileagent.app.comfy.ComfyClient
import com.mobileagent.app.comfy.ComfyWorkflows
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.mcp.McpServerConfig
import com.mobileagent.app.mcp.McpStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpScreen(onBack: (() -> Unit)? = null) {
    val app = AgentApp.instance
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mcp = app.mcp
    val servers by mcp.servers.collectAsStateWithLifecycle()
    val status by mcp.status.collectAsStateWithLifecycle()

    var comfyUrl by remember { mutableStateOf(app.settings.comfyUrl) }
    var comfyOn by remember { mutableStateOf(app.settings.comfyEnabled) }
    var comfyState by remember { mutableStateOf<Pair<Int, String>>(0 to "Not checked") }
    var comfyBusy by remember { mutableStateOf(false) }
    var workflows by remember { mutableStateOf<List<String>>(emptyList()) }
    var wfTick by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<McpServerConfig?>(null) }
    var adding by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<McpServerConfig?>(null) }

    LaunchedEffect(wfTick) {
        workflows = withContext(Dispatchers.IO) { ComfyWorkflows(app).list() }
    }

    fun checkComfy() {
        app.settings.comfyUrl = comfyUrl
        comfyUrl = app.settings.comfyUrl
        if (comfyUrl.isBlank()) {
            comfyState = -1 to "Enter the address first"
            return
        }
        comfyBusy = true
        scope.launch {
            comfyState = withContext(Dispatchers.IO) {
                try {
                    val stats = ComfyClient(comfyUrl).systemStats()
                    val ver = stats.optJSONObject("system")?.optString("comfyui_version").orEmpty()
                    val gpu = stats.optJSONArray("devices")?.optJSONObject(0)?.optString("name").orEmpty()
                    1 to listOf("ComfyUI $ver".trim(), gpu.substringBefore(" : ")).filter { it.isNotBlank() }.joinToString(" · ")
                } catch (e: Exception) {
                    -1 to "Not reachable: ${e.message}"
                }
            }
            comfyBusy = false
        }
    }

    val importWorkflow = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val msg = withContext(Dispatchers.IO) {
                    try {
                        val name = Workspace.displayName(ctx, uri).substringBeforeLast('.')
                        val text = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                            ?: throw IllegalStateException("Could not read the file")
                        "Imported workflow " + ComfyWorkflows(app).importText(text, name)
                    } catch (e: Exception) {
                        "Import failed: ${e.message}"
                    }
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                wfTick++
            }
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    title = { Text("MCP servers", style = MaterialTheme.typography.titleMedium) },
                    navigationIcon = {
                        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = AgentColors.Text2) }
                    },
                    actions = {
                        IconButton(onClick = { scope.launch { servers.filter { it.enabled }.forEach { mcp.connect(it) } } }) {
                            Icon(Icons.Outlined.Refresh, "Reconnect all", tint = AgentColors.Text2)
                        }
                    },
                )
                HorizontalDivider(color = AgentColors.Hairline)
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "Servers give the agent more tools. ComfyUI is built in. Add any MCP server by URL, or ask the agent to create one, for example: create an MCP server that tracks my expenses",
                style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted,
            )

            // ---------------- ComfyUI ----------------
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("ComfyUI", style = MaterialTheme.typography.titleMedium)
                        Text("built in · images and video", style = MetaStyle)
                    }
                    Switch(
                        checked = comfyOn,
                        onCheckedChange = { comfyOn = it; app.settings.comfyEnabled = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = AgentColors.Text, checkedThumbColor = AgentColors.Page),
                    )
                }
                OutlinedTextField(
                    value = comfyUrl,
                    onValueChange = { comfyUrl = it },
                    label = { Text("ComfyUI address") },
                    placeholder = { Text("http://192.168.1.20:8188") },
                    singleLine = true,
                    textStyle = CodeStyle.copy(color = AgentColors.Text),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = ControlShape,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { checkComfy() }, shape = ControlShape) { Text("Save and test") }
                    Spacer(Modifier.width(12.dp))
                    if (comfyBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = AgentColors.Text2)
                    else StatusLine(comfyState.first, comfyState.second)
                }
                Text(
                    "Start ComfyUI on your PC with --listen 0.0.0.0 and allow port 8188 in the firewall. The phone must be on the same Wi-Fi",
                    style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted,
                )
                Text("Workflows", style = MaterialTheme.typography.labelMedium, color = AgentColors.Text2)
                Column(
                    Modifier.fillMaxWidth()
                        .background(AgentColors.Deep, CardShape)
                        .border(1.dp, AgentColors.Hairline, CardShape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (workflows.isEmpty()) Text("No workflows", style = MetaStyle)
                    workflows.forEach { w ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PromptGlyph()
                            Spacer(Modifier.width(8.dp))
                            Text(w, style = CodeStyle, color = AgentColors.Text, modifier = Modifier.weight(1f))
                            Text(
                                when (w) {
                                    "ming_image" -> "comfy_generate_image · ming"
                                    "krea2_image" -> "comfy_generate_image · krea2"
                                    "minimax_h3_i2v" -> "comfy_image_to_video"
                                    else -> "comfy_run_workflow"
                                },
                                style = MetaStyle,
                            )
                        }
                    }
                }
                OutlinedButton(onClick = { importWorkflow.launch(arrayOf("application/json", "*/*")) }, shape = ControlShape) {
                    Text("Import workflow (API JSON)")
                }
            }

            // ---------------- Other servers ----------------
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Your servers", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Button(onClick = { adding = true }, shape = ControlShape) { Text("Add server") }
            }
            if (servers.isEmpty()) {
                Text("None yet", style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted)
            }
            servers.forEach { s ->
                ServerCard(
                    config = s,
                    status = status[s.id],
                    onToggle = { on ->
                        mcp.setEnabled(s.id, on)
                        if (on) scope.launch { mcp.connect(s.copy(enabled = true)) }
                    },
                    onRefresh = { scope.launch { mcp.connect(s) } },
                    onEdit = { editing = s },
                    onDelete = { confirmDelete = s },
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (adding || editing != null) {
        ServerDialog(
            initial = editing,
            onDismiss = { adding = false; editing = null },
            onSave = { cfg ->
                val saved = mcp.upsert(cfg)
                adding = false
                editing = null
                scope.launch { mcp.connect(saved) }
            },
        )
    }

    confirmDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            title = { Text("Remove ${s.name}?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("The agent loses this server's tools. Files on the server are not touched.", color = AgentColors.Text2) },
            confirmButton = {
                TextButton(onClick = { mcp.remove(s.id); confirmDelete = null }, shape = ControlShape) { Text("Remove", color = AgentColors.Negative) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }, shape = ControlShape) { Text("Cancel", color = AgentColors.Text2) } },
        )
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AgentColors.Text2,
    unfocusedBorderColor = AgentColors.Hairline,
    cursorColor = AgentColors.Accent,
    focusedLabelColor = AgentColors.Text2,
    unfocusedLabelColor = AgentColors.Muted,
)

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .background(AgentColors.Card, PanelShape)
            .border(1.dp, AgentColors.Hairline, PanelShape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/** state: 1 ok, 0 neutral, -1 failed */
@Composable
private fun StatusLine(state: Int, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(8.dp).background(
                when (state) {
                    1 -> AgentColors.Positive
                    -1 -> AgentColors.Negative
                    else -> AgentColors.Muted
                },
                CircleShape,
            ),
        )
        Spacer(Modifier.width(8.dp))
        Text(text, style = MetaStyle, color = AgentColors.Text2, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ServerCard(
    config: McpServerConfig,
    status: McpStatus?,
    onToggle: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .background(AgentColors.Card, CardShape)
            .border(1.dp, AgentColors.Hairline, CardShape)
            .clickable { open = !open }
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(config.name, style = MaterialTheme.typography.bodyMedium)
                Text(config.url, style = MetaStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Switch(
                checked = config.enabled, onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(checkedTrackColor = AgentColors.Text, checkedThumbColor = AgentColors.Page),
            )
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = AgentColors.Muted, modifier = Modifier.padding(start = 8.dp).size(18.dp))
        }
        val (state, text) = when {
            !config.enabled -> 0 to "off"
            status == null -> 0 to "not connected"
            status.state == McpStatus.State.CONNECTING -> 0 to "connecting"
            status.state == McpStatus.State.OK -> 1 to "${status.tools.size} tools"
            status.state == McpStatus.State.ERROR -> -1 to status.message
            else -> 0 to "idle"
        }
        StatusLine(state, text)
        if (open) {
            if (config.startCommand.isNotBlank()) {
                Text("Starts in Termux: ${config.startCommand}", style = MetaStyle)
            }
            status?.tools?.forEach { t ->
                Row {
                    PromptGlyph()
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(t.name, style = CodeStyle, color = AgentColors.Text)
                        if (t.description.isNotBlank()) Text(t.description, style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRefresh, shape = ControlShape) { Text("Reconnect") }
                OutlinedButton(onClick = onEdit, shape = ControlShape) { Text("Edit") }
                IconButton(onClick = onDelete) { Icon(Icons.Outlined.Delete, "Remove server", tint = AgentColors.Muted, modifier = Modifier.size(18.dp)) }
            }
        }
    }
}

@Composable
private fun ServerDialog(initial: McpServerConfig?, onDismiss: () -> Unit, onSave: (McpServerConfig) -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var url by remember { mutableStateOf(initial?.url ?: "") }
    var header by remember {
        mutableStateOf(initial?.headers?.entries?.firstOrNull()?.let { "${it.key}: ${it.value}" } ?: "")
    }
    var start by remember { mutableStateOf(initial?.startCommand ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AgentColors.Card,
        shape = PanelShape,
        title = { Text(if (initial == null) "Add MCP server" else "Edit ${initial.name}", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true,
                    shape = ControlShape, colors = fieldColors(), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url, onValueChange = { url = it }, label = { Text("URL") },
                    placeholder = { Text("https://example.com/mcp") }, singleLine = true,
                    textStyle = CodeStyle.copy(color = AgentColors.Text),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = ControlShape, colors = fieldColors(), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = header, onValueChange = { header = it }, label = { Text("Header (optional)") },
                    placeholder = { Text("Authorization: Bearer …") }, singleLine = true,
                    textStyle = CodeStyle.copy(color = AgentColors.Text),
                    shape = ControlShape, colors = fieldColors(), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = start, onValueChange = { start = it }, label = { Text("Termux start command (optional)") },
                    placeholder = { Text("python server.py --port 8765") },
                    textStyle = CodeStyle.copy(color = AgentColors.Text),
                    shape = ControlShape, colors = fieldColors(), modifier = Modifier.fillMaxWidth(),
                )
                Text("Streamable HTTP (…/mcp) and SSE (…/sse) servers both work", style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val headers = mutableMapOf<String, String>()
                    if (header.contains(':')) headers[header.substringBefore(':').trim()] = header.substringAfter(':').trim()
                    var u = url.trim()
                    if (u.isNotEmpty() && !u.startsWith("http")) u = "http://$u"
                    val base = initial ?: McpServerConfig(name = name.trim(), url = u)
                    onSave(base.copy(name = name.trim(), url = u, headers = headers, startCommand = start.trim()))
                },
                enabled = name.isNotBlank() && url.isNotBlank(),
                shape = ControlShape,
            ) { Text("Save and connect") }
        },
        dismissButton = { TextButton(onClick = onDismiss, shape = ControlShape) { Text("Cancel", color = AgentColors.Text2) } },
    )
}
