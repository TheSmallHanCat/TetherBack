#!/system/bin/sh
# Invoke only through: unshare -n /system/bin/sh -s -- ORIGINAL_NET_NAMESPACE
# Input arrives on stdin. This script never changes the phone's existing namespace.
set -eu
current=$(readlink /proc/self/ns/net)
[ -n "$current" ] && [ "$current" != "$1" ] || { echo 'ERROR=namespace isolation failed'; exit 90; }
printf 'ORIGINAL_NAMESPACE=%s\nISOLATED_NAMESPACE=%s\n' "$1" "$current"
# Android creates fallback tunnel devices in every namespace. Reject physical,
# USB, cellular, Wi-Fi and any other non-default interfaces before any mutation.
links=$(ip -o link show | awk -F': ' '{ n=$2; sub(/@.*/, "", n); sub(/:.*/, "", n); print n }')
for interface in $links; do
    case "$interface" in
        lo|tunl0|gre0|gretap0|erspan0|ip_vti0|ip6_vti0|sit0|ip6tnl0|ip6gre0) ;;
        *) echo 'ERROR=unexpected interface in isolated namespace'; exit 91 ;;
    esac
done

iptables -w 5 -t nat -N URT_TEST_MIXED
iptables -w 5 -t nat -A URT_TEST_MIXED -j MASQUERADE
iptables -w 5 -t nat -A URT_TEST_MIXED -p udp --dport 53 -j DNAT --to-destination 192.168.137.1:53
set +e
mixed_error=$(iptables -w 5 -t nat -I PREROUTING 1 -j URT_TEST_MIXED 2>&1)
mixed_status=$?
set -e
printf 'MIXED_HOOK_EXIT=%s\nMIXED_HOOK_ERROR=%s\n' "$mixed_status" "$mixed_error"

iptables -w 5 -t filter -N URT_USBRT
iptables -w 5 -t nat -N URT_USBRT_SNAT
iptables -w 5 -t nat -N URT_USBRT_DNS
ip6tables -w 5 -t filter -N URT_USBRT_V6
iptables -w 5 -t filter -A URT_USBRT -i wlan2 -o rndis0 -s 10.238.212.0/24 -j ACCEPT
iptables -w 5 -t filter -A URT_USBRT -i rndis0 -o wlan2 -d 10.238.212.0/24 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
iptables -w 5 -t filter -A URT_USBRT -i wlan2 -j REJECT
iptables -w 5 -t filter -I FORWARD 1 -j URT_USBRT
iptables -w 5 -t nat -A URT_USBRT_SNAT -s 10.238.212.0/24 -o rndis0 -j MASQUERADE
iptables -w 5 -t nat -A URT_USBRT_DNS -i wlan2 -s 10.238.212.0/24 -d 10.238.212.35 -p udp --dport 53 -j DNAT --to-destination 192.168.137.1:53
iptables -w 5 -t nat -A URT_USBRT_DNS -i wlan2 -s 10.238.212.0/24 -d 10.238.212.35 -p tcp --dport 53 -j DNAT --to-destination 192.168.137.1:53
iptables -w 5 -t nat -I PREROUTING 1 -j URT_USBRT_DNS
iptables -w 5 -t nat -I POSTROUTING 1 -j URT_USBRT_SNAT
ip6tables -w 5 -t filter -A URT_USBRT_V6 -j DROP
ip6tables -w 5 -t filter -I FORWARD 1 -i wlan2 -j URT_USBRT_V6
printf 'NEW_FIREWALL_RULES=PASS\n'

# Phone-mode hooks. Names are intentionally absent real interfaces in
# this empty namespace; these checks validate kernel target/hook support only.
iptables -w 5 -t filter -N URT_PHONE_FWD
iptables -w 5 -t filter -N URT_PHONE_IN
iptables -w 5 -t nat -N URT_PHONE_SNAT
iptables -w 5 -t raw -N URT_PHONE_RAW
iptables -w 5 -t filter -A URT_PHONE_FWD -i tun0 -o rndis0 -s 10.253.253.1/32 -j ACCEPT
iptables -w 5 -t filter -A URT_PHONE_FWD -i tun0 -j DROP
iptables -w 5 -t filter -I FORWARD 1 -i tun0 -j URT_PHONE_FWD
iptables -w 5 -t filter -A URT_PHONE_IN -i rndis0 -d 10.253.253.1 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
iptables -w 5 -t filter -I INPUT 1 -j URT_PHONE_IN
iptables -w 5 -t nat -A URT_PHONE_SNAT -s 10.253.253.1/32 -o rndis0 -j SNAT --to-source 192.168.137.2
iptables -w 5 -t nat -I POSTROUTING 1 -j URT_PHONE_SNAT
iptables -w 5 -t raw -A URT_PHONE_RAW -o tun0 -s 10.253.253.1/32 -j CT --notrack
iptables -w 5 -t raw -I OUTPUT 1 -o tun0 -s 10.253.253.1/32 -j URT_PHONE_RAW
printf 'PHONE_FIREWALL_RULES=PASS\n'
# No detached children: all of these isolated tables disappear when this shell exits.
