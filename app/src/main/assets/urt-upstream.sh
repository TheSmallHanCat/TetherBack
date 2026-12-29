#!/system/bin/sh
# urt-upstream.sh: product-owned USB Ethernet upstream registration.
#
# This file deliberately owns only the objects described in BASE/upstream.  It
# never changes rndis0's netd ownership and never extends the base lease.

umask 077

MODE=${1:-}
BASE=${2:-}
HELPER=${3:-}
STATE=$BASE/upstream
LOCK=$BASE/upstream.lock
IP_CMD=${URT_UPSTREAM_IP_CMD:-ip}
IPTABLES_CMD=${URT_UPSTREAM_IPTABLES_CMD:-iptables}
TC_CMD=${URT_UPSTREAM_TC_CMD:-tc}
SYSCTL_CMD=${URT_UPSTREAM_SYSCTL_CMD:-sysctl}
SH_CMD=${URT_UPSTREAM_SH_CMD:-/system/bin/sh}
APP_PROCESS=${URT_UPSTREAM_APP_PROCESS:-app_process}
TIMEOUT_CMD=${URT_UPSTREAM_TIMEOUT_CMD:-timeout}
COMMAND_TIMEOUT=4
[ "$MODE" = health ] && COMMAND_TIMEOUT=1

TABLE_USB=17862
TABLE_VETH=17863
RULE_ROOT=12995
RULE_RETURN=13025
TC_PREF=17862
TC_NODE=862
UNREACH_USB=42762
UNREACH_VETH=42763
ETH=urtup0
PEER=urtpeer0
LABEL=urt-upstream
RAW=URT_UP_RAW
FWD=URT_UP_FWD
INPUT=URT_UP_INPUT
NAT=URT_UP_NAT

test_mode() { [ "${URT_TEST_MODE:-0}" = 1 ]; }
boot_id() {
    if test_mode; then printf '%s\n' "${URT_TEST_BOOT_ID:-00000000-0000-0000-0000-000000000001}"
    else cat /proc/sys/kernel/random/boot_id 2>/dev/null; fi
}
die() { printf 'ERROR_CODE=%s\nMESSAGE=%s\n' "$1" "$2"; exit 1; }
clean() { printf '%s' "$1" | tr '\r\n' '  '; }
emit() { printf '%s=%s\n' "$1" "$(clean "$2")"; }
bounded() { "$TIMEOUT_CMD" "$COMMAND_TIMEOUT" "$@"; }
ip() { bounded "$IP_CMD" "$@"; }
ipt() { bounded "$IPTABLES_CMD" -w 1 "$@"; }
tc() { bounded "$TC_CMD" "$@"; }
sysctl() { bounded "$SYSCTL_CMD" "$@"; }
now_uptime() {
    if test_mode && [ -n "${URT_TEST_NOW:-}" ]; then printf '%s\n' "$URT_TEST_NOW"; else
        awk '{printf "%d\n", $1}' /proc/uptime 2>/dev/null
    fi
}
pid_start() { awk '{sub(/^.*\) /, ""); print $20}' "/proc/$1/stat" 2>/dev/null; }
ifindex() {
    if test_mode && [ -n "${URT_TEST_IFINDEX_FILE:-}" ]; then awk -F= -v k="$1" '$1==k {print $2; exit}' "$URT_TEST_IFINDEX_FILE"; else cat "/sys/class/net/$1/ifindex" 2>/dev/null; fi
}
iflink() {
    if test_mode && [ -n "${URT_TEST_IFLINK_FILE:-}" ]; then awk -F= -v k="$1" '$1==k {print $2; exit}' "$URT_TEST_IFLINK_FILE"; else cat "/sys/class/net/$1/iflink" 2>/dev/null; fi
}
is_symlink() { [ -L "$1" ]; }
base_file() { printf '%s/%s\n' "$BASE" "$1"; }
state_file() { printf '%s/%s\n' "$STATE" "$1"; }
cfg_get() { [ -f "$(base_file config)" ] || return 1; awk -F= -v k="$1" '$1==k {print substr($0,index($0,"=")+1); exit}' "$(base_file config)"; }
up_get() { [ -f "$(state_file state)" ] || return 1; awk -F= -v k="$1" '$1==k {print substr($0,index($0,"=")+1); exit}' "$(state_file state)"; }

validate_base() {
    case "$BASE" in
        /data/user/0/io.github.thesmallhancat.tetherback/files/runtime|/data/data/io.github.thesmallhancat.tetherback/files/runtime) ;;
        /tmp/*|/private/tmp/*|/e/*|/[a-zA-Z]/*) test_mode || die UNSAFE_STATE_DIR "BASE_RUNTIME must be the APK runtime directory" ;;
        *) die UNSAFE_STATE_DIR "BASE_RUNTIME must be the APK runtime directory" ;;
    esac
    case "$BASE" in /*|*[!/]*) ;; esac
    [ ! -L "$BASE" ] || die UNSAFE_STATE_DIR "BASE_RUNTIME must not be a symlink"
    [ -d "$BASE" ] || die STATE_DIR_UNWRITABLE "BASE_RUNTIME is missing"
    if ! test_mode; then [ "$(stat -c %u "$BASE" 2>/dev/null)" = 0 ] || die UNSAFE_STATE_DIR "BASE_RUNTIME is not root-owned"; fi
    [ "$(id -u)" = 0 ] || test_mode || die ROOT_REQUIRED "root is required"
}

validate_state_path() {
    if [ -e "$STATE" ] && [ ! -d "$STATE" ]; then die UNSAFE_STATE_DIR "upstream state is not a directory"; fi
    [ ! -L "$STATE" ] || die UNSAFE_STATE_DIR "upstream state must not be a symlink"
    [ ! -e "$LOCK" ] || [ ! -L "$LOCK" ] || die UNSAFE_STATE_DIR "upstream lock must not be a symlink"
    if [ -d "$STATE" ]; then
        [ "$(stat -c %u "$STATE" 2>/dev/null)" = 0 ] || test_mode || die UNSAFE_STATE_DIR "upstream state is not root-owned"
        for f in owner state journal error recovery base.started base.deadline usb.index eth.index peer.index helper.pid helper.log agent.info watch.pid watch.log tc.hash tc.dst.hex starter.pid; do
            [ ! -L "$(state_file "$f")" ] || die UNSAFE_STATE_DIR "upstream state file is a symlink"
        done
    fi
}

valid_ipv4() { printf '%s\n' "$1" | awk -F. 'NF==4 {for(i=1;i<=4;i++) if($i !~ /^[0-9]+$/ || $i>255) exit 1; exit 0} {exit 1}'; }
host_ipv4() { valid_ipv4 "$1" && [ "$(printf '%s\n' "$1" | awk -F. '{print $4+0}')" -gt 0 ] && [ "$(printf '%s\n' "$1" | awk -F. '{print $4+0}')" -lt 255 ]; }
same24() { [ "$(printf '%s\n' "$1" | cut -d. -f1-3)" = "$(printf '%s\n' "$2" | cut -d. -f1-3)" ]; }
base_config() {
    BASE_STATE=$(cfg_get STATE); BASE_STARTED=$(cfg_get STARTED_AT); BASE_DEADLINE=$(cfg_get DEADLINE_UPTIME)
    USB=$(cfg_get USB_IF); PHONE=$(cfg_get PHONE_IP); GATEWAY=$(cfg_get PC_GATEWAY); DNS=$(cfg_get DNS_IP)
    [ "$BASE_STATE" = ACTIVE ] || die BASE_NOT_ACTIVE "base session is not ACTIVE"
    case "$BASE_STARTED:$BASE_DEADLINE" in *[!0-9:]*|:*) die BASE_CONFIG_INVALID "base session lease is invalid" ;; esac
    [ "$(cfg_get CLOCK)" = uptime ] || die BASE_CONFIG_INVALID "base session clock is not uptime"
    NOW=$(now_uptime)
    [ "$NOW" -lt "$BASE_DEADLINE" ] || die BASE_LEASE_EXPIRED "base session lease has expired"
    REMAIN=$((BASE_DEADLINE - NOW))
    [ "$REMAIN" -le 28800 ] || die BASE_LEASE_TOO_LONG "base session lease exceeds upstream limit"
    [ "$REMAIN" -gt 0 ] || die BASE_LEASE_EXPIRED "base session lease has expired"
    host_ipv4 "$PHONE" && host_ipv4 "$GATEWAY" && same24 "$PHONE" "$GATEWAY" || die BASE_CONFIG_INVALID "USB phone and gateway addresses are invalid"
    valid_ipv4 "$DNS" || die BASE_CONFIG_INVALID "DNS address is invalid"
    [ -f "$(base_file heartbeat)" ] || die BASE_HEARTBEAT_MISSING "base heartbeat is missing"
    heartbeat=$(cat "$(base_file heartbeat)" 2>/dev/null); case "$heartbeat" in ''|*[!0-9]*) die BASE_HEARTBEAT_INVALID "base heartbeat is invalid" ;; esac
    [ $((NOW - heartbeat)) -le 60 ] || die BASE_HEARTBEAT_EXPIRED "base heartbeat is stale"
}

owned_state() {
    [ -d "$STATE" ] && [ ! -L "$STATE" ] && [ "$(cat "$(state_file owner)" 2>/dev/null)" = "$LABEL" ]
}
write_state() {
    key=$1; value=$2; tmp=$(state_file ".$key.$$")
    [ ! -L "$tmp" ] || return 1
    awk -F= -v key="$key" '$1!=key' "$(state_file state)" >"$tmp" || return 1
    printf '%s=%s\n' "$key" "$value" >>"$tmp" || return 1
    chmod 600 "$tmp" 2>/dev/null || return 1
    mv -f "$tmp" "$(state_file state)"
}
load_state() {
    USB= USB_INDEX= PHONE= GATEWAY= DNS= USB_RETURN= ETH= PEER= ADDRESS=
    VETH_GATEWAY= BASE_STARTED= BASE_DEADLINE= SESSION_TOKEN= HELPER= ETH_INDEX= PEER_INDEX= CLSACT_CREATED=0
    while IFS='=' read -r state_key state_value; do
        case "$state_key" in
            USB_IF) USB=$state_value ;; USB_INDEX) USB_INDEX=$state_value ;;
            PHONE_IP) PHONE=$state_value ;; PC_GATEWAY) GATEWAY=$state_value ;;
            DNS_IP) DNS=$state_value ;; USB_IP) USB_RETURN=$state_value ;;
            VETH_IF) ETH=$state_value ;; PEER_IF) PEER=$state_value ;;
            IP) ADDRESS=${state_value%/*} ;; GATEWAY) VETH_GATEWAY=$state_value ;;
            BASE_STARTED_AT) BASE_STARTED=$state_value ;; BASE_DEADLINE) BASE_DEADLINE=$state_value ;;
            SESSION_TOKEN) SESSION_TOKEN=$state_value ;; HELPER_JAR) HELPER=$state_value ;;
            ETH_INDEX) ETH_INDEX=$state_value ;; PEER_INDEX) PEER_INDEX=$state_value ;;
            CLSACT_CREATED) CLSACT_CREATED=$state_value ;;
        esac
    done <"$STATE/state"
    [ "$ETH" = urtup0 ] && [ "$PEER" = urtpeer0 ] || return 1
    case "$USB" in ''|*[!a-zA-Z0-9_.-]*) return 1 ;; esac
    case "$USB_INDEX:$BASE_STARTED:$BASE_DEADLINE" in *[!0-9:]*|:*|*:) return 1 ;; esac
    case "$SESSION_TOKEN" in ''|*[!a-zA-Z0-9-]*) return 1 ;; esac
    host_ipv4 "$ADDRESS" && host_ipv4 "$VETH_GATEWAY" && host_ipv4 "$USB_RETURN"
}
set_upstream_state() {
    value=$1; tmp=$(state_file .state.$$)
    awk -F= -v value="$value" 'BEGIN { done=0 } $1 == "UPSTREAM_STATE" { if (!done) { print "UPSTREAM_STATE=" value; done=1 }; next } { print } END { if (!done) print "UPSTREAM_STATE=" value }' "$(state_file state)" >"$tmp" || return 1
    chmod 600 "$tmp" 2>/dev/null || return 1
    mv -f "$tmp" "$(state_file state)"
}
mark_recovery() {
    [ -d "$STATE" ] || return 1
    set_upstream_state RECOVERY_REQUIRED
    printf '%s\n' "$1" >"$(state_file error)"
    chmod 600 "$(state_file state)" "$(state_file error)" 2>/dev/null || true
}
record() { printf '%s\n' "$*" >>"$(state_file journal)"; }
record_before() { record "INTENT $*"; }

start_time_matches() {
    p=$1; s=$2; [ -n "$p" ] && [ -d "/proc/$p" ] && [ "$(pid_start "$p")" = "$s" ]
}
helper_alive() {
    if test_mode && [ "${URT_TEST_HELPER_ALIVE:-0}" = 1 ]; then return 0; fi
    [ -s "$(state_file helper.pid)" ] || return 1
    IFS='|' read -r p s <"$(state_file helper.pid)"
    start_time_matches "$p" "$s" || return 1
    cmd=$(tr '\000' ' ' <"/proc/$p/cmdline" 2>/dev/null) || return 1
    case "$cmd" in *UsbUpstreamNetworkAgent*) ;; *) return 1 ;; esac
    tr '\000' '\n' <"/proc/$p/environ" | grep -Fqx "URT_UPSTREAM_SESSION=$SESSION_TOKEN" || return 1
    tr '\000' '\n' <"/proc/$p/environ" | grep -Fqx "CLASSPATH=$HELPER"
}
agent_get() { awk -F= -v k="$1" '$1==k {print substr($0,index($0,"=")+1); exit}' "$(state_file agent.info)" 2>/dev/null; }
agent_value() {
    value=$(agent_get "$1")
    [ -n "$value" ] || case "$1" in
        NET_ID) value=$(agent_get UPSTREAM_NET_ID) ;;
        HANDLE) value=$(agent_get UPSTREAM_HANDLE) ;;
        IF) value=$(agent_get UPSTREAM_IF) ;;
        IP) value=$(agent_get UPSTREAM_IP) ;;
        GATEWAY) value=$(agent_get UPSTREAM_GATEWAY) ;;
        DNS) value=$(agent_get UPSTREAM_DNS) ;;
        DEADLINE) value=$(agent_get UPSTREAM_DEADLINE_UPTIME) ;;
    esac
    printf '%s\n' "$value"
}
validate_agent() {
    agent_state= agent_if= agent_ip= agent_deadline= NET_ID= HANDLE=
    [ -f "$STATE/agent.info" ] || return 1
    while IFS='=' read -r agent_key agent_entry; do
        case "$agent_key" in
            UPSTREAM_STATE) agent_state=$agent_entry ;;
            UPSTREAM_NET_ID) NET_ID=$agent_entry ;; UPSTREAM_HANDLE) HANDLE=$agent_entry ;;
            UPSTREAM_IF) agent_if=$agent_entry ;; UPSTREAM_IP) agent_ip=$agent_entry ;;
            UPSTREAM_DEADLINE_UPTIME) agent_deadline=$agent_entry ;;
        esac
    done <"$STATE/agent.info"
    [ "$agent_state" = ACTIVE ] || return 1
    case "$NET_ID:$HANDLE" in *[!0-9:]*|:*) return 1 ;; esac
    [ -n "$NET_ID" ] && [ -n "$HANDLE" ] || return 1
    [ "$agent_if" = "$ETH" ] && [ "$agent_ip" = "$ADDRESS/30" ] && [ "$agent_deadline" = "$BASE_DEADLINE" ] || return 1
    return 0
}

select_return_ip() {
    addrs=$(ip -4 -o addr show 2>/dev/null) || return 1
    neigh=$(ip -4 neigh show 2>/dev/null) || return 1
    prefix=$(printf '%s' "$PHONE" | cut -d. -f1-3)
    USB_RETURN=
    octet=2
    while [ "$octet" -lt 255 ]; do
        candidate=$prefix.$octet
        if ! printf '%s\n' "$addrs" | grep -Eq "[[:space:]]$candidate/" &&
           ! printf '%s\n' "$neigh" | grep -Eq "^$candidate[[:space:]]" &&
           [ "$candidate" != "$PHONE" ] && [ "$candidate" != "$GATEWAY" ]; then USB_RETURN=$candidate; return 0; fi
        octet=$((octet + 1))
    done
    return 1
}

select_veth_net() {
    all_addr=$(ip -4 -o addr show 2>/dev/null) || return 1
    all_route=$(ip -4 route show table all 2>/dev/null) || return 1
    net=$(
        printf '%s\n%s\n%s\n' "$all_addr" '--routes--' "$all_route" | awk '
            function ipv4(text,    octet, i, value) {
                if (split(text, octet, /[.]/) != 4) return -1
                for (i = 1; i <= 4; ++i) {
                    if (octet[i] !~ /^[0-9]+$/ || octet[i] + 0 > 255) return -1
                    value = value * 256 + octet[i]
                }
                return value
            }
            function reserve(cidr,    part, size, bits, address, span, i) {
                size = split(cidr, part, "/")
                bits = size == 2 ? part[2] + 0 : 32
                address = ipv4(part[1])
                if (address < 0 || size > 2 || bits > 32 || (routes && bits == 0)) return
                # A candidate /30 overlaps when both addresses share the shorter prefix.
                span = 2 ^ (32 - (bits < 30 ? bits : 30))
                for (i = 1; i <= count; ++i)
                    if (int(address / span) == int(first[i] / span)) used[i] = 1
            }
            BEGIN {
                count = split("172.29.253 172.29.254 172.30.253 172.30.254", candidates, " ")
                for (i = 1; i <= count; ++i) first[i] = ipv4(candidates[i] ".0")
            }
            $0 == "--routes--" { routes = 1; next }
            !routes {
                for (i = 1; i < NF; ++i)
                    if ($i == "inet" || $i == "peer") reserve($(i + 1))
                next
            }
            {
                typed = ($1 ~ /^(unicast|local|broadcast|anycast|multicast|blackhole|unreachable|prohibit|throw|nat|xresolve)$/)
                reserve(typed ? $2 : $1)
            }
            END {
                for (i = 1; i <= count; ++i)
                    if (!used[i]) { print candidates[i]; exit 0 }
                exit 1
            }
        '
    ) || return 1
    ADDRESS=$net.2
    VETH_GATEWAY=$net.1
}

preflight() {
    [ "$(sysctl -n net.ipv4.conf.all.rp_filter)" = 0 ] || return 1
    [ -e "/sys/class/net/$USB" ] || { ip -o link show dev "$USB" >/dev/null 2>&1 || return 1; }
    USB_INDEX=$(ifindex "$USB"); [ -n "$USB_INDEX" ] || return 1
    [ -z "$(ip -4 route show table "$TABLE_USB" 2>/dev/null)" ] || return 1
    [ -z "$(ip -4 route show table "$TABLE_VETH" 2>/dev/null)" ] || return 1
    rule_state=$(ip -4 rule show pref "$RULE_ROOT" 2>/dev/null) && [ -z "$rule_state" ] || return 1
    rule_state=$(ip -4 rule show pref "$RULE_RETURN" 2>/dev/null) && [ -z "$rule_state" ] || return 1
    [ -z "$(ipt -t raw -S "$RAW" 2>/dev/null)" ] || return 1
    [ -z "$(ipt -t filter -S "$FWD" 2>/dev/null)" ] || return 1
    [ -z "$(ipt -t filter -S "$INPUT" 2>/dev/null)" ] || return 1
    [ -z "$(ipt -t nat -S "$NAT" 2>/dev/null)" ] || return 1
    select_return_ip || return 1
    select_veth_net || return 1
    qdisc=$(tc qdisc show dev "$USB" 2>/dev/null) || return 1
    case "$qdisc" in
        *clsact*)
            filter_state=$(tc filter show dev "$USB" ingress pref "$TC_PREF") || return 1
            [ -z "$filter_state" ] || return 1 ;;
        *"qdisc ingress "*) return 1 ;;
    esac
    return 0
}

mutate() { record_before "$*"; bounded "$@"; }
mutate_ip() { mutate "$IP_CMD" "$@"; }
mutate_ipt() { record_before "iptables -w 1 $*"; bounded "$IPTABLES_CMD" -w 1 "$@"; }
mutate_tc() { mutate "$TC_CMD" "$@"; }
mutate_sysctl() { mutate "$SYSCTL_CMD" "$@"; }

create_state() {
    CLSACT_CREATED=0
    if [ -d "$STATE" ]; then
        state=$(up_get UPSTREAM_STATE 2>/dev/null)
        [ "$state" = IDLE ] || return 1
        # An upstream-only repair leaves the phone filter on the same qdisc.
        if [ "$(up_get CLSACT_CREATED)" = 1 ] && [ "$(up_get USB_IF)" = "$USB" ] &&
           [ "$(up_get USB_INDEX)" = "$USB_INDEX" ] && [ "$(up_get BASE_STARTED_AT)" = "$BASE_STARTED" ] &&
           [ "$(up_get BASE_DEADLINE)" = "$BASE_DEADLINE" ]; then
            case "$qdisc" in *clsact*) CLSACT_CREATED=1 ;; esac
        fi
        for f in owner state journal error recovery base.started base.deadline usb.index eth.index peer.index helper.pid helper.log agent.info watch.pid watch.log tc.hash tc.dst.hex starter.pid; do
            [ ! -L "$(state_file "$f")" ] || return 1
            rm -f "$(state_file "$f")" || return 1
        done
    else
        mkdir -m 700 "$STATE" || return 1
    fi
    printf '%s\n' "$LABEL" >"$(state_file owner)"
    chmod 600 "$(state_file owner)"
    printf 'UPSTREAM_STATE=PREPARING\nCLSACT_CREATED=%s\n' "$CLSACT_CREATED" >"$(state_file state)" || return 1
    printf 'BOOT_ID=%s\n' "$(boot_id)" >>"$(state_file state)"
    printf 'BASE_STARTED_AT=%s\nBASE_DEADLINE=%s\n' "$BASE_STARTED" "$BASE_DEADLINE" >>"$(state_file state)"
    SESSION_TOKEN=$(cat /proc/sys/kernel/random/uuid 2>/dev/null) || SESSION_TOKEN=$BASE_STARTED-$$-$(now_uptime)
    printf 'SESSION_TOKEN=%s\nHELPER_JAR=%s\n' "$SESSION_TOKEN" "$HELPER" >>"$(state_file state)"
    printf '%s\n' "$BASE_STARTED" >"$(state_file base.started)"
    printf '%s\n' "$BASE_DEADLINE" >"$(state_file base.deadline)"
    : >"$(state_file journal)"
    chmod 600 "$(state_file state)" "$(state_file journal)"
}
launch_watch() {
    if ! (test_mode && [ "${URT_TEST_NO_WATCH:-0}" = 1 ]); then
        (exec "$SH_CMD" "$0" watch "$BASE" "$SESSION_TOKEN" "$BASE_STARTED" </dev/null >"$(state_file watch.log)" 2>&1 9>&-) &
        watch_pid=$!; printf '%s|%s\n' "$watch_pid" "$(pid_start "$watch_pid")" >"$(state_file watch.pid)"
    fi
}

setup_links() {
    [ -z "$(ip -o link show 2>/dev/null | grep -E ": ($ETH|$PEER)(@|:)" )" ] || return 1
    mutate_ip link add name "$ETH" type veth peer name "$PEER" || return 1
    ETH_INDEX=$(ifindex "$ETH"); PEER_INDEX=$(ifindex "$PEER")
    [ -n "$ETH_INDEX" ] && [ -n "$PEER_INDEX" ] || return 1
    printf '%s\n' "$ETH_INDEX" >"$(state_file eth.index)"; printf '%s\n' "$PEER_INDEX" >"$(state_file peer.index)"
    # Android's older ip rejects an alias in `link add`; identity is recorded first.
    mutate_ip link set "$ETH" alias "$LABEL" || return 1
    mutate_ip link set "$PEER" alias "$LABEL" || return 1
    for iface in "$ETH" "$PEER"; do
        mutate_sysctl -w "net.ipv4.conf.$iface.rp_filter=0" || return 1
        mutate_sysctl -w "net.ipv6.conf.$iface.disable_ipv6=1" || return 1
        mutate_ip link set "$iface" mtu 1400 up || return 1
    done
    mutate_sysctl -w "net.ipv4.conf.$PEER.accept_local=1" || return 1
    mutate_ip address add "$ADDRESS/30" dev "$ETH" || return 1
    mutate_ip address add "$VETH_GATEWAY/30" dev "$PEER" || return 1
}

setup_routes_rules() {
    mutate_ip address add "$USB_RETURN/32" dev "$USB" || return 1
    mutate_ip -4 route add table "$TABLE_USB" "$GATEWAY/32" dev "$USB" scope link src "$USB_RETURN" || return 1
    mutate_ip -4 route add table "$TABLE_USB" default via "$GATEWAY" dev "$USB" src "$USB_RETURN" metric 10 || return 1
    mutate_ip -4 route add unreachable default table "$TABLE_USB" metric "$UNREACH_USB" || return 1
    mutate_ip -4 route add table "$TABLE_VETH" "$VETH_GATEWAY/32" dev "$ETH" scope link src "$ADDRESS" || return 1
    mutate_ip -4 route add table "$TABLE_VETH" default via "$VETH_GATEWAY" dev "$ETH" src "$ADDRESS" metric 10 || return 1
    mutate_ip -4 route add unreachable default table "$TABLE_VETH" metric "$UNREACH_VETH" || return 1
    mutate_ip -4 rule add pref "$RULE_ROOT" from "$ADDRESS/32" iif lo uidrange 0-0 lookup "$TABLE_VETH" || return 1
    mutate_ip -4 rule add pref "$RULE_RETURN" from "$ADDRESS/32" iif "$PEER" lookup "$TABLE_USB" || return 1
}

setup_firewall_tc() {
    mutate_ipt -t raw -N "$RAW" && mutate_ipt -t raw -A "$RAW" -o "$ETH" -s "$ADDRESS/32" -j CT --notrack && mutate_ipt -t raw -I OUTPUT 1 -j "$RAW" || return 1
    mutate_ipt -t filter -N "$FWD" && mutate_ipt -t filter -A "$FWD" -i "$PEER" -o "$USB" -s "$ADDRESS/32" -j ACCEPT && mutate_ipt -t filter -A "$FWD" -i "$PEER" -j DROP && mutate_ipt -t filter -I FORWARD 1 -j "$FWD" || return 1
    mutate_ipt -t filter -N "$INPUT" && mutate_ipt -t filter -A "$INPUT" -i "$ETH" -d "$ADDRESS/32" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT && mutate_ipt -t filter -I INPUT 1 -j "$INPUT" || return 1
    mutate_ipt -t nat -N "$NAT" && mutate_ipt -t nat -A "$NAT" -s "$ADDRESS/32" -o "$USB" -j SNAT --to-source "$USB_RETURN" && mutate_ipt -t nat -I POSTROUTING 1 -j "$NAT" || return 1
    octets=$(printf '%s\n' "$USB_RETURN" | tr '.' ' '); set -- $octets
    TC_HEX=$(printf '%02x%02x%02x%02x' "$1" "$2" "$3" "$4")
    case "$qdisc" in
        *clsact*) ;;
        *)
            mutate_tc qdisc add dev "$USB" clsact || return 1
            CLSACT_CREATED=1
            write_state CLSACT_CREATED 1 || return 1 ;;
    esac
    printf '%s\n' "$TC_HEX" >"$(state_file tc.dst.hex)" || return 1
    mutate_tc filter add dev "$USB" ingress protocol ip pref "$TC_PREF" handle ::$TC_NODE u32 match ip dst "$USB_RETURN/32" action mirred ingress redirect dev "$ETH" || return 1
    tc_after=$(tc filter show dev "$USB" ingress pref "$TC_PREF") || return 1
    tc_container=$(printf '%s\n' "$tc_after" | awk -v node="$TC_NODE" '/^filter / { for (i=1;i<NF;i++) if ($i=="fh" && $(i+1) ~ ("^[0-9a-f]+::" node "$")) { split($(i+1), p, "::"); print p[1]; exit } }')
    if [ -z "$tc_container" ]; then
        test_mode && [ "${URT_TEST_TC_OWNED:-0}" = 1 ] || return 1
        tc_container=800
    fi
    printf '%s:\n' "$tc_container" >"$(state_file tc.hash)"
}

start_helper() {
    if test_mode && [ "${URT_TEST_HELPER_ALIVE:-0}" = 1 ]; then
        NET_ID=${URT_TEST_NET_ID:-578}; HANDLE=${URT_TEST_HANDLE:-2480055498752}
        printf 'UPSTREAM_STATE=ACTIVE\nUPSTREAM_NET_ID=%s\nUPSTREAM_HANDLE=%s\nUPSTREAM_IF=%s\nUPSTREAM_IP=%s\nUPSTREAM_DEADLINE_UPTIME=%s\n' "$NET_ID" "$HANDLE" "$ETH" "$ADDRESS/30" "$BASE_DEADLINE" >"$(state_file agent.info)"
        validate_agent; return $?
    fi
    case "$HELPER" in
        /data/user/0/io.github.thesmallhancat.tetherback/files/urt-upstream-agent-*.jar|/data/data/io.github.thesmallhancat.tetherback/files/urt-upstream-agent-*.jar) ;;
        /tmp/*|/e/*|/[a-zA-Z]/*) test_mode || return 1 ;;
        *) return 1 ;;
    esac
    printf '%s\n' "${HELPER##*/}" | grep -Eq '^urt-upstream-agent-[0-9a-f]{16}\.jar$' || return 1
    [ -f "$HELPER" ] && [ ! -L "$HELPER" ] || return 1
    helper_mode=$(stat -c %a "$HELPER" 2>/dev/null)
    [ -n "$helper_mode" ] && ! printf '%s\n' "$helper_mode" | grep -Eq '[2367]' || return 1
    deadline=$BASE_DEADLINE
    URT_UPSTREAM_SESSION="$SESSION_TOKEN" CLASSPATH="$HELPER" "$APP_PROCESS" /system/bin UsbUpstreamNetworkAgent serve "$ETH" "$ADDRESS/30" "$VETH_GATEWAY" "$DNS" "$deadline" "$STATE" </dev/null >"$(state_file helper.log)" 2>&1 9>&- &
    helper_pid=$!; helper_start=$(pid_start "$helper_pid")
    printf '%s|%s\n' "$helper_pid" "$helper_start" >"$(state_file helper.pid)"
    chmod 600 "$(state_file helper.pid)" "$(state_file helper.log)"
    attempt=0
    while [ "$attempt" -lt 10 ]; do
        validate_agent && helper_alive && return 0
        helper_alive || { [ -d "/proc/$helper_pid" ] || return 1; }
        sleep 1; attempt=$((attempt + 1))
    done
    return 1
}

start_locked() {
    validate_state_path; base_config
    existing=$(up_get UPSTREAM_STATE 2>/dev/null)
    if [ "$existing" = ACTIVE ]; then
        [ "$(up_get BASE_STARTED_AT)" = "$BASE_STARTED" ] && [ "$(up_get BASE_DEADLINE)" = "$BASE_DEADLINE" ] || die OLD_SESSION_ACTIVE "an upstream session belongs to another base session"
        load_state && helper_alive && validate_agent || die INTEGRITY_LOST "existing upstream is no longer intact"
        status_cmd; return $?
    fi
    [ -z "$existing" ] || [ "$existing" = IDLE ] || die RECOVERY_REQUIRED "old upstream state requires cleanup"
    preflight || die PREFLIGHT_FAILED "upstream objects are unavailable or already owned"
    create_state || die RECOVERY_REQUIRED "old upstream state is not clean"
    write_state USB_IF "$USB"; write_state USB_INDEX "$USB_INDEX"; write_state PHONE_IP "$PHONE"; write_state PC_GATEWAY "$GATEWAY"; write_state DNS_IP "$DNS"
    write_state USB_IP "$USB_RETURN"; write_state VETH_IF "$ETH"; write_state PEER_IF "$PEER"; write_state IP "$ADDRESS/30"; write_state GATEWAY "$VETH_GATEWAY"; write_state DEADLINE "$BASE_DEADLINE"
    printf '%s|%s\n' "$$" "$(pid_start $$)" >"$(state_file starter.pid)"
    launch_watch || die RECOVERY_REQUIRED "cannot start upstream watchdog"
    setup_links && write_state ETH_INDEX "$(cat "$(state_file eth.index)")" && write_state PEER_INDEX "$(cat "$(state_file peer.index)")" && setup_routes_rules && setup_firewall_tc && start_helper || {
        mark_recovery "setup failed; consult journal and remove only owned objects"
        if cleanup_locked; then emit UPSTREAM_STATE IDLE; else emit UPSTREAM_STATE RECOVERY_REQUIRED; fi
        emit ERROR_CODE UPSTREAM_START_FAILED; emit MESSAGE "upstream setup failed; inspect helper log and recovery journal"
        return 1
    }
    write_state NET_ID "$NET_ID"; write_state HANDLE "$HANDLE"; write_state UPSTREAM_STATE ACTIVE
    rm -f "$(state_file starter.pid)"
    status_cmd
}

chain_probe() {
    probe_output=$(ipt -t "$1" -S "$2" 2>&1); probe_code=$?
    [ "$probe_code" = 0 ] && return 0
    if [ "$probe_code" = 1 ]; then
        case "$probe_output" in *'No chain/target/match'*|*'does not exist'*|*'No chain by that name'*) return 1 ;; esac
    fi
    return 2
}
del_exact_rule() {
    table=$1; chain=$2; shift 2
    chain_probe "$table" "$chain"; probe_status=$?
    [ "$probe_status" = 1 ] && return 0
    [ "$probe_status" = 0 ] || return 1
    if [ "${1:-}" = -j ]; then
        chain_probe "$table" "$2"; probe_status=$?
        [ "$probe_status" = 1 ] && return 0
        [ "$probe_status" = 0 ] || return 1
    fi
    ipt -t "$table" -C "$chain" "$@" >/dev/null 2>&1; probe_status=$?
    [ "$probe_status" = 1 ] && return 0
    [ "$probe_status" = 0 ] || return 1
    record_before "iptables -t $table -D $chain $*"; ipt -t "$table" -D "$chain" "$@"
}
# Use the same table snapshot and selectors for health checks and cleanup.
owned_routes() {
    local listing
    listing=$(ip -4 route show table "$1") || return 1
    printf '%s\n' "$listing" | awk -v gw="$2" -v dev="$3" -v src="$4" -v guard="$5" '
        {
            dest=$1; sub(/\/32$/, "", dest)
            via=""; iface=""; source=""; metric=""; scope=""
            for (i=2; i<NF; i++) {
                if ($i=="via") via=$(i+1)
                if ($i=="dev") iface=$(i+1)
                if ($i=="src") source=$(i+1)
                if ($i=="metric") metric=$(i+1)
                if ($i=="scope") scope=$(i+1)
            }
            if (dest=="unreachable" && $2=="default" && metric==guard) print "guard"
            if (iface!=dev || source!=src) next
            if (dest=="default" && via==gw && metric==10) print "default"
            if (dest==gw && scope=="link" && via=="") print "gateway"
        }'
}

clear_routes() {
    local owned
    owned=$(owned_routes "$@") || return 1
    case "$owned" in *default*) mutate_ip -4 route del table "$1" default via "$2" dev "$3" src "$4" metric 10 || return 1 ;; esac
    case "$owned" in *gateway*) mutate_ip -4 route del table "$1" "$2/32" dev "$3" scope link src "$4" || return 1 ;; esac
    case "$owned" in *guard*) mutate_ip -4 route del unreachable default table "$1" metric "$5" || return 1 ;; esac
    return 0
}

has_address() {
    printf '%s\n' "$1" | awk -v dev="$2" -v addr="$3" '
        { sub(/@.*/, "", $2) }
        $2==dev && $4==addr { found=1 }
        END { exit !found }'
}

usb_identity() {
    local current links
    if current=$(ifindex "$USB") && [ -n "$current" ]; then
        if [ "$current" = "$USB_INDEX" ]; then echo original; else echo replaced; fi
        return
    fi
    # A failed sysfs read alone cannot confirm that the cable was unplugged.
    links=$(ip -o link show) || return 1
    printf '%s\n' "$links" | awk -F': ' -v usb="$USB" '
        { sub(/@.*/, "", $2); if ($2==usb) found=1 }
        END { print found ? "unknown" : "missing" }'
}

clear_usb_address() {
    local addresses
    case "$(usb_identity)" in original) ;; missing|replaced) return 0 ;; *) return 1 ;; esac
    addresses=$(ip -4 -o addr show dev "$USB") || return 1
    has_address "$addresses" "$USB" "$USB_RETURN/32" || return 0
    mutate_ip address del "$USB_RETURN/32" dev "$USB"
}

clear_clsact() {
    local current ingress egress
    [ "$CLSACT_CREATED" = 1 ] || return 0
    case "$(usb_identity)" in original) ;; missing|replaced) return 0 ;; *) return 1 ;; esac
    current=$(tc qdisc show dev "$USB") || return 1
    case "$current" in
        *clsact*)
            ingress=$(tc filter show dev "$USB" ingress) || return 1
            egress=$(tc filter show dev "$USB" egress) || return 1
            [ -z "$ingress$egress" ] || return 0
            mutate_tc qdisc del dev "$USB" clsact || return 1 ;;
    esac
    write_state CLSACT_CREATED 0
}

clear_tc() {
    [ -s "$(state_file tc.dst.hex)" ] || return 0
    case "$(usb_identity)" in original) ;; missing|replaced) return 0 ;; *) return 1 ;; esac
    text=$(tc filter show dev "$USB" ingress pref "$TC_PREF") || return 1
    [ -n "$text" ] || return 0
    expected_hash=$(cat "$(state_file tc.hash)" 2>/dev/null)
    expected_dst=$(cat "$(state_file tc.dst.hex)" 2>/dev/null)
    [ -n "$expected_dst" ] || return 1
    handle=$(printf '%s\n' "$text" | awk -v h="$expected_dst" -v iface="$ETH" -v node="$TC_NODE" '
      function flush(){if(!ours)return; seen++; if(m==1&&a==1&&dst&&target) good=fh; else bad=1}
      /^filter/{flush();ours=0;m=0;a=0;dst=0;target=0;fh="";for(i=1;i<NF;i++)if($i=="fh"&&$(i+1)~("^[0-9a-f]+::" node "$")){ours=1;fh=$(i+1)}}
      ours&&/match /{m++; if(index($0,h "/ffffffff"))dst=1}
      ours&&/action order/{a++; if(index($0,"Ingress Redirect to device " iface ")"))target=1}
      END{flush();if(seen==1&&!bad)print good;else if(seen>0)exit 2}'
    ) || return 1
    if [ -n "$handle" ]; then
        expected_hash=${handle%%::*}:
        printf '%s\n' "$expected_hash" >"$(state_file tc.hash)" || return 1
        record_before "tc filter del dev $USB ingress pref $TC_PREF handle $handle u32"
        tc filter del dev "$USB" ingress protocol ip pref "$TC_PREF" handle "$handle" u32 || return 1
    fi
    remaining=$(tc filter show dev "$USB" ingress pref "$TC_PREF") || return 1
    [ -n "$remaining" ] || return 0
    printf '%s\n' "$remaining" | grep -q '::' && return 0
    [ -n "$expected_hash" ] || return 1
    printf '%s\n' "$remaining" | awk -v h="$expected_hash" '
      /^[[:space:]]*$/ {next}
      /^filter protocol ip / {
        fh=""; ht=0
        for(i=1;i<=NF;i++) { if($i=="fh") fh=$(i+1); if($i=="ht"&&$(i+1)=="divisor"&&$(i+2)==1) ht=1 }
        if(fh=="") next
        if(fh==h&&ht) {n++;next}
      }
      {bad=1}
      END{exit !(n==1&&!bad)}' || return 1
    record_before "tc filter del dev $USB ingress protocol ip pref $TC_PREF u32"
    tc filter del dev "$USB" ingress protocol ip pref "$TC_PREF" u32
}

stop_helper() {
    [ -s "$(state_file helper.pid)" ] || return 0
    IFS='|' read -r p s <"$(state_file helper.pid)"
    [ -d "/proc/$p" ] || return 0
    start_time_matches "$p" "$s" || return 0
    helper_alive || return 1
    record_before "kill helper $p"; kill "$p" 2>/dev/null || return 1
    tries=0; while [ "$tries" -lt 5 ] && start_time_matches "$p" "$s"; do sleep 1; tries=$((tries+1)); done
    if start_time_matches "$p" "$s"; then
        helper_alive || return 1
        kill -9 "$p" 2>/dev/null || return 1
        tries=0; while [ "$tries" -lt 5 ] && start_time_matches "$p" "$s"; do sleep 1; tries=$((tries+1)); done
    fi
    ! start_time_matches "$p" "$s"
}

owned_rule_state() {
    [ -n "$1" ] || { echo skip; return 0; }
    printf '%s\n' "$1" | LC_ALL=C awk -v p="$2" -v src="$3" -v dev="$4" -v uid="$5" -v tbl="$6" '
        BEGIN { sub(/\/32$/, "", src) }
        NF {
            rows++
            if ($1 != (p ":")) { bad = 1; next }
            for (k in v) delete v[k]
            extra = 0
            for (i = 2; i <= NF; i++) {
                k = $i
                if (k == "[detached]") continue
                if (k == "not") { extra = 1; continue }
                if (k == "table") k = "lookup"
                if (k == "proto") k = "protocol"
                if (i == NF || k in v || k !~ /^(from|iif|uidrange|lookup|to|protocol|fwmark|oif|ipproto|sport|dport)$/) { bad = 1; break }
                v[k] = $(++i)
                if (k == "protocol" && (v[k] == "boot" || v[k] == "3")) continue
                if (k == "to" && (v[k] == "all" || v[k] == "0.0.0.0/0")) continue
                if (k !~ /^(from|iif|uidrange|lookup)$/) extra = 1
            }
            if (!("from" in v) || !("lookup" in v)) { bad = 1; next }
            sub(/\/32$/, "", v["from"])
            if (v["from"] !~ /^(all|[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+(\/[0-9]+)?)$/ || ("uidrange" in v && v["uidrange"] !~ /^[0-9]+-[0-9]+$/)) { bad = 1; next }
            if (v["from"] != src || v["iif"] != dev || (uid != "" && v["uidrange"] != uid)) next
            if (v["lookup"] != tbl) {
                if (v["lookup"] !~ /^([0-9]+|main|local|default|unspec)$/) bad = 1
                next
            }
            if (extra || v["uidrange"] != uid) overlap++; else exact++
        }
        END { print (bad || !rows || exact > 1 || (exact && overlap)) ? "uncertain" : (exact ? "delete" : "skip") }'
}

delete_owned_rule() {
    local error status
    error=$(LC_ALL=C ip -4 rule del "$@" 2>&1) && return 0
    status=$?
    # A previous cleanup may have removed this rule while a different rule still uses the preference.
    case "$status:$error" in
        "2:RTNETLINK answers: No such file or directory"|"2:RTNETLINK answers: No such process") return 0 ;;
    esac
    printf '%s\n' "$error" >&2
    return "$status"
}

cleanup_locked() {
    owned_state || return 0
    cleanup_ok=1
    stop_helper && clear_tc || { mark_recovery "helper or TC cleanup incomplete"; return 1; }
    address_host=$(up_get IP | cut -d/ -f1)
    del_exact_rule raw "$RAW" -o "$ETH" -s "$address_host/32" -j CT --notrack || cleanup_ok=0
    del_exact_rule raw OUTPUT -j "$RAW" || cleanup_ok=0
    del_exact_rule filter "$FWD" -i "$PEER" -o "$USB" -s "$address_host/32" -j ACCEPT || cleanup_ok=0
    del_exact_rule filter "$FWD" -i "$PEER" -j DROP || cleanup_ok=0
    del_exact_rule filter FORWARD -j "$FWD" || cleanup_ok=0
    del_exact_rule filter "$INPUT" -i "$ETH" -d "$address_host/32" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT || cleanup_ok=0
    del_exact_rule filter INPUT -j "$INPUT" || cleanup_ok=0
    del_exact_rule nat "$NAT" -s "$address_host/32" -o "$USB" -j SNAT --to-source "$(up_get USB_IP)" || cleanup_ok=0
    del_exact_rule nat POSTROUTING -j "$NAT" || cleanup_ok=0
    for spec in "raw $RAW" "filter $FWD" "filter $INPUT" "nat $NAT"; do
        set -- $spec
        chain_probe "$1" "$2"; probe_status=$?
        if [ "$probe_status" = 0 ]; then record_before "iptables -t $1 -X $2"; ipt -t "$1" -X "$2" || cleanup_ok=0
        elif [ "$probe_status" != 1 ]; then cleanup_ok=0; fi
    done
    [ "$cleanup_ok" = 1 ] || { mark_recovery "firewall cleanup incomplete"; return 1; }
    if ! root_rule=$(ip -4 rule show pref "$RULE_ROOT") ||
       ! return_rule=$(ip -4 rule show pref "$RULE_RETURN"); then
        mark_recovery "policy rule query failed"; return 1
    fi
    case "$(owned_rule_state "$root_rule" "$RULE_ROOT" "$address_host" lo 0-0 "$TABLE_VETH")" in
        delete) delete_owned_rule pref "$RULE_ROOT" from "$address_host/32" iif lo uidrange 0-0 lookup "$TABLE_VETH" || cleanup_ok=0 ;;
        skip) ;;
        *) cleanup_ok=0 ;;
    esac
    case "$(owned_rule_state "$return_rule" "$RULE_RETURN" "$address_host" "$PEER" '' "$TABLE_USB")" in
        delete) delete_owned_rule pref "$RULE_RETURN" from "$address_host/32" iif "$PEER" lookup "$TABLE_USB" || cleanup_ok=0 ;;
        skip) ;;
        *) cleanup_ok=0 ;;
    esac
    [ "$cleanup_ok" = 1 ] || { mark_recovery "policy rule cleanup incomplete"; return 1; }
    clear_routes "$TABLE_VETH" "$VETH_GATEWAY" "$ETH" "$address_host" "$UNREACH_VETH" &&
        clear_routes "$TABLE_USB" "$GATEWAY" "$USB" "$USB_RETURN" "$UNREACH_USB" &&
        clear_usb_address && clear_clsact || { mark_recovery "route, address or clsact cleanup incomplete"; return 1; }
    if [ "$(ifindex "$ETH")" = "$(cat "$(state_file eth.index)" 2>/dev/null)" ] && [ "$(ifindex "$PEER")" = "$(cat "$(state_file peer.index)" 2>/dev/null)" ] && [ "$(iflink "$ETH")" = "$(cat "$(state_file peer.index)" 2>/dev/null)" ] && [ "$(iflink "$PEER")" = "$(cat "$(state_file eth.index)" 2>/dev/null)" ]; then
        record_before "ip link del $ETH"; ip link del "$ETH" || cleanup_ok=0
    elif [ -e "/sys/class/net/$ETH" ] || [ -e "/sys/class/net/$PEER" ]; then cleanup_ok=0; fi
    if [ "$cleanup_ok" = 1 ]; then
        set_upstream_state IDLE || return 1
        rm -f "$(state_file helper.pid)" "$(state_file agent.info)" "$(state_file watch.pid)" "$(state_file starter.pid)" "$(state_file error)"; return 0
    fi
    mark_recovery "cleanup incomplete; journal lists owned objects"; return 1
}

with_lock() {
    validate_base_path_only
    (if [ "$MODE" = status ] || [ "$MODE" = health ]; then flock -s -n 9; else flock -n 9; fi || {
        if [ "$MODE" = health ]; then emit ERROR_CODE HEALTH_QUERY_FAILED; else emit ERROR_CODE ROOT_BUSY; fi
        emit MESSAGE "upstream operation is still running"; exit 75;
    }; "$@") 9>"$LOCK"
}
validate_base_path_only() { validate_state_path; }

status_cmd() {
    validate_state_path
    state=$(up_get UPSTREAM_STATE 2>/dev/null)
    case "$state" in ACTIVE)
        emit UPSTREAM_STATE ACTIVE; emit UPSTREAM_NET_ID "$(up_get NET_ID)"; emit UPSTREAM_HANDLE "$(up_get HANDLE)"; emit UPSTREAM_IF "$(up_get VETH_IF)"; emit UPSTREAM_IP "$(up_get IP)"; emit UPSTREAM_RETURN_IP "$(up_get USB_IP)"; emit UPSTREAM_DEADLINE_UPTIME "$(up_get DEADLINE)";;
      PREPARING|RECOVERY_REQUIRED) emit UPSTREAM_STATE RECOVERY_REQUIRED; emit ERROR_CODE RECOVERY_REQUIRED; emit MESSAGE "$(cat "$(state_file error)" 2>/dev/null)"; return 1;;
      ''|IDLE) emit UPSTREAM_STATE IDLE;;
      *) emit UPSTREAM_STATE RECOVERY_REQUIRED; emit ERROR_CODE STATE_INVALID; return 1;; esac
}
health_error() {
    emit UPSTREAM_HEALTH ERROR
    emit ERROR_CODE "$1"
    emit FAILED_CHECK "$2"
    exit 1
}

check_routes() {
    local owned
    owned=$(owned_routes "$1" "$2" "$3" "$4" "$5") || health_error HEALTH_QUERY_FAILED ROUTE_QUERY
    case "$owned" in *default*) ;; *) health_error INTEGRITY_LOST "${6}_DEFAULT_ROUTE" ;; esac
    case "$owned" in *gateway*) ;; *) health_error INTEGRITY_LOST "${6}_GATEWAY_ROUTE" ;; esac
    case "$owned" in *guard*) ;; *) health_error INTEGRITY_LOST "${6}_GUARD" ;; esac
}

check_ipt() {
    local check table
    check=$1; table=$2; shift 2
    ipt -t "$table" -C "$@" >/dev/null 2>&1 && return 0
    [ "$?" = 1 ] && health_error INTEGRITY_LOST "$check"
    health_error HEALTH_QUERY_FAILED "$check"
}

health_cmd() {
    validate_state_path
    state=$(up_get UPSTREAM_STATE 2>/dev/null); emit UPSTREAM_STATE "${state:-IDLE}"
    [ "$state" = ACTIVE ] || {
        case "$state" in ''|IDLE) ;; *) emit UPSTREAM_HEALTH ERROR; emit ERROR_CODE RECOVERY_REQUIRED; return 1;; esac
        emit UPSTREAM_HEALTH IDLE; return 0;
    }
    load_state || health_error INTEGRITY_LOST STATE
    [ "$BASE_STARTED" = "$(cfg_get STARTED_AT)" ] && [ "$(cfg_get STATE)" = ACTIVE ] &&
        [ "$BASE_DEADLINE" = "$(cfg_get DEADLINE_UPTIME)" ] || health_error INTEGRITY_LOST BASE_SESSION
    [ "$(now_uptime)" -lt "$BASE_DEADLINE" ] || health_error INTEGRITY_LOST DEADLINE
    helper_alive || health_error INTEGRITY_LOST HELPER_PID
    validate_agent || health_error INTEGRITY_LOST AGENT_INFO
    [ "$(ifindex "$USB")" = "$USB_INDEX" ] || health_error INTEGRITY_LOST USB_IFINDEX
    [ "$(ifindex "$ETH")" = "$ETH_INDEX" ] && [ "$(ifindex "$PEER")" = "$PEER_INDEX" ] ||
        health_error INTEGRITY_LOST VETH_IFINDEX
    addresses=$(ip -4 -o addr show) || health_error HEALTH_QUERY_FAILED ADDRESS_QUERY
    has_address "$addresses" "$USB" "$USB_RETURN/32" || health_error INTEGRITY_LOST USB_RETURN_ADDRESS
    has_address "$addresses" "$ETH" "$ADDRESS/30" || health_error INTEGRITY_LOST VETH_ADDRESS
    has_address "$addresses" "$PEER" "$VETH_GATEWAY/30" || health_error INTEGRITY_LOST PEER_ADDRESS
    check_routes "$TABLE_USB" "$GATEWAY" "$USB" "$USB_RETURN" "$UNREACH_USB" USB
    check_routes "$TABLE_VETH" "$VETH_GATEWAY" "$ETH" "$ADDRESS" "$UNREACH_VETH" VETH
    root_rule=$(ip -4 rule show pref "$RULE_ROOT") || health_error HEALTH_QUERY_FAILED POLICY_QUERY
    return_rule=$(ip -4 rule show pref "$RULE_RETURN") || health_error HEALTH_QUERY_FAILED POLICY_QUERY
    [ "$(owned_rule_state "$root_rule" "$RULE_ROOT" "$ADDRESS" lo 0-0 "$TABLE_VETH")" = delete ] ||
        health_error INTEGRITY_LOST ROOT_POLICY
    [ "$(owned_rule_state "$return_rule" "$RULE_RETURN" "$ADDRESS" "$PEER" '' "$TABLE_USB")" = delete ] ||
        health_error INTEGRITY_LOST RETURN_POLICY
    check_ipt RAW_HOOK raw OUTPUT -j "$RAW"
    check_ipt RAW_RULE raw "$RAW" -o "$ETH" -s "$ADDRESS/32" -j CT --notrack
    check_ipt FORWARD_HOOK filter FORWARD -j "$FWD"
    check_ipt FORWARD_RULE filter "$FWD" -i "$PEER" -o "$USB" -s "$ADDRESS/32" -j ACCEPT
    check_ipt FORWARD_GUARD filter "$FWD" -i "$PEER" -j DROP
    check_ipt INPUT_HOOK filter INPUT -j "$INPUT"
    check_ipt INPUT_RULE filter "$INPUT" -i "$ETH" -d "$ADDRESS/32" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
    check_ipt NAT_HOOK nat POSTROUTING -j "$NAT"
    check_ipt NAT_RULE nat "$NAT" -s "$ADDRESS/32" -o "$USB" -j SNAT --to-source "$USB_RETURN"
    upstream_tc=$(tc filter show dev "$USB" ingress pref "$TC_PREF") || health_error HEALTH_QUERY_FAILED TC_QUERY
    printf '%s\n' "$upstream_tc" | grep -Fq "$(cat "$(state_file tc.dst.hex)")/ffffffff at 16" &&
        printf '%s\n' "$upstream_tc" | grep -Fq "Ingress Redirect to device $ETH)" || health_error INTEGRITY_LOST TC_RETURN
    emit UPSTREAM_HEALTH CONFIG_INTACT; emit UPSTREAM_NET_ID "$NET_ID"; emit UPSTREAM_HANDLE "$HANDLE"
}

watch_cmd() {
    expected_token=$3; expected_started=$4
    [ "$(up_get SESSION_TOKEN)" = "$expected_token" ] && [ "$(up_get BASE_STARTED_AT)" = "$expected_started" ] || return 0
    load_state || return 1
    while :; do
        [ "$(up_get SESSION_TOKEN)" = "$expected_token" ] && [ "$(up_get BASE_STARTED_AT)" = "$expected_started" ] || return 0
        state=$(up_get UPSTREAM_STATE 2>/dev/null)
        case "$state" in
            PREPARING) IFS='|' read -r starter_pid starter_start <"$(state_file starter.pid)"; start_time_matches "$starter_pid" "$starter_start" || break ;;
            ACTIVE) ;;
            RECOVERY_REQUIRED) break ;;
            *) return 0 ;;
        esac
        now=$(now_uptime); [ "$now" -lt "$(up_get DEADLINE)" ] || break
        cfg_state=$(cfg_get STATE); cfg_started=$(cfg_get STARTED_AT); heartbeat=$(cat "$(base_file heartbeat)" 2>/dev/null)
        if [ "$state" = ACTIVE ]; then
            [ "$cfg_state" = ACTIVE ] && [ "$cfg_started" = "$expected_started" ] && [ "$(up_get BASE_STARTED_AT)" = "$expected_started" ] && [ -n "$heartbeat" ] && [ $((now - heartbeat)) -le 60 ] && [ "$(ifindex "$USB")" = "$(up_get USB_INDEX)" ] && helper_alive || break
        else
            [ "$cfg_state" = ACTIVE ] && [ "$cfg_started" = "$expected_started" ] && [ "$(up_get BASE_STARTED_AT)" = "$expected_started" ] || break
        fi
        sleep 2
    done
    watch_lock_attempt=0
    while [ "$watch_lock_attempt" -lt 30 ]; do
        (flock -n 9 || exit 75; [ "$(up_get SESSION_TOKEN)" = "$expected_token" ] && [ "$(up_get BASE_STARTED_AT)" = "$expected_started" ] || exit 0; load_state && cleanup_locked) 9>"$LOCK"
        watch_lock_status=$?
        [ "$watch_lock_status" != 75 ] && return "$watch_lock_status"
        sleep 2; watch_lock_attempt=$((watch_lock_attempt + 1))
    done
    return 75
}

stop_cmd() {
    validate_state_path; state=$(up_get UPSTREAM_STATE 2>/dev/null); [ -n "$state" ] || { emit UPSTREAM_STATE IDLE; return 0; }
    [ "$state" = IDLE ] && { emit UPSTREAM_STATE IDLE; return 0; }
    load_state || { emit UPSTREAM_STATE RECOVERY_REQUIRED; emit ERROR_CODE STATE_INVALID; return 1; }
    cleanup_locked || {
        emit UPSTREAM_STATE RECOVERY_REQUIRED
        emit ERROR_CODE RECOVERY_REQUIRED
        emit MESSAGE "$(cat "$(state_file error)" 2>/dev/null)"
        return 1
    }
    emit UPSTREAM_STATE IDLE
}

if [ ! -d "$BASE" ] && [ "$MODE" != start ] && [ "$MODE" != watch ]; then
    case "$BASE" in
        /data/user/0/io.github.thesmallhancat.tetherback/files/runtime|/data/data/io.github.thesmallhancat.tetherback/files/runtime) ;;
        /tmp/*|/private/tmp/*|/e/*|/[a-zA-Z]/*) test_mode || die UNSAFE_STATE_DIR "BASE_RUNTIME must be the APK runtime directory" ;;
        *) die UNSAFE_STATE_DIR "BASE_RUNTIME must be the APK runtime directory" ;;
    esac
    [ ! -L "$BASE" ] || die UNSAFE_STATE_DIR "BASE_RUNTIME must not be a symlink"
    [ ! -e "$BASE" ] || die UNSAFE_STATE_DIR "BASE_RUNTIME is not a directory"
    case "$MODE" in
        status|stop) emit UPSTREAM_STATE IDLE; exit 0 ;;
        health) emit UPSTREAM_STATE IDLE; emit UPSTREAM_HEALTH IDLE; exit 0 ;;
    esac
fi
validate_base; case "$MODE" in
  start) [ "$#" = 3 ] || die INVALID_ARGUMENTS "start BASE_RUNTIME HELPER_JAR"; with_lock start_locked;;
  stop) [ "$#" = 2 ] || die INVALID_ARGUMENTS "stop BASE_RUNTIME"; with_lock stop_cmd;;
  status) [ "$#" = 2 ] || die INVALID_ARGUMENTS "status BASE_RUNTIME"; with_lock status_cmd;;
  health) [ "$#" = 2 ] || die INVALID_ARGUMENTS "health BASE_RUNTIME"; with_lock health_cmd;;
  watch) [ "$#" = 4 ] || die INVALID_ARGUMENTS "watch BASE_RUNTIME SESSION_TOKEN BASE_STARTED_AT"; watch_cmd "$@";;
  *) die INVALID_ARGUMENTS "start|stop|status|health|watch";;
esac
