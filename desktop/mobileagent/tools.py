"""The agent's tools on Windows: files, shell, background processes, web, skills, plan."""
from __future__ import annotations

import fnmatch
import html
import json
import os
import re
import shutil
import subprocess
import tarfile
import threading
import time
import urllib.parse
import urllib.request
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable

READ, WRITE, RISKY, CONTROL = "read", "write", "risky", "control"   # control = mouse and keyboard
CREATE_NO_WINDOW = 0x08000000 if os.name == "nt" else 0
MAX_OUT = 30_000


@dataclass
class Param:
    name: str
    type: str
    description: str
    required: bool = True


@dataclass
class Tool:
    name: str
    description: str
    params: list
    risk: str
    run: Callable
    untrusted: bool = False
    raw_schema: dict | None = None      # MCP tools bring their own JSON schema

    def schema(self) -> dict:
        if self.raw_schema is not None:
            return {"type": "function", "function": {"name": self.name, "description": self.description, "parameters": self.raw_schema}}
        props, req = {}, []
        for p in self.params:
            t = {"type": p.type, "description": p.description}
            if p.type == "array":
                t["items"] = {"type": "string"}
            props[p.name] = t
            if p.required:
                req.append(p.name)
        return {"type": "function", "function": {"name": self.name, "description": self.description,
                                                 "parameters": {"type": "object", "properties": props, "required": req}}}

    def signature(self) -> str:
        if self.raw_schema is not None:
            props = (self.raw_schema or {}).get("properties") or {}
            req = set((self.raw_schema or {}).get("required") or [])
            ps = ", ".join(f"{k}{'' if k in req else '?'}: {(v or {}).get('type', 'any')}" for k, v in props.items())
            return f"{self.name}({ps}): {self.description}"
        ps = ", ".join(f"{p.name}{'' if p.required else '?'}: {p.type}" for p in self.params)
        return f"{self.name}({ps}): {self.description}"


@dataclass
class Ctx:
    workspace: Path
    settings: object
    skills: object
    progress: Callable[[str], None] = lambda s: None
    cancel: threading.Event = field(default_factory=threading.Event)
    plan: list = field(default_factory=list)
    recorder: object = None          # checkpoints.Recorder while a tool runs: makes its file changes undoable

    def checkpoint(self, p: Path) -> str:
        """Call before changing or deleting p. Returns a note to add to the result when the change has no undo."""
        if self.recorder is None:
            return ""
        try:
            return "" if self.recorder.snapshot(p) else " (no undo: larger than 50 MB)"
        except Exception as e:
            return f" (no undo: backup failed, {type(e).__name__})"

    def path(self, p: str | None) -> Path:
        p = (p or ".").strip().strip('"')
        q = Path(os.path.expandvars(os.path.expanduser(p)))
        return q if q.is_absolute() else (self.workspace / q)

    def show(self, p: Path) -> str:
        try:
            return str(p.resolve().relative_to(self.workspace.resolve())).replace("\\", "/") or "."
        except ValueError:
            return str(p)


def clip(text: str, n: int = MAX_OUT) -> str:
    if len(text) <= n:
        return text
    head = n * 2 // 3
    return text[:head] + f"\n\n[... {len(text) - n} characters cut ...]\n\n" + text[-(n - head):]


def human(n: float) -> str:
    for u in ("B", "KB", "MB", "GB"):
        if n < 1024:
            return f"{n:.0f} {u}" if u == "B" else f"{n:.1f} {u}"
        n /= 1024
    return f"{n:.1f} TB"


# ---------------- processes ----------------

def kill_tree(pid: int):
    if os.name == "nt":
        subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"], capture_output=True, creationflags=CREATE_NO_WINDOW)
    else:
        try:
            os.kill(pid, 9)
        except Exception:
            pass


def run_process(args, cwd: Path, timeout: float, cancel: threading.Event, env=None, progress=None, shell_cmd: str | None = None) -> tuple[int, str]:
    """Runs a command, streams nothing, returns (exit_code, output). Kills the whole tree on timeout or Stop."""
    p = subprocess.Popen(args, cwd=str(cwd), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                         env=env, creationflags=CREATE_NO_WINDOW)
    chunks: list[bytes] = []
    reader = threading.Thread(target=lambda: chunks.extend(iter(lambda: p.stdout.read(4096), b"")), daemon=True)
    reader.start()
    start = time.time()
    while p.poll() is None:
        if cancel.is_set():
            kill_tree(p.pid)
            reader.join(2)
            raise InterruptedError("stopped by the user")
        if time.time() - start > timeout:
            kill_tree(p.pid)
            reader.join(2)
            out = b"".join(chunks).decode("utf-8", "replace")
            return -1, out + f"\n[timed out after {int(timeout)} s and was stopped; use a longer timeout_sec, or start_process for servers and games]"
        if progress and time.time() - start > 5:
            progress(f"Running {shell_cmd or args[0]} · {int(time.time() - start)} s")
        time.sleep(0.2)
    reader.join(5)
    return p.returncode, b"".join(chunks).decode("utf-8", "replace")


def powershell_args(command: str) -> list[str]:
    prefix = "[Console]::OutputEncoding=[Text.Encoding]::UTF8; $OutputEncoding=[Text.Encoding]::UTF8; $ProgressPreference='SilentlyContinue'; "
    return ["powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", prefix + command]


class Background:
    """Processes started with start_process (games, dev servers). Output goes to a log file."""
    def __init__(self):
        self.procs: dict[int, dict] = {}

    def start(self, command: str, cwd: Path, log_dir: Path) -> dict:
        log_dir.mkdir(parents=True, exist_ok=True)
        log = log_dir / f"process-{int(time.time() * 1000)}.log"
        f = open(log, "wb")
        p = subprocess.Popen(powershell_args(command), cwd=str(cwd), stdout=f, stderr=subprocess.STDOUT,
                             stdin=subprocess.DEVNULL, creationflags=CREATE_NO_WINDOW)
        info = {"pid": p.pid, "command": command, "log": log, "proc": p, "file": f, "started": time.time()}
        self.procs[p.pid] = info
        return info

    def status(self, pid: int, tail: int = 4000) -> str:
        info = self.procs.get(pid)
        if not info:
            return f"No process {pid} started by Mobile Agent."
        code = info["proc"].poll()
        try:
            text = info["log"].read_bytes()[-tail:].decode("utf-8", "replace")
        except Exception:
            text = ""
        state = "running" if code is None else f"exited with code {code}"
        return f"pid {pid}: {state} · {int(time.time() - info['started'])} s · log {info['log']}\n--- last output ---\n{text}"

    def stop(self, pid: int) -> str:
        info = self.procs.get(pid)
        if not info:
            return f"No process {pid} started by Mobile Agent."
        kill_tree(pid)
        try:
            info["file"].close()
        except Exception:
            pass
        return f"Stopped pid {pid}."

    def stop_all(self):
        for pid in list(self.procs):
            if self.procs[pid]["proc"].poll() is None:
                kill_tree(pid)


BACKGROUND = Background()

# ---------------- web ----------------

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130 Safari/537.36"


def http(url: str, method="GET", headers=None, body: bytes | None = None, timeout=30, limit=2_000_000):
    req = urllib.request.Request(url, data=body, method=method)
    req.add_header("User-Agent", UA)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, dict(r.headers), r.read(limit)
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers or {}), e.read(limit) if e.fp else b""


def html_to_text(s: str) -> str:
    s = re.sub(r"(?is)<(script|style|noscript|svg|head)\b.*?</\1>", " ", s)
    s = re.sub(r"(?i)<br\s*/?>|</(p|div|li|h[1-6]|tr|section|article)>", "\n", s)
    s = re.sub(r"(?i)<li\b[^>]*>", "\n- ", s)
    s = re.sub(r"<[^>]+>", " ", s)
    s = html.unescape(s)
    s = re.sub(r"[ \t\r\f\v]+", " ", s)
    s = re.sub(r"\n\s*\n\s*", "\n\n", s)
    return s.strip()


def web_search(q: str) -> list[tuple[str, str, str]]:
    code, _, body = http("https://html.duckduckgo.com/html/", "POST", {"Content-Type": "application/x-www-form-urlencoded"},
                         urllib.parse.urlencode({"q": q}).encode())
    text = body.decode("utf-8", "replace")
    out = []
    for m in re.finditer(r'<a[^>]+class="result__a"[^>]+href="([^"]+)"[^>]*>(.*?)</a>(.*?)(?=<a[^>]+class="result__a"|$)', text, re.S):
        href, title, rest = m.group(1), html_to_text(m.group(2)), m.group(3)
        if "uddg=" in href:
            href = urllib.parse.unquote(urllib.parse.parse_qs(urllib.parse.urlparse(href).query).get("uddg", [href])[0])
        sn = re.search(r'class="result__snippet"[^>]*>(.*?)</a>', rest, re.S)
        out.append((title, href, html_to_text(sn.group(1)) if sn else ""))
        if len(out) >= 10:
            break
    return out


# ---------------- tool implementations ----------------

def t_read_file(c: Ctx, a):
    p = c.path(a["path"])
    if not p.is_file():
        return f"Error: not a file: {p}"
    data = p.read_bytes()
    if b"\0" in data[:4000]:
        return f"{c.show(p)} is a binary file ({human(len(data))})."
    lines = data.decode("utf-8", "replace").splitlines()
    off = max(1, int(a.get("offset") or 1))
    lim = int(a.get("limit") or 2000)
    chunk = lines[off - 1: off - 1 + lim]
    body = "\n".join(f"{i:>5}  {l}" for i, l in enumerate(chunk, off))
    more = f"\n[{len(lines) - (off - 1 + len(chunk))} more lines: read with offset={off + len(chunk)}]" if off - 1 + len(chunk) < len(lines) else ""
    return clip(f"{c.show(p)} ({len(lines)} lines)\n{body}{more}", 60_000)


def t_write_file(c: Ctx, a):
    p = c.path(a["path"])
    note = c.checkpoint(p)
    p.parent.mkdir(parents=True, exist_ok=True)
    existed = p.exists()
    p.write_text(a.get("content", ""), "utf-8", newline="")
    return f"{'Overwrote' if existed else 'Created'} {c.show(p)} ({human(p.stat().st_size)}){note}"


def t_edit_file(c: Ctx, a):
    p = c.path(a["path"])
    if not p.is_file():
        return f"Error: not a file: {p}"
    text = p.read_text("utf-8", errors="replace")
    old, new = a["old_text"], a.get("new_text", "")
    n = text.count(old)
    if n == 0:
        # tolerate CRLF / LF differences
        alt = old.replace("\r\n", "\n").replace("\n", "\r\n") if "\r\n" in text else old.replace("\r\n", "\n")
        if alt != old and text.count(alt):
            old, new, n = alt, new.replace("\r\n", "\n").replace("\n", "\r\n") if "\r\n" in text else new, text.count(alt)
    if n == 0:
        return "Error: old_text not found. Read the file again and copy the exact text (spaces and line breaks matter)."
    if n > 1 and not a.get("replace_all"):
        return f"Error: old_text occurs {n} times. Include more surrounding lines to make it unique, or set replace_all."
    c.checkpoint(p)
    p.write_text(text.replace(old, new) if a.get("replace_all") else text.replace(old, new, 1), "utf-8", newline="")
    return f"Edited {c.show(p)} ({n if a.get('replace_all') else 1} replacement{'s' if n > 1 and a.get('replace_all') else ''})"


SKIP_DIRS = {".git", "node_modules", "__pycache__", ".gradle", "build", ".venv", "venv", "dist", ".idea"}


def t_list_dir(c: Ctx, a):
    root = c.path(a.get("path"))
    if not root.exists():
        return f"Error: not found: {root}"
    depth = max(1, min(int(a.get("depth") or 1), 5))
    out = []

    def walk(d: Path, lvl: int):
        try:
            items = sorted(d.iterdir(), key=lambda x: (x.is_file(), x.name.lower()))
        except PermissionError:
            out.append("  " * lvl + "[no access]")
            return
        for x in items:
            if len(out) > 800:
                return
            if x.is_dir():
                out.append("  " * lvl + x.name + "/")
                if lvl + 1 < depth and x.name not in SKIP_DIRS:
                    walk(x, lvl + 1)
            else:
                try:
                    out.append("  " * lvl + f"{x.name}  ({human(x.stat().st_size)})")
                except OSError:
                    out.append("  " * lvl + x.name)
    walk(root, 0)
    return f"{root}\n" + ("\n".join(out) or "(empty)") + ("\n[listing cut at 800 entries]" if len(out) > 800 else "")


def t_find_files(c: Ctx, a):
    root, pat = c.path(a.get("path")), a["pattern"]
    hits = []
    for dp, dns, fns in os.walk(root):
        dns[:] = [d for d in dns if d not in SKIP_DIRS]
        for f in fns:
            rel = os.path.relpath(os.path.join(dp, f), root).replace("\\", "/")
            if fnmatch.fnmatch(f, pat) or fnmatch.fnmatch(rel, pat):
                hits.append(rel)
                if len(hits) >= 300:
                    return "\n".join(hits) + "\n[first 300 matches]"
    return "\n".join(hits) or "No files match."


def t_search_files(c: Ctx, a):
    root = c.path(a.get("path"))
    try:
        rx = re.compile(a["pattern"], 0 if a.get("case_sensitive") else re.I)
    except re.error as e:
        return f"Error: bad regex: {e}"
    glob = a.get("glob") or "*"
    hits = []
    files = [root] if root.is_file() else None
    if files is None:
        files = []
        for dp, dns, fns in os.walk(root):
            dns[:] = [d for d in dns if d not in SKIP_DIRS]
            files += [Path(dp) / f for f in fns if fnmatch.fnmatch(f, glob)]
    for f in files:
        try:
            if f.stat().st_size > 3_000_000:
                continue
            for i, line in enumerate(f.read_text("utf-8", errors="ignore").splitlines(), 1):
                if rx.search(line):
                    hits.append(f"{c.show(f)}:{i}: {line.strip()[:240]}")
                    if len(hits) >= 200:
                        return "\n".join(hits) + "\n[first 200 matches]"
        except OSError:
            continue
    return "\n".join(hits) or "No matches."


def t_run_command(c: Ctx, a):
    cwd = c.path(a.get("cwd"))
    if not cwd.is_dir():
        return f"Error: cwd is not a folder: {cwd}"
    timeout = min(max(int(a.get("timeout_sec") or 120), 5), 3600)
    cmd = a["command"]
    shell = (a.get("shell") or "powershell").lower()
    args = ["cmd.exe", "/d", "/s", "/c", cmd] if shell == "cmd" else powershell_args(cmd)
    c.progress(f"$ {cmd[:80]}")
    from .buildenv import tool_env
    code, out = run_process(args, cwd, timeout, c.cancel, env=tool_env(), progress=c.progress, shell_cmd=cmd[:40])
    return f"exit code: {code}\n{clip(out.strip()) or '(no output)'}"


def t_start_process(c: Ctx, a):
    cwd = c.path(a.get("cwd"))
    info = BACKGROUND.start(a["command"], cwd, c.workspace / ".logs")
    time.sleep(min(max(float(a.get("wait_sec") or 3), 0), 30))
    return f"Started pid {info['pid']}. Check it with process_status(pid), stop it with stop_process(pid).\n" + BACKGROUND.status(info["pid"])


def t_process_status(c: Ctx, a):
    return BACKGROUND.status(int(a["pid"]))


def t_stop_process(c: Ctx, a):
    return BACKGROUND.stop(int(a["pid"]))


def t_fetch_url(c: Ctx, a):
    url = a["url"].strip()
    c.progress(f"Fetching {url[:60]}")
    code, headers, body = http(url)
    ctype = headers.get("Content-Type", headers.get("content-type", ""))
    text = body.decode("utf-8", "replace")
    if ("html" in ctype or text.lstrip().startswith("<")) and not a.get("raw"):
        text = html_to_text(text)
    return f"HTTP {code} {ctype}\n\n" + clip(text, 30_000)


def t_web_search(c: Ctx, a):
    c.progress(f"Searching: {a['query'][:60]}")
    hits = web_search(a["query"])
    if not hits:
        return "No results (or the search page changed). Try fetch_url on a known site."
    return "\n".join(f"{i}. {t}\n   {u}\n   {s}" for i, (t, u, s) in enumerate(hits, 1))


def t_http_request(c: Ctx, a):
    h = a.get("headers") or {}
    if isinstance(h, str):
        try:
            h = json.loads(h)
        except Exception:
            h = {}
    body = a.get("body")
    code, headers, data = http(a["url"], (a.get("method") or "GET").upper(), h, body.encode() if body else None)
    hs = "\n".join(f"{k}: {v}" for k, v in list(headers.items())[:30])
    return f"HTTP {code}\n{hs[:1500]}\n\n" + clip(data.decode("utf-8", "replace"), 25_000)


def t_download_file(c: Ctx, a):
    url = a["url"].strip()
    dest = c.path(a.get("path") or "downloads")
    if dest.is_dir() or not dest.suffix and (a.get("path") or "downloads").endswith(("/", "\\", "downloads")):
        dest.mkdir(parents=True, exist_ok=True)
        name = Path(urllib.parse.urlparse(url).path).name or "download"
        dest = dest / name
    note = c.checkpoint(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    done = 0
    with urllib.request.urlopen(req, timeout=60) as r, open(dest, "wb") as f:
        total = int(r.headers.get("Content-Length") or 0)
        while True:
            if c.cancel.is_set():
                raise InterruptedError("stopped by the user")
            b = r.read(256 * 1024)
            if not b:
                break
            f.write(b)
            done += len(b)
            c.progress(f"Downloading {human(done)}" + (f" of {human(total)}" if total else ""))
    return f"Downloaded {human(done)} to {c.show(dest)}{note}"


def t_extract_archive(c: Ctx, a):
    src = c.path(a["path"])
    dest = c.path(a.get("dest") or str(src.with_suffix("")))
    note = c.checkpoint(dest)
    dest.mkdir(parents=True, exist_ok=True)
    base = dest.resolve()
    if zipfile.is_zipfile(src):
        with zipfile.ZipFile(src) as z:
            for m in z.namelist():
                if not (base / m).resolve().is_relative_to(base):
                    return f"Error: unsafe path in archive: {m}"
            z.extractall(dest)
            n = len(z.namelist())
    elif tarfile.is_tarfile(src):
        with tarfile.open(src) as t:
            t.extractall(dest, filter="data")
            n = len(t.getnames())
    else:
        return "Error: not a zip or tar archive"
    return f"Extracted {n} entries to {c.show(dest)}{note}"


def t_open_path(c: Ctx, a):
    target = a["path"].strip()
    if re.match(r"^https?://", target):
        os.startfile(target)
        return f"Opened {target} in the browser."
    p = c.path(target)
    if not p.exists():
        return f"Error: not found: {p}"
    os.startfile(str(p))
    return f"Opened {p} with its default app."


def t_list_skills(c: Ctx, a):
    sk = c.skills.list()
    return "\n".join(f"- {s['name']}{'' if s['enabled'] else ' (disabled)'}: {s['description']}" for s in sk) or "No skills installed."


def t_read_skill(c: Ctx, a):
    s = c.skills.read(a["name"])
    return s or f"Error: no skill named '{a['name']}'. Use list_skills."


def t_create_skill(c: Ctx, a):
    path = c.skills.create(a["name"], a["description"], a["instructions"])
    return f"Saved skill to {path}. It is listed in your system prompt from the next task."


def t_update_plan(c: Ctx, a):
    items = a.get("items") or []
    if isinstance(items, str):
        try:
            items = json.loads(items)
        except Exception:
            items = [x.strip("- ").strip() for x in items.splitlines() if x.strip()]
    c.plan[:] = [str(x) for x in items]
    return "Plan:\n" + "\n".join(f"- {x}" for x in c.plan)


def t_delete_path(c: Ctx, a):
    p = c.path(a["path"])
    if not p.exists():
        return f"Error: not found: {p}"
    if p.resolve() in (c.workspace.resolve(), Path.home().resolve(), Path(p.anchor)):
        return "Error: refusing to delete that folder."
    note = c.checkpoint(p)
    # move to the Recycle Bin when possible (recoverable)
    try:
        r = subprocess.run(powershell_args(
            "Add-Type -AssemblyName Microsoft.VisualBasic; "
            f"[Microsoft.VisualBasic.FileIO.FileSystem]::{'DeleteDirectory' if p.is_dir() else 'DeleteFile'}("
            f"'{str(p)}', 'OnlyErrorDialogs', 'SendToRecycleBin')"), capture_output=True, creationflags=CREATE_NO_WINDOW, timeout=60)
        if r.returncode == 0 and not p.exists():
            return f"Moved {p} to the Recycle Bin.{note}"
    except Exception:
        pass
    shutil.rmtree(p) if p.is_dir() else p.unlink()
    return f"Deleted {p}.{note}"


def all_tools() -> list[Tool]:
    from . import buildtools, controltools
    S, I, B, O, A = "string", "integer", "boolean", "object", "array"
    tools = [
        Tool("read_file", "Read a text file with line numbers. Large files: use offset/limit.",
             [Param("path", S, "File path (relative to the workspace or absolute)"), Param("offset", I, "First line (default 1)", False),
              Param("limit", I, "Max lines (default 2000)", False)], READ, t_read_file),
        Tool("write_file", "Create or overwrite a text file with the complete content.",
             [Param("path", S, "File path"), Param("content", S, "Full file content")], WRITE, t_write_file),
        Tool("edit_file", "Replace exact text in a file (small precise edits). old_text must match exactly once unless replace_all.",
             [Param("path", S, "File path"), Param("old_text", S, "Exact text to replace"), Param("new_text", S, "Replacement"),
              Param("replace_all", B, "Replace every occurrence", False)], WRITE, t_edit_file),
        Tool("list_dir", "List a folder (depth 1-5).", [Param("path", S, "Folder (default workspace)", False), Param("depth", I, "Levels (default 1)", False)], READ, t_list_dir),
        Tool("find_files", "Find files by name pattern (glob like *.py or src/**/*.java).",
             [Param("pattern", S, "Glob pattern"), Param("path", S, "Folder to search (default workspace)", False)], READ, t_find_files),
        Tool("search_files", "Search file contents with a regex. Returns path:line: text.",
             [Param("pattern", S, "Regular expression"), Param("path", S, "Folder or file (default workspace)", False),
              Param("glob", S, "Only files matching this name pattern, e.g. *.java", False), Param("case_sensitive", B, "Default false", False)], READ, t_search_files),
        Tool("delete_path", "Delete a file or folder (moved to the Recycle Bin when possible).", [Param("path", S, "Path")], RISKY, t_delete_path),
        Tool("run_command", "Run a command on this Windows PC and wait for it (PowerShell by default; shell=cmd for cmd.exe). Returns exit code and output. "
             "The Android SDK, JDK and Python found by android_doctor / game_doctor are on PATH. For games, servers and anything that keeps running use start_process.",
             [Param("command", S, "Command line"), Param("cwd", S, "Working folder (default workspace)", False),
              Param("timeout_sec", I, "Max seconds (default 120, max 3600)", False), Param("shell", S, "powershell or cmd", False)], RISKY, t_run_command),
        Tool("start_process", "Start a long-running command in the background (a game window, a dev server). Output goes to a log; returns the pid and first output.",
             [Param("command", S, "PowerShell command line"), Param("cwd", S, "Working folder", False), Param("wait_sec", I, "Seconds to wait before reporting (default 3)", False)], RISKY, t_start_process),
        Tool("process_status", "Show whether a background process still runs, and its latest output.", [Param("pid", I, "Process id from start_process")], READ, t_process_status),
        Tool("stop_process", "Stop a background process (and its children).", [Param("pid", I, "Process id")], WRITE, t_stop_process),
        Tool("web_search", "Search the web (DuckDuckGo). Returns titles, URLs and snippets. Follow up with fetch_url.", [Param("query", S, "Search query")], READ, t_web_search, True),
        Tool("fetch_url", "Fetch a web page or API and return its readable text (HTML converted to text). Max ~30k chars.",
             [Param("url", S, "http(s) URL"), Param("raw", B, "Return raw HTML/JSON", False)], READ, t_fetch_url, True),
        Tool("http_request", "Send any HTTP request with optional headers and body.",
             [Param("url", S, "URL"), Param("method", S, "GET, POST, PUT, PATCH, DELETE", False), Param("headers", O, "Header map", False),
              Param("body", S, "Request body", False)], WRITE, t_http_request, True),
        Tool("download_file", "Download a URL to a file or folder.", [Param("url", S, "URL"), Param("path", S, "Destination (default downloads/)", False)], WRITE, t_download_file),
        Tool("extract_archive", "Extract a .zip or .tar(.gz) archive.", [Param("path", S, "Archive"), Param("dest", S, "Destination folder", False)], WRITE, t_extract_archive),
        Tool("open_path", "Open a file, folder or URL with its default Windows app (show the user a result).", [Param("path", S, "File, folder or URL")], WRITE, t_open_path),
        Tool("list_skills", "List installed skills with descriptions.", [], READ, t_list_skills),
        Tool("read_skill", "Load a skill's full instructions (SKILL.md). Do this before starting a task a skill covers.", [Param("name", S, "Skill name")], READ, t_read_skill),
        Tool("create_skill", "Save a reusable procedure as a new skill.",
             [Param("name", S, "short-kebab-name"), Param("description", S, "When to use it"), Param("instructions", S, "Step-by-step markdown")], WRITE, t_create_skill),
        Tool("update_plan", "Show the user your checklist for a multi-step task. Send the whole list each time; mark finished items with [x].",
             [Param("items", A, "Checklist items, e.g. [\"[x] Read the code\", \"[ ] Fix the bug\"]")], READ, t_update_plan),
    ]
    return tools + buildtools.tools() + controltools.tools()
