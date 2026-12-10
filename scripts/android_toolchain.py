"""Locate the Android SDK and a JDK for the dependency-free build scripts."""
from __future__ import annotations

import os
from pathlib import Path
import re
import shutil

ROOT = Path(__file__).resolve().parents[1]
PLATFORM = "android-36"
PREFERRED_BUILD_TOOLS = "35.0.0"
MIN_JDK = 17
EXE = ".exe" if os.name == "nt" else ""


def discover_sdk(explicit: str | None) -> Path:
    candidates = [explicit, os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
                  str(Path.home() / "AppData/Local/Android/Sdk"), str(Path.home() / "Android/Sdk"),
                  str(Path.home() / "Library/Android/sdk")]
    for value in candidates:
        if value and (Path(value) / "platforms" / PLATFORM / "android.jar").is_file():
            return Path(value).resolve()
    raise RuntimeError(f"Android SDK with platform {PLATFORM} not found; pass --sdk PATH")


def jdk_major(home: Path) -> int | None:
    """Return the feature version recorded in the JDK release file."""
    try:
        release = (home / "release").read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    match = re.search(r'^JAVA_VERSION="(?:1\.)?(\d+)', release, re.MULTILINE)
    return int(match.group(1)) if match else None


def discover_jdk(explicit: str | None) -> Path:
    candidates = [explicit, os.environ.get("JAVA_HOME")]
    candidates += [str(path) for path in sorted((Path.home() / ".jdks").glob("*"), reverse=True)]
    candidates += [str(path) for path in sorted((ROOT / ".tools/jdk").glob("*"), reverse=True)]
    javac = shutil.which("javac")
    if javac:
        candidates.append(str(Path(javac).resolve().parent.parent))
    for value in candidates:
        if not value:
            continue
        home = Path(value)
        major = jdk_major(home)
        if (home / "bin" / ("javac" + EXE)).is_file() and major is not None and major >= MIN_JDK:
            return home.resolve()
    raise RuntimeError(f"JDK {MIN_JDK}+ not found; pass --jdk PATH or set JAVA_HOME")


def build_tools(sdk: Path) -> Path:
    preferred = sdk / "build-tools" / PREFERRED_BUILD_TOOLS
    if preferred.is_dir():
        return preferred
    installed = [path for path in (sdk / "build-tools").iterdir() if path.is_dir()]
    if not installed:
        raise RuntimeError("Android SDK build-tools not found")
    return max(installed, key=lambda path: tuple(int(part) for part in path.name.split(".") if part.isdigit()))
