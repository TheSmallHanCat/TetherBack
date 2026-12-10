# TetherBack

[![CI](https://github.com/TheSmallHanCat/TetherBack/actions/workflows/ci.yml/badge.svg)](https://github.com/TheSmallHanCat/TetherBack/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[简体中文](README.md) | English

TetherBack is a root-only Android app. When a PC shares its IPv4 connection with the phone over USB, TetherBack forwards that connection to the devices connected to the phone's Wi-Fi hotspot. In the optional phone mode, apps on the phone itself also go online through USB.

```text
Internet ⇄ PC (wired network + ICS) ⇄ USB network ⇄ Phone (policy routing / NAT) ⇄ Wi-Fi hotspot ⇄ Hotspot clients
                                                       └─ optional: system VPN (TUN) ⇄ Apps on the phone
```

Typical use: the PC has a wired connection, mobile data on the phone is unavailable or unwanted, and the hotspot clients have no Ethernet port.

> [!NOTE]
> The app interface is in Simplified Chinese. This document gives each on-screen label in Chinese followed by its English meaning.

## Features

- **Hotspot forwarding**: dedicated routing table, policy rules, NAT and DNS forwarding provide the USB uplink to hotspot clients, with no proxy configuration on the clients.
- **Phone mode (optional)**: an IPv4 TUN created with system VPN consent routes the phone's own apps through USB.
- **Compatibility upstream (optional)**: registers the USB path with the system as an Ethernet network and uses it as the VPN's underlying network, so apps that rely on system connectivity checks recognize the network as available.
- **Reversible changes**: every change is a runtime-only object recorded in a rollback manifest; stop, a failed start or session expiry removes exactly those objects.
- **Watchdog lease**: the foreground service renews a lease every 10 seconds. If the app stops responding for more than 60 seconds, or the selected duration (30 minutes, 2 hours or 8 hours) ends, a root watchdog removes the configuration.
- **Bounded recovery**: the live configuration is verified every 10 seconds; at most three automatic recoveries are attempted within 10 minutes, and retries stop with a recovery record if cleanup fails.
- **Reboot protection**: after a phone reboot, state left by the previous boot is archived and never replayed.
- **Local diagnostics**: an event timeline, the first failure and read-only network snapshots are kept in app-private storage and can be exported as a ZIP. Packet contents are never recorded.

## Requirements

| Item | Requirement |
| --- | --- |
| Phone | Android 8.0 (API 26) or later, rooted (KernelSU, Magisk, …), kernel with iptables NAT; phone mode also needs `tc` with `u32` and `mirred` |
| PC | Recognizes the phone's USB network adapter and can share its connection with it; on Windows, use ICS (Internet Connection Sharing) |
| Network | IPv4; the USB and hotspot subnets are both `/24` and must not overlap |

Tested on Android 17 with KernelSU, using Windows 10 ICS as the uplink. Android 8.0 is the minimum version the app installs on; other Android versions and vendor builds have not been thoroughly tested. The compatibility upstream relies on hidden Android system APIs and has only been adapted to Android 17. When it cannot be enabled, the app rolls back and reports an error; turn the option off to use plain phone mode.

## Installation

Download the latest `tetherback-<version>.apk` from [Releases](https://github.com/TheSmallHanCat/TetherBack/releases/latest). Releases are signed with a fixed key, so later versions install over earlier ones. The notes of each release list the SHA-256 of the APK and of the signing certificate for verification.

The `tetherback-apk` artifact on the [Actions](https://github.com/TheSmallHanCat/TetherBack/actions/workflows/ci.yml) page (GitHub sign-in required) is a development build of each commit. Each one is signed with a freshly generated debug key and cannot be installed over a release or another development build.

## Usage

### Prepare the phone

1. Connect the phone to the PC with a USB cable that supports data transfer.
2. In the phone's Settings, turn on **USB tethering** and the **Wi-Fi hotspot**, turn off **mobile data**, and disconnect the phone from any other Wi-Fi network or VPN. TetherBack never changes these switches for you, and it refuses to start while mobile data is on.

### Configure the PC (Windows)

3. Press `Win + R` and run `ncpa.cpl`. The phone's USB network adapter should be listed; its name usually contains "Remote NDIS".
4. Right-click the wired connection that has Internet access → **Properties** → **Sharing**. Select "Allow other network users to connect through this computer's Internet connection" and choose the phone's USB adapter under "Home networking connection". Do not choose a VPN or virtual machine adapter.
5. Note the IPv4 address of that USB adapter. Windows ICS assigns `192.168.137.1` by default; use the address actually shown.

The same steps are available in the app under **电脑端帮助** (PC help), at the right of the top bar. Other operating systems have not been tested; in principle, any PC that can share its connection with the phone's USB adapter will work.

### Start sharing

6. Open TetherBack and tap **检查设备** (Check device). On the first check, your root manager asks for permission; allow it.
7. Confirm that both **USB 接口** (USB interface) and **热点接口** (Hotspot interface) are detected. If not, go back to step 2 and check that USB tethering and the hotspot are on.
8. Fill in the configuration:
   - **电脑 USB 网关** (PC USB gateway): the address from step 5, for example `192.168.137.1`.
   - **手机 USB IPv4 地址** (Phone USB IPv4 address): an unused address in the same `/24` subnet as the gateway, for example `192.168.137.2`.
   - **DNS**: optional; when empty, the PC USB gateway is used.
   - **运行时长** (Duration): sharing stops and is restored automatically when it ends.
9. Optional: check **手机自身也使用电脑网络** (Phone also uses the PC connection) so that apps on the phone go online through USB. This enables **兼容应用的网络可用性检测** (Compatibility for app connectivity checks) by default, which helps some apps recognize the network; turn it off if it causes problems.
10. Tap **开始共享** (Start sharing), review the summary in the confirmation dialog and tap **应用临时配置** (Apply temporary configuration). In phone mode the system asks for VPN consent; if you decline, no root changes are made.
11. When the status shows **已应用** (Applied), connect other devices to the hotspot and verify Internet access.

### Stop sharing

12. Tap **停止并恢复** (Stop and restore). When the status returns to **待命** (Idle), every configuration created by the app has been removed. Connection sharing on the PC is managed by you and is not turned off by TetherBack.

> [!IMPORTANT]
> Before uninstalling TetherBack or clearing its data, tap **停止并恢复** (Stop and restore) and wait until the status is **待命** (Idle).

If ICS looks fine on the PC but hotspot clients still cannot get online, turn connection sharing off and on again on the PC. `scripts/collect-windows-ics.ps1` exports the PC's ICS configuration without changing it, which helps with troubleshooting.

## How it works

| Component | Description |
| --- | --- |
| `MainActivity` | UI, device check, configuration confirmation and diagnostics view |
| `RelayService` | Foreground service and `VpnService`: session deadline, lease renewal, health checks and bounded recovery |
| `RootBridge` / `RootProcessRunner` | Verifies bundled scripts, quotes arguments and runs time-limited root commands per operation type |
| `PhoneTunnelRelay` / `PhonePacketGate` | TUN packet loop and packet checks for phone mode |
| `TlsClientHelloSegmenter` | Splits TLS ClientHello records on the phone's TUN into equivalent segments |
| `urt-engine.sh` | Root transaction engine: routes, rule chains, NAT, DNS, rollback manifest and watchdog |
| `urt-upstream.sh` + `upstream-agent/` | Compatibility upstream: veth link and NetworkAgent helper |
| `urt-health.sh` / `urt-diagnose.sh` | Read-only health check and diagnostic snapshot |
| `urt-boot-state.sh` | Reboot protection: archives state left by the previous boot |

The command interface, state files and cleanup rules of the scripts are described in [docs/engine-protocol.md](docs/engine-protocol.md).

## Building

The project has no third-party runtime dependencies. The build script calls the Android SDK tools directly and does not download Gradle plugins.

Requirements: Python 3.10+, JDK 17+, Android SDK Platform 36, Build Tools 35.0.0 or later.

```bash
python scripts/build_apk.py --sdk "$ANDROID_HOME" --jdk "$JAVA_HOME"
```

Both arguments are optional:
- SDK: looked up in `ANDROID_HOME`, `ANDROID_SDK_ROOT` and the default Android Studio locations, in that order.
- JDK: looked up in `JAVA_HOME`, `~/.jdks` and `javac` on `PATH`, in that order; only version 17 or later is accepted.

If several JDKs are installed, pass `--jdk` explicitly.

- Output: `dist/tetherback-<version>-debug.apk`; `dist/build-report.json` next to it records the SHA-256 and signature verification result.
- Signing: the first build creates a local development key at `build/debug.keystore`; later builds reuse it, so they can be installed over each other.
- Helper: `urt-upstream-agent.jar` is regenerated from `upstream-agent/` on every build and is not tracked in Git.
- Version: read from `app/build.gradle`.
- Release signing: add `--release` and set `TETHERBACK_KEYSTORE`, `TETHERBACK_KEY_ALIAS` and `TETHERBACK_KEYSTORE_PASSWORD` to the keystore, alias and password; the output is `dist/tetherback-<version>.apk`. Pushing a `v<version>` tag makes CI build with the key stored in the repository secrets and create the release.

`build.gradle` and `settings.gradle` exist only for importing the project into Android Studio and code indexing. Use the script above for builds. To build with Gradle, run `python scripts/build_upstream_agent.py` once first.

## Testing

```bash
pip install pytest
python -m pytest -q tests
```

The tests drive the real scripts with temporary fake `ip`, `iptables`, `tc` and `sysctl` commands and never change the network of the PC or the phone. The Java unit tests are compiled and run by `tests/test_phone_packet_gate.py` and require a local JDK. On Windows, the tests need the `sh` shipped with [Git for Windows](https://git-scm.com/download/win) on `PATH`.

Android runs the scripts with mksh. Running the tests with mksh gives the closest match to a real device:

```bash
URT_TEST_SHELL=mksh python -m pytest -q tests
```

`tests/device/` contains checks that run in an isolated network namespace on a real device. They require root and `unshare` and are not run in CI.

## Known limitations

- IPv4 only, one USB uplink and one Wi-Fi hotspot, `/24` subnets; IPv6 is not forwarded and hotspot IPv6 is blocked.
- TetherBack does not configure ICS on the PC and does not switch the phone's USB mode, hotspot or mobile data.
- Phone mode occupies the system VPN slot, cannot run alongside another VPN and does not support always-on VPN; it refuses to start when the global `rp_filter` is non-zero.
- TLS ClientHello segmentation applies only to the phone's own traffic, not to hotspot clients.
- **已应用** (Applied) means the configuration is in place; it does not guarantee Internet access.
- Long screen-off periods, automatic recovery after replugging USB and vendor background restrictions have not been thoroughly tested.
- After a phone reboot, turn on USB tethering and the hotspot again, then tap **开始共享** (Start sharing).

## Privacy and security

- TetherBack collects and uploads no data. The only network request it initiates is a diagnostic DNS query sent every 30 seconds in phone mode to the DNS server you configured, to record the state of the DNS path.
- Bundled scripts are named by content hash and verified before execution; arguments to root commands are always quoted, and no arbitrary commands are composed.
- Only objects recorded in the rollback manifest are removed. System rule chains are never flushed, global default policies are never changed, and BPF and hardware offload are never disabled.

## Contributing

Issues and pull requests are welcome. Before opening a pull request, make sure `python -m pytest -q tests` passes. For changes that affect network behavior, state the device model, Android version and root solution you tested with.

## License

[MIT](LICENSE)
