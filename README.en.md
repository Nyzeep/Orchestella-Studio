# Orchestella Studio

<div align="center">

<img src="docs/assets/branding/mascot-original-512.png" width="112" alt="The Orchestella mascot" />

**A rootless mobile Linux workstation with dedicated guest kernels on ARM64 Android**

[![Release](https://img.shields.io/badge/Release-v0.7.0-blueviolet.svg?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.0)
[![Platform](https://img.shields.io/badge/Android-8.0%2B%20ARM64-3DDC84.svg?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.0)
[![License](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg?style=flat-square)](LICENSE)
[![CI](https://img.shields.io/github/actions/workflow/status/Nyzeep/Orchestella-Studio/ci.yml?branch=main&label=CI&style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/actions)

[简体中文](README.md) · **English**

[Screenshots](#screenshots) · [Features](#features) · [Architecture & Status](#architecture-and-status) · [Install & Verify](#installation-and-verification) · [Roadmap](#roadmap) · [Acknowledgments](#acknowledgments)

</div>

---

**Orchestella Studio** is an open-source Linux runtime and mobile developer workstation for ARM64 Android devices. Without root access, you can pick an official Linux distribution, allocate vCPU, RAM, and a sparse `ext4` root volume, boot a real Linux kernel (including native `systemd` and verified Docker container workloads), and work through a liquid-glass workstation UI, native multi-session terminal, loopback port forwarding, and cold backup/restore.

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
      <sub><b>Distro Catalog</b><br />7 official ARM64 images</sub>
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

- **Real Linux Kernel Without Root**: Powered by bundled **QEMU 11.1.1 (TCG) + Linux 7.2.3**, giving each instance an isolated sparse `ext4` root volume, native `systemd`, and standard Linux package managers.
- **7 Official ARM64 Distributions**: Supports **Ubuntu 24.04 LTS, Debian 13, Fedora 43, Arch Linux ARM, openSUSE 15.6, AlmaLinux 9, and Rocky Linux 9.6** with automatic mirror speed probing/fallback, strict SHA-256 verification, and offline cache reuse.
- **Verified Docker & Developer Workflows**: The guest Linux 7.2.3 kernel includes container bridge and `nftables` masquerading support; real-device runs on QEMU Debian 13 verified **Docker Engine** container execution, persistent volumes, local HTTP services, log inspection, and Git workflows, paired with an in-app Docker control card and one-tap toolchain commands.
- **Native Multi-Session Terminal & Networking**: High-frame-rate native terminal view, mobile auxiliary key bar (`ESC` / `TAB` / `CTRL` / `ALT` / arrows), multi-session drawer, independent terminal palette, `127.0.0.1` loopback port forwarding, SSH profiles, and shared-directory editing.
- **Lifecycle Resilience & SAF Cold Backups**: Foreground keep-alive, clean recovery after interrupted sessions, and full cold backup/restore via Android's Storage Access Framework (SAF) with digest verification.
- **Liquid-Glass Workstation & Theme Studio**: Five-tab **Flutter 3.50.2 Add-to-App + Impeller** workstation (Workstation / Instances / Hardware / Distros / Settings) with live telemetry dot matrix, presets, full hue wheel, corner radius/opacity/wallpaper/font customization, and built-in GitHub Releases update checking.

## Architecture and Status

```mermaid
flowchart LR
    A["Flutter Liquid-Glass Workstation<br/>(Workstation · Instances · Hardware · Distros · Settings)"] <-->|"Pigeon / MethodChannel"| B["Android Host Orchestrator<br/>(Lifecycle · Preflight · Keep-Alive · SAF Backup)"]
    B -->|"QEMU 11.1.1 · Linux 7.2.3<br/>(Public default path)"| C["Isolated ext4 Root Volume<br/>7 Distros · systemd · Docker"]
    B <-->|"PTY Multi-Session · Bridge · 127.0.0.1 Forward"| D["Native Terminal · SSH · Port Forwarding"]
    B -.->|"Isolated QA validation"| E["ARM64 UML Dedicated Kernel / AVF pVM"]
```

| Execution Path | `v0.7.0` Public Status | Notes |
| --- | --- | --- |
| **QEMU / TCG (Linux 7.2.3)** | **Recommended · Public** | Unified engine for all newly created instances in the public release, supporting 7 distributions, native `systemd`, port forwarding, and Docker deployments. |
| **ARM64 UML Dedicated Kernel** | **Not Yet Public (Isolated QA)** | Validated on physical 4 KB ARM64 Android QA builds across Debian, Ubuntu, Alpine, Arch, AlmaLinux, Rocky, and Docker. The public APK bundles the lightweight fast-profile payload with full corresponding source archives, while standalone UML creation stays gated pending physical 16 KB host-page validation. |
| **AVF / pVM Acceleration** | **Experimental Probe** | Probed honestly at runtime based on actual device/system support; disabled by default and never replaces the primary instance engine. |
| **Desktop Display & GPU** | **Under Validation** | Wayland desktop (`labwc`) and Vulkan / Zink / VirGL fallback tiers are validated in isolated channels; public builds remain terminal-first by default. |

## Installation and Verification

- **Requirements**: ARM64 (`arm64-v8a`) device running Android 8.0 (API 26) or later.
- **Install**: Download `Orchestella-Studio-v0.7.0-release.apk` and `SHA256SUMS` from the [v0.7.0 Release page](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.7.0).
- **In-Place Upgrade**: Install directly over an existing public release APK to keep all instances and settings (do not uninstall first). To move instances across devices, stop them and export a SAF cold backup archive.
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

- **Open Standalone ARM64 UML Creation**: Complete physical 16 KB Android host-page validation and promotion sign-off, then gradually unlock standalone UML fast/full profiles for public users.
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
