package com.mobileagent.app.agent

import com.mobileagent.app.data.ChatMessage
import com.mobileagent.app.data.Roles

/** Pure parts of conversation compaction: where to cut and what the summarizer reads. */
object Compactor {

    const val SUMMARY_HEADER = "Summary of the earlier conversation (older messages are hidden to save space):"

    const val INSTRUCTIONS = """You compact the history of an AI agent that works on the user's Android phone, so it can continue the task with a shorter context.
Write a concise but complete summary in Markdown with exactly these sections:
## User's requests
Every request and requirement from the user, keeping exact wording for names, paths, numbers and preferences.
## Progress
What has been done: files created or changed (full paths), commands run and their outcomes, apps used.
## Key facts
Paths, URLs, names, versions, settings, errors met and how they were fixed or not.
## Current state
Where the work stands, including the plan checklist with what is done and what is left.
## Next step
What the agent was about to do next.
Use only facts from the transcript. Do not call tools. Do not add advice."""

    fun size(m: ChatMessage): Int = m.content.length + m.toolCalls.sumOf { it.arguments.length + it.name.length } + 20

    /**
     * Index in [view] of the first message to keep verbatim: the newest messages that fit in
     * [keepChars], starting at a user or assistant message (never a tool result). Returns 0 when
     * there is nothing worth summarizing.
     */
    fun cutIndex(view: List<ChatMessage>, keepChars: Int, minKeep: Int = 2): Int {
        if (view.size <= minKeep + 1) return 0
        var kept = 0
        var cut = view.size
        for (i in view.indices.reversed()) {
            val s = size(view[i])
            if (view.size - i > minKeep && kept + s > keepChars) break
            kept += s
            cut = i
        }
        // never start the kept part with tool results: move the cut back onto their assistant message
        while (cut in 1 until view.size && view[cut].role == Roles.TOOL) cut--
        // summarizing a single message gains nothing
        return if (cut <= 1) 0 else cut
    }

    /** Plain-text transcript of [msgs] for the summarizer, clipped to [maxChars] (keeps head and tail). */
    fun transcript(msgs: List<ChatMessage>, maxChars: Int): String {
        val sb = StringBuilder()
        for (m in msgs) {
            when (m.role) {
                Roles.USER -> sb.append("USER: ").append(m.content.take(4000)).append("\n\n")
                Roles.SUMMARY -> sb.append("EARLIER SUMMARY:\n").append(m.content.removePrefix(SUMMARY_HEADER).trim()).append("\n\n")
                Roles.NUDGE -> sb.append("NOTE: ").append(m.content.take(500)).append("\n\n")
                Roles.ASSISTANT -> {
                    sb.append("AGENT: ").append(m.content.take(3000))
                    for (c in m.toolCalls) sb.append("\n  -> ").append(c.name).append(' ').append(c.arguments.take(300))
                    sb.append("\n\n")
                }
                Roles.TOOL -> {
                    sb.append("RESULT of ").append(m.toolName ?: "tool").append(if (m.isError) " (error)" else "").append(": ")
                    sb.append(clip(m.content, 1200)).append("\n\n")
                }
            }
        }
        val text = sb.toString()
        if (text.length <= maxChars) return text
        val head = maxChars * 3 / 10
        val tail = maxChars - head - 60
        return text.take(head) + "\n\n[... middle of the transcript omitted ...]\n\n" + text.takeLast(maxOf(0, tail))
    }
}
