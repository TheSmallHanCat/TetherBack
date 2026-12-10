"""Build the standalone upstream NetworkAgent helper without packaging platform stubs."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import struct
import tempfile
import zipfile

from android_toolchain import PLATFORM, ROOT, build_tools, discover_jdk, discover_sdk
HELPER = ROOT / "upstream-agent/src/UsbUpstreamNetworkAgent.java"
CONCRETE = ROOT / "upstream-agent/src/UsbUpstreamConcreteNetworkAgent.java"
STUBS = ROOT / "upstream-agent/stubs"
ASSET = ROOT / "app/src/main/assets/urt-upstream-agent.jar"




def run(command: list[str | Path], label: str) -> None:
    result = subprocess.run([str(value) for value in command], cwd=ROOT,
                            capture_output=True, text=True, encoding="utf-8", errors="replace",
                            timeout=120)
    if result.returncode:
        raise RuntimeError(f"{label} failed ({result.returncode})\n{result.stdout}\n{result.stderr}")


def dex_definitions(data: bytes) -> list[str]:
    if not data.startswith(b"dex\n"):
        raise RuntimeError("upstream asset is not a DEX file")
    strings = struct.unpack_from("<I", data, 0x3C)[0]
    types = struct.unpack_from("<I", data, 0x44)[0]
    count, classes = struct.unpack_from("<II", data, 0x60)
    definitions = []
    for index in range(count):
        class_index = struct.unpack_from("<I", data, classes + index * 32)[0]
        string_index = struct.unpack_from("<I", data, types + class_index * 4)[0]
        offset = struct.unpack_from("<I", data, strings + string_index * 4)[0]
        while data[offset] & 0x80:
            offset += 1
        offset += 1
        definitions.append(data[offset:data.index(0, offset)].decode("utf-8"))
    if any(name.startswith("Landroid/") for name in definitions):
        raise RuntimeError("platform stub leaked into DEX class definitions")
    if not {"LUsbUpstreamNetworkAgent;", "LUsbUpstreamConcreteNetworkAgent;"}.issubset(definitions):
        raise RuntimeError("upstream helper DEX is missing its implementation classes")
    return sorted(definitions)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--sdk")
    parser.add_argument("--jdk")
    args = parser.parse_args()
    sdk = discover_sdk(args.sdk)
    jdk = discover_jdk(args.jdk)
    ext = ".exe" if os.name == "nt" else ""
    java = jdk / "bin" / ("java" + ext)
    javac = jdk / "bin" / ("javac" + ext)
    android = sdk / "platforms" / PLATFORM / "android.jar"
    tools = build_tools(sdk)
    with tempfile.TemporaryDirectory(prefix="tetherback-upstream-") as temporary:
        work = Path(temporary)
        stub_classes = work / "stub-classes"
        classes = work / "classes"
        dex = work / "dex"
        for path in (stub_classes, classes, dex):
            path.mkdir()
        sources = [str(path) for path in sorted(STUBS.rglob("*.java"))]
        sources += [str(HELPER), str(CONCRETE)]
        run([javac, "-encoding", "UTF-8", "-source", "8", "-target", "8",
             "-cp", android, "-d", stub_classes, *sources], "Compile upstream helper")
        for path in stub_classes.glob("UsbUpstreamNetworkAgent*.class"):
            shutil.copy2(path, classes / path.name)
        shutil.copy2(stub_classes / "UsbUpstreamConcreteNetworkAgent.class",
                     classes / "UsbUpstreamConcreteNetworkAgent.class")
        program_classes = sorted(classes.glob("*.class"))
        run([java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8",
             "--min-api", "26", "--lib", android, "--classpath", stub_classes,
             "--output", dex, *program_classes], "Compile upstream DEX")
        dex_file = dex / "classes.dex"
        if not dex_file.is_file():
            raise RuntimeError("D8 did not produce classes.dex")
        definitions = dex_definitions(dex_file.read_bytes())
        ASSET.parent.mkdir(parents=True, exist_ok=True)
        temporary_asset = ASSET.with_suffix(".jar.tmp")
        with zipfile.ZipFile(temporary_asset, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.write(dex_file, "classes.dex")
        with zipfile.ZipFile(temporary_asset) as archive:
            names = archive.namelist()
            if names != ["classes.dex"]:
                raise RuntimeError(f"unexpected upstream asset entries: {names}")
            if any(name.startswith("android/net/") or name.endswith(".class") for name in names):
                raise RuntimeError("platform stub leaked into upstream asset")
        temporary_asset.replace(ASSET)
    report = {"asset": str(ASSET), "sha256": hashlib.sha256(ASSET.read_bytes()).hexdigest(),
              "dex_definitions": definitions, "platform_stubs_included": False}
    report_path = ROOT / "build/upstream-agent-report.json"
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"UPSTREAM_ASSET={ASSET}")
    print(f"UPSTREAM_BYTES={ASSET.stat().st_size}")


if __name__ == "__main__":
    main()
