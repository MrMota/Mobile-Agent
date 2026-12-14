package com.mobileagent.app.agent

import org.json.JSONArray

/** Built-in tools plus dynamic ones (ComfyUI when enabled, tools of connected MCP servers). */
class ToolRegistry(private val compact: () -> Boolean = { false }, private val dynamic: () -> List<ToolSpec>) {
    private val builtIn: List<ToolSpec> =
        FileTools.all() + DeviceTools.all() + PhoneTools.all() + NetTools.all() + SkillTools.all() +
            com.mobileagent.app.mcp.McpTools.all()

    init {
        val outside = setOf(
            "fetch_url", "http_request", "web_search", "clipboard_get",
            "screen_read", "screen_tap", "screen_type", "screen_swipe", "screen_key", "screen_wait",
        )
        builtIn.forEach { if (it.name in outside) it.untrusted = true }
    }

    /** Core tools kept in compact mode (small local models with short context windows). */
    private val compactNames = setOf(
        "list_dir", "read_file", "write_file", "edit_file", "search_files", "make_dir", "move_path", "copy_path", "delete_path",
        "extract_archive", "run_shell", "termux_run", "launch_app", "open_file", "install_apk",
        "screen_read", "screen_tap", "screen_type", "screen_swipe", "screen_key",
        "download_file", "fetch_url", "web_search", "read_skill",
    )

    val tools: List<ToolSpec>
        get() = (if (compact()) builtIn.filter { it.name in compactNames } else builtIn) + dynamic()

    val names: Set<String> get() = tools.map { it.name }.toSet()

    fun find(name: String): ToolSpec? {
        val all = tools
        val alt = name.trim().lowercase().replace('-', '_')
        return all.firstOrNull { it.name == name } ?: all.firstOrNull { it.name == alt }
    }

    /** Whether results of [toolName] must be marked untrusted (MCP tools too, even after they disconnect). */
    fun isUntrusted(toolName: String?): Boolean {
        if (toolName == null) return false
        if (toolName.startsWith("mcp_") && toolName.contains("__")) return true
        return find(toolName)?.untrusted == true
    }

    fun schemaArray(): JSONArray = JSONArray().also { arr -> tools.forEach { arr.put(it.schema()) } }
}
