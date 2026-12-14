"""Tool calls written as text (models without native tool calling), <think> blocks and almost-JSON repair."""
from __future__ import annotations

import json
import re
import uuid

TAG = re.compile(r"<tool_call>\s*(.*?)\s*</tool_call>", re.S)
OPEN_TAIL = re.compile(r"<tool_call>(?:(?!</tool_call>).)*$", re.S)
FENCE = re.compile(r"```(?:json|tool_call|tool)?\s*(\{.*?\})\s*```", re.S)
THINK = re.compile(r"<think>(.*?)</think>", re.S)


def repair_json(text: str):
    """Parses JSON that models often get slightly wrong. Returns a dict/list or raises ValueError."""
    t = (text or "").strip()
    if not t:
        return {}
    try:
        return json.loads(t)
    except Exception:
        pass
    t = re.sub(r"^```(?:json)?\s*|\s*```$", "", t)
    t = re.sub(r",\s*([}\]])", r"\1", t)                      # trailing commas
    t = re.sub(r"\bTrue\b", "true", re.sub(r"\bFalse\b", "false", re.sub(r"\bNone\b", "null", t)))
    try:
        return json.loads(t)
    except Exception:
        pass
    # close what was left open (cut-off output)
    stack, in_str, esc = [], False, False
    for ch in t:
        if in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
        elif ch == '"':
            in_str = True
        elif ch in "{[":
            stack.append("}" if ch == "{" else "]")
        elif ch in "}]" and stack:
            stack.pop()
    fixed = t + ('"' if in_str else "") + "".join(reversed(stack))
    try:
        return json.loads(fixed)
    except Exception:
        pass
    try:  # single-quoted python-ish dicts
        return json.loads(re.sub(r"'", '"', fixed))
    except Exception as e:
        raise ValueError(f"not valid JSON: {e}") from None


def to_call(raw: str, names: set[str]):
    try:
        o = repair_json(raw)
    except ValueError:
        return None
    if not isinstance(o, dict):
        return None
    fn = o.get("function") if isinstance(o.get("function"), dict) else o
    name = fn.get("name") or o.get("tool")
    if not name or name not in names:
        return None
    args = fn.get("arguments", fn.get("parameters", fn.get("args", {})))
    if isinstance(args, str):
        try:
            args = repair_json(args)
        except ValueError:
            args = {}
    from .llm import ToolCall
    return ToolCall("call_" + uuid.uuid4().hex[:8], name, json.dumps(args or {}))


XML_FN = re.compile(r"<function=([\w.-]+)>(.*?)(?:</function>|$)", re.S)
XML_PARAM = re.compile(r"<parameter=([\w.-]+)>\n?(.*?)\n?(?:</parameter>|(?=<parameter=)|$)", re.S)


def _xml_value(v: str):
    t = v.strip()
    if t[:1] in "[{" or t in ("true", "false", "null") or re.fullmatch(r"-?\d+(\.\d+)?", t):
        try:
            return json.loads(t)
        except ValueError:
            pass
    return v


def parse_xml_calls(text: str, names: set[str]):
    """Qwen3-Coder style: <function=name><parameter=key>value</parameter></function> (optionally in <tool_call>)."""
    calls = []
    for m in XML_FN.finditer(text or ""):
        name = m.group(1)
        if name not in names:
            continue
        args = {k: _xml_value(v) for k, v in XML_PARAM.findall(m.group(2))}
        c = to_call(json.dumps({"name": name, "arguments": args}), names)
        if c:
            calls.append(c)
    if not calls:
        return [], text
    rest = XML_FN.sub("", text)
    rest = re.sub(r"</?tool_call>", "", rest)
    return calls, rest.strip()


def parse_calls(text: str, names: set[str]):
    """Returns (calls, remaining_text)."""
    if "<function=" in (text or ""):
        calls, rest = parse_xml_calls(text, names)
        if calls:
            return calls, rest
    calls = [c for c in (to_call(m.group(1), names) for m in TAG.finditer(text or "")) if c]
    if calls:
        return calls, TAG.sub("", text).strip()
    rest = text or ""
    for m in FENCE.finditer(text or ""):
        c = to_call(m.group(1), names)
        if c:
            calls.append(c)
            rest = rest.replace(m.group(0), "")
    if not calls:
        t = (text or "").strip()
        if t.startswith("{") and t.endswith("}"):
            c = to_call(t, names)
            if c:
                return [c], ""
    return calls, rest.strip()


def split_think(content: str):
    """Moves <think>...</think> out of the visible reply. Returns (thinking, rest)."""
    if not content or "<think>" not in content:
        return "", content or ""
    thinking = "\n".join(m.group(1).strip() for m in THINK.finditer(content))
    rest = THINK.sub("", content)
    if "<think>" in rest:  # unclosed: everything after it is thinking
        i = rest.index("<think>")
        thinking = (thinking + "\n" + rest[i + 7:]).strip()
        rest = rest[:i]
    return thinking.strip(), rest.strip()


def strip_for_display(text: str) -> str:
    t = OPEN_TAIL.sub("", TAG.sub("", text or ""))
    i = t.find("<function=")
    return (t[:i] if i >= 0 else t).strip()
