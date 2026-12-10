import os
from pathlib import Path
import shutil
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[1]


def test_packet_gate_with_real_jvm():
    suffix = ".exe" if os.name == "nt" else ""
    candidates = [Path(os.environ.get("JAVA_HOME", "/missing"))]
    candidates.extend((Path.home() / ".jdks").glob("*"))
    found = shutil.which("javac")
    if found:
        candidates.append(Path(found).resolve().parent.parent)
    jdk = next((path for path in candidates if (path / "bin" / f"javac{suffix}").is_file()), None)
    assert jdk is not None, "A local JDK is required for the packet safety test"
    with tempfile.TemporaryDirectory(prefix="tetherback-packet-") as directory:
        result = subprocess.run(
            [str(jdk / "bin" / f"javac{suffix}"), "-encoding", "UTF-8", "-d", directory,
             str(ROOT / "app/src/main/java/io/github/thesmallhancat/tetherback/PhonePacketGate.java"),
             str(ROOT / "app/src/main/java/io/github/thesmallhancat/tetherback/TlsClientHelloSegmenter.java"),
             str(ROOT / "app/src/main/java/io/github/thesmallhancat/tetherback/RecoveryPolicy.java"),
             str(ROOT / "app/src/main/java/io/github/thesmallhancat/tetherback/DnsPathProbe.java"),
             str(ROOT / "app/src/main/java/io/github/thesmallhancat/tetherback/DiagnosticLog.java"),
             str(ROOT / "app/src/main/java/io/github/thesmallhancat/tetherback/RootProcessRunner.java"),
             str(ROOT / "tests/java/io/github/thesmallhancat/tetherback/PhonePacketGateTest.java"),
             str(ROOT / "tests/java/io/github/thesmallhancat/tetherback/TlsClientHelloSegmenterTest.java"),
             str(ROOT / "tests/java/io/github/thesmallhancat/tetherback/RecoveryAndProbeTest.java"),
             str(ROOT / "tests/java/io/github/thesmallhancat/tetherback/DiagnosticLogTest.java"),
             str(ROOT / "tests/java/io/github/thesmallhancat/tetherback/RootProcessRunnerTest.java")],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=20,
        )
        assert result.returncode == 0, result.stdout + result.stderr
        result = subprocess.run(
            [str(jdk / "bin" / f"java{suffix}"), "-ea", "-cp", directory,
             "io.github.thesmallhancat.tetherback.PhonePacketGateTest"],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=20,
        )
        assert result.returncode == 0, result.stdout + result.stderr
        assert result.stdout.startswith("PASS:"), result.stdout
        result = subprocess.run(
            [str(jdk / "bin" / f"java{suffix}"), "-ea", "-cp", directory,
             "io.github.thesmallhancat.tetherback.TlsClientHelloSegmenterTest"],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=20,
        )
        assert result.returncode == 0, result.stdout + result.stderr
        assert result.stdout.startswith("PASS:"), result.stdout
        result = subprocess.run(
            [str(jdk / "bin" / f"java{suffix}"), "-ea", "-cp", directory,
             "io.github.thesmallhancat.tetherback.RootProcessRunnerTest"],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=20,
        )
        assert result.returncode == 0, result.stdout + result.stderr
        assert result.stdout.startswith("PASS:"), result.stdout
        result = subprocess.run(
            [str(jdk / "bin" / f"java{suffix}"), "-ea", "-cp", directory,
             "io.github.thesmallhancat.tetherback.DiagnosticLogTest"],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=20,
        )
        assert result.returncode == 0, result.stdout + result.stderr
        result = subprocess.run(
            [str(jdk / "bin" / f"java{suffix}"), "-ea", "-cp", directory,
             "io.github.thesmallhancat.tetherback.RecoveryAndProbeTest"],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=20,
        )
        assert result.returncode == 0, result.stdout + result.stderr
        assert result.stdout.startswith("PASS:"), result.stdout
