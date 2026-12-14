package com.mobileagent.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.app.AgentApp
import com.mobileagent.app.agent.ConnectionState
import com.mobileagent.app.agent.Decision
import com.mobileagent.app.data.ChatMessage
import com.mobileagent.app.data.Roles
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.device.PhoneControlService
import com.mobileagent.app.termux.TermuxBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(onOpen: (Screen) -> Unit) {
    val app = AgentApp.instance
    val controller = app.controller
    val conv by controller.conversation.collectAsStateWithLifecycle()
    val streaming by controller.streaming.collectAsStateWithLifecycle()
    val running by controller.running.collectAsStateWithLifecycle()
    val status by controller.status.collectAsStateWithLifecycle()
    val approval by controller.approval.collectAsStateWithLifecycle()
    var undoTarget by remember { mutableStateOf<ChatMessage?>(null) }
    val history by controller.history.collectAsStateWithLifecycle()
    val connection by controller.connection.collectAsStateWithLifecycle()
    val draft by controller.draft.collectAsStateWithLifecycle()
    val settingsVersion by app.settings.changes.collectAsStateWithLifecycle()
    val model = remember(settingsVersion) { app.settings.model }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var input by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) {
        if (connection is ConnectionState.Unknown) controller.refreshModels()
    }
    LaunchedEffect(draft) {
        val d = draft
        if (d != null) {
            input = (input + " " + d).trim()
            controller.consumeDraft()
        }
    }

    val attach = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val path = withContext(Dispatchers.IO) {
                    try {
                        Workspace.copyToInbox(context, uri)
                    } catch (e: Exception) {
                        null
                    }
                }
                if (path != null) input = (input + " [attached file: $path] ").trimStart()
            }
        }
    }

    val visible = conv.messages
    val items = remember(visible, streaming) { (visible + listOfNotNull(streaming)).reversed() }
    LaunchedEffect(visible.size) {
        if (items.isNotEmpty()) listState.animateScrollToItem(0)
    }

    val drawerItemColors = NavigationDrawerItemDefaults.colors(
        unselectedContainerColor = Color.Transparent,
        selectedContainerColor = AgentColors.Raised,
        unselectedIconColor = AgentColors.Text2,
        selectedIconColor = AgentColors.Text,
        unselectedTextColor = AgentColors.Text2,
        selectedTextColor = AgentColors.Text,
    )

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(drawerContainerColor = AgentColors.Card, drawerShape = PanelShape) {
                Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, top = 24.dp, bottom = 16.dp)) {
                        PromptGlyph()
                        Spacer(Modifier.width(8.dp))
                        Text("Mobile Agent", style = MaterialTheme.typography.titleMedium)
                    }
                    DrawerRow("New chat", Icons.Outlined.Add, drawerItemColors) {
                        controller.newChat(); scope.launch { drawerState.close() }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 16.dp), color = AgentColors.Hairline)
                    Text("Recent", style = MaterialTheme.typography.labelSmall, color = AgentColors.Muted, modifier = Modifier.padding(start = 16.dp, bottom = 8.dp))
                    LazyColumn(Modifier.weight(1f)) {
                        items(history, key = { it.id }) { h ->
                            NavigationDrawerItem(
                                label = { Text(h.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium) },
                                selected = h.id == conv.id,
                                onClick = { controller.openChat(h.id); scope.launch { drawerState.close() } },
                                shape = ControlShape,
                                colors = drawerItemColors,
                                badge = {
                                    IconButton(onClick = { controller.deleteChat(h.id) }, modifier = Modifier.size(32.dp)) {
                                        Icon(Icons.Outlined.Close, "Delete chat", tint = AgentColors.Muted, modifier = Modifier.size(16.dp))
                                    }
                                },
                            )
                        }
                    }
                }
            }
        },
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                Column {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = AgentColors.Page.copy(alpha = 0.6f)),
                        navigationIcon = {
                            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(Icons.Outlined.Menu, "Menu", tint = AgentColors.Text2)
                            }
                        },
                        title = {
                            Column {
                                Text(
                                    if (conv.messages.isNotEmpty()) conv.title else "Mobile Agent",
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium,
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val dot = when (connection) {
                                        is ConnectionState.Connected -> AgentColors.Positive
                                        is ConnectionState.Failed -> AgentColors.Negative
                                        else -> AgentColors.Muted
                                    }
                                    Box(Modifier.size(8.dp).background(dot, CircleShape))
                                    Spacer(Modifier.width(8.dp))
                                    Text(model.ifBlank { "no model selected" }, style = MetaStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        },
                        actions = {
                            IconButton(onClick = { controller.newChat() }) { Icon(Icons.Outlined.Add, "New chat", tint = AgentColors.Text2) }
                        },
                    )
                    if (running) {
                        LinearProgressIndicator(
                            Modifier.fillMaxWidth().height(2.dp),
                            color = AgentColors.Accent, trackColor = Color.Transparent,
                        )
                    } else {
                        HorizontalDivider(color = AgentColors.Hairline)
                    }
                }
            },
            bottomBar = {
                InputBar(
                    input = input,
                    onInput = { input = it },
                    running = running,
                    status = status,
                    canContinue = !running && conv.messages.lastOrNull()?.role == Roles.NOTE,
                    onContinue = { controller.continueRun() },
                    onSend = {
                        controller.send(input)
                        input = ""
                    },
                    onStop = { controller.stop() },
                    onAttach = { attach.launch(arrayOf("*/*")) },
                )
            },
        ) { padding ->
            if (items.isEmpty()) {
                Welcome(
                    modifier = Modifier.padding(padding),
                    connection = connection,
                    model = model,
                    onPick = { input = it },
                    onSettings = { onOpen(Screen.SETTINGS) },
                )
            } else {
                LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    items(items, key = { it.id }) { m ->
                        MessageItem(
                            m,
                            streaming = m.id == "streaming",
                            onUndo = if (running) null else { msg -> undoTarget = msg },
                        )
                    }
                }
            }
        }
    }

    undoTarget?.let { target ->
        val count = controller.undoCount(target.id)
        AlertDialog(
            onDismissRequest = { undoTarget = null },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            title = { Text("Undo file changes?", style = MaterialTheme.typography.titleLarge) },
            text = {
                Text(
                    if (count <= 1) "Restores the files changed by ${target.toolName ?: "this step"} to how they were before it."
                    else "Restores the files changed by ${target.toolName ?: "this step"} and by the ${count - 1} later file change(s) in this chat to how they were before. Files the agent created are deleted. Changes made by shell or Termux commands are not undone.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    controller.undoFrom(target.id)
                    undoTarget = null
                }) { Text("Undo") }
            },
            dismissButton = {
                TextButton(onClick = { undoTarget = null }) { Text("Cancel") }
            },
        )
    }

    approval?.let { pa ->
        AlertDialog(
            onDismissRequest = {},
            containerColor = AgentColors.Card,
            shape = PanelShape,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PromptGlyph()
                    Spacer(Modifier.width(8.dp))
                    Text("Allow ${pa.toolName}?", style = MaterialTheme.typography.titleLarge)
                }
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Surface(color = AgentColors.Deep, shape = ControlShape, modifier = Modifier.border(1.dp, AgentColors.Hairline, ControlShape)) {
                        Text(pa.details, style = CodeStyle, color = AgentColors.Text2, modifier = Modifier.padding(12.dp))
                    }
                }
            },
            confirmButton = {
                Button(onClick = { controller.decide(Decision.ALLOW) }, shape = ControlShape) { Text("Allow") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { controller.decide(Decision.DENY) }, shape = ControlShape) { Text("Deny", color = AgentColors.Negative) }
                    TextButton(onClick = { controller.decide(Decision.ALWAYS) }, shape = ControlShape) { Text("Allow for this chat", color = AgentColors.Text2) }
                }
            },
        )
    }
}

@Composable
private fun DrawerRow(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, colors: androidx.compose.material3.NavigationDrawerItemColors, onClick: () -> Unit) {
    NavigationDrawerItem(
        label = { Text(label, style = MaterialTheme.typography.bodyMedium) },
        selected = false,
        icon = { Icon(icon, null, modifier = Modifier.size(18.dp)) },
        onClick = onClick,
        shape = ControlShape,
        colors = colors,
    )
}

@Composable
private fun InputBar(
    input: String,
    onInput: (String) -> Unit,
    running: Boolean,
    status: String,
    canContinue: Boolean,
    onContinue: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onAttach: () -> Unit,
) {
    Surface(color = AgentColors.Page.copy(alpha = 0.88f)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
            if (running && status.isNotBlank()) {
                Row(Modifier.padding(start = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    PromptGlyph()
                    Spacer(Modifier.width(8.dp))
                    Text(status, style = MetaStyle, color = AgentColors.Text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (canContinue) {
                OutlinedButton(onClick = onContinue, shape = ControlShape, modifier = Modifier.padding(bottom = 8.dp)) { Text("Continue") }
            }
            Row(
                Modifier.fillMaxWidth()
                    .background(AgentColors.Card, CardShape)
                    .border(1.dp, AgentColors.Hairline, CardShape)
                    .padding(4.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                IconButton(onClick = onAttach) { Icon(Icons.Outlined.AttachFile, "Attach a file", tint = AgentColors.Muted, modifier = Modifier.size(18.dp)) }
                TextField(
                    value = input,
                    onValueChange = onInput,
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Describe a task", color = AgentColors.Muted) },
                    maxLines = 6,
                    textStyle = MaterialTheme.typography.bodyLarge,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        cursorColor = AgentColors.Accent,
                    ),
                )
                if (running) {
                    FilledIconButton(
                        onClick = onStop,
                        shape = ControlShape,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = AgentColors.Raised, contentColor = AgentColors.Negative),
                    ) { Icon(Icons.Outlined.Stop, "Stop", modifier = Modifier.size(18.dp)) }
                } else {
                    FilledIconButton(
                        onClick = onSend,
                        enabled = input.isNotBlank(),
                        shape = ControlShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = AgentColors.Text, contentColor = AgentColors.Page,
                            disabledContainerColor = AgentColors.Raised, disabledContentColor = AgentColors.Muted,
                        ),
                    ) { Icon(Icons.AutoMirrored.Outlined.Send, "Send", modifier = Modifier.size(18.dp)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Welcome(
    modifier: Modifier,
    connection: ConnectionState,
    model: String,
    onPick: (String) -> Unit,
    onSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val storage = Workspace.hasAllFilesAccess(ctx)
    val termux = TermuxBridge.isInstalled(ctx) && TermuxBridge.hasPermission(ctx)
    val phone = PhoneControlService.isRunning
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Give Mobile Agent a task", style = MaterialTheme.typography.headlineSmall)
        Text(
            "It runs on ${model.ifBlank { "your model" }} on your own model server and works with your files, other apps, the web and the Termux sandbox",
            style = MaterialTheme.typography.bodyMedium, color = AgentColors.Text2,
        )

        // Moment: the setup readout as a terminal transcript
        Column(
            Modifier.fillMaxWidth()
                .background(AgentColors.Deep, CardShape)
                .border(1.dp, AgentColors.Hairline, CardShape)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val (ollamaState, ollamaText) = when (connection) {
                is ConnectionState.Connected -> (if (model.isNotBlank()) 1 else 0) to "connected · ${model.ifBlank { "pick a model" }}"
                is ConnectionState.Failed -> -1 to "not reachable"
                is ConnectionState.Checking -> 0 to "connecting"
                else -> 0 to "not checked"
            }
            ReadoutLine("model", ollamaText, ollamaState)
            ReadoutLine("storage", if (storage) "full access" else "workspace only", if (storage) 1 else 0)
            ReadoutLine("phone", if (phone) "control on" else "control off", if (phone) 1 else 0)
            ReadoutLine("termux", if (termux) "linked" else "not linked", if (termux) 1 else 0)
            val comfy = AgentApp.instance.settings.comfyUrl
            ReadoutLine("comfy", comfy.ifBlank { "not set" }.removePrefix("http://"), if (comfy.isNotBlank()) 1 else 0)
            if (!(ollamaState == 1 && storage && termux && phone)) {
                TextButton(onClick = onSettings, shape = ControlShape, contentPadding = PaddingValues(horizontal = 0.dp)) {
                    Text("Finish setup in Settings", color = AgentColors.Text)
                }
            }
        }

        Text("Examples", style = MaterialTheme.typography.labelSmall, color = AgentColors.Muted, modifier = Modifier.padding(top = 8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "Build an APK of a tip calculator and install it",
                "Make a retro poster of a fox astronaut with ComfyUI",
                "Open Settings and turn on dark mode",
                "Sort my Download folder into folders by file type",
                "Download a zip from a link and unpack it",
                "Set up the Termux build sandbox",
                "Create a skill for summarizing PDFs",
            ).forEach { s ->
                SuggestionChip(
                    onClick = { onPick(s) },
                    label = { Text(s, style = MaterialTheme.typography.bodySmall) },
                    shape = ControlShape,
                    colors = SuggestionChipDefaults.suggestionChipColors(containerColor = AgentColors.Card, labelColor = AgentColors.Text2),
                    border = SuggestionChipDefaults.suggestionChipBorder(enabled = true, borderColor = AgentColors.Hairline),
                )
            }
        }
    }
}

/** state: 1 ok, 0 not set, -1 failed */
@Composable
private fun ReadoutLine(key: String, value: String, state: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        PromptGlyph()
        Spacer(Modifier.width(8.dp))
        Text(key.padEnd(9), style = CodeStyle, color = AgentColors.Muted)
        Box(
            Modifier.size(8.dp).background(
                when (state) {
                    1 -> AgentColors.Positive
                    -1 -> AgentColors.Negative
                    else -> AgentColors.Raised
                },
                CircleShape,
            ),
        )
        Spacer(Modifier.width(8.dp))
        Text(value, style = CodeStyle, color = if (state == 1) AgentColors.Text else AgentColors.Text2, fontSize = 12.5.sp)
    }
}
