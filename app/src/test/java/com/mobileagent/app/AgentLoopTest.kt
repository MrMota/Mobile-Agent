package com.mobileagent.app

import com.mobileagent.app.agent.ActionGuard
import com.mobileagent.app.agent.Checkpoints
import com.mobileagent.app.agent.Compactor
import com.mobileagent.app.agent.History
import com.mobileagent.app.agent.JsonRepair
import com.mobileagent.app.agent.LoopGuard
import com.mobileagent.app.data.ChatMessage
import com.mobileagent.app.data.Roles
import com.mobileagent.app.data.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentLoopTest {

    // ---------- JsonRepair ----------

    @Test
    fun repair_trailingCommaAndFence() {
        assertEquals("{\"path\": \"a.txt\"}", JsonRepair.repair("```json\n{\"path\": \"a.txt\",}\n```"))
    }

    @Test
    fun repair_singleQuotesUnquotedKeysPythonLiterals() {
        assertEquals("{\"path\": \"a b\", \"recursive\": true, \"x\": null}", JsonRepair.repair("{path: 'a b', 'recursive': True, x: None}"))
    }

    @Test
    fun repair_rawNewlinesAndBadEscapes() {
        assertEquals("{\"content\": \"line1\\nline2\", \"pattern\": \"\\\\d+\"}", JsonRepair.repair("{\"content\": \"line1\nline2\", \"pattern\": \"\\d+\"}"))
    }

    @Test
    fun repair_unescapedInnerQuotes() {
        assertEquals("{\"text\": \"say \\\"hi\\\" now\"}", JsonRepair.repair("{\"text\": \"say \"hi\" now\"}"))
    }

    @Test
    fun repair_missingClosers_and_textAround() {
        assertEquals("{\"a\": [1, 2]}", JsonRepair.repair("Sure! {\"a\": [1, 2"))
        assertEquals("{\"a\": \"x\"}", JsonRepair.repair("{\"a\": \"x\"} and some trailing words"))
        assertEquals("{\"a\":null}", JsonRepair.repair("{\"a\":"))
    }

    @Test
    fun repair_validJsonUnchanged() {
        val ok = "{\"a\": \"b\\n\", \"c\": [1, {\"d\": false}], \"u\": \"\\u00e9\"}"
        assertEquals(ok, JsonRepair.repair(ok))
    }

    // ---------- History ----------

    private fun call(id: String, name: String = "read_file") = ToolCall(id, name, "{}")
    private fun asst(vararg calls: ToolCall) = ChatMessage(role = Roles.ASSISTANT, content = "", toolCalls = calls.toList())
    private fun result(id: String?, text: String = "ok") = ChatMessage(role = Roles.TOOL, toolName = "read_file", toolCallId = id, content = text)
    private fun user(t: String) = ChatMessage(role = Roles.USER, content = t)

    @Test
    fun sanitize_addsPlaceholderForMissingResults() {
        val out = History.sanitize(listOf(user("go"), asst(call("a"), call("b"), call("c")), result("a")))
        assertEquals(5, out.size)
        assertEquals(listOf("a", "b", "c"), out.drop(2).map { it.toolCallId })
        assertEquals(History.NOT_RUN, out[3].content)
        assertEquals(History.NOT_RUN, out[4].content)
    }

    @Test
    fun sanitize_dropsOrphansAndOrdersByCall() {
        val out = History.sanitize(listOf(result("zz"), user("go"), asst(call("a"), call("b")), result("b", "B"), result("a", "A"), result("a", "dup")))
        assertEquals(listOf(Roles.USER, Roles.ASSISTANT, Roles.TOOL, Roles.TOOL), out.map { it.role })
        assertEquals(listOf("A", "B"), out.drop(2).map { it.content })
    }

    @Test
    fun sanitize_assignsIdsToResultsWithoutIds() {
        val out = History.sanitize(listOf(user("go"), asst(call("a"), call("b")), result(null, "1"), result(null, "2")))
        assertEquals(listOf("a", "b"), out.drop(2).map { it.toolCallId })
        assertEquals(listOf("1", "2"), out.drop(2).map { it.content })
    }

    @Test
    fun missingResults_afterStop() {
        val msgs = listOf(user("go"), asst(call("a"), call("b")), result("a"), ChatMessage(role = Roles.NOTE, content = "Stopped"))
        val missing = History.missingResults(msgs)
        assertEquals(listOf("b"), missing.map { it.toolCallId })
        assertTrue(History.missingResults(msgs + missing).isEmpty())
    }

    @Test
    fun modelView_dropsThinkingOnlyAssistantTurns() {
        val msgs = listOf(
            ChatMessage(role = Roles.USER, content = "build it"),
            ChatMessage(role = Roles.ASSISTANT, content = "", thinking = "I should call a tool"),
            ChatMessage(role = Roles.ASSISTANT, content = "", toolCalls = listOf(ToolCall("c1", "read_file", "{}"))),
        )
        val view = History.modelView(msgs)
        assertEquals(2, view.size)
        assertEquals(1, view[1].toolCalls.size)
    }

    @Test
    fun modelView_startsAtLatestSummaryAndSkipsUiRoles() {
        val msgs = listOf(
            user("old"), ChatMessage(role = Roles.SUMMARY, content = "s1"), user("mid"),
            ChatMessage(role = Roles.SUMMARY, content = "s2"), ChatMessage(role = Roles.NOTE, content = "n"),
            user("new"), ChatMessage(role = Roles.NUDGE, content = "go on"), ChatMessage(role = Roles.ERROR, content = "e"),
        )
        assertEquals(listOf("s2", "new", "go on"), History.modelView(msgs).map { it.content })
    }

    // ---------- LoopGuard ----------

    @Test
    fun loopGuard_warnsThenStops() {
        val g = LoopGuard()
        assertEquals(LoopGuard.Verdict.OK, g.record("t", "{\"a\":1}", "same"))
        assertEquals(LoopGuard.Verdict.OK, g.record("t", "{ \"a\": 1 }", "same"))
        assertEquals(LoopGuard.Verdict.WARN, g.record("t", "{\"a\":1}", "same"))
        g.record("t", "{\"a\":1}", "same"); g.record("t", "{\"a\":1}", "same")
        assertEquals(LoopGuard.Verdict.STOP, g.record("t", "{\"a\":1}", "same"))
        // a different result resets
        assertEquals(LoopGuard.Verdict.OK, g.record("t", "{\"a\":1}", "changed"))
    }

    // ---------- ActionGuard ----------

    @Test
    fun actionGuard_commitLabels() {
        assertTrue(ActionGuard.isCommit("Send"))
        assertTrue(ActionGuard.isCommit("Pay now"))
        assertTrue(ActionGuard.isCommit("ImageButton | send button"))
        assertTrue(ActionGuard.isCommit("Delete chat"))
        assertTrue(ActionGuard.isCommit("Place  order"))
        assertFalse(ActionGuard.isCommit("Settings"))
        assertFalse(ActionGuard.isCommit("Facebook"))
        assertFalse(ActionGuard.isCommit("Tips and tricks"))
        assertFalse(ActionGuard.isCommit(null))
        assertTrue(ActionGuard.isSearchField("Search Google or type URL"))
        assertFalse(ActionGuard.isSearchField("Message"))
    }

    // ---------- Compactor ----------

    @Test
    fun compactor_cutNeverStartsOnToolResult() {
        val big = "x".repeat(1000)
        val view = listOf(
            user("task"), asst(call("a")), result("a", big), ChatMessage(role = Roles.ASSISTANT, content = big),
            user("more"), asst(call("b")), result("b", big),
        )
        val cut = Compactor.cutIndex(view, keepChars = 1100)
        assertTrue(cut > 0)
        assertTrue(view[cut].role != Roles.TOOL)
        assertEquals(0, Compactor.cutIndex(view.take(3), keepChars = 10))
    }

    @Test
    fun compactor_transcriptClipsMiddle() {
        val msgs = (1..200).map { user("message number $it " + "y".repeat(100)) }
        val t = Compactor.transcript(msgs, 3000)
        assertTrue(t.length <= 3100)
        assertTrue(t.contains("message number 1 "))
        assertTrue(t.contains("message number 200 "))
        assertTrue(t.contains("omitted"))
    }

    // ---------- Checkpoints ----------

    @Test
    fun checkpoints_restoreEditsCreatesAndDeletes() {
        val tmp = Files.createTempDirectory("cp").toFile()
        try {
            val base = File(tmp, "checkpoints")
            val conv = Checkpoints.conversationDir(base, "chat-1")
            val ws = File(tmp, "ws").apply { mkdirs() }
            val edited = File(ws, "a.txt").apply { writeText("original") }
            val created = File(ws, "new.txt")
            val folder = File(ws, "dir").apply { mkdirs(); File(this, "f.txt").writeText("keep me") }

            val r1 = Checkpoints.Recorder(conv, "edit_file")
            r1.snapshot(edited); edited.writeText("changed")
            r1.snapshot(created); created.writeText("brand new")
            val n1 = r1.commit()!!

            val r2 = Checkpoints.Recorder(conv, "delete_path")
            r2.snapshot(folder); folder.deleteRecursively()
            val n2 = r2.commit()!!

            assertEquals(null, Checkpoints.Recorder(conv, "noop").commit())

            Checkpoints.restoreAll(conv, listOf(n1, n2))
            assertEquals("original", edited.readText())
            assertFalse(created.exists())
            assertEquals("keep me", File(folder, "f.txt").readText())
            // a second restore of the same checkpoint does nothing
            edited.writeText("later")
            assertTrue(Checkpoints.restore(conv, n1).isEmpty())
            assertEquals("later", edited.readText())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
