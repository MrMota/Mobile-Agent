"""Mouse, keyboard and screenshots on Windows, for playing and testing games (and other apps).

Everything goes through one target window, chosen with window_focus:
  * mouse coordinates are pixels in that window's screenshot, so clicks can only land inside it;
  * keys are sent only while that window is in front;
  * moving the mouse yourself, or into the top-left corner of the screen, stops the agent at once.

Standard library only (ctypes + zlib), so it works in the one-file exe.
"""
from __future__ import annotations

import ctypes
import ctypes.wintypes as W
import os
import re
import struct
import threading
import time
import zlib
from array import array

MAX_SIDE = 1280          # screenshots are scaled down to fit this, the model sees image pixels
MULTI_SIDE = 800         # per frame when several frames are taken
USER_MOVE_PX = 40        # the user moved the mouse this far from where the agent left it: stop
MAX_HOLD_MS = 10_000
MAX_SEQUENCE_MS = 30_000


class ControlStopped(Exception):
    """The user took over the mouse (or hit the corner): the run must stop."""


IS_WINDOWS = os.name == "nt"

if IS_WINDOWS:
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    gdi32 = ctypes.WinDLL("gdi32", use_last_error=True)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    try:
        dwmapi = ctypes.WinDLL("dwmapi")
    except OSError:
        dwmapi = None

    ULONG_PTR = ctypes.c_size_t

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [("dx", W.LONG), ("dy", W.LONG), ("mouseData", W.DWORD), ("dwFlags", W.DWORD),
                    ("time", W.DWORD), ("dwExtraInfo", ULONG_PTR)]

    class KEYBDINPUT(ctypes.Structure):
        _fields_ = [("wVk", W.WORD), ("wScan", W.WORD), ("dwFlags", W.DWORD), ("time", W.DWORD),
                    ("dwExtraInfo", ULONG_PTR)]

    class HARDWAREINPUT(ctypes.Structure):
        _fields_ = [("uMsg", W.DWORD), ("wParamL", W.WORD), ("wParamH", W.WORD)]

    class _INPUTUNION(ctypes.Union):
        _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

    class INPUT(ctypes.Structure):
        _fields_ = [("type", W.DWORD), ("u", _INPUTUNION)]

    class BITMAPINFOHEADER(ctypes.Structure):
        _fields_ = [("biSize", W.DWORD), ("biWidth", W.LONG), ("biHeight", W.LONG), ("biPlanes", W.WORD),
                    ("biBitCount", W.WORD), ("biCompression", W.DWORD), ("biSizeImage", W.DWORD),
                    ("biXPelsPerMeter", W.LONG), ("biYPelsPerMeter", W.LONG), ("biClrUsed", W.DWORD),
                    ("biClrImportant", W.DWORD)]

    class PROCESSENTRY32W(ctypes.Structure):
        _fields_ = [("dwSize", W.DWORD), ("cntUsage", W.DWORD), ("th32ProcessID", W.DWORD),
                    ("th32DefaultHeapID", ULONG_PTR), ("th32ModuleID", W.DWORD), ("cntThreads", W.DWORD),
                    ("th32ParentProcessID", W.DWORD), ("pcPriClassBase", W.LONG), ("dwFlags", W.DWORD),
                    ("szExeFile", W.WCHAR * 260)]

    WNDENUMPROC = ctypes.WINFUNCTYPE(W.BOOL, W.HWND, W.LPARAM)
    user32.EnumWindows.argtypes = [WNDENUMPROC, W.LPARAM]
    for _name, _args, _res in [
        ("IsWindow", [W.HWND], W.BOOL), ("IsWindowVisible", [W.HWND], W.BOOL), ("IsIconic", [W.HWND], W.BOOL),
        ("GetWindowTextLengthW", [W.HWND], ctypes.c_int), ("GetWindowTextW", [W.HWND, W.LPWSTR, ctypes.c_int], ctypes.c_int),
        ("GetWindowRect", [W.HWND, ctypes.POINTER(W.RECT)], W.BOOL), ("GetClientRect", [W.HWND, ctypes.POINTER(W.RECT)], W.BOOL),
        ("ClientToScreen", [W.HWND, ctypes.POINTER(W.POINT)], W.BOOL), ("GetWindow", [W.HWND, W.UINT], W.HWND),
        ("GetWindowThreadProcessId", [W.HWND, ctypes.POINTER(W.DWORD)], W.DWORD),
        ("GetForegroundWindow", [], W.HWND), ("SetForegroundWindow", [W.HWND], W.BOOL),
        ("BringWindowToTop", [W.HWND], W.BOOL), ("ShowWindow", [W.HWND, ctypes.c_int], W.BOOL),
        ("AttachThreadInput", [W.DWORD, W.DWORD, W.BOOL], W.BOOL),
        ("GetCursorPos", [ctypes.POINTER(W.POINT)], W.BOOL), ("GetSystemMetrics", [ctypes.c_int], ctypes.c_int),
        ("SendInput", [W.UINT, ctypes.POINTER(INPUT), ctypes.c_int], W.UINT),
        ("MapVirtualKeyW", [W.UINT, W.UINT], W.UINT), ("GetDC", [W.HWND], W.HDC), ("ReleaseDC", [W.HWND, W.HDC], ctypes.c_int),
        ("GetAncestor", [W.HWND, W.UINT], W.HWND),
    ]:
        _f = getattr(user32, _name)
        _f.argtypes, _f.restype = _args, _res
    try:
        user32.SetThreadDpiAwarenessContext.argtypes = [ctypes.c_void_p]
        user32.SetThreadDpiAwarenessContext.restype = ctypes.c_void_p
    except AttributeError:
        pass
    gdi32.CreateCompatibleDC.argtypes = [W.HDC]
    gdi32.CreateCompatibleDC.restype = W.HDC
    gdi32.CreateCompatibleBitmap.argtypes = [W.HDC, ctypes.c_int, ctypes.c_int]
    gdi32.CreateCompatibleBitmap.restype = W.HBITMAP
    gdi32.SelectObject.argtypes = [W.HDC, W.HGDIOBJ]
    gdi32.SelectObject.restype = W.HGDIOBJ
    gdi32.BitBlt.argtypes = [W.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int, W.HDC, ctypes.c_int, ctypes.c_int, W.DWORD]
    gdi32.GetDIBits.argtypes = [W.HDC, W.HBITMAP, W.UINT, W.UINT, ctypes.c_void_p, ctypes.c_void_p, W.UINT]
    gdi32.DeleteObject.argtypes = [W.HGDIOBJ]
    gdi32.DeleteDC.argtypes = [W.HDC]
    kernel32.CreateToolhelp32Snapshot.argtypes = [W.DWORD, W.DWORD]
    kernel32.CreateToolhelp32Snapshot.restype = W.HANDLE
    kernel32.Process32FirstW.argtypes = [W.HANDLE, ctypes.POINTER(PROCESSENTRY32W)]
    kernel32.Process32NextW.argtypes = [W.HANDLE, ctypes.POINTER(PROCESSENTRY32W)]
    kernel32.CloseHandle.argtypes = [W.HANDLE]
    kernel32.GetCurrentThreadId.restype = W.DWORD

INPUT_MOUSE, INPUT_KEYBOARD = 0, 1
MOUSEEVENTF_MOVE, MOUSEEVENTF_ABSOLUTE, MOUSEEVENTF_VIRTUALDESK = 0x0001, 0x8000, 0x4000
MOUSE_BUTTONS = {"left": (0x0002, 0x0004), "right": (0x0008, 0x0010), "middle": (0x0020, 0x0040)}
MOUSEEVENTF_WHEEL, MOUSEEVENTF_HWHEEL = 0x0800, 0x1000
KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, KEYEVENTF_SCANCODE = 0x1, 0x2, 0x4, 0x8

VK = {
    "backspace": 0x08, "tab": 0x09, "enter": 0x0D, "return": 0x0D, "shift": 0x10, "ctrl": 0x11, "control": 0x11,
    "alt": 0x12, "pause": 0x13, "capslock": 0x14, "esc": 0x1B, "escape": 0x1B, "space": 0x20, "pageup": 0x21,
    "pagedown": 0x22, "end": 0x23, "home": 0x24, "left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28,
    "printscreen": 0x2C, "insert": 0x2D, "delete": 0x2E, "del": 0x2E, "win": 0x5B, "lwin": 0x5B, "rwin": 0x5C,
    "menu": 0x5D, "lshift": 0xA0, "rshift": 0xA1, "lctrl": 0xA2, "rctrl": 0xA3, "lalt": 0xA4, "ralt": 0xA5,
    "numlock": 0x90, "scrolllock": 0x91, "multiply": 0x6A, "add": 0x6B, "subtract": 0x6D, "decimal": 0x6E,
    "divide": 0x6F, "plus": 0xBB, "minus": 0xBD, "comma": 0xBC, "period": 0xBE, "semicolon": 0xBA,
    "slash": 0xBF, "backquote": 0xC0, "lbracket": 0xDB, "backslash": 0xDC, "rbracket": 0xDD, "quote": 0xDE,
    "=": 0xBB, "-": 0xBD, ",": 0xBC, ".": 0xBE, ";": 0xBA, "/": 0xBF, "`": 0xC0, "[": 0xDB, "\\": 0xDC, "]": 0xDD, "'": 0xDE,
}
VK.update({f"f{i}": 0x6F + i for i in range(1, 13)})
VK.update({f"num{i}": 0x60 + i for i in range(10)})
VK.update({c: ord(c.upper()) for c in "abcdefghijklmnopqrstuvwxyz0123456789"})
KEY_ALIASES = {"arrowleft": "left", "arrowright": "right", "arrowup": "up", "arrowdown": "down", "spacebar": "space",
               "cmd": "win", "super": "win", "pgup": "pageup", "pgdn": "pagedown", "ins": "insert", "bksp": "backspace"}
EXTENDED_VK = {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2D, 0x2E, 0x5B, 0x5C, 0x5D, 0x6F, 0xA3, 0xA5, 0x90}


# ---------------- session ----------------

class Session:
    def __init__(self):
        self.lock = threading.RLock()
        self.hwnd = None
        self.title = ""
        self.pid = 0
        self.agent_pos = None      # where the agent last left the mouse (screen px)
        self.held_keys: set[int] = set()
        self.held_buttons: set[str] = set()
        self.pause_key = ""        # real-time games: unpaused only while the agent's inputs run
        self.paused = False


S = Session()


def _dpi():
    """Per-monitor DPI awareness for this thread, so window, screenshot and mouse coordinates are all real pixels."""
    if IS_WINDOWS:
        try:
            user32.SetThreadDpiAwarenessContext(ctypes.c_void_p(-4))
        except Exception:
            pass


def _check_windows():
    if not IS_WINDOWS:
        raise RuntimeError("Mouse and keyboard control works on Windows only.")


# ---------------- windows ----------------

def _title(h) -> str:
    n = user32.GetWindowTextLengthW(h)
    if n <= 0:
        return ""
    buf = ctypes.create_unicode_buffer(n + 1)
    user32.GetWindowTextW(h, buf, n + 1)
    return buf.value


def _pid(h) -> int:
    pid = W.DWORD()
    user32.GetWindowThreadProcessId(h, ctypes.byref(pid))
    return pid.value


def _cloaked(h) -> bool:
    if not dwmapi:
        return False
    v = ctypes.c_int(0)
    try:
        dwmapi.DwmGetWindowAttribute(W.HWND(h), 14, ctypes.byref(v), ctypes.sizeof(v))
    except Exception:
        return False
    return bool(v.value)


def _process_names() -> tuple[dict[int, int], dict[int, str]]:
    parents, names = {}, {}
    snap = kernel32.CreateToolhelp32Snapshot(0x2, 0)
    if not snap or snap == W.HANDLE(-1).value:
        return parents, names
    try:
        e = PROCESSENTRY32W()
        e.dwSize = ctypes.sizeof(e)
        ok = kernel32.Process32FirstW(snap, ctypes.byref(e))
        while ok:
            parents[e.th32ProcessID] = e.th32ParentProcessID
            names[e.th32ProcessID] = e.szExeFile
            ok = kernel32.Process32NextW(snap, ctypes.byref(e))
    finally:
        kernel32.CloseHandle(snap)
    return parents, names


def _descendants(pid: int) -> set[int]:
    parents, _ = _process_names()
    out, frontier = {pid}, [pid]
    while frontier:
        p = frontier.pop()
        for child, parent in parents.items():
            if parent == p and child not in out and child != parent:
                out.add(child)
                frontier.append(child)
    return out


def list_windows() -> list[dict]:
    _check_windows()
    _dpi()
    _, names = _process_names()
    own = os.getpid()
    found = []

    def cb(h, _):
        try:
            if not user32.IsWindowVisible(h) or user32.GetWindow(h, 4) or _cloaked(h):   # 4 = GW_OWNER
                return True
            t = _title(h)
            if not t:
                return True
            r = W.RECT()
            user32.GetWindowRect(h, ctypes.byref(r))
            w, hh = r.right - r.left, r.bottom - r.top
            if w < 80 or hh < 60:
                return True
            pid = _pid(h)
            found.append({"hwnd": int(h), "title": t, "pid": pid, "process": names.get(pid, ""), "width": w, "height": hh,
                          "minimized": bool(user32.IsIconic(h)), "mobile_agent": pid == own})
        except Exception:
            pass
        return True

    user32.EnumWindows(WNDENUMPROC(cb), 0)
    return found


def find_window(query: str) -> dict | None:
    """query: a pid (the window may belong to a child process) or part of the window title."""
    wins = [w for w in list_windows() if not w["mobile_agent"]]
    q = str(query).strip()
    if re.fullmatch(r"\d+", q):
        pids = _descendants(int(q))
        hits = [w for w in wins if w["pid"] in pids]
        if hits:
            return max(hits, key=lambda w: w["width"] * w["height"])
    low = q.lower()
    exact = [w for w in wins if w["title"].lower() == low]
    if exact:
        return exact[0]
    part = [w for w in wins if low and low in w["title"].lower()]
    return part[0] if part else None


def client_rect(hwnd) -> tuple[int, int, int, int]:
    """Screen position and size of the window's client area (the game picture, without title bar)."""
    r = W.RECT()
    user32.GetClientRect(hwnd, ctypes.byref(r))
    p = W.POINT(0, 0)
    user32.ClientToScreen(hwnd, ctypes.byref(p))
    return p.x, p.y, r.right - r.left, r.bottom - r.top


def _alive() -> bool:
    return bool(S.hwnd) and bool(user32.IsWindow(S.hwnd))


def bring_to_front(hwnd) -> bool:
    if user32.IsIconic(hwnd):
        user32.ShowWindow(hwnd, 9)        # SW_RESTORE
        time.sleep(0.2)
    if user32.GetForegroundWindow() == hwnd:
        return True
    user32.SetForegroundWindow(hwnd)
    time.sleep(0.05)
    if user32.GetForegroundWindow() != hwnd:
        # Windows lets the process that made the last input change the foreground: tap Alt (opens no menu on its own).
        try:
            _send(_key_input(0x12, False), _key_input(0x12, True))
        except Exception:
            pass
        user32.SetForegroundWindow(hwnd)
        time.sleep(0.05)
    if user32.GetForegroundWindow() != hwnd:
        # Last try: join the foreground window's input queue for a moment.
        fg = user32.GetForegroundWindow()
        me = kernel32.GetCurrentThreadId()
        other = user32.GetWindowThreadProcessId(fg, None) if fg else 0
        if other and other != me:
            user32.AttachThreadInput(me, other, True)
        try:
            user32.BringWindowToTop(hwnd)
            user32.ShowWindow(hwnd, 5)    # SW_SHOW
            user32.SetForegroundWindow(hwnd)
        finally:
            if other and other != me:
                user32.AttachThreadInput(me, other, False)
    time.sleep(0.15)
    return user32.GetForegroundWindow() == hwnd


def set_target(query: str) -> dict:
    _check_windows()
    _dpi()
    w = find_window(query)
    if not w:
        names = [f"{x['title']} (pid {x['pid']})" for x in list_windows() if not x["mobile_agent"]][:25]
        raise LookupError(f"No window matches '{query}'. Open windows: " + "; ".join(names))
    with S.lock:
        S.hwnd, S.title, S.pid = int(w["hwnd"]), w["title"], w["pid"]   # plain int: GetForegroundWindow returns ints
        S.agent_pos = None
        S.pause_key, S.paused = "", False
    front = bring_to_front(S.hwnd)
    w["in_front"] = front
    return w


def require_target():
    if not S.hwnd:
        raise LookupError("No target window. Call window_focus first (with the game's pid from game_run, or part of its title).")
    if not _alive():
        S.hwnd = None
        raise LookupError(f"The target window '{S.title}' is closed (the game exited or crashed). Check its output with process_status.")


def ensure_front():
    require_target()
    if user32.GetForegroundWindow() != S.hwnd and not bring_to_front(S.hwnd):
        raise RuntimeError(f"Could not bring '{S.title}' to the front, so no input was sent. Ask the user to click the game window once.")


# ---------------- safety ----------------

def cursor() -> tuple[int, int]:
    p = W.POINT()
    user32.GetCursorPos(ctypes.byref(p))
    return p.x, p.y


def guard(cancel: threading.Event | None = None):
    """Stops when the run was cancelled, the mouse is in the top-left corner, or the user moved the mouse."""
    if cancel is not None and cancel.is_set():
        raise InterruptedError()
    x, y = cursor()
    vx, vy = user32.GetSystemMetrics(76), user32.GetSystemMetrics(77)
    if x <= vx + 2 and y <= vy + 2:
        release_all()
        raise ControlStopped("Stopped: the mouse is in the top-left corner of the screen (the emergency stop).")
    if S.agent_pos is not None:
        ax, ay = S.agent_pos
        if abs(x - ax) > USER_MOVE_PX or abs(y - ay) > USER_MOVE_PX:
            release_all()
            S.agent_pos = None
            raise ControlStopped("Stopped: the user moved the mouse, so they are taking over. Do not continue controlling the PC; "
                                 "tell the user what you were doing and ask whether to go on.")


def sleep_checked(ms: float, cancel=None):
    end = time.time() + ms / 1000
    while True:
        guard(cancel)
        left = end - time.time()
        if left <= 0:
            return
        time.sleep(min(0.05, left))


# ---------------- input ----------------

def _send(*inputs: "INPUT"):
    arr = (INPUT * len(inputs))(*inputs)
    sent = user32.SendInput(len(inputs), arr, ctypes.sizeof(INPUT))
    if sent != len(inputs):
        raise RuntimeError("Windows blocked the input (a window running as administrator, or the lock screen, is in front).")


def _mouse_input(flags, dx=0, dy=0, data=0) -> "INPUT":
    i = INPUT(type=INPUT_MOUSE)
    i.u.mi = MOUSEINPUT(dx, dy, ctypes.c_ulong(data & 0xFFFFFFFF).value, flags, 0, 0)
    return i


def _move_abs(x: int, y: int):
    vx, vy = user32.GetSystemMetrics(76), user32.GetSystemMetrics(77)
    vw, vh = max(user32.GetSystemMetrics(78), 2), max(user32.GetSystemMetrics(79), 2)
    nx = round((x - vx) * 65535 / (vw - 1))
    ny = round((y - vy) * 65535 / (vh - 1))
    _send(_mouse_input(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK, nx, ny))
    S.agent_pos = (x, y)


def scale_for(w: int, h: int, side: int = MAX_SIDE) -> float:
    return min(1.0, side / max(w, h, 1))


def to_screen(x: float, y: float) -> tuple[int, int]:
    """Screenshot pixel -> screen pixel. Refuses points outside the target window."""
    require_target()
    cx, cy, cw, ch = client_rect(S.hwnd)
    s = scale_for(cw, ch)
    iw, ih = round(cw * s), round(ch * s)
    if not (0 <= x < iw and 0 <= y < ih):
        raise ValueError(f"({x}, {y}) is outside the game window. Its screenshot is {iw}x{ih} px: use x 0-{iw - 1} and y 0-{ih - 1}.")
    return cx + int(x / s), cy + int(y / s)


def mouse_move(x, y, cancel=None, relative=False, steps=1):
    guard(cancel)
    ensure_front()
    if relative:
        # raw movement for mouse-look games (x, y are deltas in screen pixels)
        _send(_mouse_input(MOUSEEVENTF_MOVE, int(x), int(y)))
        S.agent_pos = cursor()
        return
    tx, ty = to_screen(x, y)
    if steps <= 1:
        _move_abs(tx, ty)
        return
    sx, sy = S.agent_pos or cursor()
    for i in range(1, steps + 1):
        _move_abs(round(sx + (tx - sx) * i / steps), round(sy + (ty - sy) * i / steps))
        time.sleep(0.01)


def mouse_button(button: str, down: bool):
    b = MOUSE_BUTTONS.get(button)
    if not b:
        raise ValueError(f"button must be left, right or middle, not '{button}'")
    _send(_mouse_input(b[0] if down else b[1]))
    (S.held_buttons.add if down else S.held_buttons.discard)(button)


def mouse_click(x, y, button="left", clicks=1, hold_ms=0, cancel=None):
    mouse_move(x, y, cancel)
    time.sleep(0.03)
    for i in range(max(1, min(int(clicks), 3))):
        guard(cancel)
        mouse_button(button, True)
        if hold_ms:
            sleep_checked(min(hold_ms, MAX_HOLD_MS), cancel)
        else:
            time.sleep(0.03)
        mouse_button(button, False)
        if i + 1 < clicks:
            time.sleep(0.06)


def mouse_drag(x, y, to_x, to_y, button="left", duration_ms=400, cancel=None):
    mouse_move(x, y, cancel)
    to_screen(to_x, to_y)   # validate before pressing
    mouse_button(button, True)
    try:
        steps = max(2, min(int(duration_ms / 15), 120))
        sx, sy = S.agent_pos
        tx, ty = to_screen(to_x, to_y)
        for i in range(1, steps + 1):
            guard(cancel)
            _move_abs(round(sx + (tx - sx) * i / steps), round(sy + (ty - sy) * i / steps))
            time.sleep(duration_ms / 1000 / steps)
    finally:
        mouse_button(button, False)


def mouse_scroll(x, y, amount: int, horizontal=False, cancel=None):
    mouse_move(x, y, cancel)
    _send(_mouse_input(MOUSEEVENTF_HWHEEL if horizontal else MOUSEEVENTF_WHEEL, data=int(amount) * 120))


def _vk(name: str) -> int:
    n = name.strip().lower()
    n = KEY_ALIASES.get(n, n)
    if n in VK:
        return VK[n]
    raise ValueError(f"Unknown key '{name}'. Use names like a, 5, space, enter, esc, tab, shift, ctrl, alt, up, down, left, right, f1-f12, num0-num9.")


def _key_input(vk: int, up: bool) -> "INPUT":
    scan = user32.MapVirtualKeyW(vk, 0)
    flags = (KEYEVENTF_KEYUP if up else 0)
    if scan:
        flags |= KEYEVENTF_SCANCODE      # games often read scan codes (DirectInput, SDL)
    if vk in EXTENDED_VK:
        flags |= KEYEVENTF_EXTENDEDKEY
    i = INPUT(type=INPUT_KEYBOARD)
    i.u.ki = KEYBDINPUT(vk if not scan else 0, scan, flags, 0, 0)
    return i


def key_down(name: str):
    vk = _vk(name)
    _send(_key_input(vk, False))
    S.held_keys.add(vk)


def key_up(name: str):
    vk = _vk(name)
    _send(_key_input(vk, True))
    S.held_keys.discard(vk)


def parse_combo(combo: str) -> list[str]:
    parts = [p for p in re.split(r"\s*\+\s*", combo.strip()) if p] if combo.strip() != "+" else ["plus"]
    for p in parts:
        _vk(p)
    return parts


def key_press(combo: str, hold_ms=0, repeat=1, cancel=None):
    """combo: 'space', 'ctrl+s', 'shift+right'. Held for hold_ms (default a quick tap)."""
    parts = parse_combo(combo)
    for i in range(max(1, min(int(repeat), 50))):
        guard(cancel)
        ensure_front()
        try:
            for p in parts:
                key_down(p)
            sleep_checked(min(hold_ms, MAX_HOLD_MS) if hold_ms else 40, cancel)
        finally:
            for p in reversed(parts):
                key_up(p)
        if i + 1 < repeat:
            time.sleep(0.05)


def type_text(text: str, cancel=None):
    ensure_front()
    for ch in text[:2000]:
        guard(cancel)
        if ch == "\n":
            key_press("enter", cancel=cancel)
            continue
        code = ord(ch)
        units = [code] if code < 0x10000 else [0xD800 + ((code - 0x10000) >> 10), 0xDC00 + ((code - 0x10000) & 0x3FF)]
        for u in units:
            down, up = INPUT(type=INPUT_KEYBOARD), INPUT(type=INPUT_KEYBOARD)
            down.u.ki = KEYBDINPUT(0, u, KEYEVENTF_UNICODE, 0, 0)
            up.u.ki = KEYBDINPUT(0, u, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, 0, 0)
            _send(down, up)
        time.sleep(0.012)


def release_all():
    """Lets go of every key and button the agent is holding (always called when a step ends or fails)."""
    if not IS_WINDOWS:
        return
    for vk in list(S.held_keys):
        try:
            _send(_key_input(vk, True))
        except Exception:
            pass
    S.held_keys.clear()
    for b in list(S.held_buttons):
        try:
            _send(_mouse_input(MOUSE_BUTTONS[b][1]))
        except Exception:
            pass
    S.held_buttons.clear()


# ---------------- screenshots ----------------

def grab(x: int, y: int, w: int, h: int) -> bytes:
    """BGRA pixels of a screen rectangle, top row first."""
    hdc = user32.GetDC(None)
    mem = gdi32.CreateCompatibleDC(hdc)
    bmp = gdi32.CreateCompatibleBitmap(hdc, w, h)
    old = gdi32.SelectObject(mem, bmp)
    try:
        gdi32.BitBlt(mem, 0, 0, w, h, hdc, x, y, 0x00CC0020 | 0x40000000)   # SRCCOPY | CAPTUREBLT
        bi = BITMAPINFOHEADER(ctypes.sizeof(BITMAPINFOHEADER), w, -h, 1, 32, 0, 0, 0, 0, 0, 0)
        buf = ctypes.create_string_buffer(w * h * 4)
        gdi32.GetDIBits(mem, bmp, 0, h, buf, ctypes.byref(bi), 0)
        return buf.raw
    finally:
        gdi32.SelectObject(mem, old)
        gdi32.DeleteObject(bmp)
        gdi32.DeleteDC(mem)
        user32.ReleaseDC(None, hdc)


def resize(bgra: bytes, w: int, h: int, nw: int, nh: int) -> bytes:
    if (nw, nh) == (w, h):
        return bgra
    src = array("I")
    src.frombytes(bgra)
    cols = [int(i * w / nw) for i in range(nw)]
    out = array("I")
    for j in range(nh):
        row = int(j * h / nh) * w
        out.extend([src[row + c] for c in cols])
    return out.tobytes()


def png(bgra: bytes, w: int, h: int) -> bytes:
    rgb = bytearray(w * h * 3)
    rgb[0::3], rgb[1::3], rgb[2::3] = bgra[2::4], bgra[1::4], bgra[0::4]
    stride = w * 3
    raw = b"".join(b"\x00" + bytes(rgb[i * stride:(i + 1) * stride]) for i in range(h))

    def chunk(t: bytes, d: bytes) -> bytes:
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b""))


def screenshot(full_screen=False, side=MAX_SIDE) -> tuple[bytes, int, int, str]:
    """PNG of the target window's picture (or the whole screen). Returns (png, width, height, what)."""
    _check_windows()
    _dpi()
    if full_screen:
        x, y = user32.GetSystemMetrics(76), user32.GetSystemMetrics(77)
        w, h = user32.GetSystemMetrics(78), user32.GetSystemMetrics(79)
        what = "the whole screen"
    else:
        require_target()
        if user32.IsIconic(S.hwnd):
            bring_to_front(S.hwnd)
        x, y, w, h = client_rect(S.hwnd)
        what = f"window '{S.title}'"
        if w <= 0 or h <= 0:
            raise RuntimeError(f"The window '{S.title}' has no visible area (minimized?).")
    s = scale_for(w, h, side)
    nw, nh = max(1, round(w * s)), max(1, round(h * s))
    data = resize(grab(x, y, w, h), w, h, nw, nh)
    return png(data, nw, nh), nw, nh, what


def frames(count=1, interval_ms=300, full_screen=False, cancel=None) -> list[tuple[bytes, int, int]]:
    count = max(1, min(int(count), 4))
    side = MAX_SIDE if count == 1 else MULTI_SIDE
    out = []
    for i in range(count):
        if i:
            if cancel is not None and cancel.is_set():
                break
            time.sleep(max(50, min(int(interval_ms), 3000)) / 1000)
        p, w, h, _ = screenshot(full_screen, side)
        out.append((p, w, h))
    return out


# ---------------- input sequences ----------------

SEQ_HELP = ("Steps (strings, run in order with real timing): 'press KEY' (tap; KEY can be a combo like ctrl+s), "
            "'hold KEY MS' (hold for MS milliseconds), 'down KEY' / 'up KEY' (keep a key held while doing other steps), "
            "'wait MS', 'click X Y' / 'rclick X Y' / 'dclick X Y', 'move X Y', 'mousedown X Y' / 'mouseup', "
            "'drag X1 Y1 X2 Y2', 'scroll X Y AMOUNT', 'type TEXT', 'look' (take a screenshot now; up to 4).")


def run_sequence(steps: list[str], cancel=None) -> tuple[list[str], list[tuple[bytes, int, int]]]:
    log, shots = [], []
    started = time.time()
    try:
        for raw in steps[:200]:
            if (time.time() - started) * 1000 > MAX_SEQUENCE_MS:
                log.append(f"stopped: sequences may run at most {MAX_SEQUENCE_MS // 1000} s")
                break
            guard(cancel)
            parts = str(raw).strip().split()
            if not parts:
                continue
            op, args = parts[0].lower(), parts[1:]

            def num(i, default=None):
                if i < len(args):
                    return float(args[i])
                if default is None:
                    raise ValueError(f"'{raw}': missing a number")
                return default

            if op in ("press", "tap", "key"):
                key_press(args[0], cancel=cancel)
            elif op == "hold":
                key_press(args[0], hold_ms=num(1, 300), cancel=cancel)
            elif op == "down":
                ensure_front()
                for p in parse_combo(args[0]):
                    key_down(p)
            elif op == "up":
                for p in reversed(parse_combo(args[0])):
                    key_up(p)
            elif op in ("wait", "sleep"):
                sleep_checked(min(num(0), MAX_HOLD_MS), cancel)
            elif op in ("click", "rclick", "dclick", "mclick"):
                mouse_click(num(0), num(1), {"rclick": "right", "mclick": "middle"}.get(op, "left"), 2 if op == "dclick" else 1, cancel=cancel)
            elif op == "move":
                mouse_move(num(0), num(1), cancel, steps=8)
            elif op == "mousedown":
                if args:
                    mouse_move(num(0), num(1), cancel)
                mouse_button("left", True)
            elif op == "mouseup":
                mouse_button("left", False)
            elif op == "drag":
                mouse_drag(num(0), num(1), num(2), num(3), cancel=cancel)
            elif op == "scroll":
                mouse_scroll(num(0), num(1), int(num(2, 1)), cancel=cancel)
            elif op == "type":
                type_text(str(raw).strip()[len(parts[0]):].strip(), cancel)
            elif op in ("look", "screenshot"):
                if len(shots) < 4:
                    p, w, h, _ = screenshot(side=MULTI_SIDE)
                    shots.append((p, w, h))
            else:
                raise ValueError(f"unknown step '{raw}'. {SEQ_HELP}")
            log.append(f"ok: {raw}")
    finally:
        release_all()
    return log, shots
