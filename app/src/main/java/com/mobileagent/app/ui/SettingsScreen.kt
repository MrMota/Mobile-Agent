package com.mobileagent.app.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.app.AgentApp
import com.mobileagent.app.agent.ConnectionState
import com.mobileagent.app.agent.DeviceTools
import com.mobileagent.app.data.ApprovalMode
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.device.PhoneControlService
import com.mobileagent.app.termux.TermuxBridge
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: (() -> Unit)? = null) {
    val app = AgentApp.instance
    val s = app.settings
    val controller = app.controller
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val connection by controller.connection.collectAsStateWithLifecycle()
    val models by controller.models.collectAsStateWithLifecycle()

    var backend by remember { mutableStateOf(s.backend) }
    var url by remember { mutableStateOf(s.activeUrl) }
    var apiKey by remember { mutableStateOf(s.openaiKey) }
    var llamaModel by remember { mutableStateOf("qwen3-1.7b") }
    var model by remember { mutableStateOf(s.model) }
    var temp by remember { mutableStateOf(s.temperature) }
    var ctxSize by remember { mutableIntStateOf(s.contextSize) }
    var think by remember { mutableStateOf(s.think) }
    var vision by remember { mutableStateOf(s.visionScreens) }
    var compact by remember { mutableStateOf(s.compactTools) }
    var steps by remember { mutableIntStateOf(s.maxSteps) }
    var mode by remember { mutableStateOf(s.approvalMode) }
    var custom by remember { mutableStateOf(s.customInstructions) }
    var tick by remember { mutableIntStateOf(0) }
    var termuxOutput by remember { mutableStateOf<String?>(null) }
    var termuxBusy by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }

    val termuxPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val legacyStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }

    fun startSafely(intent: Intent) {
        try {
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(ctx, "Could not open that screen", Toast.LENGTH_SHORT).show()
        }
    }

    fun runTermux(command: String, timeout: Long, onDone: (String) -> Unit = {}) {
        termuxBusy = true
        termuxOutput = "$ $command"
        scope.launch {
            val out = controller.runInTermux(command, timeout)
            termuxOutput = out
            termuxBusy = false
            app.skills.refresh()
            tick++
            onDone(out)
        }
    }

    fun termuxReady(): Boolean {
        val ok = TermuxBridge.isInstalled(ctx) && TermuxBridge.hasPermission(ctx)
        if (!ok) Toast.makeText(ctx, "Set up Termux first: Settings > Termux sandbox, steps 1 to 3", Toast.LENGTH_LONG).show()
        return ok
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = AgentColors.Text2,
        unfocusedBorderColor = AgentColors.Hairline,
        cursorColor = AgentColors.Accent,
        focusedLabelColor = AgentColors.Text2,
        unfocusedLabelColor = AgentColors.Muted,
    )

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    title = { Text("Settings", style = MaterialTheme.typography.titleMedium) },
                    navigationIcon = {
                        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = AgentColors.Text2) }
                    },
                )
                HorizontalDivider(color = AgentColors.Hairline)
            }
        },
    ) { padding ->
        val refreshKey = tick
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // ---------------- Model server ----------------
            Section("Model") {
                Label("Model server")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.mobileagent.app.data.Backend.entries.forEach { b ->
                        FilterChip(
                            selected = backend == b,
                            onClick = {
                                backend = b
                                s.backend = b
                                url = s.activeUrl
                                controller.refreshModels()
                            },
                            label = { Text(b.label) },
                            shape = ControlShape,
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = AgentColors.Raised, selectedLabelColor = AgentColors.Text),
                        )
                    }
                }
                Caption(
                    if (backend == com.mobileagent.app.data.Backend.OLLAMA) "Ollama on your PC or in Termux"
                    else "llama.cpp (llama-server), LM Studio, vLLM, Jan, LocalAI or any server with an OpenAI-style /v1 API"
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(if (backend == com.mobileagent.app.data.Backend.OLLAMA) "Ollama address" else "Server URL (…/v1)") },
                    placeholder = {
                        Text(if (backend == com.mobileagent.app.data.Backend.OLLAMA) "http://192.168.1.20:11434" else "http://127.0.0.1:8080/v1")
                    },
                    singleLine = true,
                    textStyle = CodeStyle.copy(color = AgentColors.Text),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = ControlShape,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (backend == com.mobileagent.app.data.Backend.OPENAI) {
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it; s.openaiKey = it },
                        label = { Text("API key (optional)") },
                        singleLine = true,
                        textStyle = CodeStyle.copy(color = AgentColors.Text),
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        shape = ControlShape,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = {
                        if (backend == com.mobileagent.app.data.Backend.OLLAMA) s.baseUrl = url else s.openaiUrl = url
                        url = s.activeUrl
                        controller.refreshModels()
                    }, shape = ControlShape) { Text("Connect") }
                    Spacer(Modifier.width(12.dp))
                    when (val c = connection) {
                        is ConnectionState.Checking -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = AgentColors.Text2)
                        is ConnectionState.Connected -> StatusText(
                            (if (backend == com.mobileagent.app.data.Backend.OLLAMA) "Ollama ${c.version}" else c.version) + " · ${c.modelCount} models", 1,
                        )
                        is ConnectionState.Failed -> StatusText("Not connected", -1)
                        else -> StatusText("Not checked", 0)
                    }
                }

                // One-tap offline model on the phone
                Column(
                    Modifier.fillMaxWidth()
                        .background(AgentColors.Deep, CardShape)
                        .border(1.dp, AgentColors.Hairline, CardShape)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Run offline on this phone", style = MaterialTheme.typography.bodyMedium)
                    Caption("Downloads a Qwen model, installs llama.cpp in Termux and switches Mobile Agent to it. No PC, no Ollama, no internet after the download. Small models only: expect simple tasks to work and long ones to struggle")
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            com.mobileagent.app.ollama.LocalLlama.models.map { it.key to it.label }.forEach { (key, label) ->
                            FilterChip(
                                selected = llamaModel == key,
                                onClick = { llamaModel = key },
                                label = { Text(label, style = MaterialTheme.typography.bodySmall) },
                                shape = ControlShape,
                                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = AgentColors.Raised, selectedLabelColor = AgentColors.Text),
                            )
                        }
                    }
                    Caption("4B needs a phone with 8 GB RAM or more. 1.7B is the best balance on most phones")
                    Button(
                        onClick = {
                            if (termuxReady()) {
                                app.skills.refresh()
                                val key = llamaModel
                                termuxBusy = true
                                termuxOutput = "Starting…"
                                scope.launch {
                                    val ok = com.mobileagent.app.ollama.LocalLlama.install(ctx, s, key) { msg -> termuxOutput = msg }
                                    termuxBusy = false
                                    tick++
                                    if (ok) {
                                        backend = com.mobileagent.app.data.Backend.OPENAI
                                        url = s.openaiUrl
                                        model = key
                                        controller.refreshModels()
                                    }
                                }
                            }
                        },
                        enabled = !termuxBusy,
                        shape = ControlShape,
                    ) { Text("Install llama.cpp in Termux") }
                    if (s.localLlamaStart.isNotBlank()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { if (termuxReady()) runTermux("bash ~/.mobileagent/llama-start.sh; sleep 4; tail -n 5 ~/.mobileagent/llama.log", 60) { controller.refreshModels() } },
                                enabled = !termuxBusy, shape = ControlShape,
                            ) { Text("Start server") }
                            OutlinedButton(
                                onClick = { if (termuxReady()) runTermux("bash ~/.mobileagent/llama-stop.sh", 30) },
                                enabled = !termuxBusy, shape = ControlShape,
                            ) { Text("Stop server") }
                        }
                        Caption("The app also starts the server by itself when you send a message")
                    }
                }
                val failed = connection as? ConnectionState.Failed
                if (failed != null) Caption(failed.message)

                Label("Model")
                if (models.isEmpty()) {
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it; s.model = it },
                        label = { Text("Model name, e.g. qwen3:8b") },
                        singleLine = true,
                        textStyle = CodeStyle.copy(color = AgentColors.Text),
                        shape = ControlShape,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 288.dp)
                            .background(AgentColors.Deep, CardShape)
                            .border(1.dp, AgentColors.Hairline, CardShape)
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 4.dp),
                    ) {
                        models.forEach { m ->
                            Row(
                                Modifier.fillMaxWidth().clickable { model = m.name; s.model = m.name }.padding(horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = model == m.name, onClick = { model = m.name; s.model = m.name })
                                Column(Modifier.weight(1f)) {
                                    Text(m.name, style = CodeStyle, color = AgentColors.Text)
                                    Text(
                                        listOf(m.parameterSize, m.family, Workspace.humanSize(m.sizeBytes)).filter { it.isNotBlank() }.joinToString(" · "),
                                        style = MetaStyle,
                                    )
                                }
                            }
                        }
                    }
                    TextButton(onClick = { controller.refreshModels() }, shape = ControlShape) {
                        Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(18.dp), tint = AgentColors.Text2)
                        Spacer(Modifier.width(8.dp))
                        Text("Refresh list", color = AgentColors.Text2)
                    }
                }
                Caption("Models with tool calling work best (qwen3, qwen2.5, llama3.1 and newer, mistral, gpt-oss). Others fall back to text tool mode")

                Label("Temperature  ${"%.2f".format(temp)}")
                Slider(value = temp, onValueChange = { temp = it }, onValueChangeFinished = { s.temperature = temp }, valueRange = 0f..1.5f)

                Label("Context window  $ctxSize tokens" + if (backend == com.mobileagent.app.data.Backend.OPENAI && s.serverContext > 0) " · server ${s.serverContext}" else "")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(4096, 8192, 16384, 32768, 65536, 131072).forEach { n ->
                        FilterChip(
                            selected = ctxSize == n,
                            onClick = { ctxSize = n; s.contextSize = n },
                            label = { Text("${n / 1024}k", style = CodeStyle) },
                            shape = ControlShape,
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = AgentColors.Raised, selectedLabelColor = AgentColors.Text),
                        )
                    }
                }
                Caption("A bigger window remembers more but needs more memory on the Ollama machine")

                SwitchRow("Thinking", "Sends think=true to reasoning models. Turns itself off for models without it", think) {
                    think = it; s.think = it
                }
                SwitchRow(
                    "Compact tool set",
                    "Sends only the core tools (files, shell, Termux, apps, screen, web, skills) so requests fit small models and short context windows. On automatically for the phone's own model",
                    compact,
                ) { compact = it; s.compactTools = it }
                SwitchRow("Send screenshots to the model", "For vision models like qwen2.5vl or gemma3. Lets the agent look at screens it can't read as text", vision) {
                    vision = it; s.visionScreens = it
                }
            }

            // ---------------- Agent ----------------
            Section("Agent") {
                Label("Approvals")
                ApprovalMode.entries.forEach { m ->
                    Row(
                        Modifier.fillMaxWidth().clickable { mode = m; s.approvalMode = m },
                        verticalAlignment = Alignment.Top,
                    ) {
                        RadioButton(selected = mode == m, onClick = { mode = m; s.approvalMode = m })
                        Column(Modifier.padding(top = 12.dp, bottom = 8.dp)) {
                            Text(m.label, style = MaterialTheme.typography.bodyMedium)
                            Caption(m.detail)
                        }
                    }
                }
                Label("Step limit per task  $steps")
                Slider(
                    value = steps.toFloat(), onValueChange = { steps = it.toInt() },
                    onValueChangeFinished = { s.maxSteps = steps }, valueRange = 5f..150f,
                )
                OutlinedTextField(
                    value = custom,
                    onValueChange = { custom = it; s.customInstructions = it },
                    label = { Text("Custom instructions") },
                    placeholder = { Text("Added to every task, e.g. answer in German") },
                    shape = ControlShape,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp),
                )
            }

            key(refreshKey) {
                // ---------------- Phone control ----------------
                Section("Phone control") {
                    val on = PhoneControlService.isRunning
                    Caption("Lets the agent see the app on screen and tap, type and scroll in it. A small pill shows what it is doing, with Stop and Allow buttons, while it works in other apps")
                    PermRow("Accessibility service", if (on) "On" else "Off · tap to open Accessibility settings, then Mobile Agent phone control", on) {
                        startSafely(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                    val bubble = com.mobileagent.app.device.FloatingBubble.canDrawOverApps(ctx)
                    PermRow(
                        "Floating bubble",
                        if (on || bubble) "Shown on top of other apps while the agent works and Mobile Agent is not on screen. Drag it to move it"
                        else "Off · allow Display over other apps to see the agent's status, Stop and Allow on top of any app",
                        on || bubble,
                    ) {
                        com.mobileagent.app.device.FloatingBubble.requestPermission(ctx)
                    }
                    if (!on) {
                        Caption("If Android says the setting is restricted: open App info, tap the ⋮ menu, choose Allow restricted settings, then try again")
                        OutlinedButton(onClick = {
                            startSafely(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)))
                        }, shape = ControlShape) { Text("Open App info") }
                    }
                }

                // ---------------- Phone access ----------------
                Section("Storage and installs") {
                    val storage = Workspace.hasAllFilesAccess(ctx)
                    PermRow("All files access", if (storage) "Workspace: ${Workspace.root(ctx).absolutePath}" else "Lets the agent use your whole storage and share files with Termux", storage) {
                        if (Build.VERSION.SDK_INT >= 30) {
                            startSafely(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName)))
                        } else {
                            legacyStorage.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
                        }
                    }
                    val install = ctx.packageManager.canRequestPackageInstalls()
                    PermRow("Install apps", if (install) "The agent can open the installer for APKs it builds" else "Needed to install APKs the agent builds", install) {
                        startSafely(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName)))
                    }
                    val notif = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
                    PermRow("Notifications", "Progress while the agent works in the background", notif) {
                        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else startSafely(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
                    }
                }

                // ---------------- Termux ----------------
                Section("Termux sandbox") {
                    val installed = TermuxBridge.isInstalled(ctx)
                    val granted = TermuxBridge.hasPermission(ctx)
                    Caption("A full Linux environment for the agent: bash, pkg, python, git, Java, aapt2, d8 and apksigner. APK builds on the phone run here")
                    StepRow(1, "Install Termux", installed, if (installed) "Installed" else "From F-Droid or GitHub, not the Play Store") {
                        startSafely(Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/com.termux/")))
                    }
                    StepRow(2, "Allow Run commands in Termux", granted, if (granted) "Allowed" else "Tap to allow") {
                        termuxPermission.launch(TermuxBridge.PERMISSION)
                    }
                    StepRow(3, "Run the first-time command", false, "Copies a command and opens Termux. Paste it, press Enter and allow storage") {
                        copyText(ctx, TermuxBridge.FIRST_TIME_COMMAND)
                        Toast.makeText(ctx, "Copied. Paste it in Termux and press Enter", Toast.LENGTH_LONG).show()
                        ctx.packageManager.getLaunchIntentForPackage(TermuxBridge.PACKAGE)?.let { startSafely(it) }
                    }
                    StepRow(4, "Install build tools", false, "Runs sandbox/setup-termux.sh. Takes a few minutes") {
                        if (!installed || !granted) {
                            Toast.makeText(ctx, "Finish steps 1 to 3 first", Toast.LENGTH_SHORT).show()
                        } else {
                            app.skills.refresh()
                            val script = java.io.File(Workspace.root(ctx), "sandbox/setup-termux.sh").absolutePath
                            runTermux("bash '$script' 2>&1 | tee ~/mobileagent-setup.log | tail -n 40", 2400)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { runTermux("echo Termux OK; uname -a; command -v apkbuild javac aapt2 d8 apksigner || true", 60) },
                            enabled = installed && granted && !termuxBusy, shape = ControlShape,
                        ) { Text("Test Termux") }
                        OutlinedButton(
                            onClick = {
                                runTermux("command -v ollama >/dev/null || pkg install -y ollama >/dev/null 2>&1; (nohup ollama serve > ~/ollama.log 2>&1 &) ; sleep 3; tail -n 5 ~/ollama.log", 900)
                            },
                            enabled = installed && granted && !termuxBusy, shape = ControlShape,
                        ) { Text("Start Ollama in Termux") }
                    }
                }
            }

            // ---------------- Help ----------------
            Section("Connecting to Ollama") {
                val ip = DeviceTools.localIp() ?: "unknown"
                Text("Ollama on your PC", style = MaterialTheme.typography.bodyMedium)
                Caption("Set the environment variable OLLAMA_HOST=0.0.0.0 on the PC and restart Ollama. Allow port 11434 in the firewall. Put the phone on the same Wi-Fi and enter http://<PC-IP>:11434 above. ipconfig on the PC shows its IP")
                Text("Ollama on this phone", style = MaterialTheme.typography.bodyMedium)
                Caption("Tap Start Ollama in Termux, pull a small model in Termux with ollama pull qwen3:1.7b, then use http://localhost:11434")
                Text("This phone  $ip", style = MetaStyle)
            }

            Section("Data") {
                Text("Workspace  ${Workspace.root(ctx).absolutePath}", style = MetaStyle)
                Text("Skills  ${app.skills.dir.absolutePath}", style = MetaStyle)
                OutlinedButton(onClick = { confirmClear = true }, shape = ControlShape) { Text("Delete all chats", color = AgentColors.Negative) }
                val version = remember {
                    try {
                        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
                    } catch (e: Exception) {
                        ""
                    }
                }
                Text("Mobile Agent $version · Geist type by Vercel, OFL", style = MetaStyle)
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    termuxOutput?.let { out ->
        AlertDialog(
            onDismissRequest = { if (!termuxBusy) termuxOutput = null },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            title = { Text(if (termuxBusy) "Running in Termux" else "Termux output", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (termuxBusy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = AgentColors.Accent)
                    Surface(color = AgentColors.Deep, shape = ControlShape, modifier = Modifier.border(1.dp, AgentColors.Hairline, ControlShape)) {
                        Text(out, style = CodeStyle, color = AgentColors.Text2, modifier = Modifier.padding(12.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { termuxOutput = null }, enabled = !termuxBusy, shape = ControlShape) { Text("Close") }
            },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            title = { Text("Delete all chats?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("Every saved conversation is removed. Files in the workspace stay.", color = AgentColors.Text2) },
            confirmButton = {
                TextButton(onClick = { controller.clearAllChats(); confirmClear = false }, shape = ControlShape) { Text("Delete", color = AgentColors.Negative) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }, shape = ControlShape) { Text("Cancel", color = AgentColors.Text2) } },
        )
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .background(AgentColors.Card, PanelShape)
            .border(1.dp, AgentColors.Hairline, PanelShape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = AgentColors.Text2, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted)
}

@Composable
private fun StatusText(text: String, state: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Dot(state)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MetaStyle, color = AgentColors.Text2)
    }
}

/** 1 ok, 0 not set, -1 failed */
@Composable
private fun Dot(state: Int) {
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
}

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Caption(detail)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = AgentColors.Text, checkedThumbColor = AgentColors.Page),
        )
    }
}

@Composable
private fun PermRow(title: String, detail: String, granted: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Dot(if (granted) 1 else 0)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Caption(detail)
        }
        if (!granted) TextButton(onClick = onClick, shape = ControlShape) { Text("Turn on", color = AgentColors.Text) }
    }
}

@Composable
private fun StepRow(n: Int, title: String, done: Boolean, detail: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(24.dp)
                .background(if (done) AgentColors.Raised else AgentColors.Deep, ControlShape)
                .border(1.dp, AgentColors.Hairline, ControlShape),
            contentAlignment = Alignment.Center,
        ) {
            if (done) {
                Icon(Icons.Outlined.Check, "Done", modifier = Modifier.size(16.dp), tint = AgentColors.Positive)
            } else {
                Text("$n", style = MetaStyle, color = AgentColors.Text2)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Caption(detail)
        }
    }
}
