package com.mobileagent.app.util

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Extracts .zip/.apk/.jar/.tar/.tar.gz/.tgz/.gz and creates zips, with path-traversal protection. */
object Archives {

    data class Result(val files: Int, val dirs: Int, val bytes: Long, val dest: File)

    fun extract(archive: File, dest: File): Result {
        if (!archive.isFile) throw IOException("Not a file: ${archive.path}")
        dest.mkdirs()
        val name = archive.name.lowercase()
        return when {
            name.endsWith(".tar.gz") || name.endsWith(".tgz") ->
                GZIPInputStream(BufferedInputStream(FileInputStream(archive))).use { untar(it, dest) }
            name.endsWith(".tar") ->
                BufferedInputStream(FileInputStream(archive)).use { untar(it, dest) }
            name.endsWith(".gz") -> {
                val out = File(dest, archive.name.dropLast(3))
                GZIPInputStream(BufferedInputStream(FileInputStream(archive))).use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                Result(1, 0, out.length(), dest)
            }
            else -> unzip(archive, dest)
        }
    }

    private fun safeFile(dest: File, entryName: String): File {
        val clean = entryName.replace('\\', '/').trimStart('/')
        val out = File(dest, clean)
        val destPath = dest.canonicalPath
        val outPath = out.canonicalPath
        if (outPath != destPath && !outPath.startsWith("$destPath/")) {
            throw IOException("Blocked unsafe path in archive: $entryName")
        }
        return out
    }

    fun unzip(archive: File, dest: File): Result {
        var files = 0
        var dirs = 0
        var bytes = 0L
        ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zip ->
            while (true) {
                val entry: ZipEntry = zip.nextEntry ?: break
                val out = safeFile(dest, entry.name)
                if (entry.isDirectory) {
                    out.mkdirs(); dirs++
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { bytes += zip.copyTo(it) }
                    files++
                }
                zip.closeEntry()
            }
        }
        if (files == 0 && dirs == 0) throw IOException("Not a zip archive (or it is empty): ${archive.name}")
        return Result(files, dirs, bytes, dest)
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun parseOctal(buf: ByteArray, start: Int, len: Int): Long {
        var result = 0L
        for (i in start until start + len) {
            val b = buf[i].toInt()
            if (b == 0 || b == ' '.code) {
                if (result != 0L) break else continue
            }
            if (b < '0'.code || b > '7'.code) break
            result = result * 8 + (b - '0'.code)
        }
        return result
    }

    private fun cString(buf: ByteArray, start: Int, len: Int): String {
        var end = start
        while (end < start + len && buf[end].toInt() != 0) end++
        return String(buf, start, end - start, Charsets.UTF_8)
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        val tmp = ByteArray(8192)
        while (left > 0) {
            val n = input.read(tmp, 0, minOf(tmp.size.toLong(), left).toInt())
            if (n < 0) break
            left -= n
        }
    }

    fun untar(input: InputStream, dest: File): Result {
        val header = ByteArray(512)
        var files = 0
        var dirs = 0
        var bytes = 0L
        var longName: String? = null
        while (true) {
            if (!readFully(input, header)) break
            if (header.all { it.toInt() == 0 }) break
            var name = cString(header, 0, 100)
            val mode = parseOctal(header, 100, 8)
            val size = parseOctal(header, 124, 12)
            val type = header[156].toInt().toChar()
            val magic = cString(header, 257, 6)
            if (magic.startsWith("ustar")) {
                val prefix = cString(header, 345, 155)
                if (prefix.isNotEmpty()) name = "$prefix/$name"
            }
            if (longName != null) {
                name = longName
                longName = null
            }
            val padded = (size + 511) / 512 * 512
            when (type) {
                'L' -> {
                    val data = ByteArray(size.toInt())
                    readFully(input, data)
                    skipFully(input, padded - size)
                    longName = String(data, Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                '5' -> {
                    safeFile(dest, name).mkdirs(); dirs++
                    skipFully(input, padded)
                }
                '0', '\u0000', '7' -> {
                    val out = safeFile(dest, name)
                    out.parentFile?.mkdirs()
                    out.outputStream().use { os ->
                        var left = size
                        val buf = ByteArray(16384)
                        while (left > 0) {
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n < 0) break
                            os.write(buf, 0, n)
                            left -= n
                        }
                    }
                    if ((mode and 0b001_001_001L) != 0L) out.setExecutable(true, false)
                    skipFully(input, padded - size)
                    files++
                    bytes += size
                }
                else -> skipFully(input, padded) // symlinks, pax headers, devices: skipped
            }
        }
        return Result(files, dirs, bytes, dest)
    }

    fun zip(source: File, destZip: File): Int {
        destZip.parentFile?.mkdirs()
        var count = 0
        val base = if (source.isDirectory) source else source.parentFile
        ZipOutputStream(destZip.outputStream().buffered()).use { zos ->
            val all = if (source.isDirectory) source.walkTopDown().filter { it.isFile } else sequenceOf(source)
            for (f in all) {
                if (f.canonicalPath == destZip.canonicalPath) continue
                val rel = f.relativeTo(base ?: f).path.replace('\\', '/')
                zos.putNextEntry(ZipEntry(rel))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
                count++
            }
        }
        return count
    }
}
