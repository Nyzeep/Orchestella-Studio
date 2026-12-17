#!/usr/bin/env python3
"""Exercise the guest-init CLI in isolated copies, never in the source checkout."""
from pathlib import Path
import os
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest

assets = Path(__file__).resolve().parent.parent
work_value = os.environ.get("GUEST_RUNTIME_TEST_ROOT")
if not work_value or not Path(work_value).is_dir():
    raise SystemExit("GUEST_RUNTIME_TEST_ROOT must be an existing approved external evidence directory")
work = Path(work_value).resolve()
if work.is_relative_to(assets.parent):
    raise SystemExit("GUEST_RUNTIME_TEST_ROOT must be outside the source checkout")

# Only the renderer's explicit inputs are copied; no APK, volume, credentials or Git history.
inputs = [
    "scripts/sync-guest-init.py", "initramfs/init", "initramfs/runtime-functions.sh",
    "initramfs/runtime-entry.sh", "shell/20-orchestella-terminal-integration.sh",
    "shell/orchestella-prompt.sh", "shell/aliases.sh", "shell/10-orchestella-graphics.sh",
    "shell/10-droidlayer-graphics.sh",
    "scripts/orchestella-guest-provision.sh",
    "features/profilectl", "features/profilectl.py", "features/inputs.json",
    "features/bootstrap-python.sh", "features/feature-session.py", "features/rootless-probe.py",
    "display/display-relay.py", "audio/audio-relay.py",
    "agent/orchestella-clipboard-agent",
    "scripts/desktop/labwc/rc.xml", "scripts/desktop/labwc/menu.xml",
    "scripts/desktop/pulseaudio/default.pa", "scripts/orchestella-desktop-launch.sh",
]


class GuestInitCliTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="guest-init-sync-", dir=work))
        self.assets = self.root / "guest-assets"
        for relative in inputs:
            target = self.assets / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(assets / relative, target)
        self.canonical = self.assets / "initramfs/init"
        self.resource = self.root / "app/src/main/resources/guest_init"

    def snapshot_inputs(self):
        return {relative: (self.assets / relative).read_bytes() for relative in inputs}

    def snapshot_tree(self):
        return {str(path.relative_to(self.root)): path.read_bytes() if path.is_file() else None
                for path in self.root.rglob("*")}

    def cli(self, *arguments):
        return subprocess.run(
            [sys.executable, "-B", str(self.assets / "scripts/sync-guest-init.py"), *arguments],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=15,
            env=dict(os.environ, PYTHONDONTWRITEBYTECODE="1"),
        )

    def test_prepare_clean_checkout_without_resource_parent(self):
        before = self.snapshot_inputs()
        self.assertFalse(self.resource.parent.exists())
        result = self.cli("--prepare-resource")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.resource.read_bytes(), before["initramfs/init"])
        self.assertEqual(self.snapshot_inputs(), before)
        checked = self.cli("--check")
        self.assertEqual(checked.returncode, 0, checked.stderr)

    def test_regeneration_preserves_volatile_terminal_helper_after_tmpfs_mount(self):
        result = self.cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        generated = self.resource.read_bytes()
        mount = generated.index(b"tmpfs /newroot/run || fail mount-guest-run")
        stage = generated.index(b"cp /opt/orchestella/terminal-pty /newroot/run/orchestella-pty")
        mode = generated.index(b"chmod 0700 /newroot/run/orchestella-pty")
        self.assertLess(mount, stage)
        self.assertLess(stage, mode)
        self.assertEqual(self.canonical.read_bytes(), generated)

    def test_launcher_bytecode_warmup_hardens_pycache_and_runs_before_bridge_fd(self):
        result = self.cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        generated = self.resource.read_bytes()
        warm = generated.index(b"python3 -E -S -c 'import sys; sys.path[0] = \"/usr/local/lib/orchestella\"; import profilectl'")
        umask_pos = generated.index(b"umask 022", max(0, warm - 3500), warm)
        cache_stat = generated.index(b"/usr/local/lib/orchestella/__pycache__", umask_pos, warm)
        bridge_open = generated.index(b"exec 3<> /dev/droidlayer-bridge")
        self.assertLess(umask_pos, cache_stat)
        self.assertLess(cache_stat, warm)
        self.assertLess(warm, bridge_open)
        self.assertIn(b"exec python3 -E -S -c 'import sys; sys.path[0] = \"/usr/local/lib/orchestella\"; import profilectl; sys.exit(profilectl.main())'", generated)

    def test_check_rejects_resource_crlf_without_writes(self):
        self.resource.parent.mkdir(parents=True)
        payload = self.canonical.read_bytes().replace(b"\n", b"\r\n")
        self.resource.write_bytes(payload)
        before = self.snapshot_inputs()
        result = self.cli("--check")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(self.resource.read_bytes(), payload)
        self.assertEqual(self.snapshot_inputs(), before)

    def test_invalid_modes_refuse_before_any_write(self):
        self.resource.parent.mkdir(parents=True)
        for arguments in [("--prepare-resource", "--check"), ("--prepare-resorce",)]:
            with self.subTest(arguments=arguments):
                self.resource.write_bytes(b"previous generated template must survive\n")
                before = self.snapshot_inputs()
                result = self.cli(*arguments)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertEqual(self.resource.read_bytes(), b"previous generated template must survive\n")
                self.assertEqual(self.snapshot_inputs(), before)

    def test_canonical_drift_refuses_prepare_and_check_without_any_write(self):
        original = self.canonical.read_bytes()
        marker = b"# ORCHESTELLA_RUNTIME_MODULES_BEGIN\n"
        drifted = original.replace(marker, marker + b"# synthetic embedded drift\n", 1)
        self.assertNotEqual(drifted, original)
        for payload in [drifted, original.replace(b"\n", b"\r\n")]:
            with self.subTest(crlf=payload != drifted):
                self.canonical.write_bytes(payload)
                before = self.snapshot_tree()
                for mode in ["--prepare-resource", "--check"]:
                    result = self.cli(mode)
                    self.assertNotEqual(result.returncode, 0, result.stdout)
                    self.assertEqual(self.snapshot_tree(), before)
                self.assertFalse(self.resource.parent.exists())

    def test_changed_or_missing_module_preserves_previous_template(self):
        self.resource.parent.mkdir(parents=True)
        self.resource.write_bytes(self.canonical.read_bytes())
        module = self.assets / "initramfs/runtime-entry.sh"
        original = module.read_bytes()
        module.write_bytes(original + b"\n# synthetic module update\n")
        before = self.snapshot_tree()
        result = self.cli("--prepare-resource")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(self.snapshot_tree(), before)
        module.unlink()  # Only this test's newly created input, never a source asset.
        before = self.snapshot_tree()
        result = self.cli("--prepare-resource")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(self.snapshot_tree(), before)

    def test_check_reports_missing_or_stale_resource_without_repair(self):
        before = self.snapshot_tree()
        result = self.cli("--check")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("APK template is missing", result.stderr)
        self.assertEqual(self.snapshot_tree(), before)
        self.resource.parent.mkdir(parents=True)
        self.resource.write_bytes(b"stale generated content\n")
        before = self.snapshot_tree()
        result = self.cli("--check")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.snapshot_tree(), before)

    def test_prepare_replaces_stale_template_and_is_byte_idempotent(self):
        self.resource.parent.mkdir(parents=True)
        self.resource.write_bytes(b"stale template\r\n")
        before = self.snapshot_inputs()
        first = self.cli("--prepare-resource")
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertEqual(self.resource.read_bytes(), before["initramfs/init"])
        tree = self.snapshot_tree()
        second = self.cli("--prepare-resource")
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertEqual(self.snapshot_tree(), tree)
        self.assertEqual(self.snapshot_inputs(), before)
        self.assertEqual(self.cli("--check").returncode, 0)

    def test_failed_publish_preserves_existing_output_and_removes_temporary(self):
        # A nonempty directory cannot be atomically replaced by a file on Linux or Windows.
        self.resource.mkdir(parents=True)
        (self.resource / "existing-output").write_bytes(b"must survive failed publish\n")
        before = self.snapshot_tree()
        result = self.cli("--prepare-resource")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.snapshot_tree(), before)

    def test_explicit_source_update_still_synchronizes_module_changes(self):
        self.resource.parent.mkdir(parents=True)
        original = self.canonical.read_bytes()
        module = self.assets / "initramfs/runtime-entry.sh"
        module.write_bytes(module.read_bytes() + b"\n# explicit source maintenance\n")
        result = self.cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotEqual(self.canonical.read_bytes(), original)
        self.assertEqual(self.resource.read_bytes(), self.canonical.read_bytes())
        checked = self.cli("--check")
        self.assertEqual(checked.returncode, 0, checked.stderr)

    def test_regression_requires_an_existing_external_work_root(self):
        absent = self.root / "must-not-be-created"
        for value in [None, str(absent), str(assets)]:
            with self.subTest(work_root=value):
                environment = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
                environment.pop("GUEST_RUNTIME_TEST_ROOT", None)
                if value is not None:
                    environment["GUEST_RUNTIME_TEST_ROOT"] = value
                result = subprocess.run(
                    [sys.executable, "-B", str(Path(__file__).resolve())],
                    capture_output=True, text=True, timeout=15, env=environment)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("GUEST_RUNTIME_TEST_ROOT", result.stderr)
                self.assertFalse(absent.exists())

    def test_graphics_script_is_embedded_in_init_and_checked_against_app_shell_asset(self):
        self.resource.parent.mkdir(parents=True)
        canonical_gfx = self.assets / "shell/10-orchestella-graphics.sh"
        droidlayer_gfx = self.assets / "shell/10-droidlayer-graphics.sh"
        app_gfx = self.root / "app/src/main/assets/shell/10-orchestella-graphics.sh"
        app_droidlayer_gfx = self.root / "app/src/main/assets/shell/10-droidlayer-graphics.sh"
        app_gfx.parent.mkdir(parents=True, exist_ok=True)
        # First update canonical init + resource + app shell assets via maintenance mode
        updated = self.cli()
        self.assertEqual(updated.returncode, 0, updated.stderr)
        anchor = '    cat > "$target_root/etc/profile.d/10-orchestella-graphics.sh" <<\'EOF\'\n'
        init_text = self.canonical.read_text(encoding="utf-8")
        self.assertIn(anchor, init_text)
        embedded = init_text.split(anchor, 1)[1].split("\nEOF\n", 1)[0] + "\n"
        self.assertEqual(embedded, canonical_gfx.read_text(encoding="utf-8"))
        self.assertNotIn("MESA_GL_VERSION_OVERRIDE=3.2", init_text)
        self.assertEqual(droidlayer_gfx.read_bytes(), canonical_gfx.read_bytes())
        self.assertEqual(app_gfx.read_bytes(), canonical_gfx.read_bytes())
        self.assertEqual(app_droidlayer_gfx.read_bytes(), canonical_gfx.read_bytes())
        self.assertEqual(self.cli("--check").returncode, 0)
        # Drift in app/src/main/assets/shell/10-orchestella-graphics.sh must fail --prepare-resource and --check without writes
        for drifted_target in (app_gfx, app_droidlayer_gfx, droidlayer_gfx):
            original_bytes = drifted_target.read_bytes()
            drifted_target.write_bytes(b"#!/bin/sh\n# drifted asset\n")
            before = self.snapshot_tree()
            for mode in ("--prepare-resource", "--check"):
                drifted = self.cli(mode)
                self.assertNotEqual(drifted.returncode, 0, (drifted_target.name, mode, drifted.stdout))
                self.assertEqual(self.snapshot_tree(), before)
            drifted_target.write_bytes(original_bytes)

    def test_uml_migration_unmasks_console_and_skips_blocking_firstboot(self):
        init_text = self.canonical.read_text(encoding="utf-8")
        # install_serial_autologin_getty must remove any pre-existing symlink before writing the unit.
        getty_fn = init_text.split("install_serial_autologin_getty() {", 1)[1].split("\n}\n", 1)[0]
        rm_pos = getty_fn.index('rm -f "$console_units/orchestella-console.service"')
        cat_pos = getty_fn.index('cat > "$console_units/orchestella-console.service"')
        self.assertLess(rm_pos, cat_pos)
        # adopt_uml_full_root_for_qemu must NOT mask orchestella-console.service to /dev/null.
        adopt_fn = init_text.split("adopt_uml_full_root_for_qemu() {", 1)[1].split("\n}\n", 1)[0]
        mask_loop = adopt_fn.split("for uml_unit in", 1)[1].split("done", 1)[0]
        self.assertNotIn("orchestella-console.service", mask_loop)
        self.assertIn("orchestella-uml-network.service", mask_loop)
        self.assertIn('rm -f "$target_root/etc/systemd/system/multi-user.target.wants/orchestella-console.service"', adopt_fn)
        self.assertIn('sed \'s/^runtime=uml$/runtime=qemu/\'', adopt_fn)
        # Migrated UML full-profile roots must skip blocking orchestella-firstboot.service.
        firstboot_fn = init_text.split("install_guest_firstboot_service() {", 1)[1].split("\n}\n", 1)[0]
        self.assertIn("migrated_from=uml-full-smp-arm64", firstboot_fn)
        self.assertIn('rm -f "$target_root/etc/systemd/system/multi-user.target.wants/orchestella-firstboot.service"', firstboot_fn)

    def test_existing_qemu_root_uses_the_current_bridge_credential_on_restart(self):
        # Run the restart branch that actually ships, with only private fixture paths
        # and a synthetic input mount. Never inspect an exported volume or key.
        shell = shutil.which("sh")
        if shell is None:
            self.skipTest("requires a local POSIX shell")

        def unix(path):
            if os.name != "nt":
                return str(path)
            cygpath = Path(shell).with_name("cygpath.exe")
            if not cygpath.is_file():
                self.skipTest("requires Git for Windows sh and cygpath")
            return subprocess.check_output([str(cygpath), "-u", str(path)], text=True).strip()

        init = self.canonical.read_text(encoding="utf-8")
        start = init.index("    elif grep -Fqx 'provisioning_version=1'")
        end = init.index("    elif grep -Fqx 'assembly_version=2'", start)
        branch = (init[start:end].lstrip().replace("elif ", "if ", 1)
                  .replace("/newroot", '"$root"')
                  .replace("/opt/droidlayer/embedded-input", '"$embedded"')
                  .replace("/run/droidlayer-input", '"$legacy"'))
        module = shlex.quote(unix(self.assets / "initramfs/runtime-functions.sh"))
        old_value = b"a" * 64 + b"\n"
        current_value = b"b" * 64 + b"\n"
        scenarios = (
            ("embedded", current_value, current_value, 0),
            ("legacy", current_value, current_value, 0),
            ("absent", None, old_value, 0),
            ("missing-token", None, old_value, 73),
            ("invalid", b"not a bridge credential\n", old_value, 73),
            ("write-error", current_value, old_value, 73),
            ("symlink", current_value, old_value, 73),
        )
        for channel, supplied, expected, exit_code in scenarios:
            with self.subTest(channel=channel):
                home = self.root / channel
                root = home / "root"
                token = root / "etc/droidlayer/bridge.token"
                token.parent.mkdir(parents=True)
                token.write_bytes(old_value)
                sentinel = root / "etc/guest-account-state"
                sentinel.write_bytes(b"guest-owned state\n")
                unrelated = home / "outside-guest"
                if channel == "symlink":
                    unrelated.write_bytes(old_value)
                    token.unlink()
                    try:
                        token.symlink_to(unrelated)
                    except OSError:
                        self.skipTest("host cannot create fixture symlinks")
                marker = root / "var/lib/droidlayer/provisioned-v1"
                marker.parent.mkdir(parents=True)
                marker.write_bytes(b"provisioning_version=1\n")
                embedded, legacy = home / "embedded", home / "legacy"
                if channel not in ("legacy", "absent"):
                    embedded.mkdir()
                    (embedded / ".active").touch()
                    if supplied is not None:
                        (embedded / "bridge.token").write_bytes(supplied)
                elif channel == "legacy":
                    legacy.mkdir()
                    (legacy / "bridge.token").write_bytes(supplied)

                commands = f"""set -eu
. {module}
root=$1; embedded=$2; legacy=$3; channel=$4
kernel_argument() {{ [ "$1" = "droidlayer.input_tag" ] && printf '%s\\n' input; }}
mount() {{ [ "$2" = 9p ] && [ "$6" = "$legacy" ] && [ "$channel" = legacy ]; }}
log() {{ :; }}
fail() {{ printf '%s\\n' "$1" >&2; exit 73; }}
boot_guest_root() {{ printf '%s\\n' fixture-boot; exit 0; }}
stage_guest_package_repositories() {{ :; }}
chown() {{ [ "$1" = "0:0" ]; }}
mv() {{ [ "$channel" != write-error ] && command mv "$@"; }}
{branch}
fi
exit 99
"""
                result = subprocess.run(
                    [shell, "-c", commands, "fixture", unix(root), unix(embedded), unix(legacy), channel],
                    cwd=home, capture_output=True, timeout=10,
                    env=dict(os.environ, BASH_ENV="", ENV="", MSYS2_ARG_CONV_EXCL="*"),
                )
                self.assertEqual(result.returncode, exit_code, channel)
                self.assertEqual(result.stdout == b"fixture-boot\n", exit_code == 0, channel)
                self.assertTrue(token.read_bytes() == expected, "guest bridge credential differs from expected input")
                self.assertEqual(sentinel.read_bytes(), b"guest-owned state\n")
                self.assertEqual(list(token.parent.glob(".bridge.token.*")), [])
                self.assertFalse(any(value.strip() in result.stdout + result.stderr
                                     for value in (old_value, current_value)), "credential leaked in boot output")
                if channel == "symlink":
                    self.assertTrue(token.is_symlink() and unrelated.read_bytes() == old_value)
                if supplied == current_value and exit_code == 0 and os.name != "nt":
                    self.assertEqual(token.stat().st_mode & 0o777, 0o600)


if __name__ == "__main__":
    unittest.main(verbosity=2)
