"""Android APK and PC game build tools for the agent, plus the one-click toolchain setup used by Settings."""
from __future__ import annotations

import contextlib
import io
import json
import os
import re
import runpy
import shutil
import subprocess
import sys
import time
import urllib.request
import zipfile
from pathlib import Path

from . import buildenv as be
from .config import resource_dir
from .tools import BACKGROUND, Param, Tool, READ, WRITE, RISKY, Ctx, clip, human, run_process

TEMPLATES = resource_dir() / "templates"


def _run(c: Ctx, args, cwd: Path, timeout=600, env=None) -> tuple[int, str]:
    return run_process([str(a) for a in args], cwd, timeout, c.cancel, env=env or be.tool_env(), progress=c.progress,
                       shell_cmd=Path(str(args[0])).name)


# ======================= Android =======================

def android_status() -> dict:
    sdk = be.find_sdk()
    jdk = be.find_jdk()
    bt = be.build_tools(sdk)
    jar, api = be.platform_jar(sdk)
    a = be.adb(sdk)
    items = [
        ("JDK (javac, keytool)", bool(jdk), str(jdk or "not found")),
        ("Android SDK", bool(sdk), str(sdk or "not found")),
        ("build-tools (aapt2, d8, apksigner, zipalign)", bool(bt), str(bt or "not found")),
        ("android.jar (platform)", bool(jar), f"API {api}: {jar}" if jar else "not found"),
        ("adb (install on a phone)", bool(a), str(a or "optional: platform-tools not found")),
    ]
    ready = all(ok for name, ok, _ in items[:4])
    return {"ready": ready, "items": items}


def t_android_doctor(c: Ctx, a):
    be.refresh()
    st = android_status()
    lines = [f"  {'OK     ' if ok else 'MISSING'} {name}: {detail}" for name, ok, detail in st["items"]]
    if st["ready"]:
        lines.append("READY: android_new_project / android_build will work")
    else:
        lines.append("NOT READY: ask the user to open Mobile Agent > Settings > Build tools and click Set up Android "
                     "(installs a JDK and the Android SDK; it needs their OK because it accepts the SDK license).")
    return "\n".join(lines)


def _conf(d: Path) -> dict:
    conf = {"APP_NAME": "app", "MIN_SDK": "24", "TARGET_SDK": "auto", "VERSION_CODE": "1", "VERSION_NAME": "1.0"}
    f = d / "apkbuild.conf"
    if f.is_file():
        for line in f.read_text("utf-8", errors="replace").splitlines():
            m = re.match(r"\s*([A-Z_]+)\s*=\s*(.*)$", line)
            if m:
                conf[m.group(1)] = m.group(2).strip().strip('"').strip("'")
    return conf


def run_apkcheck(project: Path) -> tuple[int, str]:
    script = resource_dir() / "apkcheck.py"
    ns = runpy.run_path(str(script), run_name="apkcheck_run")
    buf = io.StringIO()
    old = sys.argv
    sys.argv = ["apkcheck", str(project)]
    try:
        with contextlib.redirect_stdout(buf):
            code = ns["main"]()
    finally:
        sys.argv = old
    return int(code or 0), buf.getvalue()


def _fill(text: str, pkg: str, name: str) -> str:
    return text.replace("__PKG__", pkg).replace("__NAME__", name)


def t_android_new_project(c: Ctx, a):
    d = c.path(a["dir"])
    pkg, name = a["package"].strip(), (a.get("app_name") or "My App").strip()
    if not re.match(r"^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$", pkg):
        return "Error: package must look like com.example.app (lowercase letters, digits, dots)"
    if d.exists() and any(d.iterdir()):
        return f"Error: {d} is not empty. Pick a new folder."
    src = TEMPLATES / "android"
    for f in src.rglob("*.tmpl"):
        rel = f.relative_to(src).as_posix()[:-5].replace("__PKGPATH__", pkg.replace(".", "/"))
        out = d / rel
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(_fill(f.read_text("utf-8"), pkg, name), "utf-8", newline="\n")
    return (f"Created {c.show(d)} (package {pkg}) with MainActivity, CrashReporter and CrashActivity.\n"
            f"Files: apkbuild.conf, AndroidManifest.xml, res/, src/{pkg.replace('.', '/')}/\n"
            "Next: write the real app, then android_build.")


def t_android_check(c: Ctx, a):
    code, out = run_apkcheck(c.path(a["dir"]))
    return out.strip()


def _keystore(c: Ctx, jdk: Path) -> Path:
    ks = be.KEYSTORE
    if not ks.is_file():
        ks.parent.mkdir(parents=True, exist_ok=True)
        _run(c, [jdk / "bin" / "keytool.exe", "-genkeypair", "-keystore", ks, "-storepass", "android", "-keypass", "android",
                 "-alias", "mobileagent", "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000", "-dname", "CN=Mobile Agent Builder"], ks.parent, 120)
    return ks


def t_android_build(c: Ctx, a):
    d = c.path(a["dir"]).resolve()
    if not (d / "AndroidManifest.xml").is_file() or not (d / "res").is_dir():
        return f"Error: {d} needs AndroidManifest.xml and res/ (create it with android_new_project)."
    st = android_status()
    if not st["ready"]:
        return "Error: the Android toolchain is not ready.\n" + t_android_doctor(c, {})
    sdk, jdk = be.find_sdk(), be.find_jdk()
    bt = be.build_tools(sdk)
    jar, api = be.platform_jar(sdk)
    conf = _conf(d)
    min_sdk = int(conf["MIN_SDK"] or 24)
    target = api if conf["TARGET_SDK"] in ("", "auto") else int(conf["TARGET_SDK"])
    log = []

    def step(name):
        log.append("==> " + name)
        c.progress(name)

    def need(code, out, what):
        if code != 0:
            raise RuntimeError(f"{what} failed:\n{clip(out.strip(), 12000)}")

    try:
        step("Checking for crash bugs")
        code, out = run_apkcheck(d)
        log.append(out.strip())
        if code != 0:
            return "\n".join(log) + "\n\nBUILD STOPPED: apkcheck found errors. Fix every ERROR line (each says why it crashes and how to fix it), then build again."
        out_dir = d / "build"
        shutil.rmtree(out_dir, ignore_errors=True)
        for sub in ("gen", "classes", "dex"):
            (out_dir / sub).mkdir(parents=True)

        step("Compiling resources")
        need(*_run(c, [bt / "aapt2.exe", "compile", "--dir", d / "res", "-o", out_dir / "res.zip"], d), "aapt2 compile")
        step(f"Linking (min {min_sdk}, target {target})")
        args = [bt / "aapt2.exe", "link", "-o", out_dir / "unsigned.apk", "-I", jar, "--manifest", d / "AndroidManifest.xml",
                "--java", out_dir / "gen", "--min-sdk-version", min_sdk, "--target-sdk-version", target,
                "--version-code", conf["VERSION_CODE"], "--version-name", conf["VERSION_NAME"], "--auto-add-overlay"]
        if (d / "assets").is_dir():
            args += ["-A", d / "assets"]
        need(*_run(c, args + [out_dir / "res.zip"], d), "aapt2 link")

        step("Compiling Java")
        libs = sorted((d / "libs").glob("*.jar")) if (d / "libs").is_dir() else []
        sources = [str(p) for p in list((d / "src").rglob("*.java")) + list((out_dir / "gen").rglob("*.java"))]
        if not any(str(d / "src") in s for s in sources):
            return f"Error: no .java files in {d / 'src'}"
        (out_dir / "sources.txt").write_text("\n".join('"' + s.replace("\\", "/") + '"' for s in sources), "utf-8")
        cp = os.pathsep.join([str(jar)] + [str(l) for l in libs])
        need(*_run(c, [jdk / "bin" / "javac.exe", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-nowarn", "-Xlint:-options",
                       "-classpath", cp, "-d", out_dir / "classes", "@" + str(out_dir / "sources.txt")], d), "javac")

        step("Dexing")
        classes_jar = out_dir / "classes.jar"
        with zipfile.ZipFile(classes_jar, "w", zipfile.ZIP_DEFLATED) as z:
            for f in (out_dir / "classes").rglob("*.class"):
                z.write(f, f.relative_to(out_dir / "classes").as_posix())
        need(*_run(c, [bt / "d8.bat", "--release", "--min-api", min_sdk, "--lib", jar, "--output", out_dir / "dex", classes_jar] + libs, d), "d8")

        step("Packaging")
        with zipfile.ZipFile(out_dir / "unsigned.apk", "a", zipfile.ZIP_DEFLATED) as z:
            for f in sorted((out_dir / "dex").glob("classes*.dex")):
                z.write(f, f.name)
            if (d / "lib").is_dir():
                for f in (d / "lib").rglob("*"):
                    if f.is_file():
                        z.write(f, f.relative_to(d).as_posix(), compress_type=zipfile.ZIP_STORED)
        aligned = out_dir / "aligned.apk"
        need(*_run(c, [bt / "zipalign.exe", "-p", "-f", "4", out_dir / "unsigned.apk", aligned], d), "zipalign")

        step("Signing")
        ks = _keystore(c, jdk)
        safe = re.sub(r"[^A-Za-z0-9._-]", "", conf["APP_NAME"]) or "app"
        apk = out_dir / f"{safe}.apk"
        need(*_run(c, [bt / "apksigner.bat", "sign", "--ks", ks, "--ks-pass", "pass:android", "--key-pass", "pass:android",
                       "--ks-key-alias", "mobileagent", "--out", apk, aligned], d), "apksigner sign")
        need(*_run(c, [bt / "apksigner.bat", "verify", apk], d), "apksigner verify")
    except RuntimeError as e:
        return "\n".join(log) + f"\n\nBUILD FAILED. {e}\nFix the first error above, then build again."
    return "\n".join(log) + f"\n\nBUILD SUCCESSFUL: {apk} ({human(apk.stat().st_size)})\nNext: android_install to test it on a phone or emulator."


def _devices(c: Ctx, adb: Path) -> list[str]:
    code, out = _run(c, [adb, "devices"], Path.cwd(), 30)
    return [l.split()[0] for l in out.splitlines()[1:] if l.strip().endswith("device")]


def t_android_install(c: Ctx, a):
    adb = be.adb()
    if not adb:
        return "Error: adb not found (Android SDK platform-tools). Use Settings > Build tools > Set up Android."
    apk = c.path(a["apk"])
    if not apk.is_file():
        return f"Error: not found: {apk}"
    devs = _devices(c, adb)
    if not devs:
        avds = ""
        emu = (be.find_sdk() or Path("-")) / "emulator" / "emulator.exe"
        if emu.is_file():
            _, avds = _run(c, [emu, "-list-avds"], Path.cwd(), 30)
        return ("No phone or emulator connected. Ask the user to plug in their phone with USB debugging on "
                "(Settings > Developer options), or start an emulator." + (f"\nEmulators on this PC:\n{avds.strip()}\nStart one with start_process: "
                f"& '{emu}' -avd <name>" if avds.strip() else ""))
    serial = a.get("device") or devs[0]
    code, out = _run(c, [adb, "-s", serial, "install", "-r", "-t", apk], apk.parent, 300)
    res = f"adb install on {serial}: exit {code}\n{out.strip()}"
    if code == 0 and a.get("launch", True):
        pkg = a.get("package") or _apk_package(apk)
        if pkg:
            _run(c, [adb, "-s", serial, "logcat", "-c"], apk.parent, 30)
            _run(c, [adb, "-s", serial, "shell", "monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1"], apk.parent, 60)
            time.sleep(3)
            res += f"\nLaunched {pkg}. Check it with android_logs(package) for crashes."
    return res


def _apk_package(apk: Path) -> str:
    bt = be.build_tools(be.find_sdk())
    aapt = bt / "aapt.exe" if bt else None
    if aapt and aapt.is_file():
        r = subprocess.run([str(aapt), "dump", "badging", str(apk)], capture_output=True, text=True, creationflags=be.CREATE_NO_WINDOW)
        m = re.search(r"package: name='([^']+)'", r.stdout)
        if m:
            return m.group(1)
    return ""


def t_android_logs(c: Ctx, a):
    adb = be.adb()
    if not adb:
        return "Error: adb not found."
    devs = _devices(c, adb)
    if not devs:
        return "No device connected."
    serial = a.get("device") or devs[0]
    pkg = a.get("package", "")
    _, crash = _run(c, [adb, "-s", serial, "logcat", "-d", "-b", "crash", "-t", "200"], Path.cwd(), 60)
    _, errs = _run(c, [adb, "-s", serial, "logcat", "-d", "-t", "400", "*:E"], Path.cwd(), 60)
    if pkg:
        errs = "\n".join(l for l in errs.splitlines() if pkg in l or "AndroidRuntime" in l or "FATAL" in l)
    _, files = _run(c, [adb, "-s", serial, "shell", "ls", "-t", "/sdcard/Download/MobileAgent/crashes/"], Path.cwd(), 30)
    newest = next((f.strip() for f in files.splitlines() if f.strip().endswith(".txt") and (not pkg or pkg in f)), "")
    report = ""
    if newest:
        _, report = _run(c, [adb, "-s", serial, "shell", "cat", f"/sdcard/Download/MobileAgent/crashes/{newest}"], Path.cwd(), 30)
    return clip(f"--- crash buffer ---\n{crash.strip() or '(empty)'}\n\n--- errors ---\n{errs.strip() or '(none)'}\n\n"
                f"--- newest CrashReporter file ---\n{(newest + chr(10) + report.strip()) if newest else '(none)'}", 20000)


# ======================= PC games (Python + pygame) =======================

def games_status() -> dict:
    py = be.find_python()
    vpy = be.game_python()
    have_venv = vpy.is_file()
    mods = {}
    if have_venv:
        r = subprocess.run([str(vpy), "-c", "import importlib.util as u;print(','.join(m for m in ('pygame','PyInstaller') if u.find_spec(m)))"],
                           capture_output=True, text=True, creationflags=be.CREATE_NO_WINDOW, env=be.clean_env(), timeout=60)
        mods = {m: True for m in r.stdout.strip().split(",") if m}
    items = [
        ("Python 3", bool(py), str(py or "not found")),
        ("Game build environment", have_venv, str(be.GAME_VENV) if have_venv else "not created"),
        ("pygame", "pygame" in mods, "installed" if "pygame" in mods else "missing"),
        ("PyInstaller (makes the game .exe)", "PyInstaller" in mods, "installed" if "PyInstaller" in mods else "missing"),
    ]
    return {"ready": all(ok for _, ok, _ in items), "items": items}


def setup_games(c: Ctx) -> str:
    py = be.find_python()
    if not py:
        return "Python 3 is not installed. Use Settings > Build tools > Set up PC games (installs Python with winget)."
    log = []
    if not be.game_python().is_file():
        c.progress("Creating the game build environment")
        code, out = _run(c, [py, "-m", "venv", be.GAME_VENV], be.DATA, 300)
        log.append(f"venv: exit {code} {out.strip()}")
        if code != 0:
            return "\n".join(log)
    c.progress("Installing pygame and PyInstaller")
    code, out = _run(c, [be.game_python(), "-m", "pip", "install", "--disable-pip-version-check", "-q", "--upgrade", "pygame", "pyinstaller"], be.DATA, 1200)
    log.append(f"pip install pygame pyinstaller: exit {code}\n{out.strip()[-3000:]}")
    return "\n".join(log)


def t_game_doctor(c: Ctx, a):
    st = games_status()
    pre = ""
    if a.get("fix") and not st["ready"] and be.find_python():
        pre = setup_games(c) + "\n\n"
        st = games_status()
    lines = [f"  {'OK     ' if ok else 'MISSING'} {name}: {detail}" for name, ok, detail in st["items"]]
    lines.append("READY: game_new_project / game_test / game_package will work" if st["ready"] else
                 ("NOT READY: run game_doctor with fix=true" if be.find_python() else
                  "NOT READY: ask the user to click Settings > Build tools > Set up PC games (installs Python)."))
    return pre + "\n".join(lines)


def t_game_new_project(c: Ctx, a):
    d = c.path(a["dir"])
    name = (a.get("name") or "My Game").strip()
    if d.exists() and any(d.iterdir()):
        return f"Error: {d} is not empty. Pick a new folder."
    src = TEMPLATES / "pygame"
    for f in src.rglob("*"):
        if f.is_file():
            out = d / f.relative_to(src).as_posix().removesuffix(".tmpl")
            out.parent.mkdir(parents=True, exist_ok=True)
            if f.suffix == ".tmpl":
                out.write_text(f.read_text("utf-8").replace("__NAME__", name), "utf-8", newline="\n")
            else:
                shutil.copy2(f, out)
    (d / "assets").mkdir(exist_ok=True)
    return (f"Created {c.show(d)}: main.py (menu, play, pause, game over, high score, particles), game.json, assets/.\n"
            "Next: write the real game in main.py, then game_test, game_run, game_package.")


def _game_env(extra=None) -> dict:
    env = be.tool_env()
    env.update(extra or {})
    return env


GAME_TEST_RUNNER = r"""
import os, random, runpy, sys, threading, time, traceback
secs = float(sys.argv[2])
os.chdir(os.path.dirname(os.path.abspath(sys.argv[1])))
sys.path.insert(0, os.getcwd())
state = {"frames": 0}

def finish():
    time.sleep(secs)
    print(f"\n[game_test] still running after {secs:.0f} s with no crash ({state['frames']} screen updates)", flush=True)
    os._exit(0)

def press():
    # real input so the play state runs, not only the menu: Enter/Space to start, then arrows, WASD, space, clicks
    try:
        import pygame
    except Exception:
        return
    keys = [pygame.K_LEFT, pygame.K_RIGHT, pygame.K_UP, pygame.K_DOWN, pygame.K_a, pygame.K_d, pygame.K_w, pygame.K_s, pygame.K_SPACE]
    time.sleep(0.6)
    n = 0
    while True:
        try:
            if pygame.display.get_init() and pygame.display.get_surface() is not None:
                k = pygame.K_RETURN if n % 15 == 0 else (pygame.K_SPACE if n % 15 == 1 else random.choice(keys))
                pygame.event.post(pygame.event.Event(pygame.KEYDOWN, key=k, mod=0, unicode="", scancode=0))
                pygame.event.post(pygame.event.Event(pygame.KEYUP, key=k, mod=0, unicode="", scancode=0))
                if n % 10 == 5:
                    w, h = pygame.display.get_surface().get_size()
                    pos = (random.randint(0, w - 1), random.randint(0, h - 1))
                    pygame.event.post(pygame.event.Event(pygame.MOUSEBUTTONDOWN, pos=pos, button=1))
                    pygame.event.post(pygame.event.Event(pygame.MOUSEBUTTONUP, pos=pos, button=1))
                n += 1
        except Exception:
            pass
        time.sleep(0.12)

try:
    import pygame
    _flip, _update = pygame.display.flip, pygame.display.update
    def flip(*a, **k):
        state["frames"] += 1
        return _flip(*a, **k)
    def update(*a, **k):
        state["frames"] += 1
        return _update(*a, **k)
    pygame.display.flip, pygame.display.update = flip, update
except Exception:
    pass
threading.Thread(target=finish, daemon=True).start()
threading.Thread(target=press, daemon=True).start()
sys.argv = [sys.argv[1]]
try:
    runpy.run_path(sys.argv[0], run_name="__main__")
except SystemExit as e:
    code = e.code if isinstance(e.code, int) else (0 if e.code is None else 1)
    print(f"\n[game_test] the game quit by itself (exit {code}) before {secs:.0f} s", flush=True)
    os._exit(code)
except BaseException:
    traceback.print_exc()
    os._exit(1)
print(f"\n[game_test] the game returned before {secs:.0f} s ({state['frames']} screen updates)", flush=True)
os._exit(0)
"""


def t_game_test(c: Ctx, a):
    d = c.path(a["dir"])
    if not be.game_python().is_file():
        return "Error: the game build environment is missing. Run game_doctor with fix=true."
    entry = d / (a.get("entry") or "main.py")
    if not entry.is_file():
        return f"Error: {entry} not found"
    secs = min(max(int(a.get("seconds") or 8), 3), 60)
    runner = be.DATA / "game_test_runner.py"
    runner.parent.mkdir(parents=True, exist_ok=True)
    runner.write_text(GAME_TEST_RUNNER, "utf-8")
    env = _game_env({"SDL_VIDEODRIVER": "dummy", "SDL_AUDIODRIVER": "dummy", "MA_SMOKE_SECONDS": str(secs), "MA_AUTOPLAY": "1",
                     "PYTHONUNBUFFERED": "1", "PYGAME_HIDE_SUPPORT_PROMPT": "1"})
    code, out = run_process([str(be.game_python()), str(runner), str(entry), str(secs)], d, secs + 90, c.cancel, env=env,
                            progress=c.progress, shell_cmd="game test")
    out = out.strip()
    if code == 0 and "Traceback (most recent call last)" not in out:
        verdict = "PASSED: ran without crashing while pressing keys and clicking"
        if "returned before" in out or "quit by itself" in out:
            verdict = "PASSED, but the game closed by itself early: check that the main loop keeps running until the player quits"
        if "(0 screen updates)" in out:
            verdict = "WARNING: no crash, but the game never drew a frame (pygame.display.flip/update was not called)"
    else:
        verdict = "FAILED: the game crashed. Fix the first error in the traceback (in your files), then test again"
    return f"{verdict} (headless, {secs} s, exit {code})\n{clip(out, 12000) or '(no output)'}"


def t_game_run(c: Ctx, a):
    d = c.path(a["dir"])
    if not be.game_python().is_file():
        return "Error: the game build environment is missing. Run game_doctor with fix=true."
    info = BACKGROUND.start(f"& '{be.game_python()}' main.py", d, c.workspace / ".logs")
    time.sleep(3)
    return f"Game window started (pid {info['pid']}). The user can play it now.\n" + BACKGROUND.status(info["pid"])


def t_game_package(c: Ctx, a):
    d = c.path(a["dir"]).resolve()
    if not (d / "main.py").is_file():
        return f"Error: {d / 'main.py'} not found"
    if not be.game_python().is_file():
        return "Error: the game build environment is missing. Run game_doctor with fix=true."
    meta = {}
    try:
        meta = json.loads((d / "game.json").read_text("utf-8"))
    except Exception:
        pass
    name = re.sub(r"[^A-Za-z0-9 _.-]", "", a.get("name") or meta.get("name") or d.name).strip() or "Game"
    args = [be.game_python(), "-m", "PyInstaller", "--noconfirm", "--clean", "--onefile", "--windowed", "--name", name,
            "--distpath", d / "dist", "--workpath", d / "build", "--specpath", d / "build"]
    if (d / "assets").is_dir():
        args += ["--add-data", f"{d / 'assets'}{os.pathsep}assets"]
    if (d / "game.json").is_file():
        args += ["--add-data", f"{d / 'game.json'}{os.pathsep}."]
    if (d / "icon.ico").is_file():
        args += ["--icon", d / "icon.ico"]
    code, out = _run(c, args + [d / "main.py"], d, 1800)
    exe = d / "dist" / f"{name}.exe"
    if code != 0 or not exe.is_file():
        return f"PACKAGING FAILED (exit {code}):\n{clip(out.strip(), 12000)}"
    return f"Built {exe} ({human(exe.stat().st_size)}). It runs on any Windows PC without Python. Test it with start_process: & '{exe}'"


# ======================= one-click setup (from Settings; the user clicks it) =======================

def _latest_cmdline_tools_url() -> str:
    try:
        with urllib.request.urlopen("https://dl.google.com/android/repository/repository2-3.xml", timeout=60) as r:
            xml = r.read().decode("utf-8", "replace")
        names = re.findall(r"commandlinetools-win-(\d+)_latest\.zip", xml)
        if names:
            return f"https://dl.google.com/android/repository/commandlinetools-win-{max(names, key=int)}_latest.zip"
    except Exception:
        pass
    return "https://dl.google.com/android/repository/commandlinetools-win-13114758_latest.zip"


def setup_android(c: Ctx) -> str:
    """Installs a JDK (winget) and the Android SDK (cmdline-tools, platform-tools, platform, build-tools).
    Only called from the Settings button: clicking it is the user's acceptance of the JDK and SDK licenses."""
    log = []
    if not be.find_jdk():
        c.progress("Installing JDK 17 (winget)")
        code, out = _run(c, ["winget", "install", "-e", "--id", "EclipseAdoptium.Temurin.17.JDK", "--silent",
                             "--accept-package-agreements", "--accept-source-agreements"], Path.home(), 1800)
        log.append(f"JDK: exit {code}\n{out.strip()[-1500:]}")
        be.refresh()
        if not be.find_jdk():
            return "\n".join(log) + "\nThe JDK did not install. Install JDK 17 from https://adoptium.net, then click Set up again."
    sdk = be.find_sdk() or be.LOCAL / "Android" / "Sdk"
    sdkm = sdk / "cmdline-tools" / "latest" / "bin" / "sdkmanager.bat"
    if not sdkm.is_file():
        url = _latest_cmdline_tools_url()
        c.progress("Downloading Android command-line tools")
        tmp = be.DATA / "cmdline-tools.zip"
        tmp.parent.mkdir(parents=True, exist_ok=True)
        urllib.request.urlretrieve(url, tmp)
        stage = be.DATA / "cmdline-tools-unzip"
        shutil.rmtree(stage, ignore_errors=True)
        with zipfile.ZipFile(tmp) as z:
            z.extractall(stage)
        dest = sdk / "cmdline-tools" / "latest"
        shutil.rmtree(dest, ignore_errors=True)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(stage / "cmdline-tools"), str(dest))
        tmp.unlink(missing_ok=True)
        log.append(f"cmdline-tools: {dest}")
    _, api = be.platform_jar(be.find_sdk())
    pkgs = ["platform-tools"]
    if not be.build_tools(be.find_sdk()):
        pkgs.append("build-tools;35.0.0")
    if not api:
        pkgs.append("platforms;android-35")
    c.progress("Installing Android SDK packages (accepting the SDK license)")
    env = be.tool_env()
    env["JAVA_HOME"] = str(be.find_jdk())
    p = subprocess.Popen([str(sdkm), f"--sdk_root={sdk}"] + pkgs, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                         env=env, creationflags=be.CREATE_NO_WINDOW)
    out, _ = p.communicate(("y\n" * 40).encode(), timeout=3600)
    log.append(f"sdkmanager {' '.join(pkgs)}: exit {p.returncode}\n{out.decode('utf-8', 'replace').strip()[-2000:]}")
    if not os.environ.get("ANDROID_HOME"):
        subprocess.run(["setx", "ANDROID_HOME", str(sdk)], capture_output=True, creationflags=be.CREATE_NO_WINDOW)
    be.refresh()
    return "\n".join(log)


def setup_games_full(c: Ctx) -> str:
    log = []
    if not be.find_python():
        c.progress("Installing Python 3.12 (winget)")
        code, out = _run(c, ["winget", "install", "-e", "--id", "Python.Python.3.12", "--silent",
                             "--accept-package-agreements", "--accept-source-agreements"], Path.home(), 1800)
        log.append(f"Python: exit {code}\n{out.strip()[-1500:]}")
        be.refresh()
    log.append(setup_games(c))
    return "\n".join(log)


def tools() -> list[Tool]:
    S, I, B = "string", "integer", "boolean"
    return [
        Tool("android_doctor", "Check the Android build toolchain (JDK, SDK build-tools, android.jar, adb). Run once before building an APK.", [], READ, t_android_doctor),
        Tool("android_new_project", "Create a working Android app project (Java + XML, framework only, with a crash reporter) in an empty folder.",
             [Param("dir", S, "New project folder"), Param("package", S, "Package name like com.example.notes"), Param("app_name", S, "App name shown on the phone")], WRITE, t_android_new_project),
        Tool("android_check", "Run the crash checks (apkcheck) on a project without building.", [Param("dir", S, "Project folder")], READ, t_android_check),
        Tool("android_build", "Build a signed, installable APK from a project: crash checks, aapt2, javac, d8, zipalign, apksigner. Output: <dir>/build/<AppName>.apk",
             [Param("dir", S, "Project folder")], RISKY, t_android_build),
        Tool("android_install", "Install an APK on the connected phone or emulator with adb and launch it.",
             [Param("apk", S, "APK path"), Param("package", S, "Package to launch (read from the APK if empty)", False),
              Param("launch", B, "Launch after install (default true)", False), Param("device", S, "adb serial when several are connected", False)], RISKY, t_android_install),
        Tool("android_logs", "Read crash logs from the connected phone: logcat crash buffer, errors, and the newest CrashReporter file.",
             [Param("package", S, "App package to filter on", False), Param("device", S, "adb serial", False)], READ, t_android_logs),
        Tool("game_doctor", "Check the PC game toolchain (Python, pygame, PyInstaller). fix=true creates the build environment and installs pygame and PyInstaller.",
             [Param("fix", B, "Install what is missing (needs Python)", False)], RISKY, t_game_doctor),
        Tool("game_new_project", "Create a playable pygame starter (menu, play, pause, game over, high score, particles, screen shake) in an empty folder.",
             [Param("dir", S, "New project folder"), Param("name", S, "Game title")], WRITE, t_game_new_project),
        Tool("game_test", "Crash-test the game headless: runs it for a few seconds while pressing keys (Enter, arrows, WASD, space) and clicking. PASSED = no crash.",
             [Param("dir", S, "Project folder"), Param("seconds", I, "Seconds to run (default 8)", False),
              Param("entry", S, "Entry script (default main.py)", False)], RISKY, t_game_test),
        Tool("game_run", "Open the game in a window so the user can play it (runs in the background).", [Param("dir", S, "Project folder")], RISKY, t_game_run),
        Tool("game_package", "Package the game as one Windows .exe with PyInstaller (includes assets/). Output: <dir>/dist/<Name>.exe",
             [Param("dir", S, "Project folder"), Param("name", S, "Exe name (default from game.json)", False)], RISKY, t_game_package),
    ]
