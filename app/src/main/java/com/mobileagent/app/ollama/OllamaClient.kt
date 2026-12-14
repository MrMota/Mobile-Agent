package com.mobileagent.app.ollama

import com.mobileagent.app.data.ToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

class OllamaException(message: String, val status: Int = -1) : IOException(message)

data class ModelInfo(val name: String, val sizeBytes: Long, val parameterSize: String, val family: String)

data class ChatResult(
    val content: String,
    val thinking: String,
    val toolCalls: List<ToolCall>,
    val doneReason: String,
    val promptTokens: Int,
    val outputTokens: Int,
    /** The model that actually answered, when a router reports it (freellmapi's X-Routed-Via). */
    val routedVia: String = "",
)

/** Minimal Ollama REST client (no extra libraries): /api/tags, /api/version, streaming /api/chat. */
class OllamaClient(private val baseUrl: String) : LlmBackend {

    private fun open(path: String, method: String, readTimeoutMs: Int): HttpURLConnection {
        val conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = readTimeoutMs
        conn.setRequestProperty("Accept", "application/json")
        return conn
    }

    private fun readError(conn: HttpURLConnection, code: Int): OllamaException {
        val body = try {
            conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: IOException) {
            ""
        }
        val msg = try {
            JSONObject(body).optString("error").ifBlank { body }
        } catch (e: Exception) {
            body
        }
        return OllamaException(msg.ifBlank { "HTTP $code" }, code)
    }

    override fun version(): String {
        val conn = open("/api/version", "GET", 10_000)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw readError(conn, code)
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(text).optString("version", "?")
        } finally {
            conn.disconnect()
        }
    }

    override fun listModels(): List<ModelInfo> {
        val conn = open("/api/tags", "GET", 15_000)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw readError(conn, code)
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONObject(text).optJSONArray("models") ?: JSONArray()
            val out = mutableListOf<ModelInfo>()
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                val details = m.optJSONObject("details")
                out.add(
                    ModelInfo(
                        name = m.optString("name", m.optString("model")),
                        sizeBytes = m.optLong("size", 0),
                        parameterSize = details?.optString("parameter_size", "") ?: "",
                        family = details?.optString("family", "") ?: "",
                    )
                )
            }
            return out.sortedBy { it.name }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Streams a chat completion. [onDelta] receives the full content and thinking so far.
     * Cancelling the calling coroutine closes the connection immediately.
     */
    override suspend fun chat(body: JSONObject, onDelta: (String, String) -> Unit): ChatResult = coroutineScope {
        val conn = open("/api/chat", "POST", 15 * 60_000)
        val watcher = launch {
            try {
                awaitCancellation()
            } finally {
                conn.disconnect()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) throw readError(conn, code)

                val content = StringBuilder()
                val thinking = StringBuilder()
                val calls = mutableListOf<ToolCall>()
                var doneReason = ""
                var promptTokens = 0
                var outputTokens = 0
                var lastEmit = 0L

                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val o = try {
                            JSONObject(line)
                        } catch (e: Exception) {
                            continue
                        }
                        if (o.has("error")) throw OllamaException(o.optString("error"))
                        val m = o.optJSONObject("message")
                        if (m != null) {
                            if (!m.isNull("content")) content.append(m.optString("content", ""))
                            if (!m.isNull("thinking")) thinking.append(m.optString("thinking", ""))
                            m.optJSONArray("tool_calls")?.let { arr -> calls.addAll(parseToolCalls(arr)) }
                        }
                        val done = o.optBoolean("done", false)
                        val now = System.currentTimeMillis()
                        if (done || now - lastEmit > 60) {
                            lastEmit = now
                            onDelta(content.toString(), thinking.toString())
                        }
                        if (done) {
                            doneReason = o.optString("done_reason", "stop")
                            promptTokens = o.optInt("prompt_eval_count", 0)
                            outputTokens = o.optInt("eval_count", 0)
                            break
                        }
                    }
                }
                ChatResult(content.toString(), thinking.toString(), calls, doneReason, promptTokens, outputTokens)
            }
        } finally {
            watcher.cancel()
        }
    }

    companion object {
        fun parseToolCalls(arr: JSONArray): List<ToolCall> {
            val out = mutableListOf<ToolCall>()
            for (i in 0 until arr.length()) {
                val call = arr.optJSONObject(i) ?: continue
                val fn = call.optJSONObject("function") ?: call
                val name = fn.optString("name")
                if (name.isBlank()) continue
                val args = when (val a = fn.opt("arguments")) {
                    is JSONObject -> a.toString()
                    is String -> a.ifBlank { "{}" }
                    else -> "{}"
                }
                out.add(ToolCall(call.optString("id").ifBlank { "call_" + UUID.randomUUID().toString().take(8) }, name, args))
            }
            return out
        }
    }
}
