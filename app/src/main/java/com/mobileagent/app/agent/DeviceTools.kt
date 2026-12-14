package com.mobileagent.app.agent

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import com.mobileagent.app.R
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.termux.TermuxBridge
import com.mobileagent.app.util.ShellRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DeviceTools {

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            "run_shell",
            "Run a command with the phone's built-in /system/bin/sh (toybox: ls, cp, mv, cat, grep, sed, find, ps, getprop, pm, am, settings, ...). Runs inside the app sandbox: no package manager and downloaded binaries cannot be executed. For python, git, compilers, Java or APK builds use termux_run.",
            listOf(
                Param("command", "string", "Shell command line"),
                Param("workdir", "string", "Working folder (default workspace)", false),
                Param("timeout_sec", "integer", "Kill after this many seconds (default 120, max 1800)", false),
            ),
            Risk.RISKY,
        ) { runShell(it) },
        ToolSpec(
            "termux_run",
            "Run a bash command inside Termux, a full Linux environment on the phone (pkg install python git clang openjdk-17 aapt aapt2 apksigner d8 nodejs ...). Termux can read/write shared storage (/storage/emulated/0). Long jobs: run in background with output to a log file (cmd > log.txt 2>&1 &) and poll the log.",
            listOf(
                Param("command", "string", "bash command line (runs with a login shell, so PATH includes Termux packages)"),
                Param("workdir", "string", "Working folder (default: the workspace if shared, else Termux home)", false),
                Param("timeout_sec", "integer", "Seconds to wait for the result (default 600, max 3600)", false),
            ),
            Risk.RISKY,
        ) { termuxRun(it) },
        ToolSpec("termux_status", "Check whether the Termux sandbox is installed and usable.", emptyList(), Risk.READ) {
            "Termux: ${TermuxBridge.status(app)}\nWorkspace shared with Termux: ${Workspace.hasAllFilesAccess(app)} (${root.absolutePath})\n" +
                "Android build tools: run `apkbuild doctor` with termux_run (one OK/MISSING line per tool; `apkbuild doctor --fix` installs missing ones)."
        },
        ToolSpec("device_info", "Phone model, Android version, CPU ABIs, battery, memory, storage, network and IP address.", emptyList(), Risk.READ) { deviceInfo() },
        ToolSpec(
            "list_apps",
            "List installed apps that have a launcher icon (label and package name).",
            listOf(Param("filter", "string", "Only apps whose name or package contains this text", false)),
            Risk.READ,
        ) { listApps(it) },
        ToolSpec(
            "launch_app",
            "Open an installed app by package name or by its visible name. Returns what is on screen once it opens (when phone control is on); then use screen_tap / screen_type / screen_swipe to use it.",
            listOf(Param("app", "string", "Package name (com.example.app) or app name")),
            Risk.WRITE,
        ) { launchApp(it) },
        ToolSpec(
            "open_file",
            "Open a file with the matching app on the phone (images, PDFs, videos, documents, HTML...).",
            listOf(Param("path", "string", "File path")),
            Risk.WRITE,
        ) { openFile(it) },
        ToolSpec(
            "share_file",
            "Show the Android share sheet for a file so the user can send it to another app.",
            listOf(Param("path", "string", "File path")),
            Risk.WRITE,
        ) { shareFile(it) },
        ToolSpec(
            "open_url",
            "Open a web page or deep link in the browser or matching app.",
            listOf(Param("url", "string", "URL")),
            Risk.WRITE,
        ) { openUrl(it) },
        ToolSpec(
            "install_apk",
            "Start installing an APK file. Android shows the system install screen; the user taps Install.",
            listOf(Param("path", "string", "Path to the .apk")),
            Risk.RISKY,
        ) { installApk(it) },
        ToolSpec("clipboard_get", "Read the clipboard text.", emptyList(), Risk.READ) { clipboardGet() },
        ToolSpec(
            "clipboard_set",
            "Copy text to the clipboard.",
            listOf(Param("text", "string", "Text to copy")),
            Risk.WRITE,
        ) { clipboardSet(it) },
        ToolSpec(
            "notify",
            "Show a phone notification (useful when a long task finishes).",
            listOf(Param("title", "string", "Title"), Param("text", "string", "Message")),
            Risk.WRITE,
        ) { notify(it) },
    )

    private suspend fun ToolContext.runShell(a: Args): String {
        val cmd = a.str("command")
        val dir = if (a.has("workdir")) file(a.str("workdir")) else root
        val timeout = a.int("timeout_sec", 120).coerceIn(1, 1800).toLong()
        progress("$ ${cmd.take(80)}")
        val env = mapOf(
            "HOME" to root.absolutePath,
            "TMPDIR" to app.cacheDir.absolutePath,
            "WORKSPACE" to root.absolutePath,
        )
        return ShellRunner.run(cmd, dir, timeout, env).format()
    }

    private suspend fun ToolContext.termuxRun(a: Args): String {
        val cmd = a.str("command")
        val timeout = a.int("timeout_sec", 600).coerceIn(5, 3600).toLong()
        val defaultDir = if (Workspace.hasAllFilesAccess(app)) root.absolutePath else TermuxBridge.HOME
        val dir = if (a.has("workdir")) file(a.str("workdir")).absolutePath else defaultDir
        progress("termux$ ${cmd.take(80)}")
        return TermuxBridge.run(app, cmd, dir, timeout).format()
    }

    private fun ToolContext.deviceInfo(): String {
        val bm = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val stat = StatFs(Environment.getExternalStorageDirectory().absolutePath)
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "other"
        }
        return buildString {
            append("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n")
            append("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
            append("abis: ${Build.SUPPORTED_ABIS.joinToString()}\n")
            append("battery: $battery%\n")
            append("memory: ${Workspace.humanSize(mem.availMem)} free of ${Workspace.humanSize(mem.totalMem)}\n")
            append("storage: ${Workspace.humanSize(stat.availableBytes)} free of ${Workspace.humanSize(stat.totalBytes)}\n")
            append("network: $net, IP ${localIp() ?: "unknown"}\n")
            append("time: ${SimpleDateFormat("yyyy-MM-dd HH:mm zzz", Locale.US).format(Date())}\n")
            append("workspace: ${root.absolutePath}\n")
            append("all-files access: ${Workspace.hasAllFilesAccess(app)}\n")
            append("termux: ${TermuxBridge.status(app)}")
        }
    }

    fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    } catch (e: Exception) {
        null
    }

    private data class AppEntry(val label: String, val pkg: String)

    private fun launchable(ctx: Context): List<AppEntry> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val list = pm.queryIntentActivities(intent, 0)
        return list.map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
    }

    private fun ToolContext.listApps(a: Args): String {
        val f = a.strOr("filter", "").trim().lowercase()
        val apps = launchable(app).filter { f.isEmpty() || it.label.lowercase().contains(f) || it.pkg.lowercase().contains(f) }
        if (apps.isEmpty()) return "No matching apps."
        return apps.joinToString("\n") { "${it.label} — ${it.pkg}" }
    }

    private suspend fun ToolContext.launchApp(a: Args): String {
        val q = a.str("app").trim()
        val pm = app.packageManager
        val pkg = if (q.contains('.') && pm.getLaunchIntentForPackage(q) != null) q
        else launchable(app).firstOrNull { it.label.equals(q, true) }?.pkg
            ?: launchable(app).firstOrNull { it.label.lowercase().contains(q.lowercase()) }?.pkg
            ?: return "Error: no installed app matches '$q'. Use list_apps."
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return "Error: $pkg has no launcher activity"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        withContext(Dispatchers.Main) { app.startActivity(intent) }
        val phone = com.mobileagent.app.device.PhoneControlService.instance
            ?: return "Launched $pkg. Phone control is off, so you cannot see or tap inside it; ask the user to turn it on in Settings > Phone control."
        kotlinx.coroutines.delay(1800)
        return "Launched $pkg\n\n" + phone.readScreen()
    }

    private fun uriFor(ctx: Context, f: File): Uri =
        FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)

    private fun mimeOf(f: File): String {
        val ext = f.extension.lowercase()
        if (ext == "apk") return "application/vnd.android.package-archive"
        if (ext == "md" || ext == "kt" || ext == "java" || ext == "sh" || ext == "py" || ext == "log") return "text/plain"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    private suspend fun ToolContext.openFile(a: Args): String {
        val f = file(a.str("path"))
        if (!f.isFile) return "Error: not found: ${f.path}"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uriFor(app, f), mimeOf(f))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            withContext(Dispatchers.Main) { app.startActivity(Intent.createChooser(intent, f.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            "Opened ${show(f)} (${mimeOf(f)})"
        } catch (e: Exception) {
            "Error: no app can open ${f.name}: ${e.message}"
        }
    }

    private suspend fun ToolContext.shareFile(a: Args): String {
        val f = file(a.str("path"))
        if (!f.isFile) return "Error: not found: ${f.path}"
        val send = Intent(Intent.ACTION_SEND)
            .setType(mimeOf(f))
            .putExtra(Intent.EXTRA_STREAM, uriFor(app, f))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        withContext(Dispatchers.Main) {
            app.startActivity(Intent.createChooser(send, "Share ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return "Share sheet opened for ${show(f)}"
    }

    private suspend fun ToolContext.openUrl(a: Args): String {
        val url = a.str("url").trim()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            withContext(Dispatchers.Main) { app.startActivity(intent) }
            "Opened $url"
        } catch (e: Exception) {
            "Error: nothing can open $url"
        }
    }

    private suspend fun ToolContext.installApk(a: Args): String {
        val f = file(a.str("path"))
        if (!f.isFile) return "Error: not found: ${f.path}"
        if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            withContext(Dispatchers.Main) { app.startActivity(settings) }
            return "Mobile Agent is not yet allowed to install apps. I opened the setting: the user must enable 'Allow from this source', then call install_apk again."
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uriFor(app, f), "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        withContext(Dispatchers.Main) { app.startActivity(intent) }
        return "Install screen opened for ${show(f)} (${Workspace.humanSize(f.length())}). The user must tap Install."
    }

    private suspend fun ToolContext.clipboardGet(): String = withContext(Dispatchers.Main) {
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        if (clip == null || clip.itemCount == 0) "(clipboard is empty or not readable)"
        else clip.getItemAt(0).coerceToText(app).toString()
    }

    private suspend fun ToolContext.clipboardSet(a: Args): String = withContext(Dispatchers.Main) {
        val text = a.str("text")
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Mobile Agent", text))
        "Copied ${text.length} chars to the clipboard"
    }

    private fun ToolContext.notify(a: Args): String {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("agent_messages", "Agent messages", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)
        val pi = launch?.let {
            android.app.PendingIntent.getActivity(app, 7, it, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val n = NotificationCompat.Builder(app, "agent_messages")
            .setSmallIcon(R.drawable.ic_stat_agent)
            .setContentTitle(a.str("title"))
            .setContentText(a.strOr("text", ""))
            .setStyle(NotificationCompat.BigTextStyle().bigText(a.strOr("text", "")))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        val allowed = NotificationManagerCompat.from(app).areNotificationsEnabled()
        if (!allowed) return "Notifications are disabled for Mobile Agent."
        try {
            nm.notify((System.currentTimeMillis() % 100000).toInt(), n)
        } catch (e: SecurityException) {
            return "Error: notification permission not granted"
        }
        return "Notification shown"
    }

    @Suppress("unused")
    private fun hasPermission(ctx: Context, perm: String) =
        ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
}
