"""Settings, workspace and chat storage for the desktop app."""
from __future__ import annotations

import json
import os
import sys
import threading
import uuid
from pathlib import Path

APP_NAME = "Mobile Agent"
VERSION = "1.1.0"

DATA_DIR = Path(os.environ.get("MA_DATA_DIR") or Path(os.environ.get("APPDATA") or Path.home()) / "MobileAgent")
SETTINGS_FILE = DATA_DIR / "settings.json"
CHATS_DIR = DATA_DIR / "chats"
SHOTS_DIR = DATA_DIR / "shots"

DEFAULTS = {
    "backend": "ollama",                 # ollama | openai
    "ollama_url": "http://localhost:11434",
    "openai_url": "http://localhost:3001/v1",
    "openai_key": "",
    "model": "",
    "workspace": str(Path.home() / "MobileAgent"),
    "approval": "ask_risky",             # ask_all | ask_risky | auto
    "max_steps": 60,
    "temperature": None,
    "think": False,
    "num_ctx": 0,                        # 0 = server default (Ollama)
    "custom_instructions": "",
    "disabled_skills": [],
    "desktop_control": True,             # mouse, keyboard and screenshots (asks once per run unless approvals are off)
    "vision_model": "",
    "comfy_enabled": True,               # ComfyUI image/video tools and the Image and Video tabs
    "comfy_url": "http://127.0.0.1:8188",                  # "" = automatic; else the model that describes screenshots for a text-only model
}


def resource_dir() -> Path:
    """Folder with bundled files (ui/, skills/), also inside the PyInstaller one-file exe."""
    base = getattr(sys, "_MEIPASS", None)
    return Path(base) / "mobileagent" if base else Path(__file__).resolve().parent


class Settings:
    def __init__(self):
        self._lock = threading.Lock()
        self.data = dict(DEFAULTS)
        try:
            self.data.update(json.loads(SETTINGS_FILE.read_text("utf-8")))
        except Exception:
            pass

    def get(self, k, default=None):
        return self.data.get(k, DEFAULTS.get(k, default))

    def update(self, changes: dict):
        with self._lock:
            for k, v in changes.items():
                if k in DEFAULTS:
                    self.data[k] = v
            DATA_DIR.mkdir(parents=True, exist_ok=True)
            tmp = SETTINGS_FILE.with_suffix(".tmp")
            tmp.write_text(json.dumps(self.data, indent=2), "utf-8")
            tmp.replace(SETTINGS_FILE)

    def public(self) -> dict:
        d = dict(self.data)
        d["openai_key_set"] = bool(d.get("openai_key"))
        d["openai_key"] = ""
        return d

    @property
    def workspace(self) -> Path:
        p = Path(os.path.expandvars(os.path.expanduser(self.get("workspace") or DEFAULTS["workspace"])))
        p.mkdir(parents=True, exist_ok=True)
        return p


class ChatStore:
    def __init__(self):
        CHATS_DIR.mkdir(parents=True, exist_ok=True)

    def save(self, conv: dict):
        if not conv.get("messages"):
            return
        tmp = CHATS_DIR / (conv["id"] + ".tmp")
        tmp.write_text(json.dumps(conv), "utf-8")
        tmp.replace(CHATS_DIR / (conv["id"] + ".json"))

    def load(self, cid: str) -> dict | None:
        try:
            return json.loads((CHATS_DIR / (cid + ".json")).read_text("utf-8"))
        except Exception:
            return None

    def delete(self, cid: str):
        try:
            (CHATS_DIR / (cid + ".json")).unlink()
        except FileNotFoundError:
            pass

    def list(self) -> list[dict]:
        out = []
        for f in CHATS_DIR.glob("*.json"):
            try:
                c = json.loads(f.read_text("utf-8"))
                out.append({"id": c["id"], "title": c.get("title", "Chat"), "updated": c.get("updated", f.stat().st_mtime)})
            except Exception:
                continue
        return sorted(out, key=lambda c: c["updated"], reverse=True)[:200]


def new_conversation() -> dict:
    return {"id": uuid.uuid4().hex, "title": "New chat", "messages": [], "text_mode": False, "updated": 0}
