"""Model backends: Ollama (/api/chat) and OpenAI-compatible servers (/v1/chat/completions, SSE).

Both take the same Ollama-style request and return a ChatResult. Streaming text is reported through
on_delta(content_so_far, thinking_so_far). Cancel by setting the threading.Event passed as `cancel`.
"""
from __future__ import annotations

import json
import socket
import threading
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass, field

AUTO_MODEL = "auto"


class LlmError(Exception):
    def __init__(self, message: str, status: int = 0, retry_after: float = 0.0):
        super().__init__(message)
        self.status = status
        self.retry_after = retry_after

    @property
    def retryable(self) -> bool:
        return self.status in (0, 408, 425, 429) or self.status >= 500


class Cancelled(Exception):
    pass


@dataclass
class ToolCall:
    id: str
    name: str
    arguments: str  # JSON text

    def to_dict(self):
        return {"id": self.id, "name": self.name, "arguments": self.arguments}


@dataclass
class ChatResult:
    content: str = ""
    thinking: str = ""
    tool_calls: list = field(default_factory=list)
    done_reason: str = "stop"
    prompt_tokens: int = 0
    output_tokens: int = 0
    routed_via: str = ""


@dataclass
class ModelInfo:
    name: str
    size: int = 0
    detail: str = ""


def _open(url: str, body: dict | None, headers: dict, timeout: float, method: str | None = None):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method or ("POST" if data else "GET"))
    req.add_header("User-Agent", "MobileAgentDesktop/1.0")
    if data:
        req.add_header("Content-Type", "application/json; charset=utf-8")
    for k, v in headers.items():
        if v:
            req.add_header(k, v)
    try:
        return urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        text = ""
        try:
            text = e.read().decode("utf-8", "replace")[:2000]
        except Exception:
            pass
        msg = text
        try:
            j = json.loads(text)
            err = j.get("error", j)
            msg = err.get("message", text) if isinstance(err, dict) else str(err)
        except Exception:
            pass
        ra = 0.0
        try:
            ra = float(e.headers.get("Retry-After") or 0)
        except Exception:
            pass
        raise LlmError(f"HTTP {e.code}: {msg.strip() or e.reason}", e.code, ra) from None
    except (urllib.error.URLError, socket.timeout, ConnectionError, OSError) as e:
        reason = getattr(e, "reason", e)
        raise LlmError(f"Cannot reach {url.split('/')[2] if '//' in url else url}: {reason}", 0) from None


def _watch(resp, cancel: threading.Event):
    """Closes the response when cancel is set, so a blocked read returns."""
    def run():
        cancel.wait()
        try:
            resp.close()
        except Exception:
            pass
    t = threading.Thread(target=run, daemon=True)
    t.start()


class OllamaBackend:
    def __init__(self, base_url: str):
        self.base = (base_url or "http://localhost:11434").rstrip("/")

    def version(self) -> str:
        with _open(self.base + "/api/version", None, {}, 8) as r:
            return "Ollama " + json.loads(r.read()).get("version", "?")

    def list_models(self) -> list[ModelInfo]:
        with _open(self.base + "/api/tags", None, {}, 15) as r:
            data = json.loads(r.read())
        out = []
        for m in data.get("models", []):
            d = m.get("details", {}) or {}
            out.append(ModelInfo(m.get("name", ""), int(m.get("size", 0) or 0),
                                 " · ".join(x for x in (d.get("parameter_size", ""), d.get("family", "")) if x)))
        return sorted(out, key=lambda m: m.name)

    def context_length(self, model: str) -> int:
        try:
            with _open(self.base + "/api/show", {"model": model}, {}, 15) as r:
                info = json.loads(r.read()).get("model_info", {}) or {}
            for k, v in info.items():
                if k.endswith(".context_length"):
                    return int(v)
        except Exception:
            pass
        return 0

    def chat(self, body: dict, on_delta, cancel: threading.Event) -> ChatResult:
        body = dict(body)
        body["stream"] = True
        resp = _open(self.base + "/api/chat", body, {}, 900)
        _watch(resp, cancel)
        res = ChatResult()
        content, thinking = [], []
        try:
            for raw in resp:
                if cancel.is_set():
                    raise Cancelled()
                line = raw.decode("utf-8", "replace").strip()
                if not line:
                    continue
                try:
                    o = json.loads(line)
                except Exception:
                    continue
                if o.get("error"):
                    raise LlmError(str(o["error"]), 500 if "unexpected" in str(o["error"]) else 400)
                msg = o.get("message") or {}
                if msg.get("content"):
                    content.append(msg["content"])
                if msg.get("thinking"):
                    thinking.append(msg["thinking"])
                for tc in msg.get("tool_calls") or []:
                    fn = tc.get("function", {})
                    args = fn.get("arguments", {})
                    res.tool_calls.append(ToolCall(tc.get("id") or "call_" + uuid.uuid4().hex[:8], fn.get("name", ""),
                                                   args if isinstance(args, str) else json.dumps(args)))
                on_delta("".join(content), "".join(thinking))
                if o.get("done"):
                    res.done_reason = o.get("done_reason") or "stop"
                    res.prompt_tokens = int(o.get("prompt_eval_count") or 0)
                    res.output_tokens = int(o.get("eval_count") or 0)
                    break
        except (OSError, ValueError):
            if cancel.is_set():
                raise Cancelled()
            raise LlmError("The connection to Ollama broke mid-reply", 0)
        finally:
            resp.close()
        if cancel.is_set():
            raise Cancelled()
        res.content, res.thinking = "".join(content), "".join(thinking)
        return res


class OpenAIBackend:
    def __init__(self, base_url: str, api_key: str):
        b = (base_url or "").rstrip("/")
        if b and not b.endswith("/v1") and "/v1/" not in b + "/" and not b.endswith("/openai"):
            b += "/v1"
        self.base = b
        self.key = api_key

    def _headers(self):
        return {"Authorization": f"Bearer {self.key}" if self.key else ""}

    def version(self) -> str:
        return "OpenAI-compatible · " + urllib.parse.urlparse(self.base).netloc

    def list_models(self) -> list[ModelInfo]:
        with _open(self.base + "/models", None, self._headers(), 15) as r:
            data = json.loads(r.read())
        arr = data.get("data") or data.get("models") or []
        out = []
        for m in arr:
            if isinstance(m, str):
                out.append(ModelInfo(m))
                continue
            mid = m.get("id") or m.get("name") or m.get("model")
            if mid:
                out.append(ModelInfo(mid, 0, m.get("owned_by", "") or ""))
        out.sort(key=lambda m: m.name)
        # Routers such as freellmapi accept "auto" but may leave it out of /models: always offer it first.
        autos = [m for m in out if m.name.lower() == AUTO_MODEL]
        rest = [m for m in out if m.name.lower() != AUTO_MODEL]
        return (autos or [ModelInfo(AUTO_MODEL, 0, "the server picks an available model")]) + rest

    def context_length(self, model: str) -> int:
        return 0

    @staticmethod
    def translate(body: dict) -> dict:
        out = {"model": body.get("model"), "stream": True, "stream_options": {"include_usage": True}}
        opts = body.get("options") or {}
        if "temperature" in opts:
            out["temperature"] = opts["temperature"]
        if body.get("tools"):
            out["tools"] = body["tools"]
        msgs = []
        for m in body.get("messages", []):
            role = m.get("role")
            if role == "assistant" and m.get("tool_calls"):
                calls = []
                for tc in m["tool_calls"]:
                    fn = tc.get("function", {})
                    args = fn.get("arguments", {})
                    calls.append({"id": tc.get("id") or "call_" + uuid.uuid4().hex[:8], "type": "function",
                                  "function": {"name": fn.get("name"), "arguments": args if isinstance(args, str) else json.dumps(args)}})
                msgs.append({"role": "assistant", "content": m.get("content") or None, "tool_calls": calls})
            elif role == "tool":
                msgs.append({"role": "tool", "tool_call_id": m.get("tool_call_id", ""), "content": m.get("content", "")})
            elif m.get("images"):
                parts = [{"type": "text", "text": m.get("content", "")}]
                for b64 in m["images"]:
                    parts.append({"type": "image_url", "image_url": {"url": "data:image/png;base64," + b64}})
                msgs.append({"role": role, "content": parts})
            else:
                msgs.append({"role": role, "content": m.get("content", "")})
        out["messages"] = msgs
        return out

    def chat(self, body: dict, on_delta, cancel: threading.Event) -> ChatResult:
        resp = _open(self.base + "/chat/completions", self.translate(body),
                     dict(self._headers(), Accept="text/event-stream"), 900)
        _watch(resp, cancel)
        res = ChatResult()
        res.routed_via = urllib.parse.unquote(resp.headers.get("X-Routed-Via") or "")
        content, thinking = [], []
        calls: dict[int, list] = {}
        saw_data, error_event = False, False
        plain = []

        def handle(o):
            err = o.get("error")
            if isinstance(err, dict):
                raise LlmError(err.get("message", "server error"), int(err.get("code") or 0) if str(err.get("code", "")).isdigit() else 500)
            if isinstance(err, str) and err:
                raise LlmError(err, 500)
            u = o.get("usage") or {}
            res.prompt_tokens = int(u.get("prompt_tokens") or res.prompt_tokens)
            res.output_tokens = int(u.get("completion_tokens") or res.output_tokens)
            choices = o.get("choices") or []
            if not choices:
                return
            ch = choices[0]
            d = ch.get("delta") or ch.get("message") or {}
            if d.get("content"):
                c = d["content"]
                if isinstance(c, list):
                    c = "".join(p.get("text", "") for p in c if isinstance(p, dict))
                content.append(c)
            for k in ("reasoning_content", "reasoning"):
                if isinstance(d.get(k), str) and d[k]:
                    thinking.append(d[k])
            for i, tc in enumerate(d.get("tool_calls") or []):
                idx = tc.get("index", i)
                slot = calls.setdefault(idx, ["", "", ""])
                if tc.get("id") and not slot[0]:
                    slot[0] = tc["id"]
                fn = tc.get("function") or {}
                if fn.get("name"):
                    slot[1] += fn["name"]
                a = fn.get("arguments")
                if isinstance(a, str):
                    slot[2] += a
                elif isinstance(a, dict):
                    slot[2] += json.dumps(a)
            fr = ch.get("finish_reason")
            if fr:
                res.done_reason = fr

        try:
            for raw in resp:
                if cancel.is_set():
                    raise Cancelled()
                line = raw.decode("utf-8", "replace").strip()
                if line.startswith("event:"):
                    error_event = line[6:].strip().lower() == "error"
                    continue
                if not line.startswith("data:"):
                    if not saw_data and line and not line.startswith(":"):
                        plain.append(line)
                    continue
                saw_data = True
                data = line[5:].strip()
                if data == "[DONE]":
                    break
                try:
                    o = json.loads(data)
                except Exception:
                    if error_event:
                        raise LlmError(data or "server error", 500)
                    continue
                if error_event and "error" not in o:
                    raise LlmError(o.get("message", data), 500)
                handle(o)
                on_delta("".join(content), "".join(thinking))
        except (OSError, ValueError):
            if cancel.is_set():
                raise Cancelled()
            raise LlmError("The connection broke mid-reply", 0)
        finally:
            resp.close()
        if cancel.is_set():
            raise Cancelled()
        if not saw_data and plain:
            try:
                handle(json.loads("\n".join(plain)))
            except json.JSONDecodeError:
                raise LlmError("The server sent something that is not a chat reply: " + "\n".join(plain)[:200], 500)
        res.content, res.thinking = "".join(content), "".join(thinking)
        res.tool_calls = [ToolCall(s[0] or "call_" + uuid.uuid4().hex[:8], s[1], s[2] or "{}")
                          for _, s in sorted(calls.items()) if s[1]]
        if res.done_reason == "tool_calls" and not res.tool_calls:
            res.done_reason = "stop"
        return res


def make_backend(settings) -> OllamaBackend | OpenAIBackend:
    if settings.get("backend") == "openai":
        return OpenAIBackend(settings.get("openai_url", ""), settings.get("openai_key", ""))
    return OllamaBackend(settings.get("ollama_url", "http://localhost:11434"))
