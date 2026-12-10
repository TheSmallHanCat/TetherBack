#!/system/bin/sh
# Empty parent network namespace only. Arguments: original-ns engine health fixture dir.
original_ns=$1; engine=$2; health=$3; fixture=$4; test_root=$5; diagnose=${6:-}
current_ns=$(readlink /proc/self/ns/net)
[ -n "$current_ns" ] && [ "$current_ns" != "$original_ns" ] || exit 90
for interface in $(ip -o link show | awk -F': ' '{n=$2; sub(/@.*/, "", n); print n}'); do
    case "$interface" in
        lo|tunl0|gre0|gretap0|erspan0|ip_vti0|ip6_vti0|sit0|ip6tnl0|ip6gre0) ;;
        *) echo "UNEXPECTED_INTERFACE=$interface"; exit 91 ;;
    esac
done
printf 'PACKET_NAMESPACE=%s\n' "$current_ns"
sed '/^resolve_script$/,$d' "$engine" >"$test_root/engine-functions.sh" || exit 92
. "$test_root/engine-functions.sh"
SCRIPT_PATH=$engine; STATE_DIR=$test_root/runtime
export URT_TEST_MODE=1 URT_TEST_WATCHDOG_CHECK=1
export URT_TEST_USB_IFACES=rndis0 URT_TEST_HOTSPOT_IF=wlan2
export URT_TEST_HOTSPOT_IP=10.238.212.35 URT_TEST_HOTSPOT_SUBNET=10.238.212.0/24
export URT_TEST_MOBILE_DATA=0 URT_TEST_CELLULAR_UPSTREAM=none
export URT_TEST_TUN_IF=tun0 URT_TEST_TUN_PRESENT=1
wait_file() {
    wait_count=0
    while [ ! -f "$1" ] && [ "$wait_count" -lt 50 ]; do sleep 0.1; wait_count=$((wait_count+1)); done
    [ -f "$1" ]
}
cleanup() {
    # Match the product stop ordering: close the TUN before root rollback.
    [ -n "${relay_pid:-}" ] && kill "$relay_pid" 2>/dev/null
    [ -n "${relay_pid:-}" ] && wait "$relay_pid" 2>/dev/null
    export URT_TEST_TUN_PRESENT=0
    URT_TEST_MISSING_IFACES=""
    for test_iface in rndis0 wlan2; do
        [ -e "/sys/class/net/$test_iface" ] || URT_TEST_MISSING_IFACES="${URT_TEST_MISSING_IFACES}${URT_TEST_MISSING_IFACES:+,}$test_iface"
    done
    export URT_TEST_MISSING_IFACES
    cleanup_code=0
    if [ -f "$STATE_DIR/config" ]; then
        (stop_cmd "$STATE_DIR") >"$test_root/cleanup.log" 2>&1
        cleanup_code=$?
    fi
    for child in ${relay_pid:-} ${pc_pid:-} ${wifi_pid:-}; do kill "$child" 2>/dev/null; done
    for child in ${relay_pid:-} ${pc_pid:-} ${wifi_pid:-}; do wait "$child" 2>/dev/null; done
    return 0
}
cat >"$test_root/pc.sh" <<'PC_SCRIPT'
root=$1; original=$2; fixture=$3
touch "$root/pc-namespace-ready"
attempt=0
while [ ! -e /sys/class/net/pc0 ] && [ "$attempt" -lt 50 ]; do sleep 0.1; attempt=$((attempt+1)); done
ip link set lo up && ip link set pc0 up && ip addr add 192.168.137.1/24 dev pc0 || exit 70
touch "$root/pc-ready"
exec "$fixture" "$original" udp-server 192.168.137.1 5353
PC_SCRIPT
cat >"$test_root/wifi.sh" <<'WIFI_SCRIPT'
root=$1; original=$2; fixture=$3
touch "$root/wifi-namespace-ready"
attempt=0
while [ ! -e /sys/class/net/client0 ] && [ "$attempt" -lt 50 ]; do sleep 0.1; attempt=$((attempt+1)); done
ip link set lo up && ip link set client0 up && ip addr add 10.238.212.100/24 dev client0 || exit 71
ip route add default via 10.238.212.35 dev client0 || exit 72
touch "$root/wifi-ready"
attempt=0
while [ ! -f "$root/wifi-go" ] && [ "$attempt" -lt 300 ]; do sleep 0.1; attempt=$((attempt+1)); done
[ -f "$root/wifi-go" ] || exit 73
exec "$fixture" "$original" udp-client 10.238.212.100 192.168.137.1 5353 HOTSPOT_ECHO
WIFI_SCRIPT
unshare -n /system/bin/sh "$test_root/pc.sh" "$test_root" "$original_ns" "$fixture" >"$test_root/pc.log" 2>&1 &
pc_pid=$!
unshare -n /system/bin/sh "$test_root/wifi.sh" "$test_root" "$original_ns" "$fixture" >"$test_root/wifi.log" 2>&1 &
wifi_pid=$!
trap cleanup EXIT
wait_file "$test_root/pc-namespace-ready" && wait_file "$test_root/wifi-namespace-ready" || exit 92
ip link add rndis0 type veth peer name pc0 || exit 93
ip link set pc0 netns "$pc_pid" || exit 94
ip link add wlan2 type veth peer name client0 || exit 95
ip link set client0 netns "$wifi_pid" || exit 96
ip link set lo up; ip link set rndis0 up; ip link set wlan2 up
ip addr add 10.238.212.35/24 dev wlan2 || exit 97
wait_file "$test_root/pc-ready" && wait_file "$test_root/wifi-ready" || exit 98
"$fixture" "$original_ns" relay tun0 >"$test_root/relay.log" 2>&1 &
relay_pid=$!
attempt=0
while [ ! -e /sys/class/net/tun0 ] && [ "$attempt" -lt 50 ]; do sleep 0.1; attempt=$((attempt+1)); done
ip addr add 10.253.253.1/32 dev tun0 && ip link set tun0 up || exit 99
start_cmd "$STATE_DIR" rndis0 wlan2 192.168.137.2 192.168.137.1 192.168.137.1 600 || exit 100
trap cleanup EXIT
sed -i 's/^CLOCK=test$/CLOCK=uptime/' "$STATE_DIR/config"
phone_start_cmd "$STATE_DIR" 10.253.253.1 || exit 101
trap cleanup EXIT
# Emulate the ordinary app's first OUTPUT route into the VPN TUN. Re-injected
# TUN ingress must use the root engine's 13020 rule, then actual USB veth SNAT.
ip route add default dev tun0 table 18888 || exit 102
ip rule add pref 12000 iif lo from 10.253.253.1/32 lookup 18888 || exit 103
/system/bin/sh "$health" health "$STATE_DIR"
"$fixture" "$original_ns" udp-client 10.253.253.1 192.168.137.1 5353 PHONE_ECHO
phone_code=$?
if [ -n "$diagnose" ]; then
    /system/bin/sh "$diagnose" diagnose "$STATE_DIR" >"$test_root/snapshot.txt"
    snapshot_code=$?
    printf 'READ_ONLY_SNAPSHOT_EXIT=%s\n' "$snapshot_code"
fi
touch "$test_root/wifi-go"
wait "$wifi_pid"; wifi_code=$?
printf 'PHONE_CLIENT_EXIT=%s\nHOTSPOT_CLIENT_EXIT=%s\n' "$phone_code" "$wifi_code"
iptables -w 2 -t filter -nvx -L URT_PHONE_FWD
iptables -w 2 -t nat -nvx -L URT_PHONE_SNAT
iptables -w 2 -t nat -nvx -L URT_USBRT_SNAT
cleanup
trap - EXIT
cat "$test_root/pc.log" "$test_root/wifi.log" "$test_root/relay.log"
cat "$test_root/cleanup.log"
[ "$phone_code" = 0 ] && [ "$wifi_code" = 0 ] || exit 104
[ "$cleanup_code" = 0 ] || exit 105
echo REAL_ANDROID_PACKET_PATH=PASS
