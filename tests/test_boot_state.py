import os
import shutil
import subprocess
from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "app" / "src" / "main" / "assets" / "urt-boot-state.sh"
SHELL = os.environ.get("URT_TEST_SHELL") or shutil.which("sh") or "/bin/sh"


def unix_path(path: Path) -> str:
    cygpath = shutil.which("cygpath")
    if cygpath:
        return subprocess.check_output([cygpath, "-u", str(path)], text=True, encoding="utf-8", errors="replace").strip()
    return path.as_posix()


def run_guard(runtime: Path, action: str, **extra):
    env = os.environ.copy()
    env.update(URT_TEST_MODE="1", URT_TEST_BOOT_ID="11111111-1111-4111-8111-111111111111")
    env.update(extra)
    return subprocess.run(
        [SHELL, unix_path(SCRIPT), action, unix_path(runtime)],
        env=env,
        text=True,
        encoding="utf-8",
        errors="replace",
        capture_output=True,
        timeout=10,
    )


def write_runtime(tmp_path: Path, config: str = "", phone: str = "", upstream: str = "") -> Path:
    runtime = tmp_path / "runtime"
    runtime.mkdir()
    if config:
        (runtime / "config").write_text(config, encoding="utf-8")
    if phone:
        (runtime / "phone.config").write_text(phone, encoding="utf-8")
    if upstream:
        (runtime / "upstream").mkdir()
        (runtime / "upstream" / "state").write_text(upstream, encoding="utf-8")
    return runtime


def test_mismatched_id_archives_complete_runtime_and_creates_empty_runtime(tmp_path):
    runtime = write_runtime(
        tmp_path,
        "STATE=ACTIVE\nBOOT_ID=22222222-2222-4222-8222-222222222222\n",
        "STATE=ACTIVE\nBOOT_ID=22222222-2222-4222-8222-222222222222\n",
        "STATE=IDLE\nBOOT_ID=22222222-2222-4222-8222-222222222222\n",
    )
    nested = runtime / "deep" / "file.bin"
    nested.parent.mkdir()
    nested.write_bytes(b"preserve\x00bytes")

    result = run_guard(runtime, "reconcile")

    assert result.returncode == 0, result.stdout + result.stderr
    assert "BOOT_RECOVERY=ARCHIVED" in result.stdout
    archive_value = result.stdout.split("BOOT_ARCHIVE=", 1)[1].splitlines()[0]
    cygpath = shutil.which("cygpath")
    if cygpath:
        archive_value = subprocess.check_output([cygpath, "-w", archive_value], text=True, encoding="utf-8", errors="replace").strip()
    archive = Path(archive_value)
    assert (archive / "config").read_text(encoding="utf-8").startswith("STATE=ACTIVE")
    assert (archive / "deep" / "file.bin").read_bytes() == b"preserve\x00bytes"
    assert list(runtime.iterdir()) == []
    receipt = archive.parent / "receipt"
    assert "CURRENT_BOOT_ID=11111111-1111-4111-8111-111111111111" in receipt.read_text(encoding="utf-8")
    assert "PREVIOUS_BOOT_ID=22222222-2222-4222-8222-222222222222" in receipt.read_text(encoding="utf-8")


def test_same_boot_is_unchanged(tmp_path):
    runtime = write_runtime(tmp_path, "BOOT_ID=11111111-1111-4111-8111-111111111111\n")
    before = (runtime / "config").read_bytes()

    result = run_guard(runtime, "reconcile")

    assert result.returncode == 0
    assert "BOOT_RECOVERY=NONE" in result.stdout
    assert (runtime / "config").read_bytes() == before
    assert not (tmp_path / "runtime-boot-archives").exists()


def test_state_without_boot_id_stays_untouched(tmp_path):
    runtime = write_runtime(tmp_path, "STATE=ACTIVE\n")
    before = (runtime / "config").read_bytes()
    result = run_guard(runtime, "reconcile")
    assert result.returncode == 0
    assert "BOOT_RECOVERY=NONE" in result.stdout
    assert (runtime / "config").read_bytes() == before
    assert not (tmp_path / "runtime-boot-archives").exists()


def test_check_is_read_only_and_reports_old_boot(tmp_path):
    runtime = write_runtime(tmp_path, "BOOT_ID=22222222-2222-4222-8222-222222222222\n")
    before = (runtime / "config").read_bytes()
    result = run_guard(runtime, "check")
    assert result.returncode != 0
    assert "ERROR_CODE=PREVIOUS_BOOT_STATE" in result.stdout
    assert "BOOT_RECOVERY=PREVIOUS_BOOT" in result.stdout
    assert (runtime / "config").read_bytes() == before
    assert not (tmp_path / "runtime-boot-archives").exists()


def old_upstream(state):
    return f"UPSTREAM_STATE={state}\nBOOT_ID=22222222-2222-4222-8222-222222222222\n"


def test_idle_upstream_alone_is_silent_until_reconcile(tmp_path):
    runtime = write_runtime(tmp_path, upstream=old_upstream("IDLE"))
    state = runtime / "upstream" / "state"
    before = state.read_bytes()

    result = run_guard(runtime, "check")
    assert result.returncode == 0, result.stdout + result.stderr
    assert "BOOT_RECOVERY=NONE" in result.stdout
    assert state.read_bytes() == before
    assert list(tmp_path.iterdir()) == [runtime]

    result = run_guard(runtime, "reconcile")
    assert result.returncode == 0, result.stdout + result.stderr
    assert "BOOT_RECOVERY=ARCHIVED" in result.stdout
    archive, = (tmp_path / "runtime-boot-archives").glob("*/runtime/upstream/state")
    assert archive.read_bytes() == before
    assert list(runtime.iterdir()) == []

    (runtime / "config").write_text("BOOT_ID=11111111-1111-4111-8111-111111111111\n", encoding="utf-8")
    assert run_guard(runtime, "check").returncode == 0


@pytest.mark.parametrize("state", ["ACTIVE", "PREPARING", "RECOVERY_REQUIRED"])
def test_unfinished_upstream_reports_old_boot(tmp_path, state):
    runtime = write_runtime(tmp_path, upstream=old_upstream(state))
    result = run_guard(runtime, "check")
    assert result.returncode != 0
    assert "ERROR_CODE=PREVIOUS_BOOT_STATE" in result.stdout


@pytest.mark.parametrize("record", [
    "config", "phone.config", "manifest", "phone.manifest", "recovery-required", "phone-recovery",
])
def test_idle_upstream_keeps_boot_guard_for_pending_records_without_id(tmp_path, record):
    runtime = write_runtime(tmp_path, upstream=old_upstream("IDLE"))
    (runtime / record).write_text("STATE=PREPARING\n", encoding="utf-8")
    result = run_guard(runtime, "check")
    assert result.returncode != 0
    assert "ERROR_CODE=PREVIOUS_BOOT_STATE" in result.stdout
    assert "BOOT_RECOVERY=ARCHIVED" in run_guard(runtime, "reconcile").stdout


def test_idle_upstream_does_not_mask_conflicting_base_id(tmp_path):
    runtime = write_runtime(tmp_path, "BOOT_ID=11111111-1111-4111-8111-111111111111\n",
                            upstream=old_upstream("IDLE"))
    for action in ("check", "reconcile"):
        result = run_guard(runtime, action)
        assert result.returncode != 0
        assert "ERROR_CODE=CONFLICTING_BOOT_IDS" in result.stdout


def test_missing_runtime_is_noop(tmp_path):
    runtime = tmp_path / "missing-runtime"
    result = run_guard(runtime, "reconcile")
    assert result.returncode == 0
    assert result.stdout.startswith("BOOT_RECOVERY=NONE\n")
    assert not runtime.exists()


def test_symlinked_protected_state_is_rejected(tmp_path):
    runtime = write_runtime(tmp_path, "BOOT_ID=22222222-2222-4222-8222-222222222222\n")
    target = tmp_path / "outside-config"
    target.write_text("BOOT_ID=22222222-2222-4222-8222-222222222222\n", encoding="utf-8")
    (runtime / "config").unlink()
    try:
        (runtime / "config").symlink_to(target)
    except (OSError, NotImplementedError) as error:
        pytest.skip(f"symbolic links unavailable: {error}")
    result = run_guard(runtime, "reconcile")
    assert result.returncode != 0
    assert "ERROR_CODE=UNSAFE_STATE_DIR" in result.stdout


def test_conflicting_boot_identities_fail_closed(tmp_path):
    runtime = write_runtime(
        tmp_path,
        "BOOT_ID=22222222-2222-4222-8222-222222222222\n",
        "BOOT_ID=33333333-3333-4333-8333-333333333333\n",
    )
    result = run_guard(runtime, "reconcile")
    assert result.returncode != 0
    assert "ERROR_CODE=CONFLICTING_BOOT_IDS" in result.stdout
    assert (runtime / "config").exists()


def test_script_has_posix_shell_syntax():
    result = subprocess.run([SHELL, "-n", unix_path(SCRIPT)], text=True, encoding="utf-8", errors="replace", capture_output=True, timeout=10)
    assert result.returncode == 0, result.stderr


def test_invalid_current_boot_id_preserves_runtime(tmp_path):
    runtime = write_runtime(tmp_path, "BOOT_ID=22222222-2222-4222-8222-222222222222\n")
    before = (runtime / "config").read_bytes()
    result = run_guard(runtime, "reconcile", URT_TEST_BOOT_ID="not-a-boot-id")
    assert result.returncode != 0
    assert "ERROR_CODE=BOOT_ID_INVALID" in result.stdout
    assert (runtime / "config").read_bytes() == before
    assert not (tmp_path / "runtime-boot-archives").exists()


def test_concurrent_reconcile_archives_old_state_once(tmp_path):
    runtime = write_runtime(tmp_path, "BOOT_ID=22222222-2222-4222-8222-222222222222\n")
    env = dict(os.environ, URT_TEST_MODE="1", URT_TEST_BOOT_ID="11111111-1111-4111-8111-111111111111")
    command = [SHELL, unix_path(SCRIPT), "reconcile", unix_path(runtime)]
    first = subprocess.Popen(command, env=env, text=True, encoding="utf-8", errors="replace", stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    second = subprocess.Popen(command, env=env, text=True, encoding="utf-8", errors="replace", stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    outputs = [first.communicate(timeout=15), second.communicate(timeout=15)]
    assert sum("BOOT_RECOVERY=ARCHIVED" in out for out, _ in outputs) == 1
    assert len(list((tmp_path / "runtime-boot-archives").glob("*/runtime/config"))) == 1
    assert runtime.is_dir() and list(runtime.iterdir()) == []
    for process, (out, err) in zip([first, second], outputs):
        assert process.returncode == 0 or "ERROR_CODE=ARCHIVE_LOCK_FAILED" in out, out + err
