# Orchestella Studio

<div align="center">

<img src="docs/assets/branding/mascot-original-512.png" width="112" alt="Orchestella 看板娘" />

**在 ARM64 Android 上运行带有独立内核的 Linux 实例，无需 Root**

[![Release](https://img.shields.io/badge/Release-v0.6.3-blueviolet.svg?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.6.3)
[![License](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg?style=flat-square)](LICENSE)
[![CI](https://img.shields.io/github/actions/workflow/status/Nyzeep/Orchestella-Studio/ci.yml?branch=main&label=CI&style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/actions)

**简体中文** · [English](README.en.md)

</div>

Orchestella Studio 是一个 Android Linux 运行环境和移动工作站。在应用内选择发行版、配置 CPU、内存与存储，即可创建带独立根盘的实例。应用提供交互终端、端口转发、实例启停以及冷备份和恢复。

## 项目现状

截至 2026 年 12 月 1 日，公开安装版本为 **v0.6.3**，日常 Linux 工作负载由 **QEMU/TCG** 软件执行路径承载。源码主线已经进入 **User Mode Linux（UML）独立内核**的开发阶段，重点是把内核构建、发行版装配、长期使用的持久盘和可复验的真机结果串成一条完整链路。 [公开发布](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.6.3) · [更新日志](CHANGELOG.md)

| 工作方向 | 当前进展 |
| --- | --- |
| **QEMU/TCG** | 公开版的通用软件执行路径，提供发行版装配、终端与持久存储。 |
| **ARM64 UML** | 当前开发主线。快启档和完整档分别验证，完整档候选载荷由隔离 QA 包承载。 |
| **AVF / pVM** | Android 虚拟化能力与加速扩展处于研究阶段，应用按设备探测可用能力。 |
| **桌面显示与 GPU** | 图形帧、输入和加速链路在独立实验中验证，公开版桌面入口暂未开放。 |

## UML 独立内核

ARM64 UML 内核是一个在 Android 应用沙箱内启动的用户态进程。它在 guest 内管理 Linux 进程、内存和文件系统。Studio 负责准备启动参数、根盘、终端和会话。Debian 和 Ubuntu 使用完整档时，启动过程会把控制权交给发行版的原生 init，由它启动 guest 系统服务。

### 内核配置与工作负载

| 配置 | 用途 | 已验证范围 |
| --- | --- | --- |
| **快启档** `fast-up-arm64` | 单 vCPU，面向 Alpine 命令行和轻量任务。内核与启动环境按快速进入 shell 裁剪。 | Alpine 签名包交易、终端、同盘重启和备份恢复。 [快启配置与测量方法](research/uml-fastboot/README.md) |
| **完整档** `full-smp-arm64` | 支持多个 vCPU，面向原生 init、guest 服务、网络和容器工作负载。当前运行配置要求至少 2 个 vCPU。 | Debian 和 Ubuntu 的原生 systemd、Debian 中的 Docker，以及同档下的 Alpine 和 Arch 候选。 [完整档配置与构建清单](research/uml-full/manifest.md) |

在完整档的 systemd 启动链路中，PTY 承载终端输入和输出，Bridge 传递应用与 guest agent 之间的控制消息。

```mermaid
flowchart TD
    A["ARM64 Android 应用沙箱"] --> B["Studio 实例管理"]
    B -->|"启动计划 · PTY"| C["ARM64 UML 内核进程"]
    C -->|"挂载"| D["实例 ext4 根盘"]
    C -->|"交接原生 init"| E["Linux guest · 系统服务与 agent"]
    B <-->|Bridge 控制通道| E
```

### 从发行版输入到可恢复的实例

1. **固定内核与发行版输入。** 完整档锁定内核源码、工具链、内核配置与 initramfs。内核、启动辅助程序和 initramfs 已在两个独立构建路径下得到相同摘要。发行版输入按架构、版本、摘要及上游签名方式验证。 [内核复现记录](research/uml-full/manifest.md) · [发行版锁与校验工具](tools/distro/)
2. **首次装配独立根盘。** 应用按所选发行版和内核配置创建每实例的稀疏 ext4 根盘，再解包系统和初始化实例身份。启动探针记录 guest 实际启用的 vCPU，并检查原生 init、终端和服务是否就绪。 [UML 执行模块](runtime/engine-uml/)
3. **从同一根盘继续使用。** 已装配实例可在种子缓存回收后从原盘启动。完全停机后，可经 Android 存储访问框架（SAF）导出归档。导入校验根盘和元数据摘要，再创建可独立启动的恢复实例。 [实例与归档模块](runtime/instance/)

### 4 KB ARM64 Android 真机进展

下表记录隔离 QA 环境中已覆盖的工作负载。完整档的实测组合是 **Android 宿主 4 KB 页、Linux guest 16 KB 页**。物理 16 KB Android 宿主仍待补齐独立验收。

| 发行版与配置 | 已有证据与待验范围 |
| --- | --- |
| **Debian 13 · 完整档** | App 向导创建、原生 systemd、Bridge 和 PTY、种子回收后同盘启动，以及 SAF 恢复。Docker 已验证容器运行、网络、命名卷和持久性。 [Debian 与 Docker](https://github.com/Nyzeep/Orchestella-Studio/commit/bbf6fb9582067bea798015d8427ade58a3f1be15) |
| **Ubuntu 24.04 LTS · 完整档** | 从已核验的 ARM64 Base 派生原生 systemd 根盘。已验证官方仓签名 APT 安装及依赖、终端、同盘重启和 SAF 恢复。 [Ubuntu LTS](https://github.com/Nyzeep/Orchestella-Studio/commit/bf45f40b7336b31e9b3833342fe0a2dab19e8235) |
| **Alpine 3.22.2 · 快启档与完整档** | 两档分别验证签名 `apk` 安装、坏签名拒绝、同盘重启和 SAF 恢复。在同一设备上采集了 30 对冷启动、热重启和终端重连样本，两档各用其配置规定的 vCPU 数。 [Alpine 双档验收](https://github.com/Nyzeep/Orchestella-Studio/commit/b6ea43faf1f698af5f81b0ce029f0457728e1f57) |
| **Arch Linux ARM · 完整档候选** | 启动使用已验签的快照，实测覆盖原生 systemd、默认 pacman 下载沙箱的 Landlock/seccomp、同盘重启和 SAF 恢复。真机在线包安装和完整升级仍受镜像吞吐影响。 [Arch 候选验收](https://github.com/Nyzeep/Orchestella-Studio/commit/c924e4745a7a1c7414c41bbefabc752814d97c64) |

**AlmaLinux 与 Rocky Linux 9.9 · 完整档候选**已分别在 4 KB ARM64 Android 真机上验证原生 systemd、官方仓签名 DNF 安装、种子回收后的同盘重启以及 SAF 恢复。Rocky 的原生 systemd 根盘由固定版本的签名 RPM 派生。当前完整档内核缺少 SELinux 支持，策略加载、文件标签和允许/拒绝行为仍待验收。 [RPM 双发行版验收](https://github.com/Nyzeep/Orchestella-Studio/commit/c4e3e87948c0e0114857cacc66bf6dfc2fee716c)

## 安装与使用

- **设备要求**为 ARM64 与 Android 8.0（API 26）或以上。创建实例时，应用会检查可用的内存、存储与执行能力。
- **日常使用**下载 `Orchestella-Studio-v0.6.3-release.apk`，安装后在发行版页面进入创建向导。发行页同时提供 `SHA256SUMS`。 [下载公开版](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.6.3)
- **覆盖升级**使用同签名 APK 安装到原应用，以保留应用私有目录中的实例和设置。需要转移实例时，可在停机后导出归档，再从新安装中导入。
- **pVM 加速扩展** `Orchestella-Accelerator` 是单独的 APK，用于 AVF 加速研究。主包与扩展包需匹配 `versionCode`，设备能力由应用在运行时探测。

## 源码与验证入口

Android 应用的源码构建使用 JDK 17、Android SDK Platform 36、NDK `27.0.12077973` 和 CMake 3.22 或以上。

```bash
git clone https://github.com/Nyzeep/Orchestella-Studio.git
cd Orchestella-Studio
./gradlew :app:assembleDebug -Porchestella.assets.allowMissingPayload=true
```

调试构建允许缺少外置运行时载荷。运行实例时需要与执行路径匹配的已校验载荷。UML 完整档内核使用单独锁定的构建配方，隔离 QA 构建使用独立的应用标识。 [UML 内核构建说明](research/uml-full/README.md) · [设备验证工具](tools/device-validation/README.md) · [APK 载荷校验](tools/release/check_uml_payload.py)

## 反馈与许可证

- 反馈问题时请附应用版本、Android 版本、执行路径、发行版、复现步骤和脱敏后的错误摘要。 [GitHub Issues](https://github.com/Nyzeep/Orchestella-Studio/issues/new)
- 项目采用 GPL-3.0-or-later。运行时组件和发行版根文件系统适用各自的上游许可证。 [LICENSE](LICENSE) · [QEMU 声明](app/src/main/assets/NOTICE.QEMU) · [UML 声明](app/src/main/assets/NOTICE.UML) · [Guest Runtime 声明](app/src/main/assets/NOTICE.GUEST-RUNTIME) · [Fast Lane 声明](NOTICE-fastlane.md)
