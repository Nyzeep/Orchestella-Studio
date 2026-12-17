#!/usr/bin/env python3
"""Run synthetic, offline failure/retry and init-selection probes without Gradle or a VM."""
from pathlib import Path
import hashlib
import os
import shlex
import shutil
import subprocess
import sys
import tempfile

assets = Path(__file__).resolve().parent.parent
work = Path(os.environ.get("GUEST_RUNTIME_TEST_ROOT", ""))
if not os.environ.get("GUEST_RUNTIME_TEST_ROOT") or not work.is_dir():
    raise SystemExit("GUEST_RUNTIME_TEST_ROOT must be an existing approved external evidence directory")
# Direct invocations need the same validated generated template as test-local.
# Preparation never rewrites canonical init, and drift fails before fixture I/O.
if "--owned-report-only" not in sys.argv:
    subprocess.run([sys.executable, str(assets / "scripts/sync-guest-init.py"), "--prepare-resource"], check=True)
fixture = Path(tempfile.mkdtemp(prefix="guest-runtime-", dir=work))


def unix(path):
    if os.name == "nt":
        return subprocess.check_output(["cygpath", "-u", str(path)], text=True).strip()
    return str(path)


def write(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8", newline="\n")
    path.chmod(0o755)


root = fixture / "root"
stubs = fixture / "bin"
write(root / ".orchestella-provision-fixture", "synthetic fixture\n")
write(root / "etc/os-release", "ID=debian\nVERSION_ID=13\n")
write(root / "proc/1/comm", "systemd\n")
write(root / "etc/apt/sources.list", "deb http://example.invalid/debian trixie main\n")
write(root / "etc/locale.gen", "# en_US.UTF-8 UTF-8\n")
write(root / "etc/ssl/certs/ca-certificates.crt", "synthetic CA store\n")
write(root / "etc/init.d/dbus", "fixture\n")
write(root / "etc/init.d/sshd", "fixture\n")
write(root / "usr/lib/systemd/systemd", "\x7fELFsynthetic init\n")
(root / "usr/sbin").mkdir(parents=True, exist_ok=True)
write(stubs / "timeout", "#!/bin/sh\nshift\nexec \"$@\"\n")
write(stubs / "apt-get", """#!/bin/sh
printf '%s\\n' "$*" >> "$ORCHESTELLA_PROVISION_ROOT/calls"
case " $* " in
    *' update '*)
        if [ -f "$ORCHESTELLA_PROVISION_ROOT/offline" ]; then exit 100; fi
        if grep -q 'bad.invalid' "$ORCHESTELLA_PROVISION_ROOT/etc/apt/sources.list"; then exit 100; fi ;;
    *' install '*)
        [ ! -f "$ORCHESTELLA_PROVISION_ROOT/install-failed" ] || exit 100
        printf 'installed\\n' > "$ORCHESTELLA_PROVISION_ROOT/inventory"
        mkdir -p "$ORCHESTELLA_PROVISION_ROOT/etc/ssl/certs"
        printf 'synthetic CA store\\n' > "$ORCHESTELLA_PROVISION_ROOT/etc/ssl/certs/ca-certificates.crt"
        if [ -f "$ORCHESTELLA_PROVISION_ROOT/repair-init" ]; then
            printf '\\177ELFrestored' > "$ORCHESTELLA_PROVISION_ROOT/usr/lib/systemd/systemd"
        fi ;;
esac
exit 0
""")
write(stubs / "dpkg-query", """#!/bin/sh
[ -f "$ORCHESTELLA_PROVISION_ROOT/inventory" ] || exit 1
[ ! -f "$ORCHESTELLA_PROVISION_ROOT/inventory-missing" ] || exit 1
printf installed
""")
write(stubs / "systemctl", """#!/bin/sh
printf '%s\\n' "$*" >> "$ORCHESTELLA_PROVISION_ROOT/service-calls"
case " $* " in
    *' is-active '*) [ ! -f "$ORCHESTELLA_PROVISION_ROOT/service-failed" ] || exit 3 ;;
    *' is-enabled '*) [ ! -f "$ORCHESTELLA_PROVISION_ROOT/service-disabled" ] || exit 1 ;;
esac
exit 0
""")
write(stubs / "sshd", "#!/bin/sh\n[ ! -f \"$ORCHESTELLA_PROVISION_ROOT/ssh-invalid\" ] || exit 1\n")
write(stubs / "ssh-keygen", """#!/bin/sh
while [ "$#" -gt 0 ]; do
    if [ "$1" = -f ]; then shift; printf 'synthetic host key\\n' > "$1"; break; fi
    shift
done
""")
for cmd in ["dpkg", "update-ca-certificates", "dbus-uuidgen"]:
    write(stubs / cmd, "#!/bin/sh\nexit 0\n")
write(stubs / "locale", "#!/bin/sh\nif [ ! -f \"$ORCHESTELLA_PROVISION_ROOT/locale-missing\" ]; then printf 'en_US.utf8\\n'; fi\n")
write(stubs / "locale-gen", "#!/bin/sh\nprintf 'locale-gen\\n' >> \"$ORCHESTELLA_PROVISION_ROOT/locale-calls\"\nrm -f \"$ORCHESTELLA_PROVISION_ROOT/locale-missing\"\n")

script = fixture / "orchestella-guest-provision.sh"
shutil.copyfile(assets / "scripts/orchestella-guest-provision.sh", script)
state = root / "var/lib/orchestella/provision/state"
done = root / "opt/orchestella/.firstboot-done"
checks = []
skips = []


def owned_report_checks():
    # Execute the production prelude/report/run_step/failure code as a real child.
    # Only guest /dev/console is mapped to a regular-file stream sink; systemd
    # fanout is controlled from the actual emitted owned unit, not a real journal.
    source = (assets / "scripts/orchestella-guest-provision.sh").read_text()
    prefix = source[:source.index("read_os_field() {\n")]
    module = (assets / "initramfs/runtime-functions.sh").read_text()
    unit = module.split('cat > "$target_root/etc/systemd/system/orchestella-firstboot.service" <<\'EOF\'\n', 1)[1].split("EOF\n", 1)[0]
    route = dict(line.split("=", 1) for line in unit.splitlines() if "=" in line)
    observed = []
    for mode, failed in [("native", False), ("native", True), ("recovery", False),
                         ("recovery", True), ("interactive", False)]:
        label = mode + ("-failed" if failed else "-progress")
        tree = fixture / ("owned-report-" + label)
        write(tree / ".orchestella-provision-fixture", "synthetic report fixture\n")
        console = tree / "console.txt"
        console.touch()
        body = prefix.replace('[ -z "$ROOT" ] && [ -w /dev/console ]', '[ -w /dev/console ]')
        # Opening a character console does not truncate received bytes. Append is
        # the equivalent stream operation for this controlled regular-file sink.
        body = body.replace(" > /dev/console", " >> /dev/console")
        body = body.replace("/dev/console", shlex.quote(unix(console)))
        body += '\nsync() { printf "sync-requested\\n" >> "$ROOT/sync-calls.txt"; }; '
        body += "if run_step fixture-operation sh -c 'printf \"synthetic-child-output\\n\"; exit "
        body += ("23" if failed else "0") + "'; then "
        body += "status=ready; stage=verified; write_state; report; else fail_stage fixture-operation synthetic-operation-failed; fi\n"
        child = tree / "report-child.sh"
        write(child, body)
        env = dict(os.environ)
        env["ORCHESTELLA_PROVISION_ROOT"] = unix(tree)
        env.pop("ORCHESTELLA_PROVISION_REPORT", None)
        if mode == "native" and "Environment=ORCHESTELLA_PROVISION_REPORT=journal" in unit:
            env["ORCHESTELLA_PROVISION_REPORT"] = "journal"
        outcome = subprocess.run(["sh", unix(child), "--bootstrap" if mode == "recovery" else "--native"],
                                 env=env, capture_output=True, text=True, timeout=10)
        journal = outcome.stdout if mode == "native" and route.get("StandardOutput", "").startswith("journal") else ""
        inherited = outcome.stdout if mode != "native" or "console" in route.get("StandardOutput", "") else ""
        visible = inherited + console.read_text()
        reports = [line for line in outcome.stdout.splitlines() if line.startswith("ORCHESTELLA_GUEST_PROVISION status=")]
        assert len(reports) == 2, (label, outcome)
        expected = [0, int(failed)] if mode == "native" else [1, 1]
        counts = [visible.splitlines().count(line) for line in reports]
        assert counts == expected, (label, counts, expected)
        if mode == "native":
            assert all(journal.splitlines().count(line) == 1 for line in reports), label
        owned_file = (tree / "var/log/orchestella-provision.log.txt").read_text()
        assert all(owned_file.splitlines().count(line) == 1 for line in reports), label
        assert "synthetic-child-output" in owned_file and "synthetic-child-output" not in visible
        state_data = dict(line.split("=", 1) for line in (tree / "var/lib/orchestella/provision/state").read_text().splitlines())
        assert outcome.returncode == (1 if failed else 0), (label, outcome)
        assert state_data["status"] == ("failed" if failed else "ready"), (label, state_data)
        assert not (tree / "opt/orchestella/.firstboot-done").exists()
        if failed:
            assert state_data["operation_exit_code"] == "23", (label, state_data)
            assert (tree / "sync-calls.txt").read_text() == "sync-requested\n", label
        observed.append({"case": label, "console_copies": counts, "exit": outcome.returncode,
                         "status": state_data["status"], "operation_exit_code": state_data["operation_exit_code"]})
    import json
    evidence = work / "owned-report-results.json"
    evidence.write_text(json.dumps({"cases": observed, "passed": len(observed), "guestValidated": False,
                                   "mode": "real-owned-report-child-with-controlled-native-recovery-sinks"}, indent=2) + "\n", encoding="utf-8")
    shutil.copyfile(evidence, work / "owned-report-results.preserved.json")
    return ["owned_report_" + case["case"] for case in observed]


if "--owned-report-only" in sys.argv:
    checks.extend(owned_report_checks())
    print(f"OWNED_REPORT_TEST_OK checks={len(checks)} guestValidated=false")
    raise SystemExit(0)


def recovery_shell_checks():
    # Execute the installed selector's exact control flow. ELF fixtures and the bounded
    # --version executor are synthetic because Windows cannot execute Linux ELF binaries.
    source = (assets / "initramfs/runtime-functions.sh").read_text()
    start = source.index("select_recovery_login_shell() {\n")
    finish = source.index('\nrecovery_shell="$(select_recovery_login_shell)"', start)
    selector = source[start:finish]
    shell_fixture = fixture / "recovery-shell"
    candidates = [shell_fixture / "bin/bash", shell_fixture / "usr/bin/bash"]
    selector = selector.replace("for shell_candidate in /bin/bash /usr/bin/bash; do",
                                "for shell_candidate in " + " ".join(shlex.quote(unix(p)) for p in candidates) + "; do")
    selector = selector.replace("/usr/lib/orchestella/busybox timeout 5", "timeout 5")
    if os.name == "nt":
        # MSYS marks Linux ELF fixtures non-executable. Model availability here;
        # production keeps its actual -x check, and ARM execution remains a device gate.
        selector = selector.replace('[ -x "$shell_candidate" ]', '[ -f "$shell_candidate" ]')
    write(shell_fixture / "probe-bin/timeout", """#!/bin/sh
[ "$1" = 5 ] || exit 64
shift
printf '%s\\n' "$*" >> "$RECOVERY_SELECTOR_FIXTURE/probes"
[ "$2" = --noprofile ] && [ "$3" = --norc ] && [ "$4" = --version ] || exit 64
[ -f "$1.healthy" ]
""")
    results = []

    def verify(label, content, healthy, expected, probe_count):
        for path in candidates:
            path.unlink(missing_ok=True)
            Path(str(path) + ".healthy").unlink(missing_ok=True)
        (shell_fixture / "probes").unlink(missing_ok=True)
        for index, text in enumerate(content):
            if text is not None:
                write(candidates[index], text)
            if healthy[index]:
                write(Path(str(candidates[index]) + ".healthy"), "synthetic loader succeeds\n")
        cmd = (f"export PATH={shlex.quote(unix(shell_fixture / 'probe-bin'))}:$PATH; "
               f"export RECOVERY_SELECTOR_FIXTURE={shlex.quote(unix(shell_fixture))}; "
               + selector + "\nselect_recovery_login_shell\n")
        result = subprocess.run(["sh", "-c", cmd], text=True, capture_output=True, timeout=10)
        target = unix(candidates[expected]) if expected is not None else "/usr/lib/orchestella/busybox"
        assert result.returncode == 0 and result.stdout.strip() == target, (label, result)
        probes = (shell_fixture / "probes").read_text().splitlines() if (shell_fixture / "probes").exists() else []
        assert len(probes) == probe_count, (label, probes)
        results.append(label)

    elf = chr(127) + "ELFsynthetic Bash\n"
    old_script = "#!/bin/sh\n# Orchestella minimal Linux init supervisor\n"
    verify("healthy_bin_bash_preferred_and_probed_once", [elf, elf], [True, True], 0, 1)
    verify("usr_bash_used_when_bin_bash_absent", [None, elf], [False, True], 1, 1)
    verify("damaged_script_bash_rejected_before_execution", [old_script, elf], [False, True], 1, 1)
    verify("failed_bash_loader_uses_next_healthy_candidate", [elf, elf], [False, True], 1, 2)
    verify("missing_bash_retains_private_busybox_recovery", [None, None], [False, False], None, 0)
    verify("all_bash_loader_failures_retain_private_busybox", [elf, elf], [False, False], None, 2)
    assert source.index('recovery_shell="$(select_recovery_login_shell)"') < source.index('set -- "$recovery_shell" -l')
    assert 'setsid -c "$@" < "$console"' in source
    assert 'set -- /usr/lib/orchestella/busybox sh -l' in source
    return results


def provision_path_checks():
    # Execute the production rescue prelude and post-repair boundary in real Bash.
    # Only guest paths are mapped; child command lookup and GNU option handling are real.
    source = (assets / "scripts/orchestella-guest-provision.sh").read_text()
    prelude = source[source.index("# Recovery uses an independent static BusyBox"):
                     source.index("export LANG=C LC_ALL=C\n")]
    repair_start = source.index('if [ "$distro" = alpine ]; then\n    busybox_path=')
    repaired = source[repair_start:source.index("# APT must not silently accept", repair_start)]
    path_fixture = fixture / "provision-path"
    native = path_fixture / "native-bin"
    recovery = path_fixture / "recovery-bin"
    empty = path_fixture / "empty-bin"
    empty.mkdir(parents=True)
    bash = subprocess.check_output(["sh", "-c", "command -v bash"], text=True).strip()
    for name, rejected in [("chmod", "--reference="), ("mv", "-Z")]:
        program = subprocess.check_output(["sh", "-c", f"command -v {name}"], text=True).strip()
        write(native / name, f'#!/bin/sh\nexec {shlex.quote(program)} "$@"\n')
        write(recovery / name, '#!/bin/sh\n'
              + f'case "$1" in {rejected}*) printf "{name}: unsupported BusyBox option: %s\\n" "$1" >&2; exit 1;; esac\n'
              + f'exec {shlex.quote(program)} "$@"\n')
    write(recovery / "orchestella-fixture-rescue", "#!/bin/sh\nprintf 'private-fallback-available\\n'\n")
    reference = path_fixture / "shells"
    target = path_fixture / "shells.new"
    destination = path_fixture / "shells.installed"
    write(reference, "synthetic shells reference\n")
    native_paths = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    results = []

    def execute(label, native_directory, child, private_directory=recovery):
        def mapped(block):
            return block.replace(native_paths, shlex.quote(unix(native_directory))).replace(
                "/usr/lib/orchestella/bin", shlex.quote(unix(private_directory)))
        write(target, "synthetic postinst input\n")
        commands = ('ROOT=; distro=ubuntu; ' + mapped(prelude)
                    + '\nprintf "early_chmod=%s\\n" "$(command -v chmod)"\n'
                    + mapped(repaired) + '\n' + shlex.quote(bash)
                    + " --noprofile --norc -c " + shlex.quote(child))
        # Resolve explicitly: Windows also ships a System32 bash.exe WSL launcher.
        outcome = subprocess.run([shutil.which("bash"), "--noprofile", "--norc", "-c", commands],
                                 capture_output=True, text=True, timeout=10)
        evidence = work / ("provision-path-" + label + ".txt")
        evidence.write_text(f"exit_code={outcome.returncode}\n{outcome.stdout}{outcome.stderr}", encoding="utf-8")
        shutil.copyfile(evidence, evidence.with_suffix(".preserved.txt"))
        return outcome

    child = ('printf "child_chmod=%s\\n" "$(command -v chmod)"; '
             'printf "child_mv=%s\\n" "$(command -v mv)"; '
             f'chmod --reference={shlex.quote(unix(reference))} {shlex.quote(unix(target))}; chmod_code=$?; '
             f'mv -Z {shlex.quote(unix(target))} {shlex.quote(unix(destination))}; mv_code=$?; '
             'orchestella-fixture-rescue; '
             'printf "chmod_exit=%s mv_exit=%s\\n" "$chmod_code" "$mv_code"; '
             '[ "$chmod_code" -eq 0 ] && [ "$mv_code" -eq 0 ]')
    outcome = execute("native-child", native, child)
    assert f"early_chmod={unix(recovery / 'chmod')}" in outcome.stdout, outcome
    assert outcome.returncode == 0, ("package_child_rejects_busybox_shadow", outcome)
    assert f"child_chmod={unix(native / 'chmod')}" in outcome.stdout, outcome
    assert f"child_mv={unix(native / 'mv')}" in outcome.stdout, outcome
    assert "private-fallback-available" in outcome.stdout and destination.is_file(), outcome
    results.append("post_repair_package_child_uses_native_gnu_chmod_and_mv")
    results.append("early_recovery_retains_private_tools_before_repair")
    results.append("package_child_keeps_missing_tool_private_fallback")
    fallback_child = (f'chmod 0600 {shlex.quote(unix(target))} && '
                      f'mv -f {shlex.quote(unix(target))} {shlex.quote(unix(destination))} && '
                      'orchestella-fixture-rescue')
    outcome = execute("missing-native", empty, fallback_child)
    assert outcome.returncode == 0 and "private-fallback-available" in outcome.stdout, outcome
    results.append("missing_native_tools_still_use_private_recovery_fallback")
    return results


def manual_recovery_checks():
    source = (assets / "initramfs/runtime-functions.sh").read_text()
    boot = source.split('cat > "$target_root/usr/sbin/orchestella-boot" <<\'EOF\'\n', 1)[1].split("EOF\n", 1)[0]
    recovery = source.split('cat > "$target_root/usr/sbin/orchestella-recovery-init" <<\'EOF\'\n', 1)[1].split("EOF\n", 1)[0]
    manual_fixture = fixture / "manual-recovery"
    command_line = manual_fixture / "cmdline"
    native_file = manual_fixture / "native-init"
    original_init = manual_fixture / "original-init"
    original_state = manual_fixture / "state"
    calls = manual_fixture / "calls"
    console = manual_fixture / "console"
    write(original_init, "Synthetic original distro init, untouched by diagnostic dispatch\n")
    write(original_state, "version=2\nstatus=awaiting-init\nstage=native-handoff\nattempt=3\n")
    preserved_init = original_init.read_bytes(); preserved_state = original_state.read_bytes()
    model = boot.replace("/proc/cmdline", shlex.quote(unix(command_line)))
    model = model.replace("/etc/orchestella/native-init", shlex.quote(unix(native_file)))
    # Model only exec syscalls; no PID1, VM, host device or guest binary is launched.
    model = model.replace("exec /usr/sbin/orchestella-recovery-init", "printf 'dispatch=recovery manual=%s\\n' \"$ORCHESTELLA_RECOVERY_MANUAL\"; exit 0")
    model = model.replace("exec /bin/busybox init", "printf 'dispatch=busybox-init manual=%s\\n' \"$ORCHESTELLA_RECOVERY_MANUAL\"; exit 0")
    model = model.replace('exec "$native"', "printf 'dispatch=%s manual=%s\\n' \"$native\" \"$ORCHESTELLA_RECOVERY_MANUAL\"; exit 0")
    results = []
    cases = [
        ("default_preserves_native_systemd", "console=ttyAMA0", "/usr/lib/systemd/systemd", "dispatch=/usr/lib/systemd/systemd manual=0"),
        ("explicit_zero_preserves_native", "orchestella.recovery=0", "/lib/systemd/systemd", "dispatch=/lib/systemd/systemd manual=0"),
        ("non_one_value_cannot_request_recovery", "orchestella.recovery=true", "/usr/lib/systemd/systemd", "dispatch=/usr/lib/systemd/systemd manual=0"),
        ("substring_does_not_request_recovery", "xorchestella.recovery=1 orchestella.recovery=10", "/usr/lib/systemd/systemd", "dispatch=/usr/lib/systemd/systemd manual=0"),
        ("ordinary_alpine_keeps_native_busybox_init", "console=hvc0", "/bin/busybox", "dispatch=busybox-init manual=0"),
        ("invalid_native_keeps_automatic_recovery_semantics", "console=ttyAMA0", "recovery", "dispatch=recovery manual=0"),
        ("exact_owner_flag_selects_private_manual_recovery", "console=ttyAMA0 orchestella.recovery=1", "/usr/lib/systemd/systemd", "dispatch=recovery manual=1"),
    ]
    for label, cmdline, native, expected in cases:
        write(command_line, cmdline + "\n"); write(native_file, native + "\n")
        result = subprocess.run(["sh", "-c", model], text=True, capture_output=True, timeout=10)
        assert result.returncode == 0 and result.stdout.strip() == expected, (label, result)
        assert original_init.read_bytes() == preserved_init and original_state.read_bytes() == preserved_state
        assert native_file.read_text() == native + "\n"
        results.append(label)
    announce_start = recovery.index('if [ "${ORCHESTELLA_RECOVERY_MANUAL:-0}" = 1 ]; then')
    announce_end = recovery.index("select_recovery_login_shell() {", announce_start)
    announcement = recovery[announce_start:announce_end].replace("/dev/console", shlex.quote(unix(console)))
    subprocess.run(["sh", "-c", "ORCHESTELLA_RECOVERY_MANUAL=1; " + announcement], check=True)
    assert "reason=owner-requested mode=manual baseline=not-ready automatic_provision=disabled" in console.read_text()
    results.append("manual_recovery_is_explicitly_not_ready")
    bootstrap = recovery.split("# One automatic attempt per ordinary recovery boot; explicit owner diagnostics preserve state.\n", 1)[1].split("while :; do\n", 1)[0]
    bootstrap = bootstrap.replace("/usr/lib/orchestella/busybox sh /opt/orchestella/firstboot.sh --bootstrap",
                                  "printf 'bootstrap\\n' >> " + shlex.quote(unix(calls)))
    calls.unlink(missing_ok=True)
    subprocess.run(["sh", "-c", "ORCHESTELLA_RECOVERY_MANUAL=1; " + bootstrap], check=True)
    assert not calls.exists() and original_state.read_bytes() == preserved_state
    results.append("owner_diagnostic_mode_never_runs_automatic_package_provision")
    guard = recovery.split("while :; do\n", -1)[-1].split("native=", 1)[0]
    # Execute the exact native-handoff condition with an awaiting-init fixture.
    condition = guard.strip().removeprefix("if ").removesuffix("then").strip().removesuffix(";")
    condition = condition.replace("/var/lib/orchestella/provision/state", shlex.quote(unix(original_state)))
    result = subprocess.run(["sh", "-c", "ORCHESTELLA_RECOVERY_MANUAL=1; if " + condition + "; then exit 99; fi"], capture_output=True)
    assert result.returncode == 0 and original_state.read_bytes() == preserved_state
    results.append("manual_recovery_does_not_auto_handoff_or_mark_ready_from_stale_state")
    subprocess.run(["sh", "-c", "ORCHESTELLA_RECOVERY_MANUAL=0; " + bootstrap], check=True)
    assert calls.read_text() == "bootstrap\n"
    results.append("ordinary_recovery_retains_one_automatic_bootstrap_attempt")
    assert "--token-file /etc/droidlayer/bridge.token" not in recovery or "droidlayer-guest-agent-launcher" in recovery
    assert "/usr/sbin/droidlayer-guest-agent-launcher" in recovery and 'recovery_shell="$(select_recovery_login_shell)"' in recovery
    return results


def pacman_lock_checks():
    # Arch profile: the pacman database lock only exists on this branch. Every backend is
    # synthetic; no package manager, no guest filesystem and no device is touched.
    import time
    results = []
    arch_root = fixture / "arch-root"
    write(arch_root / ".orchestella-provision-fixture", "synthetic fixture\n")
    write(arch_root / "etc/os-release", "ID=archarm\nVERSION_ID=rolling\n")
    write(arch_root / "proc/1/comm", "systemd\n")
    write(arch_root / "usr/lib/systemd/systemd", chr(127) + "ELFsynthetic init\n")
    write(arch_root / "etc/pacman.d/gnupg/pubring.gpg", "synthetic provisioned keyring\n")
    (arch_root / "usr/sbin").mkdir(parents=True, exist_ok=True)
    write(stubs / "pacman", """#!/bin/sh
printf 'pacman %s\\n' "$*" >> "$ORCHESTELLA_PROVISION_ROOT/pacman-calls"
case "$1" in
    -Q) [ -f "$ORCHESTELLA_PROVISION_ROOT/inventory" ] || exit 1; exit 0 ;;
esac
if [ -e "$ORCHESTELLA_PROVISION_ROOT/var/lib/pacman/db.lck" ]; then
    printf 'error: unable to lock database\\n' >&2
    exit 1
fi
printf 'installed\\n' > "$ORCHESTELLA_PROVISION_ROOT/inventory"
""")
    for name in ["pacman-key", "update-ca-trust"]:
        write(stubs / name, "#!/bin/sh\nexit 0\n")
    arch_state = arch_root / "var/lib/orchestella/provision/state"
    arch_lock = arch_root / "var/lib/pacman/db.lck"
    arch_done = arch_root / "opt/orchestella/.firstboot-done"

    def run_arch(env_stmt=""):
        cmd = (f"export PATH={shlex.quote(unix(stubs))}:$PATH; "
               f"export ORCHESTELLA_PROVISION_ROOT={shlex.quote(unix(arch_root))}; "
               f"{env_stmt}sh {shlex.quote(unix(script))} --native")
        return subprocess.run(["sh", "-c", cmd], text=True, capture_output=True, timeout=60)

    def fields():
        return dict(line.split("=", 1) for line in arch_state.read_text().splitlines())

    def reset():
        # A verified checkpoint would skip the transaction branch, and with it the lock check.
        (arch_root / "var/lib/orchestella/provision/packages-v2").unlink(missing_ok=True)
        arch_done.unlink(missing_ok=True)

    # A: a stale lock with no holder is proven stale, removed, and the transaction runs.
    reset()
    write(arch_lock, "")
    outcome = run_arch()
    data = fields()
    assert outcome.returncode == 0 and data["status"] == "ready" and data["stage"] == "verified", (outcome, data)
    assert data["reason"] == "none" and data["operation_exit_code"] == "0", data
    assert f"ORCHESTELLA_GUEST_PROVISION_LOCK_RECOVERY action=removed path={unix(arch_lock)}" in outcome.stdout, outcome
    assert not arch_lock.exists() and arch_done.exists()
    assert "pacman -Syu --noconfirm --needed base" in (arch_root / "pacman-calls").read_text()
    results.append("pacman_stale_lock_removed_before_transaction_then_ready")
    # B: a held lock keeps its file and reports lock contention, never a network failure.
    reset()
    write(arch_lock, "")
    write(arch_root / "lock-holder", "synthetic live pacman holder\n")
    write(fixture / "fuser-bin/fuser", """#!/bin/sh
[ -e "$ORCHESTELLA_PROVISION_ROOT/lock-holder" ] || exit 1
printf '%s\\n' 4242
""")
    outcome = run_arch(f"export PATH={shlex.quote(unix(fixture / 'fuser-bin'))}:$PATH; ")
    data = fields()
    assert outcome.returncode == 1 and data["status"] == "failed", (outcome, data)
    assert data["stage"] == "package-install" and data["reason"] == "package-lock-held", data
    assert data["operation_exit_code"] == "2" and data["last_operation_exit_code"] == "2", data
    assert data["last_operation_stage"] == "package-lock-recovery", data
    assert data["operation_timeout_class"] == "verify" and data["operation_timeout_seconds"] == "600", data
    assert data["attempt"] == "2" and arch_lock.exists() and not arch_done.exists(), data
    results.append("pacman_held_lock_reports_contention_preserves_lock_and_budget")
    # C: no descriptor evidence and no fuser means unprovable, which is treated as held.
    (arch_root / "lock-holder").unlink()
    reset()
    if shutil.which("fuser"):
        results.append("pacman_unprovable_lock_case_skipped_host_fuser_present")
    else:
        write(arch_lock, "")
        shutil.rmtree(arch_root / "proc")
        outcome = run_arch()
        write(arch_root / "proc/1/comm", "systemd\n")
        data = fields()
        assert outcome.returncode == 1 and data["reason"] == "package-lock-held", (outcome, data)
        assert data["stage"] == "package-install" and data["operation_timeout_class"] == "verify", data
        assert arch_lock.exists(), "an unprovable lock must never be deleted"
        assert "ORCHESTELLA_GUEST_PROVISION_LOCK_RECOVERY action=unavailable" in outcome.stdout, outcome
        results.append("pacman_unprovable_lock_refused_deletion_and_reported_as_held")
    # D: without a lock file the recovery stage never runs, so no state transition is added.
    arch_lock.unlink(missing_ok=True)
    reset()
    outcome = run_arch()
    data = fields()
    assert data["status"] == "ready" and arch_done.exists(), data
    assert "package-lock-recovery" not in outcome.stdout and "LOCK_RECOVERY" not in outcome.stdout, outcome
    assert data["last_operation_stage"] != "package-lock-recovery", data
    results.append("pacman_absent_lock_never_adds_recovery_stage")
    # The holder probe itself: a live /proc descriptor is decisive even without fuser.
    source = (assets / "scripts/orchestella-guest-provision.sh").read_text()
    probe = source[source.index("pacman_lock_holder() {"):source.index("run_lock_recovery_stage() {")]
    probe_lock = fixture / "lock-probe" / "db.lck"
    write(probe_lock, "")
    # exec(1) is required: a plain `sleep 20` forks a child that inherits fd 3 and
    # survives holder.kill(), so a fuser-equipped host still sees the lock as held
    # in the cleared probe below. With exec the Popen child itself is the holder.
    holder = subprocess.Popen(["sh", "-c", 'exec 3<"$1"; exec sleep 20', "sh", unix(probe_lock)])
    time.sleep(0.4)
    try:
        result = subprocess.run(["sh", "-c", probe + '\nrecover_pacman_lock "$1" /proc; '
                                 'printf "rc=%s action=%s\\n" "$?" "$lock_action"', "sh", unix(probe_lock)],
                                text=True, capture_output=True, timeout=30)
        assert result.stdout.strip() == "rc=2 action=held", result
        assert probe_lock.exists()
        results.append("pacman_lock_descriptor_scan_detects_live_holder_without_fuser")
    finally:
        holder.kill()
        holder.wait()
    # Both probes missing is unprovable; neither probe finding a holder removes the lock.
    empty_proc = fixture / "lock-probe" / "empty-proc"
    write(empty_proc / "1/comm", "synthetic\n")
    unreachable = subprocess.run([shutil.which("sh"), "-c",
                                  probe + '\nrecover_pacman_lock "$1" /nonexistent-proc; '
                                  'printf "rc=%s action=%s\\n" "$?" "$lock_action"',
                                  "sh", unix(probe_lock)],
                                 text=True, capture_output=True, timeout=30, env={"PATH": "/nonexistent"})
    assert unreachable.stdout.strip() == "rc=2 action=unavailable", unreachable
    assert probe_lock.exists(), "unprovable lock must survive"
    cleared = subprocess.run(["sh", "-c",
                              probe + '\nrecover_pacman_lock "$1" "$2"; '
                              'printf "rc=%s action=%s\\n" "$?" "$lock_action"',
                              "sh", unix(probe_lock), unix(empty_proc)],
                             text=True, capture_output=True, timeout=30)
    assert cleared.stdout.strip() == "rc=0 action=removed", cleared
    assert not probe_lock.exists()
    results.append("pacman_lock_probe_states_distinguish_unprovable_from_absent")
    return results


def identity_checks():
    identity_root = fixture / "identity-root"
    identity_input = fixture / "identity-input"
    identity_root.mkdir()
    identity_input.mkdir()
    functions = assets / "initramfs/runtime-functions.sh"
    commands = (f". {shlex.quote(unix(functions))}; fail() {{ printf '%s\\n' \"$1\"; exit 1; }}; "
                f"log() {{ :; }}; stage_pending_guest_credentials {shlex.quote(unix(identity_root))} {shlex.quote(unix(identity_input))}")
    marker = identity_root / "etc/orchestella/instance-user"
    result = subprocess.run(["sh", "-c", commands], capture_output=True, text=True, timeout=10)
    assert result.returncode == 0 and not marker.exists(), "unknown legacy identity is never invented"
    checks.append("missing_legacy_identity_not_invented")
    (identity_input / "guest.user").write_text("developer\n")
    result = subprocess.run(["sh", "-c", commands], capture_output=True, text=True, timeout=10)
    assert result.returncode == 0, result
    assert marker.read_text() == "developer\n"
    assert not (identity_root / "etc/orchestella/provision-input/guest.password").exists()
    checks.append("ordinary_identity_marker_written_without_unknown_password_reset")
    for invalid in ("root;id\n", "Developer\n", "u\n", "a" * 17 + "\n", "developer\nroot\n"):
        (identity_input / "guest.user").write_text(invalid)
        before = marker.read_bytes()
        result = subprocess.run(["sh", "-c", commands], capture_output=True, text=True, timeout=10)
        assert result.returncode != 0 and marker.read_bytes() == before, "invalid identity preserves old marker"
    checks.append("invalid_identity_refused_before_marker_replacement")
    (identity_input / "guest.user").write_text("developer\n")
    (identity_input / "guest.password").write_text("SyntheticSecret2026\n")
    (identity_input / "guest.sudo").write_text("1\n")
    result = subprocess.run(["sh", "-c", commands], capture_output=True, text=True, timeout=10)
    assert result.returncode == 0, result
    pending = identity_root / "etc/orchestella/provision-input"
    assert (pending / "guest.user").read_text() == "developer\n"
    assert (pending / "guest.sudo").read_text() == "1\n"
    checks.append("explicit_sudo_and_ordinary_user_staged_with_credentials")
    # Execute the production account block with synthetic account tools. Never invoke real useradd/chpasswd.
    source = (assets / "scripts/orchestella-guest-provision.sh").read_text()
    block = source[source.index('identity="$ROOT/etc/orchestella/provision-input"\n'):source.index('\nif [ "$baseline_verified" -eq 0 ]; then', source.index('identity="$ROOT/etc/orchestella/provision-input"\n'))]
    fake_bin = fixture / "identity-tools"
    write(fake_bin / "chpasswd", "#!/bin/sh\nwhile IFS=: read -r user ignored; do printf '%s\\n' \"$user\" >> \"$ROOT/accounts-applied\"; done\n")
    write(fake_bin / "id", "#!/bin/sh\nexit 1\n")
    write(fake_bin / "useradd", "#!/bin/sh\nprintf '%s\\n' \"$*\" >> \"$ROOT/account-created\"\n")
    write(fake_bin / "visudo", "#!/bin/sh\nexit 0\n")
    state_dir = identity_root / "var/lib/orchestella/provision"
    state_dir.mkdir(parents=True, exist_ok=True)
    execute = (f"export ROOT={shlex.quote(unix(identity_root))}; export PATH={shlex.quote(unix(fake_bin))}:$PATH; "
               f"STATE_DIR={shlex.quote(unix(state_dir))}; LOG=/dev/null; distro=debian; "
               "fail_stage() { exit 1; }; " + block)
    result = subprocess.run(["sh", "-c", execute], capture_output=True, text=True, timeout=10)
    assert result.returncode == 0, result
    sudo = identity_root / "etc/sudoers.d/99-orchestella-user"
    assert "developer ALL=(ALL) NOPASSWD:ALL" in sudo.read_text()
    assert (identity_root / "accounts-applied").read_text().splitlines() == ["root", "developer"]
    assert marker.read_text() == "developer\n"
    checks.append("real_account_block_applies_ordinary_identity_and_preserves_marker")
    # An explicit no-sudo update revokes only the owned grant, not a separate user-authored file.
    (pending / "guest.user").write_text("developer\n")
    (pending / "guest.password").write_text("ChangedSyntheticSecret2026\n")
    (pending / "guest.sudo").write_text("0\n")
    user_sudo = sudo.parent / "user-policy"
    user_sudo.write_text("# User-owned configuration must survive\n")
    preserved = user_sudo.read_bytes()
    result = subprocess.run(["sh", "-c", execute], capture_output=True, text=True, timeout=10)
    assert result.returncode == 0, result
    assert not sudo.exists() and user_sudo.read_bytes() == preserved
    checks.append("explicit_no_sudo_revokes_only_managed_grant")
    applied = (identity_root / "accounts-applied").read_bytes()
    result = subprocess.run(["sh", "-c", execute], capture_output=True, text=True, timeout=10)
    assert result.returncode == 0 and (identity_root / "accounts-applied").read_bytes() == applied
    checks.append("unknown_absent_password_never_calls_account_password_tools")
    return checks


def serial_console_checks():
    # Replay the competing getty units seen in the captured Debian console and the
    # missing .device dependency seen in Fedora. Run the real installer, then resolve
    # its emitted units/drop-ins against a minimal vendor+generator filesystem.
    if os.name == "nt":
        raise SystemExit("serial console probes need Linux symlinks; run this mode with the existing WSL Python")
    source = (assets / "initramfs/init").read_text()
    start = source.index("install_serial_autologin_getty() {\n")
    finish = source.index("\nconfigure_systemd_network_dhcp() {", start)
    installer = source[start:finish]
    results = []
    failures = []

    def properties(path):
        data = {}
        for line in path.read_text().splitlines():
            if line and not line.startswith(("#", "[")) and "=" in line:
                key, value = line.split("=", 1)
                if not value:
                    data.pop(key, None)
                else:
                    data[key] = value
        return data

    for label, terminal, device_ready in [
        ("debian_duplicate_console_readers", "ttyAMA0", True),
        ("fedora_serial_device_unit_not_ready", "ttyAMA0", False),
        ("fedora_legacy_owned_console_and_generator", "ttyAMA0", True),
        ("avf_hvc0_has_one_console_owner", "hvc0", True),
    ]:
        tree = fixture / label
        local = tree / "etc/systemd/system"
        vendor = tree / "usr/lib/systemd/system"
        generated = tree / "run/systemd/generator/getty.target.wants"
        write(vendor / "console-getty.service", "[Service]\nTTYPath=/dev/console\nExecStart=-/sbin/agetty --noclear --keep-baud console 115200 vt220\n")
        write(vendor / "serial-getty@.service", "[Unit]\nBindsTo=dev-%i.device\n[Service]\nTTYPath=/dev/%I\nExecStart=-/sbin/agetty --noclear %I 115200 vt220\n")
        write(vendor / "getty@.service", "[Service]\nTTYPath=/dev/%I\nExecStart=-/sbin/agetty --noclear %I 38400 linux\n")
        write(local / "serial-getty@ttyS9.service.d/user.conf", "[Service]\nEnvironment=USER_CUSTOM=keep\n")
        custom = local / "serial-getty@ttyS9.service.d/user.conf"
        before = custom.read_bytes()
        write(tree / "etc/shadow", "root:synthetic-existing-password-hash:20000:0:99999:7:::\n")
        write(tree / "var/lib/orchestella/provision/credentials-v2", "input_sha256=synthetic-existing-fingerprint\n")
        preserved = {p: p.read_bytes() for p in [tree / "etc/shadow", tree / "var/lib/orchestella/provision/credentials-v2"]}
        if "legacy_owned" in label:
            write(local / "orchestella-console.service", "[Service]\nTTYPath=/dev/ttyAMA0\nExecStart=-/sbin/agetty --autologin root --noclear ttyAMA0 115200 vt220\n")
            (local / "getty.target.wants").mkdir()
            (local / "getty.target.wants/orchestella-console.service").symlink_to("/etc/systemd/system/orchestella-console.service")
        generated.mkdir(parents=True)
        for unit in ["console-getty.service", f"serial-getty@{terminal}.service", "getty@tty1.service"]:
            (generated / unit).symlink_to(f"/usr/lib/systemd/system/{unit}")
        # Model only the kernel command-line reader; all installation I/O is real.
        cmd = ("fail() { printf '%s\\n' \"$1\"; exit 1; }; "
               + "kernel_argument() { case \"$1\" in console) printf '%s\\n' "
               + terminal + ";; *) return 1;; esac; }; "
               + installer + "\ninstall_serial_autologin_getty " + shlex.quote(unix(tree)))
        subprocess.run(["sh", "-c", cmd], check=True, capture_output=True, text=True, timeout=10)
        assert custom.read_bytes() == before, "custom getty configuration must survive"

        def snapshot():
            return {str(p.relative_to(local)): ("link", os.readlink(p)) if p.is_symlink() else ("file", p.read_bytes())
                    for p in local.rglob("*") if p.is_symlink() or p.is_file()}

        first = snapshot()
        subprocess.run(["sh", "-c", cmd], check=True, capture_output=True, text=True, timeout=10)
        assert snapshot() == first, "console installation must be byte-idempotent"
        assert all(p.read_bytes() == content for p, content in preserved.items()), "existing passwords and input fingerprints must survive"
        units = {p.name for p in generated.iterdir()}
        for target in ["getty.target.wants", "multi-user.target.wants"]:
            if (local / target).exists():
                units.update(p.name for p in (local / target).iterdir())
        readers = []
        for unit in sorted(units):
            unit_path = local / unit
            if unit_path.is_symlink() and os.readlink(unit_path) == "/dev/null":
                continue
            if not unit_path.is_file():
                template = unit.split("@", 1)[0] + "@.service" if "@" in unit else unit
                unit_path = vendor / (template if "@" in unit else unit)
            if not unit_path.is_file():
                continue
            config = properties(unit_path)
            instance = unit.split("@", 1)[1].removesuffix(".service") if "@" in unit else ""
            dropin_names = ([unit.split("@", 1)[0] + "@.service.d"] if instance else []) + [unit + ".d"]
            for dropin in dropin_names:
                for path in sorted((local / dropin).glob("*.conf")):
                    config.update(properties(path))
            if not device_ready and any(".device" in config.get(key, "") for key in ["Requires", "BindsTo"]):
                continue
            tty = config.get("TTYPath", "").replace("%I", instance).replace("%i", instance)
            if tty == "/dev/console":
                tty = "/dev/" + terminal  # console=ttyAMA0 (QEMU), console=hvc0 (AVF)
            if tty == "/dev/" + terminal:
                readers.append((unit, config.get("ExecStart", "")))
        if len(readers) != 1 or "--autologin root" not in readers[0][1]:
            failures.append(f"{label}: expected one usable autologin reader; actual={readers}")
        else:
            results.append(label)
    # Reject unrecognized console paths before creating any units or masks.
    rejected = fixture / "rejected-console"
    cmd = ("fail() { printf '%s\\n' \"$1\"; exit 1; }; "
           "kernel_argument() { printf '%s\\n' '../../outside'; }; "
           + installer + "\ninstall_serial_autologin_getty " + shlex.quote(unix(rejected)))
    outcome = subprocess.run(["sh", "-c", cmd], capture_output=True, text=True, timeout=10)
    assert outcome.returncode != 0 and "serial-console-device-unsupported" in outcome.stdout
    assert not rejected.exists(), "invalid console input must not write any units"
    results.append("unsupported_console_refused_without_filesystem_changes")
    evidence = work / "serial-console-results.txt"
    evidence.write_text("\n".join(results + failures) + f"\nPASS count={len(results)} FAIL count={len(failures)}\nmode=real-installer-with-synthetic-vendor-and-generator-units\n", encoding="utf-8")
    shutil.copyfile(evidence, work / "serial-console-results.preserved.txt")
    assert not failures, "\n".join(failures)
    return results


def embedded_init_checks():
    # Exercise the production newc writer against the actual shipped base archive.
    # No image is repacked or published; the per-launch override lives in this fixture.
    import gzip
    import json
    repo = assets.parent
    java_source = fixture / "EmbeddedGuestInitProbe.java"
    write(java_source, """import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import io.github.nyzeep.orchestella.runtime.engineqemu.EmbeddedProvisionInput;
public final class EmbeddedGuestInitProbe {
    public static void main(String[] args) throws Exception {
        byte[] rootfs = "synthetic rootfs only".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] init = Files.readAllBytes(Path.of(args[0]));
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rootfs));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        EmbeddedProvisionInput.writeSegment(new ByteArrayInputStream(rootfs), rootfs.length,
                "synthetic-rootfs.tar.gz", "a".repeat(64), null, init, null, null, null,
                false, null, null, null, digest, out);
        Files.write(Path.of(args[1]), out.toByteArray());
    }
}
""")
    writer = repo / "runtime/engine-qemu/src/main/java/io/github/nyzeep/orchestella/runtime/engineqemu/EmbeddedProvisionInput.java"
    subprocess.run(["javac", "-J-XX:-UsePerfData", "-J-Djava.io.tmpdir=" + str(fixture), "-encoding", "UTF-8", "-d", str(fixture), str(writer), str(java_source)], check=True, timeout=30)
    segment = fixture / "guest-init-override.cpio.gz"
    subprocess.run(["java", "-XX:-UsePerfData", "-Djava.io.tmpdir=" + str(fixture), "-cp", str(fixture), "EmbeddedGuestInitProbe", str(assets / "initramfs/init"), str(segment)], check=True, timeout=30)
    base = repo / "app/src/main/resources/initramfs.cpio.gz"
    raw = gzip.decompress(base.read_bytes() + segment.read_bytes())
    position = 0
    inits = []
    trailers = 0
    while position < len(raw):
        while position < len(raw) and raw[position] == 0:
            position += 1
        if position == len(raw):
            break
        assert raw[position:position + 6] == b"070701", "base/override must contain valid newc headers"
        mode = int(raw[position + 14:position + 22], 16)
        size = int(raw[position + 54:position + 62], 16)
        namesize = int(raw[position + 94:position + 102], 16)
        name = raw[position + 110:position + 110 + namesize - 1].decode("utf-8")
        start = (position + 110 + namesize + 3) & ~3
        end = start + size
        assert end <= len(raw), "complete archive entry"
        if name.removeprefix("./") == "init":
            inits.append((mode, raw[start:end]))
        if name == "TRAILER!!!":
            trailers += 1
        position = (end + 3) & ~3
    expected = (assets / "initramfs/init").read_bytes()
    assert trailers == 2 and len(inits) == 2, "base archive and per-launch override must both be processed"
    assert inits[-1] == (0o100755, expected), "the executable final /init must be the current guest source"
    assert b"serial-console-mask" in inits[-1][1] and b"orchestella-console.service" in inits[-1][1]
    # The shipping chain consumes the resource copied by Gradle, then passes its bytes
    # into this same writer. A full APK check is left to the owning device/build agent.
    build = (repo / "app/build.gradle.kts").read_text()
    bootstrapper = (repo / "app/src/main/java/io/github/nyzeep/orchestella/QemuRuntimeBootstrapper.java").read_text()
    assert 'from(rootProject.file("guest-assets/initramfs/init"))' in build and 'rename { "guest_init" }' in build
    assert 'resourceStreams.apply("guest_init")' in bootstrapper and "EmbeddedProvisionInput.writeSegment(" in bootstrapper
    entry = (assets / "initramfs/runtime-entry.sh").read_text()
    runtime = (assets / "initramfs/runtime-functions.sh").read_text()
    restart = entry.split("if grep -Fqx 'provisioning_version=1'", 1)[1].split("elif grep -Fqx", 1)[0]
    assert "boot_guest_root" in restart and "install_native_guest_runtime /newroot" in entry
    assert 'install_serial_autologin_getty "$target_root"' in runtime
    report = {"checks": ["real_writer_last_init_bytes_and_executable_mode", "resource_copy_and_bootstrap_writer_chain", "existing_root_restart_installs_console_fix"],
              "currentInitSha256": hashlib.sha256(expected).hexdigest(), "archiveCount": trailers,
              "baseContainsCurrentInit": inits[0][1] == expected, "deviceValidated": False}
    evidence = work / "embedded-guest-init-results.json"
    evidence.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    shutil.copyfile(evidence, work / "embedded-guest-init-results.preserved.json")
    return report["checks"]


if "--embedded-init-only" in sys.argv:
    checks.extend(embedded_init_checks())
    shutil.rmtree(fixture)
    print(f"EMBEDDED_GUEST_INIT_TEST_OK checks={len(checks)}")
    raise SystemExit(0)


if "--serial-console-only" in sys.argv:
    checks.extend(serial_console_checks())
    shutil.rmtree(fixture)
    print(f"SERIAL_CONSOLE_TEST_OK checks={len(checks)}")
    raise SystemExit(0)


if "--identity-only" in sys.argv:
    import json
    identity_checks()
    evidence = work / "identity-results.json"
    evidence.write_text(json.dumps({"checks": checks, "passed": len(checks), "guestValidated": False}, indent=2), encoding="utf-8")
    shutil.copyfile(evidence, work / "identity-results.preserved.json")
    print(f"IDENTITY_TEST_OK checks={len(checks)} guestValidated=false")
    raise SystemExit(0)


if "--manual-recovery-only" in sys.argv:
    checks.extend(manual_recovery_checks())
    evidence = work / "manual-recovery-results.txt"
    evidence.write_text("\n".join(checks) + f"\nPASS count={len(checks)}\nmode=synthetic-exec-dispatch-with-preserved-root-state\n", encoding="utf-8")
    shutil.copyfile(evidence, work / "manual-recovery-results.preserved.txt")
    shutil.rmtree(fixture)
    print(f"MANUAL_RECOVERY_TEST_OK checks={len(checks)}")
    raise SystemExit(0)


def graphics_environment_checks():
    # Execute the canonical POSIX shell script 10-orchestella-graphics.sh in a clean
    # /bin/sh subshell against controlled synthetic ICD, probe, DRM, and cmdline seams.
    gfx_script = assets / "shell/10-orchestella-graphics.sh"
    gfx_fixture = fixture / "graphics-env"
    gfx_fixture.mkdir(parents=True, exist_ok=True)
    results = []

    probe_vars = [
        "GALLIUM_DRIVER",
        "VK_ICD_FILENAMES",
        "MESA_GL_VERSION_OVERRIDE",
        "MESA_GLES_VERSION_OVERRIDE",
        "ORCHESTELLA_GRAPHICS_BACKEND",
        "DROIDLAYER_GRAPHICS_BACKEND",
        "ORCHESTELLA_GPU_TIER",
        "ORCHESTELLA_GPU_HARDWARE_ACCELERATED",
        "ORCHESTELLA_GPU_FALLBACK_REASON",
        "ORCHESTELLA_GPU_GL_VERSION",
        "ORCHESTELLA_GPU_VK_API_VERSION",
        "ORCHESTELLA_BLENDER_GL43_SUPPORTED",
        "ORCHESTELLA_BLENDER_VK12_SUPPORTED",
    ]

    def run_gfx(env_overrides):
        empty_dir = gfx_fixture / "empty"
        empty_dir.mkdir(exist_ok=True)
        empty_cmdline = gfx_fixture / "empty-cmdline"
        if not empty_cmdline.exists():
            empty_cmdline.write_text("console=ttyAMA0\n", encoding="utf-8", newline="\n")
        env = {
            "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
            "ORCHESTELLA_PROC_CMDLINE": unix(empty_cmdline),
            "ORCHESTELLA_VK_ICD_DIRS": unix(empty_dir),
            "ORCHESTELLA_DRI_DIR": unix(empty_dir),
            "ORCHESTELLA_SYS_DRM_DIR": unix(empty_dir),
            "ORCHESTELLA_SYS_VIRTIO_GPU_DIR": unix(empty_dir / "no-virtio"),
            "ORCHESTELLA_PROC_MODULES": unix(empty_dir / "no-modules"),
            "ORCHESTELLA_GPU_PROBE_FILE": unix(empty_dir / "no-probe.json"),
            "ORCHESTELLA_VULKANINFO_BIN": unix(empty_dir / "no-vulkaninfo"),
        }
        env.update(env_overrides)
        emit_lines = "; ".join(
            f'printf "{name}=%s\\n" "${{{name}-__UNSET__}}"' for name in probe_vars
        )
        cmd = f'. {shlex.quote(unix(gfx_script))}; {emit_lines}'
        outcome = subprocess.run(
            ["sh", "-c", cmd], env=env, capture_output=True, text=True, timeout=10
        )
        assert outcome.returncode == 0, (env_overrides, outcome.stdout, outcome.stderr)
        parsed = {}
        for line in outcome.stdout.splitlines():
            key, value = line.split("=", 1)
            parsed[key] = None if value == "__UNSET__" else value
        return parsed

    # 1. Forced software fallback escape hatches via env vars
    for flag in ("ORCHESTELLA_GPU_DISABLED", "DROIDLAYER_GPU_DISABLED", "VIRGL_FORCE_LLVMPIPE"):
        res = run_gfx({
            flag: "1",
            "MESA_GL_VERSION_OVERRIDE": "4.6",
            "MESA_GLES_VERSION_OVERRIDE": "3.2",
        })
        assert res["GALLIUM_DRIVER"] == "llvmpipe", (flag, res)
        assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "llvmpipe", (flag, res)
        assert res["DROIDLAYER_GRAPHICS_BACKEND"] == "llvmpipe", (flag, res)
        assert res["ORCHESTELLA_GPU_TIER"] == "llvmpipe", (flag, res)
        assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "0", (flag, res)
        assert res["ORCHESTELLA_GPU_FALLBACK_REASON"] == "disabled", (flag, res)
        assert res["MESA_GL_VERSION_OVERRIDE"] is None, (flag, res)
        assert res["MESA_GLES_VERSION_OVERRIDE"] is None, (flag, res)
        assert res["VK_ICD_FILENAMES"] is None, (flag, res)
    results.append("graphics_env_escape_hatches_force_llvmpipe_without_overrides")

    # 2. Forced software fallback via /proc/cmdline tokens
    for token in ("orchestella.gpu=0", "droidlayer.gpu=0", "nomodeset"):
        cmdline = gfx_fixture / f"cmdline-{token.replace('=', '_')}"
        cmdline.write_text(f"console=ttyAMA0 {token} quiet\n", encoding="utf-8", newline="\n")
        res = run_gfx({"ORCHESTELLA_PROC_CMDLINE": unix(cmdline)})
        assert res["GALLIUM_DRIVER"] == "llvmpipe", (token, res)
        assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "llvmpipe", (token, res)
        assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "0", (token, res)
        assert res["ORCHESTELLA_GPU_FALLBACK_REASON"] == "cmdline-disabled", (token, res)
        assert res["MESA_GL_VERSION_OVERRIDE"] is None, (token, res)
        assert res["MESA_GLES_VERSION_OVERRIDE"] is None, (token, res)
    results.append("graphics_cmdline_escape_hatches_force_llvmpipe")

    # Helper to create a synthetic non-CPU Orchestella Vulkan ICD + dummy .so
    icd_dir = gfx_fixture / "vk-icd"
    icd_dir.mkdir(exist_ok=True)
    fake_so = icd_dir / "libvulkan_orchestella.so"
    fake_so.write_bytes(b"\x7fELFsynthetic-icd\n")
    icd_json = icd_dir / "orchestella_icd.json"
    icd_json.write_text(
        '{\n  "file_format_version": "1.0.0",\n  "ICD": {\n    "library_path": "'
        + unix(fake_so)
        + '",\n    "api_version": "1.2.0"\n  }\n}\n',
        encoding="utf-8",
        newline="\n",
    )

    # 3. Tier 1: Track 2 UML Vulkan Remoting ICD + Mesa Zink (vulkan-native-1.2 / vulkan-zink-gl43)
    probe_tier1 = gfx_fixture / "probe-tier1.json"
    probe_tier1.write_text(
        '{"available":true,"tier":"vulkan-zink-gl43","deviceName":"Orchestella Virtual Vulkan GPU (Host NDK)",'
        '"deviceType":"INTEGRATED_GPU","deviceApiVersion":"1.2.198","gl_version":"4.6",'
        '"hardware_accelerated":true,"blender_gl43_supported":true,"blender_vk12_supported":true}\n',
        encoding="utf-8",
        newline="\n",
    )
    res = run_gfx({
        "ORCHESTELLA_VK_ICD_DIRS": unix(icd_dir),
        "ORCHESTELLA_GPU_PROBE_FILE": unix(probe_tier1),
        "MESA_GL_VERSION_OVERRIDE": "3.2",
        "MESA_GLES_VERSION_OVERRIDE": "3.2",
    })
    assert res["VK_ICD_FILENAMES"] == unix(icd_json), res
    assert res["GALLIUM_DRIVER"] == "zink", res
    assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "vulkan-zink", res
    assert res["DROIDLAYER_GRAPHICS_BACKEND"] == "vulkan-zink", res
    assert res["ORCHESTELLA_GPU_TIER"] == "vulkan-zink", res
    assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "1", res
    assert res["ORCHESTELLA_GPU_FALLBACK_REASON"] == "", res
    assert res["ORCHESTELLA_GPU_GL_VERSION"] == "4.6", res
    assert res["ORCHESTELLA_GPU_VK_API_VERSION"] == "1.2.198", res
    assert res["ORCHESTELLA_BLENDER_GL43_SUPPORTED"] == "1", res
    assert res["ORCHESTELLA_BLENDER_VK12_SUPPORTED"] == "1", res
    assert res["MESA_GL_VERSION_OVERRIDE"] is None, res
    assert res["MESA_GLES_VERSION_OVERRIDE"] is None, res
    results.append("graphics_tier1_vulkan_zink_sets_icd_and_unsets_gl_overrides")

    # 4. Tier 2: basic-3d / vulkan-gles3 (device-4k: Vulkan 1.1.128, Zink GLES 3.2, no GL 4.3)
    probe_tier2 = gfx_fixture / "probe-tier2.json"
    probe_tier2.write_text(
        '{"available":true,"tier":"basic-3d","deviceName":"Orchestella Virtual Vulkan GPU (Host NDK)",'
        '"deviceType":"INTEGRATED_GPU","deviceApiVersion":"1.1.128","gl_version":"3.1",'
        '"hardware_accelerated":true,"blender_gl43_supported":false,"blender_vk12_supported":false}\n',
        encoding="utf-8",
        newline="\n",
    )
    res = run_gfx({
        "ORCHESTELLA_VK_ICD_DIRS": unix(icd_dir),
        "ORCHESTELLA_GPU_PROBE_FILE": unix(probe_tier2),
    })
    assert res["VK_ICD_FILENAMES"] == unix(icd_json), res
    assert res["GALLIUM_DRIVER"] == "zink", res
    assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "vulkan-gles3", res
    assert res["ORCHESTELLA_GPU_TIER"] == "basic-3d", res
    assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "1", res
    assert res["ORCHESTELLA_BLENDER_GL43_SUPPORTED"] == "0", res
    assert res["ORCHESTELLA_BLENDER_VK12_SUPPORTED"] == "0", res
    assert res["MESA_GL_VERSION_OVERRIDE"] is None, res
    assert res["MESA_GLES_VERSION_OVERRIDE"] is None, res
    results.append("graphics_tier2_basic_3d_reports_vulkan_gles3_honestly")

    # 5. CRITICAL CPU / Software Renderer Rejection: lavapipe ICD, VK_PHYSICAL_DEVICE_TYPE_CPU, llvmpipe
    lvp_dir = gfx_fixture / "lvp-icd"
    lvp_dir.mkdir(exist_ok=True)
    lvp_so = lvp_dir / "libvulkan_lvp.so"
    lvp_so.write_bytes(b"\x7fELFsynthetic-lavapipe\n")
    (lvp_dir / "lvp_icd.aarch64.json").write_text(
        '{"file_format_version":"1.0.0","ICD":{"library_path":"' + unix(lvp_so) + '","api_version":"1.3.0"}}\n',
        encoding="utf-8",
        newline="\n",
    )
    res = run_gfx({"ORCHESTELLA_VK_ICD_DIRS": unix(lvp_dir)})
    assert res["GALLIUM_DRIVER"] == "llvmpipe", res
    assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "llvmpipe", res
    assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "0", res
    assert res["ORCHESTELLA_GPU_FALLBACK_REASON"] == "cpu-vulkan-rejected", res
    assert res["VK_ICD_FILENAMES"] is None, res
    results.append("graphics_rejects_lavapipe_icd_as_cpu_software_renderer")

    probe_cpu = gfx_fixture / "probe-cpu.json"
    probe_cpu.write_text(
        '{"available":false,"tier":"llvmpipe","deviceName":"llvmpipe (LLVM 19.1.7)",'
        '"deviceType":"VK_PHYSICAL_DEVICE_TYPE_CPU","deviceApiVersion":"1.3.289",'
        '"hardware_accelerated":false}\n',
        encoding="utf-8",
        newline="\n",
    )
    res = run_gfx({
        "ORCHESTELLA_VK_ICD_DIRS": unix(icd_dir),
        "ORCHESTELLA_GPU_PROBE_FILE": unix(probe_cpu),
    })
    assert res["GALLIUM_DRIVER"] == "llvmpipe", res
    assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "llvmpipe", res
    assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "0", res
    assert res["ORCHESTELLA_GPU_FALLBACK_REASON"] == "cpu-vulkan-rejected", res
    assert res["VK_ICD_FILENAMES"] is None, res
    results.append("graphics_rejects_cpu_device_type_in_probe_json")

    for sw_name in ("softpipe", "swrast"):
        probe_sw = gfx_fixture / f"probe-{sw_name}.json"
        probe_sw.write_text(
            f'{{"available":true,"tier":"vulkan-zink-gl43","deviceName":"Mesa {sw_name}",'
            '"deviceType":"INTEGRATED_GPU","deviceApiVersion":"1.3.289","hardware_accelerated":true}\n',
            encoding="utf-8",
            newline="\n",
        )
        res = run_gfx({
            "ORCHESTELLA_VK_ICD_DIRS": unix(icd_dir),
            "ORCHESTELLA_GPU_PROBE_FILE": unix(probe_sw),
        })
        assert res["GALLIUM_DRIVER"] == "llvmpipe", (sw_name, res)
        assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "llvmpipe", (sw_name, res)
        assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "0", (sw_name, res)
        assert res["ORCHESTELLA_GPU_FALLBACK_REASON"] == "cpu-vulkan-rejected", (sw_name, res)
        assert res["VK_ICD_FILENAMES"] is None, (sw_name, res)
    results.append("graphics_rejects_softpipe_and_swrast_in_probe_json")

    # vulkaninfo stub reporting PHYSICAL_DEVICE_TYPE_CPU must also be rejected
    vkinfo_cpu = gfx_fixture / "vulkaninfo-cpu"
    write(
        vkinfo_cpu,
        "#!/bin/sh\n"
        "printf 'GPU0:\\n\\tapiVersion = 1.3.289\\n\\tdeviceType = PHYSICAL_DEVICE_TYPE_CPU\\n"
        "\\tdeviceName = llvmpipe (LLVM 19.1.7, 128 bits)\\n'\n",
    )
    res = run_gfx({
        "ORCHESTELLA_VK_ICD_DIRS": unix(icd_dir),
        "ORCHESTELLA_VULKANINFO_BIN": unix(vkinfo_cpu),
    })
    assert res["GALLIUM_DRIVER"] == "llvmpipe", res
    assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "llvmpipe", res
    assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "0", res
    assert res["ORCHESTELLA_GPU_FALLBACK_REASON"] == "cpu-vulkan-rejected", res
    assert res["VK_ICD_FILENAMES"] is None, res
    results.append("graphics_rejects_cpu_device_type_from_vulkaninfo")

    # 6. Legacy VirGL DRM renderD128 fallback WITHOUT MESA_GL_VERSION_OVERRIDE
    sys_drm = gfx_fixture / "sys-drm"
    (sys_drm / "renderD128").mkdir(parents=True, exist_ok=True)
    res = run_gfx({
        "ORCHESTELLA_SYS_DRM_DIR": unix(sys_drm),
        "MESA_GL_VERSION_OVERRIDE": "3.2",
        "MESA_GLES_VERSION_OVERRIDE": "3.2",
    })
    assert res["GALLIUM_DRIVER"] == "virgl", res
    assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "virgl", res
    assert res["ORCHESTELLA_GPU_TIER"] == "virgl", res
    assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "1", res
    assert res["MESA_GL_VERSION_OVERRIDE"] is None, res
    assert res["MESA_GLES_VERSION_OVERRIDE"] is None, res
    assert res["VK_ICD_FILENAMES"] is None, res
    results.append("graphics_legacy_virgl_enabled_without_gl_version_override")

    # 7. Missing GPU channel -> honest llvmpipe fallback with no-gpu-channel
    res = run_gfx({})
    assert res["GALLIUM_DRIVER"] == "llvmpipe", res
    assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "llvmpipe", res
    assert res["ORCHESTELLA_GPU_TIER"] == "llvmpipe", res
    assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "0", res
    assert res["ORCHESTELLA_GPU_FALLBACK_REASON"] == "no-gpu-channel", res
    assert res["MESA_GL_VERSION_OVERRIDE"] is None, res
    assert res["MESA_GLES_VERSION_OVERRIDE"] is None, res
    results.append("graphics_missing_channel_falls_back_to_llvmpipe")

    # 8. ICD referencing nonexistent library must fail closed to llvmpipe
    broken_icd_dir = gfx_fixture / "broken-icd"
    broken_icd_dir.mkdir(exist_ok=True)
    (broken_icd_dir / "orchestella_icd.json").write_text(
        '{"file_format_version":"1.0.0","ICD":{"library_path":"/nonexistent/libvulkan_orchestella.so"}}\n',
        encoding="utf-8",
        newline="\n",
    )
    res = run_gfx({"ORCHESTELLA_VK_ICD_DIRS": unix(broken_icd_dir)})
    assert res["GALLIUM_DRIVER"] == "llvmpipe", res
    assert res["ORCHESTELLA_GRAPHICS_BACKEND"] == "llvmpipe", res
    assert res["ORCHESTELLA_GPU_HARDWARE_ACCELERATED"] == "0", res
    assert res["VK_ICD_FILENAMES"] is None, res
    results.append("graphics_missing_icd_library_fails_closed_to_llvmpipe")

    return results


if "--graphics-only" in sys.argv:
    checks.extend(graphics_environment_checks())
    shutil.rmtree(fixture)
    print(f"GRAPHICS_ENV_TEST_OK checks={len(checks)}")
    raise SystemExit(0)

checks.extend(provision_path_checks())
if "--provision-path-only" in sys.argv:
    evidence = work / "provision-path-results.txt"
    evidence.write_text("\n".join(checks) + f"\nPASS count={len(checks)}\nmode=real-bash-child-path-with-gnu-tools-and-synthetic-busybox-rejections\n", encoding="utf-8")
    shutil.copyfile(evidence, work / "provision-path-results.preserved.txt")
    shutil.rmtree(fixture)
    print(f"PROVISION_PATH_TEST_OK checks={len(checks)} guestValidated=false")
    raise SystemExit(0)


checks.extend(recovery_shell_checks())
if "--recovery-shell-only" in sys.argv:
    evidence = work / "recovery-shell-selection-results.txt"
    evidence.write_text("\n".join(checks) + f"\nPASS count={len(checks)}\nmode=synthetic-ELF-and-loader-probe\n", encoding="utf-8")
    shutil.copyfile(evidence, work / "recovery-shell-selection-results.preserved.txt")
    shutil.rmtree(fixture)
    print(f"RECOVERY_SHELL_SELECTION_TEST_OK checks={len(checks)}")
    raise SystemExit(0)


if os.name != "nt":
    checks.extend(serial_console_checks())
else:
    skips.append("SERIAL_CONSOLE_NATIVE_SYMLINK_PROBE_SKIPPED platform=win32 run=--serial-console-only-under-WSL")


def run(mode="--native", extra=""):
    cmd = (f"export PATH={shlex.quote(unix(stubs))}:$PATH; "
           f"export ORCHESTELLA_PROVISION_ROOT={shlex.quote(unix(root))}; "
           f"{extra}sh {shlex.quote(unix(script))} {mode}")
    return subprocess.run(["sh", "-c", cmd], text=True, capture_output=True, timeout=30)


def expect(name, outcome, status, stage=None):
    data = dict(line.split("=", 1) for line in state.read_text().splitlines())
    assert data["status"] == status, (name, outcome.returncode, outcome.stdout, outcome.stderr, data)
    if stage:
        assert data["stage"] == stage, (name, data)
    assert done.exists() == (status == "ready"), (name, data)
    assert (outcome.returncode == 0) == (status in ("ready", "awaiting-init", "action-required")), (name, outcome.stderr)
    checks.append(name)


def first_login_apt_checks():
    source = (assets / "initramfs/runtime-functions.sh").read_text()
    profile = source.split('02-orchestella-provision-status.sh" <<\'EOF\'\n', 1)[1].split("EOF\n", 1)[0]
    tree = fixture / "first-login"
    write(tree / "bin/apt", """#!/bin/sh
printf 'called: %s|%s|%s\\n' "$1" "$2" "$3"
exit 17
""")
    shutil.copyfile(tree / "bin/apt", tree / "bin/apt-get")
    (tree / "bin/apt-get").chmod(0o755)
    write(tree / "bin/sleep", """#!/bin/sh
echo waiting
printf 'status=running\\nstage=package-install\\n' > "$FIXTURE/state"
""")
    profile = profile.replace("/var/lib/orchestella/provision/state", '"$FIXTURE/state"')
    profile = profile.replace("/run/orchestella-provision.lock/pid", '"$FIXTURE/pid"')
    write(tree / "profile", profile)
    # Windows may resolve a bare "bash" to the WSL launcher ahead of PATH.
    # Use the same toolchain as cygpath and verify the fixture before any write.
    bash = shutil.which("bash")
    if os.name == "nt":
        cygpath = shutil.which("cygpath")
        bash = Path(cygpath).with_name("bash.exe") if cygpath else None
    if not bash or not Path(bash).is_file():
        raise RuntimeError("first-login checks require a local Bash interpreter")
    guard = """
[[ -n $FIXTURE && "$FIXTURE" -ef . && -f ./profile && -f ./state ]] || exit 125
export PATH="$FIXTURE/bin:/usr/bin:/bin"
for tool in apt apt-get sleep; do
    [[ "$(command -v "$tool")" == "$FIXTURE/bin/$tool" ]] || exit 125
done
"""
    def run_bash(body, fixture_path):
        env = dict(os.environ, FIXTURE=fixture_path, HISTFILE="/dev/null", INPUTRC="/dev/null")
        return subprocess.run([bash, "--noprofile", "--norc", "-ic", guard + body], cwd=tree, env=env,
                              stdin=subprocess.DEVNULL, text=True, capture_output=True, timeout=5)

    write(tree / "state", "status=running\nstage=repository-refresh\n")
    for invalid in ("", unix(fixture.resolve())):
        blocked = run_bash("exit 99", invalid)
        assert blocked.returncode == 125, blocked
    checks.append("first_login_rejects_missing_or_mismatched_fixture")
    tree_path = unix(tree.resolve())
    for command, owner, waited in [("apt update", "$$", True), ("apt-get update", "$$", True),
                                   ("apt list", "$$", False), ("apt update", "invalid", False)]:
        write(tree / "state", "status=running\nstage=repository-refresh\n")
        script_body = f'echo {owner} > ./pid || exit 125\n. ./profile || exit 125\n{command} -o "a b"\n'
        result = run_bash(script_body, tree_path)
        assert result.returncode == 17, (command, result)
        assert result.stdout.count("waiting") == int(waited), (command, result)
        assert result.stdout.count(f"called: {command.split()[1]}|-o|a b") == 1, (command, result)
    checks.append("first_login_waits_for_owned_apt_refresh_only")


first_login_apt_checks()
(root / "install-failed").touch()
expect("package_install_failure_not_success", run(), "failed", "package-install")
assert not (root / "usr/sbin/policy-rc.d").exists()
(root / "install-failed").unlink()
expect("retry_after_install_failure", run("--retry"), "ready", "verified")
assert "PasswordAuthentication no" in (root / "etc/ssh/sshd_config.orchestella").read_text()
assert "PermitEmptyPasswords no" in (root / "etc/ssh/sshd_config.orchestella").read_text()
checks.append("missing_credentials_never_enable_password_ssh")
calls = (root / "calls").read_text()
expect("idempotent_verified_retry", run("--retry"), "ready", "verified")
assert (root / "calls").read_text() == calls, "idempotent run performed package transactions"
write(stubs / "systemd-sysusers", """#!/bin/sh
[ "$#" = 2 ] && [ "$1" = "--root=$ORCHESTELLA_PROVISION_ROOT" ] && [ "$2" = openssh-server.conf ] || exit 9
printf 'repaired\\n' >> "$ORCHESTELLA_PROVISION_ROOT/sysusers-calls"
[ ! -f "$ORCHESTELLA_PROVISION_ROOT/sysusers-failed" ] || exit 15
printf 'sshd:x:211:65534:sshd user:/run/sshd:/usr/sbin/nologin\\n' >> "$ORCHESTELLA_PROVISION_ROOT/etc/passwd"
""")
write(root / "etc/passwd", "other:x:300:300:other:/nonexistent:/bin/sh\n")
write(root / "usr/lib/sysusers.d/openssh-server.conf", 'u sshd -:nogroup "sshd user" /run/sshd\n')
write(root / "etc/ssh/sshd_config", "# private user config\nPasswordAuthentication no\n")
vendor_config = root / "etc/ssh/sshd_config"
managed_config = root / "etc/ssh/sshd_config.orchestella"
managed_unit = root / "etc/systemd/system/ssh.service.d/orchestella.conf"
saved_config, saved_unit = managed_config.read_bytes(), managed_unit.read_bytes()
sysusers_log = root / "sysusers-calls"
done.unlink()
(root / "service-disabled").touch()
expect("debian_disabled_service_preserved", run(), "action-required", "ssh-configuration")
(root / "service-disabled").unlink()
write(managed_config, "PermitRootLogin no\n")
expect("debian_custom_ssh_policy_preserved", run(), "action-required", "ssh-configuration")
assert managed_config.read_text() == "PermitRootLogin no\n"
managed_config.write_bytes(saved_config)
write(managed_unit, "[Service]\nPrivateTmp=yes\n")
expect("debian_custom_unit_preserved", run(), "action-required", "ssh-configuration")
assert managed_unit.read_text() == "[Service]\nPrivateTmp=yes\n"
managed_unit.write_bytes(saved_unit)
override = root / "etc/sysusers.d/openssh-server.conf"
write(override, "# locally masked\n")
expect("debian_local_sysusers_preserved", run(), "action-required", "ssh-configuration")
override.unlink()
assert not sysusers_log.exists()
(root / "sysusers-failed").touch()
expect("debian_sysusers_failure_not_ready", run(), "failed", "ssh-privsep")
(root / "sysusers-failed").unlink()
expect("debian_privsep_recovered_offline", run("--retry"), "ready", "verified")
assert sysusers_log.read_text().splitlines() == ["repaired", "repaired"]
assert (root / "etc/passwd").read_text().startswith("other:x:300:300:")
assert vendor_config.read_text() == "# private user config\nPasswordAuthentication no\n"
assert managed_config.read_bytes() == saved_config and managed_unit.read_bytes() == saved_unit
done.unlink()
expect("debian_existing_privsep_untouched", run(), "ready", "verified")
assert len(sysusers_log.read_text().splitlines()) == 2 and (root / "calls").read_text() == calls
(root / "inventory-missing").touch()
expect("inventory_failure_not_success", run(), "failed", "package-verification")
(root / "inventory-missing").unlink()
(root / "service-failed").touch()
expect("service_failure_not_success", run(), "failed", "service-verification")
(root / "service-failed").unlink()
(root / "var/lib/orchestella/provision/packages-v2").unlink(missing_ok=True)
(root / "offline").touch()
expect("offline_preserves_retry_state", run(), "failed", "repository-refresh")
(root / "offline").unlink()
expect("network_restored_retry", run("--retry"), "ready", "verified")
# Corrupted native init must force a reinstall even if dpkg still considers the package installed.
write(root / "usr/lib/systemd/systemd", "#!/bin/sh\n# Orchestella minimal Linux init supervisor\n")
expect("native_init_invalid_not_success", run(), "failed", "init-verification")
(root / "repair-init").touch()
expect("native_init_reinstall_retry", run("--retry"), "ready", "verified")
assert "--reinstall systemd systemd-sysv" in (root / "calls").read_text()
write(root / "proc/1/comm", "sh\n")
expect("bootstrap_requires_real_pid1", run("--bootstrap"), "awaiting-init", "native-handoff")
assert not done.exists()
write(root / "proc/1/comm", "systemd\n")
calls_before_handoff = (root / "calls").read_bytes()
(root / "offline").touch()
expect("post_handoff_services_verify", run(), "ready", "verified")
assert (root / "calls").read_bytes() == calls_before_handoff
(root / "offline").unlink()
checks.append("native_handoff_reuses_verified_baseline_even_offline")
done.unlink()
(root / "locale-missing").touch()
expect("missing_locale_repaired_without_reinstalling_packages", run(), "ready", "verified")
locale_calls = (root / "locale-calls").read_bytes()
done.unlink()
expect("generated_locale_is_not_repeated_on_handoff", run(), "ready", "verified")
assert (root / "locale-calls").read_bytes() == locale_calls
# A stale early-success flag from the old implementation is never trusted.
write(done, "")
(root / "var/lib/orchestella/provision/packages-v2").unlink(missing_ok=True)
(root / "offline").touch()
expect("legacy_early_marker_not_success", run(), "failed", "repository-refresh")
(root / "offline").unlink()
write(root / "etc/apt/sources.list", """# orchestella-mirror-policy=multi-tier
# Tier 1: unavailable
 deb http://ignored.invalid/debian trixie main
deb http://bad.invalid/debian trixie main
# Tier 2: available
deb http://good.invalid/debian trixie main
# Tier 3: available
deb http://official.invalid/debian trixie main
""")
expect("apt_tiers_fallback_sequentially", run(), "ready", "verified")
active = (root / "etc/apt/sources.list").read_text()
assert "good.invalid" in active and "bad.invalid" not in active and "official.invalid" not in active
# Package and state commands never print or record the synthetic password.
secret = "SyntheticPasswordValue2026"
write(root / "etc/orchestella/provision-input/guest.password", secret)
write(stubs / "chpasswd", "#!/bin/sh\ninput=\"$(cat)\"\nexit 0\n")
expect("pending_credentials_bypass_ready_shortcut", run(), "ready", "verified")
assert not (root / "etc/orchestella/provision-input/guest.password").exists()
assert secret not in (root / "var/log/orchestella-provision.log.txt").read_text()
assert "PasswordAuthentication yes" in (root / "etc/ssh/sshd_config.orchestella").read_text()
assert "PermitRootLogin yes" in (root / "etc/ssh/sshd_config.orchestella").read_text()
assert "PermitEmptyPasswords no" in (root / "etc/ssh/sshd_config.orchestella").read_text()
checks.append("applied_random_credentials_enable_authenticated_ssh")
# Missing/invalid SSH configuration cannot produce success.
(root / "ssh-invalid").touch()
expect("ssh_config_failure_not_success", run(), "failed", "ssh-configuration")
(root / "ssh-invalid").unlink()
# Existing ownership policy remains byte-identical; provisioning never deletes it.
write(root / "usr/sbin/policy-rc.d", "#!/bin/sh\nexit 101\n# user policy\n")
before = (root / "usr/sbin/policy-rc.d").read_bytes()
expect("user_package_policy_preserved", run(), "ready", "verified")
assert (root / "usr/sbin/policy-rc.d").read_bytes() == before
assert "restart ssh.service" in (root / "service-calls").read_text()
checks.append("managed_ssh_configuration_applied_to_running_service")
# HTTPS-only mirror bootstraps CAs using signed official APT input without overwriting user sources.
write(root / "etc/apt/sources.list", "deb https://selected.invalid/debian trixie main\n")
user_sources = (root / "etc/apt/sources.list").read_bytes()
(root / "etc/ssl/certs/ca-certificates.crt").unlink()
done.unlink()
(root / "install-failed").touch()
expect("ca_bootstrap_failure_not_success", run(), "failed", "certificate-bootstrap-install")
assert (root / "etc/apt/sources.list").read_bytes() == user_sources
(root / "install-failed").unlink()
expect("ca_bootstrap_retry_preserves_selected_mirror", run("--retry"), "ready", "verified")
assert (root / "etc/apt/sources.list").read_bytes() == user_sources
ca_list = (root / "var/lib/orchestella/provision/ca-bootstrap.list").read_text()
assert "deb http://deb.debian.org/debian/ trixie main" in ca_list
assert "trusted=yes" not in ca_list
assert "Dir::Etc::sourceparts=-" in (root / "calls").read_text()
checks.append("ca_bootstrap_retains_apt_signatures_and_sources")

# Init template functions operate on synthetic filesystem trees, never /dev or a real root volume.
function_fixture = fixture / "function-fixture"
function_fixture.mkdir()
function_path = unix(assets / "initramfs/runtime-functions.sh")
network_tree = function_fixture / "network"
profile = network_tree / "etc/systemd/network/eth0.network"
network_overlay = network_tree / "run/systemd/network/eth0.network.d/50-orchestella-gvproxy.conf"
stock_profile = "[Match]\nName=eth0\n\n[Network]\nDHCP=true\n\n[DHCPv4]\nUseDomains=true\nUseMTU=true\n\n[DHCP]\nClientIdentifier=mac\n"
write(profile, stock_profile)
def pin_guest(ip="192.168.127.15", debian="true"):
    cmd = (f"set -eu; . {shlex.quote(function_path)}; is_official_debian_systemd_init() {{ {debian}; }}; "
           f"GUEST_IP={ip} GUEST_GW=192.168.127.1 GUEST_MASK=255.255.255.0 GUEST_DNS=192.168.127.1; "
           f"pin_debian_gateway_address {shlex.quote(unix(network_tree))}")
    subprocess.run(["sh", "-c", cmd], check=True)
pin_guest(ip="10.0.2.15")
pin_guest(debian="false")
assert not network_overlay.exists()
pin_guest()
pin_guest()
assert network_overlay.read_text() == "[Network]\nDHCP=no\nAddress=192.168.127.15/24\nGateway=192.168.127.1\nDNS=192.168.127.1\n"
assert profile.read_text() == stock_profile
network_overlay.unlink()
write(profile, stock_profile + "# custom\n")
pin_guest()
assert not network_overlay.exists()
write(profile, stock_profile)
write(profile.parent / "eth0.network.d" / "user.conf", "[Network]\nDHCP=yes\n")
pin_guest()
assert not network_overlay.exists()
checks.extend(["debian_gvproxy_stock_network_pinned_at_runtime", "custom_and_non_qemu_network_unchanged"])
init_path = assets / "initramfs/init"
launcher_source = init_path.read_text()
launcher_begin = launcher_source.index("install_systemd_guest_agent_service() {")
launcher_end = launcher_source.index("install_official_debian_systemd_flavor() {", launcher_begin)
write(fixture / "launcher-functions.sh", launcher_source[launcher_begin:launcher_end])
# ELF headers are synthetic. chroot is replaced by a fixture-only probe.
for name, distro in [("systemd", "debian"), ("alpine", "alpine")]:
    tree = function_fixture / name
    write(tree / "etc/os-release", f"ID={distro}\n")
    write(tree / "usr/lib/systemd/systemd", "\x7fELFsynthetic-systemd")
    write(tree / "bin/busybox", "\x7fELFsynthetic-busybox")
    write(tree / "sbin/openrc", "#!/bin/sh\nexit 0\n")
    if os.name != "nt":
        (tree / "sbin/init").symlink_to("/usr/lib/systemd/systemd" if distro == "debian" else "../bin/busybox")
    else:
        # MSYS ln creates a portable link representation; no Windows symlink privilege required.
        link_env = dict(os.environ)
        link_env["MSYS"] = "winsymlinks:nativestrict"
        linked = subprocess.run(["sh", "-c", f"ln -s {'/usr/lib/systemd/systemd' if distro == 'debian' else '../bin/busybox'} {shlex.quote(unix(tree / 'sbin/init'))}"], env=link_env, capture_output=True)
        if linked.returncode:
            skips.append(f"NATIVE_SYMLINK_EXECUTION_SKIPPED distro={distro} platform=win32")
            print(skips[-1] + "; production no-write-through guard checked")
    native_path = tree / ("usr/lib/systemd/systemd" if distro == "debian" else "bin/busybox")
    original = hashlib.sha256(native_path.read_bytes()).hexdigest()
    cmd = (f". {shlex.quote(function_path)}; . {shlex.quote(unix(fixture / 'launcher-functions.sh'))}; "
           "fail() { printf '%s\\n' \"$1\"; exit 1; }; "
           "kernel_argument() { return 1; }; chroot() { return 0; }; "
           f"select_native_guest_init {shlex.quote(unix(tree))}")
    result = subprocess.run(["sh", "-c", cmd], text=True, capture_output=True, check=True)
    assert ("systemd" if distro == "debian" else "/bin/busybox") in result.stdout
    # Recovery installation must preserve native binaries and their original init link.
    # Private copy uses /bin/busybox unavailable on Git Bash, so inspect production function too.
    assert 'cat > "$target_root/sbin/init"' not in launcher_source
    assert hashlib.sha256(native_path.read_bytes()).hexdigest() == original
    checks.append(f"{distro}_native_init_selection_preserves_binary")

# OpenRC migration retains a user getty/custom service and is byte-idempotent on restart.
alpine = function_fixture / "alpine"
user_inittab = "::sysinit:/sbin/openrc sysinit\n::sysinit:/sbin/openrc boot\n::wait:/sbin/openrc default\nttyAMA0::respawn:/sbin/agetty ttyAMA0 9600\n::once:/usr/local/bin/user-startup\n"
legacy_proxy_entries = "::respawn:/usr/sbin/orchestella-proxy-relay\n::respawn:/usr/sbin/droidlayer-proxy-relay\n"
write(alpine / "etc/inittab", user_inittab + legacy_proxy_entries)
openrc_cmd = (f". {shlex.quote(function_path)}; fail() {{ exit 1; }}; "
              f"install_alpine_native_services {shlex.quote(unix(alpine))}")
subprocess.run(["sh", "-c", openrc_cmd], check=True)
managed = (alpine / "etc/inittab").read_bytes()
subprocess.run(["sh", "-c", openrc_cmd], check=True)
assert (alpine / "etc/inittab").read_bytes() == managed
assert user_inittab in managed.decode()
assert managed.count(b"/sbin/openrc default") == 1
assert managed.count(b"ttyAMA0::respawn:") == 1
assert b"::respawn:/usr/sbin/orchestella-proxy-relay" not in managed
assert b"::respawn:/usr/sbin/droidlayer-proxy-relay" not in managed
checks.append("legacy_proxy_respawn_removed_without_overwriting_custom_inittab")
checks.append("alpine_user_inittab_preserved_and_idempotent")
# Restart applies changed host credentials but does not reset guest-owned password changes.
credential_input = fixture / "credential-input"
write(credential_input / "guest.password", secret)
stage_credentials_cmd = (f". {shlex.quote(function_path)}; fail() {{ exit 1; }}; log() {{ printf '%s\\n' \"$*\"; }}; "
                         f"stage_pending_guest_credentials {shlex.quote(unix(root))} {shlex.quote(unix(credential_input))}")
subprocess.run(["sh", "-c", stage_credentials_cmd], check=True)
assert not (root / "etc/orchestella/provision-input/guest.password").exists()
checks.append("unchanged_host_credentials_not_reapplied_on_restart")
write(credential_input / "guest.password", "ChangedSyntheticPassword2026")
subprocess.run(["sh", "-c", stage_credentials_cmd], check=True)
assert (root / "etc/orchestella/provision-input/guest.password").exists()
expect("changed_host_credentials_apply_before_ready", run(), "ready", "verified")
write(credential_input / "guest.password", "short")
subprocess.run(["sh", "-c", stage_credentials_cmd], check=True)
expect("legacy_weak_credentials_require_user_action_not_ready", run(), "action-required", "credentials")
assert "PasswordAuthentication no" in (root / "etc/ssh/sshd_config.orchestella").read_text()
write(credential_input / "guest.password", "ChangedSyntheticPassword2026")
subprocess.run(["sh", "-c", stage_credentials_cmd], check=True)
expect("legacy_credential_action_recovered_without_reset", run(), "ready", "verified")
# Damaged BusyBox can only be replaced when it is the recognized old project supervisor.
write(root / "etc/os-release", "ID=alpine\nVERSION_ID=3.24.1\n")
write(root / "bin/busybox", "#!/bin/sh\n# Orchestella minimal Linux init supervisor\n")
write(root / "usr/lib/orchestella/busybox", chr(127) + "ELFverified static fixture\n")
write(root / "sbin/openrc", "#!/bin/sh\nexit 0\n")
for service in ["dbus", "sshd", "droidlayer-guest-agent", "orchestella-firstboot"]:
    write(root / f"etc/init.d/{service}", "#!/bin/sh\nexit 0\n")
write(stubs / "apk", """#!/bin/sh
printf '%s\\n' "$*" >> "$ORCHESTELLA_PROVISION_ROOT/apk-calls"
case "$1" in
    info) [ -f "$ORCHESTELLA_PROVISION_ROOT/inventory" ] || exit 1 ;;
    fix|add) printf 'installed\\n' > "$ORCHESTELLA_PROVISION_ROOT/inventory" ;;
esac
exit 0
""")
write(stubs / "rc-service", "#!/bin/sh\nexit 0\n")
if os.name == "nt":
    # Git Bash cannot create dangling absolute Unix symlinks. Model the link syscall
    # for the transaction probe; real links still require the Linux/VM acceptance gate.
    write(stubs / "ln", "#!/bin/sh\nfor target; do :; done\nprintf 'synthetic-link\\n' > \"$target\"\n")
    skips.append("OPENRC_ABSOLUTE_SYMLINK_EXECUTION_MODELED platform=win32")
expect("known_damaged_busybox_restored_before_apk_scripts", run("--bootstrap"), "awaiting-init", "native-handoff")
assert (root / "bin/busybox").read_bytes().startswith(bytes([127]) + b"ELF")
apk_calls = (root / "apk-calls").read_text()
assert apk_calls.index("fix --no-cache --reinstall busybox") < apk_calls.index("add --no-cache")
write(root / "bin/busybox", "unknown damaged binary\n")
expect("unknown_busybox_damage_preserved", run("--bootstrap"), "failed", "init-repair")
assert (root / "bin/busybox").read_text() == "unknown damaged binary\n"
checks.append("busybox_restoration_requires_recognized_corruption")
# Disabled/missing shares must not create failed systemd mounts; custom fstab rows remain.
share_root = fixture / "share-root"
write(share_root / "etc/fstab", "# user-owned fstab\ncustom /srv/user ext4 defaults 0 0\ndownloads\t/mnt/downloads\t9p\ttrans=virtio,version=9p2000.L,ro,nofail\t0\t0\nshared\t/mnt/shared\t9p\ttrans=virtio,version=9p2000.L,ro,nofail\t0\t0\n")
virtio_fixture = fixture / "virtio"
write(virtio_fixture / ".orchestella-virtio-fixture", "synthetic tags\n")
share_cmd = (f". {shlex.quote(function_path)}; fail() {{ exit 1; }}; "
             f"export ORCHESTELLA_VIRTIO_FIXTURE={shlex.quote(unix(virtio_fixture))}; "
             f"configure_fstab_mounts {shlex.quote(unix(share_root))}")
subprocess.run(["sh", "-c", share_cmd], check=True)
no_shares = (share_root / "etc/fstab").read_text()
assert "downloads\t" not in no_shares and "shared\t" not in no_shares
assert "custom /srv/user ext4 defaults 0 0" in no_shares
checks.append("absent_share_tags_never_create_mount_units")
write(virtio_fixture / "virtio9/mount_tag", "downloads\n")
subprocess.run(["sh", "-c", share_cmd], check=True)
with_share = (share_root / "etc/fstab").read_bytes()
assert b"downloads\t/mnt/downloads\t9p" in with_share and b"shared\t/mnt/shared" not in with_share
subprocess.run(["sh", "-c", share_cmd], check=True)
assert (share_root / "etc/fstab").read_bytes() == with_share
checks.append("physical_share_tag_enables_readonly_managed_mount_idempotently")

# Fail closed on digest/size/name errors before formatting.
inputs = fixture / "input"
write(inputs / "rootfs.tar.gz", "synthetic archive")
payload = (inputs / "rootfs.tar.gz").read_bytes()
write(inputs / "rootfs.file", "rootfs.tar.gz\n")
write(inputs / "rootfs.sha256", hashlib.sha256(payload).hexdigest() + "\n")
write(inputs / "rootfs.size", str(len(payload)) + "\n")
verify_cmd = (f". {shlex.quote(function_path)}; fail() {{ printf '%s\\n' \"$1\"; exit 1; }}; "
              f"verify_rootfs_input {shlex.quote(unix(inputs))}")
assert subprocess.run(["sh", "-c", verify_cmd], capture_output=True).returncode == 0
for name, invalid, expected in [
    ("rootfs.sha256", "", "rootfs-checksum-missing"),
    ("rootfs.sha256", "0" * 64 + "\n", "rootfs-checksum"),
    ("rootfs.size", "1\n", "rootfs-size-mismatch"),
    ("rootfs.file", "../rootfs.tar.gz\n", "rootfs-filename-invalid"),
]:
    saved = (inputs / name).read_text()
    write(inputs / name, invalid)
    result = subprocess.run(["sh", "-c", verify_cmd], text=True, capture_output=True)
    assert result.returncode != 0 and expected in result.stdout, (name, result)
    write(inputs / name, saved)
    checks.append(expected)
# Execute checksum progress and timeout classification without waiting 30 minutes.
# The real successful hash still reads the complete synthetic archive; only the timer is modeled.
checksum_prelude = ("log() { printf '%s\\n' \"$*\"; }; "
                    "sleep() { if [ \"$1\" = 30 ]; then command sleep 0.01; else command sleep \"$@\"; fi; }; ")
checksum_success = (checksum_prelude
                    + 'timeout() { [ "$1" = 1800 ] || return 99; shift; command sleep 0.08; "$@"; }; '
                    + verify_cmd)
result = subprocess.run(["sh", "-c", checksum_success], text=True, capture_output=True, timeout=10)
assert result.returncode == 0 and "phase=input-verification status=running heartbeat=1" in result.stdout
checks.append("full_rootfs_hash_reports_progress_without_skipping_bytes")
checksum_timeout = (checksum_prelude
                    + 'timeout() { [ "$1" = 1800 ] || return 99; return 124; }; '
                    + verify_cmd)
result = subprocess.run(["sh", "-c", checksum_timeout], text=True, capture_output=True, timeout=10)
assert result.returncode != 0 and "rootfs-checksum-timeout" in result.stdout
checks.append("rootfs_checksum_deadline_fails_before_any_format")
entry = (assets / "initramfs/runtime-entry.sh").read_text()
assert entry.index("verify_rootfs_input") < entry.index("/sbin/mkfs.ext4")
assert entry.index("existing-root-volume-unrecognized") < entry.index("/sbin/mkfs.ext4")
assert "ORCHESTELLA_EMPTY_ROOT_VOLUME_V2" in entry
checks.append("existing_root_volume_never_reformatted")
embedded_entry = launcher_source.split("# ORCHESTELLA_RUNTIME_ENTRY_BEGIN\n", 1)[1].split("# ORCHESTELLA_RUNTIME_ENTRY_END\n", 1)[0]
assert embedded_entry == entry
assert embedded_entry.splitlines()[0] == "mount -t devtmpfs devtmpfs /dev || fail mount-devtmpfs"
assert "devtmount" not in launcher_source
checks.append("full_generated_entry_bytes_and_mount_arguments_match")
terminal_hook = (assets / "shell/20-orchestella-terminal-integration.sh").read_text()
embedded_hook = launcher_source.split("<<'ORCHESTELLA_TERMINAL_HOOK_EOF'\n", 1)[1].split("ORCHESTELLA_TERMINAL_HOOK_EOF\n", 1)[0]
assert embedded_hook == terminal_hook
assert "install_guest_terminal_integration /newroot" in entry
assert '[ -n "${BASH_VERSION:-}" ] && [ -r /etc/orchestella/shell/20-orchestella-terminal-integration.sh ]' in launcher_source
checks.append("terminal_worker_hook_embedded_exactly_and_sourced_for_bash")
canonical_prompt = (assets / "shell/orchestella-prompt.sh").read_text()
prompt_anchor = 'cat > "$target_root/etc/orchestella/shell/orchestella-prompt.sh" <<\'EOF\'\n'
embedded_prompt = launcher_source.split(prompt_anchor, 1)[1].split("EOF\n", 1)[0]
assert embedded_prompt == canonical_prompt
assert "_or_user" in embedded_prompt and "_or_host" in embedded_prompt
assert "${_or_ps1_user}@${_or_ps1_host}" in embedded_prompt
checks.append("terminal_worker_user_host_prompt_embedded_exactly")
# Generated dispatcher/recovery path is syntactically checked and contains no success-before-handoff.
assert "select_native_guest_init" in launcher_source
assert "reason=native-init-missing-or-failed baseline=not-ready" in launcher_source
assert "exec /bin/busybox init" in launcher_source and 'exec "$native"' in launcher_source
assert "touch /opt/orchestella/.firstboot-done" not in launcher_source
checks.append("init_failure_uses_explicit_recovery_not_ready")
subprocess.run([sys.executable, str(assets / "scripts/sync-guest-init.py"), "--check"], check=True)
for path in [init_path, script, assets / "initramfs/runtime-functions.sh", assets / "initramfs/runtime-entry.sh"]:
    subprocess.run(["sh", "-n", unix(path)], check=True)
checks.append("embedded_modules_syntax_and_template_sync")
checks.extend(pacman_lock_checks())
checks.extend(graphics_environment_checks())
# Keep only compact, synthetic verification evidence; remove the fixture tree after completion.
evidence = work / "guest-runtime-provision-results.txt"
evidence.write_text("\n".join(checks + skips) + f"\nPASS count={len(checks)} skipped_native_symlink_execution={len(skips)}\n", encoding="utf-8")
shutil.copyfile(evidence, work / "guest-runtime-provision-results.preserved.txt")
shutil.rmtree(fixture)
print(f"GUEST_RUNTIME_PROVISION_TEST_OK checks={len(checks)} evidence={evidence}")
