package com.mobileagent.app.comfy

import com.mobileagent.app.AgentApp
import com.mobileagent.app.agent.AgentService
import com.mobileagent.app.agent.Args
import com.mobileagent.app.agent.ToolContext
import com.mobileagent.app.data.Workspace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Runs ComfyUI image and video jobs for the Image and Video tabs, outside the chat agent, using the
 * same tools the agent calls. Lives for the whole app, so leaving a tab does not stop a render.
 */
object Studio {
    enum class Kind { IMAGE, VIDEO }

    data class Running(val kind: Kind, val progress: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var current: Job? = null

    private val _running = MutableStateFlow<Running?>(null)
    val running: StateFlow<Running?> = _running.asStateFlow()

    private val _error = MutableStateFlow<Pair<Kind, String>?>(null)
    val error: StateFlow<Pair<Kind, String>?> = _error.asStateFlow()

    /** Files produced by the latest job of each kind. */
    private val _latest = MutableStateFlow<Map<Kind, List<String>>>(emptyMap())
    val latest: StateFlow<Map<Kind, List<String>>> = _latest.asStateFlow()

    /** Bumped when files are added or removed, so the Library and pickers reload. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    /** Image chosen as the first frame in the Video tab (absolute path). */
    val videoStart = MutableStateFlow<String?>(null)

    fun configured(): Boolean = AgentApp.instance.settings.comfyEnabled && AgentApp.instance.settings.comfyUrl.isNotBlank()

    fun generateImage(model: String, prompt: String, aspectRatio: String, expand: Boolean) = run(
        Kind.IMAGE, "comfy_generate_image",
        JSONObject().put("model", model).put("prompt", prompt).put("aspect_ratio", aspectRatio).put("expand_prompt", expand),
    )

    fun animate(image: String, prompt: String, seconds: Int, aspectRatio: String, fast: Boolean) = run(
        Kind.VIDEO, "comfy_image_to_video",
        JSONObject().put("image", image).put("prompt", prompt).put("seconds", seconds).put("aspect_ratio", aspectRatio).put("fast", fast),
    )

    fun cancel() {
        val url = AgentApp.instance.settings.comfyUrl
        scope.launch(Dispatchers.IO) {
            try {
                if (url.isNotBlank()) ComfyClient(url).interrupt()
            } catch (e: Exception) {
                // server gone: cancelling the wait below is enough
            }
        }
        current?.cancel()
    }

    fun clearError() {
        _error.value = null
    }

    fun changed() {
        _version.value++
    }

    private fun run(kind: Kind, tool: String, args: JSONObject) {
        if (_running.value != null) return
        val app = AgentApp.instance
        val spec = ComfyTools.all().firstOrNull { it.name == tool } ?: return
        _error.value = null
        _running.value = Running(kind, "Queued")
        current = scope.launch {
            AgentService.start(app, if (kind == Kind.IMAGE) "Generating an image" else "Generating a video")
            val ctx = ToolContext(app, app.settings, app.skills) { msg -> _running.value = Running(kind, msg) }
            try {
                val out = withContext(Dispatchers.IO) { spec.run(ctx, Args(args)) }
                if (out.startsWith("Error")) {
                    _error.value = kind to out.removePrefix("Error:").trim()
                } else {
                    _latest.value = _latest.value + (kind to ctx.pendingFiles.toList())
                }
            } catch (e: CancellationException) {
                _error.value = kind to "Cancelled"
            } catch (e: Exception) {
                _error.value = kind to (e.message ?: e.javaClass.simpleName)
            } finally {
                _running.value = null
                _version.value++
                if (!app.controller.running.value) AgentService.stop(app)
            }
        }
    }

    private val imageExt = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
    private val videoExt = setOf("mp4", "webm", "mov", "mkv")

    fun isImage(f: File) = f.extension.lowercase() in imageExt
    fun isVideo(f: File) = f.extension.lowercase() in videoExt

    /** Every image and video the agent or the studio made: ComfyUI output, screenshots, MCP files. Newest first. */
    fun media(): List<File> {
        val app = AgentApp.instance
        val root = Workspace.root(app)
        val dirs = listOf(ComfyWorkflows(app).outputDir, File(root, "screenshots"), File(root, "mcp"))
        return dirs.flatMap { d -> d.walkTopDown().maxDepth(3).filter { it.isFile && (isImage(it) || isVideo(it)) }.toList() }
            .distinctBy { it.absolutePath }
            .sortedByDescending { it.lastModified() }
    }

    /** Copies a picked image into the workspace so ComfyUI can upload it. */
    fun importImage(input: java.io.InputStream, name: String): File {
        val dir = File(Workspace.root(AgentApp.instance), "comfyui/input").apply { mkdirs() }
        val dest = Workspace.uniqueFile(dir, name.ifBlank { "image.jpg" })
        dest.outputStream().use { input.copyTo(it) }
        return dest
    }
}
