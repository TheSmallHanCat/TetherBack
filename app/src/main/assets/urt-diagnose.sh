#!/system/bin/sh
# Read-only failure snapshot for the root network engine.

umask 077
SCRIPT_PATH=$0
IP_CMD=${URT_IP_CMD:-ip}
IPTABLES_CMD=${URT_IPTABLES_CMD:-iptables}
SYSCTL_CMD=${URT_SYSCTL_CMD:-sysctl}
TC_CMD=${URT_TC_CMD:-tc}
GETPROP_CMD=${URT_GETPROP_CMD:-getprop}
QUERY_COUNT=0

clean_value() { printf '%s' "$1" | tr '\r\n' '  '; }
emit() { printf '%s=%s\n' "$1" "$(clean_value "$2")"; }
fail() { emit ERROR_CODE "$1"; emit MESSAGE "$2"; exit 1; }
is_test_mode() { [ "${URT_TEST_MODE:-0}" = 1 ]; }

cfg_file() { printf '%s/config\n' "$STATE_DIR"; }
phone_cfg_file() { printf '%s/phone.config\n' "$STATE_DIR"; }
cfg_get() { [ -f "$(cfg_file)" ] || return 1; awk -F= -v k="$1" '$1 == k { print substr($0, index($0, "=") + 1); exit }' "$(cfg_file)"; }
phone_cfg_get() { [ -f "$(phone_cfg_file)" ] || return 1; awk -F= -v k="$1" '$1 == k { print substr($0, index($0, "=") + 1); exit }' "$(phone_cfg_file)"; }

validate_state_dir() {
    STATE_DIR=$1
    case "$STATE_DIR" in /*) ;; *) fail UNSAFE_STATE_DIR "STATE_DIR must be absolute" ;; esac
    case "$STATE_DIR" in /|*/../*|*/..|*/./*|*/.) fail UNSAFE_STATE_DIR "STATE_DIR contains an unsafe path" ;; esac
    if is_test_mode; then
        case "$STATE_DIR" in /tmp/*|/data/*|/private/tmp/*|/e/*) ;; *) fail UNSAFE_STATE_DIR "test state directory is outside the test area" ;; esac
    else
        case "$STATE_DIR" in /data/user/0/*/files/runtime|/data/data/*/files/runtime) ;; *) fail UNSAFE_STATE_DIR "STATE_DIR must be APK files/runtime" ;; esac
    fi
    [ -L "$STATE_DIR" ] && fail UNSAFE_STATE_DIR "STATE_DIR must not be a symlink"
}

valid_if() {
    value=$1
    [ -n "$value" ] || return 1
    printf '%s\n' "$value" | awk 'length($0) <= 15 && $0 !~ /[^A-Za-z0-9_.-]/ { exit 0 } { exit 1 }'
}

valid_ipv4() {
    printf '%s\n' "$1" | awk -F. 'NF == 4 { for (i=1; i<=4; i++) if ($i !~ /^[0-9]+$/ || ($i+0) > 255) exit 1; exit 0 } { exit 1 }'
}

valid_subnet() {
    subnet_ip=${1%%/*}; subnet_prefix=${1##*/}
    valid_ipv4 "$subnet_ip" || return 1
    case "$subnet_prefix" in ''|*[!0-9]*) return 1 ;; esac
    [ "$subnet_prefix" -ge 0 ] 2>/dev/null && [ "$subnet_prefix" -le 32 ] 2>/dev/null
}

validate_config() {
    USB_IF=$(cfg_get USB_IF 2>/dev/null); HOTSPOT_IF=$(cfg_get HOTSPOT_IF 2>/dev/null)
    HOTSPOT_IP=$(cfg_get HOTSPOT_IP 2>/dev/null); HOTSPOT_SUBNET=$(cfg_get HOTSPOT_SUBNET 2>/dev/null)
    PHONE_IP=$(cfg_get PHONE_IP 2>/dev/null); PC_GATEWAY=$(cfg_get PC_GATEWAY 2>/dev/null); DNS_IP=$(cfg_get DNS_IP 2>/dev/null)
    valid_if "$USB_IF" && valid_if "$HOTSPOT_IF" || fail INVALID_CONFIG "stored interface name is invalid"
    valid_ipv4 "$HOTSPOT_IP" && valid_subnet "$HOTSPOT_SUBNET" && valid_ipv4 "$PHONE_IP" && valid_ipv4 "$PC_GATEWAY" && valid_ipv4 "$DNS_IP" || fail INVALID_CONFIG "stored IPv4 value is invalid"
    [ "$(cfg_get STATE 2>/dev/null)" = ACTIVE ] || return 0
    if [ "$(phone_cfg_get STATE 2>/dev/null)" = ACTIVE ]; then
        TUN_IF=$(phone_cfg_get TUN_IF 2>/dev/null); VPN_IP=$(phone_cfg_get VPN_IP 2>/dev/null)
        valid_if "$TUN_IF" && valid_ipv4 "$VPN_IP" || fail INVALID_PHONE_CONFIG "stored phone interface or IPv4 is invalid"
    else
        TUN_IF=; VPN_IP=
    fi
}

run_section() {
    section_name=$1
    shift
    QUERY_COUNT=$((QUERY_COUNT + 1))
    emit SECTION "$section_name"
    payload=$(
        {
            "$@"
            command_status=$?
            printf '__URT_DIAG_EXIT__%s\n' "$command_status"
        } 2>&1 | awk -v maximum=3800 '
            BEGIN { used=0; exit_code="UNKNOWN" }
            index($0, "__URT_DIAG_EXIT__") == 1 { exit_code=substr($0, 18); next }
            {
                line=$0
                if (used < maximum) {
                    remaining=maximum-used-6
                    if (remaining > 0) {
                        take=length(line)
                        if (take > remaining) { take=remaining; truncated=1 }
                        if (take > 0) print "DATA=" substr(line, 1, take)
                        used += take + 6
                    } else { truncated=1 }
                } else { truncated=1 }
            }
            END { print "QUERY_EXIT=" exit_code; if (truncated) print "TRUNCATED=1" }
        '
    )
    printf '%s\n' "$payload"
}

run_filtered_rules() {
    {
        "$IP_CMD" -4 rule show
        command_status=$?
        printf '__URT_DIAG_EXIT__%s\n' "$command_status"
    } | awk '
        BEGIN { exit_code=0 }
        index($0, "__URT_DIAG_EXIT__") == 1 { exit_code=substr($0, 18); next }
        $1 ~ /^[0-9]+:/ {
            priority=$1
            sub(/:.*/, "", priority)
            if ((priority + 0) < 15000) print
        }
        END { exit exit_code }
    '
}

run_filtered_hooks() {
    hook_table=$1
    hook_chain=$2
    hook_target=$3
    {
        "$IPTABLES_CMD" -w 2 -t "$hook_table" -S "$hook_chain"
        command_status=$?
        printf '__URT_DIAG_EXIT__%s\n' "$command_status"
    } | awk -v target="$hook_target" '
        BEGIN { exit_code=0 }
        index($0, "__URT_DIAG_EXIT__") == 1 { exit_code=substr($0, 18); next }
        index($0, target) { print }
        END { exit exit_code }
    '
}

watchdog_summary() {
    beat=$(cat "$STATE_DIR/heartbeat" 2>/dev/null)
    record=$(cat "$STATE_DIR/watchdog.pid" 2>/dev/null)
    printf 'watchdog_record=%s\nheartbeat=%s\n' "$record" "$beat"
    watchdog_pid=${record%%'|'*}; watchdog_start=${record#*'|'}
    if [ "$(cfg_get CLOCK 2>/dev/null)" = uptime ]; then
        now=$(awk '{print int($1)}' /proc/uptime)
    else
        now=$(date +%s)
    fi
    case "$beat" in ''|*[!0-9]*) printf 'heartbeat_age_seconds=UNKNOWN\n' ;; *) printf 'heartbeat_age_seconds=%s\n' "$((now-beat))" ;; esac
    case "$watchdog_pid" in ''|*[!0-9]*) printf 'watchdog_registered=INVALID\n'; return 1 ;; esac
    printf 'watchdog_pid=%s\nstored_start_ticks=%s\n' "$watchdog_pid" "$watchdog_start"
    if [ -r "/proc/$watchdog_pid/stat" ]; then
        printf 'actual_start_ticks=%s\n' "$(awk '{print $22}' "/proc/$watchdog_pid/stat")"
        printf 'watchdog_command='; tr '\000' ' ' <"/proc/$watchdog_pid/cmdline" | head -c 512; printf '\n'
    else
        printf 'watchdog_process=UNAVAILABLE\n'; return 1
    fi
}

usb_sysfs_summary() {
    for usb_meta in carrier operstate ifindex; do
        if [ -r "/sys/class/net/$USB_IF/$usb_meta" ]; then
            printf '%s=%s\n' "$usb_meta" "$(head -c 128 "/sys/class/net/$USB_IF/$usb_meta" 2>/dev/null)"
        else
            printf '%s=UNAVAILABLE\n' "$usb_meta"
        fi
    done
}

snmp_summary() {
    awk '/^(Ip|Icmp|Tcp|Udp):/ { print }' /proc/net/snmp 2>/dev/null
}

timing_summary() {
    if [ -r /proc/uptime ]; then
        awk '{ print "uptime_seconds=" $1 }' /proc/uptime
    else
        date '+wall_clock=%s' 2>/dev/null || printf 'wall_clock=UNAVAILABLE\n'
    fi
}

emit_skipped_section() {
    emit SECTION "$1"
    emit QUERY_EXIT SKIPPED
}

hotspot_neighbors_summary() {
    printf '%s\n' "$HOTSPOT_NEIGHBORS"
    return "$HOTSPOT_NEIGHBORS_EXIT"
}

select_hotspot_client() {
    # A local address with iif simulates a spoofed ingress packet. Use an actual
    # neighbour instead, so accept_local=0 does not turn this query into EINVAL.
    printf '%s\n' "$HOTSPOT_NEIGHBORS" | awk -v router="$HOTSPOT_IP" -v subnet="$HOTSPOT_SUBNET" '
        function ipv4(value, parts, size, i, number) {
            size=split(value, parts, ".")
            if (size != 4) return -1
            number=0
            for (i=1; i<=4; i++) {
                if (parts[i] !~ /^[0-9]+$/ || parts[i]+0 > 255) return -1
                number=number*256+parts[i]
            }
            return number
        }
        BEGIN {
            split(subnet, network, "/")
            width=2^(32-network[2])
            base=int(ipv4(network[1])/width)*width
        }
        $1 != router && /[[:space:]]lladdr[[:space:]]/ && !/(FAILED|INCOMPLETE)/ {
            address=ipv4($1)
            if (address > base && address < base+width-1) { print $1; exit }
        }
    '
}

diagnose_cmd() {
    [ "$#" = 1 ] || fail INVALID_ARGUMENTS "diagnose STATE_DIR"
    validate_state_dir "$1"
    state=$(cfg_get STATE 2>/dev/null)
    if [ "$state" != ACTIVE ]; then
        if [ -f "$STATE_DIR/recovery-required" ] || [ -s "$STATE_DIR/manifest" ] || [ -f "$STATE_DIR/phone-recovery" ] || [ -s "$STATE_DIR/phone.manifest" ] || [ "$(phone_cfg_get STATE 2>/dev/null)" = ACTIVE ] || [ "$(phone_cfg_get STATE 2>/dev/null)" = PREPARING ]; then
            emit STATE RECOVERY_REQUIRED
        else
            emit STATE IDLE
        fi
        emit SNAPSHOT READ_ONLY
        emit QUERY_COUNT 0
        emit SNAPSHOT_COMPLETE 1
        return 0
    fi
    validate_config
    HOTSPOT_NEIGHBORS=$("$IP_CMD" -4 neigh show dev "$HOTSPOT_IF" 2>&1)
    HOTSPOT_NEIGHBORS_EXIT=$?
    HOTSPOT_CLIENT_IP=
    if [ "$HOTSPOT_NEIGHBORS_EXIT" = 0 ]; then
        HOTSPOT_CLIENT_IP=$(select_hotspot_client)
    fi
    emit STATE ACTIVE
    emit SNAPSHOT READ_ONLY
    emit SECTION metadata
    emit DATA "USB_IF=$USB_IF HOTSPOT_IF=$HOTSPOT_IF HOTSPOT_IP=$HOTSPOT_IP HOTSPOT_SUBNET=$HOTSPOT_SUBNET PHONE_STATE=$(phone_cfg_get STATE 2>/dev/null) TUN_IF=$TUN_IF VPN_IP=$VPN_IP PHONE_RETURN_IP=$(phone_cfg_get PHONE_RETURN_IP 2>/dev/null) STARTED_AT=$(cfg_get STARTED_AT 2>/dev/null) MAX_RUNTIME_SECONDS=$(cfg_get MAX_RUNTIME_SECONDS 2>/dev/null) DEADLINE_UPTIME=$(cfg_get DEADLINE_UPTIME 2>/dev/null) CLOCK=$(cfg_get CLOCK 2>/dev/null) USB_MODE=$(cfg_get USB_MODE 2>/dev/null)"
    emit QUERY_EXIT 0
    run_section watchdog_and_lease watchdog_summary
    run_section ip_link_usb "$IP_CMD" -s link show dev "$USB_IF"
    run_section ip_link_hotspot "$IP_CMD" -s link show dev "$HOTSPOT_IF"
    run_section ip_addr_usb "$IP_CMD" -4 -o addr show dev "$USB_IF"
    run_section ip_addr_hotspot "$IP_CMD" -4 -o addr show dev "$HOTSPOT_IF"
    run_section ip_neigh_usb "$IP_CMD" -4 neigh show dev "$USB_IF"
    run_section ip_neigh_hotspot hotspot_neighbors_summary
    if [ -n "$TUN_IF" ] && [ -n "$VPN_IP" ]; then
        run_section route_get_dns_from_vpn "$IP_CMD" -4 route get "$DNS_IP" from "$VPN_IP" iif "$TUN_IF"
        run_section route_get_vpn_from_dns "$IP_CMD" -4 route get "$VPN_IP" from "$DNS_IP" iif "$USB_IF"
    else
        emit_skipped_section route_get_dns_from_vpn
        emit_skipped_section route_get_vpn_from_dns
    fi
    run_section routes_17860 "$IP_CMD" -4 route show table 17860
    run_section routes_17861 "$IP_CMD" -4 route show table 17861
    run_section routes_main "$IP_CMD" -4 route show table main
    if [ -n "$HOTSPOT_CLIENT_IP" ]; then
        run_section route_get_dns_from_hotspot "$IP_CMD" -4 route get "$DNS_IP" from "$HOTSPOT_CLIENT_IP" iif "$HOTSPOT_IF"
    else
        emit SECTION route_get_dns_from_hotspot
        emit DATA "SKIP_REASON=no usable hotspot client neighbour; router address is not a client source"
        emit QUERY_EXIT SKIPPED
    fi
    run_section rules_13000_13010_13020 run_filtered_rules
    run_section filter_urt_usbrt "$IPTABLES_CMD" -w 2 -t filter -nvx -L URT_USBRT
    run_section nat_usbrt_snat "$IPTABLES_CMD" -w 2 -t nat -nvx -L URT_USBRT_SNAT
    run_section nat_usbrt_dns "$IPTABLES_CMD" -w 2 -t nat -nvx -L URT_USBRT_DNS
    if [ -n "$TUN_IF" ]; then
        run_section tc_phone_return "$TC_CMD" -s filter show dev "$USB_IF" ingress pref 17861
        run_section filter_phone_fwd "$IPTABLES_CMD" -w 2 -t filter -nvx -L URT_PHONE_FWD
        run_section filter_phone_in "$IPTABLES_CMD" -w 2 -t filter -nvx -L URT_PHONE_IN
        run_section nat_phone_snat "$IPTABLES_CMD" -w 2 -t nat -nvx -L URT_PHONE_SNAT
        run_section raw_phone "$IPTABLES_CMD" -w 2 -t raw -nvx -L URT_PHONE_RAW
    else
        emit_skipped_section tc_phone_return
        emit_skipped_section filter_phone_fwd
        emit_skipped_section filter_phone_in
        emit_skipped_section nat_phone_snat
        emit_skipped_section raw_phone
    fi
    run_section hook_forward run_filtered_hooks filter FORWARD URT_USBRT
    run_section hook_prerouting run_filtered_hooks nat PREROUTING URT_USBRT_DNS
    run_section hook_postrouting run_filtered_hooks nat POSTROUTING URT_USBRT_SNAT
    if [ -n "$TUN_IF" ]; then
        run_section hook_forward_phone run_filtered_hooks filter FORWARD URT_PHONE_FWD
        run_section hook_input_phone run_filtered_hooks filter INPUT URT_PHONE_IN
        run_section hook_postrouting_phone run_filtered_hooks nat POSTROUTING URT_PHONE_SNAT
    else
        emit_skipped_section hook_forward_phone
        emit_skipped_section hook_input_phone
        emit_skipped_section hook_postrouting_phone
    fi
    run_section sysfs_usb usb_sysfs_summary
    run_section proc_net_snmp snmp_summary
    run_section android_release "$GETPROP_CMD" ro.build.version.release
    run_section android_sdk "$GETPROP_CMD" ro.build.version.sdk
    run_section usb_mode "$GETPROP_CMD" sys.usb.state
    run_section timing timing_summary
    if [ -n "$TUN_IF" ]; then
        run_section sysctl_tun_accept_local "$SYSCTL_CMD" -n "net.ipv4.conf.$TUN_IF.accept_local"
        run_section sysctl_tun_rpf "$SYSCTL_CMD" -n "net.ipv4.conf.$TUN_IF.rp_filter"
        run_section sysctl_all_rpf "$SYSCTL_CMD" -n net.ipv4.conf.all.rp_filter
    else
        emit_skipped_section sysctl_tun_accept_local
        emit_skipped_section sysctl_tun_rpf
        emit_skipped_section sysctl_all_rpf
    fi
    emit QUERY_COUNT "$QUERY_COUNT"
    emit SNAPSHOT_COMPLETE 1
}

resolve_command=${1:-}
shift 2>/dev/null || true
case "$resolve_command" in
    diagnose) diagnose_cmd "$@" ;;
    *) fail INVALID_COMMAND "supported command: diagnose STATE_DIR" ;;
esac
