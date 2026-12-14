package com.mobileagent.app.ollama

import android.content.Context
import com.mobileagent.app.data.AppSettings
import com.mobileagent.app.data.Backend
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.termux.TermuxBridge
import com.mobileagent.app.util.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** One-tap offline model: the app downloads a Qwen GGUF, Termux runs llama.cpp's server. */
object LocalLlama {
    data class Model(val key: String, val label: String, val url: String, val sizeMb: Int, val ctx: Int = 16384)

    val models = listOf(
        Model("qwen3-0.6b", "Qwen3 0.6B · 0.4 GB", "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf", 397),
        Model("qwen3-1.7b", "Qwen3 1.7B · 1.1 GB", "https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf", 1110),
        Model("qwen3-4b", "Qwen3 4B · 2.5 GB", "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/main/Qwen3-4B-Instruct-2507-Q4_K_M.gguf", 2500, 12288),
    )

    fun file(ctx: Context, m: Model): File = File(Workspace.root(ctx), "models/" + m.url.substringAfterLast('/'))

    /** Runs the whole setup. [log] receives the current status text. Returns true when the server is ready. */
    suspend fun install(ctx: Context, settings: AppSettings, key: String, log: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val m = models.firstOrNull { it.key == key } ?: return@withContext false.also { log("Unknown model $key") }
        if (!Workspace.hasAllFilesAccess(ctx)) {
            log("Mobile Agent needs All files access (Settings > Storage and installs) so Termux can read the model file.")
            return@withContext false
        }
        val f = file(ctx, m)
        val minBytes = m.sizeMb * 1_000_000L * 9 / 10
        if (!f.isFile || f.length() < minBytes) {
            log("Downloading ${m.label}…")
            try {
                Net.download(m.url, f) { done, total ->
                    val pct = if (total > 0) "${done * 100 / total}%  " else ""
                    log("Downloading ${m.label}\n$pct${Workspace.humanSize(done)}${if (total > 0) " of " + Workspace.humanSize(total) else ""}")
                }
            } catch (e: Exception) {
                log("Download failed: ${e.message}\nCheck the internet connection and try again.")
                return@withContext false
            }
            if (f.length() < minBytes) {
                log("Download incomplete (${Workspace.humanSize(f.length())}). Try again.")
                return@withContext false
            }
        }
        log("Model saved: ${Workspace.display(ctx, f)} (${Workspace.humanSize(f.length())})\n\nSetting up llama.cpp in Termux. The first time this installs packages and can take several minutes…")
        val script = File(Workspace.root(ctx), "sandbox/setup-llamacpp.sh").absolutePath
        val out = try {
            TermuxBridge.run(ctx, "bash '$script' ${m.key} '${f.absolutePath}' ${m.ctx} 2>&1 | tail -n 25", null, 3600).format()
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
        if (!out.contains("LLAMA STARTED")) {
            log(out)
            return@withContext false
        }
        settings.localLlamaStart = AppSettings.LOCAL_LLAMA_START
        settings.openaiUrl = AppSettings.LOCAL_LLAMA_URL
        settings.model = m.key
        settings.backend = Backend.OPENAI
        settings.contextSize = m.ctx
        settings.serverContext = m.ctx
        settings.compactTools = true
        val client = OpenAIClient(AppSettings.LOCAL_LLAMA_URL, "")
        for (i in 1..120) {
            if (client.health()) {
                log("Ready. ${m.label} is running on this phone at ${AppSettings.LOCAL_LLAMA_URL}\nMobile Agent now uses it. It works offline.")
                return@withContext true
            }
            log("Loading ${m.label} into memory… ${i * 2}s")
            delay(2000)
        }
        log("The server started but the model did not finish loading in 4 minutes. In Termux, check ~/.mobileagent/llama.log. A smaller model may fit this phone better.")
        false
    }
}
