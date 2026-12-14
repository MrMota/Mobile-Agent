package com.mobileagent.app.agent

import android.os.Environment
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.util.Archives
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FileTools {

    private val P_PATH = Param("path", "string", "File or folder path. Relative paths are inside the workspace; absolute paths like /storage/emulated/0/Download also work.")

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            "list_dir",
            "List files and folders with sizes. Use recursive=true to see a whole project tree (max 500 entries).",
            listOf(Param("path", "string", "Folder path (default: workspace root)", false), Param("recursive", "boolean", "Include subfolders", false)),
            Risk.READ,
        ) { listDir(it) },
        ToolSpec(
            "read_file",
            "Read a text file. Large files are returned in pages: pass offset (1-based line) and limit (lines).",
            listOf(P_PATH, Param("offset", "integer", "First line to read (default 1)", false), Param("limit", "integer", "Number of lines (default 400)", false)),
            Risk.READ,
        ) { readFile(it) },
        ToolSpec(
            "write_file",
            "Create or overwrite a text file with the full content (folders are created). Set append=true to add to the end instead.",
            listOf(P_PATH, Param("content", "string", "Complete file content"), Param("append", "boolean", "Append instead of overwrite", false)),
            Risk.WRITE,
        ) { writeFile(it) },
        ToolSpec(
            "edit_file",
            "Replace exact text in a file. old_text must match exactly once (include surrounding lines to make it unique) unless replace_all=true.",
            listOf(P_PATH, Param("old_text", "string", "Exact text to find"), Param("new_text", "string", "Replacement text"), Param("replace_all", "boolean", "Replace every occurrence", false)),
            Risk.WRITE,
        ) { editFile(it) },
        ToolSpec(
            "delete_path",
            "Delete a file or a folder (recursively). Cannot be undone.",
            listOf(P_PATH),
            Risk.RISKY,
        ) { deletePath(it) },
        ToolSpec(
            "move_path",
            "Move or rename a file or folder.",
            listOf(Param("from", "string", "Source path"), Param("to", "string", "Destination path")),
            Risk.WRITE,
        ) { movePath(it) },
        ToolSpec(
            "copy_path",
            "Copy a file or folder.",
            listOf(Param("from", "string", "Source path"), Param("to", "string", "Destination path")),
            Risk.WRITE,
        ) { copyPath(it) },
        ToolSpec(
            "make_dir",
            "Create a folder (and parents).",
            listOf(P_PATH),
            Risk.WRITE,
        ) { makeDir(it) },
        ToolSpec(
            "search_files",
            "Search file contents with a regex and/or file names with a glob (e.g. *.java). Returns matching lines with line numbers.",
            listOf(
                Param("path", "string", "Folder to search (default workspace)", false),
                Param("pattern", "string", "Regex to find inside files", false),
                Param("name_glob", "string", "File name glob filter, e.g. *.kt", false),
            ),
            Risk.READ,
        ) { searchFiles(it) },
        ToolSpec(
            "file_info",
            "Size, type, modified date and permissions of a path.",
            listOf(P_PATH),
            Risk.READ,
        ) { fileInfo(it) },
        ToolSpec(
            "extract_archive",
            "Extract .zip, .apk, .jar, .tar, .tar.gz, .tgz or .gz into a folder.",
            listOf(P_PATH, Param("dest", "string", "Destination folder (default: next to the archive, named after it)", false)),
            Risk.WRITE,
        ) { extract(it) },
        ToolSpec(
            "create_zip",
            "Zip a file or folder.",
            listOf(Param("source", "string", "File or folder to zip"), Param("dest", "string", "Output .zip path")),
            Risk.WRITE,
        ) { createZip(it) },
    )

    private fun ToolContext.listDir(a: Args): String {
        val dir = file(a.strOr("path", "."))
        if (!dir.exists()) return "Error: not found: ${dir.path}"
        if (!dir.isDirectory) return "Error: ${dir.path} is a file. Use read_file."
        val sb = StringBuilder("${dir.absolutePath}\n")
        if (a.bool("recursive", false)) {
            var count = 0
            dir.walkTopDown()
                .onEnter { it == dir || !(it.name.startsWith(".") || it.name == "build" || it.name == "node_modules") }
                .forEach { f ->
                    if (f == dir || count >= 500) return@forEach
                    val rel = f.relativeTo(dir).path
                    sb.append(if (f.isDirectory) "$rel/\n" else "$rel  (${Workspace.humanSize(f.length())})\n")
                    count++
                }
            if (count >= 500) sb.append("[stopped at 500 entries]\n")
        } else {
            val files = dir.listFiles()
            if (files == null) return "Error: cannot read ${dir.path} (no permission?)"
            if (files.isEmpty()) sb.append("(empty)\n")
            files.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })).forEach { f ->
                sb.append(if (f.isDirectory) "${f.name}/\n" else "${f.name}  (${Workspace.humanSize(f.length())})\n")
            }
        }
        return sb.toString()
    }

    private fun isBinary(f: File): Boolean {
        val head = ByteArray(minOf(8192L, f.length()).toInt())
        f.inputStream().use { it.read(head) }
        return head.any { it.toInt() == 0 }
    }

    private fun ToolContext.readFile(a: Args): String {
        val f = file(a.str("path"))
        if (!f.exists()) return "Error: not found: ${f.path}"
        if (f.isDirectory) return "Error: ${f.path} is a folder. Use list_dir."
        if (isBinary(f)) return "Binary file ${show(f)} (${Workspace.humanSize(f.length())}). Use extract_archive, open_file or shell tools instead."
        val offset = a.int("offset", 1).coerceAtLeast(1)
        val limit = a.int("limit", 400).coerceIn(1, 3000)
        val lines = mutableListOf<String>()
        var total = 0
        f.bufferedReader().useLines { seq ->
            seq.forEach { line ->
                total++
                if (total >= offset && lines.size < limit) lines.add(line)
            }
        }
        val end = offset + lines.size - 1
        val header = if (offset == 1 && lines.size == total) "${show(f)} ($total lines)\n"
        else "${show(f)} (lines $offset-$end of $total; read more with offset=${end + 1})\n"
        return clip(header + lines.joinToString("\n"), 40_000)
    }

    private fun ToolContext.writeFile(a: Args): String {
        val f = file(a.str("path"))
        val content = a.str("content")
        val note = checkpoint(f)
        f.parentFile?.mkdirs()
        if (a.bool("append", false)) f.appendText(content) else f.writeText(content)
        if (f.name.endsWith(".sh")) f.setExecutable(true, false)
        return "Wrote ${content.length} chars (${content.lines().size} lines) to ${show(f)}$note"
    }

    private fun ToolContext.editFile(a: Args): String {
        val f = file(a.str("path"))
        if (!f.isFile) return "Error: not found: ${f.path}"
        val old = a.str("old_text")
        val new = a.strOr("new_text", "")
        val text = f.readText()
        if (old.isEmpty()) return "Error: old_text is empty"
        val count = countOccurrences(text, old)
        if (count == 0) {
            val trimmed = old.trim()
            val hint = if (trimmed.isNotEmpty() && text.contains(trimmed)) " The text exists with different leading/trailing whitespace; copy it exactly." else " Read the file again and copy the text exactly."
            return "Error: old_text not found in ${show(f)}.$hint"
        }
        val all = a.bool("replace_all", false)
        if (count > 1 && !all) return "Error: old_text appears $count times. Add more surrounding lines to make it unique, or set replace_all=true."
        val updated = if (all) text.replace(old, new) else text.replaceFirst(old, new)
        val note = checkpoint(f)
        f.writeText(updated)
        return "Edited ${show(f)}: replaced ${if (all) count else 1} occurrence(s).$note"
    }

    private fun countOccurrences(text: String, sub: String): Int {
        var count = 0
        var idx = text.indexOf(sub)
        while (idx >= 0) {
            count++
            idx = text.indexOf(sub, idx + sub.length)
        }
        return count
    }

    private fun ToolContext.deletePath(a: Args): String {
        val f = file(a.str("path"))
        val forbidden = setOf("/", "/sdcard", "/storage", "/storage/emulated", "/storage/emulated/0", Environment.getExternalStorageDirectory().absolutePath, root.absolutePath)
        if (f.absolutePath in forbidden) return "Error: refusing to delete ${f.absolutePath}"
        if (!f.exists()) return "Error: not found: ${f.path}"
        val note = checkpoint(f)
        val ok = if (f.isDirectory) f.deleteRecursively() else f.delete()
        return if (ok) "Deleted ${show(f)}$note" else "Error: could not delete ${show(f)} (no permission?)"
    }

    private fun ToolContext.movePath(a: Args): String {
        val from = file(a.str("from"))
        var to = file(a.str("to"))
        if (!from.exists()) return "Error: not found: ${from.path}"
        if (to.isDirectory) to = File(to, from.name)
        val note = checkpoint(from) + checkpoint(to)
        to.parentFile?.mkdirs()
        if (from.renameTo(to)) return "Moved ${show(from)} -> ${show(to)}$note"
        if (from.isDirectory) from.copyRecursively(to, overwrite = true) else from.copyTo(to, overwrite = true)
        if (from.isDirectory) from.deleteRecursively() else from.delete()
        return "Moved ${show(from)} -> ${show(to)}$note"
    }

    private fun ToolContext.copyPath(a: Args): String {
        val from = file(a.str("from"))
        var to = file(a.str("to"))
        if (!from.exists()) return "Error: not found: ${from.path}"
        if (to.isDirectory && from.isFile) to = File(to, from.name)
        val note = checkpoint(to)
        to.parentFile?.mkdirs()
        if (from.isDirectory) from.copyRecursively(to, overwrite = true) else from.copyTo(to, overwrite = true)
        return "Copied ${show(from)} -> ${show(to)}$note"
    }

    private fun ToolContext.makeDir(a: Args): String {
        val f = file(a.str("path"))
        if (!f.exists()) checkpoint(f)
        return if (f.isDirectory || f.mkdirs()) "Folder ready: ${show(f)}" else "Error: could not create ${f.path}"
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        for (c in glob) {
            when (c) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> sb.append('\\').append(c)
                else -> sb.append(c)
            }
        }
        return Regex(sb.append('$').toString(), RegexOption.IGNORE_CASE)
    }

    private fun ToolContext.searchFiles(a: Args): String {
        val dir = file(a.strOr("path", "."))
        if (!dir.exists()) return "Error: not found: ${dir.path}"
        val pattern = a.strOr("pattern", "").ifBlank { null }?.let {
            try {
                Regex(it)
            } catch (e: Exception) {
                Regex(Regex.escape(it))
            }
        }
        val glob = a.strOr("name_glob", "").ifBlank { null }?.let { globToRegex(it) }
        if (pattern == null && glob == null) return "Error: give pattern and/or name_glob"
        val out = StringBuilder()
        var matches = 0
        var scanned = 0
        dir.walkTopDown()
            .onEnter { !(it.name.startsWith(".") && it != dir) && it.name != "node_modules" }
            .filter { it.isFile }
            .forEach { f ->
                if (matches >= 200 || scanned >= 20000) return@forEach
                scanned++
                if (glob != null && !glob.matches(f.name)) return@forEach
                val rel = f.relativeTo(if (dir.isDirectory) dir else dir.parentFile ?: dir).path
                if (pattern == null) {
                    out.append(rel).append('\n'); matches++
                    return@forEach
                }
                if (f.length() > 2_000_000 || isBinary(f)) return@forEach
                var lineNo = 0
                f.bufferedReader().useLines { seq ->
                    for (line in seq) {
                        lineNo++
                        if (pattern.containsMatchIn(line)) {
                            out.append(rel).append(':').append(lineNo).append(": ").append(line.trim().take(200)).append('\n')
                            matches++
                            if (matches >= 200) break
                        }
                    }
                }
            }
        if (matches == 0) return "No matches (scanned $scanned files)."
        if (matches >= 200) out.append("[stopped at 200 matches]")
        return out.toString()
    }

    private fun ToolContext.fileInfo(a: Args): String {
        val f = file(a.str("path"))
        if (!f.exists()) return "Not found: ${f.absolutePath}"
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(f.lastModified()))
        val size = if (f.isDirectory) {
            val total = f.walkTopDown().filter { it.isFile }.take(100000).sumOf { it.length() }
            "${Workspace.humanSize(total)} total, ${f.listFiles()?.size ?: 0} entries"
        } else Workspace.humanSize(f.length())
        return buildString {
            append("path: ${f.absolutePath}\n")
            append("type: ${if (f.isDirectory) "folder" else "file"}\n")
            append("size: $size\n")
            append("modified: $date\n")
            append("readable: ${f.canRead()}, writable: ${f.canWrite()}, executable: ${f.canExecute()}\n")
            append("inside workspace: ${Workspace.isInside(app, f)}")
        }
    }

    private fun ToolContext.extract(a: Args): String {
        val archive = file(a.str("path"))
        if (!archive.isFile) return "Error: not found: ${archive.path}"
        val base = archive.name.replace(Regex("(?i)\\.(tar\\.gz|tgz|tar|zip|apk|jar|aar|gz)$"), "")
        val dest = if (a.has("dest")) file(a.str("dest")) else File(archive.parentFile, base)
        progress("Extracting ${archive.name}…")
        val note = checkpoint(dest)
        val r = Archives.extract(archive, dest)
        val top = dest.listFiles()?.take(30)?.joinToString("\n") { (if (it.isDirectory) "${it.name}/" else it.name) } ?: ""
        return "Extracted ${r.files} files, ${r.dirs} folders (${Workspace.humanSize(r.bytes)}) to ${show(dest)}$note\nTop level:\n$top"
    }

    private fun ToolContext.createZip(a: Args): String {
        val src = file(a.str("source"))
        if (!src.exists()) return "Error: not found: ${src.path}"
        val dest = file(a.str("dest"))
        progress("Zipping ${src.name}…")
        val note = checkpoint(dest)
        val n = Archives.zip(src, dest)
        return "Created ${show(dest)}$note with $n files (${Workspace.humanSize(dest.length())})"
    }
}
