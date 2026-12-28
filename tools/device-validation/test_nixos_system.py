# SPDX-License-Identifier: GPL-3.0-or-later
import gzip
import hashlib
import json
from pathlib import Path
import shutil
import sqlite3
import tempfile
import textwrap
import unittest
from unittest.mock import patch

import run_uml_trial as runner
import run_uml_offline as offline
from nixos import verify_generation as nixos_verify


class NixOSSystemTest(unittest.TestCase):
    spec = runner.preparation.profiles()["nixos"]
    nonce = "f" * 32
    base = "zvfha8f575qhvhrbiq7gdaqxc55cpv5x"
    second = nixos_verify.load_root_lock()["expected_gen2_hash"]

    def receipt(self, number):
        running = self.second if number == 2 else self.base
        selected = self.second if number == 1 else self.base
        drv = nixos_verify.load_root_lock()["expected_derivation"]
        build = f"building '{drv}'...\n" if number == 1 else ""
        return ("OE_NIXOS_BOOT id=nixos version=26.11 arch=aarch64 pid1=systemd online=0\n"
                "OE_TRIAL_GUEST id=nixos version=26.11 init=systemd arch=aarch64 uid=1101 euid=1101 "
                "online=0 affinity=0 page_bytes=16384 total_kib=1450000 available_kib=590120\n"
                f"{build}OE_NIXOS_SYSTEM nonce={self.nonce} backend=uml pass={number} "
                f"boot={number:032x} running={running} selected={selected} "
                f"uid=1101 daemon=active service={int(number == 2)} persisted=1\n"
                "[   76.470000] reboot: Power down\n")

    def test_requires_guest_shutdown_after_receipt_before_host_exit(self):
        full = self.receipt(1)
        receipt, power = full.rstrip("\n").rsplit("\n", 1)
        receipt += "\n"
        power += "\n"
        outer = "OE_UML_EXIT status=0\n[   79.000000] reboot: Power down\n"
        self.assertTrue(runner.check_output(full + outer, self.spec, self.nonce, 1, False))
        for incomplete in (receipt, power + receipt, receipt + outer, receipt + "Power down\n"):
            self.assertFalse(runner.check_output(incomplete, self.spec, self.nonce, 1, False))

    def test_system_events_are_unique_and_ordered_before_guest_shutdown(self):
        for number in (1, 2, 3):
            full = self.receipt(number)
            boot, guest = full.splitlines()[:2]
            for tampered in (
                boot.replace("pid1=systemd", "pid1=other") + "\n" + full,
                full.replace(boot, "") + boot + "\n",
                full.replace(guest, "") + guest + "\n",
                full.replace(boot + "\n" + guest, guest + "\n" + boot),
                full + "OE_UML_EXIT status=0\n" + boot + "\n",
                full + "OE_NIXOS_SYSTEM invalid\n",
                "OE_NIXOS_BOOT pid1=other\n" + full,
                "OE_VOID_BOOT pass=1\n" + full,
            ):
                with self.subTest(number=number, sample=tampered[:70]):
                    self.assertFalse(runner.check_output(tampered, self.spec, self.nonce, number, False))
                    self.assertIsNone(runner.system_receipt(tampered, self.nonce, number))
        first = self.receipt(1)
        build = next(line for line in first.splitlines() if line.startswith("building "))
        for altered in (first.replace(build, "") + build, first.replace(build, "# " + build),
                        first.replace(build, build.replace("26.11", "24.11"))):
            self.assertFalse(runner.check_output(altered, self.spec, self.nonce, 1, False))

    def test_ordinary_two_boot_or_profile_only_receipt_is_insufficient(self):
        generic = ("OE_TRIAL_RESULT id=nixos init=systemd mode=native pass=1 "
                   "tools=1 disk=1 nonce=" + self.nonce)
        self.assertFalse(runner.check_output(generic, self.spec, self.nonce, 1, False))
        probe = self.receipt(1)
        for bad in ("uid=1101", "euid=1101", "backend=uml", "daemon=active", "persisted=1",
                    "page_bytes=16384", "id=nixos", "arch=aarch64", "init=systemd",
                    "service=0", self.nonce, "pass=1", "online=0", "affinity=0"):
            self.assertFalse(runner.check_output(probe.replace(bad, "x"), self.spec,
                                                 self.nonce, 1, False))
        for actual in ("online=0-3 affinity=2", "online=0 affinity=1", "online=0, affinity=-"):
            bad = probe.replace("online=0 affinity=0", actual)
            self.assertFalse(runner.check_output(bad, self.spec, self.nonce, 1, False))
        for bad in (probe + "\n" + probe, probe + "\nKernel panic", probe.replace(self.second, self.base),
                    probe.replace(self.base, "b"*32), probe.replace(self.second, "a"*32),
                    probe.replace("pid1=systemd", "pid1=other")):
            self.assertFalse(runner.check_output(bad, self.spec, self.nonce, 1, False))

    def test_three_distinct_boot_ids_duration_and_generation_chain(self):
        phone = runner.Phone("no-device-transport", "w0211")
        rows = []
        with patch.object(phone, "_require_staged"), patch.object(phone, "idle"), patch.object(phone, "private") as call:
            for n in (1, 2, 3):
                call.return_value = self.receipt(n)
                rows.append(phone.boot("/qa/", self.spec, self.nonce, n, False))
                self.assertIn("uminit=/oe-nixos-init", call.call_args.args[0])
        self.assertTrue(runner.complete(self.spec, rows, False))
        self.assertFalse(runner.complete(self.spec, rows[:2], False))
        for field, bad in (("boot", rows[0]["system"]["boot"]), ("running", "c" * 32),
                           ("selected", "c" * 32), ("service", 0)):
            with patch.dict(rows[1]["system"], {field: bad}):
                self.assertFalse(runner.complete(self.spec, rows, False))
        self.assertTrue(runner.complete(self.spec, [{"passed": True}] * 2, True))

    def test_early_init_leaves_nixos_etc_under_vendor_control(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            runner.preparation.prepare_service(root, self.spec)
            self.assertFalse((root / "etc/systemd/system").exists())
            self.assertTrue((root / "oe-nixos-init").is_file())
            self.assertTrue((root / "oe-nixos/system.nix").is_file())
            with self.assertRaises(FileExistsError):
                runner.preparation.prepare_service(root, self.spec)

    def test_rejects_old_profile_or_wrong_signer_and_missing_signatures(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            disk = root / "root.ext4.gz"
            disk.write_bytes(b"fixture")
            record = dict(profile="nixos", input=self.spec["sha256"], size=42,
                          image="a" * 64, gzip=runner.digest(disk),
                          probe=runner.digest(runner.SOURCE / "uml_trial_init.c"))
            for extra in ({}, {"signer": self.spec["trust"], "nixos": {}},
                          {"signer": "wrong", "nixos": runner.preparation.nixos_inputs()}):
                (root / "trial.json").write_text(json.dumps(dict(record, **extra)))
                with self.assertRaisesRegex(ValueError, "Rebuild"):
                    runner.validate(root)
            with self.assertRaisesRegex(ValueError, "requires"):
                runner.preparation.verify_nixos(disk, self.spec, None, None, None)

    def test_disk_restore_is_bounded_and_never_overwrites_a_file(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            packed, target = root / "disk.gz", root / "copy"
            data = b"fixture" + bytes(1024 * 1024 * 2)
            packed.write_bytes(gzip.compress(data))
            digest = hashlib.sha256(data).hexdigest()
            offline.restore_disk(packed, target, len(data), digest)
            self.assertEqual(target.read_bytes(), data)
            with self.assertRaises(FileExistsError):
                offline.restore_disk(packed, target, len(data), digest)
            for label, size, expected in (("short", len(data) + 1, digest),
                                          ("long", len(data) - 1, digest),
                                          ("wrong", len(data), "0" * 64)):
                with self.assertRaises(ValueError):
                    offline.restore_disk(packed, root / label, size, expected)

    def test_root_lock_matches_registry_and_keeps_wizard_ineligible(self):
        lock = nixos_verify.verify_root_lock()
        self.assertFalse(lock["wizard_eligible"])
        self.assertFalse(lock["public_release_eligible"])
        self.assertEqual(lock["sha256"], self.spec["sha256"])
        self.assertEqual(lock["size_bytes"], self.spec["size"])
        self.assertEqual(lock["signer_fingerprint"], self.spec["trust"])
        with tempfile.TemporaryDirectory() as d:
            tampered = Path(d) / "root-lock.json"
            for field, value in (("wizard_eligible", True), ("public_release_eligible", True),
                                 ("sha256", "0" * 64), ("catalog_sha256", "bad"),
                                 ("signature_sha256", "g" * 64),
                                 ("system_profile_path", "/root/.nix-profile"),
                                 ("user_profile_paths_excluded", [])):
                bad = dict(lock, **{field: value})
                tampered.write_text(json.dumps(bad), encoding="utf8")
                with self.subTest(field=field), self.assertRaises(ValueError):
                    nixos_verify.verify_root_lock(lock_path=tampered)

    def test_verify_nixos_inputs_rejects_bad_catalog_signature_and_duplicates(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            source = root / "rootfs.squashfs"
            index = root / "images.sjson"
            sig = root / "rootfs.squashfs.asc"
            keyring = root / "lxc.gpg"
            source.write_bytes(b"squashfs-bytes")
            index_bytes = json.dumps({
                "products": {"nixos:26.11:arm64:default": {
                    "versions": {"20261224_05:10": {
                        "items": {"squashfs": {
                            "sha256": hashlib.sha256(b"squashfs-bytes").hexdigest(),
                            "size": len(b"squashfs-bytes"),
                            "path": "images/nixos/26.11/arm64/default/20261224_05:10/rootfs.squashfs",
                        }}}}}}
            }).encode("utf8")
            index.write_bytes(index_bytes)
            sig.write_bytes(b"detached-sig")
            keyring.write_bytes(b"keyring")
            lock = dict(
                nixos_verify.load_root_lock(),
                size_bytes=len(b"squashfs-bytes"),
                sha256=hashlib.sha256(b"squashfs-bytes").hexdigest(),
                catalog_sha256=hashlib.sha256(index_bytes).hexdigest(),
                signature_sha256=hashlib.sha256(b"detached-sig").hexdigest(),
            )
            spec = dict(self.spec, size=lock["size_bytes"], sha256=lock["sha256"])
            lock_path = root / "root-lock.json"
            lock_path.write_text(json.dumps(lock), encoding="utf8")

            def fake_gpg(cmd, text=True):
                if "--output" in cmd:
                    Path(cmd[cmd.index("--output") + 1]).write_bytes(index_bytes)
                return f"[GNUPG:] VALIDSIG {lock['signer_fingerprint']} 2026-12-24\n"

            with patch.object(nixos_verify.sp, "check_output", side_effect=fake_gpg):
                nixos_verify.verify_nixos_inputs(source, spec, index, sig, keyring, lock_path=lock_path)

            # Wrong catalog digest, wrong signature digest, and wrong rootfs digest fail closed.
            for key in ("catalog_sha256", "signature_sha256", "sha256"):
                bad_lock = dict(lock, **{key: "0" * 64})
                lock_path.write_text(json.dumps(bad_lock), encoding="utf8")
                with self.subTest(key=key), self.assertRaises(ValueError):
                    nixos_verify.verify_nixos_inputs(source, spec, index, sig, keyring, lock_path=lock_path)

            # Wrong signer and duplicate catalog entry fail closed even with matching file digests.
            lock_path.write_text(json.dumps(lock), encoding="utf8")
            dup_index = json.dumps({
                "products": {"p": {"versions": {"v": {"items": {
                    "a": {"sha256": lock["sha256"], "size": lock["size_bytes"],
                          "path": "images/nixos/26.11/arm64/default/20261224_05:10/rootfs.squashfs"},
                    "b": {"sha256": lock["sha256"], "size": lock["size_bytes"],
                          "path": "images/nixos/26.11/arm64/default/20261224_05:10/rootfs.squashfs"},
                }}}}}
            }).encode("utf8")
            dup_lock = dict(lock, catalog_sha256=hashlib.sha256(dup_index).hexdigest())
            index.write_bytes(dup_index)
            lock_path.write_text(json.dumps(dup_lock), encoding="utf8")

            def dup_gpg(cmd, text=True):
                if "--output" in cmd:
                    Path(cmd[cmd.index("--output") + 1]).write_bytes(dup_index)
                return f"[GNUPG:] VALIDSIG {lock['signer_fingerprint']} 2026-12-24\n"

            with patch.object(nixos_verify.sp, "check_output", side_effect=dup_gpg):
                with self.assertRaisesRegex(ValueError, "catalog"):
                    nixos_verify.verify_nixos_inputs(source, spec, index, sig, keyring, lock_path=lock_path)

    def test_system_generation_distinguished_from_user_profile_generation(self):
        parsed = runner.system_receipt(self.receipt(1), self.nonce, 1)
        self.assertEqual(parsed["generation_scope"], "system")
        self.assertEqual(parsed["system_profile_path"], "/nix/var/nix/profiles/system")
        self.assertFalse(parsed["user_profile_used"])
        self.assertIsNone(parsed["user_profile_generation"])
        self.assertEqual(parsed["running_system_hash"], self.base)
        self.assertEqual(parsed["selected_system_hash"], self.second)
        for user_marker in ("OE_NIXOS_USER_PROFILE=1\n", "profile_scope=user\n", "generation_scope=user\n"):
            with self.subTest(user_marker=user_marker):
                self.assertIsNone(runner.system_receipt(user_marker + self.receipt(1), self.nonce, 1))

    def fixture_db(self, lock):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.executescript("""
            CREATE TABLE ValidPaths (id INTEGER PRIMARY KEY, path TEXT, hash TEXT, narSize INTEGER, deriver TEXT);
            CREATE TABLE Refs (referrer INTEGER, reference INTEGER);
            CREATE TABLE DerivationOutputs (drv INTEGER, id TEXT, path TEXT);
            INSERT INTO Refs VALUES (1,1),(1,4),(2,1),(2,2),(3,1),(4,5),(5,4);
        """)
        paths = (lock["base_system_path"], nixos_verify.second_system(lock), lock["expected_derivation"],
                 lock["system_path"], lock["coreutils_path"])
        db.executemany("INSERT INTO ValidPaths VALUES (?, ?, ?, 1024, ?)",
                       [(i, p, "sha256:" + "1" * 64, paths[2] if i == 2 else None)
                        for i, p in enumerate(paths, 1)])
        db.execute("INSERT INTO DerivationOutputs VALUES (3,'out',?)", (paths[1],))
        return db

    def test_closure_walk_handles_cycles_but_rejects_missing_indirect_paths_and_edges(self):
        lock = nixos_verify.load_root_lock()
        db = self.fixture_db(lock)
        graph = nixos_verify.read_store_graph(db, lock)
        lock["closure_sha256"] = nixos_verify.graph_digest(graph)
        found = nixos_verify.verify_store_graph(graph, set(graph), lock)
        self.assertEqual((3, 4, 4, 7), tuple(found[k] for k in
                         ("base_paths", "second_paths", "derivation_paths", "references")))
        for key in ("system_path", "coreutils_path", "expected_derivation", "base_system_path"):
            with self.subTest(missing=key), self.assertRaisesRegex(ValueError, "on-disk"):
                nixos_verify.verify_store_graph(graph, set(graph) - {lock[key]}, lock)
        # Removing an edge from a cycle preserves reachability but breaks the locked graph.
        for sql in ("DELETE FROM Refs WHERE referrer=5", "DELETE FROM Refs WHERE reference=5",
                    "DELETE FROM ValidPaths WHERE id=5", "INSERT INTO Refs VALUES (90,1)",
                    "UPDATE DerivationOutputs SET drv=4", "UPDATE DerivationOutputs SET id='other'",
                    "DELETE FROM DerivationOutputs", "UPDATE ValidPaths SET deriver='other' WHERE id=2",
                    "UPDATE ValidPaths SET narSize=1 WHERE id=5"):
            with self.subTest(sql=sql), self.assertRaises(ValueError):
                altered = self.fixture_db(lock)
                altered.execute(sql)
                changed = nixos_verify.read_store_graph(altered, lock)
                nixos_verify.verify_store_graph(changed, set(changed), lock)

    def test_generation_2_full_path_and_closure_negatives(self):
        lock = nixos_verify.load_root_lock()
        drv = lock["expected_derivation"]
        gen2_path = f"/nix/store/{lock['expected_gen2_hash']}-{lock['expected_gen2_name']}"
        graph = nixos_verify.read_store_graph(self.fixture_db(lock), lock)
        lock["closure_sha256"] = nixos_verify.graph_digest(graph)
        patcher = patch.object(nixos_verify, "load_root_lock", return_value=lock)
        patcher.start()
        self.addCleanup(patcher.stop)
        source = (nixos_verify.HERE / "system.nix").read_text(encoding="utf8")
        unit = textwrap.dedent(source.split("<<EOF\n")[1].split("        EOF")[0]).replace(
            "$base", lock["base_system_path"])
        good = {
            "generation_scope": "system",
            "system_profile_path": "/nix/var/nix/profiles/system",
            "user_profile_used": False,
            "sqlite_integrity": "ok",
            "valid_paths": len(graph),
            "store_graph": graph,
            "store_entries": set(graph),
            "system_links": [lock["base_system_path"], gen2_path],
            "generation_1": {"path": lock["base_system_path"], "derivation": None},
            "generation_2": {
                "path": gen2_path,
                "derivation": drv,
                "closure_files": ["init", "activate", "etc/systemd/system", "units/oe-generation.service"],
                "service_unit": unit,
            },
            "profile_link_target": "system-1-link",
        }
        verified = nixos_verify.verify_generation_closure(good, boot1_log=f"building '{drv}'...")
        self.assertTrue(verified["closure_complete"])
        self.assertFalse(verified["user_profile_used"])
        self.assertFalse(verified["wizard_eligible"])

        cases = [
            ("user_scope", dict(good, generation_scope="user")),
            ("user_profile_used", dict(good, user_profile_used=True)),
            ("bad_profile_path", dict(good, system_profile_path="/root/.nix-profile")),
            ("sqlite_bad", dict(good, sqlite_integrity="corrupt")),
            ("valid_paths_zero", dict(good, valid_paths=0)),
            ("valid_paths_negative", dict(good, valid_paths=-1)),
            ("valid_paths_bool", dict(good, valid_paths=False)),
            ("valid_paths_none", dict(good, valid_paths=None)),
            ("valid_paths_str", dict(good, valid_paths="469")),
            ("gen2_equals_gen1", dict(good, generation_2=dict(
                good["generation_2"], path=lock["base_system_path"]))),
            ("wrong_gen1_path", dict(good, generation_1=dict(
                good["generation_1"], path="/nix/store/" + ("d" * 32) + "-nixos-system-nixos-lxc-26.11"))),
            ("wrong_gen2_hash", dict(good, generation_2=dict(
                good["generation_2"], path=f"/nix/store/{'e' * 32}-{lock['expected_gen2_name']}"))),
            ("wrong_gen2_name", dict(good, generation_2=dict(
                good["generation_2"], path=f"/nix/store/{lock['expected_gen2_hash']}-nixos-system-other-26.11"))),
            ("wrong_gen2_name_suffix", dict(good, generation_2=dict(
                good["generation_2"], path=f"/nix/store/{lock['expected_gen2_hash']}-{lock['expected_gen2_name']}-extra"))),
            ("bare_gen2_hash", dict(good, generation_2=dict(good["generation_2"], path=lock["expected_gen2_hash"]))),
            ("missing_drv", dict(good, generation_2=dict(good["generation_2"], derivation=None))),
            ("another_drv", dict(good, generation_2=dict(
                good["generation_2"], derivation=drv.replace("vyi1", "aaaa")))),
            ("wrong_links", dict(good, system_links=good["system_links"][::-1])),
            ("no_graph", dict(good, store_graph={})),
            ("no_disk", dict(good, store_entries=set())),
            ("missing_unit", dict(good, generation_2=dict(
                good["generation_2"], closure_files=["init", "activate", "etc/systemd/system"]))),
            ("missing_activate", dict(good, generation_2=dict(
                good["generation_2"], closure_files=["init", "etc/systemd/system", "units/oe-generation.service"]))),
            ("root_service", dict(good, generation_2=dict(good["generation_2"], service_unit="[Service]\nUser=root\n"))),
            ("no_rollback", dict(good, profile_link_target="system-2-link")),
        ]
        for label, bad in cases:
            with self.subTest(label=label), self.assertRaises(ValueError):
                nixos_verify.verify_generation_closure(bad, boot1_log=f"building '{drv}'...")
        for log in ("", "no build output", drv, f"# building '{drv}'...", f"building '{drv}.bak'..."):
            with self.subTest(log=log), self.assertRaisesRegex(ValueError, "pass 1"):
                nixos_verify.verify_generation_closure(good, boot1_log=log)
        for change in ("#User=oecheck", ";User=oecheck", "User=root\n#User=oecheck",
                       "User=oecheck\nUser=root", "[Unit]\nUser=oecheck"):
            altered = unit.replace("User=oecheck", change)
            # Even a matching checksum cannot turn a commented directive into an active User=.
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, "oecheck"):
                nixos_verify.verify_service(altered, dict(lock, service_sha256=hashlib.sha256(altered.encode()).hexdigest()))
        with self.assertRaisesRegex(ValueError, "locked service"):
            nixos_verify.verify_service(unit.replace("/bin/id", "/bin/another"), lock)

    def test_inspect_cold_image_rejects_symlink_short_oversized_and_bad_digest(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            raw = b"cold-image-fixture" * 16
            raw_sha = hashlib.sha256(raw).hexdigest()
            packed = root / "cold.ext4.gz"
            packed.write_bytes(gzip.compress(raw))

            with self.assertRaisesRegex(ValueError, "regular cold snapshot"):
                nixos_verify.inspect_cold_image(root / "missing.gz", raw_sha, len(raw))
            with self.assertRaisesRegex(ValueError, "regular cold snapshot"):
                nixos_verify.inspect_cold_image(root, raw_sha, len(raw))
            with self.assertRaisesRegex(ValueError, "Short cold image"):
                nixos_verify.inspect_cold_image(packed, raw_sha, len(raw) + 1)
            with self.assertRaisesRegex(ValueError, "Oversized cold image"):
                nixos_verify.inspect_cold_image(packed, raw_sha, len(raw) - 1)
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                nixos_verify.inspect_cold_image(packed, "0" * 64, len(raw))

            link = root / "cold-link.ext4.gz"
            try:
                link.symlink_to(packed)
            except OSError:
                self.skipTest("no permission to create a test symlink")
            with self.assertRaisesRegex(ValueError, "regular cold snapshot"):
                nixos_verify.inspect_cold_image(link, raw_sha, len(raw))

    def test_insufficient_disk_space_fails_closed_without_partial_files(self):
        Usage = shutil._ntuple_diskusage
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            packed = root / "disk.gz"
            data = b"fixture" * 16
            packed.write_bytes(gzip.compress(data))
            digest = hashlib.sha256(data).hexdigest()
            low = Usage(total=1024, used=1000, free=24)
            with patch.object(offline.shutil, "disk_usage", return_value=low):
                with self.assertRaisesRegex(ValueError, "Insufficient disk space"):
                    offline.restore_disk(packed, root / "copy", len(data), digest)
            self.assertFalse((root / "copy").exists())

            disk = root / "source.ext4"
            disk.write_bytes(data)
            with patch.object(offline.shutil, "disk_usage", return_value=low):
                with self.assertRaisesRegex(ValueError, "Insufficient disk space"):
                    offline.cold_copy(disk, root)
            self.assertFalse((root / "cold.ext4.gz").exists())

            with patch.object(nixos_verify.shutil, "disk_usage", return_value=low):
                with self.assertRaises(OSError) as ctx:
                    nixos_verify.require_disk_headroom(root, 4096, "nix-build")
                self.assertEqual(ctx.exception.errno, 28)

    def test_offline_runner_rejects_missing_shutdown_and_misaligned_affinity(self):
        base_log = ("OE_UML_HOST uid=1000\nOE_UML_HOST_PAGE bytes=4096\n"
                    + self.receipt(1)
                    + "OE_UML_EXIT status=0\n")
        for label, log_text in (
            ("missing_guest_powerdown", base_log.replace("[   76.470000] reboot: Power down\n", "")),
            ("misaligned_online", base_log.replace("online=0 affinity=0", "online=0-1 affinity=0")),
            ("misaligned_affinity", base_log.replace("online=0 affinity=0", "online=0 affinity=1")),
            ("host_only_powerdown", base_log.replace("[   76.470000] reboot: Power down\n", "")
             + "[   79.000000] reboot: Power down\n"),
        ):
            with self.subTest(label=label), tempfile.TemporaryDirectory() as d:
                dest = Path(d)
                def write_log(cmd, cwd, stdin, stdout, stderr, timeout):
                    stdout.write(log_text.encode("utf8"))
                    return type("R", (), {"returncode": 0})()
                with patch.object(offline.sp, "run", side_effect=write_log):
                    row = offline.boot(dest, Path("Image"), dest, self.spec, self.nonce, 1)
                self.assertFalse(row["passed"])
