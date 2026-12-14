package com.mobileagent.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.mobileagent.app.data.Workspace
import com.mobileagent.app.ui.AppRoot
import com.mobileagent.app.ui.MobileAgentTheme
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MobileAgentTheme {
                AppRoot()
            }
        }
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val app = AgentApp.instance
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (uri != null) {
            thread {
                val msg = try {
                    "[attached file: ${Workspace.copyToInbox(this, uri)}] "
                } catch (e: Exception) {
                    "[could not attach shared file: ${e.message}] "
                }
                runOnUiThread { app.controller.setDraft(msg + (text ?: "")) }
            }
        } else if (!text.isNullOrBlank()) {
            app.controller.setDraft(text)
        }
        setIntent(Intent(this, MainActivity::class.java))
    }
}
