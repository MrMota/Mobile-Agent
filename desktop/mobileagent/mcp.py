"""MCP (Model Context Protocol) servers: their tools become agent tools named mcp_<server>__<tool>.

Transports:
  * Streamable HTTP (POST JSON-RPC, JSON or SSE replies, Mcp-Session-Id), URLs usually ending in /mcp
  * the older HTTP+SSE transport, URLs ending in /sse
  * stdio: a local command (e.g. `npx -y @modelcontextprotocol/server-filesystem C:\\docs` or `python server.py`),
    newline-delimited JSON-RPC over stdin/stdout. This is how most desktop MCP servers run.
A port of the phone app's McpClient / McpManager / McpTools, plus stdio.
"""
from __future__ import annotations

import base64
import json
import os
import queue
import re
import shlex
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

from . import buildenv as be
from .config import DATA_DIR, VERSION, resource_dir
from .tools import CREATE_NO_WINDOW, READ, RISKY, WRITE, Ctx, Param, Tool, clip

SERVERS_FILE = DATA_DIR / "mcp_servers.json"
PROTOCOL = "2025-06-18"


class McpError(Exception):
    pass


def slug(s: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", s.lower()).strip("-") or "server"


# ---------------- transports ----------------

class HttpTransport:
    def __init__(self, url: str, headers: dict):
        self.url, self.headers = url, headers
        self.session: str | None = None
        self.protocol = PROTOCOL
        self.initialized = False

    def _post(self, msg: dict, timeout: float) -> dict | None:
        req = urllib.request.Request(self.url, data=json.dumps(msg).encode("utf-8"), method="POST")
        req.add_header("Content-Type", "application/json")
        req.add_header("Accept", "application/json, text/event-stream")
        if self.initialized or msg.get("method") == "notifications/initialized":
            req.add_header("MCP-Protocol-Version", self.protocol)
        if self.session:
            req.add_header("Mcp-Session-Id", self.session)
        for k, v in self.headers.items():
            if k.strip():
                req.add_header(k, v)
        try:
            resp = urllib.request.urlopen(req, timeout=timeout)
        except urllib.error.HTTPError as e:
            if e.code == 404 and self.session and msg.get("method") != "initialize":
                raise _SessionExpired()
            body = ""
            try:
                body = e.read().decode("utf-8", "replace")[:400]
            except Exception:
                pass
            raise McpError(f"HTTP {e.code}{': ' + body if body else ''}") from None
        except (urllib.error.URLError, OSError) as e:
            raise McpError(f"Cannot reach {self.url}: {getattr(e, 'reason', e)}") from None
        with resp:
            sid = resp.headers.get("Mcp-Session-Id")
            if sid:
                self.session = sid
            if resp.status in (202, 204) or "id" not in msg:
                return None
            ctype = resp.headers.get("Content-Type", "")
            if "text/event-stream" in ctype:
                data: list[str] = []
                for raw in resp:
                    line = raw.decode("utf-8", "replace").rstrip("\r\n")
                    if line.startswith("data:"):
                        data.append(line[5:].lstrip())
                    elif not line and data:
                        try:
                            o = json.loads("\n".join(data))
                        except ValueError:
                            o = None
                        data = []
                        if isinstance(o, dict) and o.get("id") == msg["id"] and ("result" in o or "error" in o):
                            return o
                return None
            text = resp.read().decode("utf-8", "replace").strip()
            if not text:
                return None
            o = json.loads(text)
            if isinstance(o, list):
                return next((x for x in o if isinstance(x, dict) and x.get("id") == msg["id"]), None)
            return o

    def request(self, msg: dict, timeout: float) -> dict | None:
        return self._post(msg, timeout)

    def notify(self, msg: dict):
        try:
            self._post(msg, 15)
        except Exception:
            pass

    def close(self):
        self.session = None


class _SessionExpired(Exception):
    pass


class SseTransport:
    """Older HTTP+SSE transport: GET the /sse stream, it names an endpoint to POST messages to."""

    def __init__(self, url: str, headers: dict):
        self.url, self.headers = url, headers
        self.endpoint: str | None = None
        self.ready = threading.Event()
        self.pending: dict = {}
        self.alive = True
        self.error = ""
        self.resp = None
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        try:
            req = urllib.request.Request(self.url, headers={"Accept": "text/event-stream", **{k: v for k, v in self.headers.items() if k.strip()}})
            self.resp = urllib.request.urlopen(req, timeout=60 * 60 * 24)
            event, data = "message", []
            for raw in self.resp:
                if not self.alive:
                    break
                line = raw.decode("utf-8", "replace").rstrip("\r\n")
                if line.startswith("event:"):
                    event = line[6:].strip()
                elif line.startswith("data:"):
                    data.append(line[5:].lstrip())
                elif not line:
                    d = "\n".join(data).strip()
                    data = []
                    if event == "endpoint" and d:
                        self.endpoint = urllib.parse.urljoin(self.url, d)
                        self.ready.set()
                    elif d:
                        try:
                            o = json.loads(d)
                            q = self.pending.pop(o.get("id"), None)
                            if q:
                                q.put(o)
                        except ValueError:
                            pass
                    event = "message"
        except Exception as e:
            self.error = str(e)
        finally:
            self.alive = False
            self.ready.set()
            for q in list(self.pending.values()):
                q.put({"error": {"message": self.error or "SSE stream closed", "code": -1}})

    def _send(self, msg: dict):
        if not self.ready.wait(20) or not self.endpoint:
            raise McpError(f"SSE server did not send its message endpoint: {self.error or 'timeout'}")
        req = urllib.request.Request(self.endpoint, data=json.dumps(msg).encode("utf-8"), method="POST",
                                     headers={"Content-Type": "application/json", **{k: v for k, v in self.headers.items() if k.strip()}})
        try:
            urllib.request.urlopen(req, timeout=30).close()
        except Exception as e:
            raise McpError(f"Posting to the SSE endpoint failed: {e}") from None

    def request(self, msg: dict, timeout: float) -> dict | None:
        q: queue.Queue = queue.Queue()
        self.pending[msg["id"]] = q
        self._send(msg)
        try:
            return q.get(timeout=timeout)
        except queue.Empty:
            self.pending.pop(msg["id"], None)
            raise McpError(f"Timed out after {int(timeout)} s") from None

    def notify(self, msg: dict):
        try:
            self._send(msg)
        except Exception:
            pass

    def close(self):
        self.alive = False
        try:
            if self.resp:
                self.resp.close()
        except Exception:
            pass


class StdioTransport:
    """A local MCP server process: JSON-RPC lines on stdin/stdout. stderr goes to a log file."""

    def __init__(self, command: str, cwd: str, env: dict, log: Path):
        args = command if os.name == "nt" else shlex.split(command)
        log.parent.mkdir(parents=True, exist_ok=True)
        self.log = log
        self.errf = open(log, "ab")
        full_env = be.clean_env()
        full_env.update({k: str(v) for k, v in (env or {}).items()})
        try:
            self.proc = subprocess.Popen(args, cwd=cwd or None, env=full_env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                         stderr=self.errf, shell=os.name == "nt", creationflags=CREATE_NO_WINDOW)
        except OSError as e:
            raise McpError(f"Could not start '{command}': {e}") from None
        self.pending: dict = {}
        self.lock = threading.Lock()
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for raw in self.proc.stdout:
            line = raw.decode("utf-8", "replace").strip()
            if not line.startswith("{"):
                continue
            try:
                o = json.loads(line)
            except ValueError:
                continue
            q = self.pending.pop(o.get("id"), None) if isinstance(o, dict) else None
            if q:
                q.put(o)
        try:
            code = self.proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            code = "still running, stdout closed"
        for q in list(self.pending.values()):
            q.put({"error": {"message": f"the server process exited (code {code}). Log: {self.log}\n{self.tail()}", "code": -1}})

    def tail(self) -> str:
        try:
            return self.log.read_bytes()[-1200:].decode("utf-8", "replace")
        except OSError:
            return ""

    def _write(self, msg: dict):
        if self.proc.poll() is not None:
            raise McpError(f"The server process exited (code {self.proc.returncode}). Log: {self.log}\n{self.tail()}")
        with self.lock:
            self.proc.stdin.write((json.dumps(msg) + "\n").encode("utf-8"))
            self.proc.stdin.flush()

    def request(self, msg: dict, timeout: float) -> dict | None:
        q: queue.Queue = queue.Queue()
        self.pending[msg["id"]] = q
        self._write(msg)
        try:
            return q.get(timeout=timeout)
        except queue.Empty:
            self.pending.pop(msg["id"], None)
            raise McpError(f"Timed out after {int(timeout)} s") from None

    def notify(self, msg: dict):
        try:
            self._write(msg)
        except Exception:
            pass

    def close(self):
        try:
            if self.proc.poll() is None:
                subprocess.run(["taskkill", "/F", "/T", "/PID", str(self.proc.pid)], capture_output=True,
                               creationflags=CREATE_NO_WINDOW) if os.name == "nt" else self.proc.kill()
        except Exception:
            pass
        try:
            self.errf.close()
        except Exception:
            pass


# ---------------- client ----------------

class McpClient:
    def __init__(self, cfg: dict):
        self.cfg = cfg
        self.ids = 1
        self.t = None
        self.server_name = ""
        self.lock = threading.RLock()
        self._init = False

    def _transport(self):
        if self.t is None:
            c = self.cfg
            if c.get("command"):
                self.t = StdioTransport(c["command"], c.get("cwd", ""), c.get("env") or {}, DATA_DIR / "mcp-logs" / f"{slug(c['name'])}.log")
            elif c.get("url", "").rstrip("/").endswith("/sse"):
                self.t = SseTransport(c["url"], c.get("headers") or {})
            else:
                self.t = HttpTransport(c["url"], c.get("headers") or {})
        return self.t

    def _request(self, method: str, params: dict, timeout: float) -> dict:
        with self.lock:
            mid = self.ids
            self.ids += 1
        msg = {"jsonrpc": "2.0", "id": mid, "method": method, "params": params}
        t = self._transport()
        try:
            reply = t.request(msg, timeout)
        except _SessionExpired:
            self.close()
            self.ensure_init()
            reply = self._transport().request(msg, timeout)
        if reply is None:
            raise McpError(f"No reply to {method}")
        if reply.get("error"):
            e = reply["error"]
            raise McpError(f"{e.get('message', 'error')} (code {e.get('code')})")
        return reply.get("result") or {}

    def ensure_init(self):
        t = self._transport()
        if getattr(t, "initialized", False) or getattr(self, "_init", False):
            return
        res = self._request("initialize", {"protocolVersion": PROTOCOL, "capabilities": {},
                                           "clientInfo": {"name": "Mobile Agent desktop", "version": VERSION}}, 60)
        if isinstance(t, HttpTransport):
            t.protocol = res.get("protocolVersion", PROTOCOL)
            t.initialized = True
        self._init = True
        self.server_name = (res.get("serverInfo") or {}).get("name", "")
        t.notify({"jsonrpc": "2.0", "method": "notifications/initialized"})

    def list_tools(self) -> list[dict]:
        self.ensure_init()
        out, cursor = [], None
        for _ in range(20):
            res = self._request("tools/list", {"cursor": cursor} if cursor else {}, 60)
            for t in res.get("tools") or []:
                out.append({"name": t.get("name", ""), "description": t.get("description") or t.get("title") or "",
                            "schema": t.get("inputSchema") or {"type": "object", "properties": {}},
                            "read_only": bool((t.get("annotations") or {}).get("readOnlyHint"))})
            cursor = res.get("nextCursor")
            if not cursor:
                break
        return out

    def call(self, name: str, args: dict, timeout: float = 600) -> tuple[str, list[tuple[str, str]], bool]:
        self.ensure_init()
        res = self._request("tools/call", {"name": name, "arguments": args}, timeout)
        texts, images = [], []
        for c in res.get("content") or []:
            typ = c.get("type")
            if typ == "text":
                texts.append(c.get("text", ""))
            elif typ == "image":
                images.append((c.get("mimeType", "image/png"), c.get("data", "")))
            elif typ == "resource":
                r = c.get("resource") or {}
                texts.append(f"[resource {r.get('uri')}]\n{r.get('text', '')}")
            elif typ == "resource_link":
                texts.append(f"[link] {c.get('name')} {c.get('uri')}")
            else:
                texts.append(json.dumps(c))
        if not texts and res.get("structuredContent") is not None:
            texts.append(json.dumps(res["structuredContent"], indent=2))
        return "\n".join(texts), images, bool(res.get("isError"))

    def close(self):
        if self.t:
            self.t.close()
        self.t = None
        self._init = False


# ---------------- manager ----------------

class McpManager:
    def __init__(self, on_change=lambda: None):
        self.on_change = on_change
        self.clients: dict[str, McpClient] = {}
        self.status: dict[str, dict] = {}     # id -> {"state": idle|connecting|ok|error, "message", "tools"}
        self.lock = threading.RLock()
        self.servers = self._load()

    def _load(self) -> list[dict]:
        try:
            data = json.loads(SERVERS_FILE.read_text("utf-8"))
            return [s for s in data if isinstance(s, dict) and s.get("name")]
        except Exception:
            return []

    def _save(self):
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        tmp = SERVERS_FILE.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.servers, indent=2), "utf-8")
        tmp.replace(SERVERS_FILE)
        self.on_change()

    def find(self, q: str) -> dict | None:
        q = q.strip()
        return next((s for s in self.servers if s["id"] == q or s["name"].lower() == q.lower() or slug(s["name"]) == slug(q)), None)

    def upsert(self, cfg: dict) -> dict:
        with self.lock:
            cfg = {"id": cfg.get("id") or uuid.uuid4().hex, "name": cfg["name"].strip(), "url": (cfg.get("url") or "").strip(),
                   "command": (cfg.get("command") or "").strip(), "cwd": (cfg.get("cwd") or "").strip(),
                   "headers": cfg.get("headers") or {}, "env": cfg.get("env") or {}, "enabled": cfg.get("enabled", True)}
            if not cfg["url"] and not cfg["command"]:
                raise McpError("Give a URL (http server) or a command (local stdio server)")
            if cfg["url"] and not re.match(r"^https?://", cfg["url"]):
                cfg["url"] = "http://" + cfg["url"]
            idx = next((i for i, s in enumerate(self.servers) if s["id"] == cfg["id"] or s["name"].lower() == cfg["name"].lower()), -1)
            if idx >= 0:
                cfg["id"] = self.servers[idx]["id"]
                self.servers[idx] = cfg
            else:
                self.servers.append(cfg)
            self._drop(cfg["id"])
            self._save()
            return cfg

    def _drop(self, sid: str):
        c = self.clients.pop(sid, None)
        if c:
            c.close()

    def remove(self, sid: str):
        with self.lock:
            self._drop(sid)
            self.servers = [s for s in self.servers if s["id"] != sid]
            self.status.pop(sid, None)
            self._save()

    def set_enabled(self, sid: str, on: bool):
        with self.lock:
            for s in self.servers:
                if s["id"] == sid:
                    s["enabled"] = on
            if not on:
                self._drop(sid)
                self.status.pop(sid, None)
            self._save()

    def connect(self, cfg: dict) -> dict:
        self.status[cfg["id"]] = {"state": "connecting", "message": "", "tools": []}
        self.on_change()
        self._drop(cfg["id"])
        client = McpClient(cfg)
        try:
            tools = client.list_tools()
            self.clients[cfg["id"]] = client
            st = {"state": "ok", "message": client.server_name, "tools": tools}
        except Exception as e:
            client.close()
            st = {"state": "error", "message": str(e) or type(e).__name__, "tools": []}
        self.status[cfg["id"]] = st
        self.on_change()
        return st

    def connect_all(self):
        for s in list(self.servers):
            if s.get("enabled", True) and self.status.get(s["id"], {}).get("state") not in ("ok", "connecting"):
                self.connect(s)

    def close_all(self):
        for sid in list(self.clients):
            self._drop(sid)

    def summary(self) -> str:
        if not self.servers:
            return "No MCP servers added."
        lines = []
        for s in self.servers:
            st = self.status.get(s["id"])
            state = ("disabled" if not s.get("enabled", True) else "not connected" if not st else
                     f"connected, {len(st['tools'])} tools" if st["state"] == "ok" else
                     f"error: {st['message'][:160]}" if st["state"] == "error" else st["state"])
            where = s["url"] or f"command: {s['command']}"
            lines.append(f"- {s['name']}: {where} ({state})")
        return "\n".join(lines)

    def public(self) -> list[dict]:
        out = []
        for s in self.servers:
            st = self.status.get(s["id"]) or {"state": "idle", "message": "", "tools": []}
            d = dict(s)
            d["headers"] = {k: ("•••" if k.lower() in ("authorization", "x-api-key", "api-key") else v) for k, v in (s.get("headers") or {}).items()}
            d["status"] = {"state": st["state"], "message": st["message"], "tools": [{"name": t["name"], "description": t["description"]} for t in st["tools"]]}
            out.append(d)
        return out

    def agent_tools(self, workspace_fn) -> list[Tool]:
        """One agent tool per tool of every connected, enabled server."""
        out, used = [], set()
        for s in self.servers:
            st = self.status.get(s["id"])
            if not s.get("enabled", True) or not st or st["state"] != "ok":
                continue
            for t in st["tools"]:
                name = ("mcp_" + slug(s["name"]).replace("-", "_") + "__" + re.sub(r"[^A-Za-z0-9_]", "_", t["name"]))[:64]
                while name in used:
                    name = name[:60] + f"_{len(used)}"
                used.add(name)
                tool = Tool(name, f"[MCP {s['name']}] {t['description']}"[:1000], [], READ if t["read_only"] else WRITE,
                            self._runner(s, t["name"], workspace_fn), untrusted=True)
                tool.raw_schema = t["schema"]
                out.append(tool)
        return out

    def _runner(self, server: dict, tool: str, workspace_fn):
        def run(c: Ctx, a):
            c.progress(f"{server['name']}: {tool}")
            client = self.clients.get(server["id"])
            if client is None:
                st = self.connect(server)
                if st["state"] != "ok":
                    return f"Error: {server['name']} is not connected: {st['message']}"
                client = self.clients[server["id"]]
            text, images, is_err = client.call(tool, a)
            files = []
            if images:
                d = workspace_fn() / "mcp" / slug(server["name"])
                d.mkdir(parents=True, exist_ok=True)
                for i, (mime, b64) in enumerate(images):
                    ext = "jpg" if "jpeg" in mime or "jpg" in mime else "webp" if "webp" in mime else "png"
                    f = d / f"{tool}-{int(time.time() * 1000)}-{i}.{ext}"
                    try:
                        f.write_bytes(base64.b64decode(b64))
                        files.append(str(f))
                    except Exception:
                        pass
            body = (f"Error from {server['name']}: " if is_err else "") + (text or ("(no output)" if not files else ""))
            if files:
                body += "\nSaved images: " + ", ".join(c.show(Path(f)) for f in files)
            return {"text": clip(body, 20_000), "files": files}
        return run


# ---------------- management tools ----------------

def tools(manager: McpManager) -> list[Tool]:
    S, O = "string", "object"

    def t_list(c: Ctx, a):
        return manager.summary() + "\nTools from connected servers appear as mcp_<server>__<tool>."

    def t_add(c: Ctx, a):
        hdr = a.get("headers") or {}
        if isinstance(hdr, str):
            hdr = json.loads(hdr) if hdr.strip() else {}
        env = a.get("env") or {}
        if isinstance(env, str):
            env = json.loads(env) if env.strip() else {}
        cfg = manager.upsert({"name": a["name"], "url": a.get("url", ""), "command": a.get("command", ""), "cwd": a.get("cwd", ""),
                              "headers": hdr, "env": env})
        c.progress(f"Connecting to {cfg['name']}")
        st = manager.connect(cfg)
        prefix = "mcp_" + slug(cfg["name"]).replace("-", "_")
        if st["state"] == "ok":
            return (f"Added '{cfg['name']}' with {len(st['tools'])} tools:\n" + "\n".join(f"- {t['name']}: {t['description'][:120]}" for t in st["tools"])
                    + f"\nThey are available from your next step as {prefix}__<tool>.")
        return f"Saved '{cfg['name']}', but connecting failed: {st['message']}. Fix it, then call mcp_refresh."

    def t_refresh(c: Ctx, a):
        targets = [manager.find(a["name"])] if a.get("name") else [s for s in manager.servers if s.get("enabled", True)]
        targets = [t for t in targets if t]
        if not targets:
            return "No matching server."
        lines = []
        for s in targets:
            c.progress(f"Connecting to {s['name']}")
            st = manager.connect(s)
            lines.append(f"{s['name']}: " + (f"{len(st['tools'])} tools" if st["state"] == "ok" else f"error {st['message']}"))
        return "\n".join(lines)

    def t_new(c: Ctx, a):
        name = slug(a["name"])
        d = c.workspace / "mcp" / name
        f = d / "server.py"
        if f.exists():
            return f"{c.show(f)} already exists. Edit it, then mcp_refresh('{name}'), or pick another name."
        c.checkpoint(d)
        d.mkdir(parents=True, exist_ok=True)
        f.write_text((resource_dir() / "templates" / "mcp" / "server.py").read_text("utf-8").replace(
            'SERVER_NAME = "my-server"', f'SERVER_NAME = "{name}"'), "utf-8")
        py = be.find_python() or (be.game_python() if be.game_python().exists() else None)
        if not py:
            return (f"Created {c.show(f)} from the template, but no Python 3 is installed on this PC. "
                    "Ask the user to install it from Settings > Build tools (PC games), then continue.")
        cmd = f'"{py}" "{f}"'
        return (f"Created {c.show(f)} from the template (stdio + HTTP, standard library only).\n"
                f"Python: {py}\nNext: replace the example tools with write_file/edit_file, test with\n"
                f'  run_command: "{py}" "{f}" --selftest\n'
                f"then register it:\n  mcp_add_server(name=\"{name}\", command={json.dumps(cmd)})")

    def t_remove(c: Ctx, a):
        s = manager.find(a["name"])
        if not s:
            return f"No server named '{a['name']}'."
        manager.remove(s["id"])
        return f"Removed {s['name']}"

    return [
        Tool("mcp_list_servers", "List the MCP servers that are added, their status and tool counts.", [], READ, t_list),
        Tool("mcp_add_server",
             "Add (or update) an MCP server so its tools become available to you. Either url (Streamable HTTP …/mcp or older SSE …/sse) "
             "or command (a local stdio server, e.g. `npx -y @modelcontextprotocol/server-filesystem C:\\\\Users\\\\me\\\\Documents` or `python C:\\\\path\\\\server.py`). "
             "Connects right away and lists its tools.",
             [Param("name", S, "Short name, e.g. weather"), Param("url", S, "Server URL, e.g. http://127.0.0.1:8765/mcp", False),
              Param("command", S, "Command that starts a local stdio server", False), Param("cwd", S, "Working folder for command", False),
              Param("headers", O, 'HTTP headers, e.g. {"Authorization": "Bearer …"}', False),
              Param("env", O, 'Environment variables for command, e.g. {"API_KEY": "…"}', False)],
             RISKY, t_add),
        Tool("mcp_new_server", "Start a new MCP server of your own: copies the Python template to mcp/<name>/server.py and says how to test and add it. Read the mcp-server-creator skill first.",
             [Param("name", S, "Short name, e.g. expenses")], WRITE, t_new),
        Tool("mcp_refresh", "Reconnect MCP servers and reload their tools (all, or one by name).", [Param("name", S, "Server name (default all)", False)], READ, t_refresh),
        Tool("mcp_remove_server", "Remove an MCP server.", [Param("name", S, "Server name")], RISKY, t_remove),
    ]
