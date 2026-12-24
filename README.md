<div align="center">

<img src="docs/assets/branding/mascot-original-512.png" alt="Orchestella" width="96" />

# Orchestella Studio

**手机里的 Linux 工作站**

[![下载 v0.7.1](https://img.shields.io/badge/APK-v0.7.1-7357C9?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/download/v0.7.1/Orchestella-Studio-v0.7.1-release.apk)
[![Android 8.0+ ARM64](https://img.shields.io/badge/Android_8.0+-ARM64-137763?style=flat-square)](#安装)
[![CI](https://img.shields.io/github/actions/workflow/status/Nyzeep/Orchestella-Studio/ci.yml?branch=main&style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/actions/workflows/ci.yml)
[![GPL](https://img.shields.io/badge/GPL-3.0_or_later-505773?style=flat-square)](LICENSE)

**简体中文**　·　[English](README.en.md)　·　[快速开始](#安装)　·　[选择引擎](#选择引擎)　·　[开发预览](#开发预览)

在 Android 上写代码、跑容器，或从电脑用 SSH 接着工作。无需 Root 或解锁引导加载程序。

<img src="docs/assets/screenshots/niri-dms.gif" width="100%" alt="Android 真机运行 Debian，Niri 桌面依次打开 DMS 启动器、控制中心与外观设置" />

<sub><b>开发预览</b>　·　Debian 13 / UML　·　Niri + DMS　·　真机录屏节选，加速播放。桌面需单独配置，未随 v0.7.1 发布。</sub>

</div>

## 从一条命令到一台服务器

选一份发行版，给它分配内存与磁盘。打开原生终端后，系统、项目和安装过的软件都留在这台设备上。一个终端运行服务，另一个查看日志。回到桌前，还可以用自己的 SSH 密钥继续。

<table>
<tr>
  <td align="center" width="25%"><img src="docs/assets/screenshots/01-workstation-active.jpg" width="220" alt="工作站" /><br /><sub><b>工作站</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/04-distros-catalog.jpg" width="220" alt="发行版目录" /><br /><sub><b>发行版目录</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/07-terminal.jpg" width="220" alt="原生终端" /><br /><sub><b>原生终端</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/08-theme-studio.jpg" width="220" alt="主题工作室" /><br /><sub><b>主题工作室</b></sub></td>
</tr>
</table>

<details>
<summary>展开查看资源遥测、引擎选择与部署流程</summary>

<table>
<tr>
  <td align="center" width="25%"><img src="docs/assets/screenshots/02-workstation-telemetry.jpg" width="220" alt="资源遥测" /><br /><sub><b>资源遥测</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/03-hardware-engines.jpg" width="220" alt="引擎与硬件" /><br /><sub><b>引擎与硬件</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/05-distros-cached.jpg" width="220" alt="镜像缓存" /><br /><sub><b>镜像缓存</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/06-wizard-deploy.jpg" width="220" alt="创建实例" /><br /><sub><b>创建实例</b></sub></td>
</tr>
</table>

</details>

- **本机开发**　用移动辅助键输入 Ctrl、Esc、Tab 和方向键。普通端口转发默认只对这台手机开放。
- **容器与服务**　QEMU 的 Debian 13 实例已在真机验证 Docker 容器、数据卷和本地 HTTP 服务。通过实例页管理运行状态，停机后可导出冷备份。
- **局域网 SSH**　实例内先安装 `openssh-server` 并准备普通用户。连接可信 Wi-Fi 或有线私网后，在应用中开启 SSH，导入 Ed25519 **公钥**，首次连接核对主机指纹。切网或停机后需重新授权，私钥始终留在客户端。

## 安装

1. 准备一台 **Android 8.0 或以上的 ARM64 设备**。在 [v0.7.1 发布页](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1) 下载 APK 和 `SHA256SUMS`。在带有 GNU Coreutils 的终端进入下载目录，执行 `sha256sum --ignore-missing -c SHA256SUMS`，确认 APK 显示 `OK` 后安装。
2. 打开「发行版」，下载镜像。首次体验可以选 Debian 13。应用会检查摘要，后续创建实例可以复用已验证的下载。
3. 在「实例」新建 Linux，按设备预检结果选择引擎。启动后在终端输入 `cat /etc/os-release` 和 `uname -m`，查看系统与架构。

<details>
<summary>已有实例？先查看旧版数据迁移与备份</summary>

从 v0.7.0 或更早版本迁移时，先在旧版内正常关机，把要保留的实例导出到应用目录之外，并核对备份文件。确认备份可用后再卸载旧版，安装 v0.7.1 并导入。卸载会清除应用私有数据。详见[迁移说明](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1)。

</details>

## 选择引擎

| 用途 | 引擎 | 可用范围 |
| --- | --- | --- |
| 想要更快的终端，或在独立内核里使用 systemd | **UML** | v0.7.1 可选。Android 11 及以上、4 KB 内存页的 ARM64 真机，需通过预检。Alpine 3.22.2 用于快速启动，Debian 13 和 Ubuntu 24.04 LTS 提供多核完整档。 |
| 首次尝试、使用更多发行版，或设备未通过 UML 预检 | **QEMU** | v0.7.1 默认。软件虚拟化，独立 Linux 内核和持久磁盘。支持 Debian、Ubuntu、Fedora、Arch Linux ARM、openSUSE、AlmaLinux、Rocky Linux。 |
| 不下载整套系统，直接打开命令行处理小文件 | **轻量 Linux** | 开发预览。共享 Android 内核，只运行受支持的随包工具和可信脚本。 |

**开发版的「UML · 测试」**　Arch Linux ARM、Fedora 45、AlmaLinux 9.9、Rocky Linux 9.9 和 openSUSE Leap 16.1 已在隔离真机验证过，仍有升级或系统策略限制。普通安装包不开放这五项的 UML 创建入口。目录里的版本和缓存按镜像分别核对。QEMU 目录仍保留 [Fedora 43](https://discussion.fedoraproject.org/t/fedora-linux-43-has-reached-end-of-life/210034) 和 [Leap 15.6](https://news.opensuse.org/2026/04/01/leap-15-eol/) 以兼容旧环境，两者已停止维护。新建工作站优先选 Debian 13。

## 开发预览

下面的实验可以在相应的功能分支查看。正式版的功能范围以[发布说明](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1)为准。

<table>
<tr>
  <td width="50%" align="center"><img src="docs/assets/screenshots/pocket-blender.gif" width="100%" alt="Blender 逐步搭建复古电脑，转动视角查看细节" /><br /><b>UML · Blender 建模</b></td>
  <td width="50%" align="center"><img src="docs/assets/screenshots/wayland-moon.gif" width="100%" alt="在轻量引擎的 Wayland 窗口拖动月亮，湖面倒影跟随移动" /><br /><b>轻量 Linux · Wayland 窗口</b></td>
</tr>
<tr>
  <td valign="top">手机上的 Debian 运行 Blender 4.3.2 脚本，从机箱到键盘逐步建模。这里播放的是后台渲染的 34 帧。</td>
  <td valign="top">真机触屏拖动月亮，湖面倒影随之变化。这个单窗口通过 wl_shm 提交画面，也支持方向键。</td>
</tr>
</table>

### [Wayland 桌面](https://github.com/Nyzeep/Orchestella-Studio/tree/feat/wayland-vulkan)

横屏打开 labwc 和 Waybar，给编辑器和终端各留半个屏幕。顶部演示在这个环境中嵌套运行 Niri 26.04 和 DMS 2.2.1，采用软件渲染。可查阅[桌面启动器](https://github.com/Nyzeep/Orchestella-Studio/blob/feat/wayland-vulkan/tools/device-validation/niri_dms_session.py)了解独立的 Vulkan / Zink 验证路径。

### [Debian 工作区与服务器](https://github.com/Nyzeep/Orchestella-Studio/tree/feat/uml-server)

在 UML 完整档的终端打开「文件 → 项目目录与开发模板」。按需准备 Git、Python 和虚拟环境，运行本机便签 API。可以复用上次成功打开的项目，给运行中的 SQLite 数据库做快照。授权手机目录后，用 `phone checkout` 将项目复制进 Linux 工作区，编辑副本不会自动改动手机原件。

### [轻量 Linux](https://github.com/Nyzeep/Orchestella-Studio/tree/feat/shared-kernel-linux)

在相应的 ARM64 体验包里打开「轻量 Linux」，试一条压缩、解压和格式化管道。请在空目录下运行，示例会创建文件。

```sh
apps --check
echo '{"hello":"Orchestella"}' > hello.json
gzip < hello.json > hello.gz
gunzip < hello.gz | json
```

用 `wlview` 打开 Wayland 单窗口，拖动月亮或用方向键移动。轻量引擎采用与其他引擎相同的终端界面，目前不提供完整发行版或任意第三方 ELF 执行。

<details>
<summary>整合开发版与隔离 QA 版的终端、容器和显示操作</summary>

各引擎共用 Orchestella 的原生终端画布、主题、字体、壁纸和辅助键栏。后续接入新引擎时，沿用 `ModernTerminalView`、`TerminalScreenModel` 和 `MobileAuxiliaryKeyBar`，将引擎差异留在会话和输入处理层。

- **轻量 Linux**。ARM64 的 dev 或 QA 调试包可从「实例」或「配置与系统」打开「轻量 Linux · 实验版」，无需下载镜像。它共享 Android 内核，使用同一套原生终端、主题、辅助键和命令历史。文件保存在应用私有目录，清除数据会删除这些文件。
  输入 `help` 查看命令。试用 `printf 'a\nb\na\n' | sort | uniq -c`，或用 `edit demo.sh` 编辑并运行脚本。编辑器支持最大 64 KiB 的 UTF-8 文本。管线最多八段，`grep` 匹配固定文本，`sh` 支持变量、循环和条件判断等有限语法。只运行可信脚本。
  运行 `cd` 回到主目录，然后输入 `echo 2 7 4 9 5 > plot.txt` 和 `vkview` 查看曲线。该示例会覆盖同名文件。文件不存在时由随包 Linux Lua 生成示例。Android 10 及以上且设备支持时，宿主 Vulkan 将曲线画入硬件缓冲区，其他情况使用兼容绘制。这条路径仅绘制数值序列。可用 `lua --license` 查看 Lua 和 musl 许可。轻量引擎尚不提供完整发行版、第三方程序隔离或独立内核。
- **服务器**。在工作站运行中的实例点「服务」管理 Docker、SSH 与端口。实例重启会等旧会话退出并核验新控制连接。TCP 和 UDP 默认只监听本机。显式确认后可在受信任的 Wi-Fi 或有线 IPv4 私网使用，来源限当前子网。换网或重启后需重新确认。仅向可信设备开放有认证的服务。局域网 SSH 拒绝 Docker 管理员账号。
  隔离 QA 的 Debian 13 UML 完整档支持受管 Docker。可用[离线双服务示例](tools/device-validation/run_w04_service_pair.py)和[配置](tools/device-validation/server-compose.yaml)验证带 `io.orchestella.service=true` 标签的受限容器。服务页仅允许启停通过复核的容器。先在专用实例完成 Docker 自检，再用 [W04 服务器工具](tools/device-validation/run_w04_server.py) 的 `--service-reboot` 验证前端启停、内部网络、数据卷及双容器跨冷启动恢复。测试会关机并重启实例，只有 `--verify-lan` 临时开放测试端口。使用校验过的 Alpine 根文件系统不代表 Docker Hub 可达。
- **Wayland**。在[带启动器的 W04 包](tools/device-validation/build_gfx_wayland_window.sh)中，启动已配置桌面与 GPU 的 UML 实例，在桌面的 foot 中输入 `wl-vk` 或 `wl-vk -- 程序名 参数`，在 Android 控制条选择「全屏 Vulkan → 接入当前应用」。切回桌面合成保留应用。仅支持单输出、常规方向、1 倍或 2 倍桌面缩放的原生 Wayland 全屏窗口。失焦后使用共享内存，新窗口状态和帧确认后才恢复。UML 的 Vulkan 命令仍经客体 ICD 转发，宿主合成可省去符合条件的画面回读。无需运行 X11 或 XWayland。

</details>

## 从源码构建

构建 Android 应用需要 **JDK 17**、**Android SDK Platform 36**、**NDK `27.0.12077973`**、**CMake 3.22+** 与 **Flutter 3.50.2**。

```bash
git clone https://github.com/Nyzeep/Orchestella-Studio.git
cd Orchestella-Studio
./gradlew :app:assembleDebug -Porchestella.assets.allowMissingPayload=true
```

> 调试构建允许省略外置运行时载荷以方便界面与逻辑开发；运行真实实例需按 [更新日志](CHANGELOG.md)、[本地签名与构建说明](tools/release/LOCAL-RELEASE-SIGNING.zh-CN.md) 与 [UML 构建说明](research/uml-full/README.md) 准备对应已校验载荷。

## 反馈与许可

[提交问题](https://github.com/Nyzeep/Orchestella-Studio/issues/new)时请注明应用版本、Android 版本、发行版和复现步骤，并去除诊断信息中的私人数据。

Orchestella Studio 采用 GPL-3.0-or-later。随附组件遵循各自的许可协议。

[LICENSE](LICENSE) · [QEMU 声明](app/src/main/assets/NOTICE.QEMU) · [UML 声明](app/src/main/assets/NOTICE.UML) · [Guest Runtime 声明](app/src/main/assets/NOTICE.GUEST-RUNTIME) · [Fast Lane 声明](NOTICE-fastlane.md) · [第三方声明](app/src/main/assets/third-party-notices.txt)

<details>
<summary>开源致谢</summary>

- [QEMU](https://www.qemu.org/)、[Linux Kernel](https://www.kernel.org/)（含 ARM64 UML 生态）、[gvisor-tap-vsock (gvproxy)](https://github.com/containers/gvisor-tap-vsock)、[passt](https://passt.top/)
- [BusyBox](https://busybox.net/)、[musl libc](https://musl.libc.org/)、[e2fsprogs](https://e2fsprogs.sourceforge.net/)、[Docker / Moby](https://www.docker.com/)，以及 Ubuntu、Debian、Fedora、Arch Linux ARM、openSUSE、AlmaLinux、Rocky Linux、Alpine Linux 等上游发行版社区
- [Flutter](https://flutter.dev/)、[AndroidX / Jetpack](https://developer.android.com/jetpack)、[JetBrains Mono](https://www.jetbrains.com/lp/mono/)、[Shizuku API](https://github.com/RikkaApps/Shizuku-API)、[AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) 及在视觉材质设计上带来启发的开源项目
- [Wayland](https://wayland.freedesktop.org/), [labwc](https://github.com/labwc/labwc), [Niri](https://github.com/YaLTeR/niri), [DMS](https://github.com/duxlabs-dev/dux-shell), [Blender](https://www.blender.org/)

</details>
