package com.mobileagent.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.app.agent.summarizeArgs
import com.mobileagent.app.data.ChatMessage
import com.mobileagent.app.data.Roles

private val LogShape = RoundedCornerShape(8.dp)

@Composable
fun MessageItem(m: ChatMessage, streaming: Boolean = false, onUndo: ((ChatMessage) -> Unit)? = null) {
    when (m.role) {
        Roles.USER -> UserBubble(m.content)
        Roles.ASSISTANT -> AssistantBlock(m, streaming)
        Roles.TOOL -> ToolResult(m, onUndo)
        Roles.ERROR -> ErrorBlock(m.content)
        Roles.SUMMARY -> SummaryBlock(m.content)
        else -> NoteLine(m.content)
    }
}

/** The signature: an amber prompt glyph in front of every action. */
@Composable
fun PromptGlyph() {
    Text("›", fontFamily = Mono, fontSize = 15.sp, color = AgentColors.Accent, fontWeight = FontWeight.Medium)
}

@Composable
private fun UserBubble(text: String) {
    Row(Modifier.fillMaxWidth().padding(start = 48.dp, top = 8.dp, bottom = 8.dp), horizontalArrangement = Arrangement.End) {
        Surface(color = AgentColors.Raised, shape = RoundedCornerShape(12.dp, 12.dp, 4.dp, 12.dp)) {
            SelectionContainer {
                Text(text, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun AssistantBlock(m: ChatMessage, streaming: Boolean) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (m.thinking.isNotBlank()) ThinkingBlock(m.thinking, streaming && m.content.isEmpty())
        if (m.content.isNotBlank()) {
            // own dark panel so the reply stays readable over the backdrop picture
            Box(
                Modifier.fillMaxWidth()
                    .background(AgentColors.Deep.copy(alpha = 0.82f), LogShape)
                    .border(1.dp, AgentColors.Hairline, LogShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) { MarkdownText(m.content) }
        } else if (streaming && m.thinking.isBlank()) {
            Text("…", color = AgentColors.Muted)
        }
        if (m.toolCalls.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (call in m.toolCalls) {
                    Row(
                        Modifier.fillMaxWidth()
                            .background(AgentColors.Deep, LogShape)
                            .border(1.dp, AgentColors.Hairline, LogShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PromptGlyph()
                        Spacer(Modifier.width(8.dp))
                        Text(call.name, style = CodeStyle, color = AgentColors.Text, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            summarizeArgs(call.arguments),
                            style = CodeStyle, color = AgentColors.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ThinkingBlock(text: String, live: Boolean) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .background(AgentColors.Deep.copy(alpha = 0.82f), LogShape)
            .border(1.dp, AgentColors.Hairline, LogShape)
            .clickable { open = !open }
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .animateContentSize(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (live) "Thinking" else "Thought process", style = MaterialTheme.typography.bodySmall, color = AgentColors.Text2)
            Spacer(Modifier.weight(1f))
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = AgentColors.Muted, modifier = Modifier.size(18.dp))
        }
        if (open || live) {
            Text(
                if (open) text else text.takeLast(280),
                style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted,
                maxLines = if (open) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun ToolResult(m: ChatMessage, onUndo: ((ChatMessage) -> Unit)?) {
    var open by rememberSaveable { mutableStateOf(false) }
    val isPlan = m.toolName == "update_plan"
    Column(
        Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp)
            .background(AgentColors.Deep, LogShape)
            .border(1.dp, AgentColors.Hairline, LogShape)
            .clickable { open = !open }
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .animateContentSize(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(m.toolName ?: "tool", style = MetaStyle)
            Spacer(Modifier.width(8.dp))
            Text(
                if (m.isError) "failed" else "done",
                style = MetaStyle,
                color = if (m.isError) AgentColors.Negative else AgentColors.Muted,
            )
            if (m.images.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                Text("screenshot", style = MetaStyle)
            }
            Spacer(Modifier.weight(1f))
            if (m.checkpoint != null) {
                if (m.undone) {
                    Text("undone", style = MetaStyle, color = AgentColors.Muted)
                } else if (onUndo != null) {
                    Text(
                        "Undo",
                        style = MetaStyle,
                        color = AgentColors.Text2,
                        modifier = Modifier.clickable { onUndo(m) }.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = AgentColors.Muted, modifier = Modifier.size(18.dp))
        }
        if (m.attachments.isNotEmpty()) AttachmentRow(m.attachments)
        if (!isPlan || open) {
            if (open) {
                SelectionContainer {
                    Box(Modifier.horizontalScroll(rememberScrollState())) {
                        Text(m.content, style = CodeStyle, color = AgentColors.Text2, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            } else {
                Text(
                    m.content.lines().take(3).joinToString("\n"),
                    style = CodeStyle, color = AgentColors.Muted, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ErrorBlock(text: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp)
            .background(AgentColors.Card, CardShape)
            .border(1.dp, AgentColors.Hairline, CardShape)
            .padding(12.dp),
    ) {
        Icon(Icons.Outlined.ErrorOutline, null, tint = AgentColors.Negative, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        SelectionContainer { Text(text, color = AgentColors.Text, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun SummaryBlock(text: String) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp)
            .border(1.dp, AgentColors.Hairline, LogShape)
            .clickable { open = !open }
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .animateContentSize(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Earlier messages compacted into a summary", style = MetaStyle, modifier = Modifier.weight(1f))
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = AgentColors.Muted, modifier = Modifier.size(18.dp))
        }
        if (open) {
            SelectionContainer {
                Text(text.substringAfter('\n').trim(), style = CodeStyle, color = AgentColors.Text2, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

@Composable
private fun NoteLine(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        style = MetaStyle,
        textAlign = TextAlign.Center,
    )
}

// ---------------- Markdown-lite ----------------

private sealed class Block {
    data class Prose(val text: String) : Block()
    data class Code(val lang: String, val code: String) : Block()
}

private fun splitBlocks(md: String): List<Block> {
    val out = mutableListOf<Block>()
    val lines = md.replace("\r\n", "\n").split("\n")
    val buf = StringBuilder()
    var inCode = false
    var lang = ""
    for (line in lines) {
        val trimmed = line.trimStart()
        if (trimmed.startsWith("```")) {
            if (inCode) {
                out.add(Block.Code(lang, buf.toString().trimEnd('\n')))
                buf.clear(); inCode = false
            } else {
                if (buf.isNotBlank()) out.add(Block.Prose(buf.toString().trim('\n')))
                buf.clear(); inCode = true; lang = trimmed.removePrefix("```").trim()
            }
            continue
        }
        buf.append(line).append('\n')
    }
    if (buf.isNotBlank()) out.add(if (inCode) Block.Code(lang, buf.toString().trimEnd('\n')) else Block.Prose(buf.toString().trim('\n')))
    return out
}

@Composable
fun MarkdownText(md: String) {
    val blocks = remember(md) { splitBlocks(md) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (b in blocks) {
            when (b) {
                is Block.Prose -> SelectionContainer { Text(renderInline(b.text), style = MaterialTheme.typography.bodyLarge) }
                is Block.Code -> CodeBlock(b.lang, b.code)
            }
        }
    }
}

@Composable
private fun CodeBlock(lang: String, code: String) {
    val ctx = LocalContext.current
    Column(
        Modifier.fillMaxWidth()
            .background(AgentColors.Deep, LogShape)
            .border(1.dp, AgentColors.Hairline, LogShape),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(lang.ifBlank { "code" }, style = MetaStyle)
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { copyText(ctx, code) }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Outlined.ContentCopy, "Copy code", tint = AgentColors.Muted, modifier = Modifier.size(16.dp))
            }
        }
        SelectionContainer {
            Box(Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                Text(code, style = CodeStyle, color = AgentColors.Text)
            }
        }
    }
}

fun copyText(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("Mobile Agent", text))
}

private fun renderInline(text: String): AnnotatedString = buildAnnotatedString {
    val lines = text.split("\n")
    lines.forEachIndexed { idx, raw ->
        var line = raw
        var heading = 0
        val t = line.trimStart()
        if (t.startsWith("#")) {
            heading = t.takeWhile { it == '#' }.length
            line = t.drop(heading).trimStart()
        } else if (t.startsWith("- [x] ") || t.startsWith("- [ ] ")) {
            line = t
        } else if (t.startsWith("- ") || t.startsWith("* ")) {
            val indent = raw.length - t.length
            line = " ".repeat(indent) + "•  " + t.drop(2)
        }
        if (heading > 0) {
            withStyle(SpanStyle(fontWeight = FontWeight.Medium, fontSize = if (heading <= 2) 17.sp else 16.sp)) { appendInline(this, line) }
        } else {
            appendInline(this, line)
        }
        if (idx < lines.size - 1) append("\n")
    }
}

private fun appendInline(b: AnnotatedString.Builder, line: String) {
    var i = 0
    while (i < line.length) {
        when {
            line.startsWith("**", i) -> {
                val end = line.indexOf("**", i + 2)
                if (end > i + 2) {
                    b.withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(line.substring(i + 2, end)) }
                    i = end + 2
                } else {
                    b.append("**"); i += 2
                }
            }
            line[i] == '`' -> {
                val end = line.indexOf('`', i + 1)
                if (end > i + 1) {
                    b.withStyle(SpanStyle(fontFamily = Mono, fontSize = 13.sp, background = AgentColors.Raised)) {
                        append(line.substring(i + 1, end))
                    }
                    i = end + 1
                } else {
                    b.append('`'); i++
                }
            }
            else -> {
                b.append(line[i]); i++
            }
        }
    }
}
