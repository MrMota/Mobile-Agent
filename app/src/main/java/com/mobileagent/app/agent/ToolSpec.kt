package com.mobileagent.app.agent

import android.content.Context
import com.mobileagent.app.data.AppSettings
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.skills.SkillManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class Risk { READ, WRITE, RISKY }

data class Param(
    val name: String,
    val type: String,
    val description: String,
    val required: Boolean = true,
)

class ToolContext(
    val app: Context,
    val settings: AppSettings,
    val skills: SkillManager,
    /** Updates the status line under the chat ("Downloading 45%…"). */
    val progress: (String) -> Unit,
) {
    val root: File get() = Workspace.root(app)

    /** Image (file path) produced by the current tool call, sent to vision models. */
    var pendingImage: String? = null
    fun attachImage(path: String) {
        pendingImage = path
    }

    /** Files produced by the current tool call, shown in the chat (image thumbnails, open buttons). */
    val pendingFiles = mutableListOf<String>()
    fun attachFile(path: String) {
        pendingFiles.add(path)
    }
    /** Set by the agent loop for each call: records files before they change, for Undo. */
    var recorder: Checkpoints.Recorder? = null

    /** Back up [f] before changing it. Returns a note for the result when no undo is possible. */
    fun checkpoint(f: File): String {
        val r = recorder ?: return ""
        return try {
            if (r.snapshot(f)) "" else " (no undo: larger than 50 MB)"
        } catch (e: Exception) {
            " (no undo: backup failed)"
        }
    }

    fun file(path: String?): File = Workspace.resolve(app, path)
    fun show(f: File): String = Workspace.display(app, f)
}

class Args(val json: JSONObject) {
    fun has(name: String): Boolean = json.has(name) && !json.isNull(name)

    fun str(name: String): String {
        if (!has(name)) throw IllegalArgumentException("Missing required argument '$name'")
        return json.get(name).toString()
    }

    fun strOr(name: String, default: String): String =
        if (has(name)) json.get(name).toString() else default

    fun int(name: String, default: Int): Int = when (val v = json.opt(name)) {
        is Number -> v.toInt()
        is String -> v.trim().toDoubleOrNull()?.toInt() ?: default
        else -> default
    }

    fun bool(name: String, default: Boolean): Boolean = when (val v = json.opt(name)) {
        is Boolean -> v
        is String -> v.equals("true", true) || v == "1" || v.equals("yes", true)
        is Number -> v.toInt() != 0
        else -> default
    }
}

class ToolSpec(
    val name: String,
    val description: String,
    val params: List<Param>,
    val risk: Risk,
    /** JSON schema for the parameters, used instead of [params] (MCP tools). */
    val rawSchema: JSONObject? = null,
    val run: suspend ToolContext.(Args) -> String,
) {
    /** Output comes from outside (web, other apps, MCP): sent to the model marked as untrusted data. */
    var untrusted: Boolean = false

    private fun parameters(): JSONObject {
        rawSchema?.let { raw ->
            val copy = JSONObject(raw.toString())
            if (!copy.has("type")) copy.put("type", "object")
            if (!copy.has("properties")) copy.put("properties", JSONObject())
            return copy
        }
        val props = JSONObject()
        val required = JSONArray()
        for (p in params) {
            props.put(p.name, JSONObject().put("type", p.type).put("description", p.description))
            if (p.required) required.put(p.name)
        }
        return JSONObject().put("type", "object").put("properties", props).put("required", required)
    }

    fun schema(): JSONObject =
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("parameters", parameters()),
            )

    /** One line per parameter, for prompts in text-tool mode. */
    fun signature(): String {
        val ps = if (rawSchema != null) {
            val props = rawSchema.optJSONObject("properties")
            val req = rawSchema.optJSONArray("required")
            val reqSet = mutableSetOf<String>()
            if (req != null) for (i in 0 until req.length()) reqSet.add(req.optString(i))
            val names = mutableListOf<String>()
            props?.keys()?.forEach { k ->
                val t = props.optJSONObject(k)?.optString("type", "any") ?: "any"
                names.add(k + (if (k in reqSet) "" else "?") + ": " + t)
            }
            names.joinToString(", ")
        } else {
            params.joinToString(", ") { p -> p.name + (if (p.required) "" else "?") + ": " + p.type }
        }
        return "$name($ps) — $description"
    }
}

fun clip(text: String, max: Int = 20_000): String =
    if (text.length <= max) text
    else text.substring(0, max * 3 / 4) + "\n\n[... ${text.length - max} characters omitted ...]\n\n" + text.takeLast(max / 4)

/** Pretty one-line summary of tool arguments for the UI. */
fun summarizeArgs(arguments: String, max: Int = 160): String {
    val o = try {
        JSONObject(arguments)
    } catch (e: Exception) {
        return arguments.take(max)
    }
    val parts = mutableListOf<String>()
    val keys = o.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        var v = o.opt(k)?.toString() ?: ""
        v = v.replace("\n", "⏎ ")
        if (v.length > 80) v = v.take(77) + "…"
        parts.add(if (k == "command" || k == "path" || k == "url" || k == "query" || k == "name") v else "$k=$v")
    }
    return parts.joinToString("  ").take(max)
}
