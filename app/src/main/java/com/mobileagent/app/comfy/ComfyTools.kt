package com.mobileagent.app.comfy

import com.mobileagent.app.agent.Args
import com.mobileagent.app.agent.Param
import com.mobileagent.app.agent.Risk
import com.mobileagent.app.agent.ToolContext
import com.mobileagent.app.agent.ToolSpec
import com.mobileagent.app.data.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The built-in ComfyUI server: image generation (Ming), image-to-video (MiniMax H3 4-step),
 * any imported API workflow, and workflow management.
 */
object ComfyTools {
    private const val IMAGE_WORKFLOW = "ming_image"
    private const val KREA_WORKFLOW = "krea2_image"

    private const val VIDEO_WORKFLOW = "minimax_h3_i2v"

    private val imageExt = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

    private fun ToolContext.client(): ComfyClient {
        val url = settings.comfyUrl
        if (url.isBlank()) throw IllegalStateException("ComfyUI address is not set. Ask the user to add it in Mobile Agent > MCP servers > ComfyUI (e.g. http://192.168.1.20:8188).")
        return ComfyClient(url)
    }

    private fun ToolContext.workflows(): ComfyWorkflows = ComfyWorkflows(app)

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            "comfy_status",
            "Check the ComfyUI server: address, GPU/VRAM, queue and the workflows you can run.",
            emptyList(),
            Risk.READ,
        ) { status() },
        ToolSpec(
            "comfy_generate_image",
            "Generate an image with ComfyUI using one of two models. model=\"krea2\": Krea 2 Turbo, fast, photoreal and illustrated images, characters, stickers, scenes. " +
                "model=\"ming\": Ming Image design model, best for posters, logos, emblems, layouts and readable text. " +
                "If the user did not say which model to use, ASK them (Krea 2 or Ming Image) before calling this tool. " +
                "Write a detailed visual prompt; put text to render in double quotes. Saves the image to the workspace and shows it in the chat.",
            listOf(
                Param("model", "string", "krea2 or ming (ask the user if they did not choose)"),
                Param("prompt", "string", "Detailed description of the image"),
                Param("aspect_ratio", "string", "e.g. 1:1, 16:9, 9:16, 4:3, 3:4, 3:2, 2:3 (default 1:1)", false),
                Param("seed", "integer", "Seed for a repeatable result (default random)", false),
                Param("steps", "integer", "Sampling steps (default 8 for krea2, 12 for ming)", false),
                Param("megapixels", "number", "Output size in megapixels, default 1", false),
                Param("expand_prompt", "boolean", "Let the workflow's text model expand the prompt first (slower). Default on for krea2, off for ming; turn it off when your prompt is already detailed", false),
            ),
            Risk.WRITE,
        ) { generateImage(it) },
        ToolSpec(
            "comfy_image_to_video",
            "Animate an image into a video with sound (MiniMax H3 image-to-video). The image becomes the first frame; refer to it in the prompt as image 1. " +
                "Good prompts describe the fixed scene, then SHOT 1 / SHOT 2 / SHOT 3 with camera moves, then an Audio: line. Takes minutes. Saves the MP4 to the workspace.",
            listOf(
                Param("image", "string", "First-frame image: a workspace path (uploaded automatically) or a file already in ComfyUI's input folder"),
                Param("prompt", "string", "Scene, shots, camera moves and audio"),
                Param("seconds", "number", "Video length in seconds, default 5", false),
                Param("aspect_ratio", "string", "e.g. 1:1, 16:9, 9:16 (default 1:1)", false),
                Param("megapixels", "number", "Frame size in megapixels, default 0.4 (bigger is much slower)", false),
                Param("fast", "boolean", "Use the 4-step Lightning LoRA (default true). false = full 20-step model, slower but higher quality", false),
                Param("steps", "integer", "Override the step count (default 4 fast / 20 full)", false),
                Param("seed", "integer", "Seed (default random)", false),
                Param("timeout_sec", "integer", "How long to wait, default 3600", false),
            ),
            Risk.WRITE,
        ) { imageToVideo(it) },
        ToolSpec("comfy_list_workflows", "List the ComfyUI workflows available to comfy_run_workflow.", emptyList(), Risk.READ) {
            val list = workflows().list()
            if (list.isEmpty()) "No workflows." else list.joinToString("\n") { "- $it" } +
                "\nUse comfy_describe_workflow(name) to see its nodes and inputs."
        },
        ToolSpec(
            "comfy_describe_workflow",
            "Show a workflow's nodes and editable inputs as nodeId.input = value, so you can override them in comfy_run_workflow.",
            listOf(Param("name", "string", "Workflow name")),
            Risk.READ,
        ) { a -> ComfyWorkflows.describe(workflows().load(a.str("name"))) },
        ToolSpec(
            "comfy_run_workflow",
            "Run any imported ComfyUI workflow with input overrides. Seeds are randomized unless you set them. Outputs are saved to the workspace.",
            listOf(
                Param("name", "string", "Workflow name (see comfy_list_workflows)"),
                Param("overrides", "object", "Map of \"nodeId.input\" to value, e.g. {\"6.text\": \"a red fox\", \"3.steps\": 20}", false),
                Param("upload", "object", "Map of \"nodeId.input\" to a workspace file to upload first, e.g. {\"10.image\": \"photos/me.jpg\"}", false),
                Param("timeout_sec", "integer", "How long to wait, default 1800", false),
            ),
            Risk.WRITE,
        ) { runWorkflow(it) },
        ToolSpec(
            "comfy_import_workflow",
            "Add a ComfyUI workflow (API format JSON, exported with Workflow > Export (API)) so it can be run with comfy_run_workflow.",
            listOf(Param("path", "string", "Path to the .json file"), Param("name", "string", "Short name, default the file name", false)),
            Risk.WRITE,
        ) { a ->
            val f = file(a.str("path"))
            if (!f.isFile) "Error: not found: ${f.path}" else {
                val name = workflows().import(f, if (a.has("name")) a.str("name") else null)
                "Imported workflow '$name'.\n\n" + ComfyWorkflows.describe(workflows().load(name))
            }
        },
        ToolSpec("comfy_cancel", "Stop the workflow ComfyUI is running right now.", emptyList(), Risk.WRITE) {
            client().interrupt()
            "Sent interrupt to ComfyUI"
        },
    )

    private fun ToolContext.status(): String {
        val url = settings.comfyUrl
        if (url.isBlank()) return "ComfyUI address not set (MCP servers > ComfyUI)."
        val c = ComfyClient(url)
        val sb = StringBuilder("ComfyUI at $url\n")
        try {
            val stats = c.systemStats()
            val sys = stats.optJSONObject("system")
            sb.append("version: ").append(sys?.optString("comfyui_version") ?: "?").append('\n')
            val devices = stats.optJSONArray("devices") ?: JSONArray()
            for (i in 0 until devices.length()) {
                val d = devices.optJSONObject(i) ?: continue
                sb.append("gpu: ").append(d.optString("name")).append(" · VRAM free ")
                    .append(Workspace.humanSize(d.optLong("vram_free"))).append(" of ").append(Workspace.humanSize(d.optLong("vram_total"))).append('\n')
            }
            val q = c.queue()
            sb.append("queue: ").append(q.optJSONArray("queue_running")?.length() ?: 0).append(" running, ")
                .append(q.optJSONArray("queue_pending")?.length() ?: 0).append(" waiting\n")
        } catch (e: Exception) {
            sb.append("NOT REACHABLE: ${e.message}\nOn the PC, start ComfyUI with --listen 0.0.0.0 and allow port 8188 in the firewall.\n")
        }
        sb.append("workflows: ").append(workflows().list().joinToString())
        return sb.toString()
    }

    private suspend fun ToolContext.generateImage(a: Args): String {
        val model = a.strOr("model", "").trim().lowercase().replace(" ", "")
        return when {
            model.startsWith("krea") -> generateKrea(a)
            model.startsWith("ming") -> generateMing(a)
            else -> "Error: choose model \"krea2\" or \"ming\". Ask the user which one they want if they have not said."
        }
    }

    /** Sets a ResolutionSelector's aspect ratio, matching "9:16" to the server's "9:16 (Portrait)" style names. Returns an error or null. */
    private fun setAspect(c: ComfyClient, wf: JSONObject, node: String, wanted: String): String? {
        val options = c.choices("ResolutionSelector", "aspect_ratio")
        val pick = if (options.isEmpty()) wanted else options.firstOrNull { it.equals(wanted, true) }
            ?: options.firstOrNull { it.startsWith("$wanted ") || it.startsWith("$wanted(") }
            ?: return "Error: aspect ratio '$wanted' is not offered. Options: ${options.joinToString()}"
        ComfyWorkflows.setInput(wf, node, "aspect_ratio", pick)
        return null
    }

    private suspend fun ToolContext.generateKrea(a: Args): String {
        val c = client()
        val wf = workflows().load(KREA_WORKFLOW)
        ComfyWorkflows.setInput(wf, "30:19", "value", a.str("prompt"))
        val explicit = mutableSetOf<String>()
        if (a.has("seed")) {
            ComfyWorkflows.setInput(wf, "30:3", "seed", a.int("seed", 0).toLong()); explicit.add("30:3.seed")
        }
        if (a.has("steps")) ComfyWorkflows.setInput(wf, "30:3", "steps", a.int("steps", 8).coerceIn(1, 60))
        if (a.has("megapixels")) ComfyWorkflows.setInput(wf, "49", "megapixels", a.json.optDouble("megapixels", 1.0).coerceIn(0.25, 4.0))
        if (a.has("expand_prompt")) ComfyWorkflows.setInput(wf, "30:24", "value", a.bool("expand_prompt", true))
        if (a.has("aspect_ratio")) setAspect(c, wf, "49", a.str("aspect_ratio").trim().substringBefore(" "))?.let { return it }
        ComfyWorkflows.randomizeSeeds(wf, explicit)
        progress("ComfyUI: queued Krea 2 image")
        val (id, outputs) = c.run(wf, a.int("timeout_sec", 900).toLong()) { progress(it) }
        return finish(c, id, outputs, "Krea 2 image")
    }

    private suspend fun ToolContext.generateMing(a: Args): String {
        val c = client()
        val wf = workflows().load(IMAGE_WORKFLOW)
        ComfyWorkflows.setInput(wf, "80:77", "value", a.str("prompt"))
        val explicit = mutableSetOf<String>()
        if (a.has("seed")) {
            ComfyWorkflows.setInput(wf, "80:26", "noise_seed", a.int("seed", 0).toLong()); explicit.add("80:26.noise_seed")
        }
        if (a.has("steps")) ComfyWorkflows.setInput(wf, "80:21", "steps", a.int("steps", 12).coerceIn(1, 100))
        if (a.has("megapixels")) {
            val mp = a.json.optDouble("megapixels", 1.0).coerceIn(0.25, 4.0)
            ComfyWorkflows.setInput(wf, "75", "megapixels", mp)
        }
        ComfyWorkflows.setInput(wf, "80:76", "switch", a.bool("expand_prompt", false))
        if (a.has("aspect_ratio")) setAspect(c, wf, "75", a.str("aspect_ratio").trim().substringBefore(" "))?.let { return it }
        ComfyWorkflows.randomizeSeeds(wf, explicit)
        progress("ComfyUI: queued image")
        val (id, outputs) = c.run(wf, a.int("timeout_sec", 900).toLong()) { progress(it) }
        return finish(c, id, outputs, "Ming image")
    }

    private suspend fun ToolContext.imageToVideo(a: Args): String {
        val c = client()
        val wf = workflows().load(VIDEO_WORKFLOW)
        val imageArg = a.str("image")
        val local = file(imageArg)
        val inputName = if (local.isFile) {
            progress("Uploading ${local.name} to ComfyUI")
            c.upload(local)
        } else imageArg
        ComfyWorkflows.setInput(wf, "114", "image", inputName)
        ComfyWorkflows.setInput(wf, "105:104", "prompt", a.str("prompt"))
        ComfyWorkflows.setInput(wf, "105:111", "value", a.json.optDouble("seconds", 5.0).coerceIn(1.0, 30.0))
        if (a.has("megapixels")) ComfyWorkflows.setInput(wf, "115", "megapixels", a.json.optDouble("megapixels", 0.4).coerceIn(0.1, 2.0))
        if (a.has("aspect_ratio")) {
            val wanted = a.str("aspect_ratio").trim()
            val options = c.choices("ResolutionSelector", "aspect_ratio")
            val pick = if (options.isEmpty()) wanted else options.firstOrNull { it.equals(wanted, true) }
                ?: options.firstOrNull { it.startsWith("$wanted ") || it.startsWith("$wanted(") }
                ?: return "Error: aspect ratio '$wanted' is not offered. Options: ${options.joinToString()}"
            ComfyWorkflows.setInput(wf, "115", "aspect_ratio", pick)
        }
        val fast = a.bool("fast", true)
        ComfyWorkflows.setInput(wf, "105:126", "value", fast)
        if (a.has("steps")) ComfyWorkflows.setInput(wf, if (fast) "105:125" else "105:124", "value", a.int("steps", if (fast) 4 else 20).coerceIn(1, 60))
        val explicit = mutableSetOf<String>()
        if (a.has("seed")) {
            ComfyWorkflows.setInput(wf, "105:15", "noise_seed", a.int("seed", 0).toLong()); explicit.add("105:15.noise_seed")
        }
        ComfyWorkflows.randomizeSeeds(wf, explicit)
        progress("ComfyUI: queued video")
        val (id, outputs) = c.run(wf, a.int("timeout_sec", 3600).toLong()) { progress(it) }
        return finish(c, id, outputs, "video")
    }

    private suspend fun ToolContext.runWorkflow(a: Args): String {
        val c = client()
        val name = a.str("name")
        val wf = workflows().load(name)
        val explicit = mutableSetOf<String>()
        fun parseMap(key: String): JSONObject? = when (val v = a.json.opt(key)) {
            is JSONObject -> v
            is String -> if (v.isBlank()) null else JSONObject(v)
            else -> null
        }
        parseMap("upload")?.let { up ->
            up.keys().forEach { k ->
                val f = file(up.optString(k))
                if (!f.isFile) throw IllegalArgumentException("upload file not found: ${f.path}")
                progress("Uploading ${f.name}")
                val uploaded = c.upload(f)
                ComfyWorkflows.setInput(wf, k.substringBeforeLast('.'), k.substringAfterLast('.'), uploaded)
                explicit.add(k)
            }
        }
        parseMap("overrides")?.let { ov ->
            ov.keys().forEach { k ->
                if (!k.contains('.')) throw IllegalArgumentException("override keys look like nodeId.input, got '$k'")
                ComfyWorkflows.setInput(wf, k.substringBeforeLast('.'), k.substringAfterLast('.'), ov.opt(k))
                explicit.add(k)
            }
        }
        ComfyWorkflows.randomizeSeeds(wf, explicit)
        progress("ComfyUI: queued $name")
        val (id, outputs) = c.run(wf, a.int("timeout_sec", 1800).toLong()) { progress(it) }
        return finish(c, id, outputs, "output")
    }

    private fun ToolContext.finish(c: ComfyClient, id: String, outputs: List<ComfyOutput>, kind: String): String {
        if (outputs.isEmpty()) return "ComfyUI finished (prompt $id) but produced no saved files. Check that the workflow has a Save node."
        val dir = ComfyWorkflows(app).outputDir
        val saved = mutableListOf<File>()
        for (o in outputs) {
            progress("Downloading ${o.filename}")
            val dest = Workspace.uniqueFile(dir, o.filename.substringAfterLast('/'))
            c.download(o, dest)
            saved.add(dest)
            attachFile(dest.absolutePath)
        }
        val firstImage = saved.firstOrNull { it.extension.lowercase() in imageExt }
        if (firstImage != null && settings.visionScreens) attachImage(firstImage.absolutePath)
        return "ComfyUI finished the $kind (prompt $id). Saved:\n" +
            saved.joinToString("\n") { "- ${show(it)} (${Workspace.humanSize(it.length())})" } +
            "\nThe user can see it in the chat. Use open_file to open it or share_file to send it."
    }
}
