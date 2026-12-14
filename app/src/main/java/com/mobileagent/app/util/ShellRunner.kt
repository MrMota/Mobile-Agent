package com.mobileagent.app.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.util.concurrent.TimeUnit

data class ShellResult(val exitCode: Int, val output: String, val timedOut: Boolean, val truncated: Boolean) {
    fun format(): String = buildString {
        if (timedOut) append("[timed out, process killed]\n")
        append("exit code: $exitCode\n")
        append(output.ifBlank { "(no output)" })
        if (truncated) append("\n[output truncated]")
    }
}

/** Runs commands with the phone's built-in /system/bin/sh (toybox) inside the app sandbox. */
object ShellRunner {
    private const val MAX_OUTPUT = 60_000

    suspend fun run(command: String, workDir: File, timeoutSec: Long, env: Map<String, String> = emptyMap()): ShellResult {
        val pb = ProcessBuilder("/system/bin/sh", "-c", command)
            .redirectErrorStream(true)
        if (workDir.isDirectory) pb.directory(workDir)
        pb.environment().putAll(env)
        val proc = pb.start()
        val out = StringBuilder()
        var truncated = false
        val reader = Thread {
            try {
                proc.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        synchronized(out) {
                            if (out.length < MAX_OUTPUT) {
                                out.append(buf, 0, minOf(n, MAX_OUTPUT - out.length))
                            } else {
                                truncated = true
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                // stream closed when the process is killed
            }
        }
        reader.start()
        var timedOut = false
        try {
            val finished = runInterruptible(Dispatchers.IO) {
                proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            }
            if (!finished) {
                timedOut = true
                proc.destroyForcibly()
            }
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
        reader.join(3000)
        val code = try { proc.exitValue() } catch (e: IllegalThreadStateException) { -1 }
        val text = synchronized(out) { out.toString() }
        return ShellResult(code, text, timedOut, truncated)
    }
}
