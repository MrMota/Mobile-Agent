package com.mobileagent.app.comfy

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

class ComfyException(message: String) : IOException(message)

data class ComfyOutput(val filename: String, val subfolder: String, val type: String, val nodeId: String)

/** ComfyUI REST client: queue a workflow (API format), poll history, upload inputs, download outputs. */
class ComfyClient(baseUrl: String) {
    private val base = baseUrl.trim().trimEnd('/')
    private val clientId = UUID.randomUUID().toString()

    private fun open(path: String, method: String = "GET", timeoutMs: Int = 30_000): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 10_000
        c.readTimeout = timeoutMs
        return c
    }

    private fun getJson(path: String): JSONObject {
        val c = open(path)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw ComfyException("HTTP $code for $path")
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    fun systemStats(): JSONObject = getJson("/system_stats")

    fun queue(): JSONObject = getJson("/queue")

    fun objectInfo(nodeClass: String): JSONObject? = try {
        getJson("/object_info/" + URLEncoder.encode(nodeClass, "UTF-8")).optJSONObject(nodeClass)
    } catch (e: Exception) {
        null
    }

    /** Valid choices for a combo input, e.g. ResolutionSelector.aspect_ratio. */
    fun choices(nodeClass: String, input: String): List<String> {
        val info = objectInfo(nodeClass) ?: return emptyList()
        val inputs = info.optJSONObject("input") ?: return emptyList()
        for (group in listOf("required", "optional")) {
            val spec = inputs.optJSONObject(group)?.optJSONArray(input) ?: continue
            val first = spec.opt(0)
            if (first is JSONArray) return (0 until first.length()).map { first.optString(it) }
            // newer COMBO format: ["COMBO", {"options": [...]}]
            val opts = spec.optJSONObject(1)?.optJSONArray("options")
            if (opts != null) return (0 until opts.length()).map { opts.optString(it) }
        }
        return emptyList()
    }

    fun queuePrompt(workflow: JSONObject): String {
        val c = open("/prompt", "POST")
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject().put("prompt", workflow).put("client_id", clientId)
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw ComfyException("ComfyUI rejected the workflow: " + describeError(text))
            val o = JSONObject(text)
            val nodeErrors = o.optJSONObject("node_errors")
            if (nodeErrors != null && nodeErrors.length() > 0) throw ComfyException("ComfyUI rejected the workflow: " + describeError(text))
            return o.optString("prompt_id").ifBlank { throw ComfyException("No prompt_id in reply: $text") }
        } finally {
            c.disconnect()
        }
    }

    private fun describeError(text: String): String = try {
        val o = JSONObject(text)
        val sb = StringBuilder()
        o.optJSONObject("error")?.let { e -> sb.append(e.optString("message")).append(" ").append(e.optString("details")) }
        o.optJSONObject("node_errors")?.let { ne ->
            ne.keys().forEach { node ->
                val n = ne.optJSONObject(node)
                val errs = n?.optJSONArray("errors")
                val cls = n?.optString("class_type").orEmpty()
                if (errs != null) for (i in 0 until errs.length()) {
                    val e = errs.optJSONObject(i)
                    sb.append("\n- node $node ($cls): ").append(e?.optString("message")).append(" ").append(e?.optString("details"))
                }
            }
        }
        sb.toString().trim().ifBlank { text.take(600) }
    } catch (e: Exception) {
        text.take(600)
    }

    fun history(promptId: String): JSONObject? {
        val h = getJson("/history/$promptId")
        return h.optJSONObject(promptId)
    }

    fun interrupt() {
        val c = open("/interrupt", "POST")
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write("{}".toByteArray()) }
            c.responseCode
        } finally {
            c.disconnect()
        }
    }

    /** Uploads an image or video to ComfyUI's input folder. Returns the name to use in Load nodes. */
    fun upload(file: File): String {
        val boundary = "----MobileAgent" + UUID.randomUUID().toString().replace("-", "")
        val c = open("/upload/image", "POST", 120_000)
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            c.outputStream.use { os ->
                fun w(s: String) = os.write(s.toByteArray(Charsets.UTF_8))
                w("--$boundary\r\nContent-Disposition: form-data; name=\"image\"; filename=\"${file.name}\"\r\n")
                w("Content-Type: application/octet-stream\r\n\r\n")
                file.inputStream().use { it.copyTo(os) }
                w("\r\n--$boundary\r\nContent-Disposition: form-data; name=\"overwrite\"\r\n\r\ntrue\r\n")
                w("--$boundary\r\nContent-Disposition: form-data; name=\"type\"\r\n\r\ninput\r\n")
                w("--$boundary--\r\n")
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw ComfyException("Upload failed: HTTP $code $text")
            val o = JSONObject(text)
            val sub = o.optString("subfolder")
            val name = o.optString("name", file.name)
            return if (sub.isBlank()) name else "$sub/$name"
        } finally {
            c.disconnect()
        }
    }

    fun download(out: ComfyOutput, dest: File) {
        val q = "filename=" + URLEncoder.encode(out.filename, "UTF-8") +
            "&subfolder=" + URLEncoder.encode(out.subfolder, "UTF-8") +
            "&type=" + URLEncoder.encode(out.type, "UTF-8")
        val c = open("/view?$q", "GET", 300_000)
        try {
            if (c.responseCode !in 200..299) throw ComfyException("Download failed: HTTP ${c.responseCode} for ${out.filename}")
            dest.parentFile?.mkdirs()
            c.inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
        } finally {
            c.disconnect()
        }
    }

    /** Queues the workflow and waits until it finishes. Returns the output files. */
    suspend fun run(workflow: JSONObject, timeoutSec: Long, onProgress: (String) -> Unit): Pair<String, List<ComfyOutput>> {
        val id = queuePrompt(workflow)
        val start = System.currentTimeMillis()
        var lastQueueCheck = 0L
        while (true) {
            val elapsed = (System.currentTimeMillis() - start) / 1000
            if (elapsed > timeoutSec) {
                throw ComfyException("Still running after ${timeoutSec}s (prompt $id). It keeps going in ComfyUI; check again with comfy_status or raise timeout_sec.")
            }
            val h = try { history(id) } catch (e: Exception) { null }
            if (h != null) {
                val status = h.optJSONObject("status")
                val statusStr = status?.optString("status_str").orEmpty()
                if (statusStr == "error") throw ComfyException("ComfyUI failed: " + executionError(status))
                val completed = status?.optBoolean("completed", false) ?: false
                val outputs = parseOutputs(h.optJSONObject("outputs"))
                if (completed || statusStr == "success") return id to outputs
            }
            if (System.currentTimeMillis() - lastQueueCheck > 6000) {
                lastQueueCheck = System.currentTimeMillis()
                onProgress(queueText(id, elapsed))
            }
            delay(2000)
        }
    }

    private fun queueText(id: String, elapsed: Long): String = try {
        val q = queue()
        val running = q.optJSONArray("queue_running") ?: JSONArray()
        val pending = q.optJSONArray("queue_pending") ?: JSONArray()
        fun has(arr: JSONArray): Int {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONArray(i) ?: continue
                if (item.optString(1) == id) return i
            }
            return -1
        }
        when {
            has(running) >= 0 -> "ComfyUI rendering · ${elapsed}s"
            has(pending) >= 0 -> "ComfyUI queue · ${has(pending) + running.length()} ahead"
            else -> "ComfyUI finishing · ${elapsed}s"
        }
    } catch (e: Exception) {
        "ComfyUI working · ${elapsed}s"
    }

    private fun executionError(status: JSONObject?): String {
        val msgs = status?.optJSONArray("messages") ?: return "unknown error"
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONArray(i) ?: continue
            if (m.optString(0) == "execution_error") {
                val d = m.optJSONObject(1)
                return "node ${d?.optString("node_id")} (${d?.optString("node_type")}): ${d?.optString("exception_message")?.trim()}"
            }
        }
        return "unknown error"
    }

    companion object {
        fun parseOutputs(outputs: JSONObject?): List<ComfyOutput> {
            if (outputs == null) return emptyList()
            val all = mutableListOf<ComfyOutput>()
            outputs.keys().forEach { node ->
                val o = outputs.optJSONObject(node) ?: return@forEach
                o.keys().forEach { key ->
                    val arr = o.optJSONArray(key)
                    if (arr != null) for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val fn = item.optString("filename")
                        if (fn.isNotBlank()) all.add(ComfyOutput(fn, item.optString("subfolder"), item.optString("type", "output"), node))
                    }
                }
            }
            val saved = all.filter { it.type == "output" }
            return (saved.ifEmpty { all }).distinctBy { it.subfolder + "/" + it.filename }
        }
    }
}
