# TetherBack

[![CI](https://github.com/TheSmallHanCat/TetherBack/actions/workflows/ci.yml/badge.svg)](https://github.com/TheSmallHanCat/TetherBack/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

简体中文 | [English](README.en.md)

TetherBack 是一款需要 Root 权限的 Android 应用。电脑通过 USB 把 IPv4 网络共享给手机后，TetherBack 再把这路网络转发给连接手机 Wi-Fi 热点的设备；开启手机模式后，手机上的应用也可以经 USB 上网。

```text
互联网 ⇄ 电脑（有线网络 + ICS） ⇄ USB 网络 ⇄ 手机（策略路由 / NAT） ⇄ Wi-Fi 热点 ⇄ 热点设备
                                                    └─ 可选：系统 VPN（TUN） ⇄ 手机上的应用
```

适用场景：电脑有有线网络，手机移动网络不可用或不想使用，热点设备没有网口。

## 功能

- **热点转发**：通过专属路由表、策略规则、NAT 和 DNS 转发，把 USB 上游的 IPv4 网络提供给热点设备，热点设备无需配置代理。
- **手机模式（可选）**：借助系统 VPN 授权建立 IPv4 TUN，让手机上的应用也经 USB 上网。
- **兼容上游（可选）**：把 USB 通路登记为系统 Ethernet 网络并作为 VPN 底层网络，帮助依赖系统网络检测的应用识别网络可用。
- **可逆变更**：所有修改都是运行期临时对象，并逐项记入恢复清单；停止、启动失败或会话到期时，按清单精确撤销。
- **看护租约**：前台服务每 10 秒续期一次；应用失去响应超过 60 秒，或到达所选时长（30 分钟、2 小时、8 小时），Root 看护进程会自动撤销配置。
- **有限自动恢复**：每 10 秒核对实际配置；10 分钟内最多自动恢复 3 次，清理失败时停止重试，并保留恢复记录。
- **重启保护**：手机重启后，上一次开机留下的状态会先被归档，不会被重新执行。
- **本地诊断**：事件时间线、首次故障现场和只读网络快照只保存在应用私有目录，可导出为 ZIP，不记录数据包内容。

## 环境要求

| 项目 | 要求 |
| --- | --- |
| 手机 | Android 8.0（API 26）及以上，已 Root（KernelSU、Magisk 等），内核支持 iptables NAT；手机模式还需要 `tc` 的 `u32` 和 `mirred` |
| 电脑 | 能识别手机 USB 网络适配器，并能开启网络共享。Windows 可使用 ICS（Internet 连接共享） |
| 网络 | IPv4；USB 网段与热点网段均为 `/24`，且互不重叠 |

目前实测的环境是 Android 17 + KernelSU 手机，配合 Windows 10 ICS 供网。Android 8.0 是应用能够安装的最低版本，其他 Android 版本和厂商系统尚未充分验证。兼容上游依赖 Android 隐藏系统 API，目前只在 Android 17 上适配过；在其他版本上无法启用时，应用会回滚并报告错误，关闭该选项即可使用普通手机模式。

## 安装

从 [Releases](https://github.com/TheSmallHanCat/TetherBack/releases/latest) 下载最新的 `tetherback-<版本>.apk` 安装。发布版使用固定的签名，后续版本可以直接覆盖升级；每个版本的说明中都附有 APK 和签名证书的 SHA-256，可用于校验。

[Actions](https://github.com/TheSmallHanCat/TetherBack/actions/workflows/ci.yml) 中的 `tetherback-apk` 构建产物（需登录 GitHub 下载）是每次提交的开发版，每次构建都使用临时生成的调试签名，不能与发布版或其他开发版互相覆盖安装。

## 使用

### 准备手机

1. 用支持数据传输的 USB 线连接手机和电脑。
2. 在手机“设置”中开启 **USB 网络共享** 和 **Wi-Fi 热点**，关闭 **移动数据**，并断开手机连接的其他 Wi-Fi 或 VPN。TetherBack 不会替你切换这些开关；移动数据开启时，应用会拒绝开始共享。

### 配置电脑（Windows）

3. 按 `Win + R` 运行 `ncpa.cpl`，此时应能看到手机对应的 USB 网络适配器，名称中通常带有 “Remote NDIS” 字样。
4. 右键当前能上网的有线连接 → “属性” → “共享”，勾选“允许其他网络用户通过此计算机的 Internet 连接来连接”，并在“家庭网络连接”中选择手机对应的 USB 网络适配器。不要选择 VPN 或虚拟机网卡。
5. 查看该 USB 网络适配器的 IPv4 地址，Windows ICS 默认分配 `192.168.137.1`，以实际显示为准。

应用顶栏右侧的“电脑端帮助”里也有这部分说明。其他操作系统尚未验证：理论上只要电脑能把网络共享给手机对应的 USB 网卡，就可以使用。

### 开始共享

6. 打开 TetherBack，点击 **检查设备**。第一次检查时 Root 管理器会弹出授权请求，请允许。
7. 确认“USB 接口”和“热点接口”都已识别出来。没有识别到时，回到第 2 步检查 USB 网络共享和热点是否已开启。
8. 填写配置：
   - **电脑 USB 网关**：第 5 步看到的地址，例如 `192.168.137.1`。
   - **手机 USB IPv4 地址**：与网关同一 `/24` 网段、未被占用的地址，例如 `192.168.137.2`。
   - **DNS**：可以留空，留空时使用电脑 USB 网关。
   - **运行时长**：到时后自动停止并恢复。
9. 可选：勾选 **手机自身也使用电脑网络**，让手机上的应用也经 USB 上网。启用后，**兼容应用的网络可用性检测** 默认开启，用于帮助部分应用识别网络可用；遇到兼容问题时可以关闭。
10. 点击 **开始共享**，在确认窗口中核对配置，然后点击 **应用临时配置**。如果启用了手机模式，系统会弹出 VPN 授权窗口；拒绝授权时不会做任何 Root 修改。
11. 状态显示“已应用”后，让其他设备连接手机热点并验证上网。

### 停止共享

12. 点击 **停止并恢复**，状态回到“待命”即表示应用创建的配置都已撤销。电脑上的网络共享由你手动管理，TetherBack 不会自动关闭。

> [!IMPORTANT]
> 卸载 TetherBack 或清除应用数据之前，请先点击“停止并恢复”，并确认状态为“待命”。

如果电脑上 ICS 显示正常但热点设备仍无法上网，请在电脑上关闭网络共享再重新开启。`scripts/collect-windows-ics.ps1` 可以只读地导出电脑端的 ICS 配置，方便排查问题。

## 工作原理

| 组件 | 说明 |
| --- | --- |
| `MainActivity` | 界面、设备检查、配置确认和诊断展示 |
| `RelayService` | 前台服务与 `VpnService`：会话期限、租约续期、健康检查与有限恢复 |
| `RootBridge` / `RootProcessRunner` | 校验内置脚本的完整性，转义命令参数，按操作类型执行有时限的 Root 调用 |
| `PhoneTunnelRelay` / `PhonePacketGate` | 手机模式的 TUN 数据循环与包检查 |
| `TlsClientHelloSegmenter` | 对手机 TUN 上的 TLS ClientHello 做等价分段 |
| `urt-engine.sh` | Root 事务引擎：路由、规则链、NAT、DNS、恢复清单与看护进程 |
| `urt-upstream.sh` + `upstream-agent/` | 兼容上游：veth 链路与 NetworkAgent 辅助进程 |
| `urt-health.sh` / `urt-diagnose.sh` | 只读的健康检查和诊断快照 |
| `urt-boot-state.sh` | 重启保护：归档上一次开机遗留的状态 |

脚本的命令接口、状态文件和清理约定见 [docs/engine-protocol.md](docs/engine-protocol.md)。

## 构建

本项目没有第三方运行时依赖。构建脚本直接调用 Android SDK 工具，不需要下载 Gradle 插件。

环境：Python 3.10+、JDK 17+、Android SDK Platform 36、Build Tools 35.0.0 或更高版本。

```bash
python scripts/build_apk.py --sdk "$ANDROID_HOME" --jdk "$JAVA_HOME"
```

两个参数都可以省略：
- SDK：依次查找 `ANDROID_HOME`、`ANDROID_SDK_ROOT` 和 Android Studio 的默认安装位置。
- JDK：依次查找 `JAVA_HOME`、`~/.jdks` 和 `PATH` 中的 `javac`，只采用 17 及以上的版本。

电脑上装有多个 JDK 时，建议显式传入 `--jdk`。

- 产物：`dist/tetherback-<版本>-debug.apk`，旁边的 `dist/build-report.json` 记录 SHA-256 和签名校验结果。
- 签名：首次构建会在 `build/debug.keystore` 生成本地开发密钥，之后的构建沿用它，因此可以覆盖安装。
- 辅助程序：每次构建都会从 `upstream-agent/` 重新生成 `urt-upstream-agent.jar`，这个文件不纳入版本控制。
- 版本号：统一从 `app/build.gradle` 读取。
- 发布签名：加上 `--release`，并通过环境变量 `TETHERBACK_KEYSTORE`、`TETHERBACK_KEY_ALIAS`、`TETHERBACK_KEYSTORE_PASSWORD` 指定密钥库、别名和密码，产物为 `dist/tetherback-<版本>.apk`。推送 `v<版本>` 标签后，CI 会用仓库 Secrets 中的密钥自动构建并创建 Release。

`build.gradle` 和 `settings.gradle` 只用于在 Android Studio 中导入工程、做代码索引。正式构建请使用上面的脚本；用 Gradle 构建前，需要先运行一次 `python scripts/build_upstream_agent.py`。

## 测试

```bash
pip install pytest
python -m pytest -q tests
```

测试用临时的假 `ip`、`iptables`、`tc`、`sysctl` 命令驱动真实脚本，不会修改电脑或手机的网络。Java 单元测试由 `tests/test_phone_packet_gate.py` 编译并运行，需要本地有 JDK。在 Windows 上运行测试，需要 [Git for Windows](https://git-scm.com/download/win) 提供的 `sh`，并且它在 `PATH` 中。

Android 使用 mksh 执行脚本。用 mksh 运行测试，结果最接近真机：

```bash
URT_TEST_SHELL=mksh python -m pytest -q tests
```

`tests/device/` 下是在真机隔离网络命名空间中运行的检查脚本，需要 Root 和 `unshare`，不在 CI 中运行。

## 已知限制

- 只支持 IPv4、一个 USB 上游和一个 Wi-Fi 热点，网段为 `/24`；不转发 IPv6，热点 IPv6 会被阻断。
- 不会配置电脑端的 ICS，也不会切换手机的 USB 模式、热点或移动数据。
- 手机模式占用系统 VPN，不能与其他 VPN 同时使用，也不支持“始终开启的 VPN”；系统全局 `rp_filter` 非零时会拒绝启用。
- TLS ClientHello 分段只作用于手机自身的流量，不作用于热点设备。
- “已应用”只表示配置已经生效，不代表一定能上网。
- 长时间熄屏、USB 拔插后自动恢复，以及厂商系统的后台限制，还没有经过充分验证。
- 手机重启后，需要手动重新开启 USB 共享和热点，再点击“开始共享”。

## 隐私与安全

- TetherBack 不收集、也不上传任何数据。唯一的主动网络请求是手机模式下每 30 秒向你配置的 DNS 服务器发送一次诊断查询，用于记录 DNS 通路状态。
- 内置脚本按内容哈希命名，执行前会校验完整性；Root 命令的参数统一转义，不拼接任意命令。
- 只撤销自己记录在恢复清单中的对象，不清空系统规则链，不修改全局默认策略，不关闭 BPF 或硬件分流。

## 参与贡献

欢迎提交 Issue 和 Pull Request。提交 Pull Request 前，请确认 `python -m pytest -q tests` 全部通过。涉及网络行为的改动，请在说明中写明真机型号、Android 版本和 Root 方案的验证结果。

## 许可证

[MIT](LICENSE)
