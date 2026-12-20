# Orchestella Studio

<div align="center">

<img src="docs/assets/branding/mascot-original-512.png" width="112" alt="The Orchestella mascot" />

**A rootless mobile Linux workstation with dedicated guest kernels on ARM64 Android**

[![Release](https://img.shields.io/badge/Release-v0.7.1-blueviolet.svg?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1)
[![Platform](https://img.shields.io/badge/Android-8.0%2B%20ARM64-3DDC84.svg?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1)
[![License](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg?style=flat-square)](LICENSE)
[![CI](https://img.shields.io/github/actions/workflow/status/Nyzeep/Orchestella-Studio/ci.yml?branch=main&label=CI&style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/actions)

[简体中文](README.md) · **English**

[Screenshots](#screenshots) · [Features](#features) · [Architecture & Status](#architecture-and-status) · [Install & Verify](#installation-and-verification) · [Roadmap](#roadmap) · [Acknowledgments](#acknowledgments)

</div>

---

**Orchestella Studio** is an open-source Linux runtime and mobile developer workstation for ARM64 Android devices. Without root access, you can pick an official Linux distribution, allocate vCPU, RAM, and a sparse `ext4` root volume, and boot a real Linux kernel (defaulting to QEMU with native `systemd` and verified Docker workloads, alongside standalone ARM64 UML kernels on eligible 4 KB ARM64 devices), all inside a liquid-glass workstation UI with a native multi-session terminal, loopback port forwarding, opt-in LAN SSH, and cold backup/restore.

## Screenshots

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/01-workstation-active.jpg" width="200" alt="Workstation home with active Ubuntu instance" /><br />
      <sub><b>Workstation</b><br />Instance deck & live telemetry</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/02-workstation-telemetry.jpg" width="200" alt="System telemetry and memory dot matrix" /><br />
      <sub><b>Telemetry</b><br />CPU, memory curve & dot matrix</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/03-hardware-engines.jpg" width="200" alt="Hardware resources and engine matrix" /><br />
      <sub><b>Hardware & Engines</b><br />Host facts & runtime matrix</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/07-terminal.jpg" width="200" alt="Native terminal running Linux shell" /><br />
      <sub><b>Native Terminal</b><br />Multi-session shell & services</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/04-distros-catalog.jpg" width="200" alt="Distribution catalog" /><br />
      <sub><b>Distro Catalog</b><br />Official ARM64 images & verification</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/05-distros-cached.jpg" width="200" alt="Cached local rootfs image" /><br />
      <sub><b>Local Image Cache</b><br />Verified offline reuse</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/06-wizard-deploy.jpg" width="200" alt="4-step instance creation wizard" /><br />
      <sub><b>Creation Wizard</b><br />Identity, quota & preflight</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/screenshots/08-theme-studio.jpg" width="200" alt="Theme and material studio" /><br />
      <sub><b>Theme Studio</b><br />Hue wheel & liquid-glass tuning</sub>
    </td>
  </tr>
</table>

## Features

- **Dual-Kernel Linux Without Root**: **QEMU 11.1.1 (TCG) + Linux 7.2.3** remains the default compatibility engine with isolated sparse `ext4` root volumes. On **physical ARM64 devices with 4 KB host pages (Android 11+)**, **standalone ARM64 UML** is now open as an opt-in engine with **Alpine 3.22.2 (Fast)** and **Debian 13 / Ubuntu 24.04 LTS (Full SMP)**.
- **8 Official ARM64 Distributions**: Supports **Ubuntu 24.04 LTS, Debian 13, Alpine 3.22.2 (4 KB UML), Fedora 43, Arch Linux ARM, openSUSE 15.6, AlmaLinux 9, and Rocky Linux 9.6** with automatic mirror speed probing/fallback, strict SHA-256 verification, and offline cache reuse.
- **Verified Docker & Developer Workflows**: The QEMU guest Linux 7.2.3 kernel includes container bridge and `nftables` masquerading support; real-device runs on QEMU Debian 13 verified **Docker Engine** container execution, persistent volumes, local HTTP services, log inspection, and Git workflows, paired with an in-app Docker control card and one-tap toolchain commands.
- **Native Multi-Session Terminal & Networking (with LAN SSH)**: High-frame-rate native terminal view, mobile auxiliary key bar (`ESC` / `TAB` / `CTRL` / `ALT` / arrows), multi-session drawer, independent terminal palette, `127.0.0.1` loopback port forwarding, SSH profiles, shared-directory editing, and opt-in **LAN SSH** across both QEMU and UML instances.
- **Lifecycle Resilience, Fault Isolation & SAF Cold Backups**: Foreground keep-alive, clean recovery after interrupted sessions, QEMU gateway recovery, passphrase-confirmed deletion, single-entry corrupt metadata isolation, and full cold backup/restore via Android's Storage Access Framework (SAF) with digest verification.
- **Liquid-Glass Workstation & Broad Android Compatibility**: Five-tab **Flutter 3.50.2 Add-to-App + Impeller** workstation (Workstation / Instances / Hardware / Distros / Settings) with live telemetry dot matrix, presets, full hue wheel, corner radius/opacity/wallpaper/font customization, built-in GitHub Releases update checking, and Android 8.0 (API 26)+ bytecode compatibility gating.

## Architecture and Status

```mermaid
flowchart LR
    A["Flutter Liquid-Glass Workstation<br/>(Workstation · Instances · Hardware · Distros · Settings)"] <-->|"Pigeon / MethodChannel"| B["Android Host Orchestrator<br/>(Lifecycle · Preflight · Keep-Alive · SAF Backup)"]
    B -->|"QEMU 11.1.1 · Linux 7.2.3<br/>(Default compatibility path)"| C["Isolated ext4 Root Volume<br/>7 Distros · systemd · Docker"]
    B <-->|"PTY Multi-Session · Bridge · 127.0.0.1 Forward · LAN SSH"| D["Native Terminal · LAN SSH · Port Forwarding"]
    B -->|"Open: opt-in on 4 KB ARM64 hosts"| E["ARM64 Standalone UML<br/>(Alpine Fast · Debian/Ubuntu Full)"]
    B -.->|"Experimental probe"| F["AVF pVM"]
```

| Execution Path | v0.7.1 Status | Notes |
| --- | --- | --- |
| **QEMU / TCG (Linux 7.2.3)** | **Default compatibility engine (Open)** | QEMU remains the default for distributions offered on both engines. Existing instances do not switch engines automatically. The verified Docker baseline is Debian 13 on QEMU. |
| **ARM64 UML Fast (`fast-up-arm64`)** | **Open (Alpine 3.22.2 · 1 vCPU)** | Available after preflight passes on a physical ARM64 device with **4 KB host pages** and Android 11 (API 30) or later. This Alpine catalog entry uses UML and cannot be created on ineligible devices. |
| **ARM64 UML Full (`full-smp-arm64`)** | **Open (Debian 13 / Ubuntu 24.04 LTS · SMP)** | Requires the same 4 KB ARM64 hardware and Android 11+. Provides native `systemd`, multi-core terminal, signed package sources, basic networking, and LAN SSH. Standalone UML stays unavailable on 16 KB or unknown host page sizes, and excludes managed Docker, graphical desktop, and GPU acceleration under UML. |
| **AVF / pVM Acceleration** | **Experimental Probe** | Probed honestly at runtime based on actual device/system support; disabled by default and never replaces the primary instance engine. |
| **UML Desktop Display & GPU** | **Isolated testing (Closed)** | Public UML desktop access and GPU acceleration remain outside this release scope. |

### LAN SSH

General host port forwarding still binds only to `127.0.0.1`. LAN SSH is a separate, opt-in feature available for both **QEMU and UML** instances, off by default. Confirm it for a running instance and use it only on the same private IPv4 subnet over trusted Wi-Fi or Ethernet. The guest needs OpenSSH server and a regular Linux account; if the server is missing in Debian or Ubuntu, the app shows actionable guidance without opening a listener so you can install `openssh-server` from official distribution repositories in the guest terminal. Only Ed25519 public-key authentication is permitted: provide only the `.pub` file, keep the private key on the client, and verify the host fingerprint shown by the app. Closing access, switching networks, or stopping the instance revokes the session and never reopens automatically on boot. Public internet access, password or root login, and general LAN port forwarding remain outside scope.

### Development and isolated QA builds

The preceding sections describe v0.7.1. Current source adds three experiments that work without Android root.

All engines share Orchestella's native terminal canvas, theme, fonts, wallpaper and auxiliary key bar. When adding an engine, reuse `ModernTerminalView`, `TerminalScreenModel` and `MobileAuxiliaryKeyBar` and keep engine-specific behavior in the session and input layers.

- **Lightweight Linux**. Open 轻量 Linux · 实验版 from Instances or Settings in an ARM64 dev or QA debug build. No image download is required. It shares the Android kernel and uses the same native terminal, theme, extra keys and command history. Clearing app data removes the private files.
  Type `help`, try `printf 'a\nb\na\n' | sort | uniq -c`, or use `edit demo.sh` to write and run a script. The editor accepts up to 64 KiB of UTF-8 text. Pipelines support up to eight stages. `grep` matches fixed strings. The limited `sh` syntax includes variables, loops and conditionals. Run only trusted scripts.
  Use `cd` to return home, then try `echo 2 7 4 9 5 > plot.txt` followed by `vkview`. This overwrites the file. If it is absent, the bundled Linux Lua interpreter generates a sample. On supported Android 10+ hardware, host Vulkan draws this numeric series into a hardware buffer. Other devices use the fallback chart. Use `lua --license` for Lua and musl notices. This lab does not provide a full distribution, isolation for third-party software or a separate kernel.
- **Servers**. Open 服务 on the running workstation instance to manage Docker, SSH and ports. Restart waits for the old session to exit and checks the new control connection. TCP and UDP default to loopback. Explicit approval allows same-subnet clients on a trusted private IPv4 network over Wi-Fi or Ethernet. Reapprove LAN rules after network changes or restarts. Expose only authenticated services to trusted devices. LAN SSH rejects Docker administrators.
  Isolated Debian 13 full UML QA builds support managed Docker. Test restricted containers labeled `io.orchestella.service=true` with the [offline two-service tool](tools/device-validation/run_w04_service_pair.py) and its [configuration](tools/device-validation/server-compose.yaml). Controls recheck eligibility before starting or stopping a container. After the Docker checks on a disposable instance, run the [W04 server tool](tools/device-validation/run_w04_server.py) with `--service-reboot` to verify front-end controls, internal networking, the volume and both containers across a cold boot. This restarts the instance. Only `--verify-lan` opens a temporary LAN port. The verified Alpine root filesystem test does not establish Docker Hub access.
- **Wayland**. In a [W04 build with the launcher](tools/device-validation/gfx-host-composite-design-and-ab-signoff.md), use a UML instance with desktop and GPU support. Run `wl-vk` or `wl-vk -- program args` from foot. Choose 全屏 Vulkan → 接入当前应用 on the Android toolbar. Switching back to desktop composition keeps the application open. This requires a single unrotated output at 1× or 2× desktop scale and an active, native fullscreen Wayland window. Focus loss restores shared-memory presentation. A fresh configuration and frame are required to resume. The guest ICD still forwards Vulkan commands. Host composition can avoid reading eligible frames back into the guest. No X11 or XWayland server is required.

## Installation and Verification

- **Requirements**: ARM64 (`arm64-v8a`) device running Android 8.0 (API 26) or later (standalone UML requires 4 KB host pages and Android 11+).
- **Install**: Download `Orchestella-Studio-v0.7.1-release.apk` and `SHA256SUMS` from the [v0.7.1 Release page](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.1).
- **Upgrading from Older Versions (Important)**: Upgrading from `v0.7.0` or earlier to `v0.7.1` **cannot be installed in place**. Before installing, stop your instances in the old version and export **SAF cold backup archives** (or back up any important files), then **completely uninstall the old package**, clean-install `v0.7.1`, and import your backups as needed.
- **Integrity & GPL Corresponding Sources**: The release includes `SHA256SUMS` together with all four verified corresponding source archives (`QEMU-kernel-corresponding-source.tar`, `QEMU-engine-corresponding-source.tar`, `Guest-initramfs-corresponding-source.tar.gz`, and `UML-corresponding-source.tar.gz`). Verify downloads with:

```bash
sha256sum -c SHA256SUMS
```

## Build from Source

Building the Android app requires **JDK 17**, **Android SDK Platform 36**, **NDK `27.0.12077973`**, **CMake 3.22+**, and **Flutter 3.50.2**:

```bash
git clone https://github.com/Nyzeep/Orchestella-Studio.git
cd Orchestella-Studio
./gradlew :app:assembleDebug -Porchestella.assets.allowMissingPayload=true
```

> Debug builds can assemble without external runtime payloads for UI and host logic development. Running live instances requires verified runtime payloads; see [Changelog](CHANGELOG.md), [Local Release Signing Guide](tools/release/LOCAL-RELEASE-SIGNING.zh-CN.md), and [UML Kernel Build Instructions](research/uml-full/README.md).

## Roadmap

- **Expand ARM64 UML Eligibility**: Test physical Android devices with 16 KB host pages and additional device models separately before widening access.
- **Richer Container & Developer Workflows**: Further refine Docker / Podman guest deployment, dev-environment presets, mirror selection, and local editor integration.
- **Desktop & GPU Acceleration**: Stabilize the Wayland (`labwc`) desktop and Vulkan / Zink / VirGL acceleration pipeline for broader public availability.
- **AVF / pVM Hardware Virtualization**: Continue expanding support for Android Virtualization Framework capable devices and accelerator lanes.

## Feedback and License

- **Issues & Feedback**: Open an issue on [GitHub Issues](https://github.com/Nyzeep/Orchestella-Studio/issues/new) with your app version, Android version, distribution, reproduction steps, and redacted diagnostic logs.
- **License**: Orchestella Studio is licensed under **GPL-3.0-or-later**. Bundled runtime components and upstream projects follow their respective licenses:
  [LICENSE](LICENSE) · [QEMU Notice](app/src/main/assets/NOTICE.QEMU) · [UML Notice](app/src/main/assets/NOTICE.UML) · [Guest Runtime Notice](app/src/main/assets/NOTICE.GUEST-RUNTIME) · [Fast Lane Notice](NOTICE-fastlane.md) · [Third-Party Notices](app/src/main/assets/third-party-notices.txt)

## Acknowledgments

Orchestella Studio would not be possible without the open-source projects and communities it builds upon. Special thanks to:

- **Kernel & Virtualization**: [QEMU](https://www.qemu.org/), [Linux Kernel](https://www.kernel.org/) (and the ARM64 UML community), [gvisor-tap-vsock (gvproxy)](https://github.com/containers/gvisor-tap-vsock), [passt](https://passt.top/)
- **Userspace, Containers & Distros**: [BusyBox](https://busybox.net/), [musl libc](https://musl.libc.org/), [e2fsprogs](https://e2fsprogs.sourceforge.net/), [Docker / Moby](https://www.docker.com/), and the Ubuntu, Debian, Fedora, Arch Linux ARM, openSUSE, AlmaLinux, Rocky Linux, and Alpine Linux communities
- **UI & Android Ecosystem**: [Flutter](https://flutter.dev/), [AndroidX / Jetpack](https://developer.android.com/jetpack), [JetBrains Mono](https://www.jetbrains.com/lp/mono/), [Shizuku API](https://github.com/RikkaApps/Shizuku-API), [AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass), and the open-source optical/material design references that inspired the interface

---

<div align="center">

**If you find Orchestella Studio useful or enjoy the project, please consider giving it a Star ⭐ to support ongoing development!**

</div>
