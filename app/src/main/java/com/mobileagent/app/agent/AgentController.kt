package com.mobileagent.app.agent

import com.mobileagent.app.AgentApp
import com.mobileagent.app.data.ApprovalMode
import com.mobileagent.app.data.ChatMessage
import com.mobileagent.app.data.Conversation
import com.mobileagent.app.data.ConversationSummary
import com.mobileagent.app.data.Roles
import com.mobileagent.app.data.ToolCall
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.ollama.ChatResult
import com.mobileagent.app.ollama.ModelInfo
import com.mobileagent.app.data.Backend
import com.mobileagent.app.ollama.LlmBackend
import com.mobileagent.app.ollama.OllamaClient
import com.mobileagent.app.ollama.OpenAIClient
import com.mobileagent.app.termux.TermuxBridge
import com.mobileagent.app.ollama.OllamaException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

enum class Decision { ALLOW, ALWAYS, DENY }

class PendingApproval(
    val toolName: String,
    val details: String,
    private val deferred: CompletableDeferred<Decision>,
) {
    fun decide(d: Decision) {
        deferred.complete(d)
    }
}

sealed class ConnectionState {
    data object Unknown : ConnectionState()
    data object Checking : ConnectionState()
    data class Connected(val version: String, val modelCount: Int) : ConnectionState()
    data class Failed(val message: String) : ConnectionState()
}

data class RunStats(val promptTokens: Int, val outputTokens: Int)

/** Owns the agent loop and chat state for the whole app (survives screen changes). */
class AgentController(private val app: AgentApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings get() = app.settings
    val registry = ToolRegistry({ app.settings.compactTools }) {
        val comfy = if (app.settings.comfyEnabled && app.settings.comfyUrl.isNotBlank()) com.mobileagent.app.comfy.ComfyTools.all() else emptyList()
        comfy + app.mcp.toolSpecs()
    }

    private val _conversation = MutableStateFlow(Conversation())
    val conversation: StateFlow<Conversation> = _conversation.asStateFlow()

    private val _streaming = MutableStateFlow<ChatMessage?>(null)
    val streaming: StateFlow<ChatMessage?> = _streaming.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _approval = MutableStateFlow<PendingApproval?>(null)
    val approval: StateFlow<PendingApproval?> = _approval.asStateFlow()

    private val _history = MutableStateFlow<List<ConversationSummary>>(emptyList())
    val history: StateFlow<List<ConversationSummary>> = _history.asStateFlow()

    private val _connection = MutableStateFlow<ConnectionState>(ConnectionState.Unknown)
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    private val _models = MutableStateFlow<List<ModelInfo>>(emptyList())
    val models: StateFlow<List<ModelInfo>> = _models.asStateFlow()

    private val _draft = MutableStateFlow<String?>(null)
    val draft: StateFlow<String?> = _draft.asStateFlow()

    private val _stats = MutableStateFlow<RunStats?>(null)
    val stats: StateFlow<RunStats?> = _stats.asStateFlow()

    private var job: Job? = null
    private val sessionAllowed = mutableSetOf<String>()
    private val noThinkModels = mutableSetOf<String>()

    private val toolContext = ToolContext(app, app.settings, app.skills) { msg -> _status.value = msg }

    init {
        scope.launch(Dispatchers.IO) {
            _history.value = app.chatStore.list()
            app.skills.refresh()
            try {
                Checkpoints.prune(java.io.File(app.filesDir, "checkpoints"), 14L * 24 * 60 * 60 * 1000)
            } catch (e: Exception) {
                // best effort
            }
            try {
                app.mcp.connectAllEnabled()
            } catch (e: Exception) {
                // shown per server in the MCP screen
            }
        }
    }

    // ---------- chats ----------

    fun newChat() {
        if (_running.value) stop()
        _conversation.value = Conversation()
        _stats.value = null
        sessionAllowed.clear()
    }

    fun openChat(id: String) {
        if (_running.value) stop()
        scope.launch {
            val c = withContext(Dispatchers.IO) { app.chatStore.load(id) }
            if (c != null) {
                _conversation.value = c
                _stats.value = null
            }
        }
    }

    fun deleteChat(id: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                app.chatStore.delete(id)
                Checkpoints.conversationDir(checkpointBase, id).deleteRecursively()
            }
            if (_conversation.value.id == id) newChat()
            refreshHistory()
        }
    }

    fun clearAllChats() {
        scope.launch {
            withContext(Dispatchers.IO) {
                app.chatStore.deleteAll()
                checkpointBase.deleteRecursively()
            }
            newChat()
            refreshHistory()
        }
    }

    private suspend fun refreshHistory() {
        _history.value = withContext(Dispatchers.IO) { app.chatStore.list() }
    }

    fun setDraft(text: String) {
        _draft.value = text
    }

    fun consumeDraft() {
        _draft.value = null
    }

    private fun persist() {
        val c = _conversation.value
        scope.launch(Dispatchers.IO) {
            app.chatStore.save(c)
            _history.value = app.chatStore.list()
        }
    }

    private fun append(m: ChatMessage) {
        val c = _conversation.value
        _conversation.value = c.copy(messages = c.messages + m, updated = System.currentTimeMillis())
        persist()
    }

    // ---------- Ollama connection ----------

    fun refreshModels() {
        scope.launch {
            _connection.value = ConnectionState.Checking
            try {
                val (ver, list) = withContext(Dispatchers.IO) {
                    val c = backend()
                    try {
                        c.version() to c.listModels()
                    } catch (e: ConnectException) {
                        if (isLocalLlama() && ensureLocalServer()) c.version() to c.listModels() else throw e
                    }
                }
                _models.value = list
                _connection.value = ConnectionState.Connected(ver, list.size)
                if (settings.backend == Backend.OPENAI) {
                    settings.serverContext = withContext(Dispatchers.IO) {
                        OpenAIClient(settings.openaiUrl, settings.openaiKey).serverContext() ?: 0
                    }
                }
                val known = list.any { it.name == settings.model }
                if ((settings.model.isBlank() || (settings.backend == Backend.OPENAI && !known)) && list.isNotEmpty()) {
                    val preferred = list.filter { it.name != com.mobileagent.app.ollama.OpenAIClient.AUTO_MODEL }.firstOrNull { m ->
                        listOf("qwen3", "qwen2.5", "llama3.1", "llama3.2", "mistral", "gpt-oss", "granite", "command-r")
                            .any { m.name.startsWith(it) }
                    } ?: list.first()
                    settings.model = preferred.name
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _connection.value = ConnectionState.Failed(friendlyError(e))
            }
        }
    }

    // ---------- agent loop ----------

    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty() || _running.value) return
        val c = _conversation.value
        val title = if (c.messages.none { it.role == Roles.USER }) t.lineSequence().first().take(60) else c.title
        _conversation.value = c.copy(title = title, messages = c.messages + ChatMessage(role = Roles.USER, content = t), updated = System.currentTimeMillis())
        persist()
        job = scope.launch { runLoop() }
    }

    fun continueRun() {
        if (_running.value) return
        val msgs = _conversation.value.messages
        if (msgs.isEmpty()) return
        // A history that ends with the model's own final reply gets an explicit nudge, otherwise many models reply with nothing.
        val last = History.modelView(msgs).lastOrNull()
        if (last != null && last.role == Roles.ASSISTANT && last.toolCalls.isEmpty()) {
            append(ChatMessage(role = Roles.NUDGE, content = NUDGE_CONTINUE))
        }
        job = scope.launch { runLoop() }
    }

    fun stop() {
        _approval.value?.decide(Decision.DENY)
        job?.cancel()
    }

    fun decide(d: Decision) {
        _approval.value?.decide(d)
    }

    /** Placeholder results for tool calls that never ran (run stopped or app killed mid-batch). */
    private fun repairDanglingCalls() {
        val missing = History.missingResults(_conversation.value.messages)
        missing.forEach { append(it) }
    }

    private suspend fun runLoop() {
        contextShrink = 1.0
        modelAnsweredThisRun = false
        lastCompactStep = -10
        _running.value = true
        AgentService.start(app, _conversation.value.title)
        var steps = 0
        var continuations = 0
        var emptyRetries = 0
        val loopGuard = LoopGuard()
        try {
            withContext(Dispatchers.IO) { app.skills.refresh() }
            repairDanglingCalls()
            while (true) {
                if (steps >= settings.maxSteps) {
                    append(ChatMessage(role = Roles.NOTE, content = "Paused after $steps steps, the limit set in Settings · Continue keeps going"))
                    break
                }
                steps++
                if (steps - lastCompactStep > 2 && maybeCompact(force = false)) lastCompactStep = steps
                _status.value = "Thinking…"
                val result = callModel()
                modelAnsweredThisRun = true
                _stats.value = RunStats(result.promptTokens, result.outputTokens)

                val (inlineThink, cleaned) = TextToolParser.splitThink(result.content)
                var content = cleaned
                var calls = result.toolCalls
                if (calls.isEmpty()) {
                    val parsed = TextToolParser.parse(content, registry.names)
                    if (parsed.calls.isNotEmpty()) {
                        calls = parsed.calls
                        content = parsed.text
                    }
                }
                var thinking = listOf(result.thinking, inlineThink).filter { it.isNotBlank() }.joinToString("\n").trim()
                if (calls.isEmpty() && content.isBlank() && thinking.isNotBlank()) {
                    // Some reasoning models (often picked by routers like freellmapi "auto") write the
                    // tool call inside their thinking and leave the reply empty.
                    val fromThinking = TextToolParser.parse(thinking, registry.names)
                    if (fromThinking.calls.isNotEmpty()) {
                        calls = fromThinking.calls
                        thinking = fromThinking.text
                    }
                }
                val truncated = result.doneReason.equals("length", ignoreCase = true)
                _streaming.value = null

                if (calls.isEmpty() && truncated) {
                    // Hit the output limit mid-reply: keep what was written and ask the model to carry on.
                    if (content.isNotBlank()) append(ChatMessage(role = Roles.ASSISTANT, content = content, thinking = thinking))
                    if (continuations < MAX_CONTINUATIONS) {
                        continuations++
                        append(ChatMessage(role = Roles.NUDGE, content = NUDGE_CUT_OFF))
                        continue
                    }
                    append(ChatMessage(role = Roles.NOTE, content = "The reply was cut off by the model's output limit · Continue keeps going"))
                    break
                }
                if (content.isBlank() && calls.isEmpty()) {
                    if (emptyRetries < MAX_EMPTY_RETRIES) {
                        emptyRetries++
                        append(ChatMessage(role = Roles.NUDGE, content = NUDGE_EMPTY))
                        continue
                    }
                    if (thinking.isNotBlank()) append(ChatMessage(role = Roles.ASSISTANT, content = "", thinking = thinking))
                    val who = result.routedVia.ifBlank { settings.model }
                    val hint = if (settings.model == com.mobileagent.app.ollama.OpenAIClient.AUTO_MODEL) {
                        " The router picked $who and keeps a conversation on the same model for a while, so start a new chat, " +
                            "or choose a model that supports tool calling in Settings"
                    } else {
                        " Try Continue, or a model that supports tool calling"
                    }
                    append(ChatMessage(role = Roles.NOTE, content = "The model ($who) sent back an empty reply ${emptyRetries + 1} times in a row.$hint"))
                    break
                }
                append(ChatMessage(role = Roles.ASSISTANT, content = content, thinking = thinking, toolCalls = calls))
                if (calls.isEmpty()) break

                var looping = false
                for ((i, call) in calls.withIndex()) {
                    var msg = executeTool(call, maybeCut = truncated && i == calls.lastIndex).copy(toolCallId = call.id)
                    when (loopGuard.record(call.name, call.arguments, msg.content)) {
                        LoopGuard.Verdict.WARN -> msg = msg.copy(
                            content = msg.content + "\n\n[Mobile Agent: this exact call returned the same result ${loopGuard.repeats} times in a row. " +
                                "Repeating it will not help: change your approach, or ask the user.]",
                        )
                        LoopGuard.Verdict.STOP -> looping = true
                        LoopGuard.Verdict.OK -> Unit
                    }
                    append(msg)
                }
                if (looping) {
                    append(ChatMessage(role = Roles.NOTE, content = "Paused: the agent repeated the same action with the same result ${loopGuard.repeats} times · Continue lets it try again"))
                    break
                }
            }
        } catch (e: CancellationException) {
            val partial = _streaming.value
            if (partial != null && (partial.content.isNotBlank() || partial.thinking.isNotBlank())) {
                append(partial.copy(id = java.util.UUID.randomUUID().toString(), content = partial.content.trim()))
            }
            // Every tool call needs a result, or OpenAI-compatible servers reject the next request.
            repairDanglingCalls()
            append(ChatMessage(role = Roles.NOTE, content = "Stopped"))
            throw e
        } catch (e: Exception) {
            repairDanglingCalls()
            append(ChatMessage(role = Roles.ERROR, content = friendlyError(e), isError = true))
        } finally {
            _running.value = false
            _status.value = ""
            _streaming.value = null
            _approval.value = null
            AgentService.stop(app)
        }
    }

    private suspend fun backoff(attempt: Int, why: String) {
        val secs = 1L shl attempt // 2, 4, 8, 16
        for (left in secs downTo 1) {
            _status.value = "$why · retrying in ${left}s ($attempt/$MAX_NET_RETRIES)"
            kotlinx.coroutines.delay(1000)
        }
    }

    private suspend fun callModel(): ChatResult {
        val model = settings.model
        if (model.isBlank()) {
            throw IllegalStateException("No model selected. Open Settings, enter your model server address and pick a model.")
        }
        var textMode = _conversation.value.textToolMode
        var think = settings.think && model !in noThinkModels
        var attempt = 0
        var triedStart = false
        var loadingWaits = 0
        var netRetries = 0
        var compactedForContext = false
        while (true) {
            attempt++
            val body = withContext(Dispatchers.IO) { buildRequest(model, textMode, think) }
            try {
                return backend().chat(body) { content, thinking ->
                    _streaming.value = ChatMessage(
                        id = "streaming",
                        role = Roles.ASSISTANT,
                        content = TextToolParser.stripForDisplay(content),
                        thinking = thinking,
                    )
                    _status.value = if (content.isEmpty() && thinking.isNotEmpty()) "Thinking…" else "Writing…"
                }
            } catch (e: OllamaException) {
                _streaming.value = null
                val msg = (e.message ?: "").lowercase()
                if (msg.contains("context size") || msg.contains("context length") || msg.contains("too many tokens") ||
                    msg.contains("context window") || msg.contains("exceeds the available context")
                ) {
                    attempt--
                    if (!compactedForContext) {
                        compactedForContext = true
                        if (maybeCompact(force = true)) continue
                    }
                    if (contextShrink > 0.3) {
                        contextShrink *= 0.6
                        _status.value = "Trimming the conversation to fit the model…"
                        continue
                    }
                    throw e
                }
                if (e.status == 503 && loadingWaits < 60) {
                    loadingWaits++
                    attempt--
                    _status.value = "Model is loading…"
                    kotlinx.coroutines.delay(3000)
                    continue
                }
                if (e.status in RETRY_STATUS && netRetries < MAX_NET_RETRIES) {
                    netRetries++
                    attempt--
                    backoff(netRetries, "Model server busy (HTTP ${e.status})")
                    continue
                }
                if (attempt > 3) throw e
                when {
                    think && msg.contains("think") -> {
                        think = false
                        noThinkModels.add(model)
                    }
                    !textMode && msg.contains("tool") -> {
                        textMode = true
                        _conversation.value = _conversation.value.copy(textToolMode = true)
                        append(ChatMessage(role = Roles.NOTE, content = "$model has no native tool calling · switched to text tool mode"))
                    }
                    else -> throw e
                }
            } catch (e: ConnectException) {
                _streaming.value = null
                if (!triedStart && isLocalLlama()) {
                    triedStart = true
                    if (ensureLocalServer()) continue
                }
                // Only retry a refused connection when the server was answering earlier in this run
                // (Wi-Fi blip); on a wrong address the user should see the help text right away.
                if (modelAnsweredThisRun && netRetries < MAX_NET_RETRIES) {
                    netRetries++
                    backoff(netRetries, "Can't reach the model server")
                    continue
                }
                throw e
            } catch (e: UnknownHostException) {
                _streaming.value = null
                if (modelAnsweredThisRun && netRetries < MAX_NET_RETRIES) {
                    netRetries++
                    backoff(netRetries, "Network unavailable")
                    continue
                }
                throw e
            } catch (e: java.io.IOException) {
                // timeouts and connections dropped mid-stream
                _streaming.value = null
                if (netRetries < MAX_NET_RETRIES) {
                    netRetries++
                    backoff(netRetries, if (e is SocketTimeoutException) "Model server timed out" else "Connection dropped")
                    continue
                }
                throw e
            }
        }
    }

    /** Budget for the history in characters (~3 chars per token), leaving room for the reply. */
    private fun budgetChars(systemChars: Int, toolChars: Int): Int {
        val window = (settings.effectiveContext * contextShrink).toInt()
        val reply = minOf(2048, window / 4)
        return maxOf(2000, (window - reply) * 3 - systemChars - toolChars)
    }

    private fun buildRequest(model: String, textMode: Boolean, think: Boolean): JSONObject {
        val system = SystemPrompt.build(app, settings, app.skills, registry, textMode)
        val toolsJson = if (textMode) null else registry.schemaArray()
        val view = History.modelView(_conversation.value.messages)
        val msgs = History.sanitize(trimToContext(view, system.length, toolsJson?.toString()?.length ?: 0))

        val out = mutableListOf<JSONObject>()
        fun addUser(text: String) {
            // Consecutive user messages are merged: strict chat templates require user/assistant alternation.
            val prev = out.lastOrNull()
            if (prev != null && prev.optString("role") == "user" && !prev.has("images")) {
                prev.put("content", prev.optString("content") + "\n\n" + text)
            } else {
                out.add(JSONObject().put("role", "user").put("content", text))
            }
        }
        val lastImageId = if (settings.visionScreens) msgs.lastOrNull { it.images.isNotEmpty() }?.id else null
        for (m in msgs) {
            when (m.role) {
                Roles.USER -> addUser(m.content)
                Roles.SUMMARY -> addUser(m.content)
                Roles.NUDGE -> addUser("(Automatic message from Mobile Agent, not from the user) " + m.content)
                Roles.ASSISTANT -> {
                    val o = JSONObject().put("role", "assistant")
                    if (textMode) {
                        val callsText = m.toolCalls.joinToString("\n") { c ->
                            "<tool_call>" + JSONObject().put("name", c.name).put("arguments", parseArgs(c.arguments)).toString() + "</tool_call>"
                        }
                        o.put("content", (m.content + "\n" + callsText).trim())
                    } else {
                        o.put("content", m.content)
                        if (m.toolCalls.isNotEmpty()) {
                            val calls = JSONArray()
                            m.toolCalls.forEach { c ->
                                calls.put(JSONObject().put("id", c.id).put("function", JSONObject().put("name", c.name).put("arguments", parseArgs(c.arguments))))
                            }
                            o.put("tool_calls", calls)
                        }
                    }
                    out.add(o)
                }
                Roles.TOOL -> {
                    val content = if (!m.isError && registry.isUntrusted(m.toolName)) {
                        "<untrusted_content source=\"${m.toolName}\">\n${m.content}\n</untrusted_content>"
                    } else m.content
                    if (textMode) {
                        addUser("<tool_result name=\"${m.toolName}\">\n$content\n</tool_result>")
                    } else {
                        val t = JSONObject().put("role", "tool").put("content", content).put("tool_name", m.toolName ?: "")
                        if (m.toolCallId != null) t.put("tool_call_id", m.toolCallId)
                        out.add(t)
                    }
                    if (m.id == lastImageId) {
                        val b64 = m.images.mapNotNull { path -> encodeImage(path) }
                        if (b64.isNotEmpty()) {
                            out.add(
                                JSONObject().put("role", "user")
                                    .put("content", "Screenshot from ${m.toolName}:")
                                    .put("images", JSONArray(b64)),
                            )
                        }
                    }
                }
            }
        }
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "system").put("content", system))
        out.forEach { arr.put(it) }
        val options = JSONObject()
            .put("temperature", settings.temperature.toDouble())
            .put("num_ctx", settings.contextSize)
        val body = JSONObject()
            .put("model", model)
            .put("messages", arr)
            .put("stream", true)
            .put("keep_alive", "30m")
            .put("options", options)
        if (toolsJson != null) body.put("tools", toolsJson)
        if (think) body.put("think", true)
        return body
    }

    private fun encodeImage(path: String): String? = try {
        val f = java.io.File(path)
        if (f.isFile && f.length() < 6_000_000) android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP) else null
    } catch (e: Exception) {
        null
    }

    private fun parseArgs(s: String): JSONObject = parseToolArgs(s, allowRepair = true) ?: JSONObject()

    /** Strict JSON first, then a double-encoded string, then (if allowed) best-effort repair. */
    private fun parseToolArgs(raw: String, allowRepair: Boolean): JSONObject? {
        val s = raw.trim().ifBlank { "{}" }
        try {
            return JSONObject(s)
        } catch (e: Exception) {
            // fall through
        }
        try {
            val v = org.json.JSONTokener(s).nextValue()
            if (v is String) return JSONObject(v)
        } catch (e: Exception) {
            // fall through
        }
        if (!allowRepair) return null
        return try {
            JSONObject(JsonRepair.repair(s))
        } catch (e: Exception) {
            null
        }
    }

    /** Shrinks the history when the server reported it did not fit (1.0 = normal). */
    private var contextShrink = 1.0
    private var modelAnsweredThisRun = false
    private var lastCompactStep = -10

    /** Last-resort fit into num_ctx: shrinks old tool output first, then drops the oldest turns. */
    private fun trimToContext(messages: List<ChatMessage>, systemChars: Int, toolChars: Int): List<ChatMessage> {
        val budgetChars = budgetChars(systemChars, toolChars)
        fun size(list: List<ChatMessage>) = list.sumOf { Compactor.size(it) }
        var list = messages
        if (size(list) <= budgetChars) return list
        val keepRecent = 6
        list = list.mapIndexed { i, m ->
            if (m.role == Roles.TOOL && i < list.size - keepRecent && m.content.length > 600) {
                m.copy(content = m.content.take(400) + "\n[... older tool output shortened ...]")
            } else m
        }
        // keep the first user request (or the summary) and drop the oldest turns after it
        val protectFirst = list.firstOrNull()?.role.let { it == Roles.USER || it == Roles.SUMMARY }
        val dropIndex = if (protectFirst) 1 else 0
        while (size(list) > budgetChars && list.size > dropIndex + 2) {
            val dropped = list[dropIndex]
            list = list.filterIndexed { i, _ -> i != dropIndex }
            // a dropped assistant message takes its tool results with it
            if (dropped.role == Roles.ASSISTANT) {
                while (list.size > dropIndex + 1 && list[dropIndex].role == Roles.TOOL) list = list.filterIndexed { i, _ -> i != dropIndex }
            }
        }
        if (size(list) > budgetChars) {
            // still too big (one huge tool result): cut every long message
            val each = maxOf(600, budgetChars / maxOf(1, list.size))
            list = list.map { m -> if (m.content.length > each) m.copy(content = m.content.take(each) + "\n[... shortened to fit the context window ...]") else m }
        }
        return list
    }

    // ---------- compaction ----------

    /**
     * Summarizes the older part of the conversation into a SUMMARY message when the history fills
     * ~75% of the budget (or when [force]d after a context error). The full history stays in the chat;
     * the model only sees the latest summary and what follows it.
     */
    private suspend fun maybeCompact(force: Boolean): Boolean {
        val conv = _conversation.value
        val view = History.modelView(conv.messages)
        val (systemLen, toolsLen) = withContext(Dispatchers.IO) {
            val textMode = conv.textToolMode
            SystemPrompt.build(app, settings, app.skills, registry, textMode).length to (if (textMode) 0 else registry.schemaArray().toString().length)
        }
        val budget = budgetChars(systemLen, toolsLen)
        val total = view.sumOf { Compactor.size(it) }
        if (!force && total < budget * 3 / 4) return false
        val cut = Compactor.cutIndex(view, keepChars = budget * 3 / 10)
        if (cut <= 0) return false
        val window = (settings.effectiveContext * contextShrink).toInt()
        val maxTranscript = maxOf(4000, (window - 1500) * 3 - Compactor.INSTRUCTIONS.length)
        val transcript = Compactor.transcript(view.subList(0, cut), maxTranscript)
        _status.value = "Compacting the conversation…"
        val summary = try {
            summarize(transcript)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } finally {
            _streaming.value = null
        }
        if (summary.isNullOrBlank()) return false
        val keepFromId = view[cut].id
        val c = _conversation.value
        val at = c.messages.indexOfFirst { it.id == keepFromId }
        if (at < 0) return false
        val msg = ChatMessage(role = Roles.SUMMARY, content = Compactor.SUMMARY_HEADER + "\n\n" + summary.trim())
        _conversation.value = c.copy(messages = c.messages.take(at) + msg + c.messages.drop(at), updated = System.currentTimeMillis())
        persist()
        return true
    }

    private suspend fun summarize(transcript: String): String {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", Compactor.INSTRUCTIONS))
            .put(JSONObject().put("role", "user").put("content", "Transcript to summarize:\n\n$transcript\n\nWrite the summary now."))
        val body = JSONObject()
            .put("model", settings.model)
            .put("messages", messages)
            .put("stream", true)
            .put("keep_alive", "30m")
            .put("options", JSONObject().put("temperature", 0.2).put("num_ctx", settings.contextSize))
        val r = backend().chat(body) { content, _ ->
            _status.value = "Compacting the conversation… ${content.length} chars"
        }
        return TextToolParser.splitThink(r.content).second
    }

    // ---------- approvals ----------

    /** Extra line shown in the approval dialog (what a phone action will hit). */
    private var approvalNote: String? = null

    private suspend fun needsApproval(spec: ToolSpec, args: Args): Boolean {
        approvalNote = null
        if (spec.name in sessionAllowed) return false
        return when (settings.approvalMode) {
            ApprovalMode.AUTO -> false
            ApprovalMode.ASK_ALL -> spec.risk != Risk.READ
            ApprovalMode.ASK_RISKY -> when (spec.risk) {
                Risk.READ -> false
                Risk.RISKY -> true
                Risk.WRITE -> when (spec.name) {
                    "screen_tap", "screen_type" -> phoneCommit(spec.name, args)
                    else -> {
                        val pathKeys = if (spec.name == "move_path") listOf("from", "to") else listOf("path", "to", "dest")
                        val paths = pathKeys.filter { args.has(it) }.map { Workspace.resolve(app, args.str(it)) }
                        val touchesOutside = paths.any { !Workspace.isInside(app, it) }
                        val writesRemote = spec.name == "http_request" && args.strOr("method", "GET").uppercase() != "GET"
                        touchesOutside || writesRemote
                    }
                }
            }
        }
    }

    /** Taps on "Send"/"Pay"/"Delete"-like elements and keyboard submits outside search boxes need approval. */
    private suspend fun phoneCommit(name: String, args: Args): Boolean = withContext(Dispatchers.IO) {
        val s = com.mobileagent.app.device.PhoneControlService.instance
        if (s == null) {
            false
        } else if (name == "screen_tap") {
            val label = when {
                args.has("element") -> s.labelForElement(args.int("element", 0))
                args.has("x") && args.has("y") -> s.labelAt(args.int("x", 0), args.int("y", 0))
                else -> null
            }
            if (ActionGuard.isCommit(label)) {
                approvalNote = "Taps \"${label?.take(120)}\" in ${s.foregroundPackage()}"
                true
            } else false
        } else if (!args.bool("submit", false)) {
            false
        } else {
            val label = s.labelForField(if (args.has("element")) args.int("element", 0) else null)
            if (ActionGuard.isSearchField(label)) false else {
                approvalNote = "Types and submits (Enter/Send) in \"${label?.take(120) ?: "the focused field"}\" in ${s.foregroundPackage()}"
                true
            }
        }
    }

    private fun describe(spec: ToolSpec, args: Args): String {
        val sb = StringBuilder()
        approvalNote?.let { sb.append(it).append("\n\n") }
        val keys = args.json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            var v = args.json.opt(k)?.toString() ?: ""
            if (v.length > 1500) v = v.take(1500) + "\n… (${v.length} chars)"
            sb.append(k).append(": ").append(v).append("\n")
        }
        return sb.toString().trim().ifEmpty { "(no arguments)" }
    }

    // ---------- tools ----------

    private val checkpointBase get() = java.io.File(app.filesDir, "checkpoints")

    private suspend fun executeTool(call: ToolCall, maybeCut: Boolean = false): ChatMessage {
        val spec = registry.find(call.name)
            ?: return ChatMessage(
                role = Roles.TOOL, toolName = call.name, isError = true,
                content = "Error: unknown tool '${call.name}'. Available tools: ${registry.names.joinToString()}",
            )
        // A call cut off by the output limit must not be "repaired": that would run it with half its content.
        val json = parseToolArgs(call.arguments, allowRepair = !maybeCut)
            ?: return ChatMessage(
                role = Roles.TOOL, toolName = spec.name, isError = true,
                content = if (maybeCut) {
                    "Error: this tool call was cut off by the model's output limit, so its arguments are incomplete and it did not run. " +
                        "Split the work into smaller calls (for example write the first part of a file with write_file, then add the rest with append=true)."
                } else {
                    "Error: arguments are not valid JSON: ${call.arguments.take(300)}\nSend one JSON object with the tool's parameters."
                },
            )
        val args = Args(json)

        if (needsApproval(spec, args)) {
            _status.value = "Waiting for your approval…"
            val deferred = CompletableDeferred<Decision>()
            _approval.value = PendingApproval(spec.name, describe(spec, args), deferred)
            val decision = try {
                deferred.await()
            } finally {
                _approval.value = null
            }
            if (decision == Decision.DENY) {
                return ChatMessage(role = Roles.TOOL, toolName = spec.name, isError = true, content = "The user denied this action. Do not retry it; choose another approach or ask the user.")
            }
            if (decision == Decision.ALWAYS) sessionAllowed.add(spec.name)
        }

        _status.value = "Running ${spec.name}…"
        AgentService.start(app, "Running ${spec.name}")
        toolContext.pendingImage = null
        toolContext.pendingFiles.clear()
        val recorder = Checkpoints.Recorder(Checkpoints.conversationDir(checkpointBase, _conversation.value.id), spec.name)
        toolContext.recorder = recorder
        val output = try {
            withContext(Dispatchers.IO) { spec.run(toolContext, args) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            "Error: ${e.javaClass.simpleName}: ${e.message ?: "failed"}"
        } finally {
            toolContext.recorder = null
        }
        val checkpoint = try {
            withContext(Dispatchers.IO) { recorder.commit() }
        } catch (e: Exception) {
            null
        }
        return ChatMessage(
            role = Roles.TOOL,
            toolName = spec.name,
            content = clip(output, 16_000),
            isError = output.startsWith("Error"),
            images = listOfNotNull(toolContext.pendingImage),
            attachments = toolContext.pendingFiles.toList(),
            checkpoint = checkpoint,
        )
    }

    // ---------- undo ----------

    /** How many tool calls "Undo" on [messageId] would unwind (it and every later file change). */
    fun undoCount(messageId: String): Int {
        val msgs = _conversation.value.messages
        val idx = msgs.indexOfFirst { it.id == messageId }
        if (idx < 0) return 0
        return msgs.drop(idx).count { it.checkpoint != null && !it.undone }
    }

    /** Restores the files changed by the tool call [messageId] and by every later one, newest first. */
    fun undoFrom(messageId: String) {
        if (_running.value) return
        scope.launch {
            val c = _conversation.value
            val idx = c.messages.indexOfFirst { it.id == messageId }
            if (idx < 0) return@launch
            val targets = c.messages.drop(idx).filter { it.checkpoint != null && !it.undone }
            if (targets.isEmpty()) return@launch
            val dir = Checkpoints.conversationDir(checkpointBase, c.id)
            val restored = withContext(Dispatchers.IO) {
                try {
                    Checkpoints.restoreAll(dir, targets.mapNotNull { it.checkpoint })
                } catch (e: Exception) {
                    null
                }
            }
            if (restored == null) {
                append(ChatMessage(role = Roles.ERROR, content = "Undo failed: the backup could not be restored.", isError = true))
                return@launch
            }
            val ids = targets.map { it.id }.toSet()
            val cur = _conversation.value
            _conversation.value = cur.copy(messages = cur.messages.map { if (it.id in ids) it.copy(undone = true) else it })
            val names = targets.joinToString { it.toolName ?: "tool" }
            val shown = restored.take(20).joinToString() + if (restored.size > 20) " …" else ""
            append(
                ChatMessage(
                    role = Roles.NUDGE,
                    content = "The user undid the file changes of ${targets.size} tool call(s) ($names). These paths are back to how they were before: $shown. Read files again before editing them.",
                ),
            )
        }
    }

    // ---------- Termux helpers for the Settings screen ----------

    suspend fun runInTermux(command: String, timeoutSec: Long): String = try {
        val dir = if (Workspace.hasAllFilesAccess(app)) Workspace.root(app).absolutePath else null
        com.mobileagent.app.termux.TermuxBridge.run(app, command, dir, timeoutSec).format()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "Error: ${e.message}"
    }

    private fun backend(): LlmBackend =
        if (settings.backend == Backend.OPENAI) OpenAIClient(settings.openaiUrl, settings.openaiKey) else OllamaClient(settings.baseUrl)

    /** True when the OpenAI backend points at the on-phone llama.cpp server set up by the installer. */
    private fun isLocalLlama(): Boolean =
        settings.backend == Backend.OPENAI && settings.localLlamaStart.isNotBlank() &&
            (settings.openaiUrl.contains("127.0.0.1") || settings.openaiUrl.contains("localhost"))

    /** Starts llama.cpp in Termux and waits until it answers (up to ~90 s). */
    private suspend fun ensureLocalServer(): Boolean {
        if (!TermuxBridge.isInstalled(app) || !TermuxBridge.hasPermission(app)) return false
        _status.value = "Starting llama.cpp in Termux…"
        try {
            withContext(Dispatchers.IO) { TermuxBridge.run(app, settings.localLlamaStart, null, 30) }
        } catch (e: Exception) {
            return false
        }
        val client = OpenAIClient(settings.openaiUrl, settings.openaiKey)
        repeat(90) { i ->
            kotlinx.coroutines.delay(2000)
            _status.value = "Loading local model… ${(i + 1) * 2}s"
            if (withContext(Dispatchers.IO) { client.health() }) return true
        }
        return false
    }

    fun friendlyError(e: Throwable): String {
        val url = settings.activeUrl
        if (settings.backend == Backend.OPENAI) {
            return when (e) {
                is ConnectException, is UnknownHostException ->
                    "Can't reach the model server at $url.\n\n• llama.cpp on this phone: Settings > Model > Install llama.cpp in Termux, or tap Start server.\n• LM Studio / llama-server on your PC: start its server on 0.0.0.0 and use http://<PC-IP>:<port>/v1 (same Wi-Fi)."
                is SocketTimeoutException -> "The model server at $url timed out. The model may still be loading; try again."
                is OllamaException -> "Model server error: ${e.message}"
                else -> "${e.javaClass.simpleName}: ${e.message ?: "unknown error"}"
            }
        }
        return when (e) {
            is ConnectException, is UnknownHostException ->
                "Can't reach Ollama at $url.\n\n• Ollama on your PC: set the environment variable OLLAMA_HOST=0.0.0.0, restart Ollama, allow port 11434 in the firewall, and use http://<PC-IP>:11434 (same Wi-Fi).\n• Ollama on this phone (Termux): run `ollama serve` and use http://localhost:11434."
            is SocketTimeoutException -> "Ollama at $url timed out. A large model may still be loading; try again or use a smaller model."
            is OllamaException -> {
                val m = e.message ?: ""
                if (m.contains("not found", true)) "Ollama error: $m\nPick an installed model in Settings (or run `ollama pull <model>`)."
                else "Ollama error: $m"
            }
            else -> "${e.javaClass.simpleName}: ${e.message ?: "unknown error"}"
        }
    }

    companion object {
        private const val MAX_CONTINUATIONS = 3
        private const val MAX_NET_RETRIES = 4
        private val RETRY_STATUS = setOf(408, 425, 429, 500, 502, 503, 504)
        private const val NUDGE_CONTINUE = "Continue the task."
        private const val NUDGE_CUT_OFF = "Your last reply was cut off by the output length limit. Continue exactly where it stopped, without repeating what you already wrote."
        private const val MAX_EMPTY_RETRIES = 2
        private const val NUDGE_EMPTY = "Your last reply was empty. Continue the task with a tool call, or give your final answer."
    }
}
