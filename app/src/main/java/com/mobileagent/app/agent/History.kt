package com.mobileagent.app.agent

import com.mobileagent.app.data.ChatMessage
import com.mobileagent.app.data.Roles
import com.mobileagent.app.data.ToolCall

/** Pure helpers that keep the history sent to the model well-formed. */
object History {

    private val modelRoles = setOf(Roles.USER, Roles.ASSISTANT, Roles.TOOL, Roles.NUDGE, Roles.SUMMARY)

    const val NOT_RUN = "Not run: the run was stopped before this tool call executed."

    /** What the model sees: the latest summary (if any) and everything after it, without UI-only messages. */
    fun modelView(messages: List<ChatMessage>): List<ChatMessage> {
        val lastSummary = messages.indexOfLast { it.role == Roles.SUMMARY }
        val from = if (lastSummary >= 0) lastSummary else 0
        // an assistant turn with neither text nor tool calls (thinking only) is shown in the chat but
        // not sent back: several servers reject empty assistant messages
        return messages.subList(from, messages.size).filter {
            it.role in modelRoles && !(it.role == Roles.ASSISTANT && it.content.isBlank() && it.toolCalls.isEmpty())
        }
    }

    fun notRunResult(call: ToolCall): ChatMessage = ChatMessage(
        id = "notrun-${call.id}",
        role = Roles.TOOL,
        toolName = call.name,
        toolCallId = call.id,
        isError = true,
        content = NOT_RUN,
    )

    /**
     * Every assistant tool call gets exactly one result right after it, in call order:
     * missing results get a "not run" placeholder, orphan or duplicate results are dropped.
     * OpenAI-compatible servers reject a history that breaks this rule.
     */
    fun sanitize(messages: List<ChatMessage>): List<ChatMessage> {
        val out = ArrayList<ChatMessage>(messages.size + 4)
        var i = 0
        while (i < messages.size) {
            val m = messages[i]
            if (m.role == Roles.TOOL) {
                i++ // orphan result (its call was trimmed away)
                continue
            }
            out.add(m)
            i++
            if (m.role != Roles.ASSISTANT || m.toolCalls.isEmpty()) continue
            val results = mutableListOf<ChatMessage>()
            while (i < messages.size && messages[i].role == Roles.TOOL) {
                results.add(messages[i])
                i++
            }
            val byId = mutableMapOf<String, ChatMessage>()
            val unmatched = ArrayDeque<ChatMessage>()
            val ids = m.toolCalls.map { it.id }.toSet()
            for (r in results) {
                val id = r.toolCallId
                if (id != null && id in ids && id !in byId) byId[id] = r else if (id == null || id !in ids) unmatched.addLast(r)
            }
            for (call in m.toolCalls) {
                val r = byId[call.id] ?: unmatched.removeFirstOrNull()?.copy(toolCallId = call.id)
                out.add(r ?: notRunResult(call))
            }
        }
        return out
    }

    /** Placeholders for the calls of the last assistant message that never got a result (after Stop). */
    fun missingResults(messages: List<ChatMessage>): List<ChatMessage> {
        val idx = messages.indexOfLast { it.role == Roles.ASSISTANT }
        if (idx < 0) return emptyList()
        val calls = messages[idx].toolCalls
        if (calls.isEmpty()) return emptyList()
        val answered = messages.drop(idx + 1).filter { it.role == Roles.TOOL }.mapNotNull { it.toolCallId }.toSet()
        return calls.filter { it.id !in answered }.map { notRunResult(it) }
    }
}

/**
 * Notices the model repeating the exact same tool call with the exact same result.
 * [record] returns WARN on the 3rd identical round and STOP on the 6th.
 */
class LoopGuard(private val warnAt: Int = 3, private val stopAt: Int = 6) {
    enum class Verdict { OK, WARN, STOP }

    private var last: String? = null
    private var count = 0

    fun record(name: String, arguments: String, result: String): Verdict {
        val sig = name + "\u0000" + canonical(arguments) + "\u0000" + result.hashCode() + ":" + result.length
        if (sig == last) count++ else {
            last = sig
            count = 1
        }
        return when {
            count >= stopAt -> Verdict.STOP
            count >= warnAt -> Verdict.WARN
            else -> Verdict.OK
        }
    }

    val repeats: Int get() = count

    private fun canonical(args: String): String = args.filterNot { it.isWhitespace() }
}
