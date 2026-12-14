package com.mobileagent.app.mcp

import com.mobileagent.app.AgentApp
import com.mobileagent.app.agent.Param
import com.mobileagent.app.agent.Risk
import com.mobileagent.app.agent.ToolSpec
import org.json.JSONObject

/** Agent tools for managing MCP servers (the "MCP server creator"). */
object McpTools {
    private fun manager(): McpManager = AgentApp.instance.mcp

    fun all(): List<ToolSpec> = listOf(
        ToolSpec("mcp_list_servers", "List the MCP servers that are added, their status and tool counts.", emptyList(), Risk.READ) {
            manager().summary() + "\nTools from connected servers appear as mcp_<server>__<tool>."
        },
        ToolSpec(
            "mcp_add_server",
            "Add (or update) an MCP server so its tools become available to you. Works with Streamable HTTP URLs (…/mcp) and older SSE URLs (…/sse). " +
                "For a server you wrote and run in Termux, pass start_command so the app can start it automatically. Connects right away and lists its tools.",
            listOf(
                Param("name", "string", "Short name, e.g. weather"),
                Param("url", "string", "Server URL, e.g. http://127.0.0.1:8765/mcp or https://example.com/mcp"),
                Param("headers", "object", "HTTP headers, e.g. {\"Authorization\": \"Bearer …\"}", false),
                Param("start_command", "string", "Termux command that starts the server, e.g. python ~/storage/shared/MobileAgent/mcp/weather/server.py --port 8765", false),
            ),
            Risk.WRITE,
        ) { a ->
            val headers = mutableMapOf<String, String>()
            val h = a.json.opt("headers")
            val obj = when (h) {
                is JSONObject -> h
                is String -> if (h.isBlank()) null else try { JSONObject(h) } catch (e: Exception) { null }
                else -> null
            }
            obj?.keys()?.forEach { k -> headers[k] = obj.optString(k) }
            val cfg = manager().upsert(
                McpServerConfig(
                    name = a.str("name").trim(),
                    url = a.str("url").trim(),
                    headers = headers,
                    startCommand = a.strOr("start_command", "").trim(),
                )
            )
            progress("Connecting to ${cfg.name}")
            val st = manager().connect(cfg)
            if (st.state == McpStatus.State.OK) {
                "Added '${cfg.name}' with ${st.tools.size} tools:\n" + st.tools.joinToString("\n") { "- ${it.name}: ${it.description.take(120)}" } +
                    "\nThey are available from your next step as mcp_${McpManager.slug(cfg.name).replace('-', '_')}__<tool>."
            } else {
                "Saved '${cfg.name}', but connecting failed: ${st.message}. Check the URL, that the server is running, then call mcp_refresh."
            }
        },
        ToolSpec(
            "mcp_refresh",
            "Reconnect MCP servers and reload their tools (all, or one by name).",
            listOf(Param("name", "string", "Server name (default all)", false)),
            Risk.READ,
        ) { a ->
            val m = manager()
            val targets = if (a.has("name")) listOfNotNull(m.find(a.str("name"))) else m.servers.value.filter { it.enabled }
            if (targets.isEmpty()) "No matching server." else {
                val lines = mutableListOf<String>()
                for (s in targets) {
                    progress("Connecting to ${s.name}")
                    val st = m.connect(s)
                    lines.add("${s.name}: " + if (st.state == McpStatus.State.OK) "${st.tools.size} tools" else "error ${st.message}")
                }
                lines.joinToString("\n")
            }
        },
        ToolSpec(
            "mcp_remove_server",
            "Remove an MCP server.",
            listOf(Param("name", "string", "Server name")),
            Risk.RISKY,
        ) { a ->
            val s = manager().find(a.str("name"))
            if (s == null) "No server named '${a.str("name")}'." else {
                manager().remove(s.id)
                "Removed ${s.name}"
            }
        },
    )
}
