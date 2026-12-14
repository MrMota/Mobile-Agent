package com.mobileagent.app.termux

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.mobileagent.app.util.ShellResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs commands inside Termux (a full Linux userland: pkg, python, git, clang, openjdk, aapt2, d8, apksigner)
 * through Termux's RUN_COMMAND service, and receives stdout/stderr/exit code back via a PendingIntent.
 */
object TermuxBridge {
    const val PACKAGE = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    const val PREFIX = "/data/data/com.termux/files/usr"
    const val HOME = "/data/data/com.termux/files/home"
    const val EXTRA_ID = "mobileagent_exec_id"

    /** Paste once into Termux: shared storage access + allow other apps to run commands. */
    const val FIRST_TIME_COMMAND =
        "termux-setup-storage; mkdir -p ~/.termux && touch ~/.termux/termux.properties && " +
            "sed -i '/^allow-external-apps/d' ~/.termux/termux.properties && " +
            "echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings && echo READY"

    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Bundle>>()
    private val nextId = AtomicInteger((System.currentTimeMillis() % 100000).toInt())

    fun isInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun hasPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun status(ctx: Context): String = when {
        !isInstalled(ctx) -> "not installed (install Termux from F-Droid or GitHub, not the Play Store)"
        !hasPermission(ctx) -> "installed, but the 'Run commands in Termux' permission is not granted (Settings > Termux sandbox)"
        else -> "ready (if commands never return, run the first-time setup command inside Termux)"
    }

    internal fun complete(id: Int, bundle: Bundle) {
        pending.remove(id)?.complete(bundle)
    }

    suspend fun run(ctx: Context, command: String, workDir: String?, timeoutSec: Long): ShellResult {
        if (!isInstalled(ctx)) throw IllegalStateException("Termux is not installed. Install it from F-Droid or GitHub (com.termux).")
        if (!hasPermission(ctx)) throw IllegalStateException("Permission 'Run commands in Termux' is not granted. Open Mobile Agent Settings > Termux sandbox > Grant permission.")
        val id = nextId.incrementAndGet()
        val deferred = CompletableDeferred<Bundle>()
        pending[id] = deferred

        val resultIntent = Intent(ctx, TermuxResultReceiver::class.java).putExtra(EXTRA_ID, id)
        val flags = PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(ctx, id, resultIntent, flags)

        val intent = Intent().apply {
            setClassName(PACKAGE, "com.termux.app.RunCommandService")
            action = "com.termux.RUN_COMMAND"
            putExtra("com.termux.RUN_COMMAND_PATH", "$PREFIX/bin/bash")
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", command))
            putExtra("com.termux.RUN_COMMAND_WORKDIR", workDir ?: HOME)
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "Mobile Agent")
            putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pi)
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent) else ctx.startService(intent)
        } catch (e: Exception) {
            pending.remove(id)
            throw IllegalStateException("Could not start Termux: ${e.message}. Open Termux once, then try again.")
        }

        val bundle = withTimeoutOrNull(timeoutSec * 1000) { deferred.await() }
        if (bundle == null) {
            pending.remove(id)
            return ShellResult(
                -1,
                "No result from Termux within ${timeoutSec}s. The command may still be running in Termux. " +
                    "If no Termux command has ever returned, open Termux and run the first-time setup command " +
                    "(allow-external-apps=true). For long jobs run them in the background with output to a log file, then poll the log.",
                timedOut = true,
                truncated = false,
            )
        }
        val stdout = bundle.getString("stdout") ?: ""
        val stderr = bundle.getString("stderr") ?: ""
        val exit = bundle.getInt("exitCode", -1)
        val err = bundle.getInt("err", -1)
        val errmsg = bundle.getString("errmsg") ?: ""
        val text = buildString {
            append(stdout.trimEnd())
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("[stderr]\n").append(stderr.trimEnd())
            }
            if (err > 0 && errmsg.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("[termux error ").append(err).append("] ").append(errmsg.trim())
            }
        }
        val originalLen = bundle.getString("stdout_original_length")?.toIntOrNull() ?: 0
        return ShellResult(exit, text, timedOut = false, truncated = originalLen > stdout.length)
    }
}

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(TermuxBridge.EXTRA_ID, -1)
        val bundle = intent.getBundleExtra("result") ?: Bundle()
        TermuxBridge.complete(id, bundle)
    }
}
