import os
import shutil
import subprocess
import tempfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "app" / "src" / "main" / "assets" / "urt-diagnose.sh"
SHELL = os.environ.get("URT_TEST_SHELL") or shutil.which("sh") or "/bin/sh"


def unix_path(path: Path) -> str:
    cygpath = shutil.which("cygpath")
    if cygpath:
        return subprocess.check_output([cygpath, "-u", str(path)], text=True, encoding="utf-8", errors="replace").strip()
    return path.as_posix()


FAKE = r"""
#!/bin/sh
kind=$(basename "$0")
printf '%s %s\n' "$kind" "$*" >>"$DIAG_LOG"
if [ "$kind $*" = "ip -4 rule show" ] && [ "${DIAG_RULE_ERROR:-0}" = 1 ]; then
    echo 'policy query failed' >&2
    exit 7
fi
if [ "$kind $*" = "iptables -w 2 -t filter -S FORWARD" ] && [ "${DIAG_HOOK_ERROR:-0}" = 1 ]; then
    echo 'hook query failed' >&2
    exit 6
fi

case "$kind" in
    ip)
        case " $* " in
            *" -s link show dev wlan2 "*)
                if [ "${DIAG_IF_ERROR:-0}" = 1 ]; then echo "interface query failed" >&2; exit 9; fi
                echo "8: wlan2: state UP packets=99 bytes=4096"; exit 0 ;;
            *" -s link show dev rndis0 "*)
                i=0
                while [ "$i" -lt 300 ]; do echo "7: rndis0: packets=$i bytes=$((i * 64))"; i=$((i + 1)); done
                exit 0 ;;
            *" -4 -o addr show dev rndis0 "*) echo "7: rndis0 inet 192.168.137.2/24"; exit 0 ;;
            *" -4 -o addr show dev wlan2 "*) echo "8: wlan2 inet 192.168.50.1/24"; exit 0 ;;
            *" -4 neigh show dev rndis0 "*) echo "192.168.137.1 lladdr 02:00:00:00:00:01 REACHABLE"; exit 0 ;;
            *" -4 neigh show dev wlan2 "*)
                case "${DIAG_NEIGH_MODE:-normal}" in
                    error) echo "neighbour query failed" >&2; exit 5 ;;
                    empty) exit 0 ;;
                    invalid)
                        echo "192.168.50.1 lladdr 02:00:00:00:00:02 REACHABLE"
                        echo "192.168.50.0 lladdr 02:00:00:00:00:03 STALE"
                        echo "192.168.50.255 lladdr 02:00:00:00:00:04 REACHABLE"
                        echo "192.168.51.20 lladdr 02:00:00:00:00:05 REACHABLE"
                        echo "192.168.50.999 lladdr 02:00:00:00:00:06 STALE"
                        echo "192.168.50.21 INCOMPLETE"
                        echo "192.168.50.22 lladdr 02:00:00:00:00:07 FAILED"
                        exit 0 ;;
                esac
                echo "192.168.50.1 lladdr 02:00:00:00:00:02 REACHABLE"
                echo "192.168.51.20 lladdr 02:00:00:00:00:03 REACHABLE"
                echo "192.168.50.20 lladdr 02:00:00:00:00:04 STALE"; exit 0 ;;
            *" route get 192.168.137.1 from 192.168.50.1 iif wlan2 "*) echo "RTNETLINK answers: Invalid argument" >&2; exit 2 ;;
            *" route get 192.168.137.1 from 192.168.50.20 iif wlan2 "*) echo "192.168.137.1 from 192.168.50.20 dev rndis0 table 17860"; exit 0 ;;
            *" route get 192.168.137.1 "*) echo "RTNETLINK answers: Network is unreachable" >&2; exit 7 ;;
            *" route get "*) echo "192.168.60.2 dev tun0 src 192.168.60.2"; exit 0 ;;
            *" route show table 17860 "*) echo "default via 192.168.137.1 dev rndis0"; exit 0 ;;
            *" route show table 17861 "*) echo "default via 192.168.137.1 dev rndis0"; exit 0 ;;
            *" route show table main "*) echo "default via 192.168.137.1 dev rndis0 metric 100"; exit 0 ;;
            *" route get 192.168.137.1 "*) echo "192.168.137.1 dev rndis0 src 192.168.50.1"; exit 0 ;;
            *" rule show "*) echo "0: from all lookup local"; echo "13000: iif wlan2 from 192.168.50.0/24 lookup 17860"; echo "13020: iif tun0 from 192.168.60.2/32 lookup 17861"; exit 0 ;;
            *) echo "unexpected ip query" >&2; exit 2 ;;
        esac ;;
    iptables)
        case " $* " in
            *" -L URT_USBRT "*) echo "Chain URT_USBRT (1 references)"; echo "pkts bytes target prot opt in out source destination"; echo "12 345 ACCEPT all -- wlan2 rndis0 192.168.50.0/24 0.0.0.0/0"; exit 0 ;;
            *" -L URT_PHONE_FWD "*) echo "Chain URT_PHONE_FWD"; echo "4 99 ACCEPT all -- tun0 rndis0 192.168.60.2 0.0.0.0/0"; exit 0 ;;
            *" -L URT_PHONE_IN "*) echo "Chain URT_PHONE_IN"; echo "3 77 ACCEPT all -- rndis0 * 0.0.0.0/0 192.168.60.2"; exit 0 ;;
            *" -L URT_USBRT_SNAT "*) echo "Chain URT_USBRT_SNAT"; echo "9 123 SNAT all -- * rndis0 192.168.50.0/24 0.0.0.0/0 to:192.168.137.2"; exit 0 ;;
            *" -L URT_USBRT_DNS "*) echo "Chain URT_USBRT_DNS"; echo "2 53 DNAT udp -- wlan2 * 192.168.50.1 0.0.0.0/0 udp dpt:53 to:192.168.137.1:53"; exit 0 ;;
            *" -L URT_PHONE_SNAT "*) echo "Chain URT_PHONE_SNAT"; echo "5 88 SNAT all -- * rndis0 192.168.60.2 0.0.0.0/0 to:192.168.137.2"; exit 0 ;;
            *" -L URT_PHONE_RAW "*) echo "Chain URT_PHONE_RAW"; echo "6 66 CT all -- * tun0 192.168.60.2 0.0.0.0/0 CT notrack"; exit 0 ;;
            *" -S FORWARD "*) echo "-A FORWARD -j URT_USBRT"; echo "-A FORWARD -i tun0 -j URT_PHONE_FWD"; exit 0 ;;
            *" -S PREROUTING "*) echo "-A PREROUTING -j URT_USBRT_DNS"; exit 0 ;;
            *" -S POSTROUTING "*) echo "-A POSTROUTING -j URT_USBRT_SNAT"; echo "-A POSTROUTING -j URT_PHONE_SNAT"; exit 0 ;;
            *) echo "chain missing" >&2; exit 1 ;;
        esac ;;
    tc)
        echo 'filter protocol ip u32 chain 0'
        echo 'match c0a88903/ffffffff at 16'
        echo 'action order 1: mirred (Ingress Redirect to device tun0) stolen'
        echo 'Sent 20309 bytes 46 pkt (dropped 0, overlimits 0 requeues 0)'
        exit 0 ;;
    sysctl)
        case " $* " in
            *" net.ipv4.conf.tun0.accept_local "*) echo 1; exit 0 ;;
            *" net.ipv4.conf.tun0.rp_filter "*) echo 0; exit 0 ;;
            *" net.ipv4.conf.all.rp_filter "*) echo 0; exit 0 ;;
            *) echo "unknown sysctl" >&2; exit 1 ;;
        esac ;;
esac
exit 2
"""


class TestDiagnose:
    def setup_method(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="urt-diagnose-"))
        self.state = self.tmp / "runtime with space"
        self.state.mkdir()
        self.bin = self.tmp / "fake bin"
        self.bin.mkdir()
        self.log = self.tmp / "commands.log"
        for name in ("ip", "iptables", "sysctl", "tc"):
            path = self.bin / name
            path.write_text(FAKE, encoding="utf-8")
            path.chmod(0o755)
        getprop = self.bin / "getprop"
        getprop.write_text("#!/bin/sh\ncase \"$1\" in ro.build.version.release) echo 16 ;; ro.build.version.sdk) echo 36 ;; esac\n", encoding="utf-8")
        getprop.chmod(0o755)
        (self.state / "config").write_text(
            "\n".join(
                [
                    "STATE=ACTIVE",
                    "USB_IF=rndis0",
                    "HOTSPOT_IF=wlan2",
                    "HOTSPOT_IP=192.168.50.1",
                    "HOTSPOT_SUBNET=192.168.50.0/24",
                    "PHONE_IP=192.168.137.2",
                    "PC_GATEWAY=192.168.137.1",
                    "DNS_IP=192.168.137.1",
                ]
            )
            + "\n",
            encoding="utf-8",
        )
        (self.state / "phone.config").write_text("STATE=ACTIVE\nTUN_IF=tun0\nVPN_IP=192.168.60.2\nPHONE_RETURN_IP=192.168.137.3\n", encoding="utf-8")
        self.env = os.environ.copy()
        self.env.update(
            {
                "URT_TEST_MODE": "1",
                "URT_IP_CMD": f"{unix_path(self.bin)}/ip",
                "URT_IPTABLES_CMD": f"{unix_path(self.bin)}/iptables",
                "URT_SYSCTL_CMD": f"{unix_path(self.bin)}/sysctl",
                "URT_TC_CMD": f"{unix_path(self.bin)}/tc",
                "URT_GETPROP_CMD": f"{unix_path(self.bin)}/getprop",
                "DIAG_LOG": unix_path(self.log),
            }
        )

    def teardown_method(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def run(self, state=None, **extra):
        env = self.env.copy()
        env.update(extra)
        return subprocess.run(
            [SHELL, unix_path(SCRIPT), "diagnose", unix_path(state or self.state)],
            env=env,
            text=True,
            encoding="utf-8",
            errors="replace",
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=30,
        )

    def test_active_snapshot_is_bounded_read_only_and_keeps_query_errors(self):
        result = self.run()
        assert result.returncode == 0, result.stdout + result.stderr
        assert "STATE=ACTIVE" in result.stdout
        assert "SNAPSHOT=READ_ONLY" in result.stdout
        assert "SNAPSHOT_COMPLETE=1" in result.stdout
        assert "QUERY_COUNT=" in result.stdout
        assert "QUERY_EXIT=7" in result.stdout
        assert "Network is unreachable" in result.stdout
        assert "12 345 ACCEPT" in result.stdout
        assert "192.168.60.2" in result.stdout
        assert "ip_link_hotspot" in result.stdout
        assert "routes_main" in result.stdout
        assert "hook_forward" in result.stdout
        assert "PHONE_RETURN_IP=192.168.137.3" in result.stdout
        assert "SECTION=tc_phone_return" in result.stdout
        assert "Ingress Redirect to device tun0" in result.stdout
        assert "release" in result.stdout or "16" in result.stdout
        for section in result.stdout.split("SECTION=")[1:]:
            assert len(("SECTION=" + section).encode()) <= 4096
        commands = self.log.read_text(encoding="utf-8")
        assert " -A " not in commands
        assert " -I " not in commands
        assert " -D " not in commands
        assert " route add " not in commands
        assert " -w 2 " in commands

    def test_idle_snapshot_does_not_query_network(self):
        (self.state / "config").write_text("STATE=IDLE\n", encoding="utf-8")
        (self.state / "phone.config").unlink()
        result = self.run()
        assert result.returncode == 0
        assert result.stdout == "STATE=IDLE\nSNAPSHOT=READ_ONLY\nQUERY_COUNT=0\nSNAPSHOT_COMPLETE=1\n"
        assert not self.log.exists() or self.log.read_text(encoding="utf-8") == ""

    def test_failed_policy_query_keeps_its_exit_status(self):
        result = self.run(DIAG_RULE_ERROR="1")
        assert result.returncode == 0, result.stdout + result.stderr
        section = result.stdout.split("SECTION=rules_13000_13010_13020\n", 1)[1].split("SECTION=", 1)[0]
        assert "policy query failed" in section
        assert "QUERY_EXIT=7" in section

    def test_missing_interface_query_code_is_preserved(self):
        result = self.run(DIAG_IF_ERROR="1")
        assert result.returncode == 0
        section = result.stdout.split("SECTION=ip_link_hotspot\n", 1)[1].split("SECTION=", 1)[0]
        assert "interface query failed" in section
        assert "QUERY_EXIT=9" in section

    def test_hotspot_route_uses_a_real_client_instead_of_the_local_router(self):
        result = self.run()
        assert result.returncode == 0, result.stdout + result.stderr
        section = result.stdout.split("SECTION=route_get_dns_from_hotspot\n", 1)[1].split("SECTION=", 1)[0]
        assert "from 192.168.50.20 dev rndis0 table 17860" in section
        assert "QUERY_EXIT=0" in section
        commands = self.log.read_text(encoding="utf-8")
        assert "from 192.168.50.1 iif wlan2" not in commands
        assert commands.count("ip -4 neigh show dev wlan2\n") == 1

    def test_hotspot_route_is_skipped_without_a_usable_client(self):
        for mode in ("empty", "invalid"):
            result = self.run(DIAG_NEIGH_MODE=mode)
            assert result.returncode == 0, result.stdout + result.stderr
            section = result.stdout.split("SECTION=route_get_dns_from_hotspot\n", 1)[1].split("SECTION=", 1)[0]
            assert "QUERY_EXIT=SKIPPED" in section
            assert "SKIP_REASON=" in section
        commands = self.log.read_text(encoding="utf-8")
        assert " iif wlan2" not in commands

    def test_failed_hotspot_neighbour_query_is_kept_and_does_not_guess_a_source(self):
        result = self.run(DIAG_NEIGH_MODE="error")
        assert result.returncode == 0, result.stdout + result.stderr
        section = result.stdout.split("SECTION=ip_neigh_hotspot\n", 1)[1].split("SECTION=", 1)[0]
        assert "neighbour query failed" in section and "QUERY_EXIT=5" in section
        route = result.stdout.split("SECTION=route_get_dns_from_hotspot\n", 1)[1].split("SECTION=", 1)[0]
        assert "QUERY_EXIT=SKIPPED" in route
        assert " iif wlan2" not in self.log.read_text(encoding="utf-8")

    def test_hook_query_failure_keeps_exit_status(self):
        result = self.run(DIAG_HOOK_ERROR="1")
        section = result.stdout.split("SECTION=hook_forward\n", 1)[1].split("SECTION=", 1)[0]
        assert "hook query failed" in section and "QUERY_EXIT=6" in section

    def test_watchdog_and_lease_fields_are_included(self):
        (self.state / "heartbeat").write_text("1000\n", encoding="utf-8")
        (self.state / "watchdog.pid").write_text("999999|12345\n", encoding="utf-8")
        result = self.run()
        section = result.stdout.split("SECTION=watchdog_and_lease\n", 1)[1].split("SECTION=", 1)[0]
        assert "watchdog_pid=999999" in section
        assert "stored_start_ticks=12345" in section
        assert "heartbeat_age_seconds=" in section

    def test_phone_queries_are_skipped_for_base_only_snapshot(self):
        (self.state / "phone.config").unlink()
        result = self.run()
        assert result.returncode == 0
        dns_section = result.stdout.split("SECTION=route_get_dns_from_vpn\n", 1)[1].split("SECTION=", 1)[0]
        assert "QUERY_EXIT=SKIPPED" in dns_section
        assert "route get 192.168.60.2" not in self.log.read_text(encoding="utf-8")

    def test_recovery_residue_is_not_reported_idle(self):
        (self.state / "config").write_text("STATE=IDLE\n", encoding="utf-8")
        (self.state / "recovery-required").write_text("cleanup\n", encoding="utf-8")
        result = self.run()
        assert result.returncode == 0
        assert "STATE=RECOVERY_REQUIRED" in result.stdout
        assert "SNAPSHOT_COMPLETE=1" in result.stdout

    def test_invalid_stored_interface_is_rejected_before_query(self):
        (self.state / "config").write_text("STATE=ACTIVE\nUSB_IF=bad iface\nHOTSPOT_IF=wlan2\n", encoding="utf-8")
        result = self.run()
        assert result.returncode != 0
        assert "INVALID_CONFIG" in result.stdout
        assert not self.log.exists() or self.log.read_text(encoding="utf-8") == ""

        (self.state / "config").write_text("STATE=ACTIVE\nUSB_IF=rndis0\nHOTSPOT_IF=wlan2\nHOTSPOT_IP=999.1.1.1\nHOTSPOT_SUBNET=192.168.50.0/24\nPHONE_IP=192.168.137.2\nPC_GATEWAY=192.168.137.1\nDNS_IP=192.168.137.1\n", encoding="utf-8")
        result = self.run()
        assert result.returncode != 0
        assert "INVALID_CONFIG" in result.stdout


def test_diagnose_script_is_posix_shell():
    result = subprocess.run([SHELL, "-n", unix_path(SCRIPT)], text=True, encoding="utf-8", errors="replace", capture_output=True, timeout=10)
    assert result.returncode == 0, result.stderr
