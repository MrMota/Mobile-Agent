package com.mobileagent.app.agent

import com.mobileagent.app.device.PhoneControlService
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Tools that see and operate other apps through PhoneControlService (an Accessibility service). */
object PhoneTools {

    const val NOT_ENABLED =
        "Error: phone control is off. Ask the user to open Mobile Agent > Settings > Phone control and turn on the " +
            "Mobile Agent accessibility service. Until then you can only launch apps, not see or tap inside them."

    private fun service(): PhoneControlService? = PhoneControlService.instance

    /** Waits for the UI to settle, then returns the fresh screen. */
    private suspend fun after(message: String, settleMs: Long = 900): String {
        delay(settleMs)
        val s = service() ?: return message
        return message + "\n\n" + s.readScreen()
    }

    private val P_ELEMENT = Param("element", "integer", "Element number from the last screen_read", false)

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            "screen_read",
            "See what is on the phone screen right now: the foreground app and a numbered list of its visible elements " +
                "(text, buttons, fields) with their center coordinates and flags (tap, edit, scroll, checked). Call it after launching an app and whenever you are unsure what is showing.",
            emptyList(),
            Risk.READ,
        ) { service()?.readScreen() ?: NOT_ENABLED },
        ToolSpec(
            "screen_tap",
            "Tap an element from the last screen_read (preferred) or exact screen coordinates. Returns the updated screen.",
            listOf(
                P_ELEMENT,
                Param("x", "integer", "X coordinate in screen pixels (when no element)", false),
                Param("y", "integer", "Y coordinate in screen pixels (when no element)", false),
                Param("long_press", "boolean", "Long press instead of tap", false),
            ),
            Risk.WRITE,
        ) { a ->
            val s = service()
            if (s == null) NOT_ENABLED else {
                val long = a.bool("long_press", false)
                val msg = if (a.has("element")) {
                    s.tapElement(a.int("element", 0), long)
                } else if (a.has("x") && a.has("y")) {
                    val ok = s.tapPoint(a.int("x", 0), a.int("y", 0), long)
                    if (ok) "Tapped ${a.int("x", 0)},${a.int("y", 0)}" else "Error: tap was cancelled"
                } else "Error: give element, or x and y"
                if (msg.startsWith("Error")) msg else after(msg)
            }
        },
        ToolSpec(
            "screen_type",
            "Type text into a text field: the given element, or the field that has focus. Replaces the field's text unless append=true. submit=true presses Enter/Search/Send on the keyboard.",
            listOf(
                Param("text", "string", "Text to type"),
                P_ELEMENT,
                Param("append", "boolean", "Add to the existing text", false),
                Param("submit", "boolean", "Press the keyboard's Enter/Send/Search action afterwards", false),
            ),
            Risk.WRITE,
        ) { a ->
            val s = service()
            if (s == null) NOT_ENABLED else {
                val idx = if (a.has("element")) a.int("element", 0) else null
                val msg = s.typeText(idx, a.str("text"), a.bool("append", false), a.bool("submit", false))
                if (msg.startsWith("Error")) msg else after(msg, 700)
            }
        },
        ToolSpec(
            "screen_swipe",
            "Scroll or swipe. direction up/down/left/right scrolls the content that way (down = show what is further down); pass element to scroll inside one list. Or give x1,y1,x2,y2 for an exact swipe.",
            listOf(
                Param("direction", "string", "up, down, left or right", false),
                P_ELEMENT,
                Param("x1", "integer", "Start X", false),
                Param("y1", "integer", "Start Y", false),
                Param("x2", "integer", "End X", false),
                Param("y2", "integer", "End Y", false),
                Param("duration_ms", "integer", "Swipe duration (default 300)", false),
            ),
            Risk.WRITE,
        ) { a ->
            val s = service()
            if (s == null) NOT_ENABLED else {
                val msg = if (a.has("x1") && a.has("y1") && a.has("x2") && a.has("y2")) {
                    val ok = s.swipe(a.int("x1", 0), a.int("y1", 0), a.int("x2", 0), a.int("y2", 0), a.int("duration_ms", 300).toLong())
                    if (ok) "Swiped" else "Error: swipe was cancelled"
                } else {
                    s.scroll(if (a.has("element")) a.int("element", 0) else null, a.strOr("direction", "down"))
                }
                if (msg.startsWith("Error")) msg else after(msg, 700)
            }
        },
        ToolSpec(
            "screen_key",
            "Press a system key: back, home, recents, notifications, quick_settings, lock_screen.",
            listOf(Param("key", "string", "Key name")),
            Risk.WRITE,
        ) { a ->
            val s = service()
            if (s == null) NOT_ENABLED else {
                val msg = s.pressKey(a.str("key"))
                if (msg.startsWith("Error")) msg else after(msg)
            }
        },
        ToolSpec(
            "screen_wait",
            "Wait for an app to load or finish something (1-10 seconds), then read the screen again.",
            listOf(Param("seconds", "integer", "Seconds to wait (default 2)", false)),
            Risk.READ,
        ) { a ->
            val s = service()
            if (s == null) NOT_ENABLED else after("Waited", a.int("seconds", 2).coerceIn(1, 10) * 1000L)
        },
        ToolSpec(
            "screen_screenshot",
            "Save a screenshot of the phone screen to the workspace (screenshots/). Useful for apps whose UI is not readable as text (games, maps, camera). With a vision model and 'Send screenshots to the model' on, you also see the image.",
            emptyList(),
            Risk.READ,
        ) {
            val s = service()
            if (s == null) NOT_ENABLED else {
                val name = "screen-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".jpg"
                val file = File(File(root, "screenshots"), name)
                val err = s.screenshot(file)
                if (err != null) "Error: $err" else {
                    val attach = settings.visionScreens
                    if (attach) attachImage(file.absolutePath)
                    "Saved ${show(file)}" + if (attach) " (image attached for you to look at)" else " (turn on 'Send screenshots to the model' in Settings to see it)"
                }
            }
        },
        ToolSpec(
            "open_mobile_agent",
            "Bring the Mobile Agent app back to the front (for example when you finished working in another app and want the user to see your answer).",
            emptyList(),
            Risk.READ,
        ) {
            val s = service()
            if (s == null) {
                val i = app.packageManager.getLaunchIntentForPackage(app.packageName)
                if (i != null) app.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                "Opened Mobile Agent"
            } else {
                s.openAgentApp()
                "Opened Mobile Agent"
            }
        },
    )
}
