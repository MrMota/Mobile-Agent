"""Finds the build toolchains on this PC: JDK, Android SDK (build-tools, platform, adb) and Python."""
from __future__ import annotations

import glob
import os
import re
import shutil
import subprocess
import sys
from functools import lru_cache
from pathlib import Path

CREATE_NO_WINDOW = 0x08000000 if os.name == "nt" else 0
LOCAL = Path(os.environ.get("LOCALAPPDATA") or Path.home() / "AppData/Local")
DATA = Path(os.environ.get("APPDATA") or Path.home()) / "MobileAgent"
GAME_VENV = DATA / "gamebuild-venv"
KEYSTORE = DATA / "debug.jks"


def _ver(p: str) -> tuple:
    return tuple(int(x) for x in re.findall(r"\d+", Path(p).name)[:3]) or (0,)


@lru_cache(maxsize=1)
def find_jdk() -> Path | None:
    cands = []
    jh = os.environ.get("JAVA_HOME")
    if jh:
        cands.append(Path(jh))
    javac = shutil.which("javac")
    if javac:
        cands.append(Path(javac).resolve().parent.parent)
    for pat in (r"C:\Program Files\Java\jdk*", r"C:\Program Files\Eclipse Adoptium\jdk*", r"C:\Program Files\Microsoft\jdk*",
                r"C:\Program Files\Zulu\zulu*", r"C:\Program Files\Amazon Corretto\jdk*", r"C:\Program Files\Android\Android Studio\jbr",
                str(LOCAL / "Programs" / "Eclipse Adoptium" / "jdk*")):
        cands += sorted((Path(p) for p in glob.glob(pat)), key=lambda p: _ver(str(p)), reverse=True)
    for c in cands:
        if (c / "bin" / "javac.exe").is_file() or (c / "bin" / "javac").is_file():
            return c
    return None


@lru_cache(maxsize=1)
def find_sdk() -> Path | None:
    cands = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"), str(LOCAL / "Android" / "Sdk"),
             r"C:\Android\Sdk", r"C:\Android\sdk", r"C:\Android"]
    for c in cands:
        if c and (Path(c) / "platforms").is_dir():
            return Path(c)
    return None


def build_tools(sdk: Path | None) -> Path | None:
    if not sdk:
        return None
    dirs = [d for d in (sdk / "build-tools").glob("*") if (d / "aapt2.exe").exists() or (d / "aapt2").exists()]
    return max(dirs, key=lambda d: _ver(d.name)) if dirs else None


def platform_jar(sdk: Path | None) -> tuple[Path | None, int]:
    if not sdk:
        return None, 0
    best, api = None, 0
    for d in (sdk / "platforms").glob("android-*"):
        m = re.match(r"android-(\d+)$", d.name)
        if m and (d / "android.jar").is_file() and int(m.group(1)) > api:
            best, api = d / "android.jar", int(m.group(1))
    return best, api


def adb(sdk: Path | None = None) -> Path | None:
    sdk = sdk or find_sdk()
    if sdk and (sdk / "platform-tools" / "adb.exe").is_file():
        return sdk / "platform-tools" / "adb.exe"
    w = shutil.which("adb")
    return Path(w) if w else None


def _is_real_python(p: str) -> bool:
    if not p or "WindowsApps" in p:
        return False
    if getattr(sys, "frozen", False) and Path(p).resolve() == Path(sys.executable).resolve():
        return False
    try:
        r = subprocess.run([p, "-c", "import sys,venv;print(sys.version_info[:2])"], capture_output=True, text=True,
                           timeout=15, creationflags=CREATE_NO_WINDOW, env=clean_env())
        return r.returncode == 0
    except Exception:
        return False


@lru_cache(maxsize=1)
def find_python() -> Path | None:
    cands = []
    if not getattr(sys, "frozen", False):
        cands.append(sys.executable)
    py = shutil.which("py")
    if py:
        try:
            r = subprocess.run([py, "-3", "-c", "import sys;print(sys.executable)"], capture_output=True, text=True, timeout=15,
                               creationflags=CREATE_NO_WINDOW, env=clean_env())
            if r.returncode == 0:
                cands.append(r.stdout.strip())
        except Exception:
            pass
    w = shutil.which("python")
    if w:
        cands.append(w)
    cands += sorted(glob.glob(str(LOCAL / "Programs" / "Python" / "Python3*" / "python.exe")), key=_ver, reverse=True)
    cands += sorted(glob.glob(r"C:\Program Files\Python3*\python.exe"), key=_ver, reverse=True)
    for c in cands:
        if c and _is_real_python(c):
            return Path(c)
    return None


def game_python() -> Path:
    return GAME_VENV / "Scripts" / "python.exe"


def clean_env() -> dict:
    """Environment for child processes, without the one-file exe's private variables."""
    env = {k: v for k, v in os.environ.items() if not k.startswith(("_PYI", "_MEI")) and k not in ("TCL_LIBRARY", "TK_LIBRARY", "PYTHONHOME", "PYTHONPATH")}
    base = getattr(sys, "_MEIPASS", None)
    if base:
        env["PATH"] = os.pathsep.join(p for p in env.get("PATH", "").split(os.pathsep) if not p.startswith(base))
    return env


def tool_env() -> dict:
    """clean_env plus the JDK, Android SDK and Python on PATH, so the agent's commands find them."""
    env = clean_env()
    extra = []
    jdk = find_jdk()
    if jdk:
        env["JAVA_HOME"] = str(jdk)
        extra.append(str(jdk / "bin"))
    sdk = find_sdk()
    if sdk:
        env["ANDROID_HOME"] = env["ANDROID_SDK_ROOT"] = str(sdk)
        bt = build_tools(sdk)
        if bt:
            extra.append(str(bt))
        extra += [str(sdk / "platform-tools"), str(sdk / "cmdline-tools" / "latest" / "bin")]
    if game_python().is_file():
        extra.append(str(GAME_VENV / "Scripts"))
    py = find_python()
    if py:
        extra += [str(py.parent), str(py.parent / "Scripts")]
    env["PATH"] = os.pathsep.join(extra + [env.get("PATH", "")])
    env["PYTHONIOENCODING"] = "utf-8"
    return env


def refresh():
    for f in (find_jdk, find_sdk, find_python):
        f.cache_clear()
