"""ComfyUI: REST client, the bundled workflows, the agent's comfy_* tools and the Studio runner for the
Image and Video tabs. A port of the phone app's ComfyClient / ComfyWorkflows / ComfyTools / Studio.

Workflows are ComfyUI API-format JSON in <workspace>/comfyui/workflows; outputs go to <workspace>/comfyui/output.
"""
from __future__ import annotations

import json
import random
import re
import shutil
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

from .config import VERSION, resource_dir
from .tools import READ, WRITE, Ctx, Param, Tool, human

IMAGE_WORKFLOW = "ming_image"
KREA_WORKFLOW = "krea2_image"
VIDEO_WORKFLOW = "minimax_h3_i2v"
IMAGE_EXT = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp"}
VIDEO_EXT = {".mp4", ".webm", ".mov", ".mkv"}
NOTE_NODES = {"PixaromaNote", "PixaromaLabel", "Note", "MarkdownNote"}


class ComfyError(Exception):
    pass


# ---------------- client ----------------

class ComfyClient:
    def __init__(self, base_url: str):
        self.base = normalize_url(base_url)
        self.client_id = str(uuid.uuid4())

    def _req(self, path: str, data: bytes | None = None, ctype: str | None = None, timeout=30):
        req = urllib.request.Request(self.base + path, data=data, method="POST" if data is not None else "GET")
        if ctype:
            req.add_header("Content-Type", ctype)
        try:
            return urllib.request.urlopen(req, timeout=timeout)
        except urllib.error.HTTPError as e:
            body = ""
            try:
                body = e.read().decode("utf-8", "replace")
            except Exception:
                pass
            raise ComfyError(f"HTTP {e.code} for {path}: {body[:600]}") from None
        except (urllib.error.URLError, OSError) as e:
            raise ComfyError(f"Cannot reach ComfyUI at {self.base}: {getattr(e, 'reason', e)}") from None

    def get_json(self, path: str, timeout=30) -> dict:
        with self._req(path, timeout=timeout) as r:
            return json.loads(r.read())

    def system_stats(self) -> dict:
        return self.get_json("/system_stats", 10)

    def queue(self) -> dict:
        return self.get_json("/queue")

    def choices(self, node_class: str, inp: str) -> list[str]:
        try:
            info = self.get_json("/object_info/" + urllib.parse.quote(node_class)).get(node_class) or {}
        except ComfyError:
            return []
        inputs = info.get("input") or {}
        for group in ("required", "optional"):
            spec = (inputs.get(group) or {}).get(inp)
            if not spec:
                continue
            if isinstance(spec[0], list):
                return [str(x) for x in spec[0]]
            if len(spec) > 1 and isinstance(spec[1], dict) and isinstance(spec[1].get("options"), list):
                return [str(x) for x in spec[1]["options"]]
        return []

    def queue_prompt(self, workflow: dict) -> str:
        body = json.dumps({"prompt": workflow, "client_id": self.client_id}).encode("utf-8")
        try:
            with self._req("/prompt", body, "application/json") as r:
                text = r.read().decode("utf-8", "replace")
        except ComfyError as e:
            msg = str(e)
            raw = msg.split(": ", 1)[1] if ": " in msg else msg
            raise ComfyError("ComfyUI rejected the workflow: " + describe_error(raw)) from None
        o = json.loads(text)
        if o.get("node_errors"):
            raise ComfyError("ComfyUI rejected the workflow: " + describe_error(text))
        pid = o.get("prompt_id")
        if not pid:
            raise ComfyError("No prompt_id in reply: " + text[:300])
        return pid

    def history(self, prompt_id: str) -> dict | None:
        return self.get_json("/history/" + prompt_id).get(prompt_id)

    def interrupt(self):
        try:
            self._req("/interrupt", b"{}", "application/json", 10).close()
        except ComfyError:
            pass

    def upload(self, file: Path) -> str:
        boundary = "----MobileAgent" + uuid.uuid4().hex
        parts = [
            f'--{boundary}\r\nContent-Disposition: form-data; name="image"; filename="{file.name}"\r\nContent-Type: application/octet-stream\r\n\r\n'.encode(),
            file.read_bytes(),
            f'\r\n--{boundary}\r\nContent-Disposition: form-data; name="overwrite"\r\n\r\ntrue\r\n'.encode(),
            f'--{boundary}\r\nContent-Disposition: form-data; name="type"\r\n\r\ninput\r\n--{boundary}--\r\n'.encode(),
        ]
        with self._req("/upload/image", b"".join(parts), f"multipart/form-data; boundary={boundary}", 120) as r:
            o = json.loads(r.read())
        name, sub = o.get("name", file.name), o.get("subfolder", "")
        return f"{sub}/{name}" if sub else name

    def download(self, out: dict, dest: Path):
        q = urllib.parse.urlencode({"filename": out["filename"], "subfolder": out["subfolder"], "type": out["type"]})
        dest.parent.mkdir(parents=True, exist_ok=True)
        with self._req("/view?" + q, timeout=300) as r, open(dest, "wb") as f:
            shutil.copyfileobj(r, f)

    def run(self, workflow: dict, timeout_sec: int, progress, cancel: threading.Event) -> tuple[str, list[dict]]:
        pid = self.queue_prompt(workflow)
        start, last_q = time.time(), 0.0
        while True:
            if cancel.is_set():
                self.interrupt()
                raise InterruptedError()
            elapsed = int(time.time() - start)
            if elapsed > timeout_sec:
                raise ComfyError(f"Still running after {timeout_sec}s (prompt {pid}). It keeps going in ComfyUI; check with comfy_status or raise timeout_sec.")
            try:
                h = self.history(pid)
            except ComfyError:
                h = None
            if h:
                st = h.get("status") or {}
                if st.get("status_str") == "error":
                    raise ComfyError("ComfyUI failed: " + execution_error(st))
                if st.get("completed") or st.get("status_str") == "success":
                    return pid, parse_outputs(h.get("outputs"))
            if time.time() - last_q > 6:
                last_q = time.time()
                progress(self._queue_text(pid, elapsed))
            cancel.wait(2)

    def _queue_text(self, pid: str, elapsed: int) -> str:
        try:
            q = self.queue()
            run = q.get("queue_running") or []
            pend = q.get("queue_pending") or []
            if any(len(i) > 1 and i[1] == pid for i in run):
                return f"ComfyUI rendering · {elapsed}s"
            for n, i in enumerate(pend):
                if len(i) > 1 and i[1] == pid:
                    return f"ComfyUI queue · {n + len(run)} ahead"
            return f"ComfyUI finishing · {elapsed}s"
        except Exception:
            return f"ComfyUI working · {elapsed}s"


def normalize_url(u: str) -> str:
    u = (u or "").strip().rstrip("/")
    if not u:
        return ""
    if not re.match(r"^https?://", u):
        u = "http://" + u
    host = urllib.parse.urlparse(u)
    if not host.port and host.scheme == "http":
        u = u.replace(host.netloc, host.netloc + ":8188", 1)
    return u


def describe_error(text: str) -> str:
    try:
        o = json.loads(text)
    except Exception:
        return text[:600]
    parts = []
    e = o.get("error")
    if isinstance(e, dict):
        parts.append(f"{e.get('message', '')} {e.get('details', '')}".strip())
    for node, n in (o.get("node_errors") or {}).items():
        for err in (n or {}).get("errors") or []:
            parts.append(f"\n- node {node} ({n.get('class_type', '')}): {err.get('message', '')} {err.get('details', '')}")
    return "".join(parts).strip() or text[:600]


def execution_error(status: dict) -> str:
    for m in status.get("messages") or []:
        if isinstance(m, list) and m and m[0] == "execution_error":
            d = m[1] if len(m) > 1 else {}
            return f"node {d.get('node_id')} ({d.get('node_type')}): {str(d.get('exception_message', '')).strip()}"
    return "unknown error"


def parse_outputs(outputs: dict | None) -> list[dict]:
    found = []
    for node, o in (outputs or {}).items():
        for v in (o or {}).values():
            if isinstance(v, list):
                for item in v:
                    if isinstance(item, dict) and item.get("filename"):
                        found.append({"filename": item["filename"], "subfolder": item.get("subfolder", ""),
                                      "type": item.get("type", "output"), "node": node})
    saved = [f for f in found if f["type"] == "output"] or found
    seen, out = set(), []
    for f in saved:
        k = f["subfolder"] + "/" + f["filename"]
        if k not in seen:
            seen.add(k)
            out.append(f)
    return out


# ---------------- workflows ----------------

def workflows_dir(workspace: Path) -> Path:
    d = workspace / "comfyui" / "workflows"
    d.mkdir(parents=True, exist_ok=True)
    return d


def output_dir(workspace: Path) -> Path:
    d = workspace / "comfyui" / "output"
    d.mkdir(parents=True, exist_ok=True)
    return d


def input_dir(workspace: Path) -> Path:
    d = workspace / "comfyui" / "input"
    d.mkdir(parents=True, exist_ok=True)
    return d


_bundled_done: set[str] = set()


def ensure_bundled(workspace: Path):
    """Copies the bundled workflows; after an app update a changed copy is kept as <name>.json.bak."""
    d = workflows_dir(workspace)
    if str(d) in _bundled_done:
        return
    src = resource_dir() / "comfyui" / "workflows"
    marker = d / ".bundled-version"
    upgraded = (marker.read_text().strip() if marker.is_file() else "") != VERSION
    for f in src.glob("*.json") if src.is_dir() else []:
        target = d / f.name
        data = f.read_bytes()
        if not target.exists():
            target.write_bytes(data)
        elif upgraded and target.read_bytes() != data:
            shutil.copyfile(target, d / (f.name + ".bak"))
            target.write_bytes(data)
    try:
        marker.write_text(VERSION)
    except OSError:
        pass
    _bundled_done.add(str(d))


def list_workflows(workspace: Path) -> list[str]:
    ensure_bundled(workspace)
    return sorted(f.stem for f in workflows_dir(workspace).glob("*.json"))


def load_workflow(workspace: Path, name: str) -> dict:
    ensure_bundled(workspace)
    f = workflows_dir(workspace) / (name.removesuffix(".json") + ".json")
    if not f.is_file():
        raise ComfyError(f"No workflow named '{name}'. Available: {', '.join(list_workflows(workspace))}")
    return json.loads(f.read_text("utf-8"))


def slug(s: str) -> str:
    return re.sub(r"[^a-z0-9_]+", "_", s.lower()).strip("_") or "workflow"


def validate_api_format(wf) -> None:
    if not isinstance(wf, dict):
        raise ComfyError("Not a JSON object")
    if "nodes" in wf and "links" in wf:
        raise ComfyError("This is a UI workflow. In ComfyUI use Workflow > Export (API) and import that file instead.")
    if not any(isinstance(v, dict) and "class_type" in v for v in wf.values()):
        raise ComfyError('No ComfyUI nodes found (expected API format: {"id": {"class_type": ..., "inputs": {...}}})')


def import_workflow(workspace: Path, text: str, name: str) -> str:
    try:
        wf = json.loads(text)
    except ValueError as e:
        raise ComfyError(f"Not JSON: {e}") from None
    validate_api_format(wf)
    n = slug(name)
    (workflows_dir(workspace) / f"{n}.json").write_text(json.dumps(wf, indent=2), "utf-8")
    return n


def _node_key(k: str):
    head = k.split(":")[0]
    return (int(head) if head.isdigit() else 1 << 30, k)


def describe(wf: dict) -> str:
    lines = []
    for nid in sorted(wf, key=_node_key):
        n = wf[nid]
        if not isinstance(n, dict):
            continue
        cls = n.get("class_type", "")
        if cls in NOTE_NODES:
            continue
        title = (n.get("_meta") or {}).get("title", "")
        lines.append(f"[{nid}] {cls}" + (f" — {title}" if title and title != cls else ""))
        for k, v in (n.get("inputs") or {}).items():
            if not isinstance(v, list):
                shown = json.dumps(v) if not isinstance(v, str) else v
                shown = shown.replace("\n", "⏎ ")
                lines.append(f"    {nid}.{k} = {shown[:117] + '…' if len(shown) > 120 else shown}")
    return "\n".join(lines)


def set_input(wf: dict, node_id: str, inp: str, value):
    node = wf.get(node_id)
    if not isinstance(node, dict):
        raise ComfyError(f"Node {node_id} not found in the workflow")
    inputs = node.setdefault("inputs", {})
    if isinstance(inputs.get(inp), list) and not isinstance(value, list):
        raise ComfyError(f"{node_id}.{inp} is connected to another node; change the source node instead")
    inputs[inp] = value
    if inp == "image" and isinstance(value, str) and "LoadImageMiniState" in inputs:
        try:
            st = json.loads(inputs["LoadImageMiniState"])
            st["orig_name"] = value
            inputs["LoadImageMiniState"] = json.dumps(st)
        except Exception:
            pass


def randomize_seeds(wf: dict, keep: set[str]):
    for nid, n in wf.items():
        inputs = (n or {}).get("inputs") if isinstance(n, dict) else None
        if not inputs:
            continue
        for k in ("seed", "noise_seed"):
            if k in inputs and not isinstance(inputs[k], list) and f"{nid}.{k}" not in keep:
                inputs[k] = random.randint(1, 1 << 48)


# ---------------- tools ----------------

def _client(c: Ctx) -> ComfyClient:
    url = c.settings.get("comfy_url") or ""
    if not url.strip():
        raise ComfyError("ComfyUI address is not set. Ask the user to add it in Settings > MCP servers > ComfyUI (e.g. http://127.0.0.1:8188).")
    return ComfyClient(url)


def _f(a, k, d):
    try:
        return float(a.get(k, d))
    except (TypeError, ValueError):
        return d


def _set_aspect(cl: ComfyClient, wf: dict, node: str, wanted: str) -> str | None:
    wanted = wanted.strip().split(" ")[0]
    opts = cl.choices("ResolutionSelector", "aspect_ratio")
    if not opts:
        pick = wanted
    else:
        pick = next((o for o in opts if o.lower() == wanted.lower()), None) or \
            next((o for o in opts if o.startswith(wanted + " ") or o.startswith(wanted + "(")), None)
        if not pick:
            return f"Error: aspect ratio '{wanted}' is not offered. Options: {', '.join(opts)}"
    set_input(wf, node, "aspect_ratio", pick)
    return None


def t_comfy_status(c: Ctx, a):
    url = normalize_url(c.settings.get("comfy_url") or "")
    if not url:
        return "ComfyUI address not set (Settings > MCP servers > ComfyUI)."
    lines = [f"ComfyUI at {url}" + ("" if c.settings.get("comfy_enabled") else " (turned off in Settings)")]
    try:
        cl = ComfyClient(url)
        st = cl.system_stats()
        lines.append("version: " + str((st.get("system") or {}).get("comfyui_version", "?")))
        for d in st.get("devices") or []:
            lines.append(f"gpu: {d.get('name')} · VRAM free {human(d.get('vram_free') or 0)} of {human(d.get('vram_total') or 0)}")
        q = cl.queue()
        lines.append(f"queue: {len(q.get('queue_running') or [])} running, {len(q.get('queue_pending') or [])} waiting")
    except ComfyError as e:
        lines.append(f"NOT REACHABLE: {e}\nStart ComfyUI on this PC (default port 8188). If it runs on another PC, start it there with --listen 0.0.0.0.")
    lines.append("workflows: " + ", ".join(list_workflows(c.workspace)))
    return "\n".join(lines)


def _finish(c: Ctx, cl: ComfyClient, pid: str, outputs: list[dict], kind: str) -> dict:
    if not outputs:
        return {"text": f"ComfyUI finished (prompt {pid}) but produced no saved files. Check that the workflow has a Save node."}
    out_dir = output_dir(c.workspace)
    saved = []
    for o in outputs:
        c.progress(f"Downloading {o['filename']}")
        name = Path(o["filename"]).name
        dest = out_dir / name
        n = 1
        while dest.exists():
            dest = out_dir / f"{Path(name).stem}_{n}{Path(name).suffix}"
            n += 1
        cl.download(o, dest)
        saved.append(dest)
    text = f"ComfyUI finished the {kind} (prompt {pid}). Saved:\n" + "\n".join(f"- {c.show(p)} ({human(p.stat().st_size)})" for p in saved)
    text += "\nThe user sees it in the chat and in the Library. Use open_path to open it."
    return {"text": text, "files": [str(p) for p in saved]}


def t_generate_image(c: Ctx, a):
    model = str(a.get("model", "")).strip().lower().replace(" ", "")
    if not (model.startswith("krea") or model.startswith("ming")):
        return 'Error: choose model "krea2" or "ming". Ask the user which one they want if they have not said.'
    cl = _client(c)
    keep: set[str] = set()
    if model.startswith("krea"):
        wf = load_workflow(c.workspace, KREA_WORKFLOW)
        set_input(wf, "30:19", "value", str(a["prompt"]))
        if "seed" in a:
            set_input(wf, "30:3", "seed", int(a["seed"])); keep.add("30:3.seed")
        if "steps" in a:
            set_input(wf, "30:3", "steps", max(1, min(int(a["steps"]), 60)))
        if "megapixels" in a:
            set_input(wf, "49", "megapixels", max(0.25, min(_f(a, "megapixels", 1.0), 4.0)))
        if "expand_prompt" in a:
            set_input(wf, "30:24", "value", bool(a["expand_prompt"]))
        if a.get("aspect_ratio"):
            err = _set_aspect(cl, wf, "49", str(a["aspect_ratio"]))
            if err:
                return err
        label = "Krea 2 image"
    else:
        wf = load_workflow(c.workspace, IMAGE_WORKFLOW)
        set_input(wf, "80:77", "value", str(a["prompt"]))
        if "seed" in a:
            set_input(wf, "80:26", "noise_seed", int(a["seed"])); keep.add("80:26.noise_seed")
        if "steps" in a:
            set_input(wf, "80:21", "steps", max(1, min(int(a["steps"]), 100)))
        if "megapixels" in a:
            set_input(wf, "75", "megapixels", max(0.25, min(_f(a, "megapixels", 1.0), 4.0)))
        set_input(wf, "80:76", "switch", bool(a.get("expand_prompt", False)))
        if a.get("aspect_ratio"):
            err = _set_aspect(cl, wf, "75", str(a["aspect_ratio"]))
            if err:
                return err
        label = "Ming image"
    randomize_seeds(wf, keep)
    c.progress(f"ComfyUI: queued {label}")
    pid, outs = cl.run(wf, int(a.get("timeout_sec") or 900), c.progress, c.cancel)
    return _finish(c, cl, pid, outs, label)


def t_image_to_video(c: Ctx, a):
    cl = _client(c)
    wf = load_workflow(c.workspace, VIDEO_WORKFLOW)
    img = str(a["image"])
    local = c.path(img)
    if local.is_file():
        c.progress(f"Uploading {local.name} to ComfyUI")
        name = cl.upload(local)
    else:
        name = img
    set_input(wf, "114", "image", name)
    set_input(wf, "105:104", "prompt", str(a["prompt"]))
    set_input(wf, "105:111", "value", max(1.0, min(_f(a, "seconds", 5.0), 30.0)))
    if "megapixels" in a:
        set_input(wf, "115", "megapixels", max(0.1, min(_f(a, "megapixels", 0.4), 2.0)))
    if a.get("aspect_ratio"):
        err = _set_aspect(cl, wf, "115", str(a["aspect_ratio"]))
        if err:
            return err
    fast = a.get("fast", True) not in (False, "false", 0)
    set_input(wf, "105:126", "value", fast)
    if "steps" in a:
        set_input(wf, "105:125" if fast else "105:124", "value", max(1, min(int(a["steps"]), 60)))
    keep: set[str] = set()
    if "seed" in a:
        set_input(wf, "105:15", "noise_seed", int(a["seed"])); keep.add("105:15.noise_seed")
    randomize_seeds(wf, keep)
    c.progress("ComfyUI: queued video")
    pid, outs = cl.run(wf, int(a.get("timeout_sec") or 3600), c.progress, c.cancel)
    return _finish(c, cl, pid, outs, "video")


def _as_map(v) -> dict:
    if isinstance(v, dict):
        return v
    if isinstance(v, str) and v.strip():
        return json.loads(v)
    return {}


def t_run_workflow(c: Ctx, a):
    cl = _client(c)
    name = str(a["name"])
    wf = load_workflow(c.workspace, name)
    keep: set[str] = set()
    for k, path in _as_map(a.get("upload")).items():
        f = c.path(str(path))
        if not f.is_file():
            return f"Error: upload file not found: {f}"
        c.progress(f"Uploading {f.name}")
        node, _, inp = k.rpartition(".")
        set_input(wf, node, inp, cl.upload(f))
        keep.add(k)
    for k, v in _as_map(a.get("overrides")).items():
        if "." not in k:
            return f"Error: override keys look like nodeId.input, got '{k}'"
        node, _, inp = k.rpartition(".")
        set_input(wf, node, inp, v)
        keep.add(k)
    randomize_seeds(wf, keep)
    c.progress(f"ComfyUI: queued {name}")
    pid, outs = cl.run(wf, int(a.get("timeout_sec") or 1800), c.progress, c.cancel)
    return _finish(c, cl, pid, outs, "output")


def t_list_workflows(c: Ctx, a):
    names = list_workflows(c.workspace)
    return ("\n".join(f"- {n}" for n in names) + "\nUse comfy_describe_workflow(name) to see its nodes and inputs.") if names else "No workflows."


def t_describe_workflow(c: Ctx, a):
    return describe(load_workflow(c.workspace, str(a["name"])))


def t_import_workflow(c: Ctx, a):
    f = c.path(str(a["path"]))
    if not f.is_file():
        return f"Error: not found: {f}"
    n = import_workflow(c.workspace, f.read_text("utf-8"), a.get("name") or f.stem)
    return f"Imported workflow '{n}'.\n\n" + describe(load_workflow(c.workspace, n))


def t_cancel(c: Ctx, a):
    _client(c).interrupt()
    return "Sent interrupt to ComfyUI"


def tools() -> list[Tool]:
    S, I, N, B, O = "string", "integer", "number", "boolean", "object"
    return [
        Tool("comfy_status", "Check the ComfyUI server: address, GPU/VRAM, queue and the workflows you can run.", [], READ, t_comfy_status),
        Tool("comfy_generate_image",
             'Generate an image with ComfyUI using one of two models. model="krea2": Krea 2 Turbo, fast, photoreal and illustrated images, characters, stickers, scenes. '
             'model="ming": Ming Image design model, best for posters, logos, emblems, layouts and readable text. '
             "If the user did not say which model to use, ASK them (Krea 2 or Ming Image) before calling this tool. "
             "Write a detailed visual prompt; put text to render in double quotes. Saves the image to the workspace and shows it in the chat.",
             [Param("model", S, "krea2 or ming (ask the user if they did not choose)"), Param("prompt", S, "Detailed description of the image"),
              Param("aspect_ratio", S, "e.g. 1:1, 16:9, 9:16, 4:3, 3:4, 3:2, 2:3 (default 1:1)", False),
              Param("seed", I, "Seed for a repeatable result (default random)", False),
              Param("steps", I, "Sampling steps (default 8 for krea2, 12 for ming)", False),
              Param("megapixels", N, "Output size in megapixels, default 1", False),
              Param("expand_prompt", B, "Let the workflow's text model expand the prompt first (slower). Default on for krea2, off for ming", False)],
             WRITE, t_generate_image),
        Tool("comfy_image_to_video",
             "Animate an image into a video with sound (MiniMax H3 image-to-video). The image becomes the first frame; refer to it in the prompt as image 1. "
             "Good prompts describe the fixed scene, then SHOT 1 / SHOT 2 / SHOT 3 with camera moves, then an Audio: line. Takes minutes. Saves the MP4 to the workspace.",
             [Param("image", S, "First-frame image: a workspace path (uploaded automatically) or a file already in ComfyUI's input folder"),
              Param("prompt", S, "Scene, shots, camera moves and audio"), Param("seconds", N, "Video length in seconds, default 5", False),
              Param("aspect_ratio", S, "e.g. 1:1, 16:9, 9:16 (default 1:1)", False),
              Param("megapixels", N, "Frame size in megapixels, default 0.4 (bigger is much slower)", False),
              Param("fast", B, "Use the 4-step Lightning LoRA (default true). false = full 20-step model, slower but higher quality", False),
              Param("steps", I, "Override the step count (default 4 fast / 20 full)", False), Param("seed", I, "Seed (default random)", False),
              Param("timeout_sec", I, "How long to wait, default 3600", False)],
             WRITE, t_image_to_video),
        Tool("comfy_list_workflows", "List the ComfyUI workflows available to comfy_run_workflow.", [], READ, t_list_workflows),
        Tool("comfy_describe_workflow", "Show a workflow's nodes and editable inputs as nodeId.input = value, so you can override them in comfy_run_workflow.",
             [Param("name", S, "Workflow name")], READ, t_describe_workflow),
        Tool("comfy_run_workflow", "Run any imported ComfyUI workflow with input overrides. Seeds are randomized unless you set them. Outputs are saved to the workspace.",
             [Param("name", S, "Workflow name (see comfy_list_workflows)"),
              Param("overrides", O, 'Map of "nodeId.input" to value, e.g. {"6.text": "a red fox", "3.steps": 20}', False),
              Param("upload", O, 'Map of "nodeId.input" to a workspace file to upload first, e.g. {"10.image": "photos/me.jpg"}', False),
              Param("timeout_sec", I, "How long to wait, default 1800", False)],
             WRITE, t_run_workflow),
        Tool("comfy_import_workflow", "Add a ComfyUI workflow (API format JSON, exported with Workflow > Export (API)) so it can be run with comfy_run_workflow.",
             [Param("path", S, "Path to the .json file"), Param("name", S, "Short name, default the file name", False)], WRITE, t_import_workflow),
        Tool("comfy_cancel", "Stop the workflow ComfyUI is running right now.", [], WRITE, t_cancel),
    ]


# ---------------- Studio (Image and Video tabs) ----------------

class Studio:
    """Runs one image or video job at a time for the Image and Video tabs, outside the chat."""

    def __init__(self, settings, on_change):
        self.settings = settings
        self.on_change = on_change
        self.lock = threading.Lock()
        self.running: dict | None = None      # {"kind", "progress", "started"}
        self.error: dict | None = None        # {"kind", "message"}
        self.latest: dict[str, list[str]] = {}
        self.cancel_ev = threading.Event()

    def state(self, workspace: Path) -> dict:
        def rel(p):
            try:
                return Path(p).resolve().relative_to(workspace.resolve()).as_posix()
            except ValueError:
                return None
        return {"running": self.running, "error": self.error,
                "latest": {k: [r for r in map(rel, v) if r] for k, v in self.latest.items()}}

    def start(self, kind: str, args: dict) -> str | None:
        with self.lock:
            if self.running:
                return "Another render is running"
            self.running = {"kind": kind, "progress": "Queued", "started": time.time()}
            self.error = None
            self.cancel_ev = threading.Event()
        self.on_change()
        threading.Thread(target=self._work, args=(kind, args), daemon=True).start()
        return None

    def _progress(self, s: str):
        if self.running:
            self.running["progress"] = s
            self.on_change()

    def _work(self, kind: str, args: dict):
        ws = self.settings.workspace
        ctx = Ctx(ws, self.settings, None, progress=self._progress, cancel=self.cancel_ev)
        try:
            fn = t_generate_image if kind == "image" else t_image_to_video
            out = fn(ctx, args)
            if isinstance(out, str):
                self.error = {"kind": kind, "message": out.removeprefix("Error:").strip()}
            else:
                self.latest[kind] = out.get("files", [])
        except InterruptedError:
            self.error = {"kind": kind, "message": "Cancelled"}
        except Exception as e:
            self.error = {"kind": kind, "message": str(e) or type(e).__name__}
        finally:
            self.running = None
            self.on_change()

    def cancel(self):
        self.cancel_ev.set()
        url = self.settings.get("comfy_url") or ""
        if url:
            threading.Thread(target=lambda: ComfyClient(url).interrupt(), daemon=True).start()
