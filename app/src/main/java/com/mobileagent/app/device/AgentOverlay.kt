package com.mobileagent.app.device

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.mobileagent.app.AgentApp
import com.mobileagent.app.R
import com.mobileagent.app.agent.Decision
import com.mobileagent.app.ui.AgentColors
import androidx.compose.ui.graphics.toArgb

sealed class OverlayState {
    data object Hidden : OverlayState()
    data class Working(val status: String) : OverlayState()
    data class Approval(val tool: String, val details: String) : OverlayState()
    data object Done : OverlayState()
}

/**
 * Small floating pill drawn over other apps while the agent works there. Plain Views, no Compose.
 * [windowType] is TYPE_ACCESSIBILITY_OVERLAY (from PhoneControlService, no permission needed) or
 * TYPE_APPLICATION_OVERLAY (from the app, needs "Display over other apps"). Drag it to move it.
 */
class AgentOverlay(private val service: Context, private val windowType: Int) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private lateinit var title: TextView
    private lateinit var detail: TextView
    private lateinit var secondary: TextView
    private lateinit var primary: TextView
    private var state: OverlayState = OverlayState.Hidden

    // Same palette as the app (ui/Theme.kt), so the pill follows any theme change
    private val ink = AgentColors.Card.toArgb()
    private val raised = AgentColors.Raised.toArgb()
    private val hairline = AgentColors.Hairline.toArgb()
    private val textPrimary = AgentColors.Text.toArgb()
    private val textSecondary = AgentColors.Text2.toArgb()
    private val accent = AgentColors.Accent.toArgb()
    private val page = AgentColors.Page.toArgb()

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), service.resources.displayMetrics).toInt()

    private fun font(id: Int, fallback: Typeface): Typeface =
        try { ResourcesCompat.getFont(service, id) ?: fallback } catch (e: Exception) { fallback }

    private fun ensure() {
        if (root != null) return
        val sans = font(R.font.geist_regular, Typeface.DEFAULT)
        val sansMedium = font(R.font.geist_medium, Typeface.DEFAULT_BOLD)
        val mono = font(R.font.geist_mono_regular, Typeface.MONOSPACE)

        val bg = GradientDrawable().apply {
            setColor(ink)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), hairline)
        }
        val container = DragLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(12), dp(8), dp(8), dp(8))
            elevation = dp(4).toFloat()
        }
        val texts = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }
        title = TextView(service).apply {
            typeface = mono
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(accent)
        }
        detail = TextView(service).apply {
            typeface = sans
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textPrimary)
            maxWidth = dp(220)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        texts.addView(title)
        texts.addView(detail)
        container.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        secondary = button(sansMedium, filled = false)
        primary = button(sansMedium, filled = true)
        container.addView(secondary, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginStart = dp(8) })
        container.addView(primary, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginStart = dp(8) })

        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(40)
        }
        container.onDrag = { dx, dy ->
            p.x += dx
            p.y = (p.y + dy).coerceAtLeast(0)
            try { wm.updateViewLayout(container, p) } catch (e: Exception) { /* window gone */ }
        }
        try {
            wm.addView(container, p)
            root = container
            params = p
        } catch (e: Exception) {
            root = null
        }
    }

    private fun button(face: Typeface, filled: Boolean): TextView = TextView(service).apply {
        typeface = face
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
        setTextColor(if (filled) page else textPrimary)
        background = GradientDrawable().apply {
            setColor(if (filled) textPrimary else raised)
            cornerRadius = dp(8).toFloat()
            if (!filled) setStroke(dp(1), hairline)
        }
    }

    fun render(next: OverlayState) {
        state = next
        val controller = AgentApp.instance.controller
        when (next) {
            OverlayState.Hidden -> {
                remove()
                return
            }
            is OverlayState.Working -> {
                ensure()
                if (root == null) return
                title.text = "› Mobile Agent"
                detail.text = next.status
                secondary.visibility = View.GONE
                primary.text = "Stop"
                primary.setOnClickListener { controller.stop() }
                primary.visibility = View.VISIBLE
            }
            is OverlayState.Approval -> {
                ensure()
                if (root == null) return
                title.text = "› Allow ${next.tool}?"
                detail.text = next.details.lineSequence().take(2).joinToString("  ")
                secondary.text = "Deny"
                secondary.visibility = View.VISIBLE
                secondary.setOnClickListener { controller.decide(Decision.DENY) }
                primary.text = "Allow"
                primary.visibility = View.VISIBLE
                primary.setOnClickListener { controller.decide(Decision.ALLOW) }
            }
            OverlayState.Done -> {
                ensure()
                if (root == null) return
                title.text = "› Mobile Agent"
                detail.text = "Task finished"
                secondary.visibility = View.GONE
                primary.text = "Open"
                primary.visibility = View.VISIBLE
                primary.setOnClickListener {
                    FloatingBubble.openApp(service)
                    render(OverlayState.Hidden)
                }
            }
        }
    }

    /** Lets the agent's own gestures pass through the pill. */
    fun setPassThrough(on: Boolean) {
        val r = root ?: return
        val p = params ?: return
        p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        try { wm.updateViewLayout(r, p) } catch (e: Exception) { /* window gone */ }
    }

    /** Hides the pill for screenshots. */
    fun setHidden(hidden: Boolean) {
        root?.alpha = if (hidden) 0f else 1f
    }

    fun remove() {
        val r = root ?: return
        try { wm.removeView(r) } catch (e: Exception) { /* already removed */ }
        root = null
        params = null
    }
}

/** The pill's container: a drag past the touch slop moves the window; taps still reach the buttons. */
private class DragLayout(ctx: Context) : LinearLayout(ctx) {
    var onDrag: ((Int, Int) -> Unit)? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX; downY = ev.rawY; lastX = ev.rawX; lastY = ev.rawY; dragging = false
            }
            MotionEvent.ACTION_MOVE -> if (!dragging && (Math.abs(ev.rawX - downX) > slop || Math.abs(ev.rawY - downY) > slop)) {
                dragging = true
                lastX = ev.rawX; lastY = ev.rawY
            }
        }
        return dragging
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX; downY = ev.rawY; lastX = ev.rawX; lastY = ev.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (Math.abs(ev.rawX - downX) > slop || Math.abs(ev.rawY - downY) > slop)) dragging = true
                if (dragging) {
                    onDrag?.invoke((ev.rawX - lastX).toInt(), (ev.rawY - lastY).toInt())
                    lastX = ev.rawX; lastY = ev.rawY
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return super.onTouchEvent(ev)
    }
}
