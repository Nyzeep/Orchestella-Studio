# UML GPL Sources — Orchestella Studio W06-06

This record describes the UML (User Mode Linux) engine object code shipped
inside the Orchestella Studio APK (`lib/arm64-v8a/libuml_kernel.so`,
`lib/arm64-v8a/libuml_stub.so`, `lib/arm64-v8a/libuml_net.so`,
`lib/arm64-v8a/libuml_passt.so`, `lib/arm64-v8a/liborchestella_uml_pty.so`,
`lib/arm64-v8a/liborchestella_uml_shm.so`,
and the Alpine minirootfs baseline `alpine-minirootfs-3.22.2-aarch64.tar.gz`),
together with their pinned upstream inputs, build control scripts, and
corresponding-source path. It accompanies `app/src/main/assets/NOTICE.UML`,
`app/src/main/assets/UML-BUILD-INPUTS`, and the written offer in
`guest-assets/SOURCE-OFFER.txt` under the project's root `LICENSE`
(GPL-3.0-or-later) and ADR-0014 licensing obligations. No public binary
release is authorized by this file alone; the public release tag and matching
source archive are published by the named Release Maintainer before any public
release gate opens.

## 1. UML Kernel and 16 KB Stub (GPL-2.0-only)

- Upstream fork: `Raymer8639/linux-um-arm64`
- Version / Git identity: Linux `7.2.0-rc4`, public tag `um-arm64-v0.3.0`,
  commit `169b17ff3f66d507cb137b770ceb1fd9f4547a32` (upstream Linux baseline
  `2f88f5689de1a039764d00f466209acf0c010eaf`)
- Historical tagged archive SHA-256:
  `08578a494412125dfc6b8f203e984b68d20e313173319d6a6c115e2875e0116c`.
  The bundle includes a deterministic repack of Git tree
  `bade2e924e48a309301d01369f934ef530321877`, independently recomputed from
  source files, modes and symlinks. The repack SHA-256 is
  `c1e9a83f7d8aff73113f33670b456375537b2630a26e903d4e3cff20f758a2cc`.
- Build entrypoint and control scripts (preferred form for modification,
  GPL-2.0 §2):
  - Fast-profile build script: `research/uml-fastboot/build-fast.sh`
    (SHA-256 `b857ac54fb6260d84918ecbd58d101058505458fd969a49a0bc5668426f2bce8`)
  - 16 KB stub relink recipe: `research/uml-kernel-build/build-stub-16k.sh`
    (SHA-256 `522bb30c160bde38c024efb72a77b37bdb0812546a499503112342798e3fb508`;
    `STUB_EXE_LDFLAGS="-Wl,--no-rosegment -static -Wl,-z,max-page-size=16384"`)
  - Base defconfig: `research/uml-kernel-build/defconfigs/linux-bionic.config`
    (SHA-256 `2344f4e0c8b9763633b7ae12d2dc172d8e42f37f5ba9fa8b670d4efa57bfb3dc`)
  - Fast-profile defconfig and fragment: `research/uml-fastboot/defconfig-fast`
    (SHA-256 `863de65f04ab18d141f98867b3cf20591e88acf57f3a3cc4d2e8ea416d0bd26e`)
    and `research/uml-fastboot/defconfig-fast.fragment`
    (SHA-256 `58487196e5cba7d576058ef141007ca5e8530b80329480b57d72d0ad43e881e5`)
  - Effective config digests recorded in `research/uml-fastboot/manifest.md` §7:
    `kernel.config` (`aceb44805b2628fa480463a74b8cb38e731f4e091e25bbcf3203b628f2f567c5`)
    and `kernel-noinitrd.config` (`863de65f04ab18d141f98867b3cf20591e88acf57f3a3cc4d2e8ea416d0bd26e`)
  - 16 KB PT_LOAD check script: `research/uml-kernel-build/check-16kb-kernel.sh`
- Build environment: Ubuntu 24.04 on WSL2 (GCC 13.3.0 /
  GNU Make 4.3 / GNU ld 2.42), Android NDK r29 (`android-ndk-r29-linux.zip`,
  SHA-256 `4abbbcdc842f3d4879206e9695d52709603e52dd68d3c1fff04b3b5e7a308ecf`,
  clang 21.0.0, target `aarch64-linux-android30`), `SOURCE_DATE_EPOCH=0`,
  `KBUILD_BUILD_TIMESTAMP="Thu Jan 1 00:00:00 UTC 1970"` and
  `KBUILD_BUILD_VERSION=1`.
- Two clean builds with different source and output paths produced identical
  kernel, stub, cpio and config bytes. IKCONFIG now stores the relative cpio
  basename. See `research/uml-fastboot/manifest.md` §7.
- Pinned ARM64 UP products (`app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java`,
  `FastProfile.PIN_MANIFEST`):
  - `lib/arm64-v8a/libuml_kernel.so` (`linux-fast`):
    `2ff3437173811020dc96198624474411ec57478815e15eafcb012a9725ddf8c9` (9,517,760 bytes)
  - `linux-fast-noinitrd` (external-rootfs control variant; not shipped in APK):
    `472c4510c5e25365024f8ccf6630ddc5498effbf69effec494df31c6518d4554` (8,862,400 bytes)
  - `lib/arm64-v8a/libuml_stub.so` (`stub_exe`, 16 KB relinked):
    `87666f9167de09d0bf84b414618c39d9f460417a641f212f5f0f28c498a09a12`
    (2,056 bytes, GPL-2.0-only)
  - `initramfs.cpio.gz` (embedded in `linux-fast`, gzip-only):
    `7523c9a20b956a3104d04540559422a7b566ef630a592c9d4ca8fdb2e5bd8381` (661,899 bytes)

### 1b. Optional Full-Profile ARM64 SMP Kernel and Stub (W01-02)

- Profile identifier: `full-smp-arm64` (staged optionally via
  `-Porchestella.uml.fullProfileDir` into `lib/arm64-v8a/libuml_kernel_full.so`,
  `lib/arm64-v8a/libuml_stub_full.so`, and
  `assets/uml-full-profile-v1.sha256`).
- Same pinned upstream source (`Raymer8639/linux-um-arm64`, tag `um-arm64-v0.3.0`,
  commit `169b17ff3f66d507cb137b770ceb1fd9f4547a32`) and stock Android NDK r29
  (`aarch64-linux-android30`).
- Build and verification control scripts (preferred form for modification):
  - `research/uml-full/build-full.sh`
  - `research/uml-full/verify-reproducible.sh`
  - `research/uml-kernel-build/defconfigs/linux-bionic-smp.config` +
    `research/uml-full/defconfig-full.fragment` ->
    `research/uml-full/defconfig-full`
  - `research/uml-full/initramfs/init` and `research/uml-full/initramfs/um-command.sh`
  - `research/uml-full/manifest.md` and `tools/ci/check-elf-16kb.sh`
- Cross-path reproducible products (`UmlKernelAssets.FullProfile.PIN_MANIFEST`):
  - `lib/arm64-v8a/libuml_kernel_full.so` (`linux-full`):
    `d1ef40e68cdf73cadfb235e746b878d011209f677d8751b888768fa387f3b47f` (14,393,208 bytes)
  - `linux-full-noinitrd`:
    `ebf88b1f1b48fc15f4a24cfc6d9eb9fbb62e4fa9667a1ee3a193fbf4084d4b09` (13,737,848 bytes)
  - `lib/arm64-v8a/libuml_stub_full.so` (`stub_exe_full`, 16 KB relinked):
    `87666f9167de09d0bf84b414618c39d9f460417a641f212f5f0f28c498a09a12` (2,056 bytes)
  - `initramfs-full.cpio.gz`:
    `ee1b03084b60eb846a3d1a2fd854904af9a4cd0fb3446ebbc5140439f4da7496` (662,027 bytes)

## 2. Embedded Initramfs and Alpine Minirootfs Baseline

| Component | Version / Pin | License | Source and Verified SHA-256 |
| --- | --- | --- | --- |
| busybox-static (aarch64) | 1.37.0-r20 (Alpine 3.22) | GPL-2.0 | `https://dl-cdn.alpinelinux.org/alpine/v3.22/main/aarch64/busybox-static-1.37.0-r20.apk`, APK SHA-256 `ee469aee2958feffd7f64dd96655704025ff60af614f77a1d7323dc237c34da2`, `bin/busybox.static` SHA-256 `a6bb1e6e349cbdfa690a78cd0017413c5446bdae02ee003ceb682d4ae1a004ff` |
| busybox-static (x86_64 host-ref) | 1.37.0-r20 (Alpine 3.22) | GPL-2.0 | Build-side reference only (not shipped in APK): APK SHA-256 `488ad6efd04b5a722719e79f8e0dcc2c24afd6758867af3ce41b04839e60c74b`, binary SHA-256 `a477b4c1b332bb9b5d926dbfc75e0efc9b53193708d8be83295bfbb376fa9839` |
| Initramfs init script | Project source | GPL-3.0-or-later | `research/uml-fastboot/initramfs/init`, SHA-256 `7e5dc45ff65e72065b7523468035531c67977a4a55016eacb1356f8bc8460a5b` |
| External-root launcher script | Project source | GPL-3.0-or-later | `research/uml-fastboot/initramfs/um-command.sh`, SHA-256 `761c9368e74ef42c1d302d5ec0b2da9738dc61c077d52786070acbf017668947` |
| Alpine minirootfs baseline | 3.22.2 (aarch64) | Upstream Alpine package licenses (in archive apk database) | `https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.2-aarch64.tar.gz`, SHA-256 `6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489` (3,981,043 bytes; shipped as APK root resource `alpine-minirootfs-3.22.2-aarch64.tar.gz` and verified fail-closed at runtime) |

The aarch64 BusyBox initramfs component above includes its bzip2 applet.
The file-level notice is distinct from the BusyBox package-level license:

- Upstream archive: `busybox-1.37.0.tar.bz2`, SHA-256
  `3311dff32e746499f4df0d5df04d7eb396382d7e108bb9250e7b519b837043a4`.
- Alpine packaging: `main/busybox` at aports commit
  `2e97d754a30d558f15524b8e422303c8a96832df` (1.37.0-r20).
- Archive member: `busybox-1.37.0/archival/libarchive/bz/LICENSE`, SHA-256
  `b5a136ed67798e51fe2e0ca0b2a21cb01b904ff0c9f7d563a6292e276607e58f`.
  Its unmodified bytes ship at `licenses/BusyBox-bzip2-LICENSE.txt` relative
  to the APK assets directory; production of a complete source bundle remains
  a separate obligation.

The provisioner injects its `UM_COMMAND_LAUNCHER` into the extracted
minirootfs as `/um-command.sh`. The shipping source is
`app/src/main/java/io/github/nyzeep/orchestella/UmlRootfsProvisioner.java`.
The corresponding source archive includes the exact Alpine source distfiles
and 11 pinned aports recipe directories for the 16 installed packages and
the separately embedded BusyBox r20 build.

## 3. umnet and passt Network Helpers

- Fork / source pin: `Raymer8639/passt-android` tag `v0.2.0` at
  `1a0c657f830fac95045c0ee1dcd0c8ddfa708e1d` for passt (GPL-2.0-or-later)
  and the pinned Linux fork's [umnet harness](https://github.com/Raymer8639/linux-um-arm64/blob/169b17ff3f66d507cb137b770ceb1fd9f4547a32/tools/um-arm64/harness/umnet.c)
  (GPL-2.0-only).
- Project modification: `umnet.c` loopback-only inbound forward patch
  (`-t 127.0.0.1/3632`) for the guest `distccd` compile route; standalone UML
  launches invoke `libuml_passt.so` directly for IPv4 egress, DNS, and explicit
  loopback TCP forwards.
- Build recipe: Android NDK API 30, `-static`, 16 KB page alignment; packaged
  under `lib/arm64-v8a/` with `.so` names per jniLibs convention.
  `research/uml-kernel-build/rebuild-net-helpers.sh` checks the unmodified and
  patched umnet source bytes and builds both helpers with these inputs.
- Shipped binary hashes:
  - `lib/arm64-v8a/libuml_net.so` (`umnet_bionic`):
    `858efb9b9e5ae6ba17207b93079bf7794283c954aa5d95e7ec458fc87d6367ae`
  - `lib/arm64-v8a/libuml_passt.so` (`passt_bionic`):
    `f42171416bc1e0d78029fd16cf3ec3cff53b642a62246b4507c1464fabf6f9f9`

## 4. Host JNI PTY, SHM Display, and Control-Pipe Bridges (GPL-3.0-or-later)

- Shipped libraries:
  - `lib/arm64-v8a/liborchestella_uml_pty.so` — source `app/src/main/cpp/uml_pty_jni.cpp`
    (SHA-256 `9c7f603bfa4e4ce0d61c7ea576a9d79f3ccaa5d1479a04a7648ca47c40c3429b`)
  - `lib/arm64-v8a/liborchestella_uml_shm.so` — source `app/src/main/cpp/uml_shm_jni.cpp`
    (SHA-256 `b6142762e0b68f82b589f05eb86baf4b0f17fd0dfd88bf90fe7a740d563bce1d`)
- Build control: `app/src/main/cpp/CMakeLists.txt`
  (SHA-256 `5fbe590d82d09132551e6d4e4cdaeaa80cf26c860c7a34605ba52fd5178c9d62`),
  linked with `-Wl,-z,max-page-size=16384` (16 KB PT_LOAD aligned).
- License: GPL-3.0-or-later (project root `LICENSE`).

### 4a. Guest-only PTY executable (shared by UML and QEMU)

- `terminal_pty_guest` is the separately built static ARM64 executable, not the
  host JNI library. Its project source is `guest-assets/agent/terminal-pty.c`
  (SHA-256 `ee109041e2a91b675754bfb0cdc57d6732f82be942b29b8889fcb6a894a420aa`,
  GPL-3.0-or-later). Its Linux PTY checks are in `guest-assets/agent/test_terminal_pty.py`.
- Build with `./gradlew :app:buildGuestTerminalPty` from the matching checkout.
  `app/build.gradle.kts` contains the full compiler and linker invocation.
  The NDK revision is pinned by `gradle/libs.versions.toml`. Consult the
  APK's `terminal_pty_guest.properties` for the exact NDK revision, source
  and binary hashes, and `notices/terminal-pty/NOTICE.txt` and
  `notices/terminal-pty/NOTICE.toolchain.txt` for NDK attribution.

### 4a-udp. UML guest relay for UDP and editor TCP

- `udp_relay_guest` is a separately built static ARM64 executable. It handles
  UDP datagrams and the editor's loopback TCP stream in the guest.
  The source is `guest-assets/agent/udp-relay.c`
  (SHA-256 `0205c5ae406c71ef1a743852f2e85e320a5cc3ec6d90c693276033b08cb844bb`,
  GPL-3.0-or-later). The host tests are in `guest-assets/agent/test_udp_relay.py`.
- Build with `./gradlew :app:buildGuestUdpRelay` from the matching checkout.
  Consult the APK's `udp_relay_guest.properties` for the exact NDK revision,
  source and binary hashes, and `notices/udp-relay/NOTICE.txt` and
  `notices/udp-relay/NOTICE.toolchain.txt` for NDK attribution.

### 4b. Optional QA Vulkan Remoting Host GPU Backend (W04-07, GPL-3.0-or-later)

- Profile identifier: `uml-vk-host-arm64` (staged optionally for isolated QA
  builds via `-Porchestella.uml.gpuBackendDir` into
  `lib/arm64-v8a/libuml_vk_host.so` and `assets/uml-gpu-backend-v1.sha256`).
- Project sources and build control (preferred form for modification,
  GPL-3.0-or-later):
  - `tools/uml-vk-host/src/uml_vk_host.c`
  - `tools/uml-vk-host/src/uml_vk_host_cmd.inc`
  - `tools/uml-vk-host/src/uml_vk_handles.h`
  - `tools/uml-vk-host/src/uml_vk_handles.c`
  - `tools/uml-vk-host/src/uml_vk_quota.h`
  - `tools/uml-vk-host/src/uml_vk_quota.c`
  - `tools/uml-vk-host/src/uml_vk_probe.h`
  - `tools/uml-vk-host/src/uml_vk_probe.c`
  - `tools/uml-vk-host/src/vk_remoting_proto.h`
  - `tools/uml-vk-host/codegen_vk_remoting.py`
  - `tools/uml-vk-host/build-uml-vk-host.sh`
  - `tools/uml-vk-host/uml-vk-host.lock.json`
- Build-time upstream registry input (no third-party runtime `.so` shipped):
  - `KhronosGroup/Vulkan-Headers` tag `v1.4.309`, commit
    `952f776f6573aafbb62ea717d871cd1d6816c387`, license `Apache-2.0 OR MIT`
  - `registry/vk.xml` SHA-256
    `26a2b1c954526c92fb4e2178e1b3ed3eddfacd6f1b64897c0e7ef6feebf30c82`
- Runtime linkage and binary hardening: loads Android's platform Vulkan loader
  solely via `dlopen("libvulkan.so")` (zero `DT_NEEDED` on `libvulkan.so`),
  16 KB `PT_LOAD` aligned with `GNU_RELRO`.
- Pinned product (`UmlKernelAssets.GpuBackend.PIN_MANIFEST`):
  - `lib/arm64-v8a/libuml_vk_host.so` (`uml-vk-host`):
    `c4d613e59fedd061b57a738f1c871f428cceb9077997353570b8c00b0a133b1a` (190,288 bytes)

## 5. Stub Attribution Record

- Both packaged names identify the same 2,056-byte product. The pinned
  [SKAS Makefile](https://github.com/Raymer8639/linux-um-arm64/blob/169b17ff3f66d507cb137b770ceb1fd9f4547a32/arch/um/kernel/skas/Makefile)
  and the captured arm64 link command identify `stub_exe.o` as the single
  link input and use `-nostdlib`. Kbuild's separate `stub_exe_embed.o` rule
  embeds the completed executable into the kernel.
- The pinned [stub source](https://github.com/Raymer8639/linux-um-arm64/blob/169b17ff3f66d507cb137b770ceb1fd9f4547a32/arch/um/kernel/skas/stub_exe.c)
  and the fork's [COPYING](https://github.com/Raymer8639/linux-um-arm64/blob/169b17ff3f66d507cb137b770ceb1fd9f4547a32/COPYING)
  establish the Linux GPL-2.0-only attribution for both packaged copies.
  The project GPL-3.0-or-later relink recipe controls link flags. The stub
  link inputs come from Linux alone.
- Technical attribution recorded under the maintainer's W06-06 advance
  authorization. Separate human signature is unrecorded.

## 6. Corresponding Source Archive and Offer

`tools/release/uml_corresponding_source_manifest.json` names the upstream
source archives, recipes, license texts, Gradle and CMake inputs, JNI
sources, and QA GPU and SHM materials. Generate and verify the archive
against the exact commit used for the APK. The following commands are for
public APKs that ship the full profile in addition to the fast profile. Omit
--include-full-profile from both commands for fast-only releases. Use
--include-qa instead only for isolated QA builds that include graphics.

```sh
python -B tools/release/uml_corresponding_source.py package \
  --revision "$SOURCE_COMMIT" --upstream-dir "$UML_UPSTREAM_SOURCES" \
  --include-full-profile --out-tar "$UML_SOURCE_ARCHIVE" --out-index "$UML_SOURCE_INDEX"
python -B tools/release/uml_corresponding_source.py verify-bundle \
  --revision "$SOURCE_COMMIT" --require-complete --include-full-profile --tar "$UML_SOURCE_ARCHIVE"
```

Publish the matching archive and SHA-256 alongside public binaries. The
written-offer channel is in `guest-assets/SOURCE-OFFER.txt`. The package's
source index records the Git commit and a complete member inventory.
