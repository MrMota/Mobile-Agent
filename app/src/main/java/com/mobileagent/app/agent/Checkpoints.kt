package com.mobileagent.app.agent

import java.io.File

/**
 * File checkpoints for Undo: before a tool changes a path, its current state is copied to
 * <base>/<conversation>/<checkpoint>/. Restoring puts every path back (or deletes paths that
 * did not exist before). Plain java.io so it is unit-testable.
 */
object Checkpoints {
    const val MAX_BYTES = 50L * 1024 * 1024
    private const val MANIFEST = "manifest.tsv"
    private const val UNDONE = "undone"
    private var counter = 0

    fun conversationDir(base: File, conversationId: String) = File(base, conversationId.replace(Regex("[^A-Za-z0-9_-]"), "_"))

    /** Records the "before" state of the paths one tool call touches. */
    class Recorder(private val convDir: File, toolName: String) {
        val name: String = "%013d-%03d-%s".format(System.currentTimeMillis(), nextCounter(), toolName.replace(Regex("[^A-Za-z0-9_]"), "_").take(40))
        private val dir = File(convDir, name)
        private val lines = mutableListOf<String>()
        private val seen = mutableSetOf<String>()
        var skipped = mutableListOf<String>()
            private set

        val hasEntries: Boolean get() = lines.isNotEmpty()

        /** Call before changing [f]. Returns false when it is too big to back up (the change then has no undo). */
        fun snapshot(f: File): Boolean {
            val path = f.absoluteFile.normalize().path
            if (!seen.add(path)) return true
            if (!f.exists()) {
                lines.add("new\t-\t$path")
                return true
            }
            val size = sizeOf(f, MAX_BYTES + 1)
            if (size > MAX_BYTES) {
                skipped.add(path)
                return false
            }
            val blob = File(File(dir, "blobs"), lines.size.toString())
            blob.parentFile?.mkdirs()
            if (f.isDirectory) f.copyRecursively(blob, overwrite = true) else f.copyTo(blob, overwrite = true)
            lines.add("old\t${blob.name}\t$path")
            return true
        }

        /** Writes the manifest; returns the checkpoint name, or null when nothing was recorded. */
        fun commit(): String? {
            if (lines.isEmpty()) return null
            dir.mkdirs()
            File(dir, MANIFEST).writeText(lines.joinToString("\n"))
            return name
        }
    }

    @Synchronized
    private fun nextCounter(): Int = (counter++) % 1000

    private fun sizeOf(f: File, stopAt: Long): Long {
        if (f.isFile) return f.length()
        var total = 0L
        for (x in f.walkTopDown()) {
            if (x.isFile) total += x.length()
            if (total > stopAt) return total
        }
        return total
    }

    /** Puts back the files of one checkpoint. Returns the restored paths. */
    fun restore(convDir: File, name: String): List<String> {
        val dir = File(convDir, name)
        val manifest = File(dir, MANIFEST)
        if (!manifest.isFile || File(dir, UNDONE).exists()) return emptyList()
        val restored = mutableListOf<String>()
        for (line in manifest.readLines().reversed()) {
            val parts = line.split('\t', limit = 3)
            if (parts.size < 3) continue
            val (kind, blobName, path) = parts
            val target = File(path)
            if (target.exists()) {
                if (target.isDirectory) target.deleteRecursively() else target.delete()
            }
            if (kind == "old") {
                val blob = File(File(dir, "blobs"), blobName)
                target.parentFile?.mkdirs()
                if (blob.isDirectory) blob.copyRecursively(target, overwrite = true) else blob.copyTo(target, overwrite = true)
            }
            restored.add(path)
        }
        File(dir, UNDONE).writeText("1")
        return restored
    }

    /** Restores several checkpoints, newest first, so later changes are unwound before earlier ones. */
    fun restoreAll(convDir: File, names: List<String>): List<String> =
        names.sortedDescending().flatMap { restore(convDir, it) }.distinct()

    /** Deletes checkpoint folders older than [maxAgeMs]. */
    fun prune(base: File, maxAgeMs: Long, now: Long = System.currentTimeMillis()) {
        base.listFiles()?.forEach { conv ->
            conv.listFiles()?.forEach { cp -> if (now - cp.lastModified() > maxAgeMs) cp.deleteRecursively() }
            if (conv.listFiles()?.isEmpty() == true) conv.delete()
        }
    }
}
