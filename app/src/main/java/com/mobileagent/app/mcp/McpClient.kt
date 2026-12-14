package com.mobileagent.app.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class McpException(message: String) : IOException(message)

data class McpTool(
    val name: String,
    val description: String,
    val inputSchema: JSONObject,
    val readOnly: Boolean,
)

data class McpContent(val text: String, val images: List<Pair<String, String>>) // (mimeType, base64)

/**
 * Minimal MCP client over HTTP. Supports the Streamable HTTP transport (POST JSON-RPC, JSON or SSE
 * replies, Mcp-Session-Id) and the older HTTP+SSE transport (URLs ending in /sse).
 */
class McpClient(private val url: String, private val headers: Map<String, String>) {
    private val ids = AtomicInteger(1)
    private var sessionId: String? = null
    private var protocolVersion = "2025-06-18"
    private var initialized = false
    private var legacy: LegacySse? = null
    var serverName: String = ""
        private set

    private val isLegacy: Boolean get() = url.trimEnd('/').endsWith("/sse")

    @Synchronized
    fun ensureInitialized() {
        if (initialized) return
        val params = JSONObject()
            .put("protocolVersion", protocolVersion)
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "Mobile Agent").put("version", "1.2.0"))
        val result = request("initialize", params, 30_000)
        protocolVersion = result.optString("protocolVersion", protocolVersion)
        serverName = result.optJSONObject("serverInfo")?.optString("name").orEmpty()
        notify("notifications/initialized")
        initialized = true
    }

    fun listTools(): List<McpTool> {
        ensureInitialized()
        val out = mutableListOf<McpTool>()
        var cursor: String? = null
        var pages = 0
        do {
            val params = JSONObject()
            if (cursor != null) params.put("cursor", cursor)
            val result = request("tools/list", params, 30_000)
            val arr = result.optJSONArray("tools") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val ann = t.optJSONObject("annotations")
                out.add(
                    McpTool(
                        name = t.optString("name"),
                        description = t.optString("description").ifBlank { t.optString("title") },
                        inputSchema = t.optJSONObject("inputSchema") ?: JSONObject().put("type", "object"),
                        readOnly = ann?.optBoolean("readOnlyHint", false) ?: false,
                    )
                )
            }
            cursor = result.optString("nextCursor").ifBlank { null }
            pages++
        } while (cursor != null && pages < 20)
        return out
    }

    fun callTool(name: String, arguments: JSONObject, timeoutMs: Int): Pair<McpContent, Boolean> {
        ensureInitialized()
        val result = request("tools/call", JSONObject().put("name", name).put("arguments", arguments), timeoutMs)
        val texts = mutableListOf<String>()
        val images = mutableListOf<Pair<String, String>>()
        val content = result.optJSONArray("content") ?: JSONArray()
        for (i in 0 until content.length()) {
            val c = content.optJSONObject(i) ?: continue
            when (c.optString("type")) {
                "text" -> texts.add(c.optString("text"))
                "image" -> images.add(c.optString("mimeType", "image/png") to c.optString("data"))
                "resource" -> {
                    val r = c.optJSONObject("resource")
                    texts.add("[resource ${r?.optString("uri")}]\n" + (r?.optString("text") ?: ""))
                }
                "resource_link" -> texts.add("[link] ${c.optString("name")} ${c.optString("uri")}")
                else -> texts.add(c.toString())
            }
        }
        if (texts.isEmpty()) result.optJSONObject("structuredContent")?.let { texts.add(it.toString(2)) }
        return McpContent(texts.joinToString("\n"), images) to result.optBoolean("isError", false)
    }

    fun close() {
        legacy?.close()
        legacy = null
        initialized = false
        sessionId = null
    }

    // ---------------- JSON-RPC ----------------

    private fun request(method: String, params: JSONObject, timeoutMs: Int): JSONObject {
        val id = ids.getAndIncrement()
        val msg = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params)
        val reply = if (isLegacy) legacySse().request(msg, id, timeoutMs) else post(msg, id, timeoutMs, retry = true)
            ?: throw McpException("No reply to $method")
        reply.optJSONObject("error")?.let { err ->
            throw McpException("${err.optString("message", "error")} (code ${err.optInt("code")})")
        }
        return reply.optJSONObject("result") ?: JSONObject()
    }

    private fun notify(method: String) {
        val msg = JSONObject().put("jsonrpc", "2.0").put("method", method)
        try {
            if (isLegacy) legacySse().send(msg) else post(msg, null, 15_000, retry = false)
        } catch (e: IOException) {
            // notifications are best effort
        }
    }

    private fun applyHeaders(conn: HttpURLConnection) {
        headers.forEach { (k, v) -> if (k.isNotBlank()) conn.setRequestProperty(k, v) }
    }

    private fun post(msg: JSONObject, id: Int?, timeoutMs: Int, retry: Boolean): JSONObject? {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json, text/event-stream")
            if (initialized || msg.optString("method") == "notifications/initialized") {
                conn.setRequestProperty("MCP-Protocol-Version", protocolVersion)
            }
            sessionId?.let { conn.setRequestProperty("Mcp-Session-Id", it) }
            applyHeaders(conn)
            conn.outputStream.use { it.write(msg.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.getHeaderField("Mcp-Session-Id")?.let { sessionId = it }
            if (code == 404 && sessionId != null && retry && msg.optString("method") != "initialize") {
                // session expired: start over once
                initialized = false
                sessionId = null
                ensureInitialized()
                return post(msg, id, timeoutMs, retry = false)
            }
            if (code == 202 || code == 204) return null
            if (code !in 200..299) {
                val body = conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(400).orEmpty()
                throw McpException("HTTP $code${if (body.isNotBlank()) ": $body" else ""}")
            }
            if (id == null) return null
            val type = conn.contentType.orEmpty()
            return if (type.contains("text/event-stream")) {
                readSse(BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)), id)
            } else {
                val text = conn.inputStream.bufferedReader().use { it.readText() }.trim()
                if (text.startsWith("[")) {
                    val arr = JSONArray(text)
                    (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { it.optInt("id", -1) == id }
                } else if (text.isEmpty()) null else JSONObject(text)
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Reads SSE events until the JSON-RPC response with [id] arrives. */
    private fun readSse(reader: BufferedReader, id: Int): JSONObject? {
        reader.use { r ->
            val data = StringBuilder()
            while (true) {
                val line = r.readLine() ?: break
                when {
                    line.startsWith("data:") -> data.append(line.removePrefix("data:").trimStart()).append('\n')
                    line.isEmpty() -> {
                        if (data.isNotEmpty()) {
                            val json = data.toString().trim()
                            data.clear()
                            try {
                                val o = JSONObject(json)
                                if (o.optInt("id", -1) == id && (o.has("result") || o.has("error"))) return o
                            } catch (e: Exception) {
                                // ignore non-JSON events
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    // ---------------- legacy HTTP+SSE ----------------

    private fun legacySse(): LegacySse {
        legacy?.let { if (it.alive) return it }
        val l = LegacySse(url, headers)
        l.start()
        legacy = l
        return l
    }

    private inner class LegacySse(private val sseUrl: String, private val hdrs: Map<String, String>) {
        @Volatile
        var alive = true
        private val endpoint = CompletableFuture<String>()
        private val pending = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
        private var conn: HttpURLConnection? = null

        fun start() {
            Thread {
                try {
                    val c = URL(sseUrl).openConnection() as HttpURLConnection
                    conn = c
                    c.connectTimeout = 15_000
                    c.readTimeout = 0
                    c.setRequestProperty("Accept", "text/event-stream")
                    hdrs.forEach { (k, v) -> if (k.isNotBlank()) c.setRequestProperty(k, v) }
                    if (c.responseCode !in 200..299) throw McpException("HTTP ${c.responseCode} opening $sseUrl")
                    BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { r ->
                        var event = "message"
                        val data = StringBuilder()
                        while (alive) {
                            val line = r.readLine() ?: break
                            when {
                                line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                                line.startsWith("data:") -> data.append(line.removePrefix("data:").trimStart()).append('\n')
                                line.isEmpty() -> {
                                    val d = data.toString().trim()
                                    data.clear()
                                    if (event == "endpoint" && d.isNotEmpty()) {
                                        endpoint.complete(URL(URL(sseUrl), d).toString())
                                    } else if (d.isNotEmpty()) {
                                        try {
                                            val o = JSONObject(d)
                                            val id = o.optInt("id", -1)
                                            pending.remove(id)?.complete(o)
                                        } catch (e: Exception) {
                                            // ignore
                                        }
                                    }
                                    event = "message"
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    endpoint.completeExceptionally(e)
                    pending.values.forEach { it.completeExceptionally(e) }
                } finally {
                    alive = false
                }
            }.apply { isDaemon = true }.start()
        }

        private fun endpointUrl(): String = try {
            endpoint.get(20, TimeUnit.SECONDS)
        } catch (e: Exception) {
            throw McpException("SSE server did not send its message endpoint: ${e.cause?.message ?: e.message}")
        }

        fun send(msg: JSONObject) {
            val c = URL(endpointUrl()).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"
                c.doOutput = true
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                c.setRequestProperty("Content-Type", "application/json")
                hdrs.forEach { (k, v) -> if (k.isNotBlank()) c.setRequestProperty(k, v) }
                c.outputStream.use { it.write(msg.toString().toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                if (code !in 200..299) throw McpException("HTTP $code posting to SSE endpoint")
            } finally {
                c.disconnect()
            }
        }

        fun request(msg: JSONObject, id: Int, timeoutMs: Int): JSONObject {
            val f = CompletableFuture<JSONObject>()
            pending[id] = f
            send(msg)
            return try {
                f.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                pending.remove(id)
                throw McpException("Timed out after ${timeoutMs / 1000}s")
            } catch (e: Exception) {
                throw McpException(e.cause?.message ?: e.message ?: "SSE error")
            }
        }

        fun close() {
            alive = false
            try { conn?.disconnect() } catch (e: Exception) { /* ignore */ }
        }
    }
}
