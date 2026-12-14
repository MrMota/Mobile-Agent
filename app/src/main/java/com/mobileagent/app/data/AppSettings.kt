package com.mobileagent.app.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class Backend(val label: String) {
    OLLAMA("Ollama"),
    OPENAI("OpenAI-compatible"),
}

enum class ApprovalMode(val label: String, val detail: String) {
    ASK_ALL("Ask for every change", "Approve every write, shell command, download and install."),
    ASK_RISKY("Ask for risky actions", "Edits inside the workspace run freely. Shell, Termux, installs, deletes and anything outside the workspace ask first."),
    AUTO("Full autonomy", "The agent runs every tool without asking. Use with care."),
}

class AppSettings(context: Context) {
    private val p: SharedPreferences =
        context.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)

    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private fun bump() {
        _changes.value = _changes.value + 1
    }

    var baseUrl: String
        get() = p.getString("base_url", DEFAULT_URL) ?: DEFAULT_URL
        set(v) {
            p.edit().putString("base_url", normalizeUrl(v)).apply(); bump()
        }

    var backend: Backend
        get() = runCatching { Backend.valueOf(p.getString("backend", Backend.OLLAMA.name) ?: "") }.getOrDefault(Backend.OLLAMA)
        set(v) {
            p.edit().putString("backend", v.name).apply(); bump()
        }

    /** OpenAI-compatible base URL including /v1, e.g. http://127.0.0.1:8080/v1 (llama.cpp). */
    var openaiUrl: String
        get() = p.getString("openai_url", LOCAL_LLAMA_URL) ?: LOCAL_LLAMA_URL
        set(v) {
            p.edit().putString("openai_url", normalizeOpenAiUrl(v)).apply(); bump()
        }

    var openaiKey: String
        get() = p.getString("openai_key", "") ?: ""
        set(v) {
            p.edit().putString("openai_key", v.trim()).apply(); bump()
        }

    /** Termux command that starts the on-phone llama.cpp server (set by the one-tap installer). */
    var localLlamaStart: String
        get() = p.getString("local_llama_start", "") ?: ""
        set(v) {
            p.edit().putString("local_llama_start", v).apply(); bump()
        }

    /** Context window the OpenAI-compatible server reports (llama.cpp /props), 0 = unknown. */
    var serverContext: Int
        get() = p.getInt("server_ctx", 0)
        set(v) {
            p.edit().putInt("server_ctx", v).apply(); bump()
        }

    /** Send only the core tools (for small local models with short context windows). */
    var compactTools: Boolean
        get() = p.getBoolean("compact_tools", false)
        set(v) {
            p.edit().putBoolean("compact_tools", v).apply(); bump()
        }

    /** The context window the agent should fit requests into. */
    val effectiveContext: Int
        get() = if (backend == Backend.OPENAI && serverContext in 1 until contextSize) serverContext else contextSize

    /** The server address for the selected backend. */
    val activeUrl: String get() = if (backend == Backend.OPENAI) openaiUrl else baseUrl

    var model: String
        get() = p.getString("model", "") ?: ""
        set(v) {
            p.edit().putString("model", v.trim()).apply(); bump()
        }

    var temperature: Float
        get() = p.getFloat("temperature", 0.3f)
        set(v) {
            p.edit().putFloat("temperature", v.coerceIn(0f, 2f)).apply(); bump()
        }

    var contextSize: Int
        get() = p.getInt("num_ctx", 16384)
        set(v) {
            p.edit().putInt("num_ctx", v.coerceIn(2048, 262144)).apply(); bump()
        }

    var think: Boolean
        get() = p.getBoolean("think", true)
        set(v) {
            p.edit().putBoolean("think", v).apply(); bump()
        }

    var maxSteps: Int
        get() = p.getInt("max_steps", 40)
        set(v) {
            p.edit().putInt("max_steps", v.coerceIn(1, 200)).apply(); bump()
        }

    var approvalMode: ApprovalMode
        get() = runCatching {
            ApprovalMode.valueOf(p.getString("approval", ApprovalMode.ASK_RISKY.name) ?: "")
        }.getOrDefault(ApprovalMode.ASK_RISKY)
        set(v) {
            p.edit().putString("approval", v.name).apply(); bump()
        }

    var visionScreens: Boolean
        get() = p.getBoolean("vision_screens", false)
        set(v) {
            p.edit().putBoolean("vision_screens", v).apply(); bump()
        }

    var comfyUrl: String
        get() = p.getString("comfy_url", "") ?: ""
        set(v) {
            var u = v.trim().trimEnd('/')
            if (u.isNotEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
            if (u.startsWith("http://")) {
                val host = u.removePrefix("http://").substringBefore("/")
                if (!host.contains(":")) u = u.replaceFirst(host, "$host:8188")
            }
            p.edit().putString("comfy_url", u).apply(); bump()
        }

    var comfyEnabled: Boolean
        get() = p.getBoolean("comfy_enabled", true)
        set(v) {
            p.edit().putBoolean("comfy_enabled", v).apply(); bump()
        }

    var customInstructions: String
        get() = p.getString("custom_instructions", "") ?: ""
        set(v) {
            p.edit().putString("custom_instructions", v).apply(); bump()
        }

    companion object {
        const val DEFAULT_URL = "http://localhost:11434"
        const val LOCAL_LLAMA_URL = "http://127.0.0.1:8080/v1"
        const val LOCAL_LLAMA_START = "bash ~/.mobileagent/llama-start.sh"

        /** Adds http:// and /v1 when missing: "192.168.1.5:1234" -> "http://192.168.1.5:1234/v1". */
        fun normalizeOpenAiUrl(raw: String): String {
            var u = raw.trim().trimEnd('/')
            if (u.isEmpty()) return LOCAL_LLAMA_URL
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
            val afterScheme = u.substringAfter("://")
            if (!afterScheme.contains('/')) u = "$u/v1"
            if (u.endsWith("/chat/completions")) u = u.removeSuffix("/chat/completions")
            return u
        }

        /** Turns "192.168.1.5" into "http://192.168.1.5:11434" and strips trailing slashes. */
        fun normalizeUrl(raw: String): String {
            var u = raw.trim().trimEnd('/')
            if (u.isEmpty()) return DEFAULT_URL
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
            if (u.startsWith("http://")) {
                val rest = u.removePrefix("http://")
                val host = rest.substringBefore("/")
                val path = rest.substring(host.length)
                if (!host.contains(":") && !host.startsWith("[")) {
                    u = "http://$host:11434$path"
                }
            }
            if (u.endsWith("/api")) u = u.removeSuffix("/api")
            return u
        }
    }
}
