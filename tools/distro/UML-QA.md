# ARM64 UML system trials

These commands create disposable ext4 images. They never import a workstation
volume. A successful trial grants no wizard or release eligibility. Keep disks,
signing evidence, APKs and raw logs outside the checkout. Use Python 3.11+,
GNU tar, squashfs-tools, e2fsprogs, gpgv, python3-cryptography and an ARM64
cross compiler on Linux. Build under a new directory on a Linux filesystem
with support for Unix owners, modes and symlinks. Run preparation as root in
an isolated build environment to preserve the original ownership.

## Preflight

The [registry](uml-trials-v1.json) supplies five direct sources. The Fedora,
AlmaLinux, Rocky and openSUSE trials inherit their final artifact pins from
the existing derivation locks. [Review the declared layouts](uml_rootfs_lint.py)
alongside any pin change. All checks are read-only. Only `--urls-only` and `--range-only` make
network requests. None of these checks opens an Android transport.

```sh
python3 -B tools/distro/preflight_uml.py --lint
python3 -B tools/distro/preflight_uml.py --profile void --archive "$VOID_ROOTFS"
python3 -B tools/distro/preflight_uml.py --profile void --directory "$UNPACKED_ROOT"
python3 -B -m unittest discover -s tools/distro -p test_preflight_uml.py
# Explicit, network-dependent diagnostics only
python3 -B tools/distro/preflight_uml.py --urls-only --profile void
python3 -B tools/distro/preflight_uml.py --range-only --profile void
python3 -B tools/distro/preflight_uml.py --urls-only
```

* `--lint` is the offline default. It rejects duplicate JSON fields, inconsistent
  platform, variant, init, signer metadata and source pins. Preparation uses
  the same gate before selecting the input.
* `--urls-only` checks the registry URL, Ubuntu's dated pin and the recorded
  upstream inputs of Rocky, Fedora and openSUSE. Each uses its own expected
  size. Fedora's signed WSL input and the converted root filesystem have
  separate hashes. AlmaLinux is pinned by OCI manifest and layer digests.
  It has no single archive URL, so the report labels it `oci_digest_only`
  and an explicit request for that archive exits 1 without any network
  request. A failed probe exits 1 after reporting the rest.
  The [manual workflow](../../.github/workflows/uml-source-preflight.yml)
  is independent of offline CI and uses the same fixed choices.
* `--range-only` requires a 206 response and one byte at offset 32768 with
  the pinned total size. A 200 response requires restarting from zero.
  Neither this check nor HEAD proves a complete download or a valid signature.
  TLS certificate failures and unexpected TLS EOF are separate results.
* Source and range reports identify the host observation and a suggested
  `next_step`. App and guest networks stay `untested` even on success.
  Check DNS, TLS, clock and connectivity from the failing environment.
  Host HTTP 404 calls for reviewing the dated snapshot. Retain the signed
  local input. NixOS and openSUSE redirects must preserve the build path.
  A new Leap build needs its own reviewed archive, detached checksum
  signature, key, SBOM and derived rootfs pins.
* The ordinary probe requests HEAD with identity encoding. An omitted length or
  unsupported HEAD allows a one-byte range request. Each request has a
  ten-second socket timeout. At most three redirects to reviewed HTTPS
  hosts and two transient retries are allowed per URL. A missing snapshot,
  unexpected mirror, changed size or longer Retry-After requires operator
  review. Preserve signed archives. Never update locks from response headers.
* `--archive` requires the complete byte count and SHA-256 before streaming
  tar entries or reading selected squashfs paths. `--directory` checks the
  required files in a quiescent POSIX build root. Neither runs a guest
  executable, follows guest symlinks into the host or repairs modes. The
  NixOS path checks the exact store link and content of init, activate and
  Bash without creating /etc. The trial builder checks both stages before
  adding its own files. These targeted checks do not certify every archive
  entry, replace the signature checks below or demonstrate a successful boot.

Design references include the [LinuxOnAndroid URL check](https://github.com/devwithzachary/LinuxOnAndroid/blob/main/scripts/test_distro_installations.sh)
and the [Droidspaces offline metadata lint](https://github.com/Droidspaces/Droidspaces-rootfs-builder/blob/main/scripts/generate_rootfs_json.py).

## Debian 13 offline dependency cache

Run the read-only checker immediately before using the reviewed QA cache.
It requires the pinned Debian seed, its archive keyring and the original
cache identified by `REFERENCE` in [the verifier](verify_debian_cache.py).
It does not install packages, access a device, download files or change pins.

```sh
python3 -B tools/distro/verify_debian_cache.py --seed "$SEED" --reference "$CACHE"
python3 -B tools/distro/verify_debian_cache.py --seed "$SEED" --reference "$CACHE" --candidate "$NEW"
```

The earliest [signed expiry](https://manpages.debian.org/trixie/apt/sources.list.5.en.html)
controls the result. `expiring` is a warning within 72 hours, adjustable with
`--warn-hours`. Future timestamps, missing dynamic expiries or reaching
the deadline fail the check. Only the stable trixie suite may omit expiry.
For a refresh, obtain signed InRelease and matching main/binary-arm64/Packages
for trixie, trixie-updates and trixie-security from Debian in a separate
bundle. Preserve all 25 paths and the exact 23 package contents. Recheck
the candidate against the original, which can still provide the rollback
floor after expiry. Review the `renewed` suites and new deadline before use.
An unchanged cache cannot extend a deadline. Keep the original and recheck
the chosen bundle each time.

## NixOS 26.11

Use the Linux Containers ARM64 image, signed catalog and detached signature
from the same build as [the trial registry](uml-trials-v1.json). The moving
image server may retire dated artifacts. Preserve the original signed inputs.
Supply a binary OpenPGP public keyring. Preparation requires both signatures
from the pinned fingerprint and checks the signed URL, size and SHA-256.

```sh
python3 -B tools/distro/prepare_uml_trial.py nixos "$SQUASHFS" "$OUT/nixos" \
  --index "$SIGNED_IMAGES" --signature "$SQUASHFS_ASC" --keyring "$LXC_KEYRING"
```

Stage 1 mounts the early filesystems and stages a temporary systemd unit in
/run. The distribution manages /etc and registers the store. The first boot
uses the vendor init. Later boots resolve the selected
[NixOS system profile](https://nixos.org/manual/nixos/stable/index.html#sec-rollback).
The offline [derivation](nixos/system.nix) builds a second top-level system
from the pinned store, reusing the original packages and adding one systemd
unit. There is no channel fetch, full nixpkgs rebuild, live switch or kernel
upgrade. The trial deliberately skips a full multi-user boot and networking.

1. Check PID 1, the active configuration, the daemon, the read-only store and
   UID 1101. Have the user persist a private marker. Build and select generation 2.
2. Activate generation 2 at cold boot. Start its service as UID 1101 and check
   the file it wrote. Roll back /nix/var/nix/profiles/system using nix-env.
3. Boot generation 1 again. Verify both files, the absence of the service and
   the retained second store path. Require distinct boot IDs, the exact chain
   of running and selected configurations, and successful shutdown.

A Nix executable, a user profile rollback or an older two-boot image cannot
satisfy these checks. Cross-check the pinned third-party rootfs lock, catalog
and detached signature digests, full second-generation store paths, and system
versus user profile separation using:

```sh
python3 -B tools/distro/nixos/verify_generation.py check-lock
python3 -B tools/distro/nixos/verify_generation.py inspect-cold "$COLD_GZ" \
  --raw-sha256 "$RAW_SHA256" --size 2415919104 --boot1-log "$BOOT1_LOG"
```

Use the log from the first boot of the same run. The inspector checks the
build line, trial nonce, both profile links, rollback, user and service receipt.
It checks SQLite integrity and foreign keys, binds the exact builder to the
second system through DerivationOutputs, and traverses Refs for both systems
and the derivation, including cycles. The lock covers sorted dependency paths,
NAR hashes and sizes from ValidPaths, and the on-disk store entry names, modes
and file sizes. Registration timestamps and SQLite row IDs are excluded.
The inspector also checks the bytes of the derivation, both init and activate
scripts, the service unit and its Bash and coreutils binaries, including the
intermediate symlinks. It does not reserialize every package into a NAR.
Recheck these pins independently before accepting a different container build.

## Void musl

Use the 20250202 ARM64 musl ROOTFS with its signed release files. Retain
the original filename and a verification subdirectory containing vkey
(release public key), vsha (checksums) and vsig (signature). Rebuild the QA
agent using the Ubuntu 24.04 toolchain versions in [build_void_agent.py](build_void_agent.py).
The source and executable hashes are checked independently. The object and
build receipt remain local. Only the executable is selected in the isolated
wizard. There is no signed binary distribution or change to the bundled
initramfs.

```sh
python3 -B tools/distro/build_void_agent.py "$OUT/agent"
(cd "$XBPS_CACHE" && sha256sum -c "$LOCK")
python3 -B tools/distro/prepare_uml_trial.py void "$VOID_ROOTFS" "$OUT/void" \
  --void-agent "$OUT/agent/void-runit-agent" --void-repo "$XBPS_CACHE"
```

Set LOCK to the absolute path of [void/xbps.sha256](void/xbps.sha256).
Cache its named artifacts from the
[Void ARM64 repository](https://repo-default.voidlinux.org/current/aarch64/).
The index is mutable. A mismatch requires a matching snapshot or a separately
reviewed lock update. Do not accept a new key or substitute an unsigned index.

The guest captures both XBPS sync streams before printing an outcome. Failure
or ambiguous output emits `XBPS_INDEX=unknown` with a reason and stops before
planning. It checks a fresh in-memory listing from the fixed source against
the only configured signed repository on disk. A matching package count is a
consistency check. Package verification still belongs to XBPS.

The optional recovery fixture serves only those files inside the guest on
loopback. XBPS uses the ROOTFS keys. The first boot checks refusal without
approval and cuts a package response at 32 KiB during the
[download-only phase](https://man.voidlinux.org/xbps-install.1). The installed
version must stay unchanged. The next boot must request the remaining bytes
from offset 32768, complete the self-update and use tree as an ordinary user.
The third verifies the installed packages, user
file and previous runit shutdown marker. Each shutdown uses the rebuilt agent.
This covers transport failure before unpacking. It does not simulate a torn
package database or a mirror which lacks support for byte ranges.
`run_uml_trial.py` tags Void receipts with `interruption_kind` and refuses to
treat any output containing unpacking or configuring lines as a safe
pre-unpack `download_interrupted` pass.

### Disposable write interruption

For the separate **destructive negative control**, pass `--void-write-fault`
when preparing a **new** Void disposable trial with the same signed inputs.
Use this flag again with `run_uml_offline.py` or, only in an authorized device
window, `run_uml_trial.py`. Keep the clean recovery fixture intact. Never
select a normal instance, a user backup, `--restore` or `--userspace` here.

```sh
python3 -B tools/distro/prepare_uml_trial.py void "$VOID_ROOTFS" "$OUT/write-fault" \
  --void-agent "$OUT/agent/void-runit-agent" --void-repo "$XBPS_CACHE" --void-write-fault
python3 -B tools/device-validation/run_uml_offline.py "$OUT/write-fault" "$FULL" "$IMAGE" \
  "$RESULTS" --void-write-fault
```

The guest requires a separate pass 4 and a fresh disk. The same shutdown
request is supplied with a missing agent, with a missing token file, and
finally with a valid agent and token. Only the last case may acknowledge
power and reach runit stage 3. Before the fixture approves the update it
compares the package database, installer, libc and libcrypto digests. The
download-only phase must also leave those files unchanged. The local
repository then stops. A [file size limit](https://man7.org/linux/man-pages/man2/getrlimit.2.html)
on the installer child interrupts the signed update while unpacking
libcrypto. The service requires exit 153, a new libc, the exact 4 MiB
libcrypto prefix and the original package database and installer.

A passing negative control means the disk must be discarded. Neither
a clean filesystem check nor an unchanged package database qualifies
this volume for a retry. Recover by staging a fresh copy of the verified
pre-update trial, then run the normal three-boot recovery check above.
This exercises isolation and cold recovery, without claiming in-place
repair of a damaged XBPS transaction or an Android power loss.

Observed full-profile boot warnings on Void musl (4 KiB host, 16 KiB guest):

| Warning | Kernel / Package Origin | Functional Impact |
| --- | --- | --- |
| `kexec_load_disabled` missing | Full UML defconfig omits kexec | None in UML; cannot load a second kernel via kexec |
| `yama/ptrace_scope` missing | `CONFIG_SECURITY_YAMA` is unset (even though `CONFIG_LSM` lists `yama`) | No Yama ptrace restriction inside guest; UML outer sandbox and DAC remain active |
| `perf_event_paranoid` missing | Full UML defconfig omits `CONFIG_PERF_EVENTS` | Hardware/kernel `perf` counters unavailable inside guest; normal builds/services unaffected |
| `/sys/kernel/security` mount missing | `CONFIG_SECURITYFS` is unset | Informational stage-1 warning only; Landlock/DAC unaffected |
| `WARNING: tzdata-2025a_1: invalid provides: py3:tzdata-2025a` | Upstream Void `tzdata-2025a_1` package metadata | Non-fatal XBPS metadata warning; does not block self-update, `tree`, or `xbps-pkgdb` |
| `Warning: tempdir .../cache/trial-.../tmp is not on tmpfs` (physical device only) | Android app-private `cache/` resides on device storage (ext4/f2fs), not tmpfs | Performance/informational warning only (not a failure); UML `PROT_EXEC mmap`, `cycle counter`, and `seccomp` stay `OK`; private `umask 077` dir is removed after run |

Guest ordinary-user identity checks intentionally use two layers: runtime
provisioning (`UmlInstanceRootfsProvisioner.prepareUserConsole` and
`UmlPersistentGuestScripts.READ_CONSOLE_USER`) enforces non-root (`uid > 0`
and `gid > 0`), whereas QA acceptance probes (`W0211Runit.java`,
`W0105FullValidationProbe.java`, and `w0211_distro_guest.sh`) additionally
require `uid >= 1000` for the ordinary `orchdev` account.

Verify the isolated Void QA agent source and hash locks (never modifies the
release QEMU `guest_agent_runtime.json`):

```sh
python3 -B tools/distro/verify_void_agent_lock.py
```

The wizard defaults new Void instances to an ordinary account with sudo off.
Existing volumes retain their login path. The W0211 management suite needs
a separate disposable orchdev instance with sudo explicitly enabled. Its
console still starts as orchdev. XBPS self-update additionally requires
w0211_update_xbps=true for the online sample. Do not run that suite on a
personal volume. The loopback fixture runs independently of the wizard.

## Execute the trial

For local checks use QEMU system ARM64 and cpio. The outer Linux machine has
no NIC. Its unprivileged UID 1000 runs the pinned full UML kernel, which boots
the actual distribution. Set FULL to the directory containing linux-full and
stub_exe_full. IMAGE is the matching ARM64 Linux host kernel. TRIAL names
the prepared directory. Add --restore to boot the final pass from a verified
local cold copy. The offline test does not exercise Android or SAF.

```sh
python3 -B tools/device-validation/run_uml_offline.py "$TRIAL" "$FULL" "$IMAGE" "$RESULTS" --restore
```

Only during an authorized physical-device window, verify the idle 4 KiB ARM64
device and matching installed QA build first. The command below performs no
install. Use w0211 for the corresponding isolated purpose. It checks the APK
and full payload, stages a private random copy, verifies both disk hashes and
releases only that trial's files. Keep normal instances stopped throughout.

```sh
python3 -B tools/device-validation/run_uml_trial.py --purpose w04 --app-apk "$APK" --trial "$TRIAL"
```

Both phone runners use the same `Phone.stage(directory, record)` implementation.
It binds a single online transport and Android user 0, creates an exclusive
private directory and sends at most 8 MiB per block. The receiver creates
each input with mode 0600. The [ADB client implementation](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/client/commandline.cpp#1823)
copies stdin to `exec-in` without reporting the remote program's exit code.
The host therefore verifies file identity, length and SHA-256 before appending
each block. It checks the complete compressed and raw files before boot.

If the append reply is missing, the host checks the actual remote length
and recomputes the digest of the matching local prefix. It can reconcile
up to two ambiguous appends in the same session. A short or corrupt block,
wrong prefix, changed user, changed transport or replaced path stops staging.
The original cold image stays read-only. Do not reuse a directory by setting
`leaf` or `owned` on a new object. On failure, keep the local receipt and
inspect the named private directory after re-establishing exclusive custody.
An unverified partial disk cannot boot or be automatically removed. Retry
with a new private directory only after accounting for the interrupted copy.

For the dedicated three-boot audits use an external, unlinked evidence
directory and a current platform-tools client with transport IDs. The lab
alias is fixed. Each invocation binds one live connection in memory and
checks it again. Comparisons between invocations cover the alias, build,
profile, file inventory, rotation, font scale and display timeout. A change
blocks a successful handoff and retains both snapshots for manual review.
The tool never restores older settings. Confirm physical custody separately. Use a new
directory for a new baseline and a fresh positive attempt number for retries.
The audit refuses to replace earlier evidence.

```sh
audit() {
  python3 -B tools/device-validation/device_audit.py "$@" --purpose w04 \
    --apk "$APK" --out-dir "$RESULTS" --adb "$ADB"
}
audit before --expected-instances "$COUNT"
audit void --trial-dir "$VOID_RECOVERY"
audit nixos --trial-dir "$NIXOS_TRIAL"
audit after --expected-instances "$COUNT"
```

Void requires the signed loopback recovery fixture. Its logs must show the
two full index GETs per sync, actual cutoff, resumed range, update and shutdown stages. The NixOS audit
requires e2fsck and debugfs on the host, plus room for the compressed backup
and a full inspection copy. After the second shutdown it exports a cold disk,
checks the raw digest, filesystem, store and user evidence, and boots the
third pass from a separately staged and verified volume. Both temporary
device directories are tracked for release. This lab flow does not exercise
the app wizard, Android document picker or workstation archive recovery.

Run the host regression tests without a phone.

```sh
for name in test_device_audit test_nixos_system test_uml_trial test_w0211_void; do
  python3 -B -m unittest discover -s tools/device-validation -p "$name.py" || exit 1
done
```
