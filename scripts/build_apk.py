"""Build this dependency-free Java APK with the installed Android SDK, without Gradle downloads."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

from android_toolchain import PLATFORM, ROOT, build_tools, discover_jdk, discover_sdk




def run(arguments: list[str | Path], label: str) -> str:
    print(label, flush=True)
    result = subprocess.run([str(arg) for arg in arguments], cwd=ROOT, capture_output=True,
                            text=True, encoding="utf-8", errors="replace", timeout=120)
    if result.returncode:
        raise RuntimeError(f"{label} failed ({result.returncode})\n{result.stdout}\n{result.stderr}")
    return result.stdout + result.stderr


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk")
    parser.add_argument("--jdk")
    args = parser.parse_args()
    metadata = (ROOT / "app/build.gradle").read_text(encoding="utf-8")
    version_code = re.search(r"^\s*versionCode\s+(\d+)\s*$", metadata, re.MULTILINE)
    version_name = re.search(r"^\s*versionName\s+'([0-9]+\.[0-9]+\.[0-9]+)'\s*$", metadata, re.MULTILINE)
    if not version_code or not version_name:
        raise RuntimeError("Cannot read versionCode/versionName from app/build.gradle")
    code, version = version_code.group(1), version_name.group(1)
    sdk = discover_sdk(args.sdk)
    jdk = discover_jdk(args.jdk)
    ext = ".exe" if os.name == "nt" else ""
    java, javac, keytool = [jdk / "bin" / (name + ext) for name in ("java", "javac", "keytool")]
    tools = build_tools(sdk)
    android = sdk / "platforms" / PLATFORM / "android.jar"
    run([sys.executable, ROOT / "scripts/build_upstream_agent.py", "--sdk", sdk, "--jdk", jdk],
        "Build standalone upstream agent asset")
    # Windows aapt2/zipalign can fail on non-ASCII workspace paths. Stage their inputs in a
    # fresh task-owned temp directory; Python and Java retain Unicode paths for the project.
    work = Path(tempfile.mkdtemp(prefix="tetherback-build-"))
    classes, dex, generated = [work / name for name in ("classes", "dex", "generated")]
    for path in (work, ROOT / "dist", ROOT / "build"):
        path.mkdir(parents=True, exist_ok=True)
    for path in (classes, dex, generated):
        if path.exists():
            # Only these generated directories in this task's fresh build directory may be removed.
            assert path.resolve().parent == work.resolve()
            shutil.rmtree(path)
        path.mkdir()
    res = work / "resources.zip"
    unsigned = work / "unsigned.apk"
    aligned = work / "aligned.apk"
    output = ROOT / f"dist/tetherback-{version}-debug.apk"
    signed = work / "signed.apk"
    manifest = work / "AndroidManifest.xml"
    # AGP injects the package automatically; aapt2's standalone linker needs it explicitly.
    content = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    content = content.replace('<manifest xmlns:android=', '<manifest package="io.github.thesmallhancat.tetherback" xmlns:android=', 1)
    manifest.write_text(content, encoding="utf-8")
    shutil.copytree(ROOT / "app/src/main/res", work / "res")
    shutil.copytree(ROOT / "app/src/main/assets", work / "assets")
    run([tools / ("aapt2" + ext), "compile", "--dir", work / "res", "-o", res], "Compile Android resources")
    run([tools / ("aapt2" + ext), "link", "-o", unsigned, "-I", android, "--manifest", manifest,
         "--java", generated, "--min-sdk-version", "26", "--target-sdk-version", "36",
         "--version-code", code, "--version-name", version, "-A", work / "assets", res],
        "Link manifest, assets and resources")
    sources = sorted((ROOT / "app/src/main/java").rglob("*.java")) + sorted(generated.rglob("*.java"))
    boot_classpath = os.pathsep.join(str(p) for p in (android, tools / "core-lambda-stubs.jar"))
    run([javac, "-J-Duser.language=en", "-J-Duser.country=US", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-bootclasspath", boot_classpath,
         "-d", classes, *sources], "Compile Java sources")
    run([java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--min-api", "26", "--lib", android,
         "--output", dex, *sorted(classes.rglob("*.class"))], "Compile DEX")
    with zipfile.ZipFile(unsigned, "a", compression=zipfile.ZIP_DEFLATED) as apk:
        for file in sorted(dex.glob("*.dex")):
            apk.write(file, file.name)
    run([tools / ("zipalign" + ext), "-f", "4", unsigned, aligned], "Align APK")
    keystore = ROOT / "build/debug.keystore"
    if not keystore.exists():
        run([keytool, "-genkeypair", "-keystore", keystore, "-storepass", "android", "-keypass", "android",
             "-alias", "androiddebugkey", "-dname", "CN=TetherBack Development", "-keyalg", "RSA",
             "-keysize", "2048", "-validity", "10000"], "Create project-local development signing key")
    signer = [java, "-jar", tools / "lib/apksigner.jar"]
    run([*signer, "sign", "--ks", keystore, "--ks-key-alias", "androiddebugkey", "--ks-pass", "pass:android",
         "--key-pass", "pass:android", "--out", signed, aligned], "Sign development APK")
    verification = run([*signer, "verify", "--verbose", signed], "Verify APK signature")
    shutil.copy2(signed, output)
    report = {"apk": str(output), "version_name": version, "version_code": int(code), "bytes": output.stat().st_size,
              "sha256": hashlib.sha256(output.read_bytes()).hexdigest(),
              "sdk": str(sdk), "jdk": str(jdk), "build_tools": tools.name,
              "signature_verification": verification.strip()}
    (ROOT / "dist/build-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    shutil.rmtree(work)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as failure:
        print(str(failure), file=sys.stderr)
        sys.exit(1)
