"""Offline tests for the OCI rootfs conversion and pin verifier (no network, no Gradle)."""

from __future__ import annotations

import gzip
import hashlib
import io
import json
import shutil
import sqlite3
import struct
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

import build_rpm_uml_rootfs as builder
import derive_rocky_uml_rootfs as rocky_builder
import oci_rootfs as oci
import verify_rpm_rootfs_pin as verifier

FIXED_MTIME = 1_700_000_000
ARM64_ELF = b"\x7fELF\x02\x01\x01" + bytes(11) + b"\xb7\x00" + bytes(44)


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _tarinfo(name: str, kind: str, *, mode: int = 0o755, size: int = 0, linkname: str = "") -> tarfile.TarInfo:
    info = tarfile.TarInfo(name)
    info.uid = 0
    info.gid = 0
    info.uname = "root"
    info.gname = "root"
    info.mtime = FIXED_MTIME
    info.mode = mode
    if kind == "dir":
        info.type = tarfile.DIRTYPE
    elif kind == "symlink":
        info.type = tarfile.SYMTYPE
        info.linkname = linkname
    elif kind == "hardlink":
        info.type = tarfile.LNKTYPE
        info.linkname = linkname
    else:
        info.type = tarfile.REGTYPE
        info.size = size
    return info


def make_layer(entries: list[tuple]) -> bytes:
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w", format=tarfile.PAX_FORMAT) as archive:
        for entry in entries:
            name, kind = entry[0], entry[1]
            if kind == "file":
                payload, extra = entry[2], entry[3] if len(entry) > 3 else {}
                info = _tarinfo(name, "file", size=len(payload), mode=extra.get("mode", 0o644))
                info.pax_headers = extra.get("pax_headers", {})
                archive.addfile(info, io.BytesIO(payload))
            elif kind == "symlink":
                archive.addfile(_tarinfo(name, "symlink", linkname=entry[2]))
            elif kind == "hardlink":
                archive.addfile(_tarinfo(name, "hardlink", linkname=entry[2]))
            else:
                archive.addfile(_tarinfo(name, "dir", mode=entry[2] if len(entry) > 2 else 0o755))
    return buffer.getvalue()


def rpm_blob(name: str, version: str, release: str, arch: str) -> bytes:
    data = b""
    index = []
    for tag, value in ((1000, name), (1001, version), (1002, release), (1022, arch)):
        offset = len(data)
        encoded = value.encode("utf-8") + b"\x00"
        data += encoded
        index.append((tag, 6, offset, 1))
    header = struct.pack(">II", len(index), len(data))
    for tag, kind, offset, count in index:
        header += struct.pack(">IIiI", tag, kind, offset, count)
    return header + data


def make_rpmdb(packages: list[tuple]) -> bytes:
    return make_rpmdb_blobs([rpm_blob(*package) for package in packages])


def make_rpmdb_blobs(blobs: list[bytes]) -> bytes:
    directory = Path(tempfile.mkdtemp(prefix="rpmdb-fixture-"))
    try:
        path = directory / "rpmdb.sqlite"
        connection = sqlite3.connect(path)
        try:
            connection.execute("CREATE TABLE Packages (hnum INTEGER PRIMARY KEY AUTOINCREMENT, blob BLOB NOT NULL)")
            for blob in blobs:
                connection.execute("INSERT INTO Packages (blob) VALUES (?)", (blob,))
            connection.commit()
        finally:
            connection.close()
        return path.read_bytes()
    finally:
        shutil.rmtree(directory, ignore_errors=True)


def v4_signature_packet(key_id: bytes) -> bytes:
    hashed = bytes([10, 16]) + key_id  # subpacket: length 10, type 16 (issuer), 8-byte key id
    body = bytes([4, 0x00, 0x01, 0x08]) + struct.pack(">H", len(hashed)) + hashed + b"\x00\x00"
    return bytes([0xC2, len(body)]) + body


def signed_rpm_blob(name: str, version: str, release: str, arch: str, key_id: bytes) -> bytes:
    strings = [((1000, name)), (1001, version), (1002, release), (1022, arch)]
    data = b""
    index = []
    for tag, value in strings:
        offset = len(data)
        data += value.encode("utf-8") + b"\x00"
        index.append((tag, 6, offset, 1))
    signature = v4_signature_packet(key_id)
    offset = len(data)
    data += signature
    index.append((268, 7, offset, len(signature)))
    index.sort()
    header = struct.pack(">II", len(index), len(data))
    for tag, kind, offset, count in index:
        header += struct.pack(">IIiI", tag, kind, offset, count)
    return header + data


BASE_ENTRIES: list[tuple] = [
    ("usr", "dir"),
    ("usr/lib", "dir"),
    ("usr/lib/os-release", "file", b"NAME=\"Rocky Linux\"\nID=rocky\nVERSION_ID=\"9.9\"\nPRETTY_NAME=\"Rocky Linux 9.9\"\n"),
    ("etc", "dir"),
    ("etc/os-release", "symlink", "../usr/lib/os-release"),
    ("etc/selinux", "dir"),
    ("etc/selinux/config", "file", b"# fixture\nSELINUX=enforcing\nSELINUXTYPE=targeted\n"),
    ("etc/yum.repos.d", "dir"),
    ("etc/yum.repos.d/rocky.repo", "file", (
        b"[baseos]\nname=Rocky Linux $releasever - BaseOS\n"
        b"mirrorlist=https://mirrors.rockylinux.org/mirrorlist?arch=$basearch&repo=BaseOS-$releasever\n"
        b"gpgcheck=1\nrepo_gpgcheck=1\nenabled=1\n"
        b"gpgkey=file:///etc/pki/rpm-gpg/RPM-GPG-KEY-Rocky-9\n\n"
        b"[appstream]\nname=AppStream\nbaseurl=https://dl.rockylinux.org/$contentdir/$releasever/AppStream/$basearch/os/\n"
        b"gpgcheck=1\nenabled=0\n"
    )),
    ("sbin", "symlink", "usr/sbin"),
    ("usr/sbin", "dir"),
    ("usr/sbin/init", "symlink", "../lib/systemd/systemd"),
    ("usr/lib/systemd", "dir"),
    ("usr/lib/systemd/systemd", "file", ARM64_ELF, {"mode": 0o755}),
    ("usr/bin", "dir"),
    ("usr/bin/dnf", "symlink", "dnf-3"),
    ("usr/bin/dnf-3", "file", b"#!/usr/bin/python3\n"),
    ("usr/bin/rpm", "file", b"\x7fELF\x02\x01" + bytes(24)),
    ("var", "dir"),
    ("var/lib", "dir"),
    ("var/lib/rpm", "dir"),
    ("var/lib/rpm/rpmdb.sqlite", "file", make_rpmdb([
        ("rocky-release", "9.9", "1.0.el9", "noarch"),
        ("bash", "5.1.8", "9.el9", "aarch64"),
        ("dnf", "4.14.0", "9.el9", "noarch"),
    ])),
    ("keep", "dir"),
    ("keep/lower.txt", "file", b"lower\n"),
    ("remove", "dir"),
    ("remove/me.txt", "file", b"delete me\n"),
    ("opaque-dir", "dir"),
    ("opaque-dir/lower-a.txt", "file", b"a\n"),
    ("opaque-dir/lower-b.txt", "file", b"b\n"),
]


def upper_entries() -> list[tuple]:
    return [
        ("remove", "dir"),
        ("remove/.wh.me.txt", "file", b""),
        ("remove/me.txt", "file", b"re-added by upper layer\n"),
        ("opaque-dir", "dir"),
        ("opaque-dir/.wh..wh..opq", "file", b""),
        ("opaque-dir/upper-only.txt", "file", b"upper\n"),
        ("keep/added.txt", "file", b"added\n"),
    ]


def write_oci_archive(
    path: Path,
    layer_blobs: list[bytes],
    *,
    architecture: str = "arm64",
    operating_system: str = "linux",
    diff_ids: list[str] | None = None,
    corrupt_layer: int | None = None,
    manifest_layer_digest: str | None = None,
) -> None:
    blobs: dict[str, bytes] = {}
    layers = []
    for index, blob in enumerate(layer_blobs):
        stored = blob if corrupt_layer != index else blob[:-1] + bytes([blob[-1] ^ 0xFF])
        digest = _sha256(blob)
        blobs[digest] = stored
        layers.append({
            "mediaType": "application/vnd.oci.image.layer.v1.tar+gzip",
            "digest": f"sha256:{manifest_layer_digest or digest}" if index == 0 else f"sha256:{digest}",
            "size": len(stored),
        })
    config = {
        "architecture": architecture,
        "os": operating_system,
        "rootfs": {"type": "layers",
                   "diff_ids": diff_ids or [f"sha256:{_sha256(gzip.decompress(blob))}" for blob in layer_blobs]},
    }
    config_bytes = json.dumps(config, separators=(",", ":")).encode()
    config_digest = _sha256(config_bytes)
    blobs[config_digest] = config_bytes
    manifest = {
        "schemaVersion": 2,
        "mediaType": "application/vnd.oci.image.manifest.v1+json",
        "config": {
            "mediaType": "application/vnd.oci.image.config.v1+json",
            "digest": f"sha256:{config_digest}",
            "size": len(config_bytes),
        },
        "layers": layers,
    }
    manifest_bytes = json.dumps(manifest, separators=(",", ":")).encode()
    manifest_digest = _sha256(manifest_bytes)
    blobs[manifest_digest] = manifest_bytes
    index = {
        "schemaVersion": 2,
        "mediaType": "application/vnd.oci.image.index.v1+json",
        "manifests": [{
            "mediaType": "application/vnd.oci.image.manifest.v1+json",
            "digest": f"sha256:{manifest_digest}",
            "size": len(manifest_bytes),
            "platform": {"architecture": architecture, "os": operating_system},
        }],
    }

    with tarfile.open(path, mode="w:xz") as archive:
        for name, payload in (("oci-layout", b'{"imageLayoutVersion":"1.0.0"}'),
                              ("index.json", json.dumps(index).encode())):
            info = _tarinfo(name, "file", size=len(payload), mode=0o644)
            archive.addfile(info, io.BytesIO(payload))
        for digest, payload in blobs.items():
            info = _tarinfo(f"blobs/sha256/{digest}", "file", size=len(payload), mode=0o644)
            archive.addfile(info, io.BytesIO(payload))


def gzip_layer(raw: bytes) -> bytes:
    return gzip.compress(raw, mtime=0)


class RpmRootfsPinTest(unittest.TestCase):
    def setUp(self) -> None:
        self._directory = tempfile.TemporaryDirectory(prefix="rpm-rootfs-test-")
        self.addCleanup(self._directory.cleanup)
        self.root = Path(self._directory.name)

    # -- fixture helpers ---------------------------------------------------- #
    def _archive(self, name: str, layers: list[bytes], **kwargs) -> Path:
        path = self.root / name
        write_oci_archive(path, layers, **kwargs)
        return path

    def _build(self, archive: Path, stem: str) -> tuple[Path, Path, dict]:
        image = oci.load_image_from_archive(archive)
        output = self.root / f"{stem}.tar.gz"
        lock = self.root / f"{stem}.lock.json"
        oci.write_rootfs(image, output)
        inspection = oci.inspect_rootfs(output)
        record = builder.build_lock(image, output, inspection, None)
        builder._write_lock(lock, record)
        return output, lock, record

    def _standard_image(self) -> Path:
        return self._archive(
            "standard.oci.tar.xz",
            [gzip_layer(make_layer(BASE_ENTRIES)), gzip_layer(make_layer(upper_entries()))],
        )

    @staticmethod
    def _read_tar(path: Path) -> dict[str, tuple[str, bytes, str]]:
        entries = {}
        with tarfile.open(path, mode="r:gz") as archive:
            for member in archive:
                payload = archive.extractfile(member).read() if member.isfile() else b""
                entries[member.name] = (member.type, payload, member.linkname)
        return entries

    def test_pgp_signature_parser_extracts_issuer_key_id(self) -> None:
        key_id = bytes.fromhex("21CB256A E16FC54C")
        packet = v4_signature_packet(key_id)
        self.assertEqual(oci.pgp_signature_issuer(packet), key_id.hex().upper())
        self.assertIsNone(oci.pgp_signature_issuer(b""))

    def test_rpm_signature_header_is_counted(self) -> None:
        key_id = bytes.fromhex("21CB256A E16FC54C")
        database = make_rpmdb_blobs([
            signed_rpm_blob("bash", "5.1.8", "9.el9", "aarch64", key_id),
            rpm_blob("dnf", "4.14.0", "9.el9", "noarch"),
        ])
        directory = self.root / "signed-rpmdb"
        directory.mkdir()
        path = directory / "rpmdb.sqlite"
        path.write_bytes(database)
        record = oci._read_rpm_database(path)
        self.assertEqual(record["package_count"], 2)
        self.assertEqual(record["signed_package_count"], 1)
        self.assertEqual(record["unsigned_package_count"], 1)
        self.assertEqual(record["signature_key_ids"], ["e16fc54c"])

    # -- happy path --------------------------------------------------------- #
    def test_conversion_merges_layers_and_verifies(self) -> None:
        output, lock, record = self._build(self._standard_image(), "standard")
        summary = verifier.verify(output, lock)
        self.assertEqual(summary["distro_id"], "rocky")
        self.assertEqual(summary["version"], "9.9")
        self.assertEqual(summary["package_count"], 3)
        self.assertEqual(record["artifact"]["gzip_member_count"], 1)

        entries = self._read_tar(output)
        self.assertIn("usr/lib/systemd/systemd", entries)
        self.assertEqual(entries["etc/os-release"][0], tarfile.SYMTYPE)
        self.assertFalse(any(".wh." in name for name in entries))
        self.assertEqual(entries["remove/me.txt"][1], b"re-added by upper layer\n")
        self.assertNotIn("opaque-dir/lower-a.txt", entries)
        self.assertIn("opaque-dir/upper-only.txt", entries)
        self.assertIn("keep/added.txt", entries)
        self.assertIn("keep/lower.txt", entries)

    def test_whiteout_removes_absent_entry(self) -> None:
        output, _, _ = self._build(self._standard_image(), "whiteout")
        entries = self._read_tar(output)
        self.assertNotIn("remove/.wh.me.txt", entries)
        self.assertEqual(entries["remove/me.txt"][1], b"re-added by upper layer\n")

    def test_opaque_directory_discards_lower_content(self) -> None:
        output, _, _ = self._build(self._standard_image(), "opaque")
        entries = self._read_tar(output)
        self.assertNotIn("opaque-dir/lower-a.txt", entries)
        self.assertNotIn("opaque-dir/lower-b.txt", entries)
        self.assertIn("opaque-dir/upper-only.txt", entries)

    def test_replacing_lower_directory_removes_its_descendants(self) -> None:
        lower = gzip_layer(make_layer([("changed", "dir"), ("changed/old", "file", b"old")]))
        upper = gzip_layer(make_layer([("changed", "symlink", "target")]))
        archive = self._archive("changed.oci.tar.xz", [lower, upper])
        output = self.root / "changed.tar.gz"
        oci.write_rootfs(oci.load_image_from_archive(archive), output)
        self.assertEqual(self._read_tar(output), {"changed": (tarfile.SYMTYPE, b"", "target")})

    def test_root_opaque_whiteout_discards_every_lower_entry(self) -> None:
        lower = gzip_layer(make_layer([("lower.txt", "file", b"old\n")]))
        upper = gzip_layer(make_layer([
            ("replacement.txt", "file", b"new\n"),
            (".wh..wh..opq", "file", b""),
        ]))
        archive = self._archive("root-opaque.oci.tar.xz", [lower, upper])
        output = self.root / "root-opaque.tar.gz"
        oci.write_rootfs(oci.load_image_from_archive(archive), output)
        self.assertEqual(set(self._read_tar(output)), {"replacement.txt"})

    def test_deterministic_output_for_identical_input(self) -> None:
        archive = self._standard_image()
        first = self.root / "first.tar.gz"
        second = self.root / "second.tar.gz"
        for destination in (first, second):
            oci.write_rootfs(oci.load_image_from_archive(archive), destination)
        self.assertEqual(_sha256(first.read_bytes()), _sha256(second.read_bytes()))
        self.assertEqual(first.read_bytes(), second.read_bytes())

    # -- fail-closed paths -------------------------------------------------- #
    def test_platform_mismatch_is_rejected(self) -> None:
        archive = self._archive("amd64.oci.tar.xz", [gzip_layer(make_layer(BASE_ENTRIES))],
                                architecture="amd64")
        with self.assertRaises(oci.OciError) as caught:
            oci.load_image_from_archive(archive)
        self.assertEqual(caught.exception.reason, "OCI_PLATFORM_MISMATCH")

    def test_layer_digest_mismatch_is_rejected(self) -> None:
        archive = self._archive("corrupt.oci.tar.xz",
                                [gzip_layer(make_layer(BASE_ENTRIES))], corrupt_layer=0)
        with self.assertRaises(oci.OciError) as caught:
            oci.write_rootfs(oci.load_image_from_archive(archive), self.root / "corrupt.tar.gz")
        self.assertEqual(caught.exception.reason, "OCI_BLOB_DIGEST_MISMATCH")

    def test_diff_id_mismatch_is_rejected(self) -> None:
        layer = gzip_layer(make_layer(BASE_ENTRIES))
        archive = self._archive("diffid.oci.tar.xz", [layer], diff_ids=["sha256:" + "0" * 64])
        with self.assertRaises(oci.OciError) as caught:
            oci.write_rootfs(oci.load_image_from_archive(archive), self.root / "diffid.tar.gz")
        self.assertEqual(caught.exception.reason, "OCI_DIFF_ID_MISMATCH")

    @unittest.skipUnless(shutil.which("gpg"), "requires GnuPG")
    def test_signed_checksum_requires_the_pinned_release_signer(self) -> None:
        archive = self.root / "input.tar.xz"
        archive.write_bytes(b"frozen input")
        checksum = self.root / "CHECKSUM"
        checksum.write_text(f"SHA256 ({archive.name}) = {_sha256(archive.read_bytes())}\n", encoding="utf-8")
        signature = self.root / "CHECKSUM.asc"
        release_key = self.root / "test-public-key.asc"
        home = self.root / "signing-home"
        home.mkdir(mode=0o700)
        gpg = ["gpg", "--no-options", "--homedir", ".", "--batch", "--no-tty"]
        subprocess.run(gpg + ["--pinentry-mode", "loopback", "--passphrase", "", "--quick-generate-key",
                             "Rootfs fixture", "ed25519", "sign", "0"], cwd=home, capture_output=True, check=True)
        subprocess.run(gpg + ["--armor", "--detach-sign", "-o", str(signature), str(checksum)],
                       cwd=home, capture_output=True, check=True)
        release_key.write_bytes(subprocess.run(gpg + ["--armor", "--export"], cwd=home,
                                               capture_output=True, check=True).stdout)

        with self.assertRaises(oci.OciError) as caught:
            oci.verify_detached_checksum(archive, checksum, signature, release_key, expected_fingerprint="0" * 40)
        self.assertEqual(caught.exception.reason, "RELEASE_SIGNER_MISMATCH")

        fingerprint, = oci.key_fingerprints(release_key.read_bytes(), release_key.name)["primary_fingerprints"]
        oci.verify_detached_checksum(archive, checksum, signature, release_key, expected_fingerprint=fingerprint)
        checksum.write_text(checksum.read_text(encoding="utf-8") + "# tampered\n", encoding="utf-8")
        with self.assertRaises(oci.OciError) as caught:
            oci.verify_detached_checksum(archive, checksum, signature, release_key, expected_fingerprint=fingerprint)
        self.assertEqual(caught.exception.reason, "CHECKSUM_SIGNATURE_INVALID")

    def test_layer_count_mismatch_is_rejected(self) -> None:
        archive = self._archive("count.oci.tar.xz", [gzip_layer(make_layer(BASE_ENTRIES))],
                                diff_ids=["sha256:" + "0" * 64, "sha256:" + "1" * 64])
        with self.assertRaises(oci.OciError) as caught:
            oci.load_image_from_archive(archive)
        self.assertEqual(caught.exception.reason, "OCI_LAYER_COUNT_MISMATCH")

    def test_missing_init_is_rejected(self) -> None:
        without_init = [entry for entry in BASE_ENTRIES if entry[0] != "usr/sbin/init"]
        archive = self._archive("noinit.oci.tar.xz", [gzip_layer(make_layer(without_init))])
        output, lock, record = self._build(archive, "noinit")
        self.assertFalse(record["rootfs_inspection"]["init_mode"]["present"])
        # A lock that expected systemd must be refused even if the body lost init.
        record["rootfs_inspection"]["init_mode"] = dict(record["rootfs_inspection"]["init_mode"],
                                                        expectation="systemd")
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertIn(caught.exception.reason, {"INIT_MISSING", "LOCK_INSPECTION_MISMATCH"})

    def test_non_arm64_systemd_is_rejected_even_when_its_path_matches(self) -> None:
        entries = [
            (name, "file", ARM64_ELF[:18] + b"\x3e\x00" + ARM64_ELF[20:], {"mode": 0o755})
            if name == "usr/lib/systemd/systemd" else (name, *entry)
            for name, *entry in BASE_ENTRIES
        ]
        archive = self._archive("wrong-init.oci.tar.xz", [gzip_layer(make_layer(entries))])
        output, lock, _ = self._build(archive, "wrong-init")
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "INIT_EXECUTABLE_ARM64_REQUIRED")

    def test_rpm_digest_only_or_untrusted_signature_does_not_pass_the_recipe(self) -> None:
        digest_only = "    Header SHA256 digest: OK\n    Payload SHA256 digest: OK\n"
        signature = "    Header V4 RSA/SHA256 Signature, key ID 350d275d: OK\n"
        rocky_builder.require_rpm_signature(signature + digest_only, "350d275d")
        for invalid in (digest_only, signature.replace("350d275d", "11112222") + digest_only):
            with self.assertRaises(oci.OciError) as caught:
                rocky_builder.require_rpm_signature(invalid, "350d275d")
            self.assertEqual(caught.exception.reason, "ROCKY_RPM_SIGNATURE_MISSING_OR_UNTRUSTED")

    def test_tampered_lock_is_rejected(self) -> None:
        output, lock, record = self._build(self._standard_image(), "tamper")
        record["rootfs_inspection"]["rpm_database"]["package_count"] += 1
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "LOCK_INSPECTION_MISMATCH")

    def test_lost_selinux_label_cannot_satisfy_the_pinned_identity(self) -> None:
        """A label that disappears between freeze and re-verification must fail closed.

        The container bases may carry ``security.selinux`` xattrs; the lock records how many
        were seen. An artifact whose labels are dropped (or a lock that pretends they were
        never there) changes the pinned inspection, so verification refuses instead of
        silently accepting an unlabelled userspace.
        """
        labeled = self._archive(
            "selinux.oci.tar.xz",
            [gzip_layer(make_layer(
                BASE_ENTRIES
                + [("etc/labeled.conf", "file", b"labeled\n", {
                    "pax_headers": {"SCHILY.xattr.security.selinux": "system_u:object_r:etc_t:s0"},
                })]
            ))],
        )
        output, lock, record = self._build(labeled, "selinux-label")
        inspection = oci.inspect_rootfs(output)
        self.assertEqual(record["rootfs_inspection"], inspection)
        self.assertGreaterEqual(inspection["selinux_label_count"], 1)

        # 1. A lock that recorded one label fewer than the artifact carries is refused.
        record["rootfs_inspection"]["selinux_label_count"] = 0
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "LOCK_INSPECTION_MISMATCH")

        # 2. An artifact repacked without its labels no longer matches the frozen digest.
        stripped = self.root / "stripped.tar.gz"
        with tarfile.open(output, mode="r:gz") as source, tarfile.open(
            stripped, mode="w:gz", format=tarfile.PAX_FORMAT
        ) as target:
            for member in source:
                payload = source.extractfile(member).read() if member.isfile() else None
                headers = dict(member.pax_headers or {})
                for key in list(headers):
                    if key.startswith("SCHILY.xattr.security."):
                        del headers[key]
                member.pax_headers = headers
                target.addfile(member, None if payload is None else io.BytesIO(payload))
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(stripped, lock)
        self.assertIn(caught.exception.reason, {"LOCK_ARTIFACT_MISMATCH", "LOCK_INSPECTION_MISMATCH"})

    def test_tampered_artifact_is_rejected(self) -> None:
        output, lock, _ = self._build(self._standard_image(), "flip")
        data = bytearray(output.read_bytes())
        data[-8] ^= 0xFF
        tampered = self.root / "flipped.tar.gz"
        tampered.write_bytes(bytes(data))
        with self.assertRaises(oci.OciError):
            verifier.verify(tampered, lock)

    def test_absolute_path_in_lock_is_rejected(self) -> None:
        output, lock, record = self._build(self._standard_image(), "abspath")
        record["source"]["reference"] = "D:\\evidence\\input.tar.xz"
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "LOCK_ABSOLUTE_PATH_PRESENT")

    def test_output_keeps_metadata_and_xattrs(self) -> None:
        entries = [
            ("usr", "dir"),
            ("usr/lib", "dir"),
            ("usr/lib/os-release", "file", b"ID=rocky\nVERSION_ID=\"9.9\"\n"),
            ("etc", "dir"),
            ("etc/os-release", "symlink", "../usr/lib/os-release"),
            ("etc/cap-file", "file", b"caps\n", {"pax_headers": {
                "SCHILY.xattr.security.capability": "AAAB",
                "SCHILY.xattr.security.selinux": "system_u:object_r:etc_t:s0",
            }}),
            ("sbin", "symlink", "usr/sbin"),
            ("usr/sbin", "dir"),
            ("usr/sbin/init", "symlink", "../lib/systemd/systemd"),
            ("usr/lib/systemd", "dir"),
            ("usr/lib/systemd/systemd", "file", ARM64_ELF, {"mode": 0o755}),
            ("usr/bin", "dir"),
            ("usr/bin/dnf", "symlink", "dnf-3"),
            ("usr/bin/dnf-3", "file", b"x"),
            ("usr/bin/rpm", "file", b"x"),
            ("var", "dir"),
            ("var/lib", "dir"),
            ("var/lib/rpm", "dir"),
            ("var/lib/rpm/rpmdb.sqlite", "file", make_rpmdb([("bash", "5.1", "1", "aarch64")])),
            ("etc/yum.repos.d", "dir"),
            ("etc/yum.repos.d/rocky.repo", "file", b"[baseos]\ngpgcheck=1\nenabled=1\n"),
        ]
        archive = self._archive("metadata.oci.tar.xz", [gzip_layer(make_layer(entries))])
        image = oci.load_image_from_archive(archive)
        output = self.root / "metadata.tar.gz"
        oci.write_rootfs(image, output)
        with tarfile.open(output, mode="r:gz") as restored:
            member = restored.getmember("etc/cap-file")
            self.assertEqual(member.pax_headers.get("SCHILY.xattr.security.capability"), "AAAB")
            self.assertEqual(member.pax_headers.get("SCHILY.xattr.security.selinux"), "system_u:object_r:etc_t:s0")
            self.assertEqual(restored.getmember("usr/lib/os-release").mtime, FIXED_MTIME)
        inspection = oci.inspect_rootfs(output)
        self.assertTrue(inspection["has_extended_attributes"])
        self.assertEqual(inspection["selinux_label_count"], 1)


if __name__ == "__main__":
    unittest.main()
