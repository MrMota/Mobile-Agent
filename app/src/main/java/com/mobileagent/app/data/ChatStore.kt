package com.mobileagent.app.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Saves each conversation as a JSON file in the app's private storage. */
class ChatStore(context: Context) {
    private val dir = File(context.filesDir, "chats").apply { mkdirs() }

    @Synchronized
    fun save(conversation: Conversation) {
        if (conversation.messages.isEmpty()) return
        val tmp = File(dir, "${conversation.id}.json.tmp")
        tmp.writeText(conversation.toJson().toString())
        val dest = File(dir, "${conversation.id}.json")
        if (!tmp.renameTo(dest)) {
            dest.writeText(tmp.readText())
            tmp.delete()
        }
    }

    @Synchronized
    fun load(id: String): Conversation? {
        val f = File(dir, "$id.json")
        if (!f.exists()) return null
        return try {
            Conversation.fromJson(JSONObject(f.readText()))
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    fun list(): List<ConversationSummary> {
        val files = dir.listFiles { f -> f.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { f ->
            try {
                val o = JSONObject(f.readText())
                ConversationSummary(o.optString("id"), o.optString("title", "Chat"), o.optLong("updated", f.lastModified()))
            } catch (e: Exception) {
                null
            }
        }.sortedByDescending { it.updated }
    }

    @Synchronized
    fun delete(id: String) {
        File(dir, "$id.json").delete()
    }

    @Synchronized
    fun deleteAll() {
        dir.listFiles()?.forEach { it.delete() }
    }
}
