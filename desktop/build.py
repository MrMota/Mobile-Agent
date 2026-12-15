"""Builds the standalone Mobile Agent desktop exe: python build.py  ->  ..\\output\\MobileAgent-Desktop-<version>.exe"""
import os
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from mobileagent.config import VERSION  # noqa: E402

PKG = HERE / "mobileagent"
OUT = HERE.parent / "output"
NAME = f"MobileAgent-Desktop-{VERSION}"
SEP = os.pathsep


def main():
    data = [
        (PKG / "ui", "mobileagent/ui"),
        (PKG / "skills", "mobileagent/skills"),
        (PKG / "templates", "mobileagent/templates"),
        (PKG / "comfyui", "mobileagent/comfyui"),
        (PKG / "apkcheck.py", "mobileagent"),
    ]
    args = [sys.executable, "-m", "PyInstaller", "--noconfirm", "--clean", "--onefile", "--windowed",
            "--name", NAME, "--icon", str(HERE / "icon.ico"),
            "--distpath", str(HERE / "dist"), "--workpath", str(HERE / "build"), "--specpath", str(HERE / "build"),
            "--collect-submodules", "webview", "--hidden-import", "clr", "--exclude-module", "tkinter",
            "--version-file", str(write_version_file())]
    for src, dest in data:
        args += ["--add-data", f"{src}{SEP}{dest}"]
    args.append(str(HERE / "run.py"))
    print(" ".join(args))
    subprocess.check_call(args, cwd=HERE)
    exe = HERE / "dist" / f"{NAME}.exe"
    OUT.mkdir(exist_ok=True)
    shutil.copy2(exe, OUT / exe.name)
    print(f"\nBuilt {OUT / exe.name} ({exe.stat().st_size / 1048576:.1f} MB)")


def write_version_file() -> Path:
    nums = (VERSION.split(".") + ["0", "0", "0"])[:3]
    v = ", ".join(nums + ["0"])
    f = HERE / "build" / "version_info.txt"
    f.parent.mkdir(exist_ok=True)
    f.write_text(f"""VSVersionInfo(
  ffi=FixedFileInfo(filevers=({v}), prodvers=({v}), mask=0x3f, flags=0x0, OS=0x40004, fileType=0x1, subtype=0x0, date=(0, 0)),
  kids=[StringFileInfo([StringTable('040904B0', [
    StringStruct('CompanyName', 'Mobile Agent'),
    StringStruct('FileDescription', 'Mobile Agent desktop: AI agent for your PC'),
    StringStruct('FileVersion', '{VERSION}'),
    StringStruct('ProductName', 'Mobile Agent'),
    StringStruct('ProductVersion', '{VERSION}'),
    StringStruct('OriginalFilename', '{NAME}.exe')])]),
    VarFileInfo([VarStruct('Translation', [1033, 1200])])]
)
""", "utf-8")
    return f


if __name__ == "__main__":
    main()
