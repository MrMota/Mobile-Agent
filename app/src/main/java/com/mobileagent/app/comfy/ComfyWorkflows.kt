package com.mobileagent.app.comfy

import android.content.Context
import com.mobileagent.app.data.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** ComfyUI workflows (API format JSON) kept in <workspace>/comfyui/workflows. */
class ComfyWorkflows(private val app: Context) {

    val dir: File get() = File(Workspace.root(app), "comfyui/workflows").apply { mkdirs() }
    val outputDir: File get() = File(Workspace.root(app), "comfyui/output").apply { mkdirs() }

    private var copiedTo: String? = null

    @Synchronized
    fun ensureBundled() {
        val d = dir
        if (copiedTo == d.absolutePath) return
        // Replaced by minimax_h3_i2v in 1.2.1
        File(d, "i2v_4step.json").delete()
        // After an app update the bundled workflows are copied again (the tools depend on their node ids).
        // A copy the user changed is kept next to it as <name>.json.bak.
        val versionCode = try {
            @Suppress("DEPRECATION")
            app.packageManager.getPackageInfo(app.packageName, 0).versionCode.toString()
        } catch (e: Exception) {
            ""
        }
        val marker = File(d, ".bundled-version")
        val upgraded = (if (marker.isFile) marker.readText().trim() else "") != versionCode
        val names = app.assets.list("comfyui/workflows") ?: emptyArray()
        for (n in names) {
            val target = File(d, n)
            val bundled = app.assets.open("comfyui/workflows/$n").use { it.readBytes() }
            if (!target.exists()) {
                target.writeBytes(bundled)
            } else if (upgraded && !target.readBytes().contentEquals(bundled)) {
                target.copyTo(File(d, "$n.bak"), overwrite = true)
                target.writeBytes(bundled)
            }
        }
        try { marker.writeText(versionCode) } catch (e: Exception) { /* read-only storage: copy again next time */ }
        copiedTo = d.absolutePath
    }

    fun list(): List<String> {
        ensureBundled()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.map { it.nameWithoutExtension }?.sorted() ?: emptyList()
    }

    fun load(name: String): JSONObject {
        ensureBundled()
        val f = File(dir, name.removeSuffix(".json") + ".json")
        if (!f.exists()) throw IOException("No workflow named '$name'. Available: ${list().joinToString()}")
        return JSONObject(f.readText())
    }

    /** Imports an API-format workflow file. Returns its name. */
    fun import(source: File, name: String?): String {
        val text = source.readText()
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IOException("Not a JSON object: ${e.message}")
        }
        validateApiFormat(json)
        val clean = slug(name?.ifBlank { null } ?: source.nameWithoutExtension)
        File(dir, "$clean.json").writeText(json.toString(2))
        return clean
    }

    fun importText(text: String, name: String): String {
        val json = JSONObject(text)
        validateApiFormat(json)
        val clean = slug(name)
        File(dir, "$clean.json").writeText(json.toString(2))
        return clean
    }

    fun delete(name: String): Boolean = File(dir, "$name.json").delete()

    companion object {
        fun slug(s: String): String = s.lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_').ifEmpty { "workflow" }

        fun validateApiFormat(json: JSONObject) {
            if (json.has("nodes") && json.has("links")) {
                throw IOException("This is a UI workflow. In ComfyUI use Workflow > Export (API) and import that file instead.")
            }
            var nodes = 0
            json.keys().forEach { k ->
                val n = json.optJSONObject(k)
                if (n != null && n.has("class_type")) nodes++
            }
            if (nodes == 0) throw IOException("No ComfyUI nodes found (expected API format: {\"id\": {\"class_type\": ..., \"inputs\": {...}}})")
        }

        /** Lists every node and its editable (non-link) inputs. */
        fun describe(wf: JSONObject): String {
            val sb = StringBuilder()
            val ids = mutableListOf<String>()
            wf.keys().forEach { ids.add(it) }
            ids.sortWith(compareBy({ it.substringBefore(':').toIntOrNull() ?: Int.MAX_VALUE }, { it }))
            for (id in ids) {
                val n = wf.optJSONObject(id) ?: continue
                val cls = n.optString("class_type")
                if (cls == "PixaromaNote" || cls == "PixaromaLabel" || cls == "Note" || cls == "MarkdownNote") continue
                val title = n.optJSONObject("_meta")?.optString("title").orEmpty()
                sb.append("[").append(id).append("] ").append(cls)
                if (title.isNotBlank() && title != cls) sb.append(" — ").append(title)
                sb.append('\n')
                val inputs = n.optJSONObject("inputs") ?: continue
                inputs.keys().forEach { key ->
                    val v = inputs.opt(key)
                    if (v !is JSONArray) {
                        var shown = v.toString().replace("\n", "⏎ ")
                        if (shown.length > 120) shown = shown.take(117) + "…"
                        sb.append("    ").append(id).append('.').append(key).append(" = ").append(shown).append('\n')
                    }
                }
            }
            return sb.toString()
        }

        /** Sets nodeId.input. Keeps Pixaroma's LoadImageMini state in sync when the image changes. */
        fun setInput(wf: JSONObject, nodeId: String, input: String, value: Any?) {
            val node = wf.optJSONObject(nodeId) ?: throw IOException("Node $nodeId not found in the workflow")
            val inputs = node.optJSONObject("inputs") ?: JSONObject().also { node.put("inputs", it) }
            if (inputs.opt(input) is JSONArray && value !is JSONArray) {
                throw IOException("$nodeId.$input is connected to another node; change the source node instead")
            }
            inputs.put(input, value ?: JSONObject.NULL)
            if (input == "image" && value is String && inputs.has("LoadImageMiniState")) {
                try {
                    val st = JSONObject(inputs.optString("LoadImageMiniState"))
                    st.put("orig_name", value)
                    inputs.put("LoadImageMiniState", st.toString())
                } catch (e: Exception) {
                    // leave state as is
                }
            }
        }

        /** Updates a field inside a JSON string input (e.g. Pixaroma DurationState). */
        fun setStateField(wf: JSONObject, nodeId: String, input: String, field: String, value: Any) {
            val inputs = wf.optJSONObject(nodeId)?.optJSONObject("inputs") ?: throw IOException("Node $nodeId not found")
            val st = try {
                JSONObject(inputs.optString(input, "{}"))
            } catch (e: Exception) {
                JSONObject()
            }
            st.put(field, value)
            inputs.put(input, st.toString())
        }

        /** Gives every seed input a new random value unless it was set explicitly. */
        fun randomizeSeeds(wf: JSONObject, except: Set<String>) {
            wf.keys().forEach { id ->
                val inputs = wf.optJSONObject(id)?.optJSONObject("inputs") ?: return@forEach
                for (key in listOf("seed", "noise_seed")) {
                    if (inputs.has(key) && inputs.opt(key) !is JSONArray && "$id.$key" !in except) {
                        inputs.put(key, kotlin.random.Random.nextLong(1, 1L shl 48))
                    }
                }
            }
        }
    }
}
