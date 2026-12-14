package com.mobileagent.app.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.mobileagent.app.AgentApp
import com.mobileagent.app.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * Lets the agent see and operate other apps: reads the on-screen UI as a numbered element list,
 * taps, types, swipes, presses system keys and takes screenshots. Also shows a small floating
 * pill (status, Stop, Allow/Deny) while the agent works outside Mobile Agent.
 */
class PhoneControlService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val foreground = MutableStateFlow("")

    private data class Element(val node: AccessibilityNodeInfo, val bounds: Rect)

    @Volatile
    private var elements: List<Element> = emptyList()

    private val imePackages: Set<String> by lazy {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.map { it.packageName }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        rootInActiveWindow?.packageName?.toString()?.let { foreground.value = it }
        // the floating bubble moves into this service's accessibility window (always on top, no permission)
        FloatingBubble.hostChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            if (pkg in imePackages) return
            foreground.value = pkg
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        if (instance === this) instance = null
        FloatingBubble.serviceGone(this)
        scope.cancel()
    }

    fun openAgentApp() {
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        startActivity(i)
    }

    // ---------------- reading the screen ----------------

    fun foregroundPackage(): String = foreground.value

    fun readScreen(maxElements: Int = 200): String {
        val dm = resources.displayMetrics
        val found = mutableListOf<Element>()
        val out = StringBuilder()
        var keyboard = false
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val wins = try {
            windows
        } catch (e: Exception) {
            emptyList<AccessibilityWindowInfo>()
        }
        for (w in wins.sortedByDescending { it.layer }) {
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> keyboard = true
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> Unit
                AccessibilityWindowInfo.TYPE_APPLICATION -> w.root?.let { roots.add(it) }
                AccessibilityWindowInfo.TYPE_SYSTEM -> if (w.isActive || w.isFocused) w.root?.let { roots.add(it) }
                else -> Unit
            }
        }
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        if (roots.isEmpty()) return "Screen is not readable right now (locked, or a secure screen). Try screen_screenshot or wait."

        val pkg = roots.first().packageName?.toString() ?: foreground.value
        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }
        out.append("App: ").append(label).append(" (").append(pkg).append(")")
        out.append(" · screen ").append(dm.widthPixels).append("x").append(dm.heightPixels)
        if (keyboard) out.append(" · keyboard open")
        out.append('\n')
        if (pkg == packageName) out.append("Note: this is Mobile Agent itself. Use launch_app to open the app you want to control.\n")

        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (found.size >= maxElements) return
            if (!n.isVisibleToUser) return
            val text = n.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= 26) n.hintText?.toString()?.trim().orEmpty() else ""
            val actionable = n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable
            if (actionable || text.isNotEmpty() || desc.isNotEmpty()) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    found.add(Element(n, r))
                    val kind = n.className?.toString()?.substringAfterLast('.') ?: "View"
                    out.append("  ".repeat(minOf(depth, 6)))
                    out.append('[').append(found.size).append("] ").append(kind)
                    if (text.isNotEmpty() && !(Build.VERSION.SDK_INT >= 26 && n.isShowingHintText)) {
                        out.append(" \"").append(text.take(90)).append('"')
                    }
                    if (desc.isNotEmpty() && desc != text) out.append(" (").append(desc.take(70)).append(')')
                    if (hint.isNotEmpty()) out.append(" hint=\"").append(hint.take(40)).append('"')
                    out.append(" @").append(r.centerX()).append(',').append(r.centerY())
                    val flags = mutableListOf<String>()
                    if (n.isClickable) flags.add("tap")
                    if (n.isLongClickable) flags.add("long")
                    if (n.isEditable) flags.add("edit")
                    if (n.isScrollable) flags.add("scroll")
                    if (n.isCheckable) flags.add(if (n.isChecked) "checked" else "unchecked")
                    if (n.isSelected) flags.add("selected")
                    if (n.isFocused) flags.add("focused")
                    if (!n.isEnabled) flags.add("disabled")
                    if (flags.isNotEmpty()) out.append(' ').append(flags.joinToString(","))
                    out.append('\n')
                }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c, depth + 1)
            }
        }
        for (root in roots) walk(root, 0)
        elements = found
        if (found.isEmpty()) out.append("(no readable elements; the app may draw its own UI, try screen_screenshot)\n")
        if (found.size >= maxElements) out.append("[list cut at $maxElements elements; scroll or tap to narrow down]\n")
        return out.toString()
    }

    private fun element(index: Int): Element? = elements.getOrNull(index - 1)

    /** Text a person would read on a node: its text, description, hint and a few levels of child text. */
    private fun labelOf(n: AccessibilityNodeInfo): String {
        val parts = mutableListOf<String>()
        fun add(node: AccessibilityNodeInfo, depth: Int) {
            if (parts.size >= 8) return
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(80)) }
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(80)) }
            if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(80)) }
            node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }?.let { parts.add(it.replace('_', ' ')) }
            if (depth < 3) for (i in 0 until node.childCount) node.getChild(i)?.let { add(it, depth + 1) }
        }
        add(n, 0)
        return parts.distinct().joinToString(" | ")
    }

    /** Label of the element a tap would hit (by number from the last screen_read). */
    fun labelForElement(index: Int): String? = try {
        element(index)?.let { e ->
            // a tap goes to the nearest clickable ancestor; include its label too
            var n: AccessibilityNodeInfo? = e.node
            var hops = 0
            while (n != null && hops < 6 && !n.isClickable) { n = n.parent; hops++ }
            listOfNotNull(labelOf(e.node), n?.takeIf { it != e.node }?.let { labelOf(it) }).joinToString(" | ")
        }
    } catch (e: Exception) {
        null
    }

    /** Label of the smallest element on the last screen_read that contains the point. */
    fun labelAt(x: Int, y: Int): String? = try {
        elements.filter { it.bounds.contains(x, y) }
            .minByOrNull { it.bounds.width().toLong() * it.bounds.height() }
            ?.let { labelOf(it.node) }
    } catch (e: Exception) {
        null
    }

    /** Label of the field screen_type would type into: the given element or the focused editable field. */
    fun labelForField(index: Int?): String? = try {
        val e = if (index != null) element(index) else elements.firstOrNull { it.node.isFocused && it.node.isEditable }
        e?.let { labelOf(it.node) }
    } catch (e: Exception) {
        null
    }

    // ---------------- actions ----------------

    suspend fun tapElement(index: Int, long: Boolean): String {
        val e = element(index) ?: return "Error: element [$index] is not on the last screen_read. Read the screen again."
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var n: AccessibilityNodeInfo? = e.node
        var hops = 0
        while (n != null && hops < 6 && !(if (long) n.isLongClickable else n.isClickable)) {
            n = n.parent
            hops++
        }
        val target = n
        val viaAction = target != null && withContext(Dispatchers.Main) { target.performAction(action) }
        if (viaAction) return "Tapped [$index]" + if (long) " (long press)" else ""
        val ok = tapPoint(e.bounds.centerX(), e.bounds.centerY(), long)
        return if (ok) "Tapped [$index] at ${e.bounds.centerX()},${e.bounds.centerY()}" else "Error: tap on [$index] was cancelled"
    }

    suspend fun tapPoint(x: Int, y: Int, long: Boolean): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return gesture(path, if (long) 700L else 60L)
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return gesture(path, durationMs.coerceIn(80, 3000))
    }

    suspend fun scroll(index: Int?, direction: String): String {
        val dir = direction.lowercase()
        if (index != null) {
            val e = element(index) ?: return "Error: element [$index] is not on the last screen_read"
            var n: AccessibilityNodeInfo? = e.node
            var hops = 0
            while (n != null && hops < 8 && !n.isScrollable) {
                n = n.parent
                hops++
            }
            val target = n
            if (target != null) {
                val act = if (dir == "up" || dir == "left") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                if (withContext(Dispatchers.Main) { target.performAction(act) }) return "Scrolled $dir"
            }
        }
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val ok = when (dir) {
            "down" -> swipe(w / 2, h * 3 / 4, w / 2, h / 4, 350)
            "up" -> swipe(w / 2, h / 4, w / 2, h * 3 / 4, 350)
            "right" -> swipe(w * 4 / 5, h / 2, w / 5, h / 2, 300)
            "left" -> swipe(w / 5, h / 2, w * 4 / 5, h / 2, 300)
            else -> return "Error: direction must be up, down, left or right"
        }
        return if (ok) "Scrolled $dir" else "Error: scroll gesture was cancelled"
    }

    suspend fun typeText(index: Int?, text: String, append: Boolean, submit: Boolean): String = withContext(Dispatchers.Main) {
        val node: AccessibilityNodeInfo? = if (index != null) {
            element(index)?.node
        } else {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        if (node == null) {
            return@withContext if (index != null) "Error: element [$index] is not on the last screen_read"
            else "Error: no text field is focused. Tap a field first or pass its element number."
        }
        if (!node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        val current = if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val value = if (append) current + text else text
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) return@withContext "Error: that element does not accept text. Pick an 'edit' element."
        var result = "Typed ${text.length} chars"
        if (submit) {
            result += if (Build.VERSION.SDK_INT >= 30 &&
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            ) " and pressed Enter" else " (Enter not supported here; tap the send/search button instead)"
        }
        result
    }

    fun pressKey(key: String): String {
        val action = when (key.lowercase().trim()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent_apps", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock", "lock_screen" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return "Error: lock needs Android 9+"
            else -> return "Error: unknown key '$key'. Use back, home, recents, notifications, quick_settings, lock_screen."
        }
        return if (performGlobalAction(action)) "Pressed $key" else "Error: could not press $key"
    }

    private suspend fun gesture(path: Path, durationMs: Long): Boolean = withContext(Dispatchers.Main) {
        FloatingBubble.setPassThrough(true)
        try {
            suspendCancellableCoroutine { cont ->
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build()
                val sent = dispatchGesture(g, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }, null)
                if (!sent && cont.isActive) cont.resume(false)
            }
        } finally {
            FloatingBubble.setPassThrough(false)
        }
    }

    /** Saves a JPEG screenshot (longest side ≤ 1280px). Returns null on success or an error message. */
    suspend fun screenshot(dest: File): String? {
        if (Build.VERSION.SDK_INT < 30) return "Screenshots need Android 11 or newer."
        withContext(Dispatchers.Main) { FloatingBubble.setHidden(true) }
        delay(150)
        try {
            return suspendCancellableCoroutine { cont ->
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            screenshot.hardwareBuffer.close()
                            if (soft == null) {
                                if (cont.isActive) cont.resume("Could not read the screenshot")
                                return
                            }
                            val longest = maxOf(soft.width, soft.height)
                            val scaled = if (longest > 1280) {
                                val f = 1280f / longest
                                Bitmap.createScaledBitmap(soft, (soft.width * f).toInt(), (soft.height * f).toInt(), true)
                            } else soft
                            dest.parentFile?.mkdirs()
                            dest.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                            if (cont.isActive) cont.resume(null)
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resume("Screenshot failed: ${e.message}")
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume("Screenshot failed (code $errorCode). Some apps block screenshots.")
                    }
                })
            }
        } finally {
            withContext(Dispatchers.Main) { FloatingBubble.setHidden(false) }
        }
    }

    companion object {
        @Volatile
        var instance: PhoneControlService? = null
            private set

        val isRunning: Boolean get() = instance != null
    }
}
