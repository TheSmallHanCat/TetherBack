import os
import shutil
import subprocess
from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "app" / "src" / "main" / "assets" / "urt-engine.sh"
SHELL = os.environ.get("URT_TEST_SHELL") or shutil.which("sh") or "/bin/sh"


def unix_path(path: Path) -> str:
    cygpath = shutil.which("cygpath")
    if cygpath:
        return subprocess.check_output([cygpath, "-u", str(path)], text=True, encoding="utf-8", errors="replace").strip()
    return path.as_posix()


def test_phone_tc_owner_parser_preserves_foreign_or_changed_nodes(tmp_path):
    # Real device u32 format; a changed identity must never become a broad delete.
    captured = (ROOT / "tests/fixtures/tc-u32-phone-return.txt").read_text()
    foreign = captured.replace("::861", "::862").replace("c0a88903", "c0a88963").replace("tun0", "tun1")
    definitions = SCRIPT.read_text(encoding="utf-8").split("\nresolve_script\ncommand=", 1)[0]
    helper = tmp_path / "tc-owner-parser.sh"
    helper.write_text(definitions + '\nphone_tc_owned_handle "$@"\n', encoding="utf-8")
    cases = [
        (captured, 0, "800::861", "0"),
        (captured + foreign, 0, "800::861", "0"),
        (foreign, 0, "", "0"),
        (captured.replace("terminal", "link 800:"), 2, "", "0"),
        (captured.replace("tun0", "tun01"), 2, "", "1"),
        (captured + captured, 2, "", "0"),
        (captured.replace("  action order", "  match 00060000/00ff0000 at 8\n  action order"), 2, "", "0"),
        (captured.replace("tun0", "*"), 2, "", "0"),
        (captured.replace("tun0", "*"), 0, "800::861", "1"),
    ]
    for text, code, handle, gone in cases:
        result = subprocess.run([SHELL, unix_path(helper), "192.168.137.3", "tun0", "861", gone],
                                input=text, text=True, encoding="utf-8", errors="replace", capture_output=True, timeout=5)
        assert result.returncode == code, result.stdout + result.stderr
        assert result.stdout.strip() == handle

FAKE = r"""
#!/bin/sh
kind=$(basename "$0")
line="$kind $*"
printf '%s\n' "$line" >>"$FAKE_LOG"

if [ -n "${FAKE_FAIL_TOKEN:-}" ]; then
    case "$line" in *"$FAKE_FAIL_TOKEN"*) printf 'fake mutation failure: %s\n' "$line" >&2; exit 23 ;; esac
fi
if [ -n "${FAKE_ERROR_TOKEN:-}" ]; then
    case "$line" in *"$FAKE_ERROR_TOKEN"*) printf 'fake query failure: %s\n' "$line" >&2; exit 7 ;; esac
fi

db="${FAKE_DB:?}"
has() { grep -F -x -q "$1" "$db" 2>/dev/null; }
add() { has "$1" || printf '%s\n' "$1" >>"$db"; }
remove() { tmp="$db.tmp.$$"; grep -F -x -v "$1" "$db" >"$tmp" 2>/dev/null || :; mv -f "$tmp" "$db"; }
db_value() { awk -F'|' -v key="$1" '$1 == key { print $2; exit }' "$db"; }

if [ "$kind" = "ip" ]; then
    case " $* " in
        *" route show table 17860 "*)
            if [ "${FAKE_ROUTE_CONFLICT:-0}" = 1 ]; then echo "unrelated dev eth0"; fi
            has route-hotspot && echo "192.168.50.0/24 dev wlan2";
            has route-pc && echo "192.168.137.1 dev rndis0";
            has route-default && echo "default via 192.168.137.1 dev rndis0";
            has route-unreachable && echo "unreachable default metric 42760";
            exit 0 ;;
        *" route show table 17861 "*)
            if [ "${FAKE_PHONE_ROUTE_CONFLICT:-0}" = 1 ]; then echo "unrelated dev eth0"; fi
            phone_src=192.168.137.2; has phone-return-address && phone_src=$(db_value phone-return-ip)
            has phone-route-pc && echo "192.168.137.1 dev rndis0 scope link src $phone_src";
            has phone-route-default && echo "default via 192.168.137.1 dev rndis0 src $phone_src";
            has phone-route-unreachable && echo "unreachable default metric 42760";
            exit 0 ;;
        *" rule show "*)
            echo "0: from all lookup local";
            has rule-hotspot && echo "13000: iif wlan2 from 192.168.50.0/24 lookup 17860";
            has rule-return && echo "13010: iif rndis0 to 192.168.50.0/24 lookup 17860";
            has phone-rule && echo "13020: iif tun0 from 192.168.60.2/32 lookup 17861";
            echo "32000: from all unreachable"; exit 0 ;;
        *" -o addr show dev wlan2 "*) echo "6: wlan2    inet 192.168.50.1/24 scope global wlan2"; exit 0 ;;
        *" -o addr show dev rndis0 "*)
            if has phone-address; then echo "7: rndis0    inet 192.168.137.2/24 scope global rndis0"; fi
            if has phone-return-address; then echo "7: rndis0    inet $(db_value phone-return-ip)/32 scope global rndis0"; fi
            if [ "${FAKE_LOCAL_RETURN:-0}" = 1 ]; then echo "7: rndis0    inet 192.168.137.3/32 scope global rndis0"; fi
            exit 0 ;;
        *" -o addr show dev tun0 "*)
            if has tun-address; then echo "9: tun0      inet 192.168.60.2/32 scope global tun0"; fi; exit 0 ;;
        *" -o addr show "*)
            has phone-address && echo "7: rndis0 inet 192.168.137.2/24 scope global rndis0"
            [ "${FAKE_LOCAL_RETURN:-0}" = 1 ] && echo "8: eth0 inet 192.168.137.3/32 scope global eth0"
            exit 0 ;;
        *" neigh show dev rndis0 "*) echo "192.168.137.1 lladdr 02:00:00:00:00:01 REACHABLE"; exit 0 ;;
        *" neigh show "*)
            echo "192.168.137.1 dev rndis0 lladdr 02:00:00:00:00:01 REACHABLE"
            [ "${FAKE_NEIGH_RETURN:-0}" = 1 ] && echo "192.168.137.4 dev rndis0 lladdr 02:00:00:00:00:04 REACHABLE"
            exit 0 ;;
        *" addr add "*) case "$*" in *"/32"*) return_addr=$(printf '%s\n' "$*" | sed -n 's/.*addr add \([^ ]*\).*/\1/p'); add phone-return-address; add "phone-return-ip|${return_addr%/*}" ;; *) add phone-address ;; esac; exit 0 ;;
        *" addr del "*) case "$*" in *"/32"*) return_addr=$(printf '%s\n' "$*" | sed -n 's/.*addr del \([^ ]*\).*/\1/p'); remove phone-return-address; remove "phone-return-ip|${return_addr%/*}" ;; *) remove phone-address ;; esac; exit 0 ;;
        *" route add "*" table 17860 "*)
            case "$*" in *"unreachable default"*) add route-unreachable ;; *"default via"*) add route-default ;; *"192.168.50.0/24"*) add route-hotspot ;; *"192.168.137.1/32"*) add route-pc ;; esac; exit 0 ;;
        *" route del "*" table 17860 "*)
            case "$*" in *"unreachable default"*) remove route-unreachable ;; *"route del default"*) remove route-default ;; *"192.168.50.0/24"*) remove route-hotspot ;; *"192.168.137.1/32"*) remove route-pc ;; esac; exit 0 ;;
        *" route add "*" table 17861 "*)
            case "$*" in *"unreachable default"*) add phone-route-unreachable ;; *"default via"*) add phone-route-default ;; *"192.168.137.1/32"*) add phone-route-pc ;; esac; exit 0 ;;
        *" route del "*" table 17861 "*)
            case "$*" in *"unreachable default"*) remove phone-route-unreachable ;; *"route del default"*) remove phone-route-default ;; *"192.168.137.1/32"*) remove phone-route-pc ;; esac; exit 0 ;;
        *" rule add "*" 13000 "*) add rule-hotspot; exit 0 ;;
        *" rule add "*" 13010 "*) add rule-return; exit 0 ;;
        *" rule del "*" 13000 "*) remove rule-hotspot; exit 0 ;;
        *" rule del "*" 13010 "*) remove rule-return; exit 0 ;;
        *" rule add "*" 13020 "*) add phone-rule; exit 0 ;;
        *" rule del "*" 13020 "*) remove phone-rule; exit 0 ;;
        *" link show dev rndis0 "*) echo "${FAKE_USB_INDEX:-7}: rndis0: <UP>"; exit 0 ;;
        *" link show dev "*) exit 0 ;;
    esac
    exit 0
fi

if [ "$kind" = "tc" ]; then
    case " $* " in
        *" qdisc show dev rndis0 "*)
            [ "${FAKE_TC_QUERY_ERROR:-0}" = 1 ] && exit 7
            if [ "${FAKE_TC_SHARED:-0}" = 1 ] || has tc-qdisc; then echo "qdisc clsact 8001: dev rndis0"; fi
            exit 0 ;;
        *" qdisc add dev rndis0 clsact "*) add tc-qdisc; exit 0 ;;
        *" qdisc del dev rndis0 clsact "*)
            if has tc-foreign || grep -F -q 'tc-filter|' "$db"; then exit 2; fi
            remove tc-qdisc; exit 0 ;;
        *" filter show dev rndis0 ingress "*)
            [ "${FAKE_TC_QUERY_ERROR:-0}" = 1 ] && exit 7
            [ "${FAKE_TC_PREF_OCCUPIED:-0}" = 1 ] && echo "filter protocol ip pref 17861 u32";
            case " $* " in *" pref 17861 "*) ;; *) [ "${FAKE_TC_OTHER_FILTER:-0}" = 1 ] && echo "filter protocol ip pref 17860 u32" ;; esac
            tc_return_ip=$(db_value phone-return-ip); [ -n "$tc_return_ip" ] || tc_return_ip=192.168.137.3
            if grep -F -q 'tc-filter|' "$db" 2>/dev/null; then
                tc_hex=$(printf '%s\n' "$tc_return_ip" | awk -F. '{printf "%02x%02x%02x%02x",$1,$2,$3,$4}')
                tc_target=tun0
                [ "${URT_TEST_TUN_PRESENT:-1}" = 0 ] && tc_target='*'
                printf '%s\n' 'filter protocol ip pref 17861 u32 chain 0 fh 800::861 order 2145 key ht 800 bkt 0 terminal flowid ??? not_in_hw' \
                    "  match $tc_hex/ffffffff at 16" "  action order 1: mirred (Ingress Redirect to device $tc_target) stolen"
            fi
            if has tc-foreign; then
                printf '%s\n' 'filter protocol ip pref 17861 u32 chain 0 fh 800::862 order 2146 key ht 800 bkt 0 terminal flowid ??? not_in_hw' \
                    '  match c0a88963/ffffffff at 16' '  action order 1: mirred (Ingress Redirect to device tun1) stolen'
            fi
            exit 0 ;;
        *" filter show dev rndis0 egress "*) exit 0 ;;
        *" filter add dev rndis0 ingress "*) tc_return_ip=$(db_value phone-return-ip); add "tc-filter|$tc_return_ip"; exit 0 ;;
        *" filter del dev rndis0 ingress protocol ip pref 17861 handle 800::861 u32 "*)
            tc_entry=$(awk -F'|' '$1=="tc-filter" {print;exit}' "$db")
            [ -n "$tc_entry" ] || exit 2
            remove "$tc_entry"; exit 0 ;;
        *" filter del "*) echo 'refusing broad or foreign filter deletion' >&2; exit 2 ;;
    esac
    exit 0
fi

if [ "$kind" = "iptables" ] || [ "$kind" = "ip6tables" ]; then
    table=filter
    op=
    chain=
    while [ "$#" -gt 0 ]; do
        case "$1" in
            -w) shift 2 ;;
            -t) table=$2; shift 2 ;;
            -N|-X|-S|-A|-C|-D|-I)
                op=$1; shift; chain=$1; shift
                [ "$op" = -I ] && [ "${1:-}" = 1 ] && shift
                break ;;
            *) shift ;;
        esac
    done
    rule="$*"
    chain_key="chain|$kind|$table|$chain"
    rule_key="rule|$kind|$table|$chain|$rule"
    chain_exists() {
        case "$1" in INPUT|OUTPUT|FORWARD|PREROUTING|POSTROUTING) return 0 ;; esac
        has "chain|$kind|$table|$1"
    }
    chain_has_target() {
        chain_rules=$(grep -F "rule|$kind|$table|$1|" "$db" 2>/dev/null)
        case "$chain_rules" in *"-j $2"*) return 0 ;; esac
        return 1
    }
    hook_exists() { has "hook|$kind|$table|$1|$2"; }
    hook_targets_chain() {
        awk -F'|' -v wanted_kind="$kind" -v wanted_table="$table" -v wanted_chain="$1" '$1 == "hook" && $2 == wanted_kind && $3 == wanted_table && $5 == wanted_chain { found=1 } END { exit found ? 0 : 1 }' "$db"
    }
    reject_hook_target() {
        hook_parent=$1
        target_chain=$2
        target_rule=$3
        case "$hook_parent" in
            PREROUTING)
                case "$target_rule" in *"-j MASQUERADE"*) printf 'fake invalid NAT: MASQUERADE cannot be attached to PREROUTING\n' >&2; return 1 ;; esac
                chain_has_target "$target_chain" MASQUERADE && { printf 'fake invalid NAT: chain %s contains MASQUERADE but is attached to PREROUTING\n' "$target_chain" >&2; return 1; } ;;
            POSTROUTING)
                case "$target_rule" in *"-j DNAT"*|*"--to-destination"*) printf 'fake invalid NAT: DNAT cannot be attached to POSTROUTING\n' >&2; return 1 ;; esac
                chain_has_target "$target_chain" DNAT && { printf 'fake invalid NAT: chain %s contains DNAT but is attached to POSTROUTING\n' "$target_chain" >&2; return 1; } ;;
        esac
        return 0
    }
    case "$op" in
        -S)
            if [ "${FAKE_CHAIN_CONFLICT:-0}" = 1 ]; then echo "-N $chain"; exit 0; fi
            chain_exists "$chain" && { echo "-N $chain"; grep -F "rule|$kind|$table|$chain|" "$db" 2>/dev/null | sed 's/^rule|[^|]*|[^|]*|[^|]*|/-A /'; exit 0; }
            exit 1 ;;
        -N)
            chain_exists "$chain" && { printf 'fake chain already exists: %s\n' "$chain" >&2; exit 1; }
            add "$chain_key"; exit 0 ;;
        -X)
            chain_exists "$chain" || exit 1
            grep -F -q "rule|$kind|$table|$chain|" "$db" 2>/dev/null && { printf 'fake chain is not empty: %s\n' "$chain" >&2; exit 2; }
            hook_targets_chain "$chain" && { printf 'fake chain still has a hook: %s\n' "$chain" >&2; exit 2; }
            remove "$chain_key"; exit 0 ;;
        -A|-I)
            if [ "$table" = nat ] && { [ "$chain" = PREROUTING ] || [ "$chain" = POSTROUTING ]; }; then
                target=$(printf '%s\n' "$rule" | awk '{ for (i=1; i<NF; i++) if ($i == "-j") { print $(i+1); exit } }')
                if chain_exists "$target"; then reject_hook_target "$chain" "$target" "$rule" || exit 2; add "hook|$kind|$table|$chain|$target"; fi
            elif [ "$table" = nat ]; then
                if hook_exists PREROUTING "$chain"; then case "$rule" in *"-j MASQUERADE"*) reject_hook_target PREROUTING "$chain" "$rule" || exit 2 ;; esac; fi
                if hook_exists POSTROUTING "$chain"; then case "$rule" in *"-j DNAT"*|*"--to-destination"*) reject_hook_target POSTROUTING "$chain" "$rule" || exit 2 ;; esac; fi
            fi
            add "$rule_key"; exit 0 ;;
        -C)
            if [ "${FAKE_MISSING_JUMP_EXIT2:-0}" = 1 ]; then
                missing_target=$(printf '%s\n' "$rule" | awk '{for(i=1;i<NF;i++) if($i=="-j"){print $(i+1);exit}}')
                case "$missing_target" in URT_*) chain_exists "$missing_target" || exit 2 ;; esac
            fi
            has "$rule_key" && exit 0
            exit 1 ;;
        -D)
            has "$rule_key" || exit 1
            if [ "$table" = nat ] && { [ "$chain" = PREROUTING ] || [ "$chain" = POSTROUTING ]; }; then
                target=$(printf '%s\n' "$rule" | awk '{ for (i=1; i<NF; i++) if ($i == "-j") { print $(i+1); exit } }')
                remove "hook|$kind|$table|$chain|$target"
            fi
            remove "$rule_key"; exit 0 ;;
        *) exit 2 ;;
    esac
fi

if [ "$kind" = "sysctl" ]; then
    case " $* " in
        *" -n net.ipv4.ip_forward "*) echo "${FAKE_FORWARD:-0}"; exit 0 ;;
        *" -n net.ipv4.conf.all.rp_filter "*) echo "${FAKE_ALL_RPF:-0}"; exit 0 ;;
        *" -n net.ipv4.conf.tun0.accept_local "*) [ "${FAKE_TUN_GONE:-0}" = 1 ] && { remove sysctl-accept; exit 1; }; has sysctl-accept && echo 1 || echo 0; exit 0 ;;
        *" -n net.ipv4.conf.tun0.rp_filter "*) [ "${FAKE_TUN_GONE:-0}" = 1 ] && { remove sysctl-rpf; exit 1; }; has sysctl-rpf && echo 0 || echo 1; exit 0 ;;
        *" -w net.ipv4.conf.tun0.accept_local=1 "*) add sysctl-accept; exit 0 ;;
        *" -w net.ipv4.conf.tun0.rp_filter=0 "*) add sysctl-rpf; exit 0 ;;
        *" -w net.ipv4.conf.tun0.accept_local=0 "*) remove sysctl-accept; exit 0 ;;
        *" -w net.ipv4.conf.tun0.rp_filter=1 "*) remove sysctl-rpf; exit 0 ;;
    esac
    exit 0
fi
exit 0
"""


class TestEngine:
    def setup_method(self):
        import tempfile

        self.tmp = Path(tempfile.mkdtemp(prefix="urt-engine-"))
        self.state = self.tmp / "runtime with space"
        self.state.mkdir()
        self.bin = self.tmp / "fake bin"
        self.bin.mkdir()
        self.log = self.tmp / "calls.log"
        self.db = self.tmp / "fake.db"
        self.db.write_text("", encoding="utf-8")
        self.state_arg = unix_path(self.state)
        self.bin_arg = unix_path(self.bin)
        self.log_arg = unix_path(self.log)
        self.db_arg = unix_path(self.db)
        for name in ("ip", "iptables", "ip6tables", "sysctl", "tc"):
            target = self.bin / name
            target.write_text(FAKE, encoding="utf-8")
            target.chmod(0o755)
        prod_ip = self.bin / "prod-ip"
        prod_ip.write_text(
            "#!/bin/sh\n"
            "case \" $* \" in\n"
            "  *\" -o link show \"*) echo '7: rndis0: <BROADCAST,UP,LOWER_UP> mtu 1500'; echo '8: wlan2: <BROADCAST,UP,LOWER_UP> mtu 1500' ;;\n"
            "  *\" -4 -o addr show dev wlan2 \"*) echo '8: wlan2    inet 192.168.50.1/24 scope global wlan2' ;;\n"
            "  *\" -4 -o addr show dev rndis0 \"*) echo '7: rndis0   inet 192.168.137.2/24 scope global rndis0' ;;\n"
            "esac\n",
            encoding="utf-8",
        )
        prod_ip.chmod(0o755)
        prod_dumpsys = self.bin / "prod-dumpsys"
        prod_dumpsys.write_text(
            "#!/bin/sh\n"
            "i=0; while [ $i -lt 30000 ]; do echo 'historical tether diagnostic noise'; i=$((i + 1)); done\n"
            "cat <<'EOF'\n"
            "Previous upstream interface(s): [rmnet_old]\n"
            "Current upstream interface(s): [rmnet_data5]\n"
            "rndis0 - TetheredState - lastError = 0\n"
            "wlan2 - TetheredState - lastError = 0\n"
            "mIsBpfEnabled=true enableBpfOffload=true\n"
            "EOF\n",
            encoding="utf-8",
        )
        prod_dumpsys.chmod(0o755)
        prod_getprop = self.bin / "prod-getprop"
        prod_getprop.write_text("#!/bin/sh\nprintf 'ptp,adb\\n'\n", encoding="utf-8")
        prod_getprop.chmod(0o755)
        prod_settings = self.bin / "prod-settings"
        prod_settings.write_text("#!/bin/sh\ncase \"$*\" in *mobile_data*) echo 0 ;; *tether_offload_disabled*) echo 1 ;; *) echo 0 ;; esac\n", encoding="utf-8")
        prod_settings.chmod(0o755)
        self.base_env = os.environ.copy()
        self.base_env.update(
            {
                "URT_TEST_MODE": "1",
                "URT_TEST_USB_IFACES": "rndis0",
                "URT_TEST_HOTSPOT_IF": "wlan2",
                "URT_TEST_HOTSPOT_IP": "192.168.50.1",
                "URT_TEST_HOTSPOT_SUBNET": "192.168.50.0/24",
                "URT_TEST_MOBILE_DATA": "0",
                "URT_TEST_CELLULAR_UPSTREAM": "none",
                "URT_TEST_TUN_IF": "tun0",
                "URT_TEST_TUN_PRESENT": "1",
                "URT_WATCH_SHELL": SHELL,
                "URT_IP_CMD": f"{self.bin_arg}/ip",
                "URT_IPTABLES_CMD": f"{self.bin_arg}/iptables",
                "URT_IP6TABLES_CMD": f"{self.bin_arg}/ip6tables",
                "URT_SYSCTL_CMD": f"{self.bin_arg}/sysctl",
                "URT_TC_CMD": f"{self.bin_arg}/tc",
                "FAKE_LOG": self.log_arg,
                "FAKE_DB": self.db_arg,
                "URT_TEST_NOW": "1000",
                "URT_WATCH_ONCE": "1",
                "PATH": os.environ.get("PATH", ""),
            }
        )

    def teardown_method(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def run(self, *args, **extra):
        env = self.base_env.copy()
        env.update(extra)
        for key, value in extra.items():
            if value is None:
                env.pop(key, None)
        return subprocess.run(
            [SHELL, unix_path(SCRIPT), *[self.state_arg if isinstance(arg, Path) else str(arg) for arg in args]],
            env=env,
            text=True, encoding="utf-8", errors="replace",
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=60,
        )

    def run_fake_iptables(self, *args, **extra):
        env = self.base_env.copy()
        env.update(extra)
        return subprocess.run(
            [SHELL, f"{self.bin_arg}/iptables", *map(str, args)],
            env=env,
            text=True, encoding="utf-8", errors="replace",
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=10,
        )

    def base_args(self):
        return ("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1")

    def start_base(self):
        result = self.run(*self.base_args())
        assert result.returncode == 0, result.stdout + result.stderr

    def phone_start(self, vpn_ip="192.168.60.2", **extra):
        extra.setdefault("URT_TEST_TUN_IF", "tun0")
        extra.setdefault("URT_TEST_TUN_PRESENT", "1")
        return self.run("phone-start", self.state, vpn_ip, **extra)

    def test_invalid_input_does_zero_network_writes(self):
        result = self.run("start", self.state, "rndis0", "wlan2", "192.168.137.0", "192.168.137.1", "192.168.137.1")
        assert result.returncode != 0
        assert "INVALID_PHONE_IP" in result.stdout
        assert not self.log.exists() or self.log.read_text(encoding="utf-8") == ""
        assert not (self.state / "manifest").exists()

    def test_invalid_dns_is_rejected_before_network_writes(self):
        result = self.run("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "127.0.0.1")
        assert result.returncode != 0
        assert "INVALID_DNS_IP" in result.stdout
        assert not self.log.exists() or self.log.read_text(encoding="utf-8") == ""
        assert not (self.state / "manifest").exists()

    def test_down_or_unknown_links_refuse_start_before_network_writes(self):
        for state in ("DOWN", "UNKNOWN", "MISSING"):
            result = self.run(*self.base_args(), URT_TEST_USB_LINK_STATE=state)
            assert result.returncode != 0, result.stdout
            assert "ERROR_CODE=USB_LINK_NOT_READY" in result.stdout
            assert not (self.state / "manifest").exists()
        result = self.run(*self.base_args(), URT_TEST_HOTSPOT_LINK_STATE="DOWN")
        assert result.returncode != 0 and "HOTSPOT_LINK_NOT_READY" in result.stdout
        probe = self.run("probe", self.state, URT_TEST_USB_LINK_STATE="DOWN")
        assert "USB_LINK_STATES=rndis0:DOWN" in probe.stdout
        assert "HOTSPOT_LINK_STATE=UP" in probe.stdout

    @pytest.mark.parametrize("link, expected", [
        ("<NO-CARRIER,BROADCAST,UP> mtu 1500", "DOWN"),
        ("<BROADCAST,UP> mtu 1500 state DOWN", "DOWN"),
        ("<BROADCAST,UP> mtu 1500 state UNKNOWN", "UP"),
        ("<UP> mtu 1500", "UP"),
    ])
    def test_usb_carrier_probe_and_start(self, link, expected):
        definitions = SCRIPT.read_text(encoding="utf-8").split("\nresolve_script\ncommand=", 1)[0]
        harness = self.tmp / "links.sh"
        harness.write_bytes((definitions + r'''
detect_environment
detect_environment() { :; }
URT_TEST_MODE=0
run_ip() {
    case "$5" in
        rndis0) echo "7: rndis0: $USB_LINK" ;;
        wlan2) echo "8: wlan2: <NO-CARRIER,UP> mtu 1500 state DOWN" ;;
    esac
}
probe_cmd
USB_IF=$1; REQUESTED_HOTSPOT_IF=$2; PHONE_IP=$3; PC_GATEWAY=$4; DNS_IP=$5
validate_start_inputs
''').encode("utf-8"))
        result = subprocess.run([SHELL, unix_path(harness), *self.base_args()[2:]],
                                env=dict(self.base_env, USB_LINK=link), text=True, capture_output=True, timeout=15)
        assert f"USB_LINK_STATES=rndis0:{expected}" in result.stdout
        assert "HOTSPOT_LINK_STATE=UP" in result.stdout
        if expected == "DOWN":
            assert result.returncode != 0 and "ERROR_CODE=USB_LINK_NOT_READY" in result.stdout
        else:
            assert result.returncode == 0, result.stdout + result.stderr

    def test_table_and_chain_conflicts_are_rejected_before_manifest(self):
        result = self.run("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1", FAKE_ROUTE_CONFLICT="1")
        assert result.returncode != 0
        assert "ROUTE_TABLE_CONFLICT" in result.stdout
        assert not (self.state / "manifest").exists()

        result = self.run("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1", FAKE_CHAIN_CONFLICT="1")
        assert result.returncode != 0
        assert "FIREWALL_CHAIN_CONFLICT" in result.stdout

        result = self.run("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1", FAKE_ERROR_TOKEN="ip -4 route show table 17860")
        assert result.returncode != 0
        assert "ROUTE_QUERY_FAILED" in result.stdout
        assert not (self.state / "manifest").exists()

    def test_fake_nat_hook_validation_rejects_mixed_chain_and_accepts_split_chains(self):
        mixed = "MIXED_NAT"
        assert self.run_fake_iptables("-t", "nat", "-N", mixed).returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-A", mixed, "-s", "192.168.50.0/24", "-o", "rndis0", "-j", "MASQUERADE").returncode == 0
        rejected = self.run_fake_iptables("-t", "nat", "-I", "PREROUTING", "1", "-j", mixed)
        assert rejected.returncode != 0
        assert "MASQUERADE" in rejected.stderr and "PREROUTING" in rejected.stderr

        wrong_hook = "WRONG_HOOK"
        assert self.run_fake_iptables("-t", "nat", "-N", wrong_hook).returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-I", "PREROUTING", "1", "-j", wrong_hook).returncode == 0
        rejected_target = self.run_fake_iptables("-t", "nat", "-A", wrong_hook, "-j", "MASQUERADE")
        assert rejected_target.returncode != 0
        assert "MASQUERADE" in rejected_target.stderr and "PREROUTING" in rejected_target.stderr

        wrong_dnat = "WRONG_DNAT_HOOK"
        assert self.run_fake_iptables("-t", "nat", "-N", wrong_dnat).returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-A", wrong_dnat, "-p", "udp", "--dport", "53", "-j", "DNAT", "--to-destination", "192.168.137.1:53").returncode == 0
        rejected_dnat = self.run_fake_iptables("-t", "nat", "-I", "POSTROUTING", "1", "-j", wrong_dnat)
        assert rejected_dnat.returncode != 0
        assert "DNAT" in rejected_dnat.stderr and "POSTROUTING" in rejected_dnat.stderr

        wrong_dnat_target = "WRONG_DNAT_TARGET"
        assert self.run_fake_iptables("-t", "nat", "-N", wrong_dnat_target).returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-I", "POSTROUTING", "1", "-j", wrong_dnat_target).returncode == 0
        rejected_dnat_target = self.run_fake_iptables("-t", "nat", "-A", wrong_dnat_target, "-j", "DNAT", "--to-destination", "192.168.137.1:53")
        assert rejected_dnat_target.returncode != 0
        assert "DNAT" in rejected_dnat_target.stderr and "POSTROUTING" in rejected_dnat_target.stderr

        snat = "URT_USBRT_SNAT"
        dns = "URT_USBRT_DNS"
        assert self.run_fake_iptables("-t", "nat", "-N", snat).returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-A", snat, "-s", "192.168.50.0/24", "-o", "rndis0", "-j", "MASQUERADE").returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-I", "POSTROUTING", "1", "-j", snat).returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-N", dns).returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-A", dns, "-p", "udp", "--dport", "53", "-j", "DNAT", "--to-destination", "192.168.137.1:53").returncode == 0
        assert self.run_fake_iptables("-t", "nat", "-I", "PREROUTING", "1", "-j", dns).returncode == 0

        db_lines = self.db.read_text(encoding="utf-8").splitlines()
        hooks = [line.split("|") for line in db_lines if line.startswith("hook|")]
        assert any(parts[3:] == ["POSTROUTING", snat] for parts in hooks)
        assert any(parts[3:] == ["PREROUTING", dns] for parts in hooks)
        assert not any(parts[3:] == ["PREROUTING", snat] for parts in hooks)
        assert not any(parts[3:] == ["POSTROUTING", dns] for parts in hooks)

    def test_start_refuses_unfinished_preparing_or_manifest_state(self):
        (self.state / "config").write_text("STATE=PREPARING\n", encoding="utf-8")
        (self.state / "manifest").write_text("SYSCTL|net.ipv4.ip_forward|0|1\n", encoding="utf-8")
        result = self.run("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1")
        assert result.returncode != 0
        assert "ERROR_CODE=RECOVERY_REQUIRED" in result.stdout
        assert "SYSCTL|net.ipv4.ip_forward|0|1" in (self.state / "manifest").read_text(encoding="utf-8")

        shutil.rmtree(self.state)
        self.state.mkdir()
        (self.state / "manifest").write_text("ROUTE|192.168.137.1/32|rndis0|17860\n", encoding="utf-8")
        result = self.run("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1")
        assert result.returncode != 0
        assert "ERROR_CODE=RECOVERY_REQUIRED" in result.stdout

    def test_probe_parses_current_dumpsys_fixture_and_rejects_unknown_upstream(self):
        probe = self.run(
            "probe",
            "/data/user/0/test/files/runtime",
            URT_TEST_MODE=None,
            URT_IP_CMD=f"{self.bin_arg}/prod-ip",
            URT_DUMPSYS_CMD=f"{self.bin_arg}/prod-dumpsys",
            URT_GETPROP_CMD=f"{self.bin_arg}/prod-getprop",
            URT_SETTINGS_CMD=f"{self.bin_arg}/prod-settings",
        )
        assert probe.returncode == 0, probe.stdout + probe.stderr
        assert "HOTSPOT_IF=wlan2" in probe.stdout
        assert "CELLULAR_UPSTREAM=rmnet_data5" in probe.stdout
        assert "BPF_ENABLED=1" in probe.stdout
        assert "TETHERED=1" in probe.stdout

        rejected = self.run(
            "start",
            self.state,
            "rndis0",
            "wlan2",
            "192.168.137.2",
            "192.168.137.1",
            "192.168.137.1",
            URT_TEST_CELLULAR_UPSTREAM="UNKNOWN",
        )
        assert rejected.returncode != 0
        assert "CELLULAR_UPSTREAM_ACTIVE" in rejected.stdout
        assert not (self.state / "manifest").exists()

    def test_failure_rolls_back_and_does_not_leave_active_state(self):
        result = self.run(
            "start",
            self.state,
            "rndis0",
            "wlan2",
            "192.168.137.2",
            "192.168.137.1",
            "192.168.137.1",
            FAKE_FAIL_TOKEN="iptables -w 5 -t filter -I FORWARD",
        )
        assert result.returncode != 0
        assert "APPLY_FAILED" in result.stdout
        assert "FAILED_COMMAND=" in result.stdout
        assert "FAILED_EXIT_CODE=23" in result.stdout
        assert "FAILED_STDERR=fake mutation failure" in result.stdout
        assert not (self.state / "config").exists()
        assert not (self.state / "manifest").exists()
        assert self.db.read_text(encoding="utf-8") == ""

    def test_fixed_engine_nat_chains_are_hook_isolated(self):
        result = self.run("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1")
        assert result.returncode == 0, result.stdout + result.stderr
        db_lines = self.db.read_text(encoding="utf-8").splitlines()
        hooks = [line.split("|") for line in db_lines if line.startswith("hook|")]
        assert any(parts[3:] == ["POSTROUTING", "URT_USBRT_SNAT"] for parts in hooks)
        assert any(parts[3:] == ["PREROUTING", "URT_USBRT_DNS"] for parts in hooks)
        assert not any(parts[3:] == ["PREROUTING", "URT_USBRT_SNAT"] for parts in hooks)
        assert not any(parts[3:] == ["POSTROUTING", "URT_USBRT_DNS"] for parts in hooks)
        assert self.run("stop", self.state).returncode == 0

    def test_start_stop_are_idempotent_and_cleanup_only_owned_objects(self):
        args = ("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1")
        result = self.run(*args)
        assert result.returncode == 0, result.stdout + result.stderr
        assert "STATE=ACTIVE" in result.stdout
        again = self.run(*args)
        assert again.returncode == 0
        assert "already applied" in again.stdout
        stopped = self.run("stop", self.state)
        assert stopped.returncode == 0
        assert "STATE=IDLE" in stopped.stdout
        stopped_again = self.run("stop", self.state)
        assert stopped_again.returncode == 0
        assert "STATE=IDLE" in stopped_again.stdout
        restarted = self.run(*args)
        assert restarted.returncode == 0
        assert self.run("stop", self.state).returncode == 0
        calls = self.log.read_text(encoding="utf-8")
        assert " -F " not in calls
        assert " -X FORWARD" not in calls

    def test_capped_deadline_retry_uses_original_start(self):
        args = (*self.base_args(), "3600", "5000")
        first = self.run(*args)
        assert first.returncode == 0, first.stdout + first.stderr
        config = (self.state / "config").read_bytes()
        assert b"DEADLINE_UPTIME=4600" in config
        retry = self.run(*args, URT_TEST_NOW="1100")
        assert retry.returncode == 0, retry.stdout + retry.stderr
        different = self.run(*self.base_args(), "3600", "4500", URT_TEST_NOW="1100")
        assert different.returncode != 0 and "ERROR_CODE=ALREADY_ACTIVE" in different.stdout
        assert (self.state / "config").read_bytes() == config
        assert (self.state / "heartbeat").read_text().strip() == "1000"

    @pytest.mark.parametrize("problem", ["recovery-required", "phone-recovery", "missing", "empty"])
    def test_heartbeat_refuses_recovery(self, problem):
        (self.state / "config").write_bytes(b"STATE=ACTIVE\n")
        (self.state / "heartbeat").write_bytes(b"900\n")
        if problem != "missing":
            (self.state / "manifest").write_bytes(b"" if problem == "empty" else b"owned\n")
        if problem in ("recovery-required", "phone-recovery"):
            (self.state / problem).touch()
        result = self.run("heartbeat", self.state)
        assert result.returncode != 0 and "ERROR_CODE=RECOVERY_REQUIRED" in result.stdout
        assert (self.state / "heartbeat").read_bytes() == b"900\n"

    def test_heartbeat_renews_active_session_with_manifest(self):
        (self.state / "config").write_bytes(b"STATE=ACTIVE\n")
        (self.state / "manifest").write_bytes(b"owned\n")
        (self.state / "heartbeat").write_bytes(b"990\n")
        result = self.run("heartbeat", self.state)
        assert result.returncode == 0, result.stdout + result.stderr
        assert (self.state / "heartbeat").read_text().strip() == "1000"

    def test_lock_contention_reports_root_busy(self):
        flock = self.bin / "flock"
        flock.write_bytes(b"#!/bin/sh\nexit 1\n")
        flock.chmod(0o755)
        self.base_env["PATH"] = str(self.bin) + os.pathsep + self.base_env["PATH"]
        for args in (self.base_args(), ("stop", self.state), ("phone-stop", self.state),
                     ("phone-start", self.state, "192.168.60.2")):
            if args[0] == "phone-start":
                (self.state / "config").write_bytes(b"STATE=ACTIVE\n")
            result = self.run(*args)
            assert result.returncode != 0 and "ERROR_CODE=ROOT_BUSY" in result.stdout, result.stdout

    def test_start_runtime_deadline_is_optional_bounded_and_not_refreshed(self):
        result = self.run(*self.base_args(), "3600")
        assert result.returncode == 0, result.stdout + result.stderr
        status = self.run("status", self.state)
        assert status.returncode == 0
        assert "MAX_RUNTIME_SECONDS=3600" in status.stdout
        assert "STARTED_AT=1000" in status.stdout
        assert "DEADLINE_UPTIME=4600" in status.stdout
        assert "HOTSPOT_IP=192.168.50.1" in status.stdout
        assert "HOTSPOT_SUBNET=192.168.50.0/24" in status.stdout
        same = self.run(*self.base_args(), "3600")
        assert same.returncode == 0
        different = self.run(*self.base_args())
        assert different.returncode != 0
        assert "ALREADY_ACTIVE" in different.stdout
        assert self.run("stop", self.state).returncode == 0

        delayed = self.run(*self.base_args(), "3600", "4500")
        assert delayed.returncode == 0, delayed.stdout + delayed.stderr
        delayed_status = self.run("status", self.state)
        assert "DEADLINE_UPTIME=4500" in delayed_status.stdout
        assert self.run(*self.base_args(), "3600", "4400").returncode != 0
        assert self.run("stop", self.state).returncode == 0

        invalid = self.run(*self.base_args(), "30")
        assert invalid.returncode != 0
        assert "INVALID_MAX_RUNTIME" in invalid.stdout
        expired = self.run(*self.base_args(), "3600", "1000")
        assert expired.returncode != 0
        assert "DEADLINE_EXPIRED" in expired.stdout

    def test_phone_start_stop_is_idempotent_and_uses_private_chains(self):
        self.start_base()
        started = self.phone_start()
        assert started.returncode == 0, started.stdout + started.stderr
        assert "PHONE_STATE=ACTIVE" in started.stdout
        status = self.run("status", self.state)
        assert status.returncode == 0
        assert "PHONE_STATE=ACTIVE" in status.stdout
        assert "PHONE_TUN_IF=tun0" in status.stdout
        assert "VPN_IP=192.168.60.2" in status.stdout
        assert "PHONE_RETURN_IP=192.168.137.3" in status.stdout
        db = self.db.read_text(encoding="utf-8")
        assert "chain|iptables|filter|URT_PHONE_FWD" in db
        assert "chain|iptables|filter|URT_PHONE_IN" in db
        assert "chain|iptables|nat|URT_PHONE_SNAT" in db
        assert "chain|iptables|raw|URT_PHONE_RAW" in db
        assert "rule|iptables|filter|FORWARD|-i tun0 -j URT_PHONE_FWD" in db
        assert "rule|iptables|filter|INPUT|-j URT_PHONE_IN" in db
        assert "rule|iptables|nat|POSTROUTING|-j URT_PHONE_SNAT" in db
        assert "rule|iptables|raw|OUTPUT|-o tun0 -s 192.168.60.2/32 -j URT_PHONE_RAW" in db
        assert "rule|iptables|filter|OUTPUT" not in db
        assert "phone-route-default" in db
        assert "route-default" in db
        assert "phone-return-address" in db
        assert "tc-filter|192.168.137.3" in db
        assert "--to-source 192.168.137.3" in db
        stopped = self.run("phone-stop", self.state)
        assert stopped.returncode == 0, stopped.stdout + stopped.stderr
        assert "PHONE_STATE=IDLE" in stopped.stdout
        assert self.run("phone-stop", self.state).returncode == 0
        db_after = self.db.read_text(encoding="utf-8")
        assert "URT_PHONE_" not in db_after
        assert "phone-route-" not in db_after
        assert "phone-rule" not in db_after
        assert "sysctl-accept" not in db_after
        assert "sysctl-rpf" not in db_after
        assert "phone-return-address" not in db_after
        assert "tc-filter|" not in db_after
        assert "tc-qdisc" not in db_after
        assert "route-default" in db_after

    @pytest.mark.parametrize("created, current_index, keep", [(True, 7, False), (True, 8, True), (False, 7, True)])
    def test_phone_tc_releases_shared_upstream_clsact_only_on_original_usb(self, created, current_index, keep):
        upstream = self.state / "upstream"
        upstream.mkdir()
        (upstream / "state").write_bytes(
            b"UPSTREAM_STATE=ACTIVE\nUSB_IF=rndis0\nUSB_INDEX=7\n" + (b"CLSACT_CREATED=1\n" if created else b""))
        self.db.write_bytes(b"tc-qdisc\n")
        definitions = SCRIPT.read_text(encoding="utf-8").split("\nresolve_script\ncommand=", 1)[0]
        harness = self.tmp / "shared-clsact.sh"
        harness.write_bytes((definitions + r'''
STATE_DIR=$1; BASE_USB_IF=rndis0; TUN_IF=tun0; PHONE_RETURN_IP=192.168.137.3
MANIFEST_OVERRIDE=$PHONE_MANIFEST_NAME
phone_tc_preflight
phone_apply_tc || exit 2
rollback_manifest || exit 3
''').encode("utf-8"))
        result = subprocess.run([SHELL, unix_path(harness), self.state_arg],
                                env=dict(self.base_env, FAKE_USB_INDEX=str(current_index)),
                                text=True, capture_output=True, timeout=20)
        assert result.returncode == 0, result.stdout + result.stderr
        assert ("tc-qdisc" in self.db.read_text()) == keep
        assert "tc-filter|" not in self.db.read_text()
        assert "tc qdisc add" not in self.log.read_text()

    def test_phone_tc_selects_free_address_and_preserves_shared_filters(self):
        self.start_base()
        started = self.phone_start(FAKE_LOCAL_RETURN="1", FAKE_NEIGH_RETURN="1")
        assert started.returncode == 0, started.stdout + started.stderr
        assert "PHONE_RETURN_IP=192.168.137.5" in (self.state / "phone.config").read_text()
        with self.db.open("a", encoding="utf-8") as stream:
            stream.write("tc-foreign\n")
        stopped = self.run("phone-stop", self.state)
        assert stopped.returncode == 0, stopped.stdout + stopped.stderr
        remaining = self.db.read_text()
        assert "tc-foreign" in remaining
        assert "tc-qdisc" in remaining  # It now also belongs to another user.
        assert "tc-filter|" not in remaining
        assert "phone-return-address" not in remaining
        assert "route-default" in remaining
        assert "handle 800::861 u32" in self.log.read_text()

    def test_phone_tc_failed_add_and_failed_delete_are_recoverable(self):
        self.start_base()
        failed = self.phone_start(FAKE_FAIL_TOKEN="tc filter add")
        assert failed.returncode != 0
        assert "PHONE_APPLY_FAILED" in failed.stdout, failed.stdout + failed.stderr
        assert not (self.state / "phone.manifest").exists()
        assert "tc-qdisc" not in self.db.read_text()
        assert "phone-return-address" not in self.db.read_text()
        assert self.phone_start().returncode == 0
        failed = self.run("phone-stop", self.state, FAKE_FAIL_TOKEN="tc filter del")
        assert failed.returncode != 0 and "RECOVERY_REQUIRED" in failed.stdout
        pending = (self.state / "phone.manifest").read_text()
        assert "TC_FILTER|" in pending and "TC_QDISC|" in pending
        retried = self.run("phone-stop", self.state)
        assert retried.returncode == 0, retried.stdout + retried.stderr
        assert "tc-qdisc" not in self.db.read_text()
        assert not (self.state / "phone.manifest").exists()

    def test_phone_stop_after_reboot_accepts_missing_jump_targets(self):
        (self.state / "phone.config").write_text("STATE=ACTIVE\nSTARTED_AT=5000\n", encoding="utf-8")
        hooks = (
            "IPT|4|filter|FORWARD|-i tun0 -j URT_PHONE_FWD\n"
            "IPT|4|filter|INPUT|-j URT_PHONE_IN\n"
            "IPT|4|nat|POSTROUTING|-j URT_PHONE_SNAT\n"
            "IPT|4|raw|OUTPUT|-o tun0 -s 192.168.60.2/32 -j URT_PHONE_RAW\n"
        )
        (self.state / "phone.manifest").write_text(hooks, encoding="utf-8")
        result = self.run("phone-stop", self.state, FAKE_MISSING_JUMP_EXIT2="1")
        assert result.returncode == 0, result.stdout + result.stderr
        assert "PHONE_STATE=IDLE" in result.stdout
        assert not (self.state / "phone.manifest").exists()
        assert " -D " not in self.log.read_text(encoding="utf-8")

    def test_missing_jump_query_error_retains_phone_recovery(self):
        (self.state / "phone.config").write_text("STATE=ACTIVE\n", encoding="utf-8")
        pending = "IPT|4|raw|OUTPUT|-o tun0 -s 192.168.60.2/32 -j URT_PHONE_RAW\n"
        (self.state / "phone.manifest").write_text(pending, encoding="utf-8")
        failed = self.run("phone-stop", self.state,
                          FAKE_ERROR_TOKEN="iptables -w 5 -t raw -S URT_PHONE_RAW")
        assert failed.returncode != 0 and "RECOVERY_REQUIRED" in failed.stdout
        assert (self.state / "phone.manifest").read_text(encoding="utf-8") == pending
        assert (self.state / "phone-recovery").exists()
        assert self.run("phone-stop", self.state).returncode == 0

    def test_existing_jump_is_deleted_from_original_builtin_chain(self):
        (self.state / "phone.config").write_text("STATE=ACTIVE\n", encoding="utf-8")
        assert self.run_fake_iptables("-t", "filter", "-N", "URT_PHONE_FWD").returncode == 0
        assert self.run_fake_iptables("-t", "filter", "-I", "FORWARD", "1", "-i", "tun0", "-j", "URT_PHONE_FWD").returncode == 0
        (self.state / "phone.manifest").write_text(
            "CHAIN|4|filter|URT_PHONE_FWD\nIPT|4|filter|FORWARD|-i tun0 -j URT_PHONE_FWD\n",
            encoding="utf-8")
        result = self.run("phone-stop", self.state)
        assert result.returncode == 0, result.stdout + result.stderr
        calls = self.log.read_text(encoding="utf-8")
        assert "-D FORWARD -i tun0 -j URT_PHONE_FWD" in calls
        assert "-D URT_PHONE_FWD" not in calls
        assert self.db.read_text(encoding="utf-8") == ""

    def test_phone_tc_preexisting_priority_is_never_deleted(self):
        self.start_base()
        offset = len(self.log.read_text())
        failed = self.phone_start(FAKE_TC_SHARED="1", FAKE_TC_PREF_OCCUPIED="1")
        assert failed.returncode != 0 and "PHONE_TC_PREF_CONFLICT" in failed.stdout
        assert "tc filter del" not in self.log.read_text()[offset:]
        assert "tc qdisc del" not in self.log.read_text()[offset:]
        assert not (self.state / "phone.manifest").exists()

    def test_phone_start_rejects_mobile_data_and_conflicts_without_phone_writes(self):
        self.start_base()
        rejected = self.phone_start(URT_TEST_MOBILE_DATA="1")
        assert rejected.returncode != 0
        assert "CELLULAR_UPSTREAM_ACTIVE" in rejected.stdout
        assert not (self.state / "phone.manifest").exists()
        assert "URT_PHONE_" not in self.db.read_text(encoding="utf-8")

        rejected = self.phone_start(FAKE_PHONE_ROUTE_CONFLICT="1")
        assert rejected.returncode != 0
        assert "PHONE_ROUTE_TABLE_CONFLICT" in rejected.stdout
        assert not (self.state / "phone.manifest").exists()

        rejected = self.phone_start(URT_TEST_TUN_PRESENT="0")
        assert rejected.returncode != 0
        assert "VPN_TUN_NOT_READY" in rejected.stdout
        assert not (self.state / "phone.manifest").exists()

        rejected = self.phone_start("192.168.50.1")
        assert rejected.returncode != 0
        assert "VPN_ADDRESS_CONFLICT" in rejected.stdout
        assert not (self.state / "phone.manifest").exists()

        rejected = self.phone_start("192.168.137.3")
        assert rejected.returncode != 0
        assert "VPN_SUBNET_CONFLICT" in rejected.stdout
        assert not (self.state / "phone.manifest").exists()

        rejected = self.phone_start(FAKE_ALL_RPF="1")
        assert rejected.returncode != 0
        assert "PHONE_APPLY_FAILED" in rejected.stdout
        assert "global rp_filter is nonzero" in rejected.stdout
        assert not (self.state / "phone.manifest").exists()

    def test_phone_failure_rolls_back_only_phone_changes_with_diagnostics(self):
        self.start_base()
        failed = self.phone_start(FAKE_FAIL_TOKEN="iptables -w 5 -t filter -I INPUT")
        assert failed.returncode != 0
        assert "FAILED_COMMAND=" in failed.stdout
        assert "FAILED_EXIT_CODE=23" in failed.stdout
        assert "FAILED_STDERR=fake mutation failure" in failed.stdout
        assert "PHONE_APPLY_FAILED" in failed.stdout
        assert not (self.state / "phone.config").exists()
        assert not (self.state / "phone.manifest").exists()
        assert "STATE=ACTIVE" in self.run("status", self.state).stdout
        db = self.db.read_text(encoding="utf-8")
        assert "URT_PHONE_" not in db
        assert "phone-route-" not in db
        assert "route-default" in db

    def test_base_stop_and_watchdog_clean_phone_journal(self):
        self.start_base()
        assert self.phone_start().returncode == 0
        stopped = self.run("stop", self.state)
        assert stopped.returncode == 0, stopped.stdout + stopped.stderr
        assert "STATE=IDLE" in stopped.stdout
        assert not (self.state / "phone.config").exists()
        assert not (self.state / "phone.manifest").exists()
        assert "URT_PHONE_" not in self.db.read_text(encoding="utf-8")

        self.start_base()
        assert self.phone_start().returncode == 0
        (self.state / "heartbeat").write_text("900\n", encoding="utf-8")
        watched = self.run("watch", self.state, URT_WATCH_ONCE="1", URT_TEST_NOW="1000")
        assert watched.returncode == 0
        status = self.run("status", self.state)
        assert status.returncode == 0
        assert "STATE=IDLE" in status.stdout
        assert "PHONE_STATE=IDLE" in status.stdout
        assert not (self.state / "phone.manifest").exists()

    def test_phone_stop_recovers_when_tun_interface_disappears(self):
        self.start_base()
        assert self.phone_start().returncode == 0
        stopped = self.run("phone-stop", self.state, URT_TEST_TUN_PRESENT="0", FAKE_TUN_GONE="1")
        assert stopped.returncode == 0, stopped.stdout + stopped.stderr
        assert "PHONE_STATE=IDLE" in stopped.stdout
        db = self.db.read_text(encoding="utf-8")
        assert "phone-rule" not in db
        assert "sysctl-accept" not in db
        assert "sysctl-rpf" not in db

    def test_phone_sysctl_query_failure_retains_recovery_until_retry(self):
        self.start_base()
        assert self.phone_start().returncode == 0
        failed = self.run("phone-stop", self.state,
                          FAKE_ERROR_TOKEN="sysctl -n net.ipv4.conf.tun0.accept_local")
        assert failed.returncode != 0, failed.stdout + failed.stderr
        assert "RECOVERY_REQUIRED" in failed.stdout
        assert (self.state / "phone-recovery").exists()
        assert "net.ipv4.conf.tun0.accept_local" in (self.state / "phone.manifest").read_text(encoding="utf-8")
        retry = self.run("phone-stop", self.state)
        assert retry.returncode == 0, retry.stdout + retry.stderr
        assert not (self.state / "phone-recovery").exists()

    @pytest.mark.parametrize("empty", [False, True])
    def test_active_base_without_journal_keeps_recovery_evidence(self, empty):
        config = self.state / "config"
        original = b"STATE=ACTIVE\n"
        config.write_bytes(original)
        if empty:
            (self.state / "manifest").touch()
        status = self.run("status", self.state)
        assert status.returncode != 0 and "RECOVERY_REQUIRED" in status.stdout
        assert not (self.state / "recovery-required").exists()
        assert "RECOVERY_REQUIRED" in self.run(*self.base_args()).stdout
        stopped = self.run("stop", self.state)
        assert stopped.returncode != 0 and "ERROR_CODE=RECOVERY_REQUIRED" in stopped.stdout
        assert config.read_bytes() == original
        assert (self.state / "recovery-required").exists()
        assert "STATE=IDLE" not in stopped.stdout
        assert not self.log.exists() or not self.log.read_bytes()

    def test_active_phone_without_journal_keeps_recovery_evidence(self):
        config = self.state / "phone.config"
        config.write_bytes(b"STATE=ACTIVE\n")
        stopped = self.run("phone-stop", self.state)
        assert stopped.returncode != 0 and "ERROR_CODE=RECOVERY_REQUIRED" in stopped.stdout
        assert config.exists() and (self.state / "phone-recovery").exists()

    @pytest.mark.parametrize("phone", [False, True])
    def test_sysctl_rollback_restores_recorded_value(self, phone):
        prefix = "phone." if phone else ""
        (self.state / (prefix + "config")).write_bytes(b"STATE=ACTIVE\nBOOT_ID=11111111-1111-4111-8111-111111111111\n")
        manifest = self.state / (prefix + "manifest")
        key = "net.ipv4.conf.tun0.accept_local" if phone else "net.ipv4.ip_forward"
        if phone:
            self.db.write_bytes(b"sysctl-accept\n")
        manifest.write_bytes(("SYSCTL|" + key + "|0|1\n").encode())
        result = self.run("phone-stop" if phone else "stop", self.state,
                          URT_TEST_BOOT_ID="11111111-1111-4111-8111-111111111111", FAKE_FORWARD="1")
        assert result.returncode == 0, result.stdout + result.stderr
        assert "sysctl -w " + key + "=0" in self.log.read_text(encoding="utf-8")
        assert not manifest.exists()

    @pytest.mark.parametrize("phone", [False, True])
    @pytest.mark.parametrize("present", [False, True])
    def test_preparing_requires_the_original_journal(self, phone, present):
        prefix = "phone." if phone else ""
        config = self.state / (prefix + "config")
        manifest = self.state / (prefix + "manifest")
        marker = self.state / ("phone-recovery" if phone else "recovery-required")
        config.write_bytes(b"STATE=PREPARING\n")
        if present:
            manifest.touch()
        stopped = self.run("phone-stop" if phone else "stop", self.state)
        if present:
            assert stopped.returncode == 0 and "STATE=IDLE" in stopped.stdout
            assert not config.exists() and not manifest.exists() and not marker.exists()
        else:
            assert stopped.returncode != 0 and "ERROR_CODE=RECOVERY_REQUIRED" in stopped.stdout
            assert "STATE=IDLE" not in stopped.stdout and marker.is_file()
            assert config.read_bytes() == b"STATE=PREPARING\n"
        assert not self.log.exists() or not self.log.read_bytes()

    def test_kernel_lock_excludes_concurrent_engine_and_releases_on_process_exit(self):
        definitions = SCRIPT.read_text(encoding="utf-8").split("\nresolve_script\ncommand=", 1)[0]
        harness = self.tmp / "kernel-lock.sh"
        harness.write_bytes((definitions + r'''
STATE_DIR=$1
case "$2" in
    contender) if lock_state; then unlock_state; exit 12; fi; exit 0 ;;
    interrupted) lock_state || exit 13; exit 0 ;;
esac
lock_state || exit 10
sh "$0" "$STATE_DIR" contender 8>&- || exit 11
unlock_state
sh "$0" "$STATE_DIR" interrupted || exit 14
lock_state || exit 16
unlock_state
''').encode("utf-8"))
        result = subprocess.run([SHELL, unix_path(harness), self.state_arg, "driver"],
                                env=self.base_env, text=True, encoding="utf-8", errors="replace", capture_output=True, timeout=15)
        assert result.returncode == 0, (result.returncode, result.stdout, result.stderr)

    def test_stop_recovers_owned_manifest_without_config(self):
        self.start_base()
        (self.state / "config").unlink()
        assert "ERROR_CODE=RECOVERY_REQUIRED" in self.run("status", self.state).stdout
        failed = self.run("stop", self.state, FAKE_FAIL_TOKEN="iptables -w 5 -t filter -D")
        assert failed.returncode != 0 and "ERROR_CODE=RECOVERY_REQUIRED" in failed.stdout
        assert (self.state / "manifest").stat().st_size > 0
        stopped = self.run("stop", self.state)
        assert stopped.returncode == 0 and "STATE=IDLE" in stopped.stdout, stopped.stdout + stopped.stderr
        assert not (self.state / "manifest").exists()
        assert not (self.state / "recovery-required").exists()
        self.start_base()

    def test_stop_clears_marker_after_successful_empty_rollback(self):
        marker = self.state / "recovery-required"
        marker.write_text("incomplete cleanup\n", encoding="utf-8")
        stopped = self.run("stop", self.state)
        assert stopped.returncode == 0 and "STATE=IDLE" in stopped.stdout
        assert not marker.exists()

    def test_retry_write_failure_keeps_complete_original_manifest(self):
        manifest = self.state / "manifest"
        original = b"UNKNOWN|older\nUNKNOWN|newer\n"
        manifest.write_bytes(original)
        definitions = SCRIPT.read_text(encoding="utf-8").split("\nresolve_script\ncommand=", 1)[0]
        harness = self.tmp / "rollback-write-failure.sh"
        harness.write_bytes((definitions + r'''
STATE_DIR=$1
printf() {
    if [ "$#" = 2 ] && [ "$2" = 'UNKNOWN|older' ]; then return 1; fi
    command printf "$@"
}
rollback_manifest
''').encode("utf-8"))
        result = subprocess.run([SHELL, unix_path(harness), self.state_arg],
                                env=self.base_env, text=True, encoding="utf-8", errors="replace", capture_output=True, timeout=10)
        assert result.returncode == 1, result.stderr
        assert manifest.read_bytes() == original

    def test_watchdog_honors_absolute_deadline_before_max_runtime(self):
        started = self.run(*self.base_args(), "3600", "4500")
        assert started.returncode == 0, started.stdout + started.stderr
        (self.state / "heartbeat").write_text("4499\n", encoding="utf-8")
        before = self.run("watch", self.state, URT_TEST_NOW="4499")
        assert before.returncode == 0
        assert "STATE=ACTIVE" in self.run("status", self.state).stdout
        expired = self.run("watch", self.state, URT_TEST_NOW="4500")
        assert expired.returncode == 0, expired.stdout + expired.stderr
        assert "STATE=IDLE" in self.run("status", self.state).stdout

    def test_status_reports_phone_tun_loss_as_recovery_error(self):
        self.start_base()
        assert self.phone_start().returncode == 0
        status = self.run("status", self.state, URT_TEST_TUN_PRESENT="0")
        assert status.returncode != 0
        assert "PHONE_TUN_MISSING" in status.stdout
        assert "PHONE_STATE=RECOVERY_REQUIRED" in status.stdout

    def test_base_stop_removes_rules_when_usb_interface_disappears(self):
        self.start_base()
        stopped = self.run("stop", self.state, URT_TEST_MISSING_IFACES="rndis0")
        assert stopped.returncode == 0, stopped.stdout + stopped.stderr
        assert "STATE=IDLE" in stopped.stdout
        calls = self.log.read_text(encoding="utf-8")
        assert "rule del pref 13000 from 192.168.50.0/24 lookup 17860" in calls or "rule del pref 13010 to 192.168.50.0/24 lookup 17860" in calls

    def test_watchdog_expires_stale_lease_and_cleans_state(self):
        args = ("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1")
        assert self.run(*args).returncode == 0
        (self.state / "heartbeat").write_text("900\n", encoding="utf-8")
        result = self.run("watch", self.state, URT_WATCH_ONCE="1", URT_TEST_NOW="1000")
        assert result.returncode == 0
        status = self.run("status", self.state)
        assert status.returncode == 0
        assert "STATE=IDLE" in status.stdout

    def test_stop_failure_keeps_recovery_state_until_retry_succeeds(self):
        args = ("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1")
        assert self.run(*args).returncode == 0
        failed = self.run("stop", self.state, FAKE_FAIL_TOKEN="iptables -w 5 -t filter -D")
        assert failed.returncode != 0
        assert "ERROR_CODE=RECOVERY_REQUIRED" in failed.stdout
        status = self.run("status", self.state)
        assert status.returncode != 0
        assert "ERROR_CODE=RECOVERY_REQUIRED" in status.stdout
        retried = self.run("stop", self.state)
        assert retried.returncode == 0
        assert "STATE=IDLE" in retried.stdout

    def test_pid_reuse_record_is_not_killed(self):
        args = ("start", self.state, "rndis0", "wlan2", "192.168.137.2", "192.168.137.1", "192.168.137.1")
        assert self.run(*args).returncode == 0
        (self.state / "watchdog.pid").write_text("1|0\n", encoding="utf-8")
        stopped = self.run("stop", self.state)
        assert stopped.returncode == 0
        assert "STATE=IDLE" in stopped.stdout


def test_script_is_posix_shell():
    result = subprocess.run([SHELL, "-n", str(SCRIPT)], text=True, encoding="utf-8", errors="replace", capture_output=True, timeout=60)
    assert result.returncode == 0, result.stderr
