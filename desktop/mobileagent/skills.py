"""SKILL.md instruction packs in <workspace>/skills. Bundled skills are refreshed when the app version changes."""
from __future__ import annotations

import re
import shutil
from pathlib import Path

from .config import VERSION, resource_dir


def _front(text: str) -> dict:
    m = re.match(r"^---\s*\n(.*?)\n---\s*\n", text, re.S)
    out = {}
    if m:
        for line in m.group(1).splitlines():
            if ":" in line:
                k, v = line.split(":", 1)
                out[k.strip()] = v.strip().strip('"').strip("'")
    return out


class Skills:
    def __init__(self, settings):
        self.settings = settings

    @property
    def dir(self) -> Path:
        d = self.settings.workspace / "skills"
        d.mkdir(parents=True, exist_ok=True)
        return d

    def ensure_bundled(self):
        src = resource_dir() / "skills"
        if not src.is_dir():
            return
        marker = self.dir / ".bundled-version"
        upgraded = (marker.read_text().strip() if marker.is_file() else "") != VERSION
        for s in src.iterdir():
            if not s.is_dir():
                continue
            target = self.dir / s.name
            sk = target / "SKILL.md"
            if not sk.exists():
                shutil.copytree(s, target, dirs_exist_ok=True)
            elif upgraded:
                bundled = (s / "SKILL.md").read_text("utf-8")
                if sk.read_text("utf-8", errors="replace") != bundled:
                    shutil.copy2(sk, target / "SKILL.md.bak")
                shutil.copytree(s, target, dirs_exist_ok=True)
        if upgraded:
            marker.write_text(VERSION)

    def list(self) -> list[dict]:
        disabled = set(self.settings.get("disabled_skills") or [])
        out = []
        for d in sorted(self.dir.iterdir()) if self.dir.is_dir() else []:
            f = d / "SKILL.md"
            if not f.is_file():
                continue
            meta = _front(f.read_text("utf-8", errors="replace"))
            name = meta.get("name") or d.name
            out.append({"name": name, "folder": d.name, "description": meta.get("description", ""), "enabled": name not in disabled,
                        "path": str(f)})
        return out

    def read(self, name: str) -> str | None:
        for s in self.list():
            if s["name"] == name or s["folder"] == name:
                text = Path(s["path"]).read_text("utf-8", errors="replace")
                files = [p.relative_to(Path(s["path"]).parent).as_posix() for p in Path(s["path"]).parent.rglob("*")
                         if p.is_file() and p.name != "SKILL.md"][:40]
                extra = ("\n\nOther files in this skill (read with read_file):\n" + "\n".join(f"- {Path(s['path']).parent / f}" for f in files)) if files else ""
                return f"# Skill: {s['name']}\nFolder: {Path(s['path']).parent}\n\n{text}{extra}"
        return None

    def create(self, name: str, description: str, instructions: str) -> str:
        slug = re.sub(r"[^a-z0-9-]+", "-", name.lower()).strip("-") or "skill"
        d = self.dir / slug
        d.mkdir(parents=True, exist_ok=True)
        desc = description.replace("\n", " ").strip()
        (d / "SKILL.md").write_text(f"---\nname: {slug}\ndescription: {desc}\n---\n\n{instructions.strip()}\n", "utf-8")
        return str(d / "SKILL.md")
