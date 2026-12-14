package com.mobileagent.app.agent

import com.mobileagent.app.data.Workspace
import com.mobileagent.app.util.Net
import org.json.JSONObject
import java.io.File

object NetTools {
    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            "download_file",
            "Download a URL to a file or folder (follows redirects). Then use extract_archive for zips/tarballs.",
            listOf(
                Param("url", "string", "http(s) URL"),
                Param("path", "string", "Destination file or folder (default: downloads/ in the workspace)", false),
            ),
            Risk.WRITE,
        ) { download(it) },
        ToolSpec(
            "fetch_url",
            "Fetch a web page or API and return its readable text (HTML is converted to text). Max ~30k chars.",
            listOf(Param("url", "string", "http(s) URL"), Param("raw", "boolean", "Return raw HTML/JSON instead of text", false)),
            Risk.READ,
        ) { fetch(it) },
        ToolSpec(
            "http_request",
            "Send any HTTP request (GET/POST/PUT/PATCH/DELETE) with optional headers and body. Returns status, headers and body.",
            listOf(
                Param("url", "string", "URL"),
                Param("method", "string", "HTTP method (default GET)", false),
                Param("headers", "object", "Header map, e.g. {\"Authorization\": \"Bearer ...\"}", false),
                Param("body", "string", "Request body", false),
            ),
            Risk.WRITE,
        ) { httpRequest(it) },
        ToolSpec(
            "web_search",
            "Search the web (DuckDuckGo). Returns titles, URLs and snippets. Follow up with fetch_url.",
            listOf(Param("query", "string", "Search query")),
            Risk.READ,
        ) { search(it) },
    )

    private fun ToolContext.download(a: Args): String {
        val url = a.str("url").trim()
        val dest = if (a.has("path")) file(a.str("path")) else File(root, "downloads").apply { mkdirs() }
        if (a.has("path") && a.str("path").endsWith("/")) dest.mkdirs()
        progress("Downloading ${url.takeLast(60)}…")
        val r = Net.download(url, dest) { done, total ->
            val pct = if (total > 0) " ${done * 100 / total}%" else ""
            progress("Downloading$pct (${Workspace.humanSize(done)})")
        }
        return "Downloaded ${Workspace.humanSize(r.bytes)} to ${show(r.file)} (type: ${r.contentType ?: "unknown"})"
    }

    private fun ToolContext.fetch(a: Args): String {
        val url = a.str("url").trim()
        progress("Fetching ${url.take(60)}…")
        val r = Net.request(url, maxChars = 400_000)
        val isHtml = r.contentType.contains("html", true) || r.body.trimStart().startsWith("<")
        val text = if (isHtml && !a.bool("raw", false)) Net.htmlToText(r.body) else r.body
        return "HTTP ${r.code} ${r.contentType}\n\n" + clip(text, 30_000)
    }

    private fun ToolContext.httpRequest(a: Args): String {
        val headers = mutableMapOf<String, String>()
        val h = a.json.opt("headers")
        val obj = when (h) {
            is JSONObject -> h
            is String -> try { JSONObject(h) } catch (e: Exception) { null }
            else -> null
        }
        obj?.keys()?.forEach { k -> headers[k] = obj.optString(k) }
        val method = a.strOr("method", "GET").uppercase()
        progress("$method ${a.str("url").take(60)}")
        val r = Net.request(a.str("url"), method, headers, if (a.has("body")) a.str("body") else null)
        return "HTTP ${r.code}\n${r.headers.take(1500)}\n\n${clip(r.body, 25_000)}"
    }

    private fun ToolContext.search(a: Args): String {
        val q = a.str("query")
        progress("Searching: $q")
        val hits = Net.webSearch(q)
        if (hits.isEmpty()) return "No results (or the search page changed). Try fetch_url on a known site."
        return hits.mapIndexed { i, h -> "${i + 1}. ${h.title}\n   ${h.url}\n   ${h.snippet}" }.joinToString("\n")
    }
}

object SkillTools {
    fun all(): List<ToolSpec> = listOf(
        ToolSpec("list_skills", "List installed skills (SKILL.md instruction packs) with descriptions.", emptyList(), Risk.READ) {
            val list = skills.refresh()
            if (list.isEmpty()) "No skills installed." else list.joinToString("\n") {
                "- ${it.name}${if (it.enabled) "" else " (disabled)"}: ${it.description}  [${show(it.dir)}]"
            }
        },
        ToolSpec(
            "read_skill",
            "Load a skill's full SKILL.md instructions (and list its extra files). Do this before starting a task that matches a skill.",
            listOf(Param("name", "string", "Skill name")),
            Risk.READ,
        ) { a ->
            val s = skills.find(a.str("name"))
            if (s == null) {
                "Error: no skill named '${a.str("name")}'. Available: " + skills.skills.value.joinToString { it.name }
            } else {
                val extras = s.dir.walkTopDown().filter { it.isFile && !it.name.equals("SKILL.md", true) && it.name != ".disabled" }
                    .take(50).map { show(it) }.toList()
                buildString {
                    append("# Skill: ${s.name}\nFolder: ${show(s.dir)}\n\n")
                    append(clip(skills.readRaw(s), 30_000))
                    if (extras.isNotEmpty()) append("\n\nExtra files in this skill:\n" + extras.joinToString("\n"))
                }
            }
        },
        ToolSpec(
            "create_skill",
            "Create (or overwrite) a reusable skill: a SKILL.md with a name, a one-sentence description of WHEN to use it, and step-by-step instructions in Markdown.",
            listOf(
                Param("name", "string", "Short kebab-case name, e.g. android-apk-builder"),
                Param("description", "string", "When to use this skill (one sentence)"),
                Param("instructions", "string", "Markdown body: steps, commands, file templates, gotchas"),
                Param("overwrite", "boolean", "Replace an existing skill with the same name", false),
            ),
            Risk.WRITE,
        ) { a ->
            val s = skills.save(a.str("name"), a.str("description"), a.str("instructions"), a.bool("overwrite", false))
            "Saved skill '${s.name}' at ${show(s.file)}"
        },
        ToolSpec(
            "import_skill",
            "Install skills from a SKILL.md / .md file, a folder, or a .zip (e.g. one you downloaded).",
            listOf(Param("path", "string", "Path to .md, .zip or folder")),
            Risk.WRITE,
        ) { a ->
            val f = file(a.str("path"))
            if (!f.exists()) "Error: not found: ${f.path}" else {
                val names = skills.importFile(f)
                "Imported skills: ${names.joinToString()}"
            }
        },
        ToolSpec(
            "update_plan",
            "Show the user your step-by-step plan and progress for a multi-step task. Mark each step [x] done, [>] in progress or [ ] todo.",
            listOf(Param("plan", "string", "Markdown checklist, one step per line")),
            Risk.READ,
        ) { "Plan updated." },
    )
}
