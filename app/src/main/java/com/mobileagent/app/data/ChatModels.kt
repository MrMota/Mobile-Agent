package com.mobileagent.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ToolCall(
    val id: String,
    val name: String,
    /** JSON object text. */
    val arguments: String,
)

object Roles {
    const val USER = "user"
    const val ASSISTANT = "assistant"
    const val TOOL = "tool"
    /** Shown in the UI only, never sent to the model. */
    const val ERROR = "error"
    const val NOTE = "note"
    /** Sent to the model as a user message (harness nudges, undo notices); shown in the UI as a note. */
    const val NUDGE = "nudge"
    /** Compacted summary of everything before it; the model sees only the latest summary and what follows. */
    const val SUMMARY = "summary"
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: String,
    val content: String = "",
    val thinking: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val toolName: String? = null,
    /** For tool results: the id of the tool call they answer (needed by OpenAI-style servers). */
    val toolCallId: String? = null,
    val isError: Boolean = false,
    val time: Long = System.currentTimeMillis(),
    /** Absolute paths of images (screenshots) attached to this message. */
    val images: List<String> = emptyList(),
    /** Absolute paths of files a tool produced (generated images, videos) to show in the chat. */
    val attachments: List<String> = emptyList(),
    /** File checkpoint taken before this tool call changed files (see Checkpoints); null when nothing to undo. */
    val checkpoint: String? = null,
    /** True once the user undid this tool call's file changes. */
    val undone: Boolean = false,
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("role", role)
        o.put("content", content)
        if (thinking.isNotEmpty()) o.put("thinking", thinking)
        if (toolCalls.isNotEmpty()) {
            val arr = JSONArray()
            toolCalls.forEach {
                arr.put(JSONObject().put("id", it.id).put("name", it.name).put("arguments", it.arguments))
            }
            o.put("tool_calls", arr)
        }
        if (toolName != null) o.put("tool_name", toolName)
        if (toolCallId != null) o.put("tool_call_id", toolCallId)
        if (isError) o.put("is_error", true)
        if (images.isNotEmpty()) o.put("images", JSONArray(images))
        if (attachments.isNotEmpty()) o.put("attachments", JSONArray(attachments))
        if (checkpoint != null) o.put("checkpoint", checkpoint)
        if (undone) o.put("undone", true)
        o.put("time", time)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): ChatMessage {
            val calls = mutableListOf<ToolCall>()
            o.optJSONArray("tool_calls")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    calls.add(ToolCall(c.optString("id"), c.optString("name"), c.optString("arguments", "{}")))
                }
            }
            val imgs = mutableListOf<String>()
            o.optJSONArray("images")?.let { arr -> for (i in 0 until arr.length()) imgs.add(arr.optString(i)) }
            val atts = mutableListOf<String>()
            o.optJSONArray("attachments")?.let { arr -> for (i in 0 until arr.length()) atts.add(arr.optString(i)) }
            return ChatMessage(
                images = imgs,
                attachments = atts,
                id = o.optString("id", UUID.randomUUID().toString()),
                role = o.optString("role", Roles.USER),
                content = o.optString("content", ""),
                thinking = o.optString("thinking", ""),
                toolCalls = calls,
                toolName = if (o.has("tool_name")) o.optString("tool_name") else null,
                toolCallId = if (o.has("tool_call_id")) o.optString("tool_call_id") else null,
                isError = o.optBoolean("is_error", false),
                time = o.optLong("time", System.currentTimeMillis()),
                checkpoint = if (o.has("checkpoint")) o.optString("checkpoint") else null,
                undone = o.optBoolean("undone", false),
            )
        }
    }
}

data class Conversation(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "New chat",
    val messages: List<ChatMessage> = emptyList(),
    val updated: Long = System.currentTimeMillis(),
    /** Set when the model rejected native tool calling; tools are then described in the prompt. */
    val textToolMode: Boolean = false,
) {
    fun toJson(): JSONObject {
        val arr = JSONArray()
        messages.forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("title", title)
            .put("updated", updated)
            .put("text_tool_mode", textToolMode)
            .put("messages", arr)
    }

    companion object {
        fun fromJson(o: JSONObject): Conversation {
            val list = mutableListOf<ChatMessage>()
            o.optJSONArray("messages")?.let { arr ->
                for (i in 0 until arr.length()) list.add(ChatMessage.fromJson(arr.getJSONObject(i)))
            }
            return Conversation(
                id = o.optString("id", UUID.randomUUID().toString()),
                title = o.optString("title", "Chat"),
                messages = list,
                updated = o.optLong("updated", System.currentTimeMillis()),
                textToolMode = o.optBoolean("text_tool_mode", false),
            )
        }
    }
}

data class ConversationSummary(val id: String, val title: String, val updated: Long)
