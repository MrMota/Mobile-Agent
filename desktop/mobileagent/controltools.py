"""Agent tools that see the screen and use the mouse and keyboard (see control.py for the safety rules).

A tool returns {"text": ..., "images": [(png, w, h), ...]}; the agent saves the images and shows them to the
model (or has a vision model describe them).
"""
from __future__ import annotations

import time

from . import control as C
from .tools import CONTROL, READ, Ctx, Param, Tool

DEFAULT_WAIT_MS = 250


def _enabled(c: Ctx):
    if not c.settings.get("desktop_control"):
        raise PermissionError("Mouse and keyboard control is turned off in Settings > Agent. Ask the user to turn it on.")


def _coords_note(w: int, h: int) -> str:
    return f"Screenshot {w}x{h} px. Mouse tools take x, y as pixels in this image (0,0 = top-left)."


def _unpause(c: Ctx):
    if C.S.pause_key and C.S.paused:
        C.key_press(C.S.pause_key, cancel=c.cancel)
        C.S.paused = False
        time.sleep(0.12)


def _after(c: Ctx, a, text: str) -> dict:
    """Waits, takes a screenshot, then pauses the game again if a pause key is set."""
    if a.get("look") is False:
        if C.S.pause_key and not C.S.paused:
            C.key_press(C.S.pause_key, cancel=c.cancel)
            C.S.paused = True
        return {"text": text}
    wait = max(0, min(int(a.get("wait_ms") or DEFAULT_WAIT_MS), 5000))
    C.sleep_checked(wait, c.cancel)
    png, w, h, what = C.screenshot()
    if C.S.pause_key and not C.S.paused:
        C.key_press(C.S.pause_key, cancel=c.cancel)
        C.S.paused = True
        text += f" The game is paused again ({C.S.pause_key}) while you think."
    return {"text": f"{text}\n{_coords_note(w, h)} Taken {wait} ms after the input, from {what}.", "images": [(png, w, h)]}


def _act(c: Ctx, a, fn, text: str) -> dict:
    _enabled(c)
    C._dpi()
    C.require_target()
    try:
        _unpause(c)
        fn()
    finally:
        C.release_all()
    return _after(c, a, text)


# ---------------- tools ----------------

def t_window_list(c: Ctx, a):
    _enabled(c)
    wins = [w for w in C.list_windows() if not w["mobile_agent"]]
    if not wins:
        return "No open windows."
    lines = [f"- \"{w['title']}\" · pid {w['pid']} ({w['process']}) · {w['width']}x{w['height']}{' · minimized' if w['minimized'] else ''}" for w in wins[:60]]
    cur = f"\nCurrent target: \"{C.S.title}\"" if C.S.hwnd and C._alive() else ""
    return "Open windows:\n" + "\n".join(lines) + cur


def t_window_focus(c: Ctx, a):
    _enabled(c)
    w = C.set_target(str(a["window"]))
    pk = (a.get("pause_key") or "").strip()
    if pk:
        C.parse_combo(pk)
    C.S.pause_key, C.S.paused = pk, False
    time.sleep(0.3)
    png, iw, ih, _ = C.screenshot()
    text = (f"Target window: \"{w['title']}\" (pid {w['pid']}, {w['process']}). "
            f"{'It is in front.' if w['in_front'] else 'Windows did not let it come to the front: the user may need to click it once.'} "
            f"Inputs now go only to this window.")
    if pk:
        text += f" Pause key '{pk}': each action unpauses the game, acts, takes the screenshot and pauses again."
    return {"text": f"{text}\n{_coords_note(iw, ih)}", "images": [(png, iw, ih)]}


def t_screen_look(c: Ctx, a):
    _enabled(c)
    full = bool(a.get("full_screen"))
    if not full:
        C.require_target()
    n = max(1, min(int(a.get("frames") or 1), 4))
    interval = int(a.get("interval_ms") or 400)
    if n > 1:
        _unpause(c)
    shots = C.frames(n, interval, full, c.cancel)
    if n > 1 and C.S.pause_key and not C.S.paused:
        C.key_press(C.S.pause_key, cancel=c.cancel)
        C.S.paused = True
    w, h = shots[0][1], shots[0][2]
    what = "the whole screen (do not click from this: mouse tools use the target window's screenshot)" if full else f"\"{C.S.title}\""
    text = f"{len(shots)} screenshot(s) of {what}" + (f", {interval} ms apart (oldest first)" if len(shots) > 1 else "") + "."
    if C.S.paused:
        text += " The game is paused, so a pause screen may cover it."
    return {"text": text + "\n" + _coords_note(w, h), "images": shots}


def t_mouse_click(c: Ctx, a):
    btn = (a.get("button") or "left").lower()
    clicks = 2 if a.get("double") else 1
    x, y = float(a["x"]), float(a["y"])
    return _act(c, a, lambda: C.mouse_click(x, y, btn, clicks, int(a.get("hold_ms") or 0), c.cancel),
                f"{'Double-clicked' if clicks == 2 else 'Clicked'} {btn} at ({x:g}, {y:g}).")


def t_mouse_move(c: Ctx, a):
    rel = bool(a.get("relative"))
    x, y = float(a["x"]), float(a["y"])
    return _act(c, a, lambda: C.mouse_move(x, y, c.cancel, relative=rel, steps=1 if rel else 10),
                f"Moved the mouse {'by' if rel else 'to'} ({x:g}, {y:g}).")


def t_mouse_drag(c: Ctx, a):
    x, y, tx, ty = (float(a[k]) for k in ("x", "y", "to_x", "to_y"))
    btn = (a.get("button") or "left").lower()
    return _act(c, a, lambda: C.mouse_drag(x, y, tx, ty, btn, int(a.get("duration_ms") or 400), c.cancel),
                f"Dragged from ({x:g}, {y:g}) to ({tx:g}, {ty:g}).")


def t_mouse_scroll(c: Ctx, a):
    x, y, n = float(a["x"]), float(a["y"]), int(a.get("amount") or -3)
    return _act(c, a, lambda: C.mouse_scroll(x, y, n, cancel=c.cancel), f"Scrolled {n} at ({x:g}, {y:g}).")


def t_key_press(c: Ctx, a):
    keys = str(a["keys"])
    hold, rep = int(a.get("hold_ms") or 0), int(a.get("repeat") or 1)
    C.parse_combo(keys)
    return _act(c, a, lambda: C.key_press(keys, hold, rep, c.cancel),
                f"Pressed {keys}" + (f" for {hold} ms" if hold else "") + (f" x{rep}" if rep > 1 else "") + ".")


def t_type_text(c: Ctx, a):
    text = str(a["text"])
    return _act(c, a, lambda: C.type_text(text, c.cancel), f"Typed {len(text)} characters.")


def t_input_sequence(c: Ctx, a):
    steps = a["steps"]
    if isinstance(steps, str):
        steps = [s for s in steps.replace(";", "\n").splitlines() if s.strip()]
    _enabled(c)
    C._dpi()
    C.require_target()
    _unpause(c)
    log, shots = C.run_sequence([str(s) for s in steps], c.cancel)
    res = _after(c, a, "Ran the sequence:\n" + "\n".join(log))
    if shots:
        res["images"] = shots + res.get("images", [])
        res["text"] += f"\nImages: {len(shots)} 'look' frame(s) from during the sequence, then the final screenshot."
    return res


def tools() -> list[Tool]:
    S, I, B, N, A = "string", "integer", "boolean", "number", "array"
    look = [Param("wait_ms", I, f"Wait this long after the input before the screenshot (default {DEFAULT_WAIT_MS})", False),
            Param("look", B, "Take a screenshot afterwards (default true)", False)]
    xy = [Param("x", N, "x in screenshot pixels"), Param("y", N, "y in screenshot pixels")]
    return [
        Tool("window_list", "List the open windows (title, pid, size) so you can pick one for window_focus.", [], READ, t_window_list),
        Tool("window_focus", "Choose the window to control (a game started with game_run, or any app) and bring it to the front. "
             "All mouse and keyboard tools then act only on it. Returns a screenshot.",
             [Param("window", S, "The pid from game_run/start_process, or part of the window title"),
              Param("pause_key", S, "For real-time games with a pause key (e.g. p): the game is unpaused only while your inputs run, "
                    "so it waits while you think. Leave empty for menus, apps and turn-based games.", False)], CONTROL, t_window_focus),
        Tool("screen_look", "Screenshot the target window. frames>1 takes a short burst to see movement.",
             [Param("frames", I, "1-4 screenshots (default 1)", False), Param("interval_ms", I, "Time between frames (default 400)", False),
              Param("full_screen", B, "Capture the whole screen instead of the target window", False),
              Param("question", S, "Something specific to check, e.g. 'is the score shown?' (helps when a vision model describes the screen)", False)],
             READ, t_screen_look),
        Tool("mouse_click", "Click in the target window at a point in its screenshot. Returns a new screenshot.",
             xy + [Param("button", S, "left, right or middle (default left)", False), Param("double", B, "Double-click", False),
                   Param("hold_ms", I, "Hold the button down this long", False)] + look, CONTROL, t_mouse_click),
        Tool("mouse_move", "Move the mouse to a point in the target window (hover, aim). relative=true moves by x, y screen pixels instead (mouse-look).",
             xy + [Param("relative", B, "Move by x, y instead of to x, y", False)] + look, CONTROL, t_mouse_move),
        Tool("mouse_drag", "Press, drag and release the mouse inside the target window.",
             xy + [Param("to_x", N, "End x"), Param("to_y", N, "End y"), Param("duration_ms", I, "Drag time (default 400)", False),
                   Param("button", S, "left, right or middle", False)] + look, CONTROL, t_mouse_drag),
        Tool("mouse_scroll", "Scroll the mouse wheel over a point in the target window. Negative amount = down.",
             xy + [Param("amount", I, "Wheel clicks, e.g. -3 (down) or 3 (up)", False)] + look, CONTROL, t_mouse_scroll),
        Tool("key_press", "Press a key or combo in the target window, e.g. space, enter, esc, left, w, ctrl+s. hold_ms holds it (to move a character for a while).",
             [Param("keys", S, "Key name or combo"), Param("hold_ms", I, "Hold time in ms (default a quick tap, max 10000)", False),
              Param("repeat", I, "Press this many times (default 1)", False)] + look, CONTROL, t_key_press),
        Tool("type_text", "Type text into the target window (text boxes, name entry).", [Param("text", S, "Text to type")] + look, CONTROL, t_type_text),
        Tool("input_sequence", "Play a timed series of inputs in one go, for real-time games (moving, jumping, combos) where separate calls are too slow. "
             + C.SEQ_HELP,
             [Param("steps", A, "Steps, e.g. [\"down right\", \"wait 600\", \"press space\", \"wait 300\", \"up right\", \"look\"]")] + look,
             CONTROL, t_input_sequence),
    ]
