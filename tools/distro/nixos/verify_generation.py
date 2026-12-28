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
from pathlib import Path, PurePosixPath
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
STORE_PATH_RE = re.compile(r"/nix/store/[a-z0-9]{32}-[A-Za-z0-9.+_?=-]+")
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
    for key in ("sha256", "catalog_sha256", "signature_sha256", "closure_sha256", "store_entries_sha256",
                "derivation_sha256", "service_sha256"):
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
    drv = lock.get("expected_derivation", "")
    if not DRV_PATH_RE.fullmatch(drv) or not drv.endswith("-" + lock["expected_gen2_name"] + ".drv"):
        raise ValueError("Invalid generation 2 derivation lock")
    for key in ("system_path", "bash_path", "coreutils_path"):
        if not STORE_PATH_RE.fullmatch(lock.get(key, "")):
            raise ValueError(f"Invalid store path: {key}")
    binaries = lock.get("executable_sha256", {})
    if (set(binaries) != {"base_init", "base_activate", "second_init", "second_activate", "bash", "coreutils"}
            or any(not HEX64_RE.fullmatch(value) for value in binaries.values())):
        raise ValueError("Invalid system and service executable locks")
    return lock


def second_system(lock):
    return f"/nix/store/{lock['expected_gen2_hash']}-{lock['expected_gen2_name']}"


def verify_root_lock(lock_path=DEFAULT_LOCK, registry_path=DEFAULT_REGISTRY,
                     system_nix=HERE / "system.nix", guest_sh=HERE / "guest.sh"):
    lock = load_root_lock(lock_path)
    registry = json.loads(Path(registry_path).read_text(encoding="utf8"))
    spec = registry["profiles"]["nixos"]
    if (spec["os"] != "nixos" or spec["init"] != "systemd" or registry["arch"] != "aarch64"
            or lock["source_kind"] != "third-party-linux-containers-squashfs"
            or unquote(lock["url"]) != "https://images.linuxcontainers.org/images/nixos/26.11/arm64/default/"
                                      + lock["build_stamp"] + "/rootfs.squashfs"
            or lock["url"] != spec["url"]
            or lock["size_bytes"] != spec["size"]
            or lock["sha256"] != spec["sha256"]
            or lock["signer_fingerprint"] != spec["trust"]
            or lock["display"] != spec["display"]):
        raise ValueError("NixOS root-lock.json disagrees with uml-trials-v1.json")
    base = lock["base_system_path"]
    nix = [line.strip() for line in Path(system_nix).read_text(encoding="utf8").splitlines()]
    if (nix.count(f'base = builtins.storePath "{base}";') != 1 or
            nix.count(f'name = "{lock["expected_gen2_name"]}";') != 1):
        raise ValueError("system.nix base store path disagrees with root-lock.json")
    if Path(guest_sh).read_text(encoding="utf8").splitlines().count(f"base={base}") != 1:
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


def read_store_graph(conn, lock):
    """Keep every edge, including self references. Never discard dangling IDs via a join."""
    if conn.execute("pragma integrity_check").fetchall() != [("ok",)] or conn.execute(
            "pragma foreign_key_check").fetchall():
        raise ValueError("Nix store SQLite integrity or foreign key failure")
    paths, graph, derivers = {}, {}, {}
    for key, path, nar_hash, size, drv in conn.execute("select id,path,hash,narSize,deriver from ValidPaths"):
        if (key in paths or path in graph or not STORE_PATH_RE.fullmatch(path)
                or not re.fullmatch(r"sha256:[0-9a-f]{64}", nar_hash)
                or type(size) is not int or size < 1):
            raise ValueError("Invalid or duplicate Nix store entry")
        paths[key] = path
        graph[path] = [nar_hash, size, []]
        derivers[path] = drv
    second = second_system(lock)
    drv = lock["expected_derivation"]
    if derivers.get(second) != drv or drv not in graph:
        raise ValueError("Unregistered or unrelated generation 2 derivation")
    outputs = [(paths.get(key), name, path) for key, name, path in
               conn.execute("select drv,id,path from DerivationOutputs")
               if paths.get(key) == drv or path == second]
    if outputs != [(drv, "out", second)]:
        raise ValueError("Generation 2 DerivationOutputs mismatch")
    for parent, child in conn.execute("select referrer,reference from Refs"):
        if parent not in paths or child not in paths:
            raise ValueError("Dangling Refs entry")
        graph[paths[parent]][2].append(paths[child])
    for _, _, refs in graph.values():
        refs.sort()
    return graph


def graph_digest(graph):
    # SQLite IDs and registration times may change between independent builds.
    return hashlib.sha256(json.dumps(graph, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def verify_store_graph(graph, present, lock):
    """Traverse the two system roots and the actual builder, with cycle detection."""
    base, second, drv = lock["base_system_path"], second_system(lock), lock["expected_derivation"]
    counts = []
    for root in (base, second, drv):
        visited, pending = set(), [root]
        while pending:
            path = pending.pop()
            if path in visited:
                continue
            if path not in graph or path not in present:
                raise ValueError(f"Missing registered or on-disk Nix dependency: {path}")
            visited.add(path)
            pending.extend(graph[path][2])
        counts.append(len(visited))
    if (base not in graph[second][2] or graph[drv][2] != [base]
            or graph_digest(graph) != lock["closure_sha256"]):
        raise ValueError("Nix dependency graph differs from the locked closure")
    return {"base_paths": counts[0], "second_paths": counts[1], "derivation_paths": counts[2],
            "references": sum(len(node[2]) for node in graph.values()),
            "closure_sha256": lock["closure_sha256"]}


def verify_service(unit, lock):
    section = ""
    users = []
    for raw in unit.splitlines():
        line = raw.strip()
        if line.startswith("[") and line.endswith("]"):
            section = line
        elif section == "[Service]" and re.match(r"User\s*=", line):
            users.append(line.partition("=")[2].strip())
    if users != ["oecheck"] or hashlib.sha256(unit.encode()).hexdigest() != lock["service_sha256"]:
        raise ValueError("Generation 2 requires the locked service running as oecheck")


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
    if drv != lock["expected_derivation"]:
        raise ValueError("Generation 2 is missing its locked .drv deriver")
    if boot1_log.splitlines().count(f"building '{drv}'...") != 1:
        raise ValueError("Generation 2 derivation was not built in pass 1")
    members = set(gen2.get("closure_files") or ())
    required = {"init", "activate", "etc/systemd/system", "units/oe-generation.service"}
    missing = sorted(required - members)
    if missing:
        raise ValueError(f"Generation 2 closure is missing required entries: {missing}")
    verify_service(gen2.get("service_unit", ""), lock)
    if snapshot.get("profile_link_target") != "system-1-link":
        raise ValueError("System profile rollback link must point to system-1-link")
    if snapshot.get("system_links") != [gen1["path"], gen2["path"]]:
        raise ValueError("System profile links disagree with registered generations")
    graph = snapshot.get("store_graph", {})
    if len(graph) != valid_paths:
        raise ValueError("Missing Nix store graph")
    closure = verify_store_graph(graph, snapshot.get("store_entries", set()), lock)
    return {
        **closure,
        "generation_scope": "system",
        "system_profile_path": lock["system_profile_path"],
        "user_profile_used": False,
        "valid_paths": valid_paths,
        "system_generation_1": gen1["path"],
        "system_generation_2": gen2["path"],
        "generation_2_derivation": drv,
        "service_user": "oecheck",
        "closure_complete": True,
        "wizard_eligible": False,
        "public_release_eligible": False,
    }


def inspect_store_files(debug, lock, trial_nonce):
    """Read ext4 metadata and files without following guest links on the host."""
    base, second = lock["base_system_path"], second_system(lock)
    sw, bash, core = lock["system_path"], lock["bash_path"], lock["coreutils_path"]

    def metadata(path, kind, mode, uid=0, gid=0):
        info = debug("stat " + path).decode("utf8")
        if (not re.search(rf"Type:\s+{kind}\s+Mode:\s+{mode}\b", info)
                or not re.search(rf"User:\s+{uid}\s+Group:\s+{gid}\b", info)):
            raise ValueError(f"Unexpected file type, permissions or owner: {path}")
        return info

    def link(path):
        info = metadata(path, "symlink", "0777")
        inline = re.search(r'Fast link dest:\s*"([^"]+)"', info)
        return inline.group(1) if inline else debug("cat " + path).decode("utf8")

    def checked(path, mode, expected):
        metadata(path, "regular", mode)
        if hashlib.sha256(debug("cat " + path)).hexdigest() != expected:
            raise ValueError(f"Locked file content mismatch: {path}")

    entries = {}
    for line in debug("ls -p /nix/store").decode("utf8").splitlines():
        fields = line.split("/")
        if len(fields) == 8 and fields[2] in ("040555", "100444", "100555") and fields[3:5] == ["0", "0"]:
            entries["/nix/store/" + fields[5]] = [fields[2], fields[6]]
    if graph_digest(entries) != lock["store_entries_sha256"]:
        raise ValueError("Missing or altered on-disk Nix store entries")
    for path, expected in (
        (base + "/sw", sw), (second + "/sw", sw),
        (second + "/etc/systemd/system", second + "/units"),
        (sw + "/bin/bash", bash + "/bin/bash"),
        (sw + "/bin/id", core + "/bin/id"), (core + "/bin/id", "coreutils"),
    ):
        if link(path) != expected:
            raise ValueError(f"Wrong generation or service dependency link: {path}")
    for name, path in (("base", base), ("second", second)):
        for script in ("init", "activate"):
            checked(path + "/" + script, "0555", lock["executable_sha256"][name + "_" + script])
    checked(bash + "/bin/bash", "0555", lock["executable_sha256"]["bash"])
    checked(core + "/bin/coreutils", "0555", lock["executable_sha256"]["coreutils"])
    checked(lock["expected_derivation"], "0444", lock["derivation_sha256"])
    service = second + "/units/oe-generation.service"
    metadata(service, "regular", "0444")
    passwd = [line.split(":") for line in debug("cat /etc/passwd").decode().splitlines()]
    users = [row for row in passwd if len(row) == 7 and (row[0] == "oecheck" or row[2] == "1101")]
    groups = [line.split(":") for line in debug("cat /etc/group").decode().splitlines()]
    primary = [row for row in groups if len(row) == 4 and (row[0] == "users" or row[2] == "100")]
    if (len(users) != 1 or users[0][0] != "oecheck" or users[0][2:4] != ["1101", "100"]
            or len(primary) != 1 or primary[0][0] != "users" or primary[0][2] != "100"):
        raise ValueError("Invalid ordinary service identity")
    # Use the guest's passwd entry as in guest.sh, never a host home directory.
    home = users[0][5]
    if home != str(PurePosixPath("/home", users[0][0])):
        raise ValueError("Unexpected guest home for service account")
    metadata(home + "/service-uid", "regular", "0600", 1101, 100)
    metadata(home + "/marker", "regular", "0600", 1101, 100)
    if debug(f"cat {home}/service-uid") != b"1101\n":
        raise ValueError("Missing generation 2 service UID receipt")
    if debug(f"cat {home}/marker") != (trial_nonce + "\n").encode():
        raise ValueError("Cold image does not belong to this system trial")
    profile = lock["system_profile_path"]
    return {
        "store_entries": entries,
        "generation_1": {"path": base},
        "generation_2": {
            "path": second, "derivation": lock["expected_derivation"],
            "closure_files": ["init", "activate", "etc/systemd/system", "units/oe-generation.service"],
            "service_unit": debug("cat " + service).decode("utf8"),
        },
        "profile_link_target": link(profile),
        "system_links": [link(profile + suffix) for suffix in ("-1-link", "-2-link")],
    }


def inspect_cold_image(packed_gz, expected_raw_sha256, expected_size, *,
                       boot1_log="", lock_path=DEFAULT_LOCK, temp_dir=None):
    """Read-only inspection of a gzipped NixOS trial disk without mounting or modifying it."""
    import gzip

    lock = verify_root_lock(lock_path)
    packed_gz = Path(packed_gz)
    if packed_gz.is_symlink() or not packed_gz.is_file():
        raise ValueError("Expected regular cold snapshot")
    with tempfile.TemporaryDirectory(dir=temp_dir) as tmp:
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

        boots = [line for line in boot1_log.splitlines() if line.startswith("OE_NIXOS_SYSTEM ")]
        nonce = re.fullmatch(
            rf"OE_NIXOS_SYSTEM nonce=([0-9a-f]{{32}}) backend=uml pass=1 boot=[0-9a-f]{{32}} "
            rf"running={lock['base_system_path'].split('/')[-1][:32]} selected={lock['expected_gen2_hash']} "
            r"uid=1101 daemon=active service=0 persisted=1", boots[0]) if len(boots) == 1 else None
        if not nonce:
            raise ValueError("Missing first boot of the locked system trial")

        # immutable SQLite deliberately ignores WAL files. Do not inspect a stale database.
        for line in debug("ls -p /nix/var/nix/db").decode().splitlines():
            fields = line.split("/")
            if len(fields) == 8 and fields[5] in ("db.sqlite-wal", "db.sqlite-journal") and fields[6] != "0":
                raise ValueError("Uncheckpointed Nix store database")
        db_file = Path(tmp) / "db.sqlite"
        db_file.write_bytes(debug("cat /nix/var/nix/db/db.sqlite"))
        conn = sqlite3.connect(db_file.as_uri() + "?mode=ro&immutable=1", uri=True)
        try:
            graph = read_store_graph(conn, lock)
        finally:
            conn.close()
        snapshot = {
            **inspect_store_files(debug, lock, nonce[1]),
            "generation_scope": "system",
            "system_profile_path": lock["system_profile_path"],
            "user_profile_used": False,
            "sqlite_integrity": "ok",
            "valid_paths": len(graph),
            "store_graph": graph,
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
    p_cold.add_argument("--boot1-log", type=Path, required=True)
    args = parser.parse_args()
    if args.cmd == "check-lock":
        print(json.dumps(verify_root_lock(), indent=2))
    else:
        log_text = args.boot1_log.read_text(errors="replace") if args.boot1_log else ""
        print(json.dumps(inspect_cold_image(
            args.packed_gz, args.raw_sha256, args.size, boot1_log=log_text), indent=2))
