#!/system/bin/sh
# urt-engine.sh: reversible, IPv4-only USB uplink for tethered clients.
# The APK owns the runtime directory and calls this script as root.

umask 077

SCRIPT_PATH=""
IP_CMD=${URT_IP_CMD:-ip}
IPTABLES_CMD=${URT_IPTABLES_CMD:-iptables}
IP6TABLES_CMD=${URT_IP6TABLES_CMD:-ip6tables}
SYSCTL_CMD=${URT_SYSCTL_CMD:-sysctl}
TC_CMD=${URT_TC_CMD:-tc}
GETPROP_CMD=${URT_GETPROP_CMD:-getprop}
DUMPSYS_CMD=${URT_DUMPSYS_CMD:-dumpsys}
SETTINGS_CMD=${URT_SETTINGS_CMD:-settings}
WATCH_SHELL=${URT_WATCH_SHELL:-/system/bin/sh}
TABLE_ID=17860
RULE_HOTSPOT=13000
RULE_RETURN=13010
PHONE_TABLE_ID=17861
PHONE_RULE=13020
UNREACHABLE_METRIC=42760
V4_CHAIN=URT_USBRT
SNAT_CHAIN=URT_USBRT_SNAT
DNS_CHAIN=URT_USBRT_DNS
V6_CHAIN=URT_USBRT_V6
PHONE_FWD_CHAIN=URT_PHONE_FWD
PHONE_IN_CHAIN=URT_PHONE_IN
PHONE_SNAT_CHAIN=URT_PHONE_SNAT
PHONE_RAW_CHAIN=URT_PHONE_RAW
PHONE_TC_PREF=17861
PHONE_TC_NODE=861
CONFIG_NAME=config
MANIFEST_NAME=manifest
PHONE_CONFIG_NAME=phone.config
PHONE_MANIFEST_NAME=phone.manifest
HEARTBEAT_NAME=heartbeat
WATCHDOG_NAME=watchdog.pid
LOCK_NAME=lock.flock
engine_lock_held=0
RECOVERY_NAME=recovery-required
PHONE_RECOVERY_NAME=phone-recovery

resolve_script() {
    case "$0" in
        /*) SCRIPT_PATH=$0 ;;
        *) SCRIPT_PATH=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd)/$(basename -- "$0") ;;
    esac
}

clean_value() {
    printf '%s' "$1" | tr '\r\n' '  '
}

emit() {
    printf '%s=%s\n' "$1" "$(clean_value "$2")"
}

fail() {
    emit ERROR_CODE "$1"
    emit MESSAGE "$2"
    exit 1
}

is_test_mode() { [ "${URT_TEST_MODE:-0}" = 1 ]; }

boot_id() {
    if is_test_mode; then printf '%s\n' "${URT_TEST_BOOT_ID:-00000000-0000-0000-0000-000000000001}"
    else cat /proc/sys/kernel/random/boot_id 2>/dev/null; fi
}

now_epoch() {
    if is_test_mode && [ -n "${URT_TEST_NOW:-}" ]; then
        printf '%s\n' "$URT_TEST_NOW"
    else
        if [ -r /proc/uptime ]; then
            awk '{ printf "%d\n", $1 }' /proc/uptime
        else
            date +%s 2>/dev/null || printf '0\n'
        fi
    fi
}

clock_name() { is_test_mode && printf 'test\n' || printf 'uptime\n'; }

run_ip() { "$IP_CMD" "$@"; }
run_iptables() { "$IPTABLES_CMD" -w 5 "$@"; }
run_ip6tables() { "$IP6TABLES_CMD" -w 5 "$@"; }
run_sysctl() { "$SYSCTL_CMD" "$@"; }
run_tc() { "$TC_CMD" "$@"; }
run_getprop() { "$GETPROP_CMD" "$@"; }
run_dumpsys() { "$DUMPSYS_CMD" "$@"; }
run_settings() { "$SETTINGS_CMD" "$@"; }

cfg_file() { printf '%s/%s\n' "$STATE_DIR" "$CONFIG_NAME"; }
manifest_file() { printf '%s/%s\n' "$STATE_DIR" "$MANIFEST_NAME"; }
recovery_file() { printf '%s/%s\n' "$STATE_DIR" "$RECOVERY_NAME"; }
phone_cfg_file() { printf '%s/%s\n' "$STATE_DIR" "$PHONE_CONFIG_NAME"; }
phone_manifest_file() { printf '%s/%s\n' "$STATE_DIR" "$PHONE_MANIFEST_NAME"; }
phone_recovery_file() { printf '%s/%s\n' "$STATE_DIR" "$PHONE_RECOVERY_NAME"; }
manifest_target_file() { [ -n "${MANIFEST_OVERRIDE:-}" ] && printf '%s/%s\n' "$STATE_DIR" "$MANIFEST_OVERRIDE" || manifest_file; }

base_journal_present() {
    [ -f "$(manifest_file)" ] && [ -s "$(manifest_file)" ]
}

mark_recovery() {
    printf '%s\n' "$1" >"$(recovery_file)" 2>/dev/null || true
    chmod 600 -- "$(recovery_file)" 2>/dev/null || true
}

mark_phone_recovery() {
    printf '%s\n' "$1" >"$(phone_recovery_file)" 2>/dev/null || true
    chmod 600 -- "$(phone_recovery_file)" 2>/dev/null || true
}

phone_state_value() {
    phone_state=$(phone_cfg_get STATE 2>/dev/null)
    if [ "$phone_state" = PREPARING ] || [ -f "$(phone_recovery_file)" ]; then
        printf 'RECOVERY_REQUIRED\n'
    elif [ "$phone_state" = ACTIVE ]; then
        printf 'ACTIVE\n'
    elif [ -f "$(phone_manifest_file)" ]; then
        printf 'RECOVERY_REQUIRED\n'
    else
        printf 'IDLE\n'
    fi
}

write_phone_config() {
    phone_config_tmp="$STATE_DIR/.phone.config.$$"
    if file_is_symlink "$phone_config_tmp"; then fail STATE_WRITE_FAILED "temporary phone state file is a symlink"; fi
    {
        printf 'STATE=%s\n' "$1"
        printf 'STARTED_AT=%s\n' "$PHONE_STARTED_AT"
        printf 'BOOT_ID=%s\n' "$(boot_id)"
        printf 'VPN_IP=%s\n' "$VPN_IP"
        printf 'TUN_IF=%s\n' "$TUN_IF"
        printf 'USB_IF=%s\n' "$BASE_USB_IF"
        printf 'PHONE_IP=%s\n' "$BASE_PHONE_IP"
        printf 'PHONE_RETURN_IP=%s\n' "$PHONE_RETURN_IP"
        printf 'PC_GATEWAY=%s\n' "$BASE_PC_GATEWAY"
        printf 'DNS_IP=%s\n' "$BASE_DNS_IP"
    } >"$phone_config_tmp" 2>/dev/null || fail STATE_WRITE_FAILED "cannot write protected phone state"
    chmod 600 -- "$phone_config_tmp" 2>/dev/null || fail STATE_WRITE_FAILED "cannot protect phone state file"
    mv -f -- "$phone_config_tmp" "$(phone_cfg_file)" 2>/dev/null || fail STATE_WRITE_FAILED "cannot commit protected phone state"
}

cfg_get() {
    [ -f "$(cfg_file)" ] || return 1
    awk -F= -v wanted="$1" '$1 == wanted { print substr($0, index($0, "=") + 1); exit }' "$(cfg_file)"
}

phone_cfg_get() {
    [ -f "$(phone_cfg_file)" ] || return 1
    awk -F= -v wanted="$1" '$1 == wanted { print substr($0, index($0, "=") + 1); exit }' "$(phone_cfg_file)"
}

file_is_symlink() { [ -L "$1" ]; }

interface_missing() {
    missing_if=$1
    if is_test_mode; then
        case ",${URT_TEST_MISSING_IFACES:-}," in *",$missing_if,"*) return 0 ;; esac
        if [ "$missing_if" = "${URT_TEST_TUN_IF:-}" ]; then
            [ "${URT_TEST_TUN_PRESENT:-0}" != 1 ]; return $?
        fi
        case ",${URT_TEST_USB_IFACES:-},${URT_TEST_HOTSPOT_IF:-}," in *",$missing_if,"*) return 1 ;; esac
    fi
    [ ! -e "/sys/class/net/$missing_if" ]
}

interface_present() { ! interface_missing "$1"; }

validate_state_dir() {
    STATE_DIR=$1
    case "$STATE_DIR" in
        /*) ;;
        *) fail UNSAFE_STATE_DIR "STATE_DIR must be an absolute private directory" ;;
    esac
    case "$STATE_DIR" in
        /|*/../*|*/..|*/./*|*/.) fail UNSAFE_STATE_DIR "STATE_DIR contains an unsafe path" ;;
    esac
    if is_test_mode; then
        case "$STATE_DIR" in /tmp/*|/data/*|/private/tmp/*|/e/*) ;; *) fail UNSAFE_STATE_DIR "test state directory is outside the test area" ;; esac
    else
        case "$STATE_DIR" in
            /data/user/0/*/files/runtime|/data/data/*/files/runtime) ;;
            *) fail UNSAFE_STATE_DIR "STATE_DIR must be the APK files/runtime directory" ;;
        esac
    fi
    if file_is_symlink "$STATE_DIR"; then fail UNSAFE_STATE_DIR "STATE_DIR must not be a symlink"; fi
}

prepare_state_dir() {
    if [ ! -d "$STATE_DIR" ]; then
        mkdir -p -- "$STATE_DIR" 2>/dev/null || fail STATE_DIR_UNWRITABLE "cannot create private state directory"
    fi
    chmod 700 -- "$STATE_DIR" 2>/dev/null || fail STATE_DIR_UNWRITABLE "cannot protect private state directory"
    for state_file in "$(cfg_file)" "$(manifest_file)" "$(phone_cfg_file)" "$(phone_manifest_file)" "$STATE_DIR/$HEARTBEAT_NAME" "$STATE_DIR/$WATCHDOG_NAME"; do
        if file_is_symlink "$state_file"; then fail UNSAFE_STATE_DIR "state file must not be a symlink"; fi
    done
}

write_config() {
    config_tmp="$STATE_DIR/.config.$$"
    if file_is_symlink "$config_tmp"; then fail STATE_WRITE_FAILED "temporary state file is a symlink"; fi
    {
        printf 'STATE=%s\n' "$1"
        printf 'STARTED_AT=%s\n' "$STARTED_AT"
        printf 'BOOT_ID=%s\n' "$(boot_id)"
        printf 'MAX_RUNTIME_SECONDS=%s\n' "$MAX_RUNTIME_SECONDS"
        printf 'DEADLINE_UPTIME=%s\n' "$DEADLINE_UPTIME"
        printf 'CLOCK=%s\n' "$(clock_name)"
        printf 'ENGINE_SCRIPT=%s\n' "$SCRIPT_PATH"
        printf 'EXPERIMENTAL=1\n'
        printf 'USB_IF=%s\n' "$USB_IF"
        printf 'HOTSPOT_IF=%s\n' "$HOTSPOT_IF"
        printf 'HOTSPOT_IP=%s\n' "$HOTSPOT_IP"
        printf 'HOTSPOT_SUBNET=%s\n' "$HOTSPOT_SUBNET"
        printf 'PHONE_IP=%s\n' "$PHONE_IP"
        printf 'PC_GATEWAY=%s\n' "$PC_GATEWAY"
        printf 'DNS_IP=%s\n' "$DNS_IP"
        printf 'USB_IPV4=%s\n' "$USB_IPV4"
        printf 'BPF_ENABLED=%s\n' "$BPF_ENABLED"
    } >"$config_tmp" 2>/dev/null || fail STATE_WRITE_FAILED "cannot write protected state"
    chmod 600 -- "$config_tmp" 2>/dev/null || fail STATE_WRITE_FAILED "cannot protect state file"
    mv -f -- "$config_tmp" "$(cfg_file)" 2>/dev/null || fail STATE_WRITE_FAILED "cannot commit protected state"
}

write_heartbeat() {
    heartbeat_tmp="$STATE_DIR/.heartbeat.$$"
    printf '%s\n' "$(now_epoch)" >"$heartbeat_tmp" 2>/dev/null || return 1
    chmod 600 -- "$heartbeat_tmp" 2>/dev/null || return 1
    mv -f -- "$heartbeat_tmp" "$STATE_DIR/$HEARTBEAT_NAME" 2>/dev/null
}

# Serialize mutations with a kernel lock that is released when the owner exits.
lock_state() {
    lock_file="$STATE_DIR/$LOCK_NAME"
    [ ! -L "$lock_file" ] || return 1
    exec 8>>"$lock_file" || return 1
    if flock -n 0 <&8; then
        engine_lock_held=1
        return 0
    fi
    exec 8>&-
    return 1
}

unlock_state() {
    [ "$engine_lock_held" = 1 ] || return 0
    engine_lock_held=0
    exec 8>&-
}

validate_ipv4() {
    printf '%s\n' "$1" | awk -F. 'NF == 4 { for (i = 1; i <= 4; i++) if ($i !~ /^[0-9]+$/ || ($i + 0) > 255) exit 1; exit 0 } { exit 1 }'
}

private_ipv4() {
    printf '%s\n' "$1" | awk -F. 'NF == 4 { a=$1+0; b=$2+0; if (a==10 || (a==172 && b>=16 && b<=31) || (a==192 && b==168)) exit 0 } { exit 1 }'
}

subnet24() { printf '%s\n' "$1" | awk -F. '{ print $1 "." $2 "." $3 ".0/24" }'; }
prefix24() { printf '%s\n' "$1" | awk -F. '{ print $1 "." $2 "." $3 }'; }
last_octet() { printf '%s\n' "$1" | awk -F. '{ print $4 + 0 }'; }

valid_host_ipv4() {
    validate_ipv4 "$1" || return 1
    last=$(last_octet "$1")
    [ "$last" -ne 0 ] && [ "$last" -ne 255 ]
}

valid_dns_ipv4() {
    validate_ipv4 "$1" || return 1
    printf '%s\n' "$1" | awk -F. '{ a=$1+0; b=$2+0; c=$3+0; d=$4+0; if (a==0 || a==127 || a>=224 || (a==255 && b==255 && c==255 && d==255) || d==255) exit 1; exit 0 }'
}

csv_has() {
    old_ifs=$IFS
    IFS=,
    for item in $1; do [ "$item" = "$2" ] && { IFS=$old_ifs; return 0; }; done
    IFS=$old_ifs
    return 1
}

normalize_bool() {
    case "$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')" in
        1|true|yes|on|enabled) printf '1\n' ;;
        0|false|no|off|disabled) printf '0\n' ;;
        *) printf 'UNKNOWN\n' ;;
    esac
}

interface_link_state() {
    if is_test_mode; then
        case ",${URT_TEST_MISSING_IFACES:-}," in *",$1,"*) printf 'MISSING\n'; return ;; esac
        if [ "$1" = "${URT_TEST_HOTSPOT_IF:-wlan2}" ]; then
            printf '%s\n' "${URT_TEST_HOTSPOT_LINK_STATE:-UP}"
        else
            printf '%s\n' "${URT_TEST_USB_LINK_STATE:-UP}"
        fi
        return
    fi
    link_output=$(run_ip -o link show dev "$1" 2>/dev/null)
    link_code=$?
    if [ "$link_code" != 0 ]; then
        if interface_missing "$1"; then printf 'MISSING\n'; else printf 'UNKNOWN\n'; fi
        return
    fi
    if [ "$2" = usb ]; then
        case "$link_output " in *NO-CARRIER*|*' state DOWN '*) printf 'DOWN\n'; return ;; esac
    fi
    case "$link_output" in *'<UP,'*|*',UP,'*|*',UP>'*|*'<UP>'*) printf 'UP\n' ;; *) printf 'DOWN\n' ;; esac
}

detect_environment() {
    if is_test_mode; then
        USB_IFACES=${URT_TEST_USB_IFACES:-rndis0}
        HOTSPOT_IF=${URT_TEST_HOTSPOT_IF:-wlan2}
        HOTSPOT_IP=${URT_TEST_HOTSPOT_IP:-192.168.50.1}
        HOTSPOT_SUBNET=${URT_TEST_HOTSPOT_SUBNET:-192.168.50.0/24}
        HOTSPOT_CIDR=$HOTSPOT_SUBNET
        USB_IPV4=${URT_TEST_USB_IPV4:-}
        USB_MODE=${URT_TEST_USB_MODE:-ptp,adb}
        BPF_ENABLED=${URT_TEST_BPF_ENABLED:-1}
        HW_OFFLOAD_DISABLED=${URT_TEST_HW_OFFLOAD_DISABLED:-1}
        MOBILE_DATA=${URT_TEST_MOBILE_DATA:-0}
        CELLULAR_UPSTREAM=${URT_TEST_CELLULAR_UPSTREAM:-none}
        TETHERED=${URT_TEST_TETHERED:-1}
        ROOT=${URT_TEST_ROOT:-1}
        return 0
    fi
    ROOT=0
    [ "$(id -u 2>/dev/null)" = 0 ] && ROOT=1
    USB_IFACES=$(run_ip -o link show 2>/dev/null | awk -F': ' '{ n=$2; sub(/:.*/, "", n); sub(/@.*/, "", n); if (n ~ /^(rndis|usb|ncm)[A-Za-z0-9_.-]*$/) { if (out != "") out=out ","; out=out n } } END { print out }')
    # Keep only bounded, normalized records. Never capture the complete dumpsys
    # output: Android tethering dumps can exceed the shell argument limit.
    tether_summary=$(run_dumpsys tethering 2>/dev/null | awk -v usb="$USB_IFACES" '
        BEGIN { tether_count=0; bpf_count=0; current_seen=0; current_emitted=0 }
        {
            if ($0 ~ /Current upstream interface\(s\):/) {
                current_seen=1; rest=$0; sub(/^[^:]*:[[:space:]]*/, "", rest); gsub(/[\[\],]/, " ", rest)
                n=split(rest, fields, /[[:space:]]+/); current="none"
                for (i=1; i<=n; i++) if (fields[i] ~ /^(rmnet|ccmni|pdp|wwan)[A-Za-z0-9_.-]*$/) { current=fields[i]; break }
                if (!current_emitted) { print "CELL|" current; current_emitted=1 }
            }
            if (bpf_count < 4 && ($0 ~ /mIsBpfEnabled[=:]/ || $0 ~ /enableBpfOffload[=:]/)) {
                line=$0; sub(/.*(mIsBpfEnabled|enableBpfOffload)[=:][[:space:]]*/, "", line); sub(/[^A-Za-z].*$/, "", line)
                if (line == "true" || line == "false") { print "BPF|" line; bpf_count++ }
            }
            for (i=1; i<=NF-2; i++) {
                n=$i; u="," usb ","
                if (tether_count < 16 && n ~ /^[A-Za-z0-9_.-]+$/ && index(u, "," n ",") == 0 && $(i+1) == "-" && $(i+2) == "TetheredState") { print "TETHER|" n; tether_count++ }
            }
        }
        END { if (!current_seen && !current_emitted) print "CELL|UNKNOWN" }
    ')
    HOTSPOT_IF=$(printf '%s\n' "$tether_summary" | awk -F'|' '$1 == "TETHER" && $2 ~ /^(wlan|softap|ap_br_wlan|ap_br_softap)[A-Za-z0-9_.-]*$/ { print $2; exit }')
    if [ -z "$HOTSPOT_IF" ]; then HOTSPOT_IF=UNKNOWN; fi
    HOTSPOT_CIDR=$(run_ip -4 -o addr show dev "$HOTSPOT_IF" 2>/dev/null | awk '/ inet / { print $4; exit }')
    HOTSPOT_IP=${HOTSPOT_CIDR%%/*}
    HOTSPOT_PREFIX=${HOTSPOT_CIDR##*/}
    if [ "$HOTSPOT_PREFIX" = 24 ]; then HOTSPOT_SUBNET=$(subnet24 "$HOTSPOT_IP"); else HOTSPOT_SUBNET=$HOTSPOT_CIDR; fi
    USB_IPV4=$(run_ip -4 -o addr show dev "$(printf '%s' "$USB_IFACES" | cut -d, -f1)" 2>/dev/null | awk '/ inet / { split($4, a, "/"); print a[1] "/" a[2]; exit }')
    USB_MODE=$(run_getprop sys.usb.state 2>/dev/null)
    [ -z "$USB_MODE" ] && USB_MODE=$(run_getprop sys.usb.config 2>/dev/null)
    BPF_RAW=$(printf '%s\n' "$tether_summary" | awk -F'|' '$1 == "BPF" { print $2; exit }')
    [ -z "$BPF_RAW" ] && BPF_RAW=$(run_settings get global enableBpfOffload 2>/dev/null)
    BPF_ENABLED=$(normalize_bool "$BPF_RAW")
    HW_OFFLOAD_DISABLED=$(normalize_bool "$(run_settings get global tether_offload_disabled 2>/dev/null)")
    MOBILE_DATA=$(normalize_bool "$(run_settings get global mobile_data 2>/dev/null)")
    CELLULAR_UPSTREAM=$(printf '%s\n' "$tether_summary" | awk -F'|' '$1 == "CELL" { print $2; exit }')
    [ -z "$CELLULAR_UPSTREAM" ] && CELLULAR_UPSTREAM=UNKNOWN
    TETHERED=0
    if [ -n "$HOTSPOT_IF" ]; then
        TETHERED=$(printf '%s\n' "$tether_summary" | awk -F'|' -v h="$HOTSPOT_IF" '$1 == "TETHER" && $2 == h { found=1 } END { print found ? 1 : 0 }')
    fi
}

probe_cmd() {
    detect_environment
    emit ROOT "$ROOT"
    emit USB_IFACES "$USB_IFACES"
    emit HOTSPOT_IF "$HOTSPOT_IF"
    emit HOTSPOT_IP "$HOTSPOT_IP"
    emit HOTSPOT_SUBNET "$HOTSPOT_SUBNET"
    emit USB_MODE "$USB_MODE"
    emit BPF_ENABLED "$BPF_ENABLED"
    emit HW_OFFLOAD_DISABLED "$HW_OFFLOAD_DISABLED"
    emit MOBILE_DATA "$MOBILE_DATA"
    emit CELLULAR_UPSTREAM "$CELLULAR_UPSTREAM"
    emit USB_IPV4 "$USB_IPV4"
    emit TETHERED "$TETHERED"
    probe_link_states=""
    probe_saved_ifs=$IFS; IFS=,
    for probe_iface in $USB_IFACES; do
        probe_one_state=$(interface_link_state "$probe_iface" usb)
        probe_link_states="${probe_link_states}${probe_link_states:+,}$probe_iface:$probe_one_state"
    done
    IFS=$probe_saved_ifs
    emit USB_LINK_STATES "$probe_link_states"
    emit HOTSPOT_LINK_STATE "$(interface_link_state "$HOTSPOT_IF")"
    emit EXPERIMENTAL 1
    emit STATE IDLE
}

validate_start_inputs() {
    [ "$ROOT" = 1 ] || fail ROOT_REQUIRED "root is required"
    [ "$TETHERED" = 1 ] || fail HOTSPOT_NOT_TETHERED "hotspot is not in TetheredState"
    [ -n "$USB_IFACES" ] || fail USB_GADGET_MISSING "no rndis/usb/ncm interface was detected"
    case "$USB_IF" in *[!A-Za-z0-9_.-]*) fail INVALID_INTERFACE "interface names contain unsupported characters" ;; esac
    case "$REQUESTED_HOTSPOT_IF" in *[!A-Za-z0-9_.-]*) fail INVALID_INTERFACE "interface names contain unsupported characters" ;; esac
    csv_has "$USB_IFACES" "$USB_IF" || fail USB_INTERFACE_UNSUPPORTED "USB_IF is not a detected USB gadget interface"
    [ "$(interface_link_state "$USB_IF" usb)" = UP ] || fail USB_LINK_NOT_READY "USB interface is not UP; wait for the PC USB adapter before starting"
    [ "$(interface_link_state "$REQUESTED_HOTSPOT_IF")" = UP ] || fail HOTSPOT_LINK_NOT_READY "hotspot interface is not UP; enable the Wi-Fi hotspot before starting"
    [ "$HOTSPOT_IF" = "$REQUESTED_HOTSPOT_IF" ] || fail HOTSPOT_NOT_TETHERED "HOTSPOT_IF is not the detected tether interface"
    [ -n "$HOTSPOT_IP" ] && validate_ipv4 "$HOTSPOT_IP" || fail HOTSPOT_ADDRESS_MISSING "hotspot IPv4 address is unavailable"
    case "$HOTSPOT_SUBNET" in */24) ;; *) fail HOTSPOT_SUBNET_UNSUPPORTED "detected hotspot subnet is not /24" ;; esac
    [ "$HOTSPOT_SUBNET" = "$(subnet24 "$HOTSPOT_IP")" ] || fail HOTSPOT_SUBNET_UNSUPPORTED "only a /24 hotspot subnet is supported"
    valid_host_ipv4 "$PHONE_IP" && private_ipv4 "$PHONE_IP" || fail INVALID_PHONE_IP "PHONE_IP must be a private /24 host address"
    valid_host_ipv4 "$PC_GATEWAY" && private_ipv4 "$PC_GATEWAY" || fail INVALID_PC_GATEWAY "PC_GATEWAY must be a private /24 host address"
    valid_dns_ipv4 "$DNS_IP" || fail INVALID_DNS_IP "DNS_IP must be a unicast IPv4 address"
    [ "$(prefix24 "$PHONE_IP")" = "$(prefix24 "$PC_GATEWAY")" ] || fail USB_SUBNET_MISMATCH "PHONE_IP and PC_GATEWAY must share one /24"
    [ "$PHONE_IP" != "$PC_GATEWAY" ] || fail USB_ADDRESS_CONFLICT "PHONE_IP and PC_GATEWAY must differ"
    [ "$(prefix24 "$PHONE_IP")" != "$(prefix24 "$HOTSPOT_IP")" ] || fail SUBNET_OVERLAP "USB and hotspot /24 subnets overlap"
    [ "$MOBILE_DATA" = 0 ] || fail CELLULAR_UPSTREAM_ACTIVE "turn off mobile data before start"
    [ "$CELLULAR_UPSTREAM" = none ] || fail CELLULAR_UPSTREAM_ACTIVE "cellular upstream must be none before start"
}

table_conflict() {
    table_output=$(run_ip -4 route show table "$TABLE_ID" 2>/dev/null) || return 2
    [ -z "$(printf '%s' "$table_output" | tr -d '[:space:]')" ] || return 0
    return 1
}

rule_pref_conflict() {
    rule_output=$(run_ip -4 rule show 2>/dev/null) || return 2
    printf '%s\n' "$rule_output" | awk -v p="$1" '$1 ~ ("^" p ":") { found=1 } END { exit found ? 0 : 1 }'
}

final_unreachable_priority() {
    final_rules=$(run_ip -4 rule show 2>/dev/null) || return 2
    printf '%s\n' "$final_rules" | awk '$0 ~ /unreachable/ && $1 ~ /^[0-9]+:/ { sub(/:.*/, "", $1); print $1; exit }'
}

chain_exists() {
    family=$1; table=$2; chain=$3
    if [ "$family" = 4 ]; then out=$(run_iptables -t "$table" -S "$chain" 2>/dev/null); query_status=$?; else out=$(run_ip6tables -t "$table" -S "$chain" 2>/dev/null); query_status=$?; fi
    [ "$query_status" = 0 ] || { [ "$query_status" = 1 ] && return 1; return 2; }
    [ -n "$out" ]
}

preflight_conflicts() {
    table_conflict; query_status=$?; [ "$query_status" = 2 ] && fail ROUTE_QUERY_FAILED "cannot inspect routing table 17860"; [ "$query_status" = 0 ] && fail ROUTE_TABLE_CONFLICT "routing table 17860 is already in use"
    rule_pref_conflict "$RULE_HOTSPOT"; query_status=$?; [ "$query_status" = 2 ] && fail ROUTE_QUERY_FAILED "cannot inspect IPv4 policy rules"; [ "$query_status" = 0 ] && fail ROUTE_RULE_CONFLICT "routing rule priority 13000 is already in use"
    rule_pref_conflict "$RULE_RETURN"; query_status=$?; [ "$query_status" = 2 ] && fail ROUTE_QUERY_FAILED "cannot inspect IPv4 policy rules"; [ "$query_status" = 0 ] && fail ROUTE_RULE_CONFLICT "routing rule priority 13010 is already in use"
    final_priority=$(final_unreachable_priority)
    query_status=$?; [ "$query_status" = 2 ] && fail ROUTE_QUERY_FAILED "cannot inspect netd policy rules"
    if [ -n "$final_priority" ] && [ "$RULE_HOTSPOT" -ge "$final_priority" ]; then
        fail ROUTE_RULE_ORDER "cannot place hotspot rule before netd unreachable rule"
    fi
    chain_exists 4 filter "$V4_CHAIN"; query_status=$?; [ "$query_status" = 2 ] && fail FIREWALL_QUERY_FAILED "cannot inspect IPv4 filter chain"; [ "$query_status" = 0 ] && fail FIREWALL_CHAIN_CONFLICT "filter chain URT_USBRT already exists"
    chain_exists 4 nat "$SNAT_CHAIN"; query_status=$?; [ "$query_status" = 2 ] && fail FIREWALL_QUERY_FAILED "cannot inspect IPv4 source NAT chain"; [ "$query_status" = 0 ] && fail FIREWALL_CHAIN_CONFLICT "nat chain URT_USBRT_SNAT already exists"
    chain_exists 4 nat "$DNS_CHAIN"; query_status=$?; [ "$query_status" = 2 ] && fail FIREWALL_QUERY_FAILED "cannot inspect IPv4 DNS chain"; [ "$query_status" = 0 ] && fail FIREWALL_CHAIN_CONFLICT "nat chain URT_USBRT_DNS already exists"
    chain_exists 6 filter "$V6_CHAIN"; query_status=$?; [ "$query_status" = 2 ] && fail FIREWALL_QUERY_FAILED "cannot inspect IPv6 chain"; [ "$query_status" = 0 ] && fail FIREWALL_CHAIN_CONFLICT "IPv6 chain URT_USBRT_V6 already exists"
    existing_phone_addr=$(run_ip -4 -o addr show dev "$USB_IF" 2>/dev/null | grep -E " $PHONE_IP/[0-9]+([[:space:]]|$)" | head -n 1)
    if [ -n "$existing_phone_addr" ]; then
        printf '%s\n' "$existing_phone_addr" | grep -q " $PHONE_IP/24" || fail USB_ADDRESS_CONFLICT "PHONE_IP already exists with a non-/24 prefix"
    fi
}

record() {
    printf '%s' "$1" >>"$(manifest_target_file)" || return 1
    shift
    for record_arg in "$@"; do printf '|%s' "$record_arg" >>"$(manifest_target_file)" || return 1; done
    printf '\n' >>"$(manifest_target_file)"
}

plan_ipt_rule() {
    ipt_family=$1; ipt_table=$2; ipt_chain=$3
    shift 3
    # Rule arguments are generated only from validated interface/IP values and
    # fixed flags. Keeping them as one field avoids an unbounded argv parser.
    record IPT "$ipt_family" "$ipt_table" "$ipt_chain" "$*"
}
plan_ipt_chain() { record CHAIN "$1" "$2" "$3"; }
plan_ip_route() { record ROUTE "$@"; }
plan_ip_rule() { record RULE "$@"; }
plan_addr() { record ADDR "$@"; }
plan_sysctl() { record SYSCTL "$@"; }

route_has_destination() {
    route_target=$1
    awk -v target="$route_target" '
        function normalized(value) { if (value ~ /\/32$/) sub(/\/32$/, "", value); return value }
        normalized($1) == normalized(target) { found=1; exit }
        END { exit found ? 0 : 1 }
    '
}

plan_phone_rule() { record PHONE_RULE "$@"; }

ipt_delete_args() {
    delete_fam=$1; delete_table=$2; delete_chain=$3; shift 3
    # A missing owned target makes the original jump impossible. Some Android
    # iptables builds return 2 for `-C ... -j missing`, rather than rule-missing 1.
    chain_exists "$delete_fam" "$delete_table" "$delete_chain"; check_status=$?
    [ "$check_status" = 1 ] && return 0
    [ "$check_status" = 0 ] || return 1
    delete_target=
    previous_arg=
    for delete_arg in "$@"; do
        if [ "$previous_arg" = -j ]; then delete_target=$delete_arg; break; fi
        previous_arg=$delete_arg
    done
    case "$delete_target" in
        URT_PHONE_FWD|URT_PHONE_IN|URT_PHONE_SNAT|URT_PHONE_RAW|URT_USBRT|URT_USBRT_SNAT|URT_USBRT_DNS|URT_USBRT_V6)
            chain_exists "$delete_fam" "$delete_table" "$delete_target"; check_status=$?
            [ "$check_status" = 1 ] && return 0
            [ "$check_status" = 0 ] || return 1 ;;
    esac
    if [ "$delete_fam" = 4 ]; then
        run_iptables -t "$delete_table" -C "$delete_chain" "$@" >/dev/null 2>&1
        check_status=$?
        [ "$check_status" = 1 ] && return 0
        [ "$check_status" = 0 ] || return 1
        run_iptables -t "$delete_table" -D "$delete_chain" "$@" >/dev/null 2>&1
    else
        run_ip6tables -t "$delete_table" -C "$delete_chain" "$@" >/dev/null 2>&1
        check_status=$?
        [ "$check_status" = 1 ] && return 0
        [ "$check_status" = 0 ] || return 1
        run_ip6tables -t "$delete_table" -D "$delete_chain" "$@" >/dev/null 2>&1
    fi
}

# The node ID is reserved before mutation; the kernel chooses its hash-table
# prefix. Match both that ID and our complete selector/action before deletion.
phone_tc_owned_handle() {
    tc_expected_hex=$(printf '%s\n' "$1" | awk -F. '{ printf "%02x%02x%02x%02x", $1,$2,$3,$4 }')
    awk -v wanted="$tc_expected_hex" -v tun="$2" -v node="$3" -v gone="${4:-0}" '
        function finish() {
            if (!owned) return
            seen++
            if (!ip || !terminal || matches != 1 || !destination || actions != 1 || !redirected) bad=1
            result=handle
        }
        /filter protocol/ {
            finish(); owned=0; terminal=0; matches=0; destination=0; actions=0; redirected=0; handle=""
            ip=($3 == "ip")
            for(i=1;i<NF;i++) if($i == "fh") handle=$(i+1)
            if (handle ~ ("^[0-9a-f]+::" node "$")) owned=1
            if (/terminal/) terminal=1
        }
        /^[[:space:]]*match / {
            matches++
            if ($2 == wanted "/ffffffff" && $3 == "at" && $4 == "16") destination=1
        }
        /^[[:space:]]*action order / {
            actions++
            if (index($0, "mirred (Ingress Redirect to device " tun ")") ||
                (gone == 1 && index($0, "mirred (Ingress Redirect to device *)"))) redirected=1
        }
        END { finish(); if (bad || seen > 1) exit 2; if (seen == 1) print result }
    '
}

rollback_manifest() {
    manifest=$(manifest_target_file)
    [ -f "$manifest" ] || return 0
    count=$(wc -l <"$manifest" 2>/dev/null) || return 1
    cleanup_failed=0
    retry_manifest="$manifest.retry.$$"
    : >"$retry_manifest" 2>/dev/null || return 1
    chmod 600 -- "$retry_manifest" 2>/dev/null || return 1
    tc_cleanup_pending=0
    while [ "$count" -gt 0 ] 2>/dev/null; do
        line=$(sed -n "${count}p" "$manifest") || { rm -f -- "$retry_manifest"; return 1; }
        IFS='|' read -r action a b c d e f g h i j k l m <<EOF
$line
EOF
        action_ok=1
        case "$action" in
            TC_FILTER)
                if interface_missing "$a"; then :
                else
                    tc_filter_state=$(run_tc filter show dev "$a" ingress pref "$b" 2>/dev/null); query_status=$?
                    if [ "$query_status" != 0 ]; then
                        action_ok=0
                    else
                        tc_target_gone=0
                        interface_missing "$d" && tc_target_gone=1
                        tc_owned_handle=$(printf '%s\n' "$tc_filter_state" | phone_tc_owned_handle "$c" "$d" "$e" "$tc_target_gone"); query_status=$?
                        if [ "$query_status" != 0 ]; then
                            action_ok=0
                        elif [ -n "$tc_owned_handle" ]; then
                            run_tc filter del dev "$a" ingress protocol ip pref "$b" handle "$tc_owned_handle" u32 >/dev/null 2>&1 || action_ok=0
                        fi
                    fi
                fi
                [ "$action_ok" = 1 ] || tc_cleanup_pending=1 ;;
            TC_QDISC)
                if interface_missing "$a"; then :
                elif [ -n "$b" ] && ! usb_link=$(run_ip -o link show dev "$a" 2>/dev/null); then action_ok=0
                elif [ -n "$b" ] && [ "${usb_link%%:*}" != "$b" ]; then :
                else
                    qdisc_state=$(run_tc qdisc show dev "$a" 2>/dev/null); query_status=$?
                    if [ "$query_status" != 0 ]; then
                        action_ok=0
                    elif printf '%s\n' "$qdisc_state" | grep -q clsact; then
                        ingress_state=$(run_tc filter show dev "$a" ingress 2>/dev/null); ingress_status=$?
                        egress_state=$(run_tc filter show dev "$a" egress 2>/dev/null); egress_status=$?
                        if [ "$ingress_status" != 0 ] || [ "$egress_status" != 0 ]; then
                            action_ok=0
                        elif [ "$tc_cleanup_pending" = 1 ]; then
                            action_ok=0
                        elif [ -n "$(printf '%s%s' "$ingress_state" "$egress_state" | tr -d '[:space:]')" ]; then
                            :
                        else
                            run_tc qdisc del dev "$a" clsact >/dev/null 2>&1 || action_ok=0
                        fi
                    fi
                fi ;;
            ADDR)
                addr_state=$(run_ip -4 -o addr show dev "$a" 2>/dev/null); query_status=$?
                if [ "$query_status" != 0 ]; then interface_missing "$a" || action_ok=0; elif printf '%s\n' "$addr_state" | grep -Eq " $b([[:space:]]|$)"; then run_ip -4 addr del "$b" dev "$a" >/dev/null 2>&1 || action_ok=0; fi ;;
            ROUTE)
                route_state=$(run_ip -4 route show table "$c" 2>/dev/null); query_status=$?
                if [ "$query_status" != 0 ]; then action_ok=0; elif printf '%s\n' "$route_state" | route_has_destination "$a"; then run_ip -4 route del "$a" dev "$b" table "$c" >/dev/null 2>&1 || action_ok=0; fi ;;
            ROUTE_UNREACHABLE)
                route_state=$(run_ip -4 route show table "$a" 2>/dev/null); query_status=$?
                if [ "$query_status" != 0 ]; then action_ok=0; elif printf '%s\n' "$route_state" | grep -q 'unreachable default'; then run_ip -4 route del unreachable default metric "$b" table "$a" >/dev/null 2>&1 || action_ok=0; fi ;;
            RULE)
                rule_state=$(run_ip -4 rule show 2>/dev/null); query_status=$?
                if [ "$query_status" != 0 ]; then action_ok=0
                elif printf '%s\n' "$rule_state" | grep -q "^$a:"; then
                    if [ "$b" = in ]; then
                        if interface_missing "$c"; then run_ip -4 rule del pref "$a" from "$d" lookup "$e" >/dev/null 2>&1 || action_ok=0; else run_ip -4 rule del pref "$a" iif "$c" from "$d" lookup "$e" >/dev/null 2>&1 || action_ok=0; fi
                    else
                        if interface_missing "$c"; then run_ip -4 rule del pref "$a" to "$d" lookup "$e" >/dev/null 2>&1 || action_ok=0; else run_ip -4 rule del pref "$a" iif "$c" to "$d" lookup "$e" >/dev/null 2>&1 || action_ok=0; fi
                    fi
                fi ;;
            PHONE_RULE)
                rule_state=$(run_ip -4 rule show 2>/dev/null); query_status=$?
                if [ "$query_status" != 0 ]; then action_ok=0
                elif printf '%s\n' "$rule_state" | grep -q "^$a:"; then
                    run_ip -4 rule del pref "$a" from "$c" lookup "$d" >/dev/null 2>&1 || action_ok=0
                fi ;;
            IPT)
                [ -n "$d" ] && ipt_delete_args "$a" "$b" "$c" $d || action_ok=0 ;;
            CHAIN)
                if [ "$a" = 4 ]; then
                    chain_exists 4 "$b" "$c"; query_status=$?; if [ "$query_status" = 2 ]; then action_ok=0; elif [ "$query_status" = 0 ]; then run_iptables -t "$b" -X "$c" >/dev/null 2>&1 || action_ok=0; fi
                else
                    chain_exists 6 "$b" "$c"; query_status=$?; if [ "$query_status" = 2 ]; then action_ok=0; elif [ "$query_status" = 0 ]; then run_ip6tables -t "$b" -X "$c" >/dev/null 2>&1 || action_ok=0; fi
                fi ;;
            SYSCTL)
                current=$(run_sysctl -n "$a" 2>/dev/null); query_status=$?
                if [ "$query_status" != 0 ]; then
                    case "$a" in
                        net.ipv4.conf.*.accept_local|net.ipv4.conf.*.rp_filter)
                            sysctl_iface=${a#net.ipv4.conf.}; sysctl_iface=${sysctl_iface%.*}
                            case "$sysctl_iface" in all|default|'') action_ok=0 ;; *) interface_missing "$sysctl_iface" || action_ok=0 ;; esac ;;
                        *) action_ok=0 ;;
                    esac
                elif [ "$current" = "$c" ]; then run_sysctl -w "$a=$b" >/dev/null 2>&1 || action_ok=0; fi ;;
            *) action_ok=0 ;;
        esac
        if [ "$action_ok" = 0 ]; then
            cleanup_failed=1
            printf '%s\n' "$line" >>"$retry_manifest" || {
                rm -f -- "$retry_manifest" 2>/dev/null
                return 1
            }
        fi
        count=$((count - 1))
    done
    if [ "$cleanup_failed" = 0 ]; then
        rm -f -- "$retry_manifest"
        return 0
    fi
    ordered_retry="$manifest.ordered.$$"
    awk '{ lines[NR]=$0 } END { for (i=NR; i>0; i--) print lines[i] }' "$retry_manifest" >"$ordered_retry" 2>/dev/null || return 1
    chmod 600 -- "$ordered_retry" 2>/dev/null || return 1
    mv -f -- "$ordered_retry" "$manifest" 2>/dev/null || return 1
    rm -f -- "$retry_manifest" 2>/dev/null
    return 1
}

run_checked_mutation() {
    checked_kind=$1; shift
    case "$checked_kind" in
        iptables) checked_output=$(run_iptables "$@" 2>&1); checked_status=$?; checked_command="iptables -w 5 $*" ;;
        ip6tables) checked_output=$(run_ip6tables "$@" 2>&1); checked_status=$?; checked_command="ip6tables -w 5 $*" ;;
        ip) checked_output=$(run_ip "$@" 2>&1); checked_status=$?; checked_command="ip $*" ;;
        tc) checked_output=$(run_tc "$@" 2>&1); checked_status=$?; checked_command="tc $*" ;;
        sysctl) checked_output=$(run_sysctl "$@" 2>&1); checked_status=$?; checked_command="sysctl $*" ;;
        *) return 2 ;;
    esac
    if [ "$checked_status" != 0 ]; then
        FAILED_COMMAND=$checked_command
        FAILED_EXIT_CODE=$checked_status
        FAILED_STDERR=$(printf '%s' "$checked_output" | head -c 2048)
        return "$checked_status"
    fi
    return 0
}

emit_mutation_failure() {
    [ -n "${FAILED_COMMAND:-}" ] || return 0
    emit FAILED_COMMAND "$FAILED_COMMAND"
    emit FAILED_EXIT_CODE "$FAILED_EXIT_CODE"
    emit FAILED_STDERR "$FAILED_STDERR"
}

apply_iptables_rule() {
    family=$1; table=$2; chain=$3; shift 3
    if [ "$family" = 4 ]; then plan_ipt_rule 4 "$table" "$chain" "$@" || return 1; run_checked_mutation iptables -t "$table" -A "$chain" "$@"; else plan_ipt_rule 6 "$table" "$chain" "$@" || return 1; run_checked_mutation ip6tables -t "$table" -A "$chain" "$@"; fi
}

apply_iptables_insert() {
    family=$1; table=$2; chain=$3; shift 3
    if [ "$family" = 4 ]; then plan_ipt_rule 4 "$table" "$chain" "$@" || return 1; run_checked_mutation iptables -t "$table" -I "$chain" 1 "$@"; else plan_ipt_rule 6 "$table" "$chain" "$@" || return 1; run_checked_mutation ip6tables -t "$table" -I "$chain" 1 "$@"; fi
}

apply_iptables_chain() {
    family=$1; table=$2; chain=$3
    plan_ipt_chain "$family" "$table" "$chain" || return 1
    if [ "$family" = 4 ]; then run_checked_mutation iptables -t "$table" -N "$chain"; else run_checked_mutation ip6tables -t "$table" -N "$chain"; fi
}

apply_routes() {
    if ! run_ip -4 -o addr show dev "$USB_IF" 2>/dev/null | grep -q " $PHONE_IP/24"; then
        plan_addr "$USB_IF" "$PHONE_IP/24" || return 1
        run_checked_mutation ip -4 addr add "$PHONE_IP/24" dev "$USB_IF" || return 1
    fi
    plan_ip_route "$HOTSPOT_SUBNET" "$HOTSPOT_IF" "$TABLE_ID" || return 1
    run_checked_mutation ip -4 route add "$HOTSPOT_SUBNET" dev "$HOTSPOT_IF" table "$TABLE_ID" || return 1
    plan_ip_route "$PC_GATEWAY/32" "$USB_IF" "$TABLE_ID" || return 1
    run_checked_mutation ip -4 route add "$PC_GATEWAY/32" dev "$USB_IF" scope link src "$PHONE_IP" table "$TABLE_ID" || return 1
    plan_ip_route default "$USB_IF" "$TABLE_ID" || return 1
    run_checked_mutation ip -4 route add default via "$PC_GATEWAY" dev "$USB_IF" src "$PHONE_IP" metric 10 table "$TABLE_ID" || return 1
    record ROUTE_UNREACHABLE "$TABLE_ID" "$UNREACHABLE_METRIC" || return 1
    run_checked_mutation ip -4 route add unreachable default metric "$UNREACHABLE_METRIC" table "$TABLE_ID" || return 1
    plan_ip_rule "$RULE_HOTSPOT" in "$HOTSPOT_IF" "$HOTSPOT_SUBNET" "$TABLE_ID" || return 1
    run_checked_mutation ip -4 rule add pref "$RULE_HOTSPOT" iif "$HOTSPOT_IF" from "$HOTSPOT_SUBNET" lookup "$TABLE_ID" || return 1
    plan_ip_rule "$RULE_RETURN" out "$USB_IF" "$HOTSPOT_SUBNET" "$TABLE_ID" || return 1
    run_checked_mutation ip -4 rule add pref "$RULE_RETURN" iif "$USB_IF" to "$HOTSPOT_SUBNET" lookup "$TABLE_ID" || return 1
}

apply_firewall() {
    apply_iptables_chain 4 filter "$V4_CHAIN" || return 1
    apply_iptables_chain 4 nat "$SNAT_CHAIN" || return 1
    apply_iptables_chain 4 nat "$DNS_CHAIN" || return 1
    apply_iptables_chain 6 filter "$V6_CHAIN" || return 1
    apply_iptables_rule 4 filter "$V4_CHAIN" -i "$HOTSPOT_IF" -o "$USB_IF" -s "$HOTSPOT_SUBNET" -j ACCEPT || return 1
    apply_iptables_rule 4 filter "$V4_CHAIN" -i "$USB_IF" -o "$HOTSPOT_IF" -d "$HOTSPOT_SUBNET" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT || return 1
    apply_iptables_rule 4 filter "$V4_CHAIN" -i "$HOTSPOT_IF" -j REJECT || return 1
    apply_iptables_insert 4 filter FORWARD -j "$V4_CHAIN" || return 1
    apply_iptables_rule 4 nat "$SNAT_CHAIN" -s "$HOTSPOT_SUBNET" -o "$USB_IF" -j MASQUERADE || return 1
    apply_iptables_rule 4 nat "$DNS_CHAIN" -i "$HOTSPOT_IF" -s "$HOTSPOT_SUBNET" -d "$HOTSPOT_IP" -p udp --dport 53 -j DNAT --to-destination "$DNS_IP:53" || return 1
    apply_iptables_rule 4 nat "$DNS_CHAIN" -i "$HOTSPOT_IF" -s "$HOTSPOT_SUBNET" -d "$HOTSPOT_IP" -p tcp --dport 53 -j DNAT --to-destination "$DNS_IP:53" || return 1
    apply_iptables_insert 4 nat PREROUTING -j "$DNS_CHAIN" || return 1
    apply_iptables_insert 4 nat POSTROUTING -j "$SNAT_CHAIN" || return 1
    # DROP is built in; IPv6 isolation does not need a device-specific REJECT extension.
    apply_iptables_rule 6 filter "$V6_CHAIN" -j DROP || return 1
    apply_iptables_insert 6 filter FORWARD -i "$HOTSPOT_IF" -j "$V6_CHAIN" || return 1
}

apply_sysctl() {
    old_forward=$(run_sysctl -n net.ipv4.ip_forward 2>/dev/null) || return 1
    [ -n "$old_forward" ] || return 1
    [ "$old_forward" = 1 ] && return 0
    plan_sysctl net.ipv4.ip_forward "$old_forward" 1 || return 1
    run_checked_mutation sysctl -w net.ipv4.ip_forward=1
}

detect_phone_tun() {
    if is_test_mode; then
        TUN_IF=${URT_TEST_TUN_IF:-}
        [ "${URT_TEST_TUN_PRESENT:-0}" = 1 ] || return 1
        case "$TUN_IF" in tun[0-9]*) ;; *) return 1 ;; esac
        return 0
    fi
    tun_line=$(run_ip -4 -o addr show 2>/dev/null | awk -v wanted="$VPN_IP/32" '$4 == wanted && $2 ~ /^tun[0-9]+$/ { print $2; exit }')
    TUN_IF=${tun_line%%@*}
    case "$TUN_IF" in tun[0-9]*) ;; *) return 1 ;; esac
    [ -e "/sys/class/net/$TUN_IF/tun_flags" ] || return 1
}

phone_tun_present() {
    phone_tun=$(phone_cfg_get TUN_IF 2>/dev/null)
    phone_vpn=$(phone_cfg_get VPN_IP 2>/dev/null)
    if is_test_mode && [ -n "${URT_TEST_TUN_PRESENT:-}" ]; then
        [ "$URT_TEST_TUN_PRESENT" = 1 ] && return 0
        return 1
    fi
    interface_present "$phone_tun" || return 1
    run_ip -4 -o addr show dev "$phone_tun" 2>/dev/null | awk -v wanted="$phone_vpn/32" '$4 == wanted { found=1 } END { exit found ? 0 : 1 }'
}

phone_interface_has_vpn_ip() {
    if is_test_mode; then
        case ",${URT_TEST_OTHER_ADDRS:-}," in *",$VPN_IP,"*) return 0 ;; esac
        return 1
    fi
    run_ip -4 -o addr show 2>/dev/null | awk -v wanted="$VPN_IP" -v tun="$TUN_IF" '{ split($4, a, "/"); if ($2 != tun && a[1] == wanted) found=1 } END { exit found ? 0 : 1 }'
}

select_phone_return_ip() {
    phone_local_addrs=$(run_ip -4 -o addr show 2>/dev/null) || fail PHONE_RETURN_IP_QUERY_FAILED "cannot inspect local addresses for phone return IP"
    phone_neighbors=$(run_ip -4 neigh show 2>/dev/null) || fail PHONE_RETURN_IP_QUERY_FAILED "cannot inspect neighbors for phone return IP"
    phone_return_prefix=${BASE_PHONE_IP%.*}
    PHONE_RETURN_IP=$(printf '%s\n%s\n' "$phone_local_addrs" "$phone_neighbors" | awk \
        -v prefix="$phone_return_prefix" -v base="$BASE_PHONE_IP" -v gateway="$BASE_PC_GATEWAY" '
        /[[:space:]]inet[[:space:]]/ { split($4, a, "/"); used[a[1]]=1 }
        $1 ~ /^[0-9]+\./ { used[$1]=1 }
        END {
            for (octet = 3; octet <= 254; octet++) {
                candidate = prefix "." octet
                if (candidate != base && candidate != gateway && !used[candidate]) { print candidate; exit }
            }
        }')
    [ -n "$PHONE_RETURN_IP" ] || fail PHONE_RETURN_IP_EXHAUSTED "no unused USB /24 address is available for phone return traffic"
}

phone_table_conflict() {
    phone_table_output=$(run_ip -4 route show table "$PHONE_TABLE_ID" 2>/dev/null) || return 2
    [ -z "$(printf '%s' "$phone_table_output" | tr -d '[:space:]')" ] || return 0
    return 1
}

phone_tc_preflight() {
    phone_tc_qdisc=$(run_tc qdisc show dev "$BASE_USB_IF" 2>/dev/null) || fail PHONE_TC_QUERY_FAILED "cannot inspect USB tc qdisc"
    phone_tc_has_clsact=0
    case "$phone_tc_qdisc" in *clsact*) phone_tc_has_clsact=1 ;; esac
    phone_tc_ingress=
    if [ "$phone_tc_has_clsact" = 1 ]; then
        phone_tc_ingress=$(run_tc filter show dev "$BASE_USB_IF" ingress 2>/dev/null) \
            || fail PHONE_TC_QUERY_FAILED "cannot inspect USB ingress tc filters"
        printf '%s\n' "$phone_tc_ingress" | grep -Eq "(^|[[:space:]])pref[[:space:]]+$PHONE_TC_PREF([[:space:]]|$)" \
            && fail PHONE_TC_PREF_CONFLICT "tc ingress priority 17861 is already in use"
    fi
}

phone_preflight() {
    phone_table_conflict; query_status=$?; [ "$query_status" = 2 ] && fail PHONE_ROUTE_QUERY_FAILED "cannot inspect routing table 17861"; [ "$query_status" = 0 ] && fail PHONE_ROUTE_TABLE_CONFLICT "routing table 17861 is already in use"
    rule_pref_conflict "$PHONE_RULE"; query_status=$?; [ "$query_status" = 2 ] && fail PHONE_RULE_QUERY_FAILED "cannot inspect phone policy rule"; [ "$query_status" = 0 ] && fail PHONE_RULE_CONFLICT "routing rule priority 13020 is already in use"
    final_priority=$(final_unreachable_priority); query_status=$?; [ "$query_status" = 2 ] && fail PHONE_RULE_QUERY_FAILED "cannot inspect netd policy rules"
    if [ -n "$final_priority" ] && [ "$PHONE_RULE" -ge "$final_priority" ]; then fail PHONE_RULE_ORDER "cannot place phone rule before netd unreachable rule"; fi
    chain_exists 4 filter "$PHONE_FWD_CHAIN"; query_status=$?; [ "$query_status" = 2 ] && fail PHONE_FIREWALL_QUERY_FAILED "cannot inspect phone forward chain"; [ "$query_status" = 0 ] && fail PHONE_FIREWALL_CONFLICT "phone forward chain already exists"
    chain_exists 4 filter "$PHONE_IN_CHAIN"; query_status=$?; [ "$query_status" = 2 ] && fail PHONE_FIREWALL_QUERY_FAILED "cannot inspect phone input chain"; [ "$query_status" = 0 ] && fail PHONE_FIREWALL_CONFLICT "phone input chain already exists"
    chain_exists 4 nat "$PHONE_SNAT_CHAIN"; query_status=$?; [ "$query_status" = 2 ] && fail PHONE_FIREWALL_QUERY_FAILED "cannot inspect phone SNAT chain"; [ "$query_status" = 0 ] && fail PHONE_FIREWALL_CONFLICT "phone SNAT chain already exists"
    chain_exists 4 raw "$PHONE_RAW_CHAIN"; query_status=$?; [ "$query_status" = 2 ] && fail PHONE_FIREWALL_QUERY_FAILED "cannot inspect phone raw chain"; [ "$query_status" = 0 ] && fail PHONE_FIREWALL_CONFLICT "phone raw chain already exists"
    phone_tc_preflight
}

phone_apply_sysctls() {
    phone_all_rpf=$(run_sysctl -n net.ipv4.conf.all.rp_filter 2>/dev/null) || return 1
    [ "$phone_all_rpf" = 0 ] || { FAILED_COMMAND="sysctl -n net.ipv4.conf.all.rp_filter"; FAILED_EXIT_CODE=1; FAILED_STDERR="global rp_filter is nonzero; refusing phone mode"; return 1; }
    phone_sysctl_key="net.ipv4.conf.$TUN_IF.accept_local"
    phone_old=$(run_sysctl -n "$phone_sysctl_key" 2>/dev/null) || return 1
    [ -n "$phone_old" ] || return 1
    [ "$phone_old" = 1 ] || { plan_sysctl "$phone_sysctl_key" "$phone_old" 1 || return 1; run_checked_mutation sysctl -w "$phone_sysctl_key=1" || return 1; }
    phone_sysctl_key="net.ipv4.conf.$TUN_IF.rp_filter"
    phone_old=$(run_sysctl -n "$phone_sysctl_key" 2>/dev/null) || return 1
    [ -n "$phone_old" ] || return 1
    [ "$phone_old" = 0 ] || { plan_sysctl "$phone_sysctl_key" "$phone_old" 0 || return 1; run_checked_mutation sysctl -w "$phone_sysctl_key=0" || return 1; }
}

phone_apply_routes() {
    record ADDR "$BASE_USB_IF" "$PHONE_RETURN_IP/32" || return 1
    run_checked_mutation ip -4 addr add "$PHONE_RETURN_IP/32" dev "$BASE_USB_IF" || return 1
    plan_ip_route "$BASE_PC_GATEWAY/32" "$BASE_USB_IF" "$PHONE_TABLE_ID" || return 1
    run_checked_mutation ip -4 route add "$BASE_PC_GATEWAY/32" dev "$BASE_USB_IF" scope link src "$PHONE_RETURN_IP" table "$PHONE_TABLE_ID" || return 1
    plan_ip_route default "$BASE_USB_IF" "$PHONE_TABLE_ID" || return 1
    run_checked_mutation ip -4 route add default via "$BASE_PC_GATEWAY" dev "$BASE_USB_IF" src "$PHONE_RETURN_IP" metric 10 table "$PHONE_TABLE_ID" || return 1
    record ROUTE_UNREACHABLE "$PHONE_TABLE_ID" "$UNREACHABLE_METRIC" || return 1
    run_checked_mutation ip -4 route add unreachable default metric "$UNREACHABLE_METRIC" table "$PHONE_TABLE_ID" || return 1
    plan_phone_rule "$PHONE_RULE" "$TUN_IF" "$VPN_IP/32" "$PHONE_TABLE_ID" || return 1
    run_checked_mutation ip -4 rule add pref "$PHONE_RULE" iif "$TUN_IF" from "$VPN_IP/32" lookup "$PHONE_TABLE_ID" || return 1
}

phone_apply_firewall() {
    apply_iptables_chain 4 filter "$PHONE_FWD_CHAIN" || return 1
    apply_iptables_chain 4 filter "$PHONE_IN_CHAIN" || return 1
    apply_iptables_chain 4 nat "$PHONE_SNAT_CHAIN" || return 1
    apply_iptables_chain 4 raw "$PHONE_RAW_CHAIN" || return 1
    apply_iptables_rule 4 filter "$PHONE_FWD_CHAIN" -i "$TUN_IF" -o "$BASE_USB_IF" -s "$VPN_IP/32" -j ACCEPT || return 1
    apply_iptables_rule 4 filter "$PHONE_FWD_CHAIN" -i "$TUN_IF" -j DROP || return 1
    apply_iptables_insert 4 filter FORWARD -i "$TUN_IF" -j "$PHONE_FWD_CHAIN" || return 1
    apply_iptables_rule 4 filter "$PHONE_IN_CHAIN" -i "$TUN_IF" -d "$VPN_IP" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT || return 1
    apply_iptables_insert 4 filter INPUT -j "$PHONE_IN_CHAIN" || return 1
    apply_iptables_rule 4 nat "$PHONE_SNAT_CHAIN" -s "$VPN_IP/32" -o "$BASE_USB_IF" -j SNAT --to-source "$PHONE_RETURN_IP" || return 1
    apply_iptables_insert 4 nat POSTROUTING -j "$PHONE_SNAT_CHAIN" || return 1
    apply_iptables_rule 4 raw "$PHONE_RAW_CHAIN" -o "$TUN_IF" -s "$VPN_IP/32" -j CT --notrack || return 1
    apply_iptables_insert 4 raw OUTPUT -o "$TUN_IF" -s "$VPN_IP/32" -j "$PHONE_RAW_CHAIN" || return 1
}

phone_apply_tc() {
    if [ "$phone_tc_has_clsact" != 1 ]; then
        record TC_QDISC "$BASE_USB_IF" || return 1
        run_checked_mutation tc qdisc add dev "$BASE_USB_IF" clsact || return 1
    elif [ -f "$STATE_DIR/upstream/state" ]; then
        # Upstream normally stops first. The last user releases our shared clsact
        # only if the USB interface has not been replaced and no filters remain.
        shared_index=$(awk -F= -v usb="$BASE_USB_IF" '
            $1=="UPSTREAM_STATE" { active=($2=="ACTIVE") }
            $1=="USB_IF" { same=($2==usb) }
            $1=="USB_INDEX" { idx=$2 }
            $1=="CLSACT_CREATED" { owned=($2==1) }
            END { if (active && same && owned) print idx }
        ' "$STATE_DIR/upstream/state") || return 1
        if [ -n "$shared_index" ]; then record TC_QDISC "$BASE_USB_IF" "$shared_index" || return 1; fi
    fi
    record TC_FILTER "$BASE_USB_IF" "$PHONE_TC_PREF" "$PHONE_RETURN_IP" "$TUN_IF" "$PHONE_TC_NODE" || return 1
    run_checked_mutation tc filter add dev "$BASE_USB_IF" ingress protocol ip pref "$PHONE_TC_PREF" handle "::$PHONE_TC_NODE" u32 \
        match ip dst "$PHONE_RETURN_IP/32" action mirred ingress redirect dev "$TUN_IF"
}

phone_cleanup_locked() {
    phone_manifest_exists=0
    [ -f "$(phone_manifest_file)" ] && [ -s "$(phone_manifest_file)" ] && phone_manifest_exists=1
    phone_state=$(phone_cfg_get STATE 2>/dev/null)
    if { [ "$phone_state" = ACTIVE ] && [ "$phone_manifest_exists" = 0 ]; } ||
            { [ "$phone_state" = PREPARING ] && [ ! -f "$(phone_manifest_file)" ]; }; then
        mark_phone_recovery "phone rollback manifest missing or incomplete"
        return 1
    fi
    if [ "$phone_state" != ACTIVE ] && [ "$phone_state" != PREPARING ] && [ "$phone_manifest_exists" = 0 ] && [ ! -f "$(phone_recovery_file)" ]; then return 0; fi
    MANIFEST_OVERRIDE=$PHONE_MANIFEST_NAME
    rollback_manifest
    cleanup_status=$?
    unset MANIFEST_OVERRIDE
    if [ "$cleanup_status" != 0 ]; then
        mark_phone_recovery "phone cleanup incomplete"
        return 1
    fi
    rm -f -- "$(phone_cfg_file)" "$(phone_manifest_file)" "$(phone_recovery_file)" 2>/dev/null
}

phone_abort_or_recover() {
    emit_mutation_failure
    if phone_cleanup_locked; then
        fail PHONE_APPLY_FAILED "$1"
    fi
    fail RECOVERY_REQUIRED "phone rollback incomplete; run phone-stop and retry"
}

phone_start_cmd() {
    [ "$#" = 2 ] || fail INVALID_ARGUMENTS "phone-start STATE_DIR VPN_IP"
    STATE_DIR=$1; VPN_IP=$2
    validate_state_dir "$STATE_DIR"
    prepare_state_dir
    [ "$(cfg_get STATE 2>/dev/null)" = ACTIVE ] || fail PHONE_BASE_NOT_ACTIVE "base engine must be ACTIVE before phone-start"
    [ "$(phone_state_value)" = IDLE ] || fail PHONE_RECOVERY_REQUIRED "phone state exists; run phone-stop before phone-start"
    [ ! -e "$(phone_manifest_file)" ] || fail PHONE_RECOVERY_REQUIRED "phone manifest remains; run phone-stop before phone-start"
    [ ! -e "$(phone_recovery_file)" ] || fail PHONE_RECOVERY_REQUIRED "phone recovery marker remains; run phone-stop before phone-start"
    lock_state || fail ROOT_BUSY "another engine operation is in progress"
    trap 'unlock_state' EXIT
    [ "$(cfg_get STATE 2>/dev/null)" = ACTIVE ] || fail PHONE_BASE_NOT_ACTIVE "base engine changed before phone-start"
    [ "$(phone_state_value)" = IDLE ] && [ ! -e "$(phone_manifest_file)" ] && [ ! -e "$(phone_recovery_file)" ] || fail PHONE_RECOVERY_REQUIRED "phone state changed before phone-start"
    detect_environment
    [ "$ROOT" = 1 ] || fail ROOT_REQUIRED "root is required"
    [ "$MOBILE_DATA" = 0 ] || fail CELLULAR_UPSTREAM_ACTIVE "turn off mobile data before phone-start"
    [ "$CELLULAR_UPSTREAM" = none ] || fail CELLULAR_UPSTREAM_ACTIVE "cellular upstream must be none before phone-start"
    validate_ipv4 "$VPN_IP" && private_ipv4 "$VPN_IP" && valid_host_ipv4 "$VPN_IP" || fail INVALID_VPN_IP "VPN_IP must be a private IPv4 host address"
    BASE_USB_IF=$(cfg_get USB_IF); BASE_PHONE_IP=$(cfg_get PHONE_IP); BASE_PC_GATEWAY=$(cfg_get PC_GATEWAY); BASE_DNS_IP=$(cfg_get DNS_IP)
    [ "$VPN_IP" != "$BASE_PHONE_IP" ] && [ "$VPN_IP" != "$BASE_PC_GATEWAY" ] && [ "$VPN_IP" != "$HOTSPOT_IP" ] || fail VPN_ADDRESS_CONFLICT "VPN_IP conflicts with an existing interface address"
    [ "$(prefix24 "$VPN_IP")" != "$(prefix24 "$BASE_PHONE_IP")" ] && [ "$(prefix24 "$VPN_IP")" != "$(prefix24 "$HOTSPOT_IP")" ] || fail VPN_SUBNET_CONFLICT "VPN_IP subnet overlaps USB or hotspot subnet"
    detect_phone_tun || fail VPN_TUN_NOT_READY "VPN TUN with VPN_IP/32 is not ready"
    phone_interface_has_vpn_ip && fail VPN_ADDRESS_CONFLICT "VPN_IP is already assigned to an interface"
    select_phone_return_ip
    phone_preflight
    : >"$(phone_manifest_file)" 2>/dev/null || fail STATE_WRITE_FAILED "cannot create protected phone manifest"
    chmod 600 -- "$(phone_manifest_file)" 2>/dev/null || fail STATE_WRITE_FAILED "cannot protect phone manifest"
    PHONE_STARTED_AT=$(now_epoch)
    write_phone_config PREPARING
    MANIFEST_OVERRIDE=$PHONE_MANIFEST_NAME
    phone_apply_sysctls || phone_abort_or_recover "cannot configure phone TUN sysctls"
    phone_apply_routes || phone_abort_or_recover "cannot apply phone policy routes"
    phone_apply_firewall || phone_abort_or_recover "cannot apply phone firewall"
    phone_apply_tc || phone_abort_or_recover "cannot apply phone return tc filter"
    write_phone_config ACTIVE || phone_abort_or_recover "cannot commit phone active state"
    unset MANIFEST_OVERRIDE
    unlock_state
    trap - EXIT
    emit PHONE_STATE ACTIVE
    emit PHONE_TUN_IF "$TUN_IF"
    emit VPN_IP "$VPN_IP"
}

phone_stop_cmd() {
    [ "$#" = 1 ] || fail INVALID_ARGUMENTS "phone-stop STATE_DIR"
    validate_state_dir "$1"; STATE_DIR=$1
    [ -d "$STATE_DIR" ] || { emit PHONE_STATE IDLE; return 0; }
    lock_state || fail ROOT_BUSY "another engine operation is in progress"
    trap 'unlock_state' EXIT
    phone_cleanup_locked || { emit ERROR_CODE RECOVERY_REQUIRED; emit MESSAGE "phone changes could not be fully removed; retry phone-stop"; exit 1; }
    unlock_state; trap - EXIT
    emit PHONE_STATE IDLE
}

proc_start_time() {
    proc_pid=$1
    [ -r "/proc/$proc_pid/stat" ] || return 1
    awk '{ print $22 }' "/proc/$proc_pid/stat" 2>/dev/null
}

watchdog_is_owned() {
    candidate_pid=$1
    candidate_start=$2
    case "$candidate_pid" in ''|*[!0-9]*) return 1 ;; esac
    [ -n "$candidate_start" ] || return 1
    [ "$(proc_start_time "$candidate_pid")" = "$candidate_start" ] || return 1
    [ -r "/proc/$candidate_pid/cmdline" ] || return 1
    candidate_cmdline=$(tr '\000' ' ' <"/proc/$candidate_pid/cmdline" 2>/dev/null)
    watchdog_script=$(cfg_get ENGINE_SCRIPT 2>/dev/null)
    if [ -n "$watchdog_script" ]; then
        case "$candidate_cmdline" in *"$watchdog_script"*" watch "*"$STATE_DIR"*) return 0 ;; esac
    else
        watchdog_dir=$(dirname -- "$SCRIPT_PATH")
        case "$candidate_cmdline" in *"$watchdog_dir"/urt-engine-*.sh*" watch "*"$STATE_DIR"*) return 0 ;; esac
    fi
    return 1
}

kill_owned_watchdog() {
    watchdog_record=$(cat "$STATE_DIR/$WATCHDOG_NAME" 2>/dev/null)
    IFS='|' read -r watchdog_pid watchdog_start <<EOF
$watchdog_record
EOF
    if watchdog_is_owned "$watchdog_pid" "$watchdog_start"; then
        kill "$watchdog_pid" 2>/dev/null || return 1
    fi
    return 0
}

launch_watchdog() {
    (trap '' HUP; exec "$WATCH_SHELL" "$SCRIPT_PATH" watch "$STATE_DIR" 8>&- </dev/null >/dev/null 2>&1) &
    WATCHDOG_PID=$!
    WATCHDOG_START=$(proc_start_time "$WATCHDOG_PID")
    printf '%s|%s\n' "$WATCHDOG_PID" "$WATCHDOG_START" >"$STATE_DIR/$WATCHDOG_NAME" 2>/dev/null || return 1
    chmod 600 -- "$STATE_DIR/$WATCHDOG_NAME" 2>/dev/null || return 1
}

abort_start() {
    if ! rollback_manifest; then
        mark_recovery "start rollback incomplete"
        return 1
    fi
    kill_owned_watchdog || true
    rm -f -- "$(cfg_file)" "$(manifest_file)" "$STATE_DIR/$HEARTBEAT_NAME" "$STATE_DIR/$WATCHDOG_NAME" "$(recovery_file)" 2>/dev/null
    return 0
}

abort_start_or_recover() {
    emit_mutation_failure
    if abort_start; then
        fail APPLY_FAILED "$1"
    fi
    fail RECOVERY_REQUIRED "rollback incomplete; run stop and retry until STATE=IDLE"
}

calculate_deadline() {
    DEADLINE_UPTIME=$((STARTED_AT + MAX_RUNTIME_SECONDS))
    if [ -n "$REQUESTED_DEADLINE" ]; then
        [ "$REQUESTED_DEADLINE" -gt "$STARTED_AT" ] 2>/dev/null || fail DEADLINE_EXPIRED "HARD_DEADLINE_UPTIME must be in the future"
        [ "$REQUESTED_DEADLINE" -le $((STARTED_AT + 28800)) ] 2>/dev/null || fail DEADLINE_TOO_FAR "HARD_DEADLINE_UPTIME exceeds the maximum runtime window"
        if [ "$REQUESTED_DEADLINE" -lt "$DEADLINE_UPTIME" ]; then DEADLINE_UPTIME=$REQUESTED_DEADLINE; fi
    fi
}

start_cmd() {
    [ "$#" = 6 ] || [ "$#" = 7 ] || [ "$#" = 8 ] || fail INVALID_ARGUMENTS "start STATE_DIR USB_IF HOTSPOT_IF PHONE_IP PC_GATEWAY DNS_IP [MAX_RUNTIME_SECONDS] [HARD_DEADLINE_UPTIME]"
    STATE_DIR=$1; USB_IF=$2; REQUESTED_HOTSPOT_IF=$3; PHONE_IP=$4; PC_GATEWAY=$5; DNS_IP=${6:-}; MAX_RUNTIME_SECONDS=${7:-1800}; REQUESTED_DEADLINE=${8:-}
    case "$MAX_RUNTIME_SECONDS" in ''|*[!0-9]*) fail INVALID_MAX_RUNTIME "MAX_RUNTIME_SECONDS must be 60..28800 seconds" ;; esac
    [ "$MAX_RUNTIME_SECONDS" -ge 60 ] 2>/dev/null && [ "$MAX_RUNTIME_SECONDS" -le 28800 ] 2>/dev/null || fail INVALID_MAX_RUNTIME "MAX_RUNTIME_SECONDS must be 60..28800 seconds"
    if [ -n "$REQUESTED_DEADLINE" ]; then
        case "$REQUESTED_DEADLINE" in ''|*[!0-9]*) fail INVALID_DEADLINE "HARD_DEADLINE_UPTIME must be an integer uptime" ;; esac
    fi
    validate_state_dir "$STATE_DIR"
    prepare_state_dir
    existing_state=$(cfg_get STATE 2>/dev/null)
    [ "$(phone_state_value)" = IDLE ] || fail PHONE_RECOVERY_REQUIRED "phone state exists; run phone-stop before start"
    if [ -f "$(recovery_file)" ] || [ "$existing_state" = PREPARING ] || { [ "$existing_state" != ACTIVE ] && [ -s "$(manifest_file)" ]; }; then
        fail RECOVERY_REQUIRED "unfinished engine state exists; run stop before start"
    fi
    if [ "$existing_state" = ACTIVE ]; then
        base_journal_present || fail RECOVERY_REQUIRED "active session rollback manifest is missing or empty"
        [ "$(cfg_get USB_IF)" = "$USB_IF" ] && [ "$(cfg_get HOTSPOT_IF)" = "$REQUESTED_HOTSPOT_IF" ] && [ "$(cfg_get PHONE_IP)" = "$PHONE_IP" ] && [ "$(cfg_get PC_GATEWAY)" = "$PC_GATEWAY" ] && [ "$(cfg_get DNS_IP)" = "$DNS_IP" ] && [ "$(cfg_get MAX_RUNTIME_SECONDS 2>/dev/null || printf 1800)" = "$MAX_RUNTIME_SECONDS" ] || fail ALREADY_ACTIVE "a different configuration is already active"
        if [ -n "$REQUESTED_DEADLINE" ]; then
            STARTED_AT=$(cfg_get STARTED_AT)
            calculate_deadline
            [ "$(cfg_get DEADLINE_UPTIME)" = "$DEADLINE_UPTIME" ] || fail ALREADY_ACTIVE "a different deadline is already active"
        fi
        emit STATE ACTIVE; emit EXPERIMENTAL 1; emit MESSAGE "configuration already applied; verify hotspot client connectivity"; return 0
    fi
    lock_state || fail ROOT_BUSY "another engine operation is in progress"
    trap 'unlock_state' EXIT
    locked_state=$(cfg_get STATE 2>/dev/null)
    [ "$locked_state" != ACTIVE ] || fail ALREADY_ACTIVE "configuration became active before lock acquisition; check status"
    if [ "$locked_state" = PREPARING ] || [ -f "$(recovery_file)" ] || [ -s "$(manifest_file)" ] || [ "$(phone_state_value)" != IDLE ]; then
        fail RECOVERY_REQUIRED "engine state changed before lock acquisition; run stop first"
    fi
    detect_environment
    validate_start_inputs
    preflight_conflicts
    STARTED_AT=$(now_epoch)
    calculate_deadline
    : >"$(manifest_file)" 2>/dev/null || fail STATE_WRITE_FAILED "cannot create protected change manifest"
    chmod 600 -- "$(manifest_file)" 2>/dev/null || fail STATE_WRITE_FAILED "cannot protect change manifest"
    write_config PREPARING
    write_heartbeat || fail STATE_WRITE_FAILED "cannot create lease heartbeat"
    launch_watchdog || fail WATCHDOG_START_FAILED "cannot start root watchdog"
    apply_sysctl || abort_start_or_recover "cannot enable IPv4 forwarding"
    apply_routes || abort_start_or_recover "cannot apply policy routes"
    apply_firewall || abort_start_or_recover "cannot apply firewall and IPv6 isolation"
    write_config ACTIVE || abort_start_or_recover "cannot commit active state"
    unlock_state
    trap - EXIT
    emit STATE ACTIVE
    emit EXPERIMENTAL 1
    emit MESSAGE "configuration applied; end-to-end connectivity is not asserted"
}

status_cmd() {
    [ "$#" = 1 ] || fail INVALID_ARGUMENTS "status STATE_DIR"
    validate_state_dir "$1"
    STATE_DIR=$1
    state=$(cfg_get STATE 2>/dev/null)
    if [ "$state" = PREPARING ] || [ -f "$(recovery_file)" ] || { [ "$state" != ACTIVE ] && [ -s "$(manifest_file)" ]; }; then
        fail RECOVERY_REQUIRED "engine has unfinished changes; run stop and retry cleanup"
    fi
    if [ "$state" != ACTIVE ]; then
        emit STATE IDLE
        emit STARTED_AT ""
        emit MAX_RUNTIME_SECONDS ""
        emit DEADLINE_UPTIME ""
        emit HOTSPOT_IP ""
        emit HOTSPOT_SUBNET ""
        emit PHONE_STATE "$(phone_state_value)"
        emit PHONE_TUN_IF "$(phone_cfg_get TUN_IF 2>/dev/null)"
        emit VPN_IP "$(phone_cfg_get VPN_IP 2>/dev/null)"
        emit PHONE_RETURN_IP "$(phone_cfg_get PHONE_RETURN_IP 2>/dev/null)"
        case "$(phone_state_value)" in ACTIVE) fail RECOVERY_REQUIRED "phone is active while base is idle; run phone-stop" ;; RECOVERY_REQUIRED) fail RECOVERY_REQUIRED "phone state requires phone-stop cleanup" ;; esac
        return 0
    fi
    base_journal_present || fail RECOVERY_REQUIRED "active session rollback manifest is missing or empty"
    emit STATE ACTIVE
    emit STARTED_AT "$(cfg_get STARTED_AT)"
    emit MAX_RUNTIME_SECONDS "$(cfg_get MAX_RUNTIME_SECONDS 2>/dev/null || printf 1800)"
    emit DEADLINE_UPTIME "$(cfg_get DEADLINE_UPTIME 2>/dev/null)"
    emit HOTSPOT_IP "$(cfg_get HOTSPOT_IP 2>/dev/null)"
    emit HOTSPOT_SUBNET "$(cfg_get HOTSPOT_SUBNET 2>/dev/null)"
    emit CLOCK "$(cfg_get CLOCK 2>/dev/null)"
    emit EXPERIMENTAL "$(cfg_get EXPERIMENTAL)"
    emit USB_IF "$(cfg_get USB_IF)"
    emit HOTSPOT_IF "$(cfg_get HOTSPOT_IF)"
    emit PHONE_IP "$(cfg_get PHONE_IP)"
    emit PC_GATEWAY "$(cfg_get PC_GATEWAY)"
    emit DNS_IP "$(cfg_get DNS_IP)"
    emit PHONE_STATE "$(phone_state_value)"
    emit PHONE_TUN_IF "$(phone_cfg_get TUN_IF 2>/dev/null)"
    emit VPN_IP "$(phone_cfg_get VPN_IP 2>/dev/null)"
    phone_return_ip=$(phone_cfg_get PHONE_RETURN_IP 2>/dev/null)
    emit PHONE_RETURN_IP "$phone_return_ip"
    [ "$(phone_state_value)" = RECOVERY_REQUIRED ] && fail RECOVERY_REQUIRED "phone state requires phone-stop cleanup"
    if [ "$(phone_state_value)" = ACTIVE ] && ! phone_tun_present; then
        emit PHONE_STATE RECOVERY_REQUIRED
        fail PHONE_TUN_MISSING "phone TUN is no longer present; run phone-stop"
    fi
    emit MESSAGE "configuration applied; end-to-end connectivity is not asserted"
}

heartbeat_cmd() {
    [ "$#" = 1 ] || fail INVALID_ARGUMENTS "heartbeat STATE_DIR"
    validate_state_dir "$1"; STATE_DIR=$1
    [ "$(cfg_get STATE 2>/dev/null)" = ACTIVE ] || fail NOT_ACTIVE "engine is not active"
    if [ -f "$(recovery_file)" ] || [ -f "$(phone_recovery_file)" ] || ! base_journal_present; then
        fail RECOVERY_REQUIRED "session requires cleanup before renewing the lease"
    fi
    write_heartbeat || fail STATE_WRITE_FAILED "cannot update lease heartbeat"
    emit STATE ACTIVE
    emit HEARTBEAT "$(cat "$STATE_DIR/$HEARTBEAT_NAME" 2>/dev/null)"
}

stop_cmd() {
    [ "$#" = 1 ] || fail INVALID_ARGUMENTS "stop STATE_DIR"
    validate_state_dir "$1"; STATE_DIR=$1
    [ -d "$STATE_DIR" ] || { emit STATE IDLE; return 0; }
    lock_state || fail ROOT_BUSY "another engine operation is in progress"
    trap 'unlock_state' EXIT
    base_state=$(cfg_get STATE 2>/dev/null)
    if { [ "$base_state" = ACTIVE ] && ! base_journal_present; } ||
            { [ "$base_state" = PREPARING ] && [ ! -f "$(manifest_file)" ]; }; then
        mark_recovery "base rollback manifest missing or incomplete"
        fail RECOVERY_REQUIRED "session rollback manifest is missing or incomplete"
    fi
    if ! phone_cleanup_locked; then
        mark_recovery "phone cleanup incomplete during base stop"
        fail RECOVERY_REQUIRED "phone changes could not be fully removed; retry base stop"
    fi
    if [ "$base_state" != ACTIVE ] && [ "$base_state" != PREPARING ] &&
            [ ! -s "$(manifest_file)" ] && [ ! -f "$(recovery_file)" ]; then
        unlock_state; trap - EXIT; emit STATE IDLE; return 0
    fi
    rollback_manifest || { mark_recovery "stop rollback incomplete"; emit ERROR_CODE RECOVERY_REQUIRED; emit MESSAGE "owned changes could not be fully removed; retry stop"; exit 1; }
    kill_owned_watchdog || true
    rm -f -- "$(cfg_file)" "$(manifest_file)" "$STATE_DIR/$HEARTBEAT_NAME" "$STATE_DIR/$WATCHDOG_NAME" "$(recovery_file)" 2>/dev/null || {
        mark_recovery "stop metadata cleanup incomplete"
        fail RECOVERY_REQUIRED "owned state files could not be removed; retry stop"
    }
    unlock_state; trap - EXIT
    emit STATE IDLE
}

watch_cmd() {
    [ "$#" = 1 ] || exit 2
    validate_state_dir "$1"; STATE_DIR=$1
    cleanup_attempts=0
    while :; do
        state=$(cfg_get STATE 2>/dev/null)
        [ "$state" = ACTIVE ] || [ "$state" = PREPARING ] || exit 0
        now=$(now_epoch)
        started=$(cfg_get STARTED_AT 2>/dev/null)
        beat=$(cat "$STATE_DIR/$HEARTBEAT_NAME" 2>/dev/null)
        stale=0
        [ -n "$beat" ] && [ $((now - beat)) -gt 60 ] && stale=1
        [ -z "$beat" ] && stale=1
        expired=0
        deadline=$(cfg_get DEADLINE_UPTIME 2>/dev/null)
        if [ -n "$deadline" ]; then
            [ "$now" -ge "$deadline" ] && expired=1
        else
            max_runtime=$(cfg_get MAX_RUNTIME_SECONDS 2>/dev/null)
            [ -n "$max_runtime" ] || max_runtime=1800
            [ -n "$started" ] && [ $((now - started)) -ge "$max_runtime" ] && expired=1
        fi
        if [ "$stale" = 1 ] || [ "$expired" = 1 ]; then
            "$WATCH_SHELL" "$SCRIPT_PATH" stop "$STATE_DIR" >/dev/null 2>&1
            stop_status=$?
            if [ "$stop_status" = 0 ]; then exit 0; fi
            mark_recovery "watchdog stop retry $((cleanup_attempts + 1))"
            cleanup_attempts=$((cleanup_attempts + 1))
            [ "$cleanup_attempts" -ge 3 ] && exit 1
            sleep 5
            continue
        fi
        usb=$(cfg_get USB_IF 2>/dev/null)
        if is_test_mode; then present=${URT_TEST_USB_PRESENT:-1}; else run_ip link show dev "$usb" >/dev/null 2>&1 && present=1 || present=0; fi
        if [ "$present" = 0 ]; then
            # Keep the table's terminal unreachable and firewall isolation in place until recovery or lease expiry.
            : >"$STATE_DIR/.usb-missing" 2>/dev/null
        else
            rm -f -- "$STATE_DIR/.usb-missing" 2>/dev/null
        fi
        [ "${URT_WATCH_ONCE:-0}" = 1 ] && exit 0
        sleep 5
    done
}

resolve_script
command=${1:-}
shift 2>/dev/null || true
case "$command" in
    probe) [ "$#" = 1 ] || fail INVALID_ARGUMENTS "probe STATE_DIR"; validate_state_dir "$1"; probe_cmd ;;
    start) start_cmd "$@" ;;
    phone-start) phone_start_cmd "$@" ;;
    status) status_cmd "$@" ;;
    heartbeat) heartbeat_cmd "$@" ;;
    phone-stop) phone_stop_cmd "$@" ;;
    stop) stop_cmd "$@" ;;
    watch) watch_cmd "$@" ;;
    *) fail INVALID_COMMAND "supported commands: probe, start, status, heartbeat, stop, watch" ;;
esac
