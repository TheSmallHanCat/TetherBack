# Root engine protocol

TetherBack performs every network change through POSIX shell scripts that run as root. The APK copies them from `app/src/main/assets` into its private files directory under immutable, content-hashed names and invokes them with `su -c`. This document describes the command interface and the guarantees each script provides.

| Script | Purpose |
| --- | --- |
| `urt-engine.sh` | Base hotspot forwarding transaction, optional phone VPN transaction, lease watchdog |
| `urt-upstream.sh` | Optional compatibility upstream (veth link registered as an Ethernet network) |
| `urt-health.sh` | Read-only configuration health check |
| `urt-diagnose.sh` | Read-only counter and routing snapshot |
| `urt-boot-state.sh` | Previous-boot guard executed before every engine call |

## Invocation

```text
/system/bin/sh ENGINE probe STATE_DIR
/system/bin/sh ENGINE start STATE_DIR USB_IF HOTSPOT_IF PHONE_IP PC_GATEWAY DNS_IP [MAX_RUNTIME_SECONDS] [HARD_DEADLINE_UPTIME]
/system/bin/sh ENGINE status STATE_DIR
/system/bin/sh ENGINE heartbeat STATE_DIR
/system/bin/sh ENGINE stop STATE_DIR
/system/bin/sh ENGINE phone-start STATE_DIR VPN_IP
/system/bin/sh ENGINE phone-stop STATE_DIR
/system/bin/sh ENGINE watch STATE_DIR
/system/bin/sh UPSTREAM start|stop|status|health STATE_DIR [HELPER_JAR]
/system/bin/sh HEALTH health STATE_DIR
/system/bin/sh DIAGNOSE diagnose STATE_DIR
```

`STATE_DIR` must be the APK's private `files/runtime` directory. Every script prints one `KEY=value` record per line. Line breaks inside values are replaced by spaces; parse each line at the first `=` only.

A successful `start`, `status`, `heartbeat` or `stop` reports `STATE=ACTIVE` or `STATE=IDLE`. `ACTIVE` means the recorded configuration has been applied; it does not assert that a hotspot client has verified Internet access. If state is `PREPARING`, a recovery marker exists, or cleanup is incomplete, `status` exits nonzero with `ERROR_CODE=RECOVERY_REQUIRED`, so the APK never displays a false idle state. Failed network writes return `FAILED_COMMAND`, `FAILED_EXIT_CODE` and bounded `FAILED_STDERR` before rollback is attempted; these describe the original failure even when cleanup also fails.

## Boot guard

The APK prefixes mutation commands with `urt-boot-state.sh reconcile STATE_DIR` and status, health, diagnostic and heartbeat queries with `urt-boot-state.sh check STATE_DIR`. Base, phone and upstream state record the kernel `BOOT_ID`. When the runtime belongs to a previous boot, `reconcile` archives the complete runtime directory to a protected location and creates an empty one. Old network, sysctl and PID records are never replayed. `check` reports `PREVIOUS_BOOT_STATE` without archiving, except when the only remaining record is an idle upstream. `reconcile` still archives that record before the next mutation. Direct command-line callers must run this guard before acting on persisted state.

## Probe and preconditions

`probe` and `status` do not change network state. `probe` reports `ROOT`, comma-separated `USB_IFACES`, `USB_LINK_STATES` (for example `rndis0:UP`), `HOTSPOT_IF`, `HOTSPOT_IP`, `HOTSPOT_SUBNET`, `HOTSPOT_LINK_STATE`, `USB_MODE`, `BPF_ENABLED`, `HW_OFFLOAD_DISABLED`, `MOBILE_DATA`, `CELLULAR_UPSTREAM`, `USB_IPV4` and `TETHERED`. Link states are `UP`, `DOWN`, `MISSING` or `UNKNOWN`. The probe reads `ip`, `dumpsys tethering`, `getprop` and the relevant settings; it never switches USB functions, the hotspot, mobile data, BPF or hardware offload.

`start` accepts `/24` IPv4 only. `PHONE_IP` and `PC_GATEWAY` must be different RFC 1918 host addresses in the same `/24`, and that subnet must not overlap the hotspot subnet. `USB_IF` must be a detected `rndis*`, `usb*` or `ncm*` interface and `HOTSPOT_IF` a Wi-Fi interface in `TetheredState`; both links must be `UP`. `DNS_IP` must be a unicast IPv4 address. Start is refused while mobile data is enabled or the tethering upstream is cellular (`rmnet*`, `ccmni*`, `pdp*`, `wwan*`) or cannot be parsed.

## Base transaction

The engine reserves routing table `17860` and rule priorities `13000`/`13010` after checking for conflicts and for netd's final unreachable rule. It preserves the local rule, installs a hotspot ingress rule and a USB return rule, adds hotspot and USB routes, a USB default route and a high-metric `unreachable default`. The phone address is added only when the exact `/24` address is absent.

Filtering uses `URT_USBRT` for hotspot-to-USB traffic, established return traffic and rejection of other hotspot forwarding. Source NAT uses `URT_USBRT_SNAT` (MASQUERADE, attached to POSTROUTING only) and DNS uses `URT_USBRT_DNS` (UDP/TCP 53 DNAT to `DNS_IP:53`, attached to PREROUTING only); MASQUERADE and DNAT require separate chains because of their hook restrictions. `URT_USBRT_V6` drops hotspot IPv6 forwarding. No system chain is flushed, no default policy is changed, and BPF or hardware offload is never disabled.

### Change manifest

Every inverse operation is written to a protected manifest before the corresponding network write. The manifest is a list of fixed action types; it is parsed, never `source`d or evaluated. `stop` removes only the objects listed in it, in reverse order. A sysctl is restored only when its current value still equals the value the engine wrote. If a cleanup step fails, only the failed entries are kept, in their original order, a recovery marker is written and `RECOVERY_REQUIRED` is returned so that a later `stop` can retry.

### Locking

Mutations, the watchdog and phone operations are serialized by a kernel `flock` on `STATE_DIR/lock.flock`, which is released automatically when the owning process exits. A competing mutation returns `ROOT_BUSY`.

### Lease and watchdog

Before the first network write, `start` creates the `PREPARING` state, an empty manifest, a lease heartbeat and a single watchdog using the resolved absolute script path. The watchdog record includes the `/proc/PID/stat` start time, and `stop` verifies it together with the script path, the `watch` verb and the state directory before signalling. Because packaged scripts use content-hashed file names, an APK upgrade does not replace the executable of a running watchdog.

`MAX_RUNTIME_SECONDS` accepts 60–28800 and defaults to 1800. Timestamps use `/proc/uptime` (CLOCK_BOOTTIME, including suspend) and are recorded as `CLOCK=uptime`. The APK offers 1800, 7200 and 28800 seconds and also sends its original session deadline as `HARD_DEADLINE_UPTIME`. After preflight, the engine rejects an expired deadline or one beyond now + 28800 and stores `DEADLINE_UPTIME=min(STARTED_AT + MAX_RUNTIME_SECONDS, HARD_DEADLINE_UPTIME)`. Reconnection never extends the session.

The APK calls `heartbeat` every 10 seconds. Renewal requires a nonempty base manifest and no base or phone recovery markers. `watch` checks every five seconds and starts cleanup when the heartbeat is older than 60 seconds or the deadline is reached. While the USB link is missing, the terminal unreachable route and firewall isolation remain in place until cleanup. A repeated start with a hard deadline compares the effective deadline calculated from the original `STARTED_AT`. A conflicting deadline is refused, and an active phone transaction must be stopped before a new base start. `stop` is idempotent after cleanup.

## Phone VPN transaction

The service obtains `VpnService` consent and creates an IPv4 `/32` TUN address outside the USB and hotspot networks, then calls `phone-start`. The engine requires an active base session, mobile data strictly off, no cellular tethering upstream, exactly one matching TUN interface, global `all.rp_filter=0` and no conflicts with its private objects. Global `rp_filter` is never changed.

Private objects are table `17861`, rule priority `13020` and chains `URT_PHONE_FWD`, `URT_PHONE_IN`, `URT_PHONE_SNAT` and `URT_PHONE_RAW`. The rule selects `iif TUN from VPN_IP/32`; the table routes through USB with a terminal unreachable default. The TUN interface receives `accept_local=1` and `rp_filter=0`, both journalled. Forwarding accepts only TUN traffic from `VPN_IP` to USB.

The APK reads each outgoing TUN packet and writes it back as an ingress packet. A raw OUTPUT rule (`-o TUN -s VPN_IP/32 -j CT --notrack`) prevents an initial null-SNAT conntrack binding, so the reinjected packet is tracked and translated on its USB leg. Phone traffic is translated to a separate USB `/32` return address (`PHONE_RETURN_IP`, normally `.3` with the default `.1`/`.2` configuration). A TC ingress filter at priority `17861` matches only that destination and redirects it to TUN ingress; reverse NAT restores `VPN_IP` and INPUT accepts established return traffic from TUN. This satisfies Android's ingress-interface check for VPN addresses. Hotspot traffic keeps the original USB address and is not affected by this filter.

The phone manifest owns the extra address and the TC filter (node `::861` under priority `17861`). Cleanup checks the full selector and action and deletes only that node; a mirred target displayed as `*` is accepted only after confirming that the original TUN interface no longer exists. A pre-existing `clsact` qdisc is preserved; one created by the transaction is removed only when no other filter uses it. The kernel must support `u32` and `mirred` ingress redirect.

Phone state is stored in `phone.config`, `phone.manifest` and `phone-recovery`. `phone-start` and `phone-stop` respond with `PHONE_STATE=ACTIVE|IDLE`. A phone recovery marker takes precedence over `ACTIVE`, so leftover phone objects are never hidden by a base `IDLE`. Base `stop` and the watchdog clean the phone manifest first, then the base manifest. TUN-specific sysctls are treated as removed only after the interface is confirmed absent; a query failure keeps the recovery record.

## Compatibility upstream

`urt-upstream.sh` creates a dedicated veth pair, routes it through the real USB gateway and starts the helper in `upstream-agent/` through `app_process`. The helper registers the link with the system as an Ethernet network with Internet capability, which the VPN then uses as its underlying network. The veth subnet is chosen from `172.29.253.0/30`, `172.29.254.0/30`, `172.30.253.0/30` and `172.30.254.0/30`, skipping any candidate that overlaps an existing address or route. Upstream state lives in `STATE_DIR/upstream` and is reported as `UPSTREAM_STATE=ACTIVE|IDLE|RECOVERY_REQUIRED`. Policy rules are removed only when exactly one rule at the reserved priority matches the recorded selector. The base `stop`, `status`, `health` and `diagnose` commands invoke the corresponding upstream command, so a single base `stop` removes all components.

The upstream creates a USB `clsact` qdisc if needed. When the phone shares it, both cleanup paths check for remaining filters before removing it on the original USB interface. A pre-existing qdisc is preserved. A failed route or USB address query during cleanup leaves `UPSTREAM_STATE=RECOVERY_REQUIRED` so `stop` can retry.

## Health check

`urt-health.sh` never installs, removes or repairs network objects. It verifies interfaces and addresses, forwarding, exact routes and rules, firewall rules and hooks (`-C`), watchdog identity and heartbeat age. In phone mode it also checks the TUN address, sysctls, table and rule, and the INPUT, FORWARD, SNAT and raw NOTRACK rules. A healthy result is `STATE=ACTIVE` and `HEALTH=CONFIG_INTACT`, together with an explicit note that Internet reachability has not been verified. Missing configuration, a temporarily absent interface, query errors and unfinished cleanup are reported separately through `FAILED_CHECK` and error fields.

USB `NO-CARRIER` or `state DOWN` takes precedence over the administrative `UP` flag. The service verifies the base configuration before attempting an upstream-only repair, even if the upstream watchdog has already stopped. Upstream checks cover both policy rules, both routing tables, USB and veth addresses, firewall rules and hooks, and the TC redirect. A failed network query returns `HEALTH_QUERY_FAILED`. A missing upstream object returns `INTEGRITY_LOST`.

The service keeps `RECONNECTING`/`RECOVERING` while checks are unresolved and allows at most three attempts per rolling ten minutes, with 5/15/30-second backoff and up to two minutes of waiting for interfaces. A full repair closes the TUN interface and completes the owned root cleanup before restarting. An upstream-only repair keeps the TUN running and updates its underlying network. A failed cleanup ends automatic retries. The phone-mode DNS probe is diagnostic only and never triggers a repair. `ROOT_BUSY` from `status` indicates contention and does not trigger a repair either.

## Diagnostics

`urt-diagnose.sh` produces a read-only counter and routing snapshot. It never starts, stops, clears counters or changes rules. The APK bounds the call to three seconds and keeps partial output on timeout. Failures of individual queries are reported per section as `QUERY_EXIT` with stderr. Diagnostic logs stay in the APK's private storage; they may contain local IP addresses, interface names and counters, but never packet payloads, credentials or keys.

## Offline tests

The tests under `tests/` run the real scripts against temporary fake `ip`, `iptables`, `ip6tables`, `tc` and `sysctl` executables. They set `URT_TEST_MODE=1`, which relaxes the state-directory location checks and is never set by the APK, and use only temporary state and logs. One parser fixture runs with test mode disabled and supplies captured `dumpsys tethering` output.
