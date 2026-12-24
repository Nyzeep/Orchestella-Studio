<div align="center">

<img src="docs/assets/branding/mascot-original-512.png" alt="Orchestella" width="96" />

# Orchestella Studio

**Boot Linux on Android. Take your workstation with you.**

[![Download v0.7.1](https://img.shields.io/badge/Download_APK-v0.7.1-7357C9?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/download/v0.7.1/Orchestella-Studio-v0.7.1-release.apk)
[![Android 8.0+ ARM64](https://img.shields.io/badge/Android_8.0+-ARM64-137763?style=flat-square)](#installation)
[![CI](https://img.shields.io/github/actions/workflow/status/Nyzeep/Orchestella-Studio/ci.yml?branch=main&style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/actions/workflows/ci.yml)
[![GPL](https://img.shields.io/badge/GPL-3.0_or_later-505773?style=flat-square)](LICENSE)

[简体中文](README.md)　·　**English**　·　[Quick start](#installation)　·　[Choose an engine](#choose-an-engine)　·　[In development](#in-development)

Write code, run a container, or SSH in from your laptop. Keep your bootloader locked. No root required.

<img src="docs/assets/screenshots/niri-dms.gif" width="100%" alt="Niri on Debian on an Android phone, opening the DMS launcher, control center and appearance settings" />

<sub><b>Development preview</b> · Debian 13 on UML · Niri + DMS · Sped-up phone recording. The desktop requires separate setup and is not bundled with v0.7.1.</sub>

</div>

## From a shell to a server

Pick a distribution, allocate memory and disk space, then open a terminal. Your files, packages and projects stay on your device. Run a service in one session and follow its logs in another. Back at your desk, connect with your own SSH key.

<table>
<tr>
  <td align="center" width="25%"><img src="docs/assets/screenshots/01-workstation-active.jpg" width="220" alt="Workstation" /><br /><sub><b>Workstation</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/04-distros-catalog.jpg" width="220" alt="Distributions" /><br /><sub><b>Distributions</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/07-terminal.jpg" width="220" alt="Terminal" /><br /><sub><b>Terminal</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/08-theme-studio.jpg" width="220" alt="Themes" /><br /><sub><b>Themes</b></sub></td>
</tr>
</table>

<details>
<summary>See telemetry, engine selection and instance setup</summary>

<table>
<tr>
  <td align="center" width="25%"><img src="docs/assets/screenshots/02-workstation-telemetry.jpg" width="220" alt="Live metrics" /><br /><sub><b>Live metrics</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/03-hardware-engines.jpg" width="220" alt="Engines" /><br /><sub><b>Engines</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/05-distros-cached.jpg" width="220" alt="Image cache" /><br /><sub><b>Image cache</b></sub></td>
  <td align="center" width="25%"><img src="docs/assets/screenshots/06-wizard-deploy.jpg" width="220" alt="Create an instance" /><br /><sub><b>Create an instance</b></sub></td>
</tr>
</table>

</details>

- **Develop locally.** Use the mobile key row for Ctrl, Esc, Tab and arrow keys. Standard port forwards are local to the phone by default.
- **Run containers.** We tested Docker containers, persistent volumes and a local HTTP server on a phone running Debian 13 under QEMU. Manage the instance from the app and export a cold backup after shutdown.
- **Connect over SSH.** Install `openssh-server` and prepare a regular user inside Linux. Enable SSH on a trusted Wi-Fi or wired LAN, import your Ed25519 **public key** and verify the host fingerprint. Keep the private key on your client. Switching networks or stopping the instance revokes access.

## Installation

1. Use an **ARM64 device running Android 8.0 or later**. Download the APK and `SHA256SUMS` from the [v0.7.1 release](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1). In a terminal with GNU Coreutils, run `sha256sum --ignore-missing -c SHA256SUMS` in your download directory. Check for `OK` next to the APK before installing.
2. Download an image from the distribution catalog. Debian 13 is a good first choice. The app checks the digest and can reuse a verified download.
3. Create an instance and choose an engine supported by your device. In the terminal, try `cat /etc/os-release` and `uname -m` to check the distribution and architecture.

<details>
<summary>Already have instances? Back them up before migrating.</summary>

If you use v0.7.0 or earlier, shut down your instances in the old app, export each one to storage outside the app and verify your backups. Only then uninstall the old app, install v0.7.1 and import the backups. Uninstalling removes private app data. See the [migration notes](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1).

</details>

## Choose an engine

| What you want | Engine | Availability |
| --- | --- | --- |
| A quick shell or an independent kernel with systemd | **UML** | Optional in v0.7.1 on physical ARM64 devices with Android 11+, 4 KB host pages and a successful preflight. Alpine 3.22.2 is the quick-start option. Debian 13 and Ubuntu 24.04 LTS offer full multicore profiles. |
| A first instance, a wider choice of distributions or a device without UML support | **QEMU** | Default in v0.7.1. Software emulation with a separate Linux kernel and persistent disk. Debian, Ubuntu, Fedora, Arch Linux ARM, openSUSE, AlmaLinux and Rocky Linux. |
| A shell for small files without a system image | **Lightweight Linux** | Development preview. Shares the Android kernel and supports bundled utilities and trusted scripts. |

**UML test entries**　Arch Linux ARM, Fedora 45, AlmaLinux 9.9, Rocky Linux 9.9 and openSUSE Leap 16.1 have run on an isolated test device. Upgrade or system policy limitations remain. Public builds do not offer these five distributions for UML. Check the image version and cache for your chosen engine. QEMU retains [Fedora 43](https://discussion.fedoraproject.org/t/fedora-linux-43-has-reached-end-of-life/210034) and [Leap 15.6](https://news.opensuse.org/2026/04/01/leap-15-eol/) for older environments. Both are past end of life. Start with Debian 13 for a new workstation.

## In development

Explore the feature branches below. The [release notes](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1) describe what ships today.

<table>
<tr>
  <td width="50%" align="center"><img src="docs/assets/screenshots/pocket-blender.gif" width="100%" alt="Blender assembles and rotates a retro computer" /><br /><b>UML · Blender</b></td>
  <td width="50%" align="center"><img src="docs/assets/screenshots/wayland-moon.gif" width="100%" alt="A finger drag moves the moon and its reflection in a Wayland window" /><br /><b>Lightweight Linux · Wayland</b></td>
</tr>
<tr>
  <td valign="top">Blender 4.3.2 ran a modeling script in Debian on the phone. The animation uses 34 frames rendered in the background.</td>
  <td valign="top">Dragging the moon moves its reflection. This phone recording shows a single wl_shm window, with keyboard controls available too.</td>
</tr>
</table>

### [Wayland desktop](https://github.com/Nyzeep/Orchestella-Studio/tree/feat/wayland-vulkan)

Turn the phone sideways and tile an editor and a terminal in labwc with Waybar. The recording above shows Niri 26.04 and DMS 2.2.1 nested in this session using software rendering. The [session launcher](https://github.com/Nyzeep/Orchestella-Studio/blob/feat/wayland-vulkan/tools/device-validation/niri_dms_session.py) also has a dedicated Vulkan / Zink validation mode.

### [Debian workspace and servers](https://github.com/Nyzeep/Orchestella-Studio/tree/feat/uml-server)

Open the terminal’s project and template menu on a full UML profile. Set up Git, Python and a virtual environment, run a local notes API, reopen your last working project or snapshot a live SQLite database. Grant access to a phone folder and use `phone checkout` to copy a project into Linux. Editing that copy leaves the phone originals untouched.

### [Lightweight Linux](https://github.com/Nyzeep/Orchestella-Studio/tree/feat/shared-kernel-linux)

Open Lightweight Linux in a compatible ARM64 preview build. Try compressing, decompressing and formatting a small JSON document. Use an empty directory as this example creates files.

```sh
apps --check
echo '{"hello":"Orchestella"}' > hello.json
gzip < hello.json > hello.gz
gunzip < hello.gz | json
```

Run `wlview` to open a single Wayland window. Drag the moon or move it with the arrow keys. The terminal uses the same interface as the other engines. Full distributions and arbitrary third-party ELF binaries are outside the current preview.

<details>
<summary>Integrated development and QA builds · terminal, containers and display checks</summary>

All engines share Orchestella's native terminal canvas, theme, fonts, wallpaper and auxiliary key bar. When adding an engine, reuse `ModernTerminalView`, `TerminalScreenModel` and `MobileAuxiliaryKeyBar` and keep engine-specific behavior in the session and input layers.

- **Lightweight Linux**. Open 轻量 Linux · 实验版 from Instances or Settings in an ARM64 dev or QA debug build. No image download is required. It shares the Android kernel and uses the same native terminal, theme, extra keys and command history. Clearing app data removes the private files.
  Type `help`, try `printf 'a\nb\na\n' | sort | uniq -c`, or use `edit demo.sh` to write and run a script. The editor accepts up to 64 KiB of UTF-8 text. Pipelines support up to eight stages. `grep` matches fixed strings. The limited `sh` syntax includes variables, loops and conditionals. Run only trusted scripts.
  Use `cd` to return home, then try `echo 2 7 4 9 5 > plot.txt` followed by `vkview`. This overwrites the file. If it is absent, the bundled Linux Lua interpreter generates a sample. On supported Android 10+ hardware, host Vulkan draws this numeric series into a hardware buffer. Other devices use the fallback chart. Use `lua --license` for Lua and musl notices. This lab does not provide a full distribution, isolation for third-party software or a separate kernel.
- **Servers**. Open 服务 on the running workstation instance to manage Docker, SSH and ports. Restart waits for the old session to exit and checks the new control connection. TCP and UDP default to loopback. Explicit approval allows same-subnet clients on a trusted private IPv4 network over Wi-Fi or Ethernet. Reapprove LAN rules after network changes or restarts. Expose only authenticated services to trusted devices. LAN SSH rejects Docker administrators.
  Isolated Debian 13 full UML QA builds support managed Docker. Test restricted containers labeled `io.orchestella.service=true` with the [offline two-service tool](tools/device-validation/run_w04_service_pair.py) and its [configuration](tools/device-validation/server-compose.yaml). Controls recheck eligibility before starting or stopping a container. After the Docker checks on a disposable instance, run the [W04 server tool](tools/device-validation/run_w04_server.py) with `--service-reboot` to verify front-end controls, internal networking, the volume and both containers across a cold boot. This restarts the instance. Only `--verify-lan` opens a temporary LAN port. The verified Alpine root filesystem test does not establish Docker Hub access.
- **Wayland**. In a [W04 build with the launcher](tools/device-validation/build_gfx_wayland_window.sh), use a UML instance with desktop and GPU support. Run `wl-vk` or `wl-vk -- program args` from foot. Choose 全屏 Vulkan → 接入当前应用 on the Android toolbar. Switching back to desktop composition keeps the application open. This requires a single unrotated output at 1× or 2× desktop scale and an active, native fullscreen Wayland window. Focus loss restores shared-memory presentation. A fresh configuration and frame are required to resume. The guest ICD still forwards Vulkan commands. Host composition can avoid reading eligible frames back into the guest. No X11 or XWayland server is required.

</details>

## Build from source

Building the Android app requires **JDK 17**, **Android SDK Platform 36**, **NDK `27.0.12077973`**, **CMake 3.22+**, and **Flutter 3.50.2**.

```bash
git clone https://github.com/Nyzeep/Orchestella-Studio.git
cd Orchestella-Studio
./gradlew :app:assembleDebug -Porchestella.assets.allowMissingPayload=true
```

> Debug builds can assemble without external runtime payloads for UI and host logic development. Running live instances requires verified runtime payloads. See [Changelog](CHANGELOG.md), [Local Release Signing Guide](tools/release/LOCAL-RELEASE-SIGNING.zh-CN.md), and [UML Kernel Build Instructions](research/uml-full/README.md).

## Feedback and license

[Report a problem](https://github.com/Nyzeep/Orchestella-Studio/issues/new) with your app version, Android version, distribution and reproduction steps. Remove private data from diagnostics before sharing.

Orchestella Studio is licensed under GPL-3.0-or-later. Bundled components retain their own licenses.

[LICENSE](LICENSE) · [QEMU Notice](app/src/main/assets/NOTICE.QEMU) · [UML Notice](app/src/main/assets/NOTICE.UML) · [Guest Runtime Notice](app/src/main/assets/NOTICE.GUEST-RUNTIME) · [Fast Lane Notice](NOTICE-fastlane.md) · [Third-Party Notices](app/src/main/assets/third-party-notices.txt)

<details>
<summary>Acknowledgments</summary>

- [QEMU](https://www.qemu.org/), [Linux Kernel](https://www.kernel.org/) (and the ARM64 UML community), [gvisor-tap-vsock (gvproxy)](https://github.com/containers/gvisor-tap-vsock), [passt](https://passt.top/)
- [BusyBox](https://busybox.net/), [musl libc](https://musl.libc.org/), [e2fsprogs](https://e2fsprogs.sourceforge.net/), [Docker / Moby](https://www.docker.com/), and the Ubuntu, Debian, Fedora, Arch Linux ARM, openSUSE, AlmaLinux, Rocky Linux, and Alpine Linux communities
- [Flutter](https://flutter.dev/), [AndroidX / Jetpack](https://developer.android.com/jetpack), [JetBrains Mono](https://www.jetbrains.com/lp/mono/), [Shizuku API](https://github.com/RikkaApps/Shizuku-API), [AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass), and the open-source optical/material design references that inspired the interface
- [Wayland](https://wayland.freedesktop.org/), [labwc](https://github.com/labwc/labwc), [Niri](https://github.com/YaLTeR/niri), [DMS](https://github.com/duxlabs-dev/dux-shell), [Blender](https://www.blender.org/)

</details>
