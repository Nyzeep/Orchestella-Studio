#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline verification helpers for the pinned third-party NixOS trial.

Verifies root-image lock consistency, signed catalog/signature SHA-256 digests,
full second-generation NixOS system store paths/closures, explicit separation
between system generations and user profile generations, and disk headroom.
Never grants install-wizard or public-release eligibility.
"""
import argparse
import errno
import hashlib
import json
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess as sp
import tempfile
from urllib.parse import unquote

HERE = Path(__file__).resolve().parent
DEFAULT_LOCK = HERE / "root-lock.json"
DEFAULT_REGISTRY = HERE.parent / "uml-trials-v1.json"
FULL_SYSTEM_PATH_RE = re.compile(r"^/nix/store/([a-z0-9]{32})-nixos-system-([A-Za-z0-9._-]+)$")
DRV_PATH_RE = re.compile(r"^/nix/store/[a-z0-9]{32}-nixos-system-[A-Za-z0-9._-]+\.drv$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
FINGERPRINT_RE = re.compile(r"^[0-9A-F]{40}$")


def sha256_file(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Expected regular file: {path.name}")
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def require_disk_headroom(directory, required_bytes, label="target"):
    if type(required_bytes) is not int or required_bytes <= 0:
        raise ValueError(f"Invalid required size for {label}")
    probe = Path(directory)
    if not probe.exists():
        probe = probe.parent
    free = shutil.disk_usage(probe).free
    if free < required_bytes:
        raise OSError(
            errno.ENOSPC,
            f"Insufficient disk space for {label}: need {required_bytes} bytes, have {free} bytes",
        )
    return free


def load_root_lock(lock_path=DEFAULT_LOCK):
    lock = json.loads(Path(lock_path).read_text(encoding="utf8"))
    if lock.get("schema") != "nixos-trial-root-lock-1" or lock.get("profile") != "nixos":
        raise ValueError("Incompatible NixOS trial root lock")
    if lock.get("wizard_eligible") is not False or lock.get("public_release_eligible") is not False:
        raise ValueError("NixOS trial lock must stay ineligible for wizard and public release")
    if lock.get("system_profile_path") != "/nix/var/nix/profiles/system":
        raise ValueError("NixOS trial lock must target the system profile")
    if not lock.get("user_profile_paths_excluded"):
        raise ValueError("NixOS trial lock must explicitly exclude user profile paths")
    for key in ("sha256", "catalog_sha256", "signature_sha256"):
        if not HEX64_RE.fullmatch(str(lock.get(key, ""))):
            raise ValueError(f"Invalid SHA-256 lock field: {key}")
    if not FINGERPRINT_RE.fullmatch(str(lock.get("signer_fingerprint", ""))):
        raise ValueError("Invalid NixOS signer fingerprint")
    if type(lock.get("size_bytes")) is not int or lock["size_bytes"] <= 0:
        raise ValueError("Invalid NixOS rootfs size_bytes")
    if not FULL_SYSTEM_PATH_RE.fullmatch(str(lock.get("base_system_path", ""))):
        raise ValueError("Invalid base_system_path")
    if not re.fullmatch(r"[a-z0-9]{32}", str(lock.get("expected_gen2_hash", ""))):
        raise ValueError("Invalid expected_gen2_hash")
    if not re.fullmatch(r"nixos-system-[A-Za-z0-9._-]+", str(lock.get("expected_gen2_name", ""))):
        raise ValueError("Invalid expected_gen2_name")
    return lock


def verify_root_lock(lock_path=DEFAULT_LOCK, registry_path=DEFAULT_REGISTRY,
                     system_nix=HERE / "system.nix", guest_sh=HERE / "guest.sh"):
    lock = load_root_lock(lock_path)
    registry = json.loads(Path(registry_path).read_text(encoding="utf8"))
    spec = registry["profiles"]["nixos"]
    if (lock["url"] != spec["url"]
            or lock["size_bytes"] != spec["size"]
            or lock["sha256"] != spec["sha256"]
            or lock["signer_fingerprint"] != spec["trust"]
            or lock["display"] != spec["display"]):
        raise ValueError("NixOS root-lock.json disagrees with uml-trials-v1.json")
    base = lock["base_system_path"]
    if f'builtins.storePath "{base}"' not in Path(system_nix).read_text(encoding="utf8"):
        raise ValueError("system.nix base store path disagrees with root-lock.json")
    if f"base={base}" not in Path(guest_sh).read_text(encoding="utf8"):
        raise ValueError("guest.sh base store path disagrees with root-lock.json")
    return lock


def verify_nixos_inputs(source, spec, index, signature, keyring, lock_path=DEFAULT_LOCK):
    """Authenticate catalog and detached image hashes, GPG signatures, and catalog binding."""
    if not all((index, signature, keyring)):
        raise ValueError("NixOS requires --index, --signature and --keyring")
    lock = load_root_lock(lock_path)
    if (spec["sha256"] != lock["sha256"]
            or spec["size"] != lock["size_bytes"]
            or spec["trust"] != lock["signer_fingerprint"]
            or spec["url"] != lock["url"]):
        raise ValueError("NixOS trial registry disagrees with root-lock.json")
    if sha256_file(Path(index)) != lock["catalog_sha256"]:
        raise ValueError("NixOS signed catalog SHA-256 mismatch")
    if sha256_file(Path(signature)) != lock["signature_sha256"]:
        raise ValueError("NixOS detached signature SHA-256 mismatch")
    if Path(source).stat().st_size != lock["size_bytes"] or sha256_file(Path(source)) != lock["sha256"]:
        raise ValueError("NixOS rootfs SHA-256 or size mismatch")
    if Path(keyring).is_symlink() or not Path(keyring).is_file():
        raise ValueError("Expected regular OpenPGP keyring file")
    with tempfile.TemporaryDirectory() as home:
        gpg = ["gpgv", "--homedir", home, "--keyring", str(Path(keyring).resolve()), "--status-fd", "1"]
        for files in (["--output", str(Path(home) / "index"), str(index)], [str(signature), str(source)]):
            status = sp.check_output([*gpg, *files], text=True)
            signers = [line.split()[2] for line in status.splitlines()
                       if line.startswith("[GNUPG:] VALIDSIG ")]
            if signers != [lock["signer_fingerprint"]]:
                raise ValueError("Unexpected Linux Containers signing key")
        catalog = json.loads((Path(home) / "index").read_bytes())
    rows = [item for product in catalog["products"].values()
            for version in product["versions"].values() for item in version["items"].values()
            if item.get("sha256") == lock["sha256"]]
    if (len(rows) != 1 or rows[0]["size"] != lock["size_bytes"]
            or "https://images.linuxcontainers.org/" + rows[0]["path"] != unquote(lock["url"])):
        raise ValueError("Signed NixOS catalog does not match the trial lock")
    return lock


def verify_generation_closure(snapshot, *, lock_path=DEFAULT_LOCK, boot1_log=""):
    """Validate full generation-1/2 NixOS system paths and closure completeness.

    Rejects bare 32-char hashes, user-profile-only rollbacks, missing unit/init/activate
    closure entries, broken derivation bindings, and failed SQLite integrity checks.
    """
    lock = load_root_lock(lock_path)
    if snapshot.get("generation_scope") != "system":
        raise ValueError("Expected generation_scope=system, not a user profile generation")
    if snapshot.get("user_profile_used") is not False:
        raise ValueError("User profile generation cannot satisfy system generation checks")
    if snapshot.get("system_profile_path") != lock["system_profile_path"]:
        raise ValueError("Unexpected system profile path")
    if snapshot.get("sqlite_integrity") != "ok":
        raise ValueError("Nix store SQLite integrity check failed")
    valid_paths = snapshot.get("valid_paths")
    if type(valid_paths) is not int or valid_paths <= 0:
        raise ValueError("Missing or empty Nix store ValidPaths count")
    gen1 = snapshot.get("generation_1") or {}
    gen2 = snapshot.get("generation_2") or {}
    m1 = FULL_SYSTEM_PATH_RE.fullmatch(str(gen1.get("path", "")))
    m2 = FULL_SYSTEM_PATH_RE.fullmatch(str(gen2.get("path", "")))
    if not m1 or not m2:
        raise ValueError("Expected full /nix/store/<32>-nixos-system-* paths for both generations")
    if gen1["path"] != lock["base_system_path"]:
        raise ValueError("Generation 1 path does not match locked base system path")
    if gen2["path"] == gen1["path"]:
        raise ValueError("Generation 2 must differ from generation 1")
    if m2.group(1) != lock["expected_gen2_hash"] or f"nixos-system-{m2.group(2)}" != lock["expected_gen2_name"]:
        raise ValueError("Generation 2 full system path disagrees with locked derivation output")
    drv = gen2.get("derivation")
    if not DRV_PATH_RE.fullmatch(str(drv or "")):
        raise ValueError("Generation 2 is missing a valid .drv deriver")
    if boot1_log and drv not in boot1_log:
        raise ValueError("Generation 2 derivation was not built in pass 1")
    members = set(gen2.get("closure_files") or ())
    required = {"init", "activate", "etc/systemd/system", "units/oe-generation.service"}
    missing = sorted(required - members)
    if missing:
        raise ValueError(f"Generation 2 closure is missing required entries: {missing}")
    if "User=oecheck" not in str(gen2.get("service_unit", "")):
        raise ValueError("Generation 2 service unit must run as ordinary user oecheck")
    if snapshot.get("profile_link_target") != "system-1-link":
        raise ValueError("System profile rollback link must point to system-1-link")
    return {
        "generation_scope": "system",
        "system_profile_path": lock["system_profile_path"],
        "user_profile_used": False,
        "valid_paths": valid_paths,
        "system_generation_1": gen1["path"],
        "system_generation_2": gen2["path"],
        "generation_2_derivation": drv,
        "closure_complete": True,
        "wizard_eligible": False,
    }


def inspect_cold_image(packed_gz, expected_raw_sha256, expected_size, *,
                       boot1_log="", lock_path=DEFAULT_LOCK):
    """Read-only inspection of a gzipped NixOS trial disk without mounting or modifying it."""
    import gzip

    lock = load_root_lock(lock_path)
    packed_gz = Path(packed_gz)
    if packed_gz.is_symlink() or not packed_gz.is_file():
        raise ValueError("Expected regular cold snapshot")
    with tempfile.TemporaryDirectory() as tmp:
        require_disk_headroom(tmp, expected_size, "cold image inspection")
        disk = Path(tmp) / "disk"
        remaining = expected_size
        with gzip.open(packed_gz, "rb") as src, disk.open("xb") as out:
            while remaining:
                chunk = src.read(min(remaining, 1024 * 1024))
                if not chunk:
                    raise ValueError("Short cold image")
                if chunk.count(0) == len(chunk):
                    out.seek(len(chunk), 1)
                else:
                    out.write(chunk)
                remaining -= len(chunk)
            out.truncate()
            if src.read(1):
                raise ValueError("Oversized cold image")
        if sha256_file(disk) != expected_raw_sha256:
            raise ValueError("Cold image raw SHA-256 mismatch")
        sp.run(["e2fsck", "-fn", disk], check=True, capture_output=True)

        def debug(command):
            res = sp.run(["debugfs", "-R", command, disk], capture_output=True, check=True)
            if len(res.stderr.splitlines()) != 1:
                raise ValueError(res.stderr.decode("utf8", "replace"))
            return res.stdout

        db_file = Path(tmp) / "db.sqlite"
        db_file.write_bytes(debug("cat /nix/var/nix/db/db.sqlite"))
        conn = sqlite3.connect(db_file.as_uri() + "?mode=ro&immutable=1", uri=True)
        try:
            integrity = conn.execute("pragma integrity_check").fetchall()
            valid_paths = conn.execute("select count(*) from ValidPaths").fetchone()[0]
            rows = conn.execute(
                "select path,deriver from ValidPaths where path like '/nix/store/%-nixos-system-%'"
            ).fetchall()
        finally:
            conn.close()
        g1 = [(p, d) for p, d in rows if p == lock["base_system_path"]]
        g2 = [(p, d) for p, d in rows
              if p.startswith(f"/nix/store/{lock['expected_gen2_hash']}-") and not p.endswith(".drv")]
        if len(g1) != 1 or len(g2) != 1:
            raise ValueError("Missing full generation 1 or generation 2 store path in ValidPaths")
        gen2_path, gen2_drv = g2[0]
        closure_files = []
        for rel in ("init", "activate", "etc/systemd/system", "units/oe-generation.service"):
            try:
                debug(f"stat {gen2_path}/{rel}")
                closure_files.append(rel)
            except sp.CalledProcessError:
                pass
        service_unit = debug(f"cat {gen2_path}/units/oe-generation.service").decode("utf8", "replace")
        stat_link = debug("stat /nix/var/nix/profiles/system").decode("utf8", "replace")
        link_match = re.search(r'Fast link dest:\s*"([^"]+)"', stat_link)
        snapshot = {
            "generation_scope": "system",
            "system_profile_path": lock["system_profile_path"],
            "user_profile_used": False,
            "sqlite_integrity": "ok" if integrity == [("ok",)] else "failed",
            "valid_paths": valid_paths,
            "generation_1": {"path": g1[0][0], "derivation": g1[0][1]},
            "generation_2": {
                "path": gen2_path,
                "derivation": gen2_drv,
                "closure_files": closure_files,
                "service_unit": service_unit,
            },
            "profile_link_target": link_match.group(1) if link_match else None,
        }
        return verify_generation_closure(snapshot, lock_path=lock_path, boot1_log=boot1_log)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("check-lock")
    p_cold = sub.add_parser("inspect-cold")
    p_cold.add_argument("packed_gz", type=Path)
    p_cold.add_argument("--raw-sha256", required=True)
    p_cold.add_argument("--size", type=int, required=True)
    p_cold.add_argument("--boot1-log", type=Path)
    args = parser.parse_args()
    if args.cmd == "check-lock":
        print(json.dumps(verify_root_lock(), indent=2))
    else:
        log_text = args.boot1_log.read_text(errors="replace") if args.boot1_log else ""
        print(json.dumps(inspect_cold_image(
            args.packed_gz, args.raw_sha256, args.size, boot1_log=log_text), indent=2))
