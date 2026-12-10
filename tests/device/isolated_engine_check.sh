#!/system/bin/sh
# Run only under unshare -n. Arguments: original-netns engine health temp-dir.+# Uses synthetic interfaces and the real Android shell, ip, netfilter, watchdog.
original_ns=$1
engine=$2
health=$3
test_root=$4
current_ns=$(readlink /proc/self/ns/net)
[ -n "$current_ns" ] && [ "$current_ns" != "$original_ns" ] || exit 90
for interface in $(ip -o link show | awk -F': ' '{n=$2; sub(/@.*/, "", n); print n}'); do
    case "$interface" in
        lo|tunl0|gre0|gretap0|erspan0|ip_vti0|ip6_vti0|sit0|ip6tnl0|ip6gre0) ;;
        *) echo "UNEXPECTED_INTERFACE=$interface"; exit 91 ;;
    esac
done
printf 'ISOLATED_NAMESPACE=%s\n' "$current_ns"
sed '/^resolve_script$/,$d' "$engine" >"$test_root/engine-functions.sh" || exit 92
. "$test_root/engine-functions.sh"
SCRIPT_PATH=$engine
STATE_DIR=$test_root/runtime
export URT_TEST_MODE=1 URT_TEST_WATCHDOG_CHECK=1
export URT_TEST_USB_IFACES=rndis0 URT_TEST_HOTSPOT_IF=wlan2
export URT_TEST_HOTSPOT_IP=10.238.212.35 URT_TEST_HOTSPOT_SUBNET=10.238.212.0/24
export URT_TEST_MOBILE_DATA=0 URT_TEST_CELLULAR_UPSTREAM=none
export URT_TEST_TUN_IF=tun0 URT_TEST_TUN_PRESENT=1
for interface in rndis0 wlan2 tun0; do
    ip link add "$interface" type dummy || exit 93
    ip link set "$interface" up || exit 94
done
ip addr add 10.238.212.35/24 dev wlan2 || exit 95
ip addr add 10.253.253.1/32 dev tun0 || exit 96
start_cmd "$STATE_DIR" rndis0 wlan2 192.168.137.2 192.168.137.1 192.168.137.1 600 || exit 97
trap 'stop_cmd "$STATE_DIR" >/dev/null 2>&1' EXIT
# The fixture uses real BOOTTIME, not a fixed fake timestamp.
sed -i 's/^CLOCK=test$/CLOCK=uptime/' "$STATE_DIR/config"
phone_start_cmd "$STATE_DIR" 10.253.253.1 || exit 98
trap 'stop_cmd "$STATE_DIR" >/dev/null 2>&1' EXIT
for cycle in 1 2 3; do
    heartbeat_cmd "$STATE_DIR" >/dev/null || exit 99
    /system/bin/sh "$health" health "$STATE_DIR" || exit 100
    printf 'HEALTH_CYCLE_%s=PASS\n' "$cycle"
    [ "$cycle" = 3 ] || sleep 11
done
# Verify a genuine DOWN state is still detected after the false watchdog check
# is fixed. Test-mode link fixtures apply only to probe, not to the real health IP.
ip link set rndis0 down || exit 101
down_result=$(/system/bin/sh "$health" health "$STATE_DIR")
down_code=$?
printf '%s\n' "$down_result"
[ "$down_code" != 0 ] || exit 102
case "$down_result" in *FAILED_CHECK=USB_LINK_DOWN*) ;; *) exit 103 ;; esac
stop_cmd "$STATE_DIR" || exit 104
trap - EXIT
printf 'REAL_ANDROID_ENGINE_HEALTH=PASS\n'
