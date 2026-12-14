package com.mobileagent.app.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException

/** The agent's working folder plus path helpers used by every file tool. */
object Workspace {

    fun hasAllFilesAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun sharedRoot(): File = File(Environment.getExternalStorageDirectory(), "MobileAgent")

    fun root(ctx: Context): File {
        val dir = if (hasAllFilesAccess(ctx)) {
            sharedRoot()
        } else {
            File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "workspace")
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun resolve(ctx: Context, path: String?): File {
        val p = (path ?: "").trim().removeSurrounding("\"").ifEmpty { "." }
        val root = root(ctx)
        val f = when {
            p == "~" || p == "." -> root
            p.startsWith("~/") -> File(root, p.substring(2))
            p.startsWith("/sdcard/") -> File(Environment.getExternalStorageDirectory(), p.removePrefix("/sdcard/"))
            p == "/sdcard" -> Environment.getExternalStorageDirectory()
            p.startsWith("/") -> File(p)
            else -> File(root, p)
        }
        return try {
            f.canonicalFile
        } catch (e: IOException) {
            f.absoluteFile
        }
    }

    fun isInside(ctx: Context, file: File): Boolean {
        val rootPath = try { root(ctx).canonicalPath } catch (e: IOException) { root(ctx).absolutePath }
        val filePath = try { file.canonicalPath } catch (e: IOException) { file.absolutePath }
        return filePath == rootPath || filePath.startsWith("$rootPath/")
    }

    /** Short path for messages: relative inside the workspace, absolute outside. */
    fun display(ctx: Context, file: File): String {
        val rootPath = root(ctx).absolutePath
        val path = file.absolutePath
        return when {
            path == rootPath -> "."
            path.startsWith("$rootPath/") -> path.removePrefix("$rootPath/")
            else -> path
        }
    }

    fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 2
        while (f.exists()) {
            f = File(dir, "$base ($i)$ext")
            i++
        }
        return f
    }

    fun displayName(ctx: Context, uri: Uri): String {
        var name: String? = null
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
        } catch (e: Exception) {
            name = null
        }
        return (name ?: uri.lastPathSegment ?: "file").substringAfterLast('/').ifBlank { "file" }
    }

    /** Copies a shared/picked file into workspace/inbox and returns its workspace path. */
    fun copyToInbox(ctx: Context, uri: Uri): String {
        val inbox = File(root(ctx), "inbox").apply { mkdirs() }
        val dest = uniqueFile(inbox, displayName(ctx, uri))
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { input.copyTo(it) }
        } ?: throw IOException("Could not open the selected file")
        return display(ctx, dest)
    }

    fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }
}
