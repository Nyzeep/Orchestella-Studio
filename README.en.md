# Orchestella Studio

<div align="center">

<img src="docs/assets/branding/mascot-original-512.png" width="112" alt="The Orchestella mascot" />

**Run Linux instances with their own kernels on ARM64 Android without root access**

[![Release](https://img.shields.io/badge/Release-v0.6.3-blueviolet.svg?style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.6.3)
[![License](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg?style=flat-square)](LICENSE)
[![CI](https://img.shields.io/github/actions/workflow/status/Nyzeep/Orchestella-Studio/ci.yml?branch=main&label=CI&style=flat-square)](https://github.com/Nyzeep/Orchestella-Studio/actions)

[简体中文](README.md) · **English**

</div>

Orchestella Studio is a Linux runtime and mobile workstation for Android. Choose a distribution and allocate CPU, memory, and storage to create an instance with its own root volume. The app provides an interactive terminal, port forwarding, instance lifecycle controls, and cold backup and restore.

## Project status

As of December 1, 2026, **v0.6.3** is the public release, with **QEMU/TCG** providing software execution for everyday Linux workloads. Mainline development now focuses on **User Mode Linux (UML)** as a dedicated guest kernel, with work spanning reproducible kernel builds, distribution provisioning, persistent volumes, and repeatable validation on physical devices. [Public release](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.6.3) · [Changelog](CHANGELOG.md)

| Area | Current status |
| --- | --- |
| **QEMU/TCG** | The general-purpose software execution path in the public release, with distribution provisioning, a terminal, and persistent storage. |
| **ARM64 UML** | The main development focus. The fast-boot and full-runtime profiles are validated separately. Isolated QA builds carry the full-runtime candidate payload. |
| **AVF / pVM** | Android virtualization and the accelerator extension remain under investigation. The app probes device capabilities at runtime. |
| **Desktop display and GPU** | Display, input, and acceleration are being validated in separate experiments. The desktop entry point remains disabled in public builds. |

## A dedicated Linux kernel with UML

The ARM64 UML kernel runs as a userspace process inside the Android app sandbox. It manages the guest's Linux processes, memory, and filesystems. Studio prepares the boot arguments and root volume and manages the terminal and session. On Debian and Ubuntu, the full-runtime boot sequence hands control to the distribution's native init, which starts the guest's services.

### Kernel profiles and workloads

| Profile | Purpose | Validated workloads |
| --- | --- | --- |
| **Fast boot** `fast-up-arm64` | A single-vCPU profile for Alpine command-line workloads. Its kernel and boot environment are configured for quick shell startup. | Signed Alpine package transactions, the terminal, restart from the existing volume, and backup restore. [Fast-boot configuration and measurements](research/uml-fastboot/README.md) |
| **Full runtime** `full-smp-arm64` | A multi-vCPU profile for native init, guest services, networking, and containers. The current runtime requires at least two vCPUs for this profile. | Native systemd on Debian and Ubuntu, Docker on Debian, and Alpine and Arch workloads under the same profile. [Full-runtime configuration and build manifest](research/uml-full/manifest.md) |

In the full-runtime systemd boot path, a PTY carries terminal input and output. Bridge carries control messages between Studio and the guest agent.

```mermaid
flowchart TD
    A["ARM64 Android app sandbox"] --> B["Studio instance management"]
    B -->|"Boot plan · PTY"| C["ARM64 UML kernel process"]
    C -->|Mounts| D["Instance ext4 root volume"]
    C -->|"Hands off to native init"| E["Linux guest services and agent"]
    B <-->|Bridge control| E
```

### From distribution input to a recoverable instance

1. **Pin the kernel and distribution inputs.** The full-runtime recipe locks the kernel source, toolchain, kernel configuration, and initramfs. Builds from two separate paths produced matching digests for the kernel, boot helper, and initramfs. Distribution inputs are checked against their architecture, version, digest, and available upstream signature chain. [Kernel reproducibility record](research/uml-full/manifest.md) · [Distribution locks and tooling](tools/distro/)
2. **Provision an independent root volume.** Studio creates a sparse ext4 volume for the selected distribution and kernel profile, extracts the system, and initializes the instance identity. Boot probes record the guest's observed vCPU count and check init, the terminal, and service readiness. [UML engine](runtime/engine-uml/)
3. **Restart and restore the instance.** A provisioned instance can boot from its existing root volume after seed cache eviction. Once stopped, an instance can be exported through Android's Storage Access Framework (SAF). Import verifies the root volume and metadata digests before creating an independently bootable restore. [Instance and archive module](runtime/instance/)

### Results on physical 4 KB ARM64 Android hosts

These workloads ran in isolated QA builds. The full-runtime combination used **4 KB Android host pages and 16 KB Linux guest pages**. Physical Android hosts with 16 KB pages still require a separate validation run.

| Distribution and profile | Verified scope and remaining work |
| --- | --- |
| **Debian 13 · full runtime** | App wizard provisioning, native systemd, Bridge and PTY, seedless restart, and SAF restore. Docker checks covered container execution, networking, named volumes, and persistence. [Debian and Docker](https://github.com/Nyzeep/Orchestella-Studio/commit/bbf6fb9582067bea798015d8427ade58a3f1be15) |
| **Ubuntu 24.04 LTS · full runtime** | A native-systemd root filesystem derived from verified ARM64 Base input. Checks covered signed APT installation from the upstream repositories with dependencies, the terminal, restart, and SAF restore. [Ubuntu LTS](https://github.com/Nyzeep/Orchestella-Studio/commit/bf45f40b7336b31e9b3833342fe0a2dab19e8235) |
| **Alpine 3.22.2 · fast boot and full runtime** | Both profiles verified signed `apk` installs, invalid signature rejection, restart, and SAF restore. Cold boot, warm restart, and terminal reconnect were measured in 30 paired runs on the same device with each profile's vCPU settings. [Alpine validation](https://github.com/Nyzeep/Orchestella-Studio/commit/b6ea43faf1f698af5f81b0ce029f0457728e1f57) |
| **Arch Linux ARM · full-runtime candidate** | A verified snapshot booted native systemd. Checks covered Landlock and seccomp for the default pacman download sandbox, restart, and SAF restore. On-device package installation and the full upgrade remain blocked by mirror throughput. [Arch candidate validation](https://github.com/Nyzeep/Orchestella-Studio/commit/c924e4745a7a1c7414c41bbefabc752814d97c64) |

The **AlmaLinux and Rocky Linux 9.9 full-runtime candidates** independently passed 4 KB physical ARM64 Android QA for native systemd, signed DNF installs from upstream repositories, restart after seed cache eviction, and SAF restore. Rocky's systemd root filesystem was derived from pinned signed RPMs. The current full-runtime kernel lacks SELinux support. Policy loading, file labels, and allow and deny behavior still require validation. [RPM validation](https://github.com/Nyzeep/Orchestella-Studio/commit/c4e3e87948c0e0114857cacc66bf6dfc2fee716c)

## Installation and use

- **Device requirements** are ARM64 and Android 8.0 (API 26) or later. The app checks available memory, storage, and execution capabilities before creating an instance.
- **Everyday use** starts with `Orchestella-Studio-v0.6.3-release.apk`. Open the distribution page to launch the creation wizard. The release also includes `SHA256SUMS` for verification. [Download the public release](https://github.com/Nyzeep/Orchestella-Studio/releases/tag/v0.6.3)
- **In-place updates** use an APK signed with the same key to retain instances and settings in app-private storage. To move an instance, stop it and export its archive, then import the archive on the new installation.
- The separate **pVM accelerator** APK, `Orchestella-Accelerator`, is used for AVF acceleration research. The main APK and extension must share a `versionCode`. The app detects device capabilities at runtime.

## Source and validation entry points

The Android app uses JDK 17, Android SDK Platform 36, NDK `27.0.12077973`, and CMake 3.22 or later.

```bash
git clone https://github.com/Nyzeep/Orchestella-Studio.git
cd Orchestella-Studio
./gradlew :app:assembleDebug -Porchestella.assets.allowMissingPayload=true
```

The debug build can assemble without external runtime payloads. Running an instance requires the verified payload for its execution path. The UML full-runtime kernel has a separately pinned build recipe, and the isolated QA channel uses a dedicated application ID. [UML kernel build instructions](research/uml-full/README.md) · [Device validation tools](tools/device-validation/README.md) · [APK payload verification](tools/release/check_uml_payload.py)

## Feedback and license

- Include the app version, Android version, execution path, distribution, steps to reproduce, and a redacted error summary when reporting an issue. [GitHub Issues](https://github.com/Nyzeep/Orchestella-Studio/issues/new)
- Orchestella Studio is licensed under GPL-3.0-or-later. Runtime components and distribution root filesystems follow their respective upstream licenses. [LICENSE](LICENSE) · [QEMU notice](app/src/main/assets/NOTICE.QEMU) · [UML notice](app/src/main/assets/NOTICE.UML) · [Guest Runtime notice](app/src/main/assets/NOTICE.GUEST-RUNTIME) · [Fast Lane notice](NOTICE-fastlane.md)
