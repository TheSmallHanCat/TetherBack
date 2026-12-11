import os
import shutil
import subprocess
import time
from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "app/src/main/assets/urt-upstream.sh"
SHELL = os.environ.get("URT_TEST_SHELL") or shutil.which("sh") or "/bin/sh"


def unix(path: Path) -> str:
    cygpath = shutil.which("cygpath")
    if cygpath:
        return subprocess.check_output([cygpath, "-u", str(path)], text=True, encoding="utf-8", errors="replace").strip()
    return path.as_posix()


IP = r'''#!/bin/sh
log="${UP_LOG:?}"
printf 'ip %s\n' "$*" >>"$log"
addr="${IP_ADDR_STATE:?}"
routes="${IP_ROUTE_STATE:?}"
rules="${IP_RULE_STATE:?}"
has_if() { awk -F= -v k="$1" '$1 == k {found=1} END {exit !found}' "$IFINDEX_FILE"; }
ifhex() { printf '%s\n' "$1" | awk -F. '{printf "%02x%02x%02x%02x",$1,$2,$3,$4}'; }
case " $* " in
  *" -o link show dev "*)
    iface=$(printf '%s\n' "$*" | sed 's/.*show dev //'); has_if "$iface" || exit 1
    echo "$(awk -F= -v k="$iface" '$1==k{print $2}' "$IFINDEX_FILE"): $iface: <UP>"; exit 0 ;;
  *" -o link show "*)
    while IFS='=' read -r iface index; do echo "$index: $iface: <UP>"; done <"$IFINDEX_FILE"; exit 0 ;;
  *" -4 -o addr show "*)
    echo '5: rndis0 inet 192.168.137.2/24'; cat "$addr" 2>/dev/null; exit 0 ;;
  *" -4 neigh show "*) echo '192.168.137.1 lladdr 02:00:00:00:00:01 REACHABLE'; exit 0 ;;
  *" -4 addr show dev "*)
    iface=$(printf '%s\n' "$*" | sed 's/.*show dev //'); [ "$iface" = rndis0 ] && { echo '5: rndis0 inet 192.168.137.2/24'; cat "$addr" 2>/dev/null; }; exit 0 ;;
  *" -4 route show table all "*) cat "$routes" 2>/dev/null; exit 0 ;;
  *" -4 route show table "*) table=$(printf '%s\n' "$*" | sed 's/.*table //'); grep "^$table " "$routes" 2>/dev/null | cut -d' ' -f2-; exit 0 ;;
  *" -4 rule show pref "*)
    [ "$5" != "${RULE_QUERY_FAIL_PREF:-}" ] || exit 4
    awk -F '[|]' -v p="$5" '$2 == p {
        n=split($3, a, " "); src="all"; rest=""
        for (i=6; i<=n; i++) {
            if (a[i]=="from") { src=a[++i]; sub(/\/32$/, "", src) }
            else rest=rest " " a[i]
        }
        printf "%s:\tfrom %s%s\n", p, src, rest
    }' "$rules"; exit $? ;;
  *" link add name urtup0 "*)
    printf 'urtup0=101\nurtpeer0=102\n' >>"$IFINDEX_FILE"
    printf 'urtup0=102\nurtpeer0=101\n' >>"$IFLINK_FILE"; exit 0 ;;
  *" link set "*) [ "${FAIL_ALIAS:-0}" = 1 ] && case "$*" in *" alias "*) exit 23 ;; esac; exit 0 ;;
  *" link del urtup0 "*)
    sed -i '/^urtup0=/d;/^urtpeer0=/d' "$IFINDEX_FILE" "$IFLINK_FILE"; exit 0 ;;
  *" address add "*)
    printf '%s\n' "$*" | sed 's/.*address add //' >>"$addr"; exit 0 ;;
  *" address del "*)
    target=$(printf '%s\n' "$*" | sed 's/.*address del //'); dev=$(printf '%s\n' "$target" | sed 's/.* dev //'); ip=$(printf '%s\n' "$target" | sed "s/ dev.*//"); awk -v d="$dev" -v i="$ip" 'index($0,d)==0 || index($0,i)==0' "$addr" >"$addr.tmp"; mv "$addr.tmp" "$addr"; exit 0 ;;
  *" route add "*)
    table=$(printf '%s\n' "$*" | sed -n 's/.*route add table \([^ ]*\).*/\1/p'); rest=$(printf '%s\n' "$*" | sed 's/.*route add table [^ ]* //'); printf '%s %s\n' "$table" "$rest" >>"$routes"; exit 0 ;;
  *" route del "*)
    table=$(printf '%s\n' "$*" | sed -n 's/.*route del \([^ ]*\).*table \([^ ]*\).*/\2/p'); [ -n "$table" ] && grep -v "^$table " "$routes" >"$routes.tmp" || true; [ -n "$table" ] && mv "$routes.tmp" "$routes"; exit 0 ;;
  *" rule add pref "*) pref=$(printf '%s\n' "$*" | sed -n 's/.*rule add pref \([^ ]*\).*/\1/p'); printf '|%s|%s\n' "$pref" "$*" >>"$rules"; exit 0 ;;
  *" rule del pref "*)
    pref=$5; shift 5
    [ "$pref" != "${RULE_DELETE_FAIL_PREF:-}" ] || exit 2
    owned="|$pref|-4 rule add pref $pref $*"
    if ! grep -Fqx -- "$owned" "$rules"; then
        echo 'RTNETLINK answers: No such file or directory' >&2
        exit 2
    fi
    grep -Fvx -- "$owned" "$rules" >"$rules.tmp" || true
    mv "$rules.tmp" "$rules"; exit 0 ;;
esac
exit 0
'''


IPTABLES = r'''#!/bin/sh
printf 'iptables %s\n' "$*" >>"${UP_LOG:?}"
chains="${IPTABLES_CHAIN_STATE:?}"; rules="${IPTABLES_RULE_STATE:?}"
[ "${CHAIN_QUERY_EXIT:-0}" = 4 ] && case " $* " in *" -S "*) printf 'iptables query failed\n' >&2; exit 4;; esac
table=filter; op=; chain=; rest=
prev=
for arg in "$@"; do
  if [ "$prev" = table ]; then table=$arg; prev=; continue; fi
  case "$arg" in -w) prev=wait;; -t) prev=table;; -S|-N|-A|-I|-C|-D|-X) op=$arg; prev=chain;; *) [ "$prev" = wait ] && { prev=; continue; }; [ "$prev" = chain ] && { chain=$arg; prev=rest; continue; }; [ "$op" != -S ] && rest="$rest $arg";; esac
done
rest=$(printf '%s\n' "$rest" | sed 's/^ //')
built_in() { case "$1" in INPUT|OUTPUT|FORWARD|POSTROUTING|PREROUTING) return 0;; *) return 1;; esac; }
known_chain() { built_in "$2" || grep -Fqx "$1|$2" "$chains" 2>/dev/null; }
case "$op" in
  -S) known_chain "$table" "$chain" || { printf 'iptables: No chain/target/match by that name.\n' >&2; exit 1; }; echo "-N $chain"; grep -F "^$table|$chain|" "$rules" 2>/dev/null | cut -d'|' -f3-; exit 0;;
  -N) known_chain "$table" "$chain" && exit 1; printf '%s|%s\n' "$table" "$chain" >>"$chains"; exit 0;;
  -A|-I) [ "$op" = -I ] && rest=$(printf '%s\n' "$rest" | sed 's/^[0-9][0-9]* //'); printf '%s|%s|%s\n' "$table" "$chain" "$rest" >>"$rules"; exit 0;;
  -C) grep -Fqx "$table|$chain|$rest" "$rules" 2>/dev/null && exit 0; exit 1;;
  -D) grep -Fvx "$table|$chain|$rest" "$rules" >"$rules.tmp" || true; mv "$rules.tmp" "$rules"; exit 0;;
  -X) grep -Fvx "$table|$chain" "$chains" >"$chains.tmp" || true; mv "$chains.tmp" "$chains"; grep -Fv "^$table|$chain|" "$rules" >"$rules.tmp" || true; mv "$rules.tmp" "$rules"; exit 0;;
esac
exit 0
'''


TC = r'''#!/bin/sh
printf 'tc %s\n' "$*" >>"${UP_LOG:?}"
state="${TC_STATE:?}"
show() {
  [ -s "$state" ] || return 0
  if [ "${FOREIGN_TC:-0}" = 1 ]; then
    echo 'filter protocol ip pref 17862 u32 chain 0 fh 900::861 order 1 key ht 900 bkt 0'
    echo ' match deadbeef/ffffffff at 16'
    echo ' action order 1: mirred (Ingress Redirect to device other0) stolen'
  fi
  handle=$(cut -d'|' -f1 "$state"); dst=$(cut -d'|' -f2 "$state"); target=$(cut -d'|' -f3 "$state");
  [ "${TC_TAMPER:-}" = selector ] && dst=deadbeef
  [ "${TC_TAMPER:-}" = action ] && target=other0
  echo "filter protocol ip pref 17862 u32 chain 0 fh $handle order 1 key ht 800 bkt 0"
  echo " match $dst/ffffffff at 16"
  echo " action order 1: mirred (Ingress Redirect to device $target) stolen"
}
case " $* " in
  *" qdisc show dev rndis0 "*) echo 'qdisc clsact 8001: dev rndis0'; exit 0 ;;
  *"filter show dev rndis0 ingress pref 17862"*) show; exit 0 ;;
  *"filter add dev rndis0"*) dst=$(printf '%s\n' "$*" | sed -n 's/.*match ip dst \([^ ]*\).*/\1/p' | cut -d/ -f1); hex=$(printf '%s\n' "$dst" | awk -F. '{printf "%02x%02x%02x%02x",$1,$2,$3,$4}'); printf '800::862|%s|urtup0\n' "$hex" >"$state"; exit 0 ;;
  *"filter del dev rndis0"*) rm -f "$state"; : >"$state"; exit 0 ;;
esac
exit 0
'''


SYSCTL = r'''#!/bin/sh
printf 'sysctl %s\n' "$*" >>"${UP_LOG:?}"
case " $* " in *" -n "*) echo 0 ;; *) exit 0 ;; esac
'''


APP_PROCESS = r'''#!/bin/sh
state="${9:?}"
printf 'UPSTREAM_STATE=ACTIVE\nUPSTREAM_NET_ID=578\nUPSTREAM_HANDLE=2480055498752\nUPSTREAM_IF=%s\nUPSTREAM_IP=%s\nUPSTREAM_GATEWAY=%s\nUPSTREAM_DNS=%s\nUPSTREAM_DEADLINE_UPTIME=%s\n' "$4" "$5" "$6" "$7" "$8" >"$state/agent.info"
trap 'exit 0' TERM INT
while :; do sleep 1; done
'''


@pytest.fixture
def env(tmp_path):
    base = tmp_path / "runtime"
    base.mkdir()
    (base / "config").write_text(
        "STATE=ACTIVE\nSTARTED_AT=11\nDEADLINE_UPTIME=1000\nCLOCK=uptime\n"
        "USB_IF=rndis0\nPHONE_IP=192.168.137.2\nPC_GATEWAY=192.168.137.1\nDNS_IP=192.168.137.1\n",
        encoding="utf-8",
    )
    (base / "heartbeat").write_text("100\n", encoding="utf-8")
    log = tmp_path / "calls.log"
    ifindex = tmp_path / "ifindex"
    iflink = tmp_path / "iflink"
    ip_addr = tmp_path / "ip.addr"
    ip_routes = tmp_path / "ip.routes"
    ip_rules = tmp_path / "ip.rules"
    iptables_chains = tmp_path / "iptables.chains"
    iptables_rules = tmp_path / "iptables.rules"
    tc_state = tmp_path / "tc.state"
    for state_file in (ip_addr, ip_routes, ip_rules, iptables_chains, iptables_rules, tc_state):
        state_file.write_text("", encoding="utf-8")
    ifindex.write_text("rndis0=5\n", encoding="utf-8")
    iflink.write_text("rndis0=5\n", encoding="utf-8")
    commands = {}
    for name, content in {"ip": IP, "iptables": IPTABLES, "tc": TC, "sysctl": SYSCTL, "app_process": APP_PROCESS}.items():
        path = tmp_path / name
        path.write_text(content, encoding="utf-8")
        path.chmod(0o755)
        commands[name] = unix(path)
    jar = tmp_path / ("urt-upstream-agent-" + "a" * 16 + ".jar")
    jar.write_bytes(b"immutable")
    jar.chmod(0o444)
    env = os.environ.copy()
    env.update(
        URT_TEST_MODE="1", URT_TEST_NOW="100", URT_TEST_HELPER_ALIVE="1", URT_TEST_TC_OWNED="1", URT_TEST_NO_WATCH="1", UP_LOG=unix(log),
        IFINDEX_FILE=unix(ifindex), IFLINK_FILE=unix(iflink),
        URT_TEST_IFINDEX_FILE=unix(ifindex), URT_TEST_IFLINK_FILE=unix(iflink),
        IP_ADDR_STATE=unix(ip_addr), IP_ROUTE_STATE=unix(ip_routes), IP_RULE_STATE=unix(ip_rules),
        IPTABLES_CHAIN_STATE=unix(iptables_chains), IPTABLES_RULE_STATE=unix(iptables_rules),
        TC_STATE=unix(tc_state),
        URT_UPSTREAM_IP_CMD=commands["ip"], URT_UPSTREAM_IPTABLES_CMD=commands["iptables"],
        URT_UPSTREAM_TC_CMD=commands["tc"], URT_UPSTREAM_SYSCTL_CMD=commands["sysctl"],
        URT_UPSTREAM_APP_PROCESS=commands["app_process"], URT_UPSTREAM_SH_CMD=SHELL,
    )

    def run(mode, *args, **changes):
        updated = dict(env, **changes)
        result = subprocess.run(
            [SHELL, unix(SCRIPT), mode, unix(base), *[unix(Path(arg)) if isinstance(arg, Path) else str(arg) for arg in args]],
            env=updated, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60,
        )
        return result

    return base, jar, log, run


def test_alias_failure_can_roll_back_to_idle_but_reports_start_error(env):
    base, jar, _, run = env
    result = run("start", jar, FAIL_ALIAS="1")
    assert result.returncode != 0
    assert "ERROR_CODE=UPSTREAM_START_FAILED" in result.stdout
    status = run("status")
    assert status.returncode == 0
    assert "UPSTREAM_STATE=IDLE" in status.stdout
    assert (base / "upstream" / "journal").exists()


def test_foreign_tc_node_is_preserved_and_stop_is_idempotent(env):
    base, jar, log, run = env
    started = run("start", jar)
    assert started.returncode == 0, started.stdout + started.stderr
    stopped = run("stop", FOREIGN_TC="1")
    assert stopped.returncode == 0, stopped.stdout + stopped.stderr
    assert "UPSTREAM_STATE=IDLE" in stopped.stdout
    calls = log.read_text(encoding="utf-8")
    assert "filter del dev rndis0 ingress protocol ip pref 17862 handle 800::862 u32" in calls
    assert "900::861" not in calls.split("filter del", 1)[-1]
    repeated = run("stop")
    assert repeated.returncode == 0
    assert repeated.stdout.strip() == "UPSTREAM_STATE=IDLE"


def test_old_active_session_is_protected(env):
    base, jar, _, run = env
    state = base / "upstream"
    state.mkdir()
    (state / "owner").write_text("urt-upstream\n", encoding="utf-8")
    (state / "state").write_text(
        "UPSTREAM_STATE=ACTIVE\nBASE_STARTED_AT=10\nBASE_DEADLINE=900\n", encoding="utf-8"
    )
    result = run("start", jar)
    assert result.returncode != 0
    assert "ERROR_CODE=OLD_SESSION_ACTIVE" in result.stdout
    assert "UPSTREAM_STATE=ACTIVE" in (state / "state").read_text(encoding="utf-8")


def test_start_status_health_and_tc_state_are_real(env):
    base, jar, log, run = env
    started = run("start", jar)
    assert started.returncode == 0, started.stdout + started.stderr
    assert "UPSTREAM_STATE=ACTIVE" in started.stdout
    assert "UPSTREAM_HANDLE=2480055498752" in started.stdout
    assert "UPSTREAM_IF=urtup0" in started.stdout
    assert "UPSTREAM_DEADLINE_UPTIME=1000" in started.stdout
    health = run("health")
    assert health.returncode == 0, health.stdout + health.stderr
    assert "UPSTREAM_STATE=ACTIVE" in health.stdout
    assert "UPSTREAM_HANDLE=2480055498752" in health.stdout
    assert "filter add dev rndis0 ingress protocol ip pref 17862 handle ::862" in log.read_text(encoding="utf-8")
    run("stop")
    assert (base / "upstream" / "tc.hash").read_text(encoding="utf-8").strip() == "800:"
    assert (base.parent / "tc.state").read_text(encoding="utf-8") == ""


def test_modified_selector_or_action_refuses_stop_and_preserves_veth(env):
    base, jar, _, run = env
    assert run("start", jar).returncode == 0
    stopped = run("stop", TC_TAMPER="selector")
    assert stopped.returncode != 0
    assert "UPSTREAM_STATE=RECOVERY_REQUIRED" in (base / "upstream" / "state").read_text(encoding="utf-8")
    assert (base.parent / "ifindex").read_text(encoding="utf-8").find("urtup0=101") >= 0


def test_chain_probe_query_failure_keeps_recovery_state(env):
    base, jar, _, run = env
    assert run("start", jar).returncode == 0
    stopped = run("stop", CHAIN_QUERY_EXIT="4")
    assert stopped.returncode != 0
    assert "UPSTREAM_STATE=RECOVERY_REQUIRED" in (base / "upstream" / "state").read_text(encoding="utf-8")
    assert (base / "upstream" / "error").exists()
    assert "urtup0=101" in (base.parent / "ifindex").read_text(encoding="utf-8")


def test_status_shared_lock_and_health_exclusive_lock_contract(env, tmp_path):
    base, _, _, run = env
    lock = base / "upstream.lock"

    def hold(mode):
        ready = tmp_path / (mode + ".ready")
        lock_mode = "-s" if mode == "s" else "-x"
        command = (
            "exec flock " + lock_mode + " -n \"" + unix(lock) + "\" -c '"
            "printf held >\"" + unix(ready) + "\"; sleep 5'"
        )
        process = subprocess.Popen([SHELL, "-c", command], text=True, encoding="utf-8", errors="replace")
        for _ in range(30):
            if ready.exists():
                return process
            time.sleep(0.05)
        process.kill()
        raise AssertionError("flock holder did not acquire the lock")

    shared = hold("s")
    try:
        status = run("status")
        assert status.returncode == 0, status.stdout + status.stderr
        assert status.stdout.strip() == "UPSTREAM_STATE=IDLE"
    finally:
        # The holder exits after its 5-second sleep; killing it early would leave
        # the sleeping child holding the shared lock.
        shared.wait(timeout=15)

    exclusive = hold("x")
    try:
        status = run("status")
        assert status.returncode != 0
        assert "ERROR_CODE=ROOT_BUSY" in status.stdout
        health = run("health")
        assert health.returncode != 0
        assert "ERROR_CODE=HEALTH_QUERY_FAILED" in health.stdout
    finally:
        exclusive.terminate()
        exclusive.wait(timeout=5)


@pytest.mark.parametrize(
    ("routes", "addresses", "expected"),
    [
        ("172.29.253.0/24 dev wlan0\n", "", "172.29.254.2"),
        ("default dev wlan0\n172.29.252.0/22 dev wlan0\n", "", "172.30.253.2"),
        ("unreachable 172.29.253.2/31 table 200\nlocal 172.29.254.3 dev lo\n", "", "172.30.253.2"),
        ("172.29.253.4/30 dev wlan0\ndefault via 172.29.253.1\n0.0.0.0/0 dev wlan0\n", "", "172.29.253.2"),
        ("", "9: wlan0 inet 172.29.252.77/23 scope global wlan0\n", "172.29.254.2"),
        ("", "9: tun0 inet 198.51.100.1 peer 172.29.252.77/23 scope global tun0\n", "172.29.254.2"),
        ("blackhole 172.16.0.0/12\n", "", None),
    ],
)
def test_veth_subnet_selection(routes, addresses, expected):
    source = SCRIPT.read_text(encoding="utf-8")
    start = source.index("select_veth_net() {")
    selector = source[start:source.index("\npreflight() {", start)]
    harness = r'''ip() {
    case "$*" in
        "-4 -o addr show") printf '%s\n' "$TEST_ADDR" ;;
        "-4 route show table all") printf '%s\n' "$TEST_ROUTES" ;;
        *) return 1 ;;
    esac
}
''' + selector + '\nselect_veth_net || exit 23\nprintf "%s\\n" "$ADDRESS" "$VETH_GATEWAY"\n'
    result = subprocess.run([SHELL, "-c", harness], capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=10,
                            env={**os.environ, "TEST_ADDR": addresses, "TEST_ROUTES": routes})
    if expected is None:
        assert result.returncode == 23, result.stderr
    else:
        assert result.returncode == 0, result.stderr
        assert result.stdout.splitlines() == [expected, expected.rsplit(".", 1)[0] + ".1"]


@pytest.mark.parametrize("pref", ["12995", "13025"])
def test_rule_query_failure_can_retry_stop(env, pref):
    base, jar, _, run = env
    started = run("start", jar)
    assert started.returncode == 0, started.stdout + started.stderr
    rules = base.parent / "ip.rules"
    original = rules.read_text(encoding="utf-8")
    assert f"|{pref}|" in original
    foreign = f"|{pref}|-4 rule add pref {pref} from 198.51.100.1 lookup 500\n"
    rules.write_text(original + foreign, encoding="utf-8")

    stopped = run("stop", RULE_QUERY_FAIL_PREF=pref)
    assert stopped.returncode != 0
    assert "UPSTREAM_STATE=RECOVERY_REQUIRED" in stopped.stdout.splitlines()
    assert "ERROR_CODE=RECOVERY_REQUIRED" in stopped.stdout.splitlines()
    state = base / "upstream" / "state"
    assert "UPSTREAM_STATE=RECOVERY_REQUIRED" in state.read_text(encoding="utf-8")
    assert "urtup0=101" in (base.parent / "ifindex").read_text(encoding="utf-8")
    assert rules.read_text(encoding="utf-8") == original + foreign

    partial = run("stop", RULE_DELETE_FAIL_PREF="13025")
    assert partial.returncode != 0
    assert "UPSTREAM_STATE=RECOVERY_REQUIRED" in state.read_text(encoding="utf-8")
    assert rules.read_text(encoding="utf-8") == next(
        rule for rule in original.splitlines(keepends=True) if rule.startswith("|13025|")
    ) + foreign

    retried = run("stop")
    assert retried.returncode == 0, retried.stdout + retried.stderr
    assert "UPSTREAM_STATE=IDLE" in retried.stdout.splitlines()
    assert rules.read_text(encoding="utf-8") == foreign
    assert run("stop").returncode == 0


@pytest.mark.parametrize(("views", "uid", "expected"), [
    (["lookup 120 uidrange 0-0 from 192.0.2.6/32 iif lo"], "0-0", "delete"),
    (["from 192.0.2.6 iif lo uidrange 0-0 lookup 120 fwmark 0x8/0xff"], "0-0", "skip"),
    (["from 192.0.2.6 iif lo fwmark 0x8 uidrange 0-0 lookup 120",
      "from 192.0.2.6 iif lo uidrange 0-0 lookup 120"], "0-0", "uncertain"),
    (["from 192.0.2.6 iif lo table 120 proto boot"], "", "delete"),
    (["from 192.0.2.6 iif lo table 120 uidrange 0-0"], "", "skip"),
    (["from 192.0.2.6 iif lo table 120", "from 192.0.2.6 iif lo lookup 120 uidrange 0-0"], "", "uncertain"),
    (["unrecognised format"], "", "uncertain"),
])
def test_owned_rule_state(views, uid, expected):
    source = SCRIPT.read_text(encoding="utf-8")
    start = source.index("owned_rule_state() {")
    helper = source[start:source.index("\n}", start) + 2]
    listing = "\n".join("12995: " + view for view in views)
    result = subprocess.run([SHELL, "-c", helper + '\nowned_rule_state "$@"', "test",
                             listing, "12995", "192.0.2.6/32", "lo", uid, "120"],
                            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=10)
    assert result.returncode == 0, result.stderr
    assert result.stdout.strip() == expected
