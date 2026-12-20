# Orchestella Studio

<div align="center">

<img src="docs/assets/branding/mascot-original-512.png" width="112" alt="Orchestella 看板娘" />

**在 ARM64 Android 上运行带独立内核的完整 Linux 移动工作站，无需 Root**

[![Release](https://img.shields.io/badge/Release-v0.7.1-blueviolet.svg?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1)
[![Platform](https://img.shields.io/badge/Android-8.0%2B%20ARM64-3DDC84.svg?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1)
[![License](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg?style=flat-square)](LICENSE)
[![CI](https://img.shields.io/github/actions/workflow/status/Nyzeep/Orchestella-Studio/ci.yml?branch=main&label=CI&style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/actions)

**简体中文** · [English](README.en.md)

[界面预览](#界面预览) · [核心功能](#核心功能) · [引擎架构与现状](#引擎架构与现状) · [安装与校验](#安装与校验) · [下一步路线](#下一步路线) · [致谢](#开源致谢)

</div>

---

**Orchestella Studio** 是一个面向 ARM64 Android 设备的开源 Linux 运行环境与移动开发工作站。无需 Root 权限，即可在手机或平板上选择官方 Linux 发行版、自由分配 vCPU / 内存 / 稀疏磁盘，运行真实 Linux 内核（默认采用 QEMU 兼容引擎，支持原生 `systemd` 与已验证的 Docker 容器工作流；在 4 KB 宿主页 ARM64 真机上同步开放 ARM64 UML 独立用户态内核），并提供液态玻璃工作站界面、原生多会话终端、本机端口转发、显式局域网 SSH 与冷备份恢复能力。

## 界面预览

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/01-workstation-active.jpg" width="200" alt="工作站主页与活跃实例" /><br />
      <sub><b>工作站主页</b><br />实例速览与系统遥测</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/02-workstation-telemetry.jpg" width="200" alt="系统遥测与内存点阵" /><br />
      <sub><b>资源遥测</b><br />CPU、内存曲线与点阵</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/03-hardware-engines.jpg" width="200" alt="硬件与运行引擎矩阵" /><br />
      <sub><b>硬件与连接</b><br />宿主资源与运行引擎状态</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/07-terminal.jpg" width="200" alt="原生终端与 Linux 运行环境" /><br />
      <sub><b>原生终端</b><br />多会话 Shell 与系统服务</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/04-distros-catalog.jpg" width="200" alt="发行版目录" /><br />
      <sub><b>发行版目录</b><br />官方 ARM64 镜像与校验</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/05-distros-cached.jpg" width="200" alt="本地镜像已缓存状态" /><br />
      <sub><b>本地缓存复用</b><br />校验通过后离线快速复用</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/06-wizard-deploy.jpg" width="200" alt="四步实例创建向导" /><br />
      <sub><b>四步创建向导</b><br />身份、配额与预检确认</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/08-theme-studio.jpg" width="200" alt="主题与材质工作室" /><br />
      <sub><b>主题与材质工作室</b><br />色轮、圆角与液态玻璃定制</sub>
    </td>
  </tr>
</table>

## 核心功能

- **双内核免 Root Linux 运行环境**：**QEMU 11.1.1（TCG）+ Linux 7.2.3** 继续作为默认兼容引擎，提供独立稀疏 `ext4` 根盘；在 **4 KB 宿主页的物理 ARM64 设备（Android 11+）** 上现已正式开放 **ARM64 UML 独立用户态内核**，支持 **Alpine 3.22.2 快速档** 与 **Debian 13 / Ubuntu 24.04 LTS 完整档** 按需选用。
- **8 种官方 ARM64 发行版**：内置 **Ubuntu 24.04 LTS、Debian 13、Alpine 3.22.2（4 KB UML）、Fedora 43、Arch Linux ARM、openSUSE 15.6、AlmaLinux 9、Rocky Linux 9.6**；下载支持多镜像源测速自动回退、SHA-256 严格校验与本地离线缓存复用。
- **Docker 与开发工作流实测可用**：QEMU 客体 Linux 7.2.3 内核已补齐容器网桥与 `nftables` 伪装等配置，已在真机 QEMU Debian 13 实例上验证 **Docker Engine** 容器运行、数据卷持久化、本地 HTTP 服务、日志与 Git 开发操作；应用内提供 Docker 引擎状态控制卡与各发行版开发工具链快捷命令。
- **原生多会话终端与网络互联（含局域网 SSH）**：内置高帧率原生终端视图、移动辅助键条（`ESC` / `TAB` / `CTRL` / `ALT` / 方向键）、多会话切换抽屉、独立终端配色、`127.0.0.1` 本机回环端口转发、SSH 配置管理与宿主共享目录编辑，并在 QEMU 与 UML 实例上新增默认关闭、显式确认的 **局域网 SSH（LAN SSH）** 入口。
- **可靠生命周期、故障隔离与 SAF 冷备份**：支持前台保活、异常状态复位、QEMU 网关恢复、实例删除二次口令确认与损坏元数据单条隔离保护；实例完全停机后可通过 Android 存储访问框架（SAF）导出带摘要校验的冷备份归档，重装或换机后可校验导入恢复。
- **液态玻璃工作站与广泛系统兼容**：基于 **Flutter 3.50.2 Add-to-App + Impeller 三档液态玻璃** 打造的五页工作站（工作站 / 实例 / 硬件 / 发行版 / 配置），支持实时遥测点阵、多套主题预设、全色相色轮自定义、圆角/不透明度/壁纸与字体调节、应用内 GitHub Release 检查更新，并全面通过 Android 8.0（API 26）+ 运行时兼容门禁校验。

## 引擎架构与现状

```mermaid
flowchart LR
    A["Flutter 液态玻璃工作站<br/>(工作站 · 实例 · 硬件 · 发行版 · 配置)"] <-->|"Pigeon / MethodChannel"| B["Android 宿主编排层<br/>(实例生命周期 · 预检 · 保活 · SAF 归档)"]
    B -->|"QEMU 11.1.1 · Linux 7.2.3<br/>(默认兼容路径)"| C["独立 ext4 根盘<br/>7 种发行版 · systemd · Docker"]
    B <-->|"PTY 多会话 · Bridge · 127.0.0.1 转发 · 局域网 SSH"| D["原生终端 · 局域网 SSH · 端口转发"]
    B -->|"已开放：4 KB ARM64 真机可选"| E["ARM64 UML 独立内核<br/>(Alpine 快启 · Debian/Ubuntu 完整档)"]
    B -.->|"实验探测"| F["AVF pVM"]
```

| 执行路径 | v0.7.1 开放状态 | 说明 |
| --- | --- | --- |
| **QEMU / TCG（Linux 7.2.3）** | **默认兼容引擎（已开放）** | 对同时提供 QEMU 和 UML 的发行版默认选择 QEMU，现有实例不会自动切换引擎。已验证的 Docker 容器工作流以 QEMU Debian 13 为基准。 |
| **ARM64 UML 快速档（`fast-up-arm64`）** | **已开放（Alpine 3.22.2 · 单 vCPU）** | 面向宿主页为 **4 KB**、Android 11（API 30）及以上且通过预检的物理 ARM64 设备。该 Alpine 目录条目仅使用 UML 内核，不满足条件时不可创建。 |
| **ARM64 UML 完整档（`full-smp-arm64`）** | **已开放（Debian 13 / Ubuntu 24.04 LTS · SMP）** | 同样面向 4 KB ARM64 真机与 Android 11+，提供原生 `systemd`、多核终端、签名软件源、基础网络与局域网 SSH。宿主页为 16 KB 或未知时不开放独立 UML；此范围不包括 UML 受管 Docker、图形桌面或 GPU 加速。 |
| **AVF / pVM 加速** | **实验探测** | 运行时按设备实际权限与系统支持情况诚实探测，默认关闭，不替代常规实例引擎。 |
| **UML 图形桌面与 GPU 加速** | **隔离验证（未开放）** | 本版本暂不开放公开 UML 图形桌面或 GPU 加速。 |

### 局域网 SSH

本机通用端口转发仍只绑定 `127.0.0.1`。局域网 SSH 是单独的入口，覆盖 **QEMU 与 UML** 实例且默认关闭；联网后在实例页或硬件页显式确认开启，只在可信 Wi-Fi 或有线私网的同一 IPv4 子网使用。可用实例须已有 OpenSSH 服务端和普通用户；Debian / Ubuntu 若缺少服务端，应用会给出指引且不会开启监听，请先在来宾终端从发行版官方软件源安装 `openssh-server`。仅允许 Ed25519 公钥认证：只向应用提供 `.pub` 公钥，私钥留在客户端；登录前核对应用显示的主机指纹。关闭入口、切换网络或停止实例会撤销本次接入，不会在下次开机自动恢复。此入口不提供公网访问、密码或 root 登录，也不扩展通用局域网端口转发。

### 开发版与隔离验证版

上文描述已发布的 v0.7.1。当前源码新增以下实验能力，均不要求 Android Root。

各引擎共用 Orchestella 的原生终端画布、主题、字体、壁纸和辅助键栏。后续接入新引擎时，沿用 `ModernTerminalView`、`TerminalScreenModel` 和 `MobileAuxiliaryKeyBar`，将引擎差异留在会话和输入处理层。

- **轻量 Linux**。在 ARM64 的 dev 或 QA 调试包打开「配置与系统 → 轻量 Linux · 实验版 → Lua 脚本」。可编辑并运行多行脚本，也可在命令行试用 `lua -e 'for n=1,5 do print(n) end' | wc -l`。输入重定向 `<` 将文件内容交给 `input()`，`>` 将结果写入文件。共享 Android 内核，文件保存在应用私有目录，清除数据会删除这些文件。
  终端内可用方向键翻阅历史、Tab 补全命令。输入 `edit` 或点辅助键栏右侧的「Lua 脚本」打开编辑器，长按该按钮打开会话菜单。编辑器上限为 1,900 个 UTF-8 字节。
  随包提供独立的 ARM64 Linux `wc` 和基于 musl 的 Lua 5.4.9。用 `lua --license` 查看许可。解释器只接受文本脚本，限制时间、内存与输出，未开放系统命令和任意模块加载。只运行可信代码。此实验不提供通用发行版、第三方二进制隔离或独立内核。
- **服务器**。实例重启会等待旧会话退出并核验新会话控制连接。TCP 和 UDP 转发默认限本机。显式确认后可在受信任的 Wi-Fi 或有线 IPv4 私网使用，来源限当前子网。切换网络或重启后，保存的局域网规则需重新确认。只向可信设备开放有认证的服务。
  隔离 QA 的 Debian 13 UML 完整档支持用固定 Alpine 根文件系统验证 Docker，成功不代表 Docker Hub 可达。为已有专用实例执行过受管 Docker 自检后，可用 [W04 服务器测试工具](tools/device-validation/run_w04_server.py) 的 `--service-reboot` 验证一个只读 HTTP 容器及其卷跨冷启动恢复。该测试会关闭并重新启动指定实例，只有加上 `--verify-lan` 才会临时开放测试端口。
- **Wayland**。[W04 单应用测试](tools/device-validation/gfx-host-composite-design-and-ab-signoff.md) 可向 labwc 请求全屏，根据真实的窗口配置、确认和缓冲区提交来决定是否启用宿主合成，失去激活状态时回退到共享内存。仅覆盖受控单窗口，双图层测试仍使用专门的布局数据。

## 安装与校验

- **系统要求**：ARM64（`arm64-v8a`）架构，Android 8.0（API 26）及以上（使用独立 UML 需 4 KB 宿主页且 Android 11+）。
- **下载安装**：前往 [v0.7.1 Release 页面](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1) 下载 `Orchestella-Studio-v0.7.1-release.apk` 与 `SHA256SUMS`。
- **从旧版升级（重要）**：从 `v0.7.0` 或更早版本升级到 `v0.7.1` 时，**无法直接覆盖安装**。请务必先在旧版本中将需要保留的实例停机并导出 **SAF 冷备份归档**（或自行备份重要数据），再**完全卸载旧版安装包**，随后全新安装 `v0.7.1` 并按需导入备份。
- **完整性与对应源码核验**：Release 同步提供 `SHA256SUMS` 以及完整的 4 份 GPL 对应源码归档（`QEMU-kernel-corresponding-source.tar`、`QEMU-engine-corresponding-source.tar`、`Guest-initramfs-corresponding-source.tar.gz`、`UML-corresponding-source.tar.gz`），下载后可执行：

```bash
sha256sum -c SHA256SUMS
```

## 从源码构建

构建 Android 应用需要 **JDK 17**、**Android SDK Platform 36**、**NDK `27.0.12077973`**、**CMake 3.22+** 与 **Flutter 3.50.2**：

```bash
git clone https://github.com/Nyzeep/Orchestella-Studio.git
cd Orchestella-Studio
./gradlew :app:assembleDebug -Porchestella.assets.allowMissingPayload=true
```

> 调试构建允许省略外置运行时载荷以方便界面与逻辑开发；运行真实实例需按 [更新日志](CHANGELOG.md)、[本地签名与构建说明](tools/release/LOCAL-RELEASE-SIGNING.zh-CN.md) 与 [UML 构建说明](research/uml-full/README.md) 准备对应已校验载荷。

## 下一步路线

- **扩大 ARM64 UML 适用范围**：下一阶段单独验证 16 KB Android 宿主页和更多机型；通过对应真机验证前不扩大准入。
- **容器与开发体验打磨**：持续优化 Docker / Podman 客体部署体验、开发工作区模板、镜像源与本地编辑器联动。
- **图形桌面与 GPU 加速落地**：将隔离通道已跑通的 Wayland 桌面与 Vulkan / Zink / VirGL 加速能力打磨至可公开启用的稳定状态。
- **AVF / pVM 硬件虚拟化适配**：持续适配支持 Android 虚拟化框架（AVF）的机型与编译加速扩展能力。

## 反馈与许可证

- **问题反馈**：欢迎提交 [GitHub Issues](https://github.com/Nyzeep/Orchestella-Studio/issues/new)，请附上应用版本、Android 版本、发行版、复现步骤与脱敏后的诊断日志摘要。
- **开源许可**：本项目采用 **GPL-3.0-or-later** 许可协议；随附运行时与上游组件遵循各自许可声明：
  [LICENSE](LICENSE) · [QEMU 声明](app/src/main/assets/NOTICE.QEMU) · [UML 声明](app/src/main/assets/NOTICE.UML) · [Guest Runtime 声明](app/src/main/assets/NOTICE.GUEST-RUNTIME) · [Fast Lane 声明](NOTICE-fastlane.md) · [第三方声明](app/src/main/assets/third-party-notices.txt)

## 开源致谢

Orchestella Studio 的诞生与每一次发布，都离不开众多优秀开源项目与社区的长期积累与贡献，谨向以下上游项目及贡献者致谢：

- **内核与虚拟化**：[QEMU](https://www.qemu.org/)、[Linux Kernel](https://www.kernel.org/)（含 ARM64 UML 生态）、[gvisor-tap-vsock (gvproxy)](https://github.com/containers/gvisor-tap-vsock)、[passt](https://passt.top/)
- **基础运行时、容器与发行版**：[BusyBox](https://busybox.net/)、[musl libc](https://musl.libc.org/)、[e2fsprogs](https://e2fsprogs.sourceforge.net/)、[Docker / Moby](https://www.docker.com/)，以及 Ubuntu、Debian、Fedora、Arch Linux ARM、openSUSE、AlmaLinux、Rocky Linux、Alpine Linux 等上游发行版社区
- **前端界面与 Android 生态**：[Flutter](https://flutter.dev/)、[AndroidX / Jetpack](https://developer.android.com/jetpack)、[JetBrains Mono](https://www.jetbrains.com/lp/mono/)、[Shizuku API](https://github.com/RikkaApps/Shizuku-API)、[AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) 及在视觉材质设计上带来启发的开源项目

---

<div align="center">

**如果 Orchestella Studio 对你有帮助，或者你喜欢这个项目，欢迎点亮右上角的 Star ⭐ 支持项目持续更新！**

</div>
