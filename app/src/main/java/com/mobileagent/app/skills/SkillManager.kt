package com.mobileagent.app.skills

import android.content.Context
import android.net.Uri
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.util.Archives
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException

data class Skill(
    val name: String,
    val description: String,
    val dir: File,
    val enabled: Boolean,
    val bundled: Boolean,
) {
    val file: File get() = File(dir, "SKILL.md")
}

/**
 * SKILL.md manager. Each skill is a folder in <workspace>/skills/<name>/ containing SKILL.md
 * (YAML front matter with name + description, then instructions) and optional extra files.
 */
class SkillManager(private val app: Context) {

    private val _skills = MutableStateFlow<List<Skill>>(emptyList())
    val skills: StateFlow<List<Skill>> = _skills.asStateFlow()

    private val bundledNames: Set<String> by lazy {
        (app.assets.list("skills") ?: emptyArray()).toSet()
    }

    val dir: File
        get() = File(Workspace.root(app), "skills").apply { mkdirs() }

    @Synchronized
    fun refresh(): List<Skill> {
        ensureBundled()
        val list = scan()
        _skills.value = list
        return list
    }

    /** Copies bundled skills (missing ones only) and the sandbox scripts (always refreshed). */
    @Synchronized
    fun ensureBundled() {
        val root = dir
        // Bundled skills are refreshed when the app version changes, so fixes reach existing installs.
        // A bundled SKILL.md the user edited is kept next to it as SKILL.md.bak.
        val versionCode = try {
            @Suppress("DEPRECATION")
            app.packageManager.getPackageInfo(app.packageName, 0).versionCode
        } catch (e: Exception) {
            0
        }
        val marker = File(root, ".bundled-version")
        val upgraded = (if (marker.isFile) marker.readText().trim() else "") != versionCode.toString()
        for (name in bundledNames) {
            val target = File(root, name)
            val skillFile = File(target, "SKILL.md")
            if (!skillFile.exists()) {
                copyAssetDir("skills/$name", target)
            } else if (upgraded) {
                try {
                    val bundled = app.assets.open("skills/$name/SKILL.md").use { it.readBytes() }.toString(Charsets.UTF_8)
                    if (skillFile.readText() != bundled) skillFile.copyTo(File(target, "SKILL.md.bak"), overwrite = true)
                    copyAssetDir("skills/$name", target)
                } catch (e: IOException) {
                    // keep the existing copy
                }
            }
        }
        if (upgraded) {
            try {
                marker.writeText(versionCode.toString())
            } catch (e: IOException) {
                // retried next start
            }
        }
        val sandbox = File(Workspace.root(app), "sandbox")
        if (sandboxCopiedTo != sandbox.absolutePath) {
            try {
                copyAssetDir("sandbox", sandbox)
                sandboxCopiedTo = sandbox.absolutePath
            } catch (e: IOException) {
                // optional
            }
        }
    }

    private var sandboxCopiedTo: String? = null

    private fun copyAssetDir(assetPath: String, target: File) {
        val children = app.assets.list(assetPath) ?: emptyArray()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            app.assets.open(assetPath).use { input -> target.outputStream().use { input.copyTo(it) } }
            if (target.name.endsWith(".sh")) target.setExecutable(true, false)
            return
        }
        target.mkdirs()
        for (child in children) copyAssetDir("$assetPath/$child", File(target, child))
    }

    private fun scan(): List<Skill> {
        val folders = dir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return folders.mapNotNull { folder ->
            val md = findSkillFile(folder) ?: return@mapNotNull null
            val (meta, body) = parseFrontmatter(md.readText())
            Skill(
                name = meta["name"]?.ifBlank { null } ?: folder.name,
                description = meta["description"]?.ifBlank { null } ?: firstLine(body),
                dir = folder,
                enabled = !File(folder, ".disabled").exists(),
                bundled = folder.name in bundledNames,
            )
        }.sortedBy { it.name.lowercase() }
    }

    private fun findSkillFile(folder: File): File? =
        folder.listFiles()?.firstOrNull { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) }

    fun find(name: String): Skill? {
        val list = refresh()
        val wanted = name.trim().removeSuffix("/SKILL.md")
        return list.firstOrNull { it.name.equals(wanted, true) }
            ?: list.firstOrNull { it.dir.name.equals(wanted, true) }
            ?: list.firstOrNull { it.dir.name.equals(slug(wanted), true) }
    }

    fun readRaw(skill: Skill): String = (findSkillFile(skill.dir) ?: skill.file).readText()

    /** Creates or overwrites a skill from parts. */
    fun save(name: String, description: String, instructions: String, overwrite: Boolean): Skill {
        val folder = File(dir, slug(name))
        val file = File(folder, "SKILL.md")
        if (file.exists() && !overwrite) throw IOException("Skill '${folder.name}' already exists. Pass overwrite=true to replace it.")
        folder.mkdirs()
        file.writeText(compose(name.trim(), description.trim(), instructions.trim()))
        refresh()
        return find(name) ?: throw IOException("Saved, but could not reload the skill")
    }

    /** Saves raw SKILL.md text (from the editor). Returns the skill name. */
    fun saveRaw(raw: String, previousDir: File?): String {
        val (meta, body) = parseFrontmatter(raw)
        val name = meta["name"]?.ifBlank { null } ?: previousDir?.name ?: throw IOException("Add a 'name:' line in the front matter")
        val text = if (meta.isEmpty()) compose(name, firstLine(body), body) else raw
        val folder = previousDir ?: File(dir, slug(name))
        folder.mkdirs()
        File(folder, "SKILL.md").writeText(text)
        refresh()
        return name
    }

    fun delete(skill: Skill) {
        skill.dir.deleteRecursively()
        refresh()
    }

    fun setEnabled(skill: Skill, enabled: Boolean) {
        val marker = File(skill.dir, ".disabled")
        if (enabled) marker.delete() else marker.writeText("disabled")
        refresh()
    }

    /** Imports a .md file or a .zip containing one or more skill folders. Returns imported names. */
    fun importUri(uri: Uri): List<String> {
        val name = Workspace.displayName(app, uri)
        val tmp = File(app.cacheDir, "skill-import-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val local = File(tmp, name)
            app.contentResolver.openInputStream(uri)?.use { input -> local.outputStream().use { input.copyTo(it) } }
                ?: throw IOException("Could not read $name")
            return importFile(local)
        } finally {
            tmp.deleteRecursively()
        }
    }

    fun importFile(file: File): List<String> {
        if (file.isDirectory) return importFolderTree(file)
        val isZip = file.name.endsWith(".zip", true) || file.name.endsWith(".skill", true) || looksLikeZip(file)
        if (isZip) {
            val out = File(app.cacheDir, "skill-unzip-${System.currentTimeMillis()}")
            try {
                Archives.unzip(file, out)
                return importFolderTree(out)
            } finally {
                out.deleteRecursively()
            }
        }
        val text = file.readText()
        return listOf(importMarkdown(text, file.nameWithoutExtension.removeSuffix(".SKILL")))
    }

    private fun importFolderTree(root: File): List<String> {
        val skillFiles = root.walkTopDown().filter { it.isFile && it.name.equals("SKILL.md", true) }.toList()
        if (skillFiles.isEmpty()) {
            val mds = root.walkTopDown().filter { it.isFile && it.extension.equals("md", true) }.toList()
            if (mds.isEmpty()) throw IOException("No SKILL.md or .md files found")
            return mds.map { importMarkdown(it.readText(), it.nameWithoutExtension) }
        }
        val names = mutableListOf<String>()
        for (sf in skillFiles) {
            val (meta, _) = parseFrontmatter(sf.readText())
            val folder = sf.parentFile ?: continue
            val skillName = meta["name"]?.ifBlank { null } ?: folder.name
            val target = File(dir, slug(skillName))
            if (target.exists()) target.deleteRecursively()
            folder.copyRecursively(target, overwrite = true)
            if (!sf.name.equals("SKILL.md")) {
                File(target, sf.name).renameTo(File(target, "SKILL.md"))
            }
            names.add(skillName)
        }
        refresh()
        return names
    }

    private fun importMarkdown(text: String, fallbackName: String): String {
        val (meta, body) = parseFrontmatter(text)
        val name = meta["name"]?.ifBlank { null } ?: fallbackName.ifBlank { "imported-skill" }
        val content = if (meta.isEmpty()) compose(name, firstLine(body), body) else text
        val folder = File(dir, slug(name)).apply { mkdirs() }
        File(folder, "SKILL.md").writeText(content)
        refresh()
        return name
    }

    private fun looksLikeZip(f: File): Boolean = try {
        f.inputStream().use { s ->
            val b = ByteArray(2)
            s.read(b) == 2 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()
        }
    } catch (e: IOException) {
        false
    }

    companion object {
        fun slug(name: String): String =
            name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(64).ifEmpty { "skill" }

        fun firstLine(body: String): String =
            body.lines().map { it.trim().trimStart('#').trim() }.firstOrNull { it.isNotEmpty() }?.take(200) ?: ""

        fun compose(name: String, description: String, instructions: String): String {
            val desc = description.replace("\n", " ").trim()
            return "---\nname: $name\ndescription: $desc\n---\n\n$instructions\n"
        }

        /** Parses simple YAML front matter (key: value, folded/literal blocks). */
        fun parseFrontmatter(text: String): Pair<Map<String, String>, String> {
            val t = text.replace("\r\n", "\n").trimStart('﻿')
            val lines = t.split("\n")
            if (lines.isEmpty() || lines[0].trim() != "---") return emptyMap<String, String>() to t
            var end = -1
            for (i in 1 until lines.size) {
                if (lines[i].trim() == "---") {
                    end = i; break
                }
            }
            if (end < 0) return emptyMap<String, String>() to t
            val meta = linkedMapOf<String, String>()
            var currentKey: String? = null
            for (i in 1 until end) {
                val line = lines[i]
                if (line.isBlank()) continue
                val keyMatch = Regex("^([A-Za-z0-9_-]+):\\s*(.*)$").find(line)
                if (keyMatch != null && !line.startsWith(" ") && !line.startsWith("\t")) {
                    currentKey = keyMatch.groupValues[1].lowercase()
                    var value = keyMatch.groupValues[2].trim()
                    if (value == ">" || value == "|" || value == ">-" || value == "|-") value = ""
                    meta[currentKey] = value.removeSurrounding("\"").removeSurrounding("'")
                } else if (currentKey != null) {
                    val prev = meta[currentKey] ?: ""
                    meta[currentKey] = (if (prev.isEmpty()) "" else "$prev ") + line.trim()
                }
            }
            val body = lines.drop(end + 1).joinToString("\n").trimStart('\n')
            return meta to body
        }
    }
}
