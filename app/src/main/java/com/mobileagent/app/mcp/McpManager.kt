package com.mobileagent.app.mcp

import android.content.Context
import android.util.Base64
import com.mobileagent.app.agent.Risk
import com.mobileagent.app.agent.ToolSpec
import com.mobileagent.app.agent.clip
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.termux.TermuxBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    /** Termux command that starts this server (for servers the agent created on the phone). */
    val startCommand: String = "",
    val enabled: Boolean = true,
) {
    fun toJson(): JSONObject {
        val h = JSONObject()
        headers.forEach { (k, v) -> h.put(k, v) }
        return JSONObject().put("id", id).put("name", name).put("url", url).put("headers", h)
            .put("start_command", startCommand).put("enabled", enabled)
    }

    companion object {
        fun fromJson(o: JSONObject): McpServerConfig {
            val h = mutableMapOf<String, String>()
            o.optJSONObject("headers")?.let { obj -> obj.keys().forEach { k -> h[k] = obj.optString(k) } }
            return McpServerConfig(
                id = o.optString("id", UUID.randomUUID().toString()),
                name = o.optString("name", "server"),
                url = o.optString("url"),
                headers = h,
                startCommand = o.optString("start_command", ""),
                enabled = o.optBoolean("enabled", true),
            )
        }
    }
}

data class McpStatus(
    val state: State,
    val message: String = "",
    val tools: List<McpTool> = emptyList(),
) {
    enum class State { IDLE, CONNECTING, OK, ERROR }
}

/** Stores MCP server configs, keeps connections and turns their tools into agent tools. */
class McpManager(private val app: Context) {
    private val file = File(app.filesDir, "mcp_servers.json")
    private val clients = ConcurrentHashMap<String, McpClient>()

    private val _servers = MutableStateFlow(load())
    val servers: StateFlow<List<McpServerConfig>> = _servers.asStateFlow()

    private val _status = MutableStateFlow<Map<String, McpStatus>>(emptyMap())
    val status: StateFlow<Map<String, McpStatus>> = _status.asStateFlow()

    private fun load(): List<McpServerConfig> = try {
        if (!file.exists()) emptyList() else {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { McpServerConfig.fromJson(arr.getJSONObject(it)) }
        }
    } catch (e: Exception) {
        emptyList()
    }

    @Synchronized
    private fun save(list: List<McpServerConfig>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        file.writeText(arr.toString(2))
        _servers.value = list
    }

    private fun setStatus(id: String, s: McpStatus) {
        _status.value = _status.value + (id to s)
    }

    fun find(nameOrId: String): McpServerConfig? {
        val q = nameOrId.trim()
        return _servers.value.firstOrNull { it.id == q || it.name.equals(q, true) || slug(it.name) == slug(q) }
    }

    fun upsert(config: McpServerConfig): McpServerConfig {
        val list = _servers.value.toMutableList()
        val idx = list.indexOfFirst { it.id == config.id || it.name.equals(config.name, true) }
        val final = if (idx >= 0) config.copy(id = list[idx].id) else config
        if (idx >= 0) list[idx] = final else list.add(final)
        clients.remove(final.id)?.close()
        save(list)
        return final
    }

    fun remove(id: String) {
        clients.remove(id)?.close()
        save(_servers.value.filterNot { it.id == id })
        _status.value = _status.value - id
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val list = _servers.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        if (!enabled) clients.remove(id)?.close()
        save(list)
    }

    /** Connects (starting the server in Termux first if needed) and loads its tools. */
    suspend fun connect(config: McpServerConfig): McpStatus = withContext(Dispatchers.IO) {
        setStatus(config.id, McpStatus(McpStatus.State.CONNECTING))
        val result = try {
            McpStatus(McpStatus.State.OK, tools = loadTools(config))
        } catch (first: Exception) {
            if (config.startCommand.isNotBlank() && TermuxBridge.isInstalled(app) && TermuxBridge.hasPermission(app)) {
                try {
                    startInTermux(config)
                    delay(3000)
                    McpStatus(McpStatus.State.OK, tools = loadTools(config))
                } catch (second: Exception) {
                    McpStatus(McpStatus.State.ERROR, second.message ?: "Could not connect")
                }
            } else {
                McpStatus(McpStatus.State.ERROR, first.message ?: first.javaClass.simpleName)
            }
        }
        setStatus(config.id, result)
        result
    }

    private fun loadTools(config: McpServerConfig): List<McpTool> {
        clients.remove(config.id)?.close()
        val client = McpClient(config.url, config.headers)
        val tools = client.listTools()
        clients[config.id] = client
        return tools
    }

    private suspend fun startInTermux(config: McpServerConfig) {
        val log = "~/.mobileagent/mcp-${slug(config.name)}.log"
        val cmd = "mkdir -p ~/.mobileagent; (nohup sh -c ${shellQuote(config.startCommand)} > $log 2>&1 &); sleep 1; echo started"
        val dir = if (Workspace.hasAllFilesAccess(app)) Workspace.root(app).absolutePath else null
        TermuxBridge.run(app, cmd, dir, 30)
    }

    suspend fun connectAllEnabled() {
        for (s in _servers.value.filter { it.enabled }) {
            val st = _status.value[s.id]
            if (st == null || st.state == McpStatus.State.IDLE || st.state == McpStatus.State.ERROR) connect(s)
        }
    }

    /** Agent tools for every connected, enabled server. */
    fun toolSpecs(): List<ToolSpec> {
        val out = mutableListOf<ToolSpec>()
        val used = mutableSetOf<String>()
        for (server in _servers.value.filter { it.enabled }) {
            val st = _status.value[server.id] ?: continue
            if (st.state != McpStatus.State.OK) continue
            for (tool in st.tools) {
                var name = ("mcp_" + slug(server.name).replace('-', '_') + "__" + tool.name.replace(Regex("[^A-Za-z0-9_]"), "_")).take(64)
                while (name in used) name = name.take(60) + "_" + used.size
                used.add(name)
                out.add(
                    ToolSpec(
                        name = name,
                        description = "[MCP ${server.name}] ${tool.description}".take(1000),
                        params = emptyList(),
                        risk = if (tool.readOnly) Risk.READ else Risk.WRITE,
                        rawSchema = tool.inputSchema,
                    ) { a ->
                        progress("${server.name}: ${tool.name}")
                        val (text, files) = callTool(server, tool.name, a.json)
                        files.forEach { attachFile(it) }
                        text
                    }.apply { untrusted = true }
                )
            }
        }
        return out
    }

    /** Calls a tool; images in the reply are saved to the workspace. Returns text and saved files. */
    fun callTool(server: McpServerConfig, tool: String, args: JSONObject): Pair<String, List<String>> {
        val client = clients[server.id] ?: McpClient(server.url, server.headers).also { clients[server.id] = it }
        val (content, isError) = client.callTool(tool, args, 10 * 60_000)
        val saved = mutableListOf<String>()
        if (content.images.isNotEmpty()) {
            val dir = File(Workspace.root(app), "mcp/${slug(server.name)}").apply { mkdirs() }
            content.images.forEachIndexed { i, (mime, b64) ->
                val ext = when {
                    mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
                    mime.contains("webp") -> "webp"
                    else -> "png"
                }
                val f = File(dir, "${tool}-${System.currentTimeMillis()}-$i.$ext")
                try {
                    f.writeBytes(Base64.decode(b64, Base64.DEFAULT))
                    saved.add(f.absolutePath)
                } catch (e: Exception) {
                    // skip broken image
                }
            }
        }
        val text = buildString {
            if (isError) append("Error from ${server.name}: ")
            append(content.text.ifBlank { if (saved.isEmpty()) "(no output)" else "" })
            if (saved.isNotEmpty()) append("\nSaved images: ").append(saved.joinToString { Workspace.display(app, File(it)) })
        }
        return clip(text, 20_000) to saved
    }

    fun summary(): String {
        val list = _servers.value
        if (list.isEmpty()) return "No MCP servers added."
        return list.joinToString("\n") { s ->
            val st = _status.value[s.id]
            val state = when {
                !s.enabled -> "disabled"
                st == null -> "not connected"
                st.state == McpStatus.State.OK -> "connected, ${st.tools.size} tools"
                st.state == McpStatus.State.ERROR -> "error: ${st.message.take(120)}"
                else -> st.state.name.lowercase()
            }
            "- ${s.name}: ${s.url} ($state)" + if (s.startCommand.isNotBlank()) " [starts in Termux]" else ""
        }
    }

    companion object {
        fun slug(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "server" }

        fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
    }
}
