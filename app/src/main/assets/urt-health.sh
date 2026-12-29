#!/system/bin/sh
# Read-only integrity checks. Never installs, deletes or repairs network objects.
umask 077
# RootBridge uses the common action + state-dir protocol; direct path stays valid
# for local diagnostics and earlier offline callers.
[ "${1:-}" != health ] || shift
STATE_DIR=${1:-}
case "$STATE_DIR" in
    /*) ;;
    *) printf 'ERROR_CODE=UNSAFE_STATE_DIR\nMESSAGE=absolute private state path required\n'; exit 1 ;;
esac
case "$STATE_DIR" in /|*/../*|*/..|*/./*|*/.) exit 1 ;; esac
if [ "${URT_TEST_MODE:-0}" != 1 ]; then
    case "$STATE_DIR" in /data/user/0/*/files/runtime|/data/data/*/files/runtime) ;; *) exit 1 ;; esac
fi
[ ! -L "$STATE_DIR" ] || exit 1
IP_CMD=${URT_IP_CMD:-ip}
IPT_CMD=${URT_IPTABLES_CMD:-iptables}
IP6_CMD=${URT_IP6TABLES_CMD:-ip6tables}
SYSCTL_CMD=${URT_SYSCTL_CMD:-sysctl}
TC_CMD=${URT_TC_CMD:-tc}

field() {
    [ -f "$1" ] || return 0
    awk -F= -v wanted="$2" '$1 == wanted { print substr($0, index($0, "=") + 1); exit }' "$1"
}
emit() { printf '%s=%s\n' "$1" "$(printf '%s' "$2" | tr '\r\n' '  ')"; }
problem() {
    emit ERROR_CODE "$1"; emit HEALTH DEGRADED; emit FAILED_CHECK "$2"
    emit MESSAGE "$3"; exit 1
}
check_command() {
    check_name=$1; shift
    "$@" >/dev/null 2>&1
    check_code=$?
    [ "$check_code" = 0 ] && return 0
    [ "$check_code" = 1 ] && problem INTEGRITY_LOST "$check_name" "network rule changed or missing"
    problem HEALTH_QUERY_FAILED "$check_name" "cannot inspect network rule; retry without changing configuration"
}
valid_interface() {
    [ -n "$1" ] && [ "${#1}" -le 15 ] || return 1
    case "$1" in *[!A-Za-z0-9_.-]*) return 1 ;; esac
}

state=$(field "$STATE_DIR/config" STATE)
if [ "$state" != ACTIVE ]; then
    phone_state=$(field "$STATE_DIR/phone.config" STATE)
    if [ "$state" = PREPARING ] || [ -s "$STATE_DIR/manifest" ] || [ -e "$STATE_DIR/phone.manifest" ] || [ -f "$STATE_DIR/recovery-required" ] || [ -f "$STATE_DIR/phone-recovery" ] || [ "$phone_state" = ACTIVE ] || [ "$phone_state" = PREPARING ]; then
        problem RECOVERY_REQUIRED UNFINISHED_STATE "engine has unfinished changes"
    fi
    emit STATE IDLE; emit HEALTH IDLE; exit 0
fi
[ ! -f "$STATE_DIR/recovery-required" ] || problem RECOVERY_REQUIRED RECOVERY_MARKER "cleanup is incomplete"
USB_IF=$(field "$STATE_DIR/config" USB_IF)
HOTSPOT_IF=$(field "$STATE_DIR/config" HOTSPOT_IF)
PHONE_IP=$(field "$STATE_DIR/config" PHONE_IP)
PC_GATEWAY=$(field "$STATE_DIR/config" PC_GATEWAY)
HOTSPOT_IP=$(field "$STATE_DIR/config" HOTSPOT_IP)
HOTSPOT_SUBNET=$(field "$STATE_DIR/config" HOTSPOT_SUBNET)
DNS_IP=$(field "$STATE_DIR/config" DNS_IP)
valid_interface "$USB_IF" && valid_interface "$HOTSPOT_IF" || problem RECOVERY_REQUIRED INVALID_METADATA "stored interface metadata is invalid"

usb_link=$("$IP_CMD" -o link show dev "$USB_IF" 2>/dev/null) || problem TEMPORARY_UNAVAILABLE USB_LINK_MISSING "USB interface is unavailable"
hotspot_link=$("$IP_CMD" -o link show dev "$HOTSPOT_IF" 2>/dev/null) || problem TEMPORARY_UNAVAILABLE HOTSPOT_LINK_MISSING "hotspot interface is unavailable"
case "$usb_link " in *NO-CARRIER*|*' state DOWN '*) problem TEMPORARY_UNAVAILABLE USB_LINK_DOWN "USB interface is down" ;; esac
case "$usb_link" in *'<UP,'*|*',UP,'*|*',UP>'*|*'<UP>'*) ;; *) problem TEMPORARY_UNAVAILABLE USB_LINK_DOWN "USB interface is down" ;; esac
case "$hotspot_link" in *'<UP,'*|*',UP,'*|*',UP>'*|*'<UP>'*) ;; *) problem TEMPORARY_UNAVAILABLE HOTSPOT_LINK_DOWN "hotspot interface is down" ;; esac
usb_addr=$("$IP_CMD" -4 -o addr show dev "$USB_IF" 2>/dev/null) || problem HEALTH_QUERY_FAILED USB_ADDRESS_QUERY "cannot inspect USB address"
printf '%s\n' "$usb_addr" | awk -v target="$PHONE_IP/24" '$4 == target { found=1 } END { exit found ? 0 : 1 }' || problem INTEGRITY_LOST USB_ADDRESS_MISSING "USB address was removed"
hotspot_addr=$("$IP_CMD" -4 -o addr show dev "$HOTSPOT_IF" 2>/dev/null) || problem HEALTH_QUERY_FAILED HOTSPOT_ADDRESS_QUERY "cannot inspect hotspot address"
printf '%s\n' "$hotspot_addr" | awk -v target="$HOTSPOT_IP/24" '$4 == target { found=1 } END { exit found ? 0 : 1 }' || problem INTEGRITY_LOST HOTSPOT_ADDRESS_CHANGED "hotspot address changed"
forward=$("$SYSCTL_CMD" -n net.ipv4.ip_forward 2>/dev/null) || problem HEALTH_QUERY_FAILED FORWARDING_QUERY "cannot inspect IPv4 forwarding"
[ "$forward" = 1 ] || problem INTEGRITY_LOST FORWARDING_DISABLED "IPv4 forwarding was disabled"

routes=$("$IP_CMD" -4 route show table 17860 2>/dev/null) || problem HEALTH_QUERY_FAILED ROUTE_QUERY "cannot inspect USB routing table"
printf '%s\n' "$routes" | awk -v gw="$PC_GATEWAY" -v dev="$USB_IF" -v src="$PHONE_IP" '
    $1 == "default" { v=""; d=""; s=""; for(i=1;i<NF;i++){if($i=="via")v=$(i+1);if($i=="dev")d=$(i+1);if($i=="src")s=$(i+1)} if(v==gw&&d==dev&&s==src) found=1 }
    END { exit found ? 0 : 1 }' || problem INTEGRITY_LOST USB_DEFAULT_ROUTE "USB default route changed or missing"
printf '%s\n' "$routes" | awk -v subnet="$HOTSPOT_SUBNET" -v dev="$HOTSPOT_IF" '$1 == subnet {for(i=1;i<NF;i++) if($i=="dev"&&$(i+1)==dev)found=1} END{exit found?0:1}' || problem INTEGRITY_LOST HOTSPOT_RETURN_ROUTE "hotspot return route changed or missing"
printf '%s\n' "$routes" | awk -v gateway="$PC_GATEWAY" -v dev="$USB_IF" '{p=$1;sub(/\/32$/,"",p);if(p==gateway)for(i=1;i<NF;i++)if($i=="dev"&&$(i+1)==dev)found=1} END{exit found?0:1}' || problem INTEGRITY_LOST PC_GATEWAY_ROUTE "PC gateway route changed or missing"
printf '%s\n' "$routes" | grep -q '^unreachable default' || problem INTEGRITY_LOST FALLBACK_GUARD "terminal routing guard is missing"
rules=$("$IP_CMD" -4 rule show 2>/dev/null) || problem HEALTH_QUERY_FAILED POLICY_QUERY "cannot inspect IPv4 policy rules"
printf '%s\n' "$rules" | awk -v iface="$HOTSPOT_IF" -v subnet="$HOTSPOT_SUBNET" '
    $1 == "13000:" {f="";iif="";t="";for(i=1;i<NF;i++){if($i=="from")f=$(i+1);if($i=="iif")iif=$(i+1);if($i=="lookup")t=$(i+1)} if(f==subnet&&iif==iface&&t==17860)found=1} END{exit found?0:1}' || problem INTEGRITY_LOST HOTSPOT_POLICY "hotspot policy rule changed or missing"
printf '%s\n' "$rules" | awk -v iface="$USB_IF" -v subnet="$HOTSPOT_SUBNET" '
    $1 == "13010:" {to="";iif="";t="";for(i=1;i<NF;i++){if($i=="to")to=$(i+1);if($i=="iif")iif=$(i+1);if($i=="lookup")t=$(i+1)} if(to==subnet&&iif==iface&&t==17860)found=1} END{exit found?0:1}' || problem INTEGRITY_LOST USB_RETURN_POLICY "USB return policy changed or missing"

check_command FILTER_HOOK "$IPT_CMD" -w 2 -t filter -C FORWARD -j URT_USBRT
check_command FORWARD_USB "$IPT_CMD" -w 2 -t filter -C URT_USBRT -i "$HOTSPOT_IF" -o "$USB_IF" -s "$HOTSPOT_SUBNET" -j ACCEPT
check_command FORWARD_RETURN "$IPT_CMD" -w 2 -t filter -C URT_USBRT -i "$USB_IF" -o "$HOTSPOT_IF" -d "$HOTSPOT_SUBNET" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
check_command FORWARD_GUARD "$IPT_CMD" -w 2 -t filter -C URT_USBRT -i "$HOTSPOT_IF" -j REJECT
check_command SNAT_HOOK "$IPT_CMD" -w 2 -t nat -C POSTROUTING -j URT_USBRT_SNAT
check_command SNAT_RULE "$IPT_CMD" -w 2 -t nat -C URT_USBRT_SNAT -s "$HOTSPOT_SUBNET" -o "$USB_IF" -j MASQUERADE
check_command DNS_HOOK "$IPT_CMD" -w 2 -t nat -C PREROUTING -j URT_USBRT_DNS
check_command DNS_UDP "$IPT_CMD" -w 2 -t nat -C URT_USBRT_DNS -i "$HOTSPOT_IF" -s "$HOTSPOT_SUBNET" -d "$HOTSPOT_IP" -p udp --dport 53 -j DNAT --to-destination "$DNS_IP:53"
check_command DNS_TCP "$IPT_CMD" -w 2 -t nat -C URT_USBRT_DNS -i "$HOTSPOT_IF" -s "$HOTSPOT_SUBNET" -d "$HOTSPOT_IP" -p tcp --dport 53 -j DNAT --to-destination "$DNS_IP:53"
check_command IPV6_HOOK "$IP6_CMD" -w 2 -t filter -C FORWARD -i "$HOTSPOT_IF" -j URT_USBRT_V6
check_command IPV6_GUARD "$IP6_CMD" -w 2 -t filter -C URT_USBRT_V6 -j DROP

phone_state=$(field "$STATE_DIR/phone.config" STATE)
if [ -f "$STATE_DIR/phone-recovery" ] || [ "$phone_state" = PREPARING ] || { [ "$phone_state" != ACTIVE ] && [ -e "$STATE_DIR/phone.manifest" ]; }; then
    problem RECOVERY_REQUIRED PHONE_UNFINISHED "phone routing changes require cleanup"
fi
if [ "$phone_state" = ACTIVE ]; then
    TUN_IF=$(field "$STATE_DIR/phone.config" TUN_IF)
    VPN_IP=$(field "$STATE_DIR/phone.config" VPN_IP)
    PHONE_RETURN_IP=$(field "$STATE_DIR/phone.config" PHONE_RETURN_IP)
    valid_interface "$TUN_IF" || problem RECOVERY_REQUIRED PHONE_METADATA "phone TUN metadata is invalid"
    phone_return_addr=$("$IP_CMD" -4 -o addr show dev "$USB_IF" 2>/dev/null) || problem HEALTH_QUERY_FAILED PHONE_RETURN_ADDRESS_QUERY "cannot inspect phone return address"
    printf '%s\n' "$phone_return_addr" | awk -v target="$PHONE_RETURN_IP/32" '$4 == target { found=1 } END { exit found ? 0 : 1 }' || problem INTEGRITY_LOST PHONE_RETURN_ADDRESS "phone return address is missing"
    tun_addr=$("$IP_CMD" -4 -o addr show dev "$TUN_IF" 2>/dev/null) || problem INTEGRITY_LOST PHONE_TUN_MISSING "phone TUN interface disappeared"
    printf '%s\n' "$tun_addr" | awk -v address="$VPN_IP/32" '$4==address{found=1} END{exit found?0:1}' || problem INTEGRITY_LOST PHONE_TUN_ADDRESS "phone TUN address changed"
    phone_routes=$("$IP_CMD" -4 route show table 17861 2>/dev/null) || problem HEALTH_QUERY_FAILED PHONE_ROUTE_QUERY "cannot inspect phone routes"
    printf '%s\n' "$phone_routes" | awk -v gw="$PC_GATEWAY" -v dev="$USB_IF" -v src="$PHONE_RETURN_IP" '
        $1=="default"{v="";d="";s="";for(i=1;i<NF;i++){if($i=="via")v=$(i+1);if($i=="dev")d=$(i+1);if($i=="src")s=$(i+1)}if(v==gw&&d==dev&&s==src)found=1} END{exit found?0:1}' || problem INTEGRITY_LOST PHONE_DEFAULT_ROUTE "phone USB route changed"
    printf '%s\n' "$phone_routes" | grep -q '^unreachable default' || problem INTEGRITY_LOST PHONE_FALLBACK_GUARD "phone routing guard is missing"
    printf '%s\n' "$rules" | awk -v iface="$TUN_IF" -v address="$VPN_IP" '
        $1=="13020:"{f="";iif="";t="";for(i=1;i<NF;i++){if($i=="from")f=$(i+1);if($i=="iif")iif=$(i+1);if($i=="lookup")t=$(i+1)}sub(/\/32$/,"",f);if(f==address&&iif==iface&&t==17861)found=1} END{exit found?0:1}' || problem INTEGRITY_LOST PHONE_POLICY "phone TUN policy changed"
    accept_local=$("$SYSCTL_CMD" -n "net.ipv4.conf.$TUN_IF.accept_local" 2>/dev/null) || problem HEALTH_QUERY_FAILED PHONE_SYSCTL_QUERY "cannot inspect phone TUN settings"
    [ "$accept_local" = 1 ] || problem INTEGRITY_LOST PHONE_ACCEPT_LOCAL "phone TUN local-source setting changed"
    tun_rpf=$("$SYSCTL_CMD" -n "net.ipv4.conf.$TUN_IF.rp_filter" 2>/dev/null) || problem HEALTH_QUERY_FAILED PHONE_RPF_QUERY "cannot inspect phone source validation"
    all_rpf=$("$SYSCTL_CMD" -n net.ipv4.conf.all.rp_filter 2>/dev/null) || problem HEALTH_QUERY_FAILED GLOBAL_RPF_QUERY "cannot inspect global source validation"
    [ "$tun_rpf" = 0 ] && [ "$all_rpf" = 0 ] || problem INTEGRITY_LOST PHONE_RPF_CHANGED "phone source-validation settings changed"
    check_command PHONE_FWD_HOOK "$IPT_CMD" -w 2 -t filter -C FORWARD -i "$TUN_IF" -j URT_PHONE_FWD
    check_command PHONE_FWD_RULE "$IPT_CMD" -w 2 -t filter -C URT_PHONE_FWD -i "$TUN_IF" -o "$USB_IF" -s "$VPN_IP/32" -j ACCEPT
    check_command PHONE_FWD_GUARD "$IPT_CMD" -w 2 -t filter -C URT_PHONE_FWD -i "$TUN_IF" -j DROP
    check_command PHONE_INPUT_HOOK "$IPT_CMD" -w 2 -t filter -C INPUT -j URT_PHONE_IN
    check_command PHONE_INPUT_RULE "$IPT_CMD" -w 2 -t filter -C URT_PHONE_IN -i "$TUN_IF" -d "$VPN_IP" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
    check_command PHONE_SNAT_HOOK "$IPT_CMD" -w 2 -t nat -C POSTROUTING -j URT_PHONE_SNAT
    check_command PHONE_SNAT_RULE "$IPT_CMD" -w 2 -t nat -C URT_PHONE_SNAT -s "$VPN_IP/32" -o "$USB_IF" -j SNAT --to-source "$PHONE_RETURN_IP"
    tc_qdisc=$("$TC_CMD" qdisc show dev "$USB_IF" 2>/dev/null) || problem HEALTH_QUERY_FAILED PHONE_TC_QDISC_QUERY "cannot inspect phone return tc qdisc"
    printf '%s\n' "$tc_qdisc" | grep -q clsact || problem INTEGRITY_LOST PHONE_TC_QDISC "phone return tc clsact is missing"
    tc_ingress=$("$TC_CMD" -s filter show dev "$USB_IF" ingress pref 17861 2>/dev/null) || problem HEALTH_QUERY_FAILED PHONE_TC_FILTER_QUERY "cannot inspect phone return tc filter"
    phone_return_hex=$(printf '%s\n' "$PHONE_RETURN_IP" | awk -F. '{ printf "%02x%02x%02x%02x", $1, $2, $3, $4 }')
    printf '%s\n' "$tc_ingress" | awk -v wanted="$phone_return_hex" -v tun="$TUN_IF" '
        function finish() {
            if (owned) {
                nodes++
                if (ip && terminal && matches == 1 && destination && actions == 1 && redirected) good++
            }
        }
        /filter protocol/ {
            finish(); owned=0; terminal=0; matches=0; destination=0; actions=0; redirected=0; handle=""
            ip=($3 == "ip")
            for(i=1;i<NF;i++) if($i == "fh") handle=$(i+1)
            if (handle ~ /^[0-9a-f]+::861$/) owned=1
            if (/terminal/) terminal=1
        }
        /^[[:space:]]*match / { matches++; if ($2 == wanted "/ffffffff" && $3 == "at" && $4 == "16") destination=1 }
        /^[[:space:]]*action order / { actions++; if (index($0, "mirred (Ingress Redirect to device " tun ")")) redirected=1 }
        END { finish(); exit (nodes == 1 && good == 1) ? 0 : 1 }
    ' || problem INTEGRITY_LOST PHONE_TC_FILTER "phone return tc filter is missing or changed"
    check_command PHONE_RAW_HOOK "$IPT_CMD" -w 2 -t raw -C OUTPUT -o "$TUN_IF" -s "$VPN_IP/32" -j URT_PHONE_RAW
    check_command PHONE_RAW_RULE "$IPT_CMD" -w 2 -t raw -C URT_PHONE_RAW -o "$TUN_IF" -s "$VPN_IP/32" -j CT --notrack
fi

if [ "${URT_TEST_MODE:-0}" != 1 ] || [ "${URT_TEST_WATCHDOG_CHECK:-0}" = 1 ]; then
    record=$(cat "$STATE_DIR/watchdog.pid" 2>/dev/null)
    # Android mksh treats an unquoted | as a pattern alternative here.
    # Keep the separator literal; otherwise PID becomes empty for a live watcher.
    watchdog_pid=${record%%'|'*}; watchdog_started=${record#*'|'}
    case "$watchdog_pid" in ''|*[!0-9]*) problem INTEGRITY_LOST WATCHDOG_MISSING "root watchdog is not registered" ;; esac
    current_started=$(awk '{print $22}' "/proc/$watchdog_pid/stat" 2>/dev/null)
    [ -n "$watchdog_started" ] && [ "$current_started" = "$watchdog_started" ] || problem INTEGRITY_LOST WATCHDOG_DEAD "root watchdog stopped"
    watchdog_command=$(tr '\000' ' ' <"/proc/$watchdog_pid/cmdline" 2>/dev/null)
    case "$watchdog_command" in *urt-engine-*'.sh watch '*"$STATE_DIR"*) ;; *) problem INTEGRITY_LOST WATCHDOG_IDENTITY "root watchdog identity changed" ;; esac
    heartbeat=$(cat "$STATE_DIR/heartbeat" 2>/dev/null)
    case "$heartbeat" in ''|*[!0-9]*) problem INTEGRITY_LOST LEASE_MISSING "root watchdog lease is missing" ;; esac
    if [ "$(field "$STATE_DIR/config" CLOCK)" = uptime ]; then
        now=$(awk '{print int($1)}' /proc/uptime)
    else
        now=$(date +%s)
    fi
    [ $((now - heartbeat)) -le 60 ] || problem INTEGRITY_LOST LEASE_STALE "root watchdog lease expired"
fi
emit STATE ACTIVE
emit HEALTH CONFIG_INTACT
emit MESSAGE "network objects are intact; Internet reachability has not been verified"
