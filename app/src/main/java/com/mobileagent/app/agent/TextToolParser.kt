package com.mobileagent.app.agent

import com.mobileagent.app.data.ToolCall
import org.json.JSONObject
import java.util.UUID

/**
 * Fallback for models without native tool calling (or that print tool calls as text):
 * finds <tool_call>{...}</tool_call> blocks or ```json {"name": ..., "arguments": ...}``` blocks.
 */
object TextToolParser {
    data class Parsed(val calls: List<ToolCall>, val text: String)

    private val tagRegex = Regex("<tool_call>\\s*(.*?)\\s*</tool_call>", RegexOption.DOT_MATCHES_ALL)
    private val openTagTail = Regex("<tool_call>(?:(?!</tool_call>).)*$", RegexOption.DOT_MATCHES_ALL)
    private val fenceRegex = Regex("```(?:json|tool_call|tool)?\\s*(\\{.*?\\})\\s*```", RegexOption.DOT_MATCHES_ALL)
    private val thinkRegex = Regex("<think>(.*?)</think>", RegexOption.DOT_MATCHES_ALL)

    fun parse(text: String, validNames: Set<String>): Parsed {
        val calls = mutableListOf<ToolCall>()
        for (m in tagRegex.findAll(text)) {
            toCall(m.groupValues[1], validNames)?.let { calls.add(it) }
        }
        if (calls.isNotEmpty()) return Parsed(calls, text.replace(tagRegex, "").trim())
        var rest = text
        for (m in fenceRegex.findAll(text)) {
            val c = toCall(m.groupValues[1], validNames)
            if (c != null) {
                calls.add(c)
                rest = rest.replace(m.value, "")
            }
        }
        if (calls.isEmpty()) {
            // A bare JSON object as the whole reply
            val trimmed = text.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                toCall(trimmed, validNames)?.let { return Parsed(listOf(it), "") }
            }
        }
        return Parsed(calls, rest.trim())
    }

    fun toCall(raw: String, validNames: Set<String>): ToolCall? = try {
        val o = JSONObject(raw.trim())
        val fn = o.optJSONObject("function") ?: o
        val name = fn.optString("name").ifBlank { fn.optString("tool") }.trim()
        if (name.isBlank() || (validNames.isNotEmpty() && name !in validNames)) {
            null
        } else {
            val a = fn.opt("arguments") ?: fn.opt("parameters") ?: fn.opt("args") ?: fn.opt("input")
            val args = when (a) {
                is JSONObject -> a.toString()
                is String -> a.ifBlank { "{}" }
                else -> "{}"
            }
            ToolCall("call_" + UUID.randomUUID().toString().take(8), name, args)
        }
    } catch (e: Exception) {
        null
    }

    /** Hides tool-call markup while a reply is still streaming. */
    fun stripForDisplay(text: String): String =
        text.replace(tagRegex, "").replace(openTagTail, "").trimEnd()

    /** Splits "<think>...</think>answer" replies from models that inline their reasoning. */
    fun splitThink(content: String): Pair<String, String> {
        val thoughts = thinkRegex.findAll(content).joinToString("\n") { it.groupValues[1].trim() }
        var rest = content.replace(thinkRegex, "")
        var extra = ""
        val open = rest.indexOf("<think>")
        if (open >= 0) {
            extra = rest.substring(open + 7)
            rest = rest.substring(0, open)
        }
        return (thoughts + (if (extra.isNotBlank()) "\n" + extra else "")).trim() to rest.trim()
    }
}
