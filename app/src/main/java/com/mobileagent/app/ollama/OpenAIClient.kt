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

/** What the agent needs from a model server. */
interface LlmBackend {
    fun version(): String
    fun listModels(): List<ModelInfo>

    /** [body] is the Ollama-style request the agent builds; each backend translates it. */
    suspend fun chat(body: JSONObject, onDelta: (String, String) -> Unit): ChatResult
}

/**
 * OpenAI-compatible chat server: llama.cpp llama-server, LM Studio, vLLM, LocalAI, Jan, OpenRouter...
 * Streams /v1/chat/completions (SSE) with tool calling.
 */
class OpenAIClient(baseUrl: String, private val apiKey: String) : LlmBackend {
    private val base = baseUrl.trim().trimEnd('/')

    private fun open(path: String, method: String, readTimeoutMs: Int): HttpURLConnection {
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = readTimeoutMs
        conn.setRequestProperty("Accept", "application/json")
        if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $apiKey")
        return conn
    }

    private fun error(conn: HttpURLConnection, code: Int): OllamaException {
        val body = try {
            conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: IOException) {
            ""
        }
        val msg = try {
            val o = JSONObject(body)
            o.optJSONObject("error")?.optString("message")?.ifBlank { null } ?: o.optString("error").ifBlank { o.optString("message") }
        } catch (e: Exception) {
            body
        }
        return OllamaException((msg ?: "").ifBlank { "HTTP $code" }.take(600), code)
    }

    override fun version(): String {
        listModels()
        return "OpenAI-compatible"
    }

    /** llama.cpp: context window from GET /props (null for servers without it). */
    fun serverContext(): Int? {
        val root = base.removeSuffix("/v1")
        return try {
            val conn = URL("$root/props").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 5000
            try {
                if (conn.responseCode != 200) return null
                val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val n = o.optJSONObject("default_generation_settings")?.optInt("n_ctx", 0) ?: 0
                (if (n > 0) n else o.optInt("n_ctx", 0)).takeIf { it > 0 }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }

    /** llama.cpp: GET /health is 200 once the model is loaded (503 while loading). */
    fun health(): Boolean {
        val root = base.removeSuffix("/v1")
        return try {
            val conn = URL("$root/health").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 5000
            try {
                conn.responseCode == 200
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            false
        }
    }

    override fun listModels(): List<ModelInfo> {
        val conn = open("/models", "GET", 15_000)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw error(conn, code)
            val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val arr = o.optJSONArray("data") ?: o.optJSONArray("models") ?: JSONArray()
            val out = mutableListOf<ModelInfo>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("id").ifBlank { m.optString("name", m.optString("model")) }
                if (id.isNotBlank()) out.add(ModelInfo(id, 0, "", m.optString("owned_by", "")))
            }
            val sorted = out.sortedBy { it.name }
            // Routers such as freellmapi accept model "auto" (they pick an available model per request)
            // but often leave it out of /models, so it is always offered first.
            return if (sorted.any { it.name.equals(AUTO_MODEL, ignoreCase = true) }) {
                sorted.sortedByDescending { it.name.equals(AUTO_MODEL, ignoreCase = true) }
            } else {
                listOf(ModelInfo(AUTO_MODEL, 0, "", "the server picks an available model")) + sorted
            }
        } finally {
            conn.disconnect()
        }
    }

    override suspend fun chat(body: JSONObject, onDelta: (String, String) -> Unit): ChatResult = coroutineScope {
        val conn = open("/chat/completions", "POST", 15 * 60_000)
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
                conn.setRequestProperty("Accept", "text/event-stream")
                conn.outputStream.use { it.write(translate(body).toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) throw error(conn, code)

                val content = StringBuilder()
                val thinking = StringBuilder()
                val calls = sortedMapOf<Int, Triple<StringBuilder, StringBuilder, StringBuilder>>() // id, name, args
                var finish = ""
                var promptTokens = 0
                var outputTokens = 0
                var lastEmit = 0L
                // Routers such as freellmapi name the upstream model; shown when a reply comes back empty
                val routed = try {
                    java.net.URLDecoder.decode(conn.getHeaderField("X-Routed-Via") ?: "", "UTF-8")
                } catch (e: Exception) {
                    ""
                }
                var sawData = false
                val plainBody = StringBuilder() // a server that ignores stream:true answers with one JSON body
                var errorEvent = false

                fun serverError(o: JSONObject) {
                    when (val e = o.opt("error")) {
                        is JSONObject -> throw OllamaException(e.optString("message", "server error"))
                        is String -> if (e.isNotBlank()) throw OllamaException(e)
                    }
                }

                fun handle(o: JSONObject) {
                    serverError(o)
                    o.optJSONObject("usage")?.let {
                        promptTokens = it.optInt("prompt_tokens", promptTokens)
                        outputTokens = it.optInt("completion_tokens", outputTokens)
                    }
                    val choice = o.optJSONArray("choices")?.optJSONObject(0) ?: return
                    val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message") ?: JSONObject()
                    if (!delta.isNull("content")) content.append(delta.optString("content", ""))
                    for (k in listOf("reasoning_content", "reasoning")) {
                        if (delta.has(k) && !delta.isNull(k)) thinking.append(delta.optString(k, ""))
                    }
                    delta.optJSONArray("tool_calls")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val tc = arr.optJSONObject(i) ?: continue
                            val idx = tc.optInt("index", i)
                            val slot = calls.getOrPut(idx) { Triple(StringBuilder(), StringBuilder(), StringBuilder()) }
                            val id = tc.optString("id")
                            if (id.isNotBlank() && slot.first.isEmpty()) slot.first.append(id)
                            tc.optJSONObject("function")?.let { fn ->
                                if (!fn.isNull("name")) slot.second.append(fn.optString("name", ""))
                                when (val a = fn.opt("arguments")) {
                                    is String -> slot.third.append(a)
                                    is JSONObject -> slot.third.append(a.toString())
                                    else -> Unit
                                }
                            }
                        }
                    }
                    val fr = choice.optString("finish_reason")
                    if (fr.isNotBlank() && fr != "null") finish = fr
                }

                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val raw = reader.readLine() ?: break
                        val line = raw.trim()
                        if (line.startsWith("event:")) {
                            errorEvent = line.removePrefix("event:").trim().equals("error", ignoreCase = true)
                            continue
                        }
                        if (!line.startsWith("data:")) {
                            if (!sawData && line.isNotEmpty() && !line.startsWith(":")) plainBody.append(raw).append('\n')
                            continue
                        }
                        sawData = true
                        val data = line.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        val o = try {
                            JSONObject(data)
                        } catch (e: Exception) {
                            if (errorEvent) throw OllamaException(data.ifBlank { "server error" })
                            continue
                        }
                        if (errorEvent && !o.has("error")) throw OllamaException(o.optString("message", data))
                        handle(o)
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 60) {
                            lastEmit = now
                            onDelta(content.toString(), thinking.toString())
                        }
                    }
                }
                if (!sawData && plainBody.isNotBlank()) {
                    val o = try {
                        JSONObject(plainBody.toString())
                    } catch (e: Exception) {
                        throw OllamaException("The server sent something that is not a chat reply: " + plainBody.take(200))
                    }
                    handle(o)
                }
                onDelta(content.toString(), thinking.toString())
                val toolCalls = calls.values.mapNotNull { (id, name, args) ->
                    if (name.isBlank()) null
                    else ToolCall(id.toString().ifBlank { "call_" + UUID.randomUUID().toString().take(8) }, name.toString(), args.toString().ifBlank { "{}" })
                }
                ChatResult(content.toString(), thinking.toString(), toolCalls, finish.ifBlank { "stop" }, promptTokens, outputTokens, routed)
            }
        } finally {
            watcher.cancel()
        }
    }

    companion object {
        /** Model name that lets a router (freellmapi and similar) choose the model itself. */
        const val AUTO_MODEL = "auto"

        /** Ollama-style request -> OpenAI chat completions request. */
        fun translate(body: JSONObject): JSONObject {
            val out = JSONObject()
                .put("model", body.optString("model"))
                .put("stream", true)
                .put("stream_options", JSONObject().put("include_usage", true))
            body.optJSONObject("options")?.let { opts ->
                if (opts.has("temperature")) out.put("temperature", opts.optDouble("temperature"))
            }
            body.optJSONArray("tools")?.let { if (it.length() > 0) out.put("tools", it) }

            val messages = JSONArray()
            val pendingIds = ArrayDeque<String>()
            val src = body.optJSONArray("messages") ?: JSONArray()
            for (i in 0 until src.length()) {
                val m = src.optJSONObject(i) ?: continue
                when (val role = m.optString("role")) {
                    "assistant" -> {
                        val o = JSONObject().put("role", "assistant")
                        val calls = m.optJSONArray("tool_calls")
                        pendingIds.clear()
                        if (calls != null && calls.length() > 0) {
                            val arr = JSONArray()
                            for (j in 0 until calls.length()) {
                                val c = calls.optJSONObject(j) ?: continue
                                val fn = c.optJSONObject("function") ?: continue
                                val id = c.optString("id").ifBlank { "call_${i}_$j" }
                                pendingIds.addLast(id)
                                val args = when (val a = fn.opt("arguments")) {
                                    is JSONObject -> a.toString()
                                    is String -> a
                                    else -> "{}"
                                }
                                arr.put(
                                    JSONObject().put("id", id).put("type", "function")
                                        .put("function", JSONObject().put("name", fn.optString("name")).put("arguments", args)),
                                )
                            }
                            o.put("tool_calls", arr)
                            val text = m.optString("content")
                            o.put("content", if (text.isBlank()) JSONObject.NULL else text)
                        } else {
                            o.put("content", m.optString("content"))
                        }
                        messages.put(o)
                    }
                    "tool" -> {
                        val id = m.optString("tool_call_id").ifBlank { pendingIds.removeFirstOrNull() ?: "call_$i" }
                        if (m.optString("tool_call_id").isNotBlank()) pendingIds.remove(id)
                        messages.put(JSONObject().put("role", "tool").put("tool_call_id", id).put("content", m.optString("content")))
                    }
                    else -> {
                        val images = m.optJSONArray("images")
                        if (images != null && images.length() > 0) {
                            val parts = JSONArray().put(JSONObject().put("type", "text").put("text", m.optString("content")))
                            for (j in 0 until images.length()) {
                                parts.put(
                                    JSONObject().put("type", "image_url")
                                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64," + images.optString(j))),
                                )
                            }
                            messages.put(JSONObject().put("role", role).put("content", parts))
                        } else {
                            messages.put(JSONObject().put("role", role).put("content", m.optString("content")))
                        }
                    }
                }
            }
            out.put("messages", messages)
            return out
        }
    }
}
