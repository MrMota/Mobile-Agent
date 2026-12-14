package com.mobileagent.app.agent

/**
 * Best-effort repair of the almost-JSON that small local models write for tool arguments:
 * code fences, text around the object, trailing commas, single quotes, unquoted keys,
 * Python literals, raw newlines/tabs inside strings, bad backslash escapes, unescaped inner
 * quotes and missing closing brackets. Pure string work (no org.json) so it is unit-testable.
 * Callers parse the original first and only fall back to the repaired text.
 */
object JsonRepair {

    fun repair(raw: String): String {
        var s = raw.trim()
        // ```json ... ``` fences
        if (s.startsWith("```")) {
            s = s.removePrefix("```").let { it.substring(it.indexOf('\n').let { i -> if (i < 0) 0 else i + 1 }) }
            val end = s.lastIndexOf("```")
            if (end >= 0) s = s.substring(0, end)
            s = s.trim()
        }
        // text before the object
        val firstBrace = s.indexOf('{')
        if (firstBrace > 0) s = s.substring(firstBrace)
        if (s.isEmpty()) return "{}"
        // "key": "value" with no braces at all
        if (s[0] != '{' && s[0] != '[') s = "{$s"

        val out = StringBuilder(s.length + 16)
        val stack = ArrayDeque<Char>()
        var inString = false
        var quote = '"'
        var i = 0
        val n = s.length

        fun nextNonSpace(from: Int): Char? {
            var j = from
            while (j < n && s[j].isWhitespace()) j++
            return if (j < n) s[j] else null
        }

        fun dropTrailingComma() {
            var k = out.length - 1
            while (k >= 0 && out[k].isWhitespace()) k--
            if (k >= 0 && out[k] == ',') out.deleteCharAt(k)
        }

        while (i < n) {
            val c = s[i]
            if (inString) {
                when {
                    c == '\\' -> {
                        val nx = if (i + 1 < n) s[i + 1] else null
                        when {
                            nx == null -> out.append("\\\\")
                            quote == '\'' && nx == '\'' -> { out.append('\''); i++ }
                            nx in "\"\\/bfnrt" -> { out.append('\\').append(nx); i++ }
                            nx == 'u' && i + 5 < n && s.substring(i + 2, i + 6).all { it.isLetterOrDigit() && it.lowercaseChar() in "0123456789abcdef" } -> {
                                out.append(s, i, i + 6); i += 5
                            }
                            else -> out.append("\\\\") // invalid escape like \d: keep the backslash literally
                        }
                    }
                    c == quote -> {
                        if (quote == '"') {
                            // a quote only closes the string when JSON structure follows; otherwise it is an inner quote
                            val nx = nextNonSpace(i + 1)
                            if (nx == null || nx == ',' || nx == '}' || nx == ']' || nx == ':') {
                                out.append('"'); inString = false
                            } else {
                                out.append("\\\"")
                            }
                        } else {
                            out.append('"'); inString = false
                        }
                    }
                    c == '"' -> out.append("\\\"") // double quote inside a single-quoted string
                    c == '\n' -> out.append("\\n")
                    c == '\r' -> out.append("\\r")
                    c == '\t' -> out.append("\\t")
                    c < ' ' -> out.append(String.format("\\u%04x", c.code))
                    else -> out.append(c)
                }
                i++
                continue
            }
            when {
                c == '"' || c == '\'' -> { inString = true; quote = c; out.append('"') }
                c == '{' || c == '[' -> { stack.addLast(c); out.append(c) }
                c == '}' || c == ']' -> {
                    dropTrailingComma()
                    if (stack.isNotEmpty()) stack.removeLast()
                    out.append(c)
                    if (stack.isEmpty()) {
                        // ignore anything after the top-level object closes
                        return out.toString()
                    }
                }
                c.isLetter() || c == '_' || c == '$' -> {
                    var j = i
                    while (j < n && (s[j].isLetterOrDigit() || s[j] == '_' || s[j] == '$' || s[j] == '-')) j++
                    val word = s.substring(i, j)
                    when {
                        nextNonSpace(j) == ':' -> out.append('"').append(word).append('"') // unquoted key
                        word == "True" -> out.append("true")
                        word == "False" -> out.append("false")
                        word == "None" || word == "undefined" -> out.append("null")
                        else -> out.append(word)
                    }
                    i = j
                    continue
                }
                else -> out.append(c)
            }
            i++
        }
        if (inString) out.append('"')
        dropTrailingComma()
        // a dangling "key": with no value
        val trimmed = out.trimEnd()
        if (trimmed.endsWith(":")) out.append("null")
        while (stack.isNotEmpty()) out.append(if (stack.removeLast() == '{') '}' else ']')
        return out.toString()
    }
}
