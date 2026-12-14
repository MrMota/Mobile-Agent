package com.mobileagent.app.ui

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.app.comfy.Studio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private val imageRatios = listOf("1:1", "9:16", "16:9", "3:4", "4:3", "2:3", "3:2")
private val videoRatios = listOf("1:1", "9:16", "16:9")
private val videoLengths = listOf(3, 5, 8, 10)

// ---------------- shared pieces ----------------

/** Scrolling page with a big title, used by the Image, Video and Media tabs. */
@Composable
fun StudioPage(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PromptGlyph()
                Spacer(Modifier.width(8.dp))
                Text(title, style = MaterialTheme.typography.headlineSmall)
            }
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted, modifier = Modifier.padding(top = 4.dp))
        }
        content()
        Spacer(Modifier.size(8.dp))
    }
}

/** Translucent card so the lab backdrop shows through a little. */
@Composable
fun GlassPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth()
            .background(AgentColors.Card.copy(alpha = 0.78f), PanelShape)
            .border(1.dp, AgentColors.Hairline, PanelShape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = AgentColors.Text2)
}

@Composable
private fun studioFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AgentColors.Accent.copy(alpha = 0.7f),
    unfocusedBorderColor = AgentColors.Hairline,
    cursorColor = AgentColors.Accent,
    focusedContainerColor = AgentColors.Deep.copy(alpha = 0.5f),
    unfocusedContainerColor = AgentColors.Deep.copy(alpha = 0.5f),
)

@Composable
private fun PillRow(options: List<String>, selected: String, onPick: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (o in options) Pill(o, o == selected) { onPick(o) }
    }
}

/** Not set up yet: points to MCP servers > ComfyUI. */
@Composable
private fun ComfySetupCard(onOpen: (Screen) -> Unit) {
    GlassPanel {
        Text("Connect ComfyUI first", style = MaterialTheme.typography.titleMedium)
        Text(
            "Image and Video run on your ComfyUI server. Turn it on and add its address (for example http://192.168.1.20:8188) in Settings > MCP servers > ComfyUI.",
            style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted,
        )
        OutlinedButton(onClick = { onOpen(Screen.MCP) }, shape = ControlShape) { Text("Open ComfyUI settings") }
    }
}

/** Generate / Cancel, the live progress line and the last error. */
@Composable
private fun RunControls(kind: Studio.Kind, label: String, enabled: Boolean, onRun: () -> Unit) {
    val running by Studio.running.collectAsState()
    val error by Studio.error.collectAsState()
    val mine = running?.kind == kind
    val busyElsewhere = running != null && !mine
    if (mine) {
        LinearProgressIndicator(Modifier.fillMaxWidth().clip(ControlShape), color = AgentColors.Accent, trackColor = AgentColors.Raised)
        Text("› " + (running?.progress ?: ""), style = CodeStyle, color = AgentColors.Accent, maxLines = 2, overflow = TextOverflow.Ellipsis)
        OutlinedButton(onClick = { Studio.cancel() }, shape = ControlShape, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
    } else {
        Button(
            onClick = onRun,
            enabled = enabled && !busyElsewhere,
            shape = ControlShape,
            colors = ButtonDefaults.buttonColors(containerColor = AgentColors.Accent, contentColor = AgentColors.Deep),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (busyElsewhere) "Waiting for the other render" else label) }
    }
    val e = error
    if (e != null && e.first == kind && !mine) {
        Text(e.second, style = MaterialTheme.typography.bodySmall, color = AgentColors.Negative)
    }
}

@Composable
fun MediaThumb(f: File, modifier: Modifier = Modifier, crop: Boolean = true, onClick: (() -> Unit)?) {
    val video = Studio.isVideo(f)
    val bmp by produceState<ImageBitmap?>(null, f.absolutePath, f.lastModified()) {
        value = withContext(Dispatchers.IO) { if (video) videoThumb(f.absolutePath) else decodeThumb(f.absolutePath, 720) }
    }
    Box(
        modifier.clip(CardShape).background(AgentColors.Card).border(1.dp, AgentColors.Hairline, CardShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val b = bmp
        if (b != null) {
            Image(b, f.name, contentScale = if (crop) ContentScale.Crop else ContentScale.Fit, modifier = Modifier.fillMaxSize())
        } else {
            Text(f.name, style = MetaStyle, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(8.dp))
        }
        if (video) {
            Icon(
                Icons.Outlined.PlayCircle, "Video", tint = Color.White,
                modifier = Modifier.size(36.dp).background(Color.Black.copy(alpha = 0.35f), androidx.compose.foundation.shape.CircleShape),
            )
        }
    }
}

@Composable
private fun RecentStrip(files: List<File>, onPick: (File) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (f in files) MediaThumb(f, Modifier.size(96.dp)) { onPick(f) }
    }
}

// ---------------- Image tab ----------------

@Composable
fun ImageScreen(onOpen: (Screen) -> Unit) {
    val ctx = LocalContext.current
    var model by rememberSaveable { mutableStateOf("krea2") }
    var prompt by rememberSaveable { mutableStateOf("") }
    var ratio by rememberSaveable { mutableStateOf("9:16") }
    // each workflow's own default: Krea refines the prompt, Ming uses it as written
    var expandKrea by rememberSaveable { mutableStateOf(true) }
    var expandMing by rememberSaveable { mutableStateOf(false) }
    val latest by Studio.latest.collectAsState()
    val version by Studio.version.collectAsState()
    val recent = remember(version) { Studio.media().filter { Studio.isImage(it) }.take(12) }

    StudioPage("Image", "Text to image on your ComfyUI server") {
        if (!Studio.configured()) {
            ComfySetupCard(onOpen)
            return@StudioPage
        }
        GlassPanel {
            FieldLabel("Model")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Krea 2", model == "krea2") { model = "krea2" }
                Pill("Ming Image", model == "ming") { model = "ming" }
            }
            Text(
                if (model == "krea2") "Fast. Photoreal and illustrated scenes, characters, stickers."
                else "Design model. Posters, logos and layouts with readable text: put the words in \"quotes\".",
                style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted,
            )
            FieldLabel("Prompt")
            OutlinedTextField(
                value = prompt, onValueChange = { prompt = it },
                placeholder = { Text("A rain-soaked neon street at night, reflections, cinematic") },
                shape = ControlShape, colors = studioFieldColors(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            )
            FieldLabel("Aspect ratio")
            PillRow(imageRatios, ratio) { ratio = it }
            val expand = if (model == "krea2") expandKrea else expandMing
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Refine prompt", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (model == "krea2") "The workflow's text model rewrites a short prompt into a detailed one. Slower"
                        else "The workflow's text model plans the layout first. Much slower",
                        style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted,
                    )
                }
                Switch(
                    checked = expand,
                    onCheckedChange = { if (model == "krea2") expandKrea = it else expandMing = it },
                    colors = SwitchDefaults.colors(checkedTrackColor = AgentColors.Accent, checkedThumbColor = AgentColors.Deep),
                )
            }
            RunControls(Studio.Kind.IMAGE, "Generate image", prompt.isNotBlank()) {
                Studio.generateImage(model, prompt.trim(), ratio, expand)
            }
        }
        val results = latest[Studio.Kind.IMAGE].orEmpty().map(::File).filter { it.isFile }
        for (f in results) {
            GlassPanel {
                MediaThumb(f, Modifier.fillMaxWidth().aspectRatio(ratioOf(ratio)), crop = false) { openWithApp(ctx, f) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { openWithApp(ctx, f) }, shape = ControlShape) { Text("Open") }
                    OutlinedButton(onClick = { Studio.videoStart.value = f.absolutePath; onOpen(Screen.VIDEO) }, shape = ControlShape) { Text("Animate") }
                }
            }
        }
        if (recent.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Recent", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text("Library ›", style = MaterialTheme.typography.labelLarge, color = AgentColors.Accent, modifier = Modifier.clickable { onOpen(Screen.MEDIA) }.padding(4.dp))
            }
            RecentStrip(recent) { openWithApp(ctx, it) }
        }
    }
}

private fun ratioOf(r: String): Float {
    val parts = r.split(':').mapNotNull { it.trim().toFloatOrNull() }
    return if (parts.size == 2 && parts[1] > 0f) parts[0] / parts[1] else 1f
}

// ---------------- Video tab ----------------

@Composable
fun VideoScreen(onOpen: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val start by Studio.videoStart.collectAsState()
    var prompt by rememberSaveable { mutableStateOf("") }
    var seconds by rememberSaveable { mutableStateOf(5) }
    var ratio by rememberSaveable { mutableStateOf("1:1") }
    var fast by rememberSaveable { mutableStateOf(true) }
    var importError by remember { mutableStateOf<String?>(null) }
    val latest by Studio.latest.collectAsState()
    val version by Studio.version.collectAsState()
    val images = remember(version) { Studio.media().filter { Studio.isImage(it) }.take(16) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importError = null
        try {
            val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: "image.jpg"
            val f = ctx.contentResolver.openInputStream(uri)?.use { Studio.importImage(it, name) }
            if (f != null) {
                Studio.videoStart.value = f.absolutePath
                Studio.changed()
            }
        } catch (e: Exception) {
            importError = "Could not read that image: ${e.message}"
        }
    }

    StudioPage("Video", "Animate an image into a short clip with sound") {
        if (!Studio.configured()) {
            ComfySetupCard(onOpen)
            return@StudioPage
        }
        GlassPanel {
            FieldLabel("First frame")
            val startFile = start?.let(::File)?.takeIf { it.isFile }
            if (startFile != null) {
                MediaThumb(startFile, Modifier.fillMaxWidth().heightIn(max = 320.dp).aspectRatio(1f), crop = false) { openWithApp(ctx, startFile) }
            }
            OutlinedButton(onClick = { pick.launch("image/*") }, shape = ControlShape) {
                Icon(Icons.Outlined.AddPhotoAlternate, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (startFile == null) "Choose from phone" else "Choose another")
            }
            importError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = AgentColors.Negative) }
            if (images.isNotEmpty()) {
                Text("Or pick a generated image", style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted)
                RecentStrip(images) { Studio.videoStart.value = it.absolutePath }
            }
            FieldLabel("Prompt")
            OutlinedTextField(
                value = prompt, onValueChange = { prompt = it },
                placeholder = { Text("Image 1: a robot at a lab bench. SHOT 1: slow push in. SHOT 2: it looks up. Audio: soft hum, beeps") },
                shape = ControlShape, colors = studioFieldColors(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            )
            FieldLabel("Length")
            PillRow(videoLengths.map { "${it}s" }, "${seconds}s") { seconds = it.removeSuffix("s").toInt() }
            FieldLabel("Aspect ratio")
            PillRow(videoRatios, ratio) { ratio = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Fast mode", style = MaterialTheme.typography.bodyMedium)
                    Text(if (fast) "4 steps, a few minutes" else "20 steps, higher quality, much slower", style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted)
                }
                Switch(
                    checked = fast, onCheckedChange = { fast = it },
                    colors = SwitchDefaults.colors(checkedTrackColor = AgentColors.Accent, checkedThumbColor = AgentColors.Deep),
                )
            }
            RunControls(Studio.Kind.VIDEO, "Generate video", startFile != null && prompt.isNotBlank()) {
                Studio.animate(startFile!!.absolutePath, prompt.trim(), seconds, ratio, fast)
            }
        }
        val results = latest[Studio.Kind.VIDEO].orEmpty().map(::File).filter { it.isFile }
        for (f in results) {
            GlassPanel {
                MediaThumb(f, Modifier.fillMaxWidth().aspectRatio(ratioOf(ratio)), crop = false) { openWithApp(ctx, f) }
                Text(f.name, style = CodeStyle, color = AgentColors.Text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
