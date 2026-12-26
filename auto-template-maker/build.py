#!/usr/bin/env python3
"""自动化模板制作工具 一键打包脚本（PyInstaller onefile 单 exe）。

产物：dist/自动化模板制作工具.exe，双击即运行，目标机器不需要装 Python。

用法（在项目目录下，推荐用带 Pillow 的 venv python）：

    python build.py

参数：
    --no-clean   保留上次的 dist/build
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
DIST_DIR = ROOT / "dist"
BUILD_DIR = ROOT / "build"
APP_NAME = "自动化模板制作工具"
ENTRY = ROOT / "main.py"


def _run(cmd: list[str]) -> None:
    print("+", " ".join(cmd), flush=True)
    subprocess.run(cmd, cwd=ROOT, check=True)


def _ensure_pyinstaller() -> None:
    try:
        import PyInstaller  # noqa: F401
    except ImportError:
        print("Installing PyInstaller ...", flush=True)
        _run(
            [
                sys.executable,
                "-m",
                "pip",
                "install",
                "--disable-pip-version-check",
                "--default-timeout=100",
                "pyinstaller>=6.0",
            ]
        )


def _clean(paths: list[Path]) -> None:
    for path in paths:
        if path.is_dir():
            print("Removing " + str(path), flush=True)
            shutil.rmtree(path, ignore_errors=True)
        elif path.is_file():
            path.unlink(missing_ok=True)


def build(*, clean: bool = True) -> Path:
    if os.name != "nt":
        raise SystemExit("This packager targets Windows only.")
    if not ENTRY.is_file():
        raise SystemExit("Entry script not found: " + str(ENTRY))

    _ensure_pyinstaller()
    os.environ.setdefault("PYTHONUTF8", "1")

    if clean:
        _clean([BUILD_DIR, DIST_DIR])

    exe_path = DIST_DIR / (APP_NAME + ".exe")

    _run(
        [
            sys.executable,
            "-m",
            "PyInstaller",
            "--noconfirm",
            "--clean",
            "--windowed",
            "--onefile",
            "--name=" + APP_NAME,
            "--distpath=" + str(DIST_DIR),
            "--workpath=" + str(BUILD_DIR),
            "--specpath=" + str(BUILD_DIR),
            "--paths=" + str(ROOT),
            "--collect-submodules=PIL",
            "--hidden-import=PIL._tkinter_finder",
            str(ENTRY),
        ]
    )

    if not exe_path.is_file():
        raise SystemExit("PyInstaller did not produce " + str(exe_path))

    print()
    print("Build finished.")
    print("  Exe : " + str(exe_path))
    return exe_path


def main() -> None:
    parser = argparse.ArgumentParser(description="Build portable " + APP_NAME)
    parser.add_argument("--no-clean", action="store_true", help="Do not delete previous dist/build first")
    args = parser.parse_args()
    build(clean=not args.no_clean)


if __name__ == "__main__":
    main()
