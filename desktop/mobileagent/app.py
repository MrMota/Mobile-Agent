"""Mobile Agent desktop: a local web server for the UI (127.0.0.1 only, per-launch token) in a native window."""
from __future__ import annotations

import json
import mimetypes
import os
import secrets
import socket
import sys
import threading
import traceback
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import base64
import re

from . import buildenv as be
from . import buildtools
from . import comfy
from . import mcp as mcpmod
from .agent import Agent
from .config import APP_NAME, DATA_DIR, SHOTS_DIR, VERSION, Settings, resource_dir
from .skills import Skills
from .tools import BACKGROUND, Ctx

UI = resource_dir() / "ui"
TOKEN = secrets.token_urlsafe(24)

MAX_ATTACH = 512 * 1024 * 1024
settings = Settings()
skills = Skills(settings)
mcp = mcpmod.McpManager(on_change=lambda: agent.bump())
studio = comfy.Studio(settings, on_change=lambda: agent.bump())


def extra_tools():
    out = mcpmod.tools(mcp) + mcp.agent_tools(lambda: settings.workspace)
    if settings.get("comfy_enabled"):
        out += comfy.tools()
    return out


agent = Agent(settings, skills, extra_tools=extra_tools)
setup_job = {"kind": "", "running": False, "log": "", "status": ""}


def list_dir(rel: str) -> dict:
    root = settings.workspace.resolve()
    p = (root / (rel or "")).resolve()
    if not p.is_relative_to(root) or not p.is_dir():
        p = root
    items = []
    for x in sorted(p.iterdir(), key=lambda x: (x.is_file(), x.name.lower())):
        if x.name.startswith(".") and x.name not in (".logs",):
            continue
        try:
            st = x.stat()
        except OSError:
            continue
        items.append({"name": x.name, "dir": x.is_dir(), "size": st.st_size, "mtime": st.st_mtime,
                      "path": x.relative_to(root).as_posix()})
    return {"root": str(root), "path": "" if p == root else p.relative_to(root).as_posix(), "items": items}


def media(limit=300) -> list[dict]:
    root = settings.workspace.resolve()
    exts = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".mp4", ".webm", ".mov"}
    out = []
    for dp, dns, fns in os.walk(root):
        dns[:] = [d for d in dns if d not in {".git", "node_modules", "build", ".venv", "venv", "__pycache__", ".gradle", "skills"}]
        for f in fns:
            if Path(f).suffix.lower() in exts:
                fp = Path(dp) / f
                try:
                    out.append({"path": fp.relative_to(root).as_posix(), "name": f, "mtime": fp.stat().st_mtime,
                                "video": fp.suffix.lower() in {".mp4", ".webm", ".mov"}})
                except OSError:
                    pass
    return sorted(out, key=lambda m: m["mtime"], reverse=True)[:limit]


def build_status() -> dict:
    be.refresh()
    a = buildtools.android_status()
    g = buildtools.games_status()
    conv = lambda st: {"ready": st["ready"], "items": [{"name": n, "ok": ok, "detail": d} for n, ok, d in st["items"]]}
    return {"android": conv(a), "games": conv(g), "job": setup_job}


def run_setup(kind: str):
    if setup_job["running"]:
        return
    setup_job.update(kind=kind, running=True, log="", status="Starting")

    def prog(s):
        setup_job["status"] = s
        agent.bump()

    def work():
        c = Ctx(settings.workspace, settings, skills, progress=prog)
        try:
            setup_job["log"] = buildtools.setup_android(c) if kind == "android" else buildtools.setup_games_full(c)
        except Exception as e:
            setup_job["log"] = f"Setup failed: {type(e).__name__}: {e}\n{traceback.format_exc()[-1500:]}"
        setup_job.update(running=False, status="Done")
        be.refresh()
        agent.bump()
    threading.Thread(target=work, daemon=True).start()


class Handler(BaseHTTPRequestHandler):
    server_version = "MobileAgent"

    def log_message(self, *a):
        pass

    def _host_ok(self) -> bool:
        host = (self.headers.get("Host") or "").split(":")[0]
        return host in ("127.0.0.1", "localhost")

    def _authed(self, query) -> bool:
        t = self.headers.get("X-Token") or (query.get("t") or [""])[0]
        return secrets.compare_digest(t, TOKEN)

    def _send(self, code: int, body: bytes, ctype="application/json; charset=utf-8", extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj, default=str).encode("utf-8"))

    def _body(self) -> dict:
        n = int(self.headers.get("Content-Length") or 0)
        if not n:
            return {}
        try:
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception:
            return {}

    def do_GET(self):
        if not self._host_ok():
            return self._send(403, b"forbidden", "text/plain")
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if not u.path.startswith("/api/"):
            rel = u.path.lstrip("/") or "index.html"
            f = (UI / rel).resolve()
            if not f.is_relative_to(UI.resolve()) or not f.is_file():
                return self._send(404, b"not found", "text/plain")
            ctype = mimetypes.guess_type(f.name)[0] or "application/octet-stream"
            if ctype.startswith("text/") or ctype in ("application/javascript",):
                ctype += "; charset=utf-8"
            return self._send(200, f.read_bytes(), ctype, {"Content-Security-Policy": "default-src 'self'; img-src 'self' data: blob:; media-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'"})
        if not self._authed(q):
            return self._send(403, b'{"error":"bad token"}')
        try:
            self.api_get(u.path, q)
        except Exception as e:
            self._json({"error": f"{type(e).__name__}: {e}"}, 500)

    def do_POST(self):
        if not self._host_ok():
            return self._send(403, b"forbidden", "text/plain")
        u = urllib.parse.urlparse(self.path)
        if not self._authed({}):
            return self._send(403, b'{"error":"bad token"}')
        try:
            if u.path == "/api/attach":
                return self.attach(urllib.parse.parse_qs(u.query))
            self.api_post(u.path, self._body())
        except Exception as e:
            self._json({"error": f"{type(e).__name__}: {e}"}, 500)

    def attach(self, q):
        """Chat attachment: the raw file bytes are the request body; saved to <workspace>/inbox."""
        n = int(self.headers.get("Content-Length") or 0)
        if n > MAX_ATTACH:
            self.close_connection = True
            return self._json({"ok": False, "error": f"Files up to {MAX_ATTACH // (1024 * 1024)} MB can be attached."})
        raw = Path((q.get("name") or ["file"])[0]).name
        name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", raw).strip(" .")[:120] or "file"
        inbox = settings.workspace / "inbox"
        inbox.mkdir(parents=True, exist_ok=True)
        dest, i = inbox / name, 1
        while dest.exists():
            dest = inbox / f"{Path(name).stem} ({i}){Path(name).suffix}"
            i += 1
        left = n
        with open(dest, "wb") as f:
            while left > 0:
                b = self.rfile.read(min(1 << 20, left))
                if not b:
                    break
                f.write(b)
                left -= len(b)
        if left:
            dest.unlink(missing_ok=True)
            return self._json({"ok": False, "error": "The upload was cut off."})
        return self._json({"ok": True, "path": dest.relative_to(settings.workspace).as_posix(), "size": n})

    def api_get(self, path, q):
        if path == "/api/state":
            v = int((q.get("v") or ["-1"])[0])
            snap = agent.wait(v, 25) if v >= 0 else agent.snapshot()
            snap["setup"] = setup_job
            snap["studio"] = studio.state(settings.workspace)
            return self._json(snap)
        if path == "/api/settings":
            return self._json({"settings": settings.public(), "models": agent.models, "connection": agent.connection,
                               "version": VERSION, "data_dir": str(DATA_DIR)})
        if path == "/api/skills":
            return self._json({"skills": skills.list(), "dir": str(skills.dir)})
        if path == "/api/files":
            return self._json(list_dir((q.get("path") or [""])[0]))
        if path == "/api/media":
            return self._json({"items": media()})
        if path == "/api/buildtools":
            return self._json(build_status())
        if path == "/api/comfy":
            ws = settings.workspace
            try:
                wfs = comfy.list_workflows(ws)
            except Exception:
                wfs = []
            return self._json({"url": settings.get("comfy_url"), "enabled": bool(settings.get("comfy_enabled")),
                               "workflows": wfs, "studio": studio.state(ws), "media": media(60)})
        if path == "/api/mcp":
            return self._json({"servers": mcp.public()})
        if path == "/api/shot":
            name = (q.get("name") or [""])[0]
            f = (SHOTS_DIR / name).resolve()
            if not name.endswith(".png") or not f.is_relative_to(SHOTS_DIR.resolve()) or not f.is_file():
                return self._send(404, b"not found", "text/plain")
            return self._send(200, f.read_bytes(), "image/png")
        if path == "/api/file":
            root = settings.workspace.resolve()
            f = (root / (q.get("path") or [""])[0]).resolve()
            if not f.is_relative_to(root) or not f.is_file():
                return self._send(404, b"not found", "text/plain")
            ctype = mimetypes.guess_type(f.name)[0] or "application/octet-stream"
            if not ctype.startswith(("image/", "video/")):
                return self._send(415, b"only images and videos", "text/plain")
            return self._send(200, f.read_bytes(), ctype)
        self._json({"error": "unknown"}, 404)

    def api_post(self, path, b):
        if path == "/api/send":
            return self._json({"ok": agent.send(b.get("text", ""))})
        if path == "/api/stop":
            agent.stop()
            return self._json({"ok": True})
        if path == "/api/continue":
            agent.continue_run()
            return self._json({"ok": True})
        if path == "/api/decide":
            agent.decide(b.get("decision", "deny"))
            return self._json({"ok": True})
        if path == "/api/new":
            agent.new_chat()
            return self._json({"ok": True})
        if path == "/api/open":
            agent.open_chat(b.get("id", ""))
            return self._json({"ok": True})
        if path == "/api/delete":
            agent.delete_chat(b.get("id", ""))
            return self._json({"ok": True})
        if path == "/api/settings":
            ch = dict(b.get("changes") or {})
            if not ch.get("openai_key"):
                ch.pop("openai_key", None)
            if ch.pop("clear_openai_key", False):
                ch["openai_key"] = ""
            reconnect = any(k in ch for k in ("backend", "ollama_url", "openai_url", "openai_key"))
            settings.update(ch)
            if reconnect:
                threading.Thread(target=agent.refresh_models, daemon=True).start()
            return self._json({"ok": True, "settings": settings.public()})
        if path == "/api/undo":
            err = agent.undo_from(str(b.get("id", "")))
            return self._json({"ok": not err, "error": err})
        if path == "/api/comfy/settings":
            ch = {}
            if "url" in b:
                ch["comfy_url"] = comfy.normalize_url(str(b["url"]))
            if "enabled" in b:
                ch["comfy_enabled"] = bool(b["enabled"])
            settings.update(ch)
            agent.refresh_tools()
            agent.bump()
            return self._json({"ok": True, "url": settings.get("comfy_url")})
        if path == "/api/comfy/test":
            url = settings.get("comfy_url") or ""
            try:
                st = comfy.ComfyClient(url).system_stats()
                ver = (st.get("system") or {}).get("comfyui_version", "")
                gpu = ((st.get("devices") or [{}])[0].get("name") or "").split(" : ")[0]
                return self._json({"ok": True, "detail": " · ".join(x for x in (f"ComfyUI {ver}".strip(), gpu) if x)})
            except Exception as e:
                return self._json({"ok": False, "detail": f"Not reachable: {e}"})
        if path == "/api/comfy/import":
            try:
                n = comfy.import_workflow(settings.workspace, str(b.get("text", "")), str(b.get("name") or "workflow"))
                return self._json({"ok": True, "name": n})
            except Exception as e:
                return self._json({"ok": False, "error": str(e)})
        if path == "/api/studio/image":
            err = studio.start("image", {"model": b.get("model", "krea2"), "prompt": str(b.get("prompt", "")).strip(),
                                         "aspect_ratio": b.get("aspect_ratio", "1:1"), "expand_prompt": bool(b.get("expand_prompt"))})
            return self._json({"ok": not err, "error": err})
        if path == "/api/studio/video":
            img = (settings.workspace / str(b.get("image", ""))).resolve()
            if not img.is_relative_to(settings.workspace.resolve()) or not img.is_file():
                return self._json({"ok": False, "error": "Choose a first-frame image"})
            err = studio.start("video", {"image": str(img), "prompt": str(b.get("prompt", "")).strip(), "seconds": b.get("seconds", 5),
                                         "aspect_ratio": b.get("aspect_ratio", "1:1"), "fast": bool(b.get("fast", True))})
            return self._json({"ok": not err, "error": err})
        if path == "/api/studio/cancel":
            studio.cancel()
            return self._json({"ok": True})
        if path == "/api/upload":
            name = re.sub(r"[^A-Za-z0-9._ -]", "_", str(b.get("name") or "image.png"))[:80] or "image.png"
            if Path(name).suffix.lower() not in {".png", ".jpg", ".jpeg", ".webp", ".bmp", ".gif"}:
                return self._json({"ok": False, "error": "Only images can be uploaded"})
            d = comfy.input_dir(settings.workspace)
            dest, n = d / name, 1
            while dest.exists():
                dest = d / f"{Path(name).stem}_{n}{Path(name).suffix}"
                n += 1
            dest.write_bytes(base64.b64decode(str(b.get("data", "")).split(",")[-1]))
            return self._json({"ok": True, "path": dest.relative_to(settings.workspace.resolve()).as_posix()})
        if path == "/api/mcp/save":
            old = mcp.find(str(b.get("id") or "")) if b.get("id") else None
            headers = {}
            h = str(b.get("header") or "")
            if ":" in h:
                k, v = h.split(":", 1)
                headers[k.strip()] = v.strip()
                if v.strip() == "•••" and old:
                    headers[k.strip()] = (old.get("headers") or {}).get(k.strip(), "")
            elif old and not h:
                headers = {}
            env = {}
            for line in str(b.get("env") or "").splitlines():
                if "=" in line:
                    k, v = line.split("=", 1)
                    env[k.strip()] = v.strip()
            try:
                cfg = mcp.upsert({"id": b.get("id") or None, "name": str(b.get("name", "")), "url": str(b.get("url", "")),
                                  "command": str(b.get("command", "")), "cwd": str(b.get("cwd", "")), "headers": headers, "env": env})
            except Exception as e:
                return self._json({"ok": False, "error": str(e)})
            threading.Thread(target=mcp.connect, args=(cfg,), daemon=True).start()
            return self._json({"ok": True, "id": cfg["id"]})
        if path == "/api/mcp/toggle":
            mcp.set_enabled(str(b.get("id")), bool(b.get("enabled")))
            s = mcp.find(str(b.get("id")))
            if s and b.get("enabled"):
                threading.Thread(target=mcp.connect, args=(s,), daemon=True).start()
            return self._json({"ok": True})
        if path == "/api/mcp/connect":
            targets = [mcp.find(str(b["id"]))] if b.get("id") else [s for s in mcp.servers if s.get("enabled", True)]
            for s in targets:
                if s:
                    threading.Thread(target=mcp.connect, args=(s,), daemon=True).start()
            return self._json({"ok": True})
        if path == "/api/mcp/remove":
            mcp.remove(str(b.get("id")))
            return self._json({"ok": True})
        if path == "/api/refresh_models":
            threading.Thread(target=agent.refresh_models, daemon=True).start()
            return self._json({"ok": True})
        if path == "/api/skills/toggle":
            dis = set(settings.get("disabled_skills") or [])
            (dis.discard if b.get("enabled") else dis.add)(b.get("name", ""))
            settings.update({"disabled_skills": sorted(dis)})
            return self._json({"ok": True})
        if path == "/api/open_path":
            root = settings.workspace.resolve()
            target = (root / (b.get("path") or "")).resolve()
            if target.is_relative_to(root) and target.exists():
                if b.get("reveal") and target.is_file():
                    import subprocess
                    subprocess.Popen(["explorer", "/select,", str(target)])
                else:
                    os.startfile(str(target))
                return self._json({"ok": True})
            return self._json({"ok": False}, 404)
        if path == "/api/setup":
            run_setup("android" if b.get("kind") == "android" else "games")
            return self._json({"ok": True})
        self._json({"error": "unknown"}, 404)


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def start_server(port: int | None = None) -> tuple[ThreadingHTTPServer, str]:
    port = port or free_port()
    srv = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, f"http://127.0.0.1:{port}/index.html?t={TOKEN}"


def main():
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    skills.ensure_bundled()
    threading.Thread(target=agent.refresh_models, daemon=True).start()
    threading.Thread(target=mcp.connect_all, daemon=True).start()
    port = int(os.environ["MA_PORT"]) if os.environ.get("MA_PORT") else None
    srv, url = start_server(port)
    if "--server" in sys.argv:  # headless (testing): print the URL and keep serving
        if sys.stdout:
            print(url, flush=True)
        (DATA_DIR / "server-url.txt").write_text(url, "utf-8")
        threading.Event().wait()
        return
    import webview
    window = webview.create_window(APP_NAME, url, width=1280, height=860, min_size=(820, 560), background_color="#0B0D14",
                                   text_select=True)
    try:
        webview.start(private_mode=False, storage_path=str(DATA_DIR / "webview"))
    finally:
        BACKGROUND.stop_all()
        mcp.close_all()
        agent.stop()
        srv.shutdown()


if __name__ == "__main__":
    main()
