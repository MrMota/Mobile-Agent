#!/usr/bin/env python3
"""
Tiny MCP server for Mobile Agent desktop. Python standard library only (no pip install needed).
Two transports:
    stdio (default, simplest): Mobile Agent starts it itself
        mcp_add_server(name, command="python <full path>\\server.py")
    HTTP:  python server.py --port 8765   ->  http://127.0.0.1:8765/mcp
        mcp_add_server(name, url="http://127.0.0.1:8765/mcp")

    1. Copy this file to <workspace>/mcp/<name>/server.py
    2. Change SERVER_NAME and replace the example tools with your own @tool functions
    3. Test:  python server.py --selftest   (lists the tools, or shows the error)
"""
import argparse
import json
import os
import sys
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SERVER_NAME = "my-server"
SERVER_VERSION = "1.0.0"
TOOLS = {}


def tool(description, read_only=False, **params):
    """Register a tool. Each parameter: name=(type, description[, required]).
    type is one of: "string", "integer", "number", "boolean", "array", "object"."""
    def wrap(fn):
        props, required = {}, []
        for pname, spec in params.items():
            spec = list(spec) + [True]
            ptype, pdesc, preq = spec[0], spec[1], spec[2]
            props[pname] = {"type": ptype, "description": pdesc}
            if preq:
                required.append(pname)
        TOOLS[fn.__name__] = {
            "fn": fn,
            "schema": {
                "name": fn.__name__,
                "description": description,
                "inputSchema": {"type": "object", "properties": props, "required": required},
                "annotations": {"readOnlyHint": bool(read_only)},
            },
        }
        return fn
    return wrap


# ------------------------------------------------------------------ your tools go here
DATA_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "data.json")


def _load():
    try:
        with open(DATA_FILE, encoding="utf-8") as f:
            return json.load(f)
    except (FileNotFoundError, ValueError):
        return []


def _save(items):
    with open(DATA_FILE, "w", encoding="utf-8") as f:
        json.dump(items, f, ensure_ascii=False, indent=2)


@tool("Save a note", text=("string", "The note text"))
def add_note(text):
    items = _load()
    items.append(text)
    _save(items)
    return f"Saved note #{len(items)}"


@tool("List all saved notes", read_only=True)
def list_notes():
    items = _load()
    return "\n".join(f"{i + 1}. {t}" for i, t in enumerate(items)) or "No notes yet"
# ------------------------------------------------------------------


def handle(msg):
    method, mid, params = msg.get("method"), msg.get("id"), msg.get("params") or {}
    if mid is None:
        return None  # notification
    try:
        if method == "initialize":
            result = {
                "protocolVersion": params.get("protocolVersion", "2025-06-18"),
                "capabilities": {"tools": {}},
                "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
            }
        elif method == "ping":
            result = {}
        elif method == "tools/list":
            result = {"tools": [t["schema"] for t in TOOLS.values()]}
        elif method == "tools/call":
            t = TOOLS.get(params.get("name"))
            if t is None:
                return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32602, "message": "Unknown tool: %s" % params.get("name")}}
            try:
                out = t["fn"](**(params.get("arguments") or {}))
                text = out if isinstance(out, str) else json.dumps(out, ensure_ascii=False, default=str, indent=2)
                result = {"content": [{"type": "text", "text": text}], "isError": False}
            except Exception as e:  # tool errors go back to the agent as text
                result = {"content": [{"type": "text", "text": "%s: %s" % (type(e).__name__, e)}], "isError": True}
        else:
            return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "Method not found: %s" % method}}
        return {"jsonrpc": "2.0", "id": mid, "result": result}
    except Exception as e:
        traceback.print_exc()
        return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32603, "message": str(e)}}


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        try:
            body = json.loads(self.rfile.read(length) or b"{}")
        except ValueError:
            self.send_response(400)
            self.end_headers()
            return
        if isinstance(body, list):
            reply = [r for r in (handle(m) for m in body) if r is not None]
        else:
            reply = handle(body)
        if not reply:
            self.send_response(202)
            self.end_headers()
            return
        data = json.dumps(reply).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.send_response(405)
        self.end_headers()

    def do_DELETE(self):
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):
        pass


def serve_stdio():
    """One JSON-RPC message per line on stdin; replies on stdout. Logs must go to stderr."""
    out = sys.stdout
    sys.stdout = sys.stderr          # a stray print() must not break the protocol
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        replies = [r for r in (handle(m) for m in msg) if r] if isinstance(msg, list) else handle(msg)
        if replies:
            out.write(json.dumps(replies) + "\n")
            out.flush()


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=0, help="serve HTTP on this port instead of stdio")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--selftest", action="store_true", help="list the tools and exit")
    a = ap.parse_args()
    if a.selftest:
        for t in TOOLS.values():
            print("- %s: %s" % (t["schema"]["name"], t["schema"]["description"]))
        print("%d tools OK" % len(TOOLS))
    elif a.port:
        print("%s MCP server on http://%s:%d/mcp" % (SERVER_NAME, a.host, a.port), flush=True)
        ThreadingHTTPServer((a.host, a.port), Handler).serve_forever()
    else:
        serve_stdio()
