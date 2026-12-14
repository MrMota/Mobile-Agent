package com.mobileagent.app.device

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import com.mobileagent.app.AgentApp
import com.mobileagent.app.MainActivity
import com.mobileagent.app.agent.PendingApproval
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The floating status bubble shown on top of other apps whenever the agent is working and
 * Mobile Agent is not on screen. Drawn by PhoneControlService when it runs (no permission needed),
 * otherwise as an app overlay when "Display over other apps" is allowed.
 */
object FloatingBubble {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var startedActivities = 0
    /** True while one of Mobile Agent's own screens is visible. */
    val appVisible = MutableStateFlow(true)
    /** Bumped when the accessibility service connects or disconnects, so the host is re-picked. */
    private val hostVersion = MutableStateFlow(0)

    private var overlay: AgentOverlay? = null
    private var overlayHost: Any? = null
    private var doneJob: Job? = null

    fun start(app: AgentApp) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivities++
                appVisible.value = true
            }
            override fun onActivityStopped(activity: Activity) {
                startedActivities = maxOf(0, startedActivities - 1)
                // a configuration change stops and restarts the activity: not a real leave
                if (startedActivities == 0 && !activity.isChangingConfigurations) appVisible.value = false
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        val controller = app.controller
        var wasRunning = false
        scope.launch {
            combine(controller.running, controller.status, controller.approval, appVisible, hostVersion) { running, status, approval, visible, _ ->
                Snapshot(running, status, approval, visible)
            }.collect { s ->
                if (wasRunning && !s.running && !s.visible) {
                    doneJob?.cancel()
                    show(OverlayState.Done)
                    doneJob = scope.launch {
                        delay(12_000)
                        show(OverlayState.Hidden)
                    }
                }
                wasRunning = s.running
                when {
                    s.visible -> {
                        doneJob?.cancel()
                        show(OverlayState.Hidden)
                    }
                    s.approval != null -> show(OverlayState.Approval(s.approval.toolName, s.approval.details))
                    s.running -> {
                        doneJob?.cancel()
                        show(OverlayState.Working(s.status.ifBlank { "Working" }))
                    }
                }
            }
        }
    }

    private data class Snapshot(val running: Boolean, val status: String, val approval: PendingApproval?, val visible: Boolean)

    /** Called by PhoneControlService when it connects or disconnects. */
    fun hostChanged() {
        hostVersion.value++
    }

    /** Can draw from the app itself (without the accessibility service)? */
    fun canDrawOverApps(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    /** Opens the system screen where the user allows "Display over other apps". */
    fun requestPermission(ctx: Context) {
        val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(i)
        } catch (e: Exception) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openApp(ctx: Context) {
        val i = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        ctx.startActivity(i)
    }

    /** The accessibility service when it runs, else the app (if allowed to draw over other apps). */
    private fun host(): Pair<Context, Int>? {
        PhoneControlService.instance?.let { return it to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY }
        val app = AgentApp.instance
        if (Build.VERSION.SDK_INT >= 26 && canDrawOverApps(app)) return app to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        return null
    }

    private fun show(state: OverlayState) {
        if (state == OverlayState.Hidden) {
            overlay?.render(state)
            return
        }
        val h = host()
        if (h == null) {
            overlay?.remove()
            overlay = null
            overlayHost = null
            return
        }
        if (overlayHost !== h.first) {
            overlay?.remove()
            overlay = AgentOverlay(h.first, h.second)
            overlayHost = h.first
        }
        overlay?.render(state)
    }

    /** Lets the agent's own gestures pass through the bubble. */
    fun setPassThrough(on: Boolean) {
        overlay?.setPassThrough(on)
    }

    /** Hides the bubble while a screenshot is taken. */
    fun setHidden(hidden: Boolean) {
        overlay?.setHidden(hidden)
    }

    /** The service is going away: drop a bubble that lives in its window. */
    fun serviceGone(service: Context) {
        if (overlayHost === service) {
            overlay?.remove()
            overlay = null
            overlayHost = null
        }
        hostChanged()
    }
}
