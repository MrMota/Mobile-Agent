"""File checkpoints for Undo (a port of the phone app's Checkpoints.kt).

Before a tool changes a path, its current state is copied to
DATA_DIR/checkpoints/<conversation>/<checkpoint>/. Restoring puts every path back, or deletes
paths that did not exist before. Changes made by run_command or other programs are not recorded.
"""
from __future__ import annotations

import itertools
import re
import shutil
import threading
import time
from pathlib import Path

from .config import DATA_DIR

BASE = DATA_DIR / "checkpoints"
MAX_BYTES = 50 * 1024 * 1024
MAX_AGE_S = 14 * 24 * 3600
MANIFEST = "manifest.tsv"
UNDONE = "undone"
_counter = itertools.count()
_lock = threading.Lock()


def conversation_dir(conversation_id: str) -> Path:
    return BASE / re.sub(r"[^A-Za-z0-9_-]", "_", conversation_id)


def _size(p: Path, stop_at: int) -> int:
    if p.is_file():
        return p.stat().st_size
    total = 0
    for f in p.rglob("*"):
        try:
            if f.is_file():
                total += f.stat().st_size
        except OSError:
            pass
        if total > stop_at:
            break
    return total


def _remove(p: Path):
    if p.is_dir() and not p.is_symlink():
        shutil.rmtree(p)
    elif p.exists() or p.is_symlink():
        p.unlink()


class Recorder:
    """Records the "before" state of the paths one tool call touches."""

    def __init__(self, conversation_id: str, tool_name: str):
        with _lock:
            n = next(_counter) % 1000
        self.name = f"{int(time.time() * 1000):013d}-{n:03d}-{re.sub(r'[^A-Za-z0-9_]', '_', tool_name)[:40]}"
        self.dir = conversation_dir(conversation_id) / self.name
        self.lines: list[str] = []
        self.seen: set[str] = set()
        self.skipped: list[str] = []

    def snapshot(self, p: Path) -> bool:
        """Call before changing p. Returns False when it is too big to back up (that change has no undo)."""
        path = str(Path(p).absolute())
        if path in self.seen:
            return True
        self.seen.add(path)
        p = Path(path)
        if not p.exists():
            self.lines.append(f"new\t-\t{path}")
            return True
        if _size(p, MAX_BYTES + 1) > MAX_BYTES:
            self.skipped.append(path)
            return False
        blob = self.dir / "blobs" / str(len(self.lines))
        blob.parent.mkdir(parents=True, exist_ok=True)
        if p.is_dir():
            shutil.copytree(p, blob, symlinks=True)
        else:
            shutil.copy2(p, blob)
        self.lines.append(f"old\t{blob.name}\t{path}")
        return True

    def commit(self) -> str | None:
        """Writes the manifest; returns the checkpoint name, or None when nothing was recorded."""
        if not self.lines:
            shutil.rmtree(self.dir, ignore_errors=True)
            return None
        self.dir.mkdir(parents=True, exist_ok=True)
        (self.dir / MANIFEST).write_text("\n".join(self.lines), "utf-8")
        return self.name


def restore(conversation_id: str, name: str) -> list[str]:
    """Puts back the files of one checkpoint. Returns the restored paths."""
    d = conversation_dir(conversation_id) / name
    manifest = d / MANIFEST
    if not manifest.is_file() or (d / UNDONE).exists():
        return []
    restored = []
    for line in reversed(manifest.read_text("utf-8").splitlines()):
        parts = line.split("\t", 2)
        if len(parts) < 3:
            continue
        kind, blob_name, path = parts
        target = Path(path)
        _remove(target)
        if kind == "old":
            blob = d / "blobs" / blob_name
            target.parent.mkdir(parents=True, exist_ok=True)
            if blob.is_dir():
                shutil.copytree(blob, target, symlinks=True)
            else:
                shutil.copy2(blob, target)
        restored.append(path)
    (d / UNDONE).write_text("1", "utf-8")
    return restored


def restore_all(conversation_id: str, names: list[str]) -> list[str]:
    """Restores several checkpoints newest first, so later changes are unwound before earlier ones."""
    out: list[str] = []
    for n in sorted(names, reverse=True):
        for p in restore(conversation_id, n):
            if p not in out:
                out.append(p)
    return out


def delete_conversation(conversation_id: str):
    shutil.rmtree(conversation_dir(conversation_id), ignore_errors=True)


def prune(max_age_s: float = MAX_AGE_S):
    """Deletes checkpoints older than two weeks."""
    if not BASE.is_dir():
        return
    now = time.time()
    for conv in BASE.iterdir():
        if not conv.is_dir():
            continue
        for cp in conv.iterdir():
            try:
                if now - cp.stat().st_mtime > max_age_s:
                    shutil.rmtree(cp, ignore_errors=True)
            except OSError:
                pass
        try:
            next(conv.iterdir())
        except StopIteration:
            conv.rmdir()
        except OSError:
            pass
