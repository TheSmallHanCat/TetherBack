import os
from pathlib import Path
import shutil
import subprocess

import pytest


ROOT = Path(__file__).resolve().parents[1]
SHELL = os.environ.get("URT_TEST_SHELL") or shutil.which("sh") or "/bin/sh"


def unix(path):
    converter = shutil.which("cygpath")
    return subprocess.check_output([converter, "-u", str(path)], text=True, encoding="utf-8", errors="replace").strip() if converter else path.as_posix()


FAKE = r'''#!/bin/sh
kind=$(basename "$0")
printf '%s %s\n' "$kind" "$*" >>"$HEALTH_LOG"
case "$kind $*" in
  *"$HEALTH_MISSING"*) [ -n "$HEALTH_MISSING" ] && exit 1 ;;
esac
if [ -n "$HEALTH_QUERY_ERROR" ]; then
  case "$kind $*" in *"$HEALTH_QUERY_ERROR"*) exit 4 ;; esac
fi
case "$kind $*" in
  "ip -o link show dev rndis0") echo "1: rndis0: ${USB_LINK:-<BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500}"; exit 0 ;;
  "ip -o link show dev wlan2") echo '2: wlan2: <NO-CARRIER,UP> mtu 1500 state DOWN'; exit 0 ;;
  "ip -4 -o addr show dev rndis0") echo '1: rndis0    inet 192.168.137.2/24 scope global rndis0'; echo '1: rndis0    inet 192.168.137.3/32 scope global rndis0'; exit 0 ;;
  "ip -4 -o addr show dev wlan2") echo '2: wlan2    inet 10.238.212.35/24 scope global wlan2'; exit 0 ;;
  "ip -4 -o addr show dev tun0") echo '3: tun0    inet 10.253.253.1/32 scope global tun0'; exit 0 ;;
  "ip -4 route show table 17861")
    echo '192.168.137.1 dev rndis0 scope link src 192.168.137.3'
    echo 'default via 192.168.137.1 dev rndis0 src 192.168.137.3 metric 10'
    echo 'unreachable default metric 42760'; exit 0 ;;
  "ip -4 route show table 17860")
    echo '10.238.212.0/24 dev wlan2 scope link'
    echo '192.168.137.1 dev rndis0 scope link src 192.168.137.2'
    [ "$HEALTH_NO_DEFAULT" = 1 ] || echo 'default via 192.168.137.1 dev rndis0 src 192.168.137.2 metric 10'
    echo 'unreachable default metric 42760'; exit 0 ;;
  "ip -4 rule show")
    echo '0: from all lookup local'
    echo '13000: from 10.238.212.0/24 iif wlan2 lookup 17860'
    echo '13010: from all to 10.238.212.0/24 iif rndis0 lookup 17860'
    echo '13020: from 10.253.253.1 iif tun0 lookup 17861'
    echo '32000: from all unreachable'; exit 0 ;;
  "sysctl -n net.ipv4.ip_forward") echo 1; exit 0 ;;
  "sysctl -n net.ipv4.conf.tun0.accept_local") echo 1; exit 0 ;;
  "sysctl -n net.ipv4.conf.tun0.rp_filter"|"sysctl -n net.ipv4.conf.all.rp_filter") echo 0; exit 0 ;;
  "iptables "*|"ip6tables "*) exit 0 ;;
esac
if [ "$kind" = "tc" ]; then
  case "$*" in
    "qdisc show dev rndis0") echo 'qdisc clsact 8001: dev rndis0'; exit 0 ;;
    *"filter show dev rndis0 ingress pref 17861"*)
      [ "${HEALTH_TC_EMPTY:-0}" = 1 ] && exit 0
      tc_target=${HEALTH_TC_TARGET:-tun0}
      printf '%s\n' \
        'filter protocol ip pref 17861 u32 chain 0' \
        'filter protocol ip pref 17861 u32 chain 0 fh 800::861 order 2145 key ht 800 bkt 0 terminal flowid ??? not_in_hw' \
        '  match c0a88903/ffffffff at 16'
      [ "${HEALTH_TC_EXTRA:-0}" = 1 ] && echo '  match 00060000/00ff0000 at 8'
      echo "  action order 1: mirred (Ingress Redirect to device ${tc_target}) stolen"; exit 0 ;;
    "filter show dev rndis0 egress") exit 0 ;;
  esac
  exit 9
fi
exit 9
'''


@pytest.fixture
def environment(tmp_path):
    state = tmp_path / "runtime with space"
    state.mkdir()
    (state / "config").write_text(
        "STATE=ACTIVE\nUSB_IF=rndis0\nHOTSPOT_IF=wlan2\nPHONE_IP=192.168.137.2\n"
        "PC_GATEWAY=192.168.137.1\nHOTSPOT_IP=10.238.212.35\n"
        "HOTSPOT_SUBNET=10.238.212.0/24\nDNS_IP=192.168.137.1\n", encoding="utf-8")
    log = tmp_path / "calls.log"
    env = os.environ.copy()
    env.update(URT_TEST_MODE="1", HEALTH_LOG=unix(log), HEALTH_MISSING="", HEALTH_QUERY_ERROR="", HEALTH_NO_DEFAULT="0")
    for kind, variable in [("ip", "URT_IP_CMD"), ("iptables", "URT_IPTABLES_CMD"),
                           ("ip6tables", "URT_IP6TABLES_CMD"), ("sysctl", "URT_SYSCTL_CMD"),
                           ("tc", "URT_TC_CMD")]:
        script = tmp_path / kind
        script.write_bytes(FAKE.encode("utf-8"))
        script.chmod(0o755)
        env[variable] = unix(script)

    def run(direct_path=False, **changes):
        updated = dict(env, **changes)
        arguments = [SHELL, unix(ROOT / "app/src/main/assets/urt-health.sh")]
        if not direct_path:
            arguments.append("health")  # Match the command actually sent by RootBridge.
        result = subprocess.run([*arguments, unix(state)],
                                env=updated, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=20)
        calls = log.read_text(encoding="utf-8") if log.exists() else ""
        assert not any(token in calls for token in [" -A ", " -I ", " -D ", " -N ", " -X ", " -w net.", " addr add ", " rule add "])
        return result

    return state, run


def test_intact_objects_are_active_without_mutations(environment):
    _, run = environment
    result = run()
    assert result.returncode == 0, result.stdout + result.stderr
    assert "HEALTH=CONFIG_INTACT" in result.stdout
    assert "STATE=ACTIVE" in result.stdout


def test_direct_diagnostic_path_remains_compatible(environment):
    _, run = environment
    result = run(direct_path=True)
    assert result.returncode == 0, result.stdout + result.stderr
    assert "HEALTH=CONFIG_INTACT" in result.stdout


def test_missing_route_is_not_false_active(environment):
    _, run = environment
    result = run(HEALTH_NO_DEFAULT="1")
    assert result.returncode != 0
    assert "ERROR_CODE=INTEGRITY_LOST" in result.stdout
    assert "FAILED_CHECK=USB_DEFAULT_ROUTE" in result.stdout
    assert "STATE=ACTIVE" not in result.stdout


def test_missing_hook_and_query_error_are_distinct(environment):
    _, run = environment
    missing = run(HEALTH_MISSING="-C PREROUTING")
    assert "ERROR_CODE=INTEGRITY_LOST" in missing.stdout
    error = run(HEALTH_QUERY_ERROR="-C PREROUTING")
    assert "ERROR_CODE=HEALTH_QUERY_FAILED" in error.stdout


def test_usb_unavailable_is_waiting_not_active(environment):
    _, run = environment
    result = run(HEALTH_MISSING="-o link show dev rndis0")
    assert "ERROR_CODE=TEMPORARY_UNAVAILABLE" in result.stdout
    assert "FAILED_CHECK=USB_LINK_MISSING" in result.stdout


@pytest.mark.parametrize("link", ["<NO-CARRIER,UP> mtu 1500", "<UP> mtu 1500 state DOWN"])
def test_usb_carrier_loss_is_not_active(environment, link):
    _, run = environment
    result = run(USB_LINK=link)
    assert "ERROR_CODE=TEMPORARY_UNAVAILABLE" in result.stdout
    assert "FAILED_CHECK=USB_LINK_DOWN" in result.stdout


def test_usb_unknown_state_and_idle_hotspot_are_accepted(environment):
    _, run = environment
    result = run(USB_LINK="<UP> mtu 1500 state UNKNOWN")
    assert result.returncode == 0, result.stdout + result.stderr
    assert "STATE=ACTIVE" in result.stdout


def test_idle_and_unfinished_state(environment):
    state, run = environment
    (state / "config").unlink()
    idle = run()
    assert idle.returncode == 0 and "STATE=IDLE" in idle.stdout
    (state / "manifest").write_text("SYSCTL|net.ipv4.ip_forward|0|1\n", encoding="utf-8")
    unfinished = run()
    assert unfinished.returncode != 0 and "ERROR_CODE=RECOVERY_REQUIRED" in unfinished.stdout


def test_phone_rules_and_bare_host_policy_are_verified(environment):
    state, run = environment
    (state / "phone.config").write_text("STATE=ACTIVE\nTUN_IF=tun0\nVPN_IP=10.253.253.1\nPHONE_RETURN_IP=192.168.137.3\n", encoding="utf-8")
    intact = run()
    assert intact.returncode == 0, intact.stdout + intact.stderr
    missing = run(HEALTH_MISSING="-C OUTPUT -o tun0")
    assert missing.returncode != 0
    assert "FAILED_CHECK=PHONE_RAW_HOOK" in missing.stdout
    (state / "phone-recovery").touch()
    assert "ERROR_CODE=RECOVERY_REQUIRED" in run().stdout


def test_orphan_phone_recovery_cannot_report_idle(environment):
    state, run = environment
    (state / "config").unlink()
    (state / "phone-recovery").touch()
    result = run()
    assert result.returncode != 0
    assert "ERROR_CODE=RECOVERY_REQUIRED" in result.stdout
    assert "STATE=IDLE" not in result.stdout


@pytest.mark.parametrize("changes, expected", [
    ({"HEALTH_TC_EMPTY": "1"}, "ERROR_CODE=INTEGRITY_LOST"),
    ({"HEALTH_TC_TARGET": "tun01"}, "ERROR_CODE=INTEGRITY_LOST"),
    ({"HEALTH_TC_EXTRA": "1"}, "ERROR_CODE=INTEGRITY_LOST"),
    ({"HEALTH_QUERY_ERROR": "filter show dev rndis0 ingress"}, "ERROR_CODE=HEALTH_QUERY_FAILED"),
])
def test_phone_return_tc_changes_are_detected(environment, changes, expected):
    state, run = environment
    (state / "phone.config").write_text("STATE=ACTIVE\nTUN_IF=tun0\nVPN_IP=10.253.253.1\nPHONE_RETURN_IP=192.168.137.3\n")
    result = run(**changes)
    assert result.returncode != 0
    assert expected in result.stdout, result.stdout + result.stderr
    assert "FAILED_CHECK=PHONE_TC_FILTER" in result.stdout
