# Host preparation for distro smoke

## DV-PVM-02b crossfire driver (`dv_pvm_crossfire.py`)

`dv_pvm_crossfire.py` drives the DV-PVM-02b crossfire path end to end: a real QEMU Alpine guest (the distcc client) reaches the production `DistccTcpVsockBridge` through gvproxy's hostIP mapping (guest `192.168.127.254:5103` → host `127.0.0.1:5103`), and the bridge forwards onto the protected Microdroid compiler payload over vsock. Both lanes live under the production `DualLaneCoordinator`; the `compiler-crossfire` instrumentation launches them and publishes an evidence file (`files/avf-qa/pvm-compiler-<token>.json`) with `await_accelerator_ready`, `gate_ms`, `bridge_port`, `fallback_count`, `terminal_socket` and `instance_id`.

Phases (`--phase`, default `all`):

- `smoke` — `logcat -c`, `am start` the QA app's main activity, then capture the `OrchestellaAccelerator` lines (decision JSON, `payload-compiler present=`, `LANE_*` events). Mode/backend/reasonCode land in the summary; no decision line within `--smoke-deadline-s` records `DECISION_LINE_TIMEOUT`.
- `crossfire` — run the instrumentation (`qaMode compiler-crossfire`), foreground the QA app once the payload is ready, then open a guest console session on `localabstract:droidlayer-terminal-<instance_id>` via `adb forward tcp:0`: read `/etc/alpine-release`, `apk add distcc clang` (a clang major other than 22 aborts with `GUEST_CLANG_MAJOR_MISMATCH`), inject the fixture (9p downloads share first, console base64 chunks as fallback, path recorded), guest-local reference compile with the same `-O1` as the payload path, distcc compile through the bridge, link+run both objects in the guest, and return both `.o` files by console base64. Equivalence is judged on the host with `tools/compiler-equivalence/compare_objects.py --no-run`. `--repeat N` runs N rounds (fresh token each) and reports P50/min/max of the distcc and gate timings. A guest clang or distcc failure, a missing evidence field or an unconfirmed stop records a fixed failure code.
- `cleanup` — print the stayon restore, forward removal and guest fixture cleanup command list. The coordinating session owns the actual device operations.

Round gates, in order: STAT (`payload_code`), DOTO/`bytes_out`, the distcc client rc, the object landing on disk, and — since PVM-13 — the **local-fallback gate**: the client's own log is scanned for `failed, retrying locally` / `running locally instead` / `retried locally`; a hit records `remote_fallback=true` and fails the round with `REMOTE_FALLBACK_LOCAL_COMPILE` (distcc silently recompiling locally produces a real-looking object with rc=0 — only that log line betrays it). The host-side equivalence call additionally forwards `--expect-producer <version>` (see `tools/compiler-equivalence/README.zh-CN.md`): the remote object must carry the payload toolchain's `.comment` fingerprint or the verdict is DIFFERENT. The download transport probe speaks a length-prefix protocol (an 8-byte ASCII length, then bytes; the guest reads exactly that many) because gvproxy does not propagate the device side's FIN — a FIN-waiting guest was what hung every earlier probe.

Relationship to `dv_pvm_compiler.py`: the `Adb` wrapper, `build_fixture` (2000 functions, ~92 KB, the 1 MB AXP1 frame budget is refused before a run) and `foreground_qa_app` are imported from it, so there is exactly one definition of each. This driver adds the guest console client and the crossfire orchestration only.

Prerequisites: the QA app and test APK are installed and the payload compiler is baked in (as in DV-PVM-02a); the QA app holds one provisioned, stopped Alpine instance (created via the app UI or coordinator prep) — the instrumentation never creates instances and refuses with `QA_QEMU_INSTANCE_MISSING` otherwise. A gate timeout is the production fallback shape: the evidence carries `fallback_count=1` and `ACCEL_GATE_TIMEOUT_FALLBACK`, and the driver treats it as a failed round.

```powershell
python tools/device-validation/dv_pvm_crossfire.py --adb '<adb-path>' --serial '<serial>' --qa-package io.github.nyzeep.orchestella.qa.dvpvm --work-dir '<ascii-scratch>' --output '<evidence>/crossfire.json' --log-dir '<evidence>/logs' --phase all --repeat 3
```

Evidence hygiene matches DV-PVM-02: device serials never reach stdout or the summary; tokens are reduced to SHA-256 and the instance id recorded is the app-local UUID.

## Terminal keyboard tap regression

With an existing connected terminal in the foreground, `test_terminal_keyboard.py` dismisses the soft keyboard and taps two alternating points in the terminal viewport. It checks the Android IME visibility and verifies that `ModernTerminalView` owns the served input connection. It sends no guest text, changes no keyboard settings and never creates or deletes an instance.

```powershell
python tools/device-validation/test_terminal_keyboard.py --adb '<existing-adb-path>' --serial '<device-serial>' --output '<existing-external-evidence-directory>' --label terminal-keyboard-check --cycles 3
```

Use a fresh label for each run. The command exits nonzero on a visibility/focus failure, an unsupported diagnostic format or a missing foreground terminal. A successful result covers keyboard reopening only; separately verify command delivery, history scrolling and text selection. The only phone temporary file is the fixed UI hierarchy path used by this probe, removed at exit. Evidence contains safe state summaries, not terminal text or credentials.

`PrepareDistroSmokeInputs.java` prepares offline inputs through the production Java APIs. It does not run a guest binary, Gradle, Android, a device, or a network client. All four arguments are mandatory. Supported IDs come from `DistroCatalogRegistry`: `ubuntu,debian,fedora,arch,opensuse,almalinux,rocky`.

Compile with the existing JDK and cached build classes, without downloading anything. Example PowerShell (run from the repository root; choose a new external build directory):

```powershell
$smoke = 'D:/Development project(开发项目)/Orchestella开发目录/Orchestella/artifacts/quality-20261013/device-smoke'
$build = "$smoke/prep-tool-build"
New-Item -ItemType Directory -Path $build -ErrorAction Stop
$deps = 'W:/app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes;W:/runtime/contract/build/libs/contract.jar;W:/runtime/distro/build/libs/distro.jar;W:/runtime/instance/build/libs/instance.jar;W:/runtime/engine-qemu/build/libs/engine-qemu.jar'
$app = 'app/src/main/java/io/github/nyzeep/orchestella'
& D:/JDK17/bin/javac.exe -encoding UTF-8 -cp $deps -d $build tools/device-validation/PrepareDistroSmokeInputs.java "$app/DistroInstanceCreator.java" "$app/QemuRuntimeBootstrapper.java" "$app/GuestRuntimeProvisioner.java" "$app/DistroMirrorProvisioner.java" "$app/FirstBootProvisionPipeline.java"
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }
$batch = "$smoke/final-apk-batch"
New-Item -ItemType Directory -Path $batch -ErrorAction Stop
& D:/JDK17/bin/java.exe -Xmx512m -cp "$build;$deps" PrepareDistroSmokeInputs --apk 'W:/app/build/outputs/apk/debug/app-debug.apk' --inputs 'D:/Development project(开发项目)/Orchestella开发目录/Orchestella/artifacts/quality-20261013/distro-inputs' --output $batch --distros 'ubuntu,debian,fedora,arch,opensuse,almalinux,rocky'
if ($LASTEXITCODE -ne 0) { throw 'preparation failed; discard this partial batch after inspection' }
```

Choose the actual final APK explicitly. Output must be an existing directory within the date-specific external `device-smoke` root. Existing selected distro directories, `private`, `hostSparse`, or `plan.json` are refused. Failed batches have no published plan and are never resumed or overwritten. Compile the five current app source files above to avoid stale cached app bytecode; the four cached runtime jars must match the final build. No `android.jar` is needed for this preparation path.

`plan.json` is the ready signal and contains `schemaVersion`, APK hash/size, packaged entry hash/size, `privateCredentials`, and `instances`. Each instance records `distro`, `version`, `instanceId`, `relativePhoneDir` (`files/quality-smoke/<distro>-<shortid>`), hardware (2 vCPU / 1024 MB / headless for six smaller inputs; Arch 3072 MB), `memoryMinimumMegabytes`, `exclusiveScheduling` (Arch only), `baselineMandatory: true`, `mirrorSource: OFFICIAL`, `autoUpdate: false`, `rawBytes: 8589934592`, and the production creation `marker`. Runtime fields `kernel`, `initramfs`, and `baseInitramfs` contain output-relative `path`, `bytes`, and `sha256`; the first two files are `<id>/runtime/Image` and `<id>/runtime/initramfs-embedded.cpio.gz`. Control/terminal socket names and gateway IDs are independent; `gatewayPort: 0` means the driver allocates a distinct ephemeral listener for each gvproxy/NAT instance.

`private/credentials.json` has `schemaVersion` and `instances`, whose fields are `distro`, `instanceId`, `bridgeToken`, `guestPassword`, `username`, and `hostname`. Production FileStore metadata is also under `private/<id>/instances`. These files and the credential-bearing embedded initramfs are owner-only (0600/0700 on POSIX, verified owner-only ACL on Windows). Never print their contents, include them in reports/Git, or upload them. Retain synthetic QA credentials until acceptance; the main session owns cleanup.

`hostSparse/<id>/root-volumes/<uuid>.raw` only satisfies the bootstrap API. Do not push it. The production creator first creates a new verified 4096-byte marker seed; the tool retains it as `.creator-marker` and creates the same raw pathname with `CREATE_NEW + SPARSE`, extending to 8 GiB. This avoids allocating 8 GiB on Windows because the existing creator does not request the SPARSE flag. On the phone the main driver must create a fresh isolated directory and `root-volume.raw` exclusively (O_EXCL / no clobber), write the plan's exact ASCII marker, and truncate to `rawBytes`. Existing files must always fail. Push only the runtime kernel and embedded initramfs; use the final APK's existing native runtime for launch.

The APK's strict runtime manifest verifies all seven required runtime artifacts. `Image` is read from `assets/Image`; initramfs, `guest_init`, and `proxy_relay` are read from APK-root resources. Guest profile/provision/agent content is preserved from that APK. Rootfs inputs are read-only and verified against the trusted catalog by both creation and embedding. This host utility creates separate QA stores and does not alter the App's single running instance model.

## Finite phone smoke driver (main session only)

`run_distro_smoke.py` uses only Python's standard library and an existing adb. The worker that authored it does not operate the device. The main session first stops its current App VM, then supplies its serial and the installed APK's native directory, established through its own `pm dump` inspection. Example PowerShell, after preparing a new batch from the frozen actual APK:

```powershell
$smoke = 'D:/Development project(开发项目)/Orchestella开发目录/Orchestella/artifacts/quality-20261013/device-smoke'
$apk = "$smoke/verified-baseline-apk.apk"
$hash = (Get-FileHash -Algorithm SHA256 $apk).Hash.ToLowerInvariant()
python tools/device-validation/run_distro_smoke.py --plan "$smoke/final-baseline-batch/plan.json" --apk $apk --apk-sha256 $hash --serial '<main-device-serial>' --native-dir '<installed-native-directory>/lib/arm64' --output $smoke --distros 'debian,fedora' --parallel 2 --timeout 3600
```

`--apk-sha256` is mandatory and must match both the actual APK and public plan. The driver checks strict APK runtime manifest, all prepared artifact hashes/sizes, private/public instance identity, phone path/socket scope, credential separation, and memory metadata before adb work. Phone-side native QEMU/gvproxy and copied kernel/initramfs hashes must also match that APK/plan. No host root raw is pushed. The driver rejects an existing phone distro directory/raw and retains new phone raw/logs for diagnosis.

Each guest gets its own legacy gvproxy listener/NAT and abstract terminal/control/proxy sockets. YAML uses the current `NetworkGatewayDaemon.configuration()` stack fields, empty `forwards`, and omits `services` as requested for this QA path. There are no LAN listeners or forwarding API calls. Gateway readiness requires its owned process and actual waiting-for-clients log, with the listener table as an optional fallback. Android `/proc/net` denial is recorded as `networkTableAvailable: false` and a sanitized command diagnostic; it does not stop launch. Actual bind errors or process exit fail at the gateway stage. It never opens the single-client gateway listener as a probe. `--port-base` defaults to 24000, with one distinct port per selected guest; an already bound port is refused.

The driver creates a unique `/data/local/tmp/quality-smoke-qa-run-<id>-<distro>` staging directory for explicit kernel/initramfs/launch files. After run-as copies and verifies the payload into fresh owner-only app storage, staged kernel/initramfs are immediately removed. Cleanup removes only that staging directory's three named files, its own adb forwards, and processes whose PID/start-time/command line match the new QA directory. No app-private disk or directory is deleted. `nohup` output is isolated in per-guest `.stdout.log.txt` files, and PID metadata is explicit. Gateway YAML is written with quoted `printf` plus noclobber; no Android heredoc temporary file is needed.

Initial HELLO retries back off through 1, 2, 4, 8 and 15 seconds (15-second cap), with a `--startup-timeout` budget of 3900 seconds, always capped by the per-guest overall `--timeout`. The same read/write pump reads replies between retries. Only this initial handshake tracks each partial send's exact byte offset, tolerates temporary write pressure for at most 10 seconds per frame, and finishes a partly written repeat before returning an acknowledgment. `initial-hello-write-timeout` is a HELLO transport/setup failure, not a distro baseline verdict. Results expose only safe counters `initialHelloFrameCount` and `initialHelloWriteWaits`. The reduced retry rate accommodates verified large rootfs hashing and bounded unpacking without flooding a not-yet-running guest agent. Normal RESIZE/POWER waits remain 15 seconds. Duplicate READY messages cannot acknowledge RESIZE or POWER. An ADB local TCP accept alone does not prove that the remote QEMU abstract socket is bound. During the first HELLO only, an immediate EOF/reset may reconnect within 30 seconds if no control response bytes and no terminal bytes have been observed. Each retry closes its sockets and joins the old sole terminal reader before reconnecting to the same owned forwards; the same terminal log is appended. Partial control replies, any terminal output, and failures after authentication are not retried. Results record `initialChannelAttempts`, `initialChannelReadiness`, and `initialHelloAcknowledged`; exhausted setup reports `initial-channels-not-ready` at the HELLO stage. This does not probe gvproxy's single-client listener. The terminal is continuously read with an incremental UTF-8 decoder, without writes until an actual shell prompt (`❯`, `#`, `$`, or OSC133 B) and explicit baseline-ready state are observed. Expected recovery bootstrap is allowed. Explicit failed/action-required provisioning or a kernel panic fails. CSI/OSC sequences are removed for probe parsing. One nonce probe checks native PID1, cgroup2, DBus/SSH service activity, package manager, official host DNS, exclusive QA root write plus sync, and the persistent ready state. Every check and the complete begin/end marker block must pass; echoed command text does not count. Successful probes reauthenticate HELLO on the same control connection (one-second retries, at most 60 seconds) because native handoff can restart the agent and discard the recovery session's authentication. They then request controlled poweroff and verify QEMU exits. Known bridge errors retain a fixed public reason, such as `control-rejected-unauthorized` or `control-rejected-malformed-command`; unrecognized response payloads remain hidden.

`--timeout` defaults to 1800 seconds per guest (3600 is available); `--parallel` defaults to 2, limited to 1 or 2. Arch always runs alone and has explicit 3072 MB in the plan because its 829 MB embedded rootfs needs room for both initrd and extracted input. The minimum is `max(1024, ceil(2 * initramfsBytes / MiB) + 512)`; an under-sized plan is refused rather than silently overridden. Results go into a new `qa-run-<id>` directory under the existing `--output` root. Public JSON and terminal/native log tails are sanitized. Failed adb commands retain their label, exit code, elapsed time, and last 8192 bytes of sanitized stdout/stderr in `commands[].diagnostic`, while host credentials remain read-only in their private JSON. Guest DNS/package work is confined to its ordinary outbound NAT. Device behavior remains for the main session to validate.

For the next driver process, fixed readonly progress sampling defaults to `--progress-interval 60`. Set it to `0` to disable automatic sampling. A manual request is an empty regular file at `<qa-run>/<distro>/progress.request`; its contents are never read or executed. The driver sends only the fixed `QA_PROGRESS_DIAG` command: PID1 name, provisioning state, and the last 20 lines of `/var/log/orchestella-provision.log.txt`. It uses the existing terminal connection during HELLO/baseline waits and requires an OSC133 B prompt observed within the last 60 seconds, with no subsequent OSC133 C. Without an available prompt the request stays pending. Baseline-ready or the guest deadline stops new diagnostics.

Processed requests are atomically renamed to unique `progress.request.<sequence>.<uuid>.processed` receipts. Each sample is preserved separately in `progress-0001.json`, etc., with source, timing, status and sanitized output; `terminal.log.txt` also retains the sanitized stream. Results mark `readonlyProgressUsed` and list `progressSamples`. A diagnostic that does not complete within 15 seconds records a timeout without declaring provisioning failed. The full smoke probe waits for the pending diagnostic and a fresh prompt; its seven checks and nonce success markers remain independent. No second terminal client or reader is created. Existing running processes do not reload this change.

When baseline explicitly fails, the driver collects one final fixed diagnostic before cleanup, writes `failure-progress.json`, and records `failureProgress` in the failed result. It waits at most 15 seconds, capped by the overall deadline. An old but unconsumed complete OSC133 B is eligible even beyond 60 seconds; subsequent C, a consumed/incomplete prompt, or a visible input request blocks sending. A pending fixed diagnostic is completed rather than overlapped. Missing end markers record a timeout and never count as success. NUL bytes are removed only from the display/parser view; the sanitized original terminal stream is retained in `terminal.log.txt`. The failure outcome and seven-check success criteria remain unchanged.

## Explicit failed-QA resume

Use this only for a failed QA instance that the driver created. Keep the original plan, its private credentials/FileStore metadata, runtime files, and the per-distro failed `result.json` plus host `launch.sh`. The original run's aggregate `results.json` is optional while other guests are still running. A successful result, a never-started QEMU, unknown identity, changed credentials, or unverified current original-PID state is refused. A historical `cleanupError` remains intact in the original result and is carried into new audit fields `historicalCleanupError` and `requiresCurrentCleanupVerification: true`; it does not replace the mandatory phone-side stopped-PID verification. Only a successful resume preparation sets `currentCleanupVerified: true`.

After freezing the corrected actual APK, recompile the preparation tool and rebootstrap into a new empty output root with the original plan:

```powershell
& D:/JDK17/bin/java.exe -Xmx512m -cp "$build;$deps" PrepareDistroSmokeInputs --apk $apk --inputs 'D:/Development project(开发项目)/Orchestella开发目录/Orchestella/artifacts/quality-20261013/distro-inputs' --output "$smoke/resume-inputs" --distros 'almalinux,opensuse' --resume-plan "$smoke/original-batch/plan.json"
python tools/device-validation/run_distro_smoke.py --plan "$smoke/resume-inputs/plan.json" --apk $apk --apk-sha256 $hash --resume-plan "$smoke/original-batch/plan.json" --resume-results "$smoke/qa-run-<original-id>" --serial '<main-device-serial>' --native-dir '<installed-native-directory>/lib/arm64' --output $smoke --distros 'almalinux,opensuse' --parallel 2 --port-base 24470 --timeout 3600
```

`--resume-plan` on Java loads and cross-checks original plan/credentials against the original production FileStore instance, then calls the existing bootstrap API with the same UUID, credentials, hardware and original host sparse path. It does not call the creator or write the old raw/metadata. New public plan fields `resumeFromPlanSha256` and `resumeFromApkSha256` link the explicit old source. Each resumed row also records `hostSparseSourcePlan` (`path` relative to the approved `device-smoke` root and `sha256`), pointing to the original fresh QA plan. `hostSparseRoot` remains relative to that original plan's batch; `hostSparseRootBase: resume-source-plan` identifies this reference. Repeated resume works even when the immediately preceding plan has no sparse raw of its own. The tool resolves the original FileStore raw only inside the approved root and the exact `hostSparse/<distro>/root-volumes/<uuid>.raw` layout, then cross-checks the original fresh plan, original instance/credentials/hardware, 8 GiB size, creation marker and retained `.creator-marker` seed. An existing provenance pointer must match; legacy resumed plans without it are accepted only after these original-source checks. No arbitrary approved-root file becomes a raw input. The new batch's private metadata and credentials are owner-only.

Python requires both `--resume-plan` and `--resume-results`. It checks old/new identity, unchanged credentials, original plan link and retained failed result. The source must remain within the approved external root. Before replacing phone runtime files, it verifies the phone's original launch SHA against the original host launch file, original kernel/initramfs hashes against the old plan, the new staged payload/native hashes against the new APK, and no symlinks. The original raw must remain 8 GiB and have the ext4 superblock magic; both old PID/start-time records must no longer identify a live process. Unreadable live-process metadata fails closed.

Only eight named runtime/config/PID/log files move into a new `previous-run-<uuid>` archive under that same QA phone directory. New runtime files are published without replacing an existing file. The raw is never written, moved, marked, formatted or truncated by the resume shell; its inode and size are checked before and after staging. The guest must emit `DROIDLAYER_ROOT_VOLUME_RESTART version=1` and must not enter root assembly format/unpack. Full baseline and all seven probe checks plus controlled poweroff are still required. New results record original-result hash, previous-file archive name, `rootRawPreserved`, `rootRestartObserved`, and APK/plan/launch hashes. Device filesystem preservation remains for the main session to validate; the worker's resume checks use host fixtures and simulated channels only.

If Arch was interrupted during assembly rather than package provisioning, add explicit `--resume-assembly` with `--distros arch` and both resume source arguments. The old/new catalog rootfs hashes must still match. In this mode the driver requires the guest's exact `DROIDLAYER_ROOT_VOLUME_RESUME phase=assembly preserving-filesystem` marker before permitting unpack; the existing guest verifies its persisted assembly marker against the trusted rootfs hash. Formatting is always rejected, and all baseline/probe checks remain required. This option is refused for other distros or mixed batches. The default resume mode continues to require a completed-root restart and refuses reassembly.

For owner inspection of a failed openSUSE cold boot, add `--recovery-diagnostics --distros opensuse` to the explicit resume command. Both original source arguments and all APK/instance/credential/phone SHA/ext4/PID ownership gates remain mandatory. Mixed batches, implicit distro selection, fresh mode, and `--resume-assembly` are refused. Prepare the same-instance inputs from the corrected frozen APK containing the explicit guest recovery branch first; this driver flag only appends `orchestella.recovery=1` to QEMU's kernel command line.

After authenticated HELLO and RESIZE, this mode waits up to 60 seconds for an unconsumed complete OSC133 B prompt (and a preserved-root restart marker), then sends exactly one fixed readonly command: PID1 name, provisioning state, the last 40 package log lines, `journalctl --no-pager -b -1 -n60`, and `/etc/fstab`. It accepts no command text, never sends the seven-check root-write probe, and does not infer readiness from a recovery shell. Complete `QA_RECOVERY_DIAG`/`QA_RECOVERY_DIAG_END` output is required within 60 seconds, capped by the guest overall deadline; the sanitized output is saved to `recovery-diagnostics.json`. Normal progress IPC is disabled in this mode to prevent competing commands.

Per-instance and summary results explicitly record `diagnosticOnly: true`, `baselinePassed: false`, `diagnosticsCollected`, and always `passed: false`. After collection the normal re-HELLO and controlled POWER acknowledgment/exit checks run, followed by owned cleanup. Per-instance `diagnosticOperationSucceeded` and summary `operationSucceeded` describe only that operation. Exit code 0 means collection and shutdown/cleanup succeeded; it does not mean openSUSE passed baseline validation. Missing prompt/end markers, failed HELLO/POWER acknowledgments, or cleanup failures produce exit code 1. The main session owns device execution; this mode was verified by the worker with host-only simulated channels.

To explicitly retry baseline installation on that preserved openSUSE QA root, add `--recovery-retry` alongside `--recovery-diagnostics --distros opensuse` and both resume source arguments. Without the new flag recovery diagnostics remain readonly. The retry sends one fixed foreground `orchestella-guest-provision --retry` call on the existing terminal, then serially records its exit code, a separately delimited final state, the last 40 package log lines, previous-boot journal and fstab. It accepts no external command text and does not recreate or re-extract the root. This authorized operation can install packages through the guest's ordinary network path and retain its cache.

Retry collection uses the remaining overall `--timeout` (up to 7200 seconds), rather than the readonly collector's 60-second bound. A matching zero command/end return code and final persisted `status=awaiting-init` or `status=ready` are required for `retryCheckpointReached: true`; historical ready lines in package logs do not count. Package failure still saves complete terminal output and `recovery-diagnostics.json` before controlled POWER/owned cleanup. Results add `ownerOperation: baseline-retry`, `retryExitCode`, `retryState`, and `retryCheckpointReached`. They retain `diagnosticOnly: true`, `baselinePassed: false`, `distroPassed: false`, and `passed: false`; awaiting-init confirms a package checkpoint, not native services readiness. `operationSucceeded`/exit 0 require that checkpoint, complete collection and successful controlled shutdown/cleanup. Failed packages, missing end markers or shutdown errors leave the operation failed.

An earlier completed openSUSE diagnostic result can be an explicit resume source even without `failedStage`, provided it is diagnostic-only, baseline-not-passed, has collected diagnostics and a successful controlled diagnostic operation, retains the raw, and contains matching APK/plan/launch hashes. The original identity/credentials/runtime/phone/PID ownership checks still run. A successful distro result, incomplete diagnostic, fabricated baseline pass or missing source hashes is refused. Use the most recent QA run and its matching plan so phone runtime hashes reflect the last attempt.

## Wave 03 Terminal Experience Probe (`run_w03_terminal_validation.py`)

The host runner supports `textview` and `canvas` for Alpine/fast, Ubuntu/full, and Debian/full. It validates the app and test APKs with the W02·01 guard and uses `adb install -r -t` for `io.github.nyzeep.orchestella.qa.w03` and its `.test` package. `--skip-install` uses the existing pair. The runner checks installed APK bytes and the exact instrumentation registration before the probe and again before writing a result.

Build the APK pair with `-Porchestella.buildChannel=qa -Porchestella.buildPurpose=w03`. Both the app and accelerator extension Gradle modules also accept `-Porchestella.qaPurpose=w03`.
For a device candidate, stage the existing pinned fast and full UML payload directories with `-Porchestella.uml.fastProfileDir` and `-Porchestella.uml.fullProfileDir`. The host-only compile gate can run without either payload directory.

The offline plan works without APKs or ADB. Supplying `--app-apk` and `--test-apk` also checks their manifests, signatures, and the Studio commit on the host. The test APK `versionName` must be exactly `<app_version_name>-apk.<app_apk_sha256>`. The app version includes any `.dirty` suffix, and the digest is the lowercase SHA-256 of the signed app APK supplied to the runner. Use the exact app APK that supplied the digest when the test manifest was generated. `TEST_APK_VERSION_MISMATCH` stops preflight before ADB on a missing or different value. `--studio-commit` takes a full SHA and defaults to the current Studio `HEAD`.

```powershell
python -B tools/device-validation/run_w03_terminal_validation.py --dry-run `
  --device-alias device-4k --renderer canvas --distro alpine --profile fast
python -B -m unittest discover -s tools/device-validation -p 'test_run_w03_terminal_validation.py'
```

Use a stable device alias such as `device-4k`. IPv4 literals are rejected as aliases, including during `--dry-run`. For a device run, add the two APKs and an evidence directory outside Git worktrees and bare repositories, and omit `--dry-run`.

```powershell
python -B tools/device-validation/run_w03_terminal_validation.py `
  --device-alias device-4k --renderer canvas --distro alpine --profile fast `
  --app-apk "$ARTIFACTS_ROOT/w03/app.apk" --test-apk "$ARTIFACTS_ROOT/w03/test.apk" `
  --evidence-dir "$EVIDENCE_ROOT/w03-alpine-canvas"
```

Use `--seed <archive>` to provide a pinned rootfs. The archive name and SHA-256 must match the selected distro. The catalog names are `alpine-minirootfs-3.22.2-aarch64.tar.gz`, `ubuntu-24.04.5-uml-arm64-rootfs.tar.gz`, and `debian-13-rootfs.tar.xz`. The runner reuses a matching file in the QA app’s `files/distro-inputs` cache. Otherwise it streams the archive to app-private storage and verifies the bytes before publishing. With no `--seed`, the probe uses the app’s normal pinned rootfs resolution.

`candidate-manifest.json` binds the run to the Studio commit, both APK digests and version names, signing certificates, device alias, measured Android host page size, renderer, distro, profile, and optional seed. Successful runs append one record to `ledger.jsonl` with a fresh run token and all eight phases.

Each phase must complete at least 90% of its attempted stimuli and report at least one valid `write_to_echo` sample and one frame sample. The `typing` phase must report exactly 100 attempts. When a guest echo precedes write completion, the runner retains the observation in `write_echo_overlaps` and excludes it from the `write_to_echo` sample count.

Each phase requires positive, finite refresh rate readings at the start and end. The two readings must be at most 0.5 Hz apart, and the frame budget uses the starting rate. If adaptive refresh repeatedly exceeds that limit, set the device to a fixed refresh rate before retrying.

| Phase | Measured operation |
| --- | --- |
| `typing` | Send 100 individual keystrokes through the UI and observe their guest echo and rendered output. |
| `color_flood` | Measure eight guest commands, each emitting a continuous burst of 512 SGR-colored lines followed by its response marker. |
| `scroll_2000` | Emit 2,200 rows, fill the terminal's row or cell budget, and require a guest echo during the history drag. Presentation waits until its marker enters the viewport. |
| `landscape` | Rotate into landscape, verify guest `stty size` matches the terminal view, then sample. |
| `portrait` | Rotate back to portrait, verify guest `stty size`, then sample. |
| `font_resize` | Change and restore the font size, verifying guest `stty size` after each change before sampling. |
| `session_switch` | Switch terminal sessions through the drawer and sample after returning. |
| `reattach` | Reconnect to the same terminal session holder and measure the first draw containing output from a command with a deliberate three-second guest delay. |

The start and end snapshots record `pss_kb` for the current Android QA app process, which hosts the target application and instrumentation. `queue.max_depth` is the highest queue depth observed during the phase. `queue.saturated` counts explicit failed queue offers.

Use `--resume --skip-install` with the same arguments to append to an existing ledger. The runner validates prior records and requires the same binding. Use a separate evidence directory for each renderer or candidate. The runner stores structured measurement data and the device alias in the external evidence directory.

## Wave 02+ Isolated QA Validation, Exact Package Cleanup & Provenance (`run_w0105_full_validation.py`)

`run_w0105_full_validation.py` (backed by `qa_package_guard.py` and `evidence_provenance.py`) enforces isolated QA package boundaries and strict candidate/device provenance before touching any device or evidence ledger.

### Key Safety Rules

1. **Exact QA target only**: Only `io.github.nyzeep.orchestella.qa.<purpose>` (`[a-z0-9]{1,32}`, default `w0105`, override via `--qa-purpose <purpose>` or `--package`) and its exact `<pkg>.test` instrumentation package are accepted. Release (`io.github.nyzeep.orchestella`), dev (`io.github.nyzeep.orchestella.dev`), mismatched QA purposes, mismatched signing certificates, missing ABIs (`arm64-v8a`), or wrong instrumentation `targetPackage`s fail closed on the host with **zero ADB write calls**.
2. **Incremental install by default**: Normal runs execute `adb install -r -t` with **zero uninstalls**, preserving QA app data and all non-target packages (including daily-use release/dev/other-QA apps). On signing-key conflict (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), installation aborts immediately and prompts the operator to either re-sign with the matching key or pass `--clean-install`.
3. **Explicit `--clean-install`**: Opt-in only; uninstalls strictly `<qa_pkg>.test` and `<qa_pkg>` (never wildcard prefix deletion).
4. **Read-only `--skip-install`**: Verifies on-device installed app APK SHA-256, test APK SHA-256, exact instrumentation registration (`pm list instrumentation`), and staged `files/` input SHA-256s via `run-as` before running any test action.
5. **Evidence provenance & `--resume`**:
   - Fresh runs require a new `--evidence-dir`; if `candidate-manifest.json`, `ledger.jsonl`, or `summary.json` already exists, the runner refuses and instructs the operator to use a new directory or `--resume`.
   - `--resume` acquires `.evidence.lock` (preventing concurrent writes), rejects legacy v1 manifests (`LEGACY_SCHEMA_NO_PROVENANCE`, keeping historical records read-only), performs a field-by-field diff of Studio commit, runner/helper digests, app/test APK & cert digests, built-in kernel/stub/initramfs/Alpine payloads, rootfs/fixture inputs, device alias, and `host_page_size`, preserves `candidate-manifest.json` byte-for-byte, and records each run action in `run-actions.jsonl`.
   - Every ledger row carries v2 provenance digests and monotonic `attempt_index` / `supersedes_run_id` / `supersedes_row_index` retry links; `--resume` skipping and `summary.json` aggregation share `evidence_provenance.validate_and_select_ledger`.

### Sanitized Usage Examples (Wave 02+)

All logs, manifests, and device aliases must use sanitized aliases (such as `device-4k` or `device-16k`) and store artifacts outside the git repository under `$EVIDENCE_ROOT` (see `docs/standards/WORKSPACE-LAYOUT.md`).

```powershell
# 1. Host preflight + read-only multi-package device check (zero ADB writes)
python -B tools/device-validation/run_w0105_full_validation.py `
  --device-alias device-4k `
  --qa-purpose w0203 `
  --app-apk "$EVIDENCE_ROOT/app-debug-fullpkg.apk" `
  --test-apk "$EVIDENCE_ROOT/app-debug-androidTest.apk" `
  --debian-tar "$ARTIFACTS_ROOT/debian-13-rootfs.tar.xz" `
  --fixtures-dir "$EVIDENCE_ROOT/fixtures" `
  --evidence-dir "$EVIDENCE_ROOT/w02-03-run1" `
  --mode smoke --dry-run

# 2. Fresh run with default incremental install (preserves all other packages)
python -B tools/device-validation/run_w0105_full_validation.py `
  --device-alias device-4k `
  --qa-purpose w0203 `
  --app-apk "$EVIDENCE_ROOT/app-debug-fullpkg.apk" `
  --test-apk "$EVIDENCE_ROOT/app-debug-androidTest.apk" `
  --debian-tar "$ARTIFACTS_ROOT/debian-13-rootfs.tar.xz" `
  --fixtures-dir "$EVIDENCE_ROOT/fixtures" `
  --evidence-dir "$EVIDENCE_ROOT/w02-03-run1" `
  --mode all

# 3. Resume same verified candidate without reinstalling
python -B tools/device-validation/run_w0105_full_validation.py `
  --device-alias device-4k `
  --qa-purpose w0203 `
  --app-apk "$EVIDENCE_ROOT/app-debug-fullpkg.apk" `
  --test-apk "$EVIDENCE_ROOT/app-debug-androidTest.apk" `
  --debian-tar "$ARTIFACTS_ROOT/debian-13-rootfs.tar.xz" `
  --fixtures-dir "$EVIDENCE_ROOT/fixtures" `
  --evidence-dir "$EVIDENCE_ROOT/w02-03-run1" `
  --mode all --resume --skip-install

# 4. Read-only audit of any historical (v1) or current (v2) evidence directory
python -B tools/device-validation/run_w0105_full_validation.py `
  --evidence-dir "$EVIDENCE_ROOT/w01-05" --audit-only
```

### W02·04 Real-Click Control-Plane Mode (`--mode w0204_control_plane`)

Drives the production wizard and feature screens on the device with UI
Automator taps (androidx.test.uiautomator, androidTest-only). Each of the four
UI actions boots the wizard-created `USER_MODE_KERNEL` (`full-smp-arm64`)
instance cleanly from `STOPPED` via the App UI (`开机`) and shuts it down
cleanly via the App UI (`电源管理` → `正常关机 (Graceful)`) before returning,
keeping `residual_allowance=0` throughout and persisting cross-action state
under `files/w0204-evidence/w0204-state.properties`. The runner wakes/keeps the
screen awake while testing, pulls `files/w0204-evidence/` into
`device-w0204-evidence/`, and always restores original Wi-Fi and
`stay_on_while_plugged_in` settings in `finally`.

```powershell
python -B tools/device-validation/run_w0105_full_validation.py `
  --device-alias device-4k `
  --qa-purpose w0204 `
  --app-apk "$EVIDENCE_ROOT/app-debug-fullpkg.apk" `
  --test-apk "$EVIDENCE_ROOT/app-debug-androidTest.apk" `
  --debian-tar "$ARTIFACTS_ROOT/debian-13-rootfs.tar.xz" `
  --fixtures-dir "$EVIDENCE_ROOT/fixtures" `
  --evidence-dir "$EVIDENCE_ROOT/w02-04-run1" `
  --mode w0204_control_plane
```

Action order and acceptance anchors (gate = `W0204_REQUIRED_FUNCTIONAL_CHECKS`,
including `debian_full_chain`; no perf buckets in this mode):

1. `preflight` — payload/seed/fixture preflight (`residual_allowance=0`).
2. `w0204_wizard_create` — real-click wizard creation of a Debian 13 UML
   full-profile instance (`USER_MODE_KERNEL`, `RAW_SPARSE`, `full-smp-arm64`,
   `vCPU >= 2`, ordinary user `orchdev`), real UI launch, real terminal typing
   through `ModernTerminalView`, instance detail inspection (`功能控制面`),
   and clean UI stop.
3. `w0204_feature_online` — UI start -> open `功能控制面` -> real-click Docker
   Engine INSTALL + START (online apt, pinned-ARM64-digest registry pull,
   package versions, background/foreground persistence, idempotent START,
   STOP/START/CANCEL) -> clean UI stop.
4. Wi-Fi **disable** (recorded in `run-actions.jsonl`) → `w0204_offline_leg` —
   UI start -> STOP feature -> signed apt fail-closed check -> offline
   digest container limits + named volume workload -> offline START `failed`
   (`container-network-failed`) -> clean UI stop.
5. Wi-Fi **enable** + connectivity wait → `w0204_recovery_cycle` — UI start ->
   card recovery to ready -> UI stop -> W02·02 seed-cache clean -> seedless
   UI reboot (`CredentialsOnlyOutcome.HIT`) -> second typed terminal echo,
   Docker volume match & Android loopback HTTP 200 -> UI stop -> SAF archive
   export/import round-trip & independent boot -> zero-state cleanup.
6. Seed re-stage → Wi-Fi **disable** → `debian_full_chain` — offline 25-pkg
   signed APT closure, `docker load`, TAG build/run, port forwarding → Wi-Fi
   restore.

Screenshot + JSON evidence lands under `files/w0204-evidence/` inside the QA
package (pulled automatically to `device-w0204-evidence/` in `--evidence-dir`).

### W02·03 vCPU Calibration & Strict Aggregation Conventions

- **Comparison metric**: equivalence comparisons and the formal cold/warm/reconnect percentiles are anchored on the `t0_to_shell_ready_ms` window (`compute_equivalent_comparison` default `metric_key`); every primary Debian/Alpine bucket hard-requires that window via `STRICT_BUCKET_REQUIRED_WINDOWS`, so a missing P95 fails the comparison instead of degrading to `null`.
- **Measured-vs-requested consistency**: every PASS row that carries `resolved_vcpus` or `guest_online_cpu_count` must agree with the row's requested `vcpu`; any divergence records `measured_cpu_mismatch` in `invalid_rows` and forces the page verdict to `INCOMPLETE` (device evidence from W02·03: the full-smp payload brings up every visible host CPU when `ncpus=` is absent, so the launch path now always emits an explicit `ncpus=N` for SMP payloads).
- **`pair_index` is the pair/cycle id**: one pair = one fast/full comparison cycle; duplicate `(variant, pair_index)` slots are poisoned (both rows dropped), wrong pairs surface as `pair_gaps`, and the 5-sample cold/warm block schedule only orders sampling (it does not carry identity).
- **2/4-vCPU calibration** (manual, after a `debian_bench` run left the bench fixture provisioned and stopped; samples are captured as raw calibration evidence with `bucket=vcpu_calibration` and restored to the 1-vCPU baseline afterwards):

```powershell
adb -s <serial> shell am instrument -w `
  -e action debian_vcpu_calibration -e vcpu 2 `
  io.github.nyzeep.orchestella.qa.<purpose>.test/io.github.nyzeep.orchestella.W0105FullValidationProbe
adb -s <serial> shell am instrument -w `
  -e action debian_vcpu_calibration -e vcpu 4 `
  io.github.nyzeep.orchestella.qa.<purpose>.test/io.github.nyzeep.orchestella.W0105FullValidationProbe
```

### Package Cleanup & Device Mutation Audit (`tools/device-validation/`)

| Script | Package Install / Uninstall Scope | Cleanup Scope & Guard Status |
| --- | --- | --- |
| `run_w0105_full_validation.py` | Incremental `install -r -t` by default; `--skip-install` read-only check; `--clean-install` opt-in. | **Safe (W02·01 converged)**: `qa_package_guard.clean_uninstall_qa_target` uninstalls strictly `<qa_pkg>.test` and `<qa_pkg>`; stages only into `/data/local/tmp/w0105-stage` and `files/w0104-fixtures` under the verified QA package. |
| `run_w305_perf_bench.py` | Incremental `install -r -t` by default; `--clean-install` opt-in. | **Safe (W02·01 converged)**: `clean_uninstall_orchestella_packages` delegates to `qa_package_guard.clean_uninstall_qa_target(adb, args.package)`, rejecting release/dev/non-QA names. |
| `run_uml_matrix.py` | Incremental `install -r -t` by default; `--clean-install` opt-in. | **Safe (W02·01 converged)**: `clean_uninstall_orchestella_packages` delegates to `qa_package_guard.clean_uninstall_qa_target(adb, args.package)`, rejecting release/dev/non-QA names. |
| `run_w0104_docker_probe.py` | Legacy Wave 01 runner; uninstalls hardcoded `qa.w0103{.test,}` (unless `--keep-old-w0103`) and `qa.w0104{.test,}`. | **Legacy Wave 01 only (not for Wave 02+)**: does not touch release `io.github.nyzeep.orchestella`, but always reinstalls `qa.w0104` cleanly. |
| `avf_device_mode.py` / `run_avf_device_validation.py` | Incremental `install -r [-t]` only; requires `.qa.` package. | No uninstall; read-only `run-as cat` for probe JSON. |
| `avf_qa_staging.py` / `run_distro_smoke.py` | No package install/uninstall. | Removes only its own `/data/local/tmp/*` staging directory and newly created staging files on failure. |
| `dv_pvm_compiler.py` / `dv_pvm_probe.py` / `dv_pvm_crossfire.py` | Incremental `install -r -t` on `--qa-package` (default `qa.dvpvm`). | No package uninstall; `run-as rm -f` removes only per-run `files/avf-qa/*` probe files. |
| `test_terminal_keyboard.py` | None. | Removes only `/data/local/tmp/orchestella-terminal-ime-test.xml`. |
| `avf_preflight.py` / `gui_desktop_acceptance.py` / `read_qa_ext4_file.py` | Read-only ADB only (`gui_desktop_acceptance.py` `INSTALL` is a guest `profilectl` action, not ADB). | Zero package install/uninstall or filesystem cleanup. |
