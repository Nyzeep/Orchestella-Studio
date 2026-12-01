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
from unittest import mock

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


def v3_signature_packet(key_id: bytes) -> bytes:
    body = bytes([3, 5, 0x00]) + struct.pack(">I", FIXED_MTIME) + key_id + bytes([1, 8, 0, 0])
    return bytes([0x88, len(body)]) + body


def signed_rpm_blob(name: str, version: str, release: str, arch: str, key_id: bytes, *, v3: bool = False) -> bytes:
    strings = [((1000, name)), (1001, version), (1002, release), (1022, arch)]
    data = b""
    index = []
    for tag, value in strings:
        offset = len(data)
        data += value.encode("utf-8") + b"\x00"
        index.append((tag, 6, offset, 1))
    signature = v3_signature_packet(key_id) if v3 else v4_signature_packet(key_id)
    offset = len(data)
    data += signature
    index.append((268, 7, offset, len(signature)))
    index.sort()
    header = struct.pack(">II", len(index), len(data))
    for tag, kind, offset, count in index:
        header += struct.pack(">IIiI", tag, kind, offset, count)
    return header + data


def make_rpm_ndb(blobs: list[bytes]) -> bytes:
    slotnpages = 1
    table = bytearray(slotnpages * 4096)
    struct.pack_into("<4sIII", table, 0, b"RpmP", 0, 1, slotnpages)
    payload = bytearray()
    for idx, blob in enumerate(blobs):
        pkgidx = idx + 1
        boff = len(table) + len(payload)
        blkoff = boff // 16
        entry = struct.pack("<4sIII", b"BlbS", pkgidx, 1, len(blob)) + blob
        pad = (-len(entry)) % 16
        entry += bytes(pad)
        blkcnt = len(entry) // 16
        struct.pack_into("<4sIII", table, (2 + idx) * 16, b"Slot", pkgidx, blkoff, blkcnt)
        payload.extend(entry)
    return bytes(table) + bytes(payload)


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


SELINUX_XATTR = "SCHILY.xattr.security.selinux"
FEDORA_GPG_KEY = b"-----BEGIN PGP PUBLIC KEY BLOCK-----\n\nfixture\n-----END PGP PUBLIC KEY BLOCK-----\n"


def with_selinux_labels(entries: list[tuple], names: set[str] | None = None) -> list[tuple]:
    """Re-emit file entries carrying a ``security.selinux`` PAX xattr.

    ``names=None`` labels every regular file, ``names=set()`` labels none.
    """
    labelled = []
    for entry in entries:
        name, kind = entry[0], entry[1]
        if kind != "file" or (names is not None and name not in names):
            labelled.append(entry)
            continue
        extra = dict(entry[3]) if len(entry) > 3 else {}
        extra["pax_headers"] = {
            **(extra.get("pax_headers") or {}),
            SELINUX_XATTR: "system_u:object_r:usr_t:s0",
        }
        labelled.append((name, kind, entry[2], extra))
    return labelled


def fedora_entries() -> list[tuple]:
    """Fedora 45 shape: dnf5, sysimage rpmdb, distro keys under /usr/share/pki."""
    return [
        ("usr", "dir"),
        ("usr/lib", "dir"),
        ("usr/lib/os-release", "file", b'NAME="Fedora Linux"\nID=fedora\nVERSION_ID=45\n'
                                      b'PRETTY_NAME="Fedora Linux 45 (Container Image)"\n'),
        ("etc", "dir"),
        ("etc/os-release", "symlink", "../usr/lib/os-release"),
        ("etc/selinux", "dir"),
        ("etc/selinux/config", "file", b"# fixture\nSELINUX=enforcing\nSELINUXTYPE=targeted\n"),
        ("etc/selinux/targeted", "dir"),
        ("etc/selinux/targeted/policy", "dir"),
        ("etc/selinux/targeted/policy/policy.33", "file", bytes(128)),
        ("usr/share", "dir"),
        ("usr/share/selinux", "dir"),
        ("usr/share/selinux/targeted", "dir"),
        ("usr/share/pki", "dir"),
        ("usr/share/pki/rpm-gpg", "dir"),
        ("usr/share/pki/rpm-gpg/RPM-GPG-KEY-fedora-45-primary", "file", FEDORA_GPG_KEY),
        ("etc/yum.repos.d", "dir"),
        ("etc/yum.repos.d/fedora.repo", "file", (
            b"[fedora]\nname=Fedora $releasever - $basearch\n"
            b"baseurl=https://download.example/fedora/$releasever/Everything/$basearch/os/\n"
            b"enabled=1\ngpgcheck=1\ngpgkey=file:///usr/share/pki/rpm-gpg/RPM-GPG-KEY-fedora-45-primary\n"
        )),
        ("usr/bin", "dir"),
        ("usr/bin/dnf", "symlink", "dnf5"),
        ("usr/bin/dnf5", "file", b"\x7fELF\x02\x01" + bytes(24), {"mode": 0o755}),
        ("usr/bin/rpm", "file", b"\x7fELF\x02\x01" + bytes(24)),
        ("usr/lib/sysimage", "dir"),
        ("usr/lib/sysimage/rpm", "dir"),
        ("usr/lib/sysimage/rpm/rpmdb.sqlite", "file", make_rpmdb([
            ("fedora-release", "45", "1", "noarch"),
            ("dnf5", "5.2.4", "1", "aarch64"),
            ("bash", "5.2.26", "1", "aarch64"),
        ])),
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

    # -- Fedora 45 / dnf5 --------------------------------------------------- #
    @staticmethod
    def _stub_key_fingerprints(data: bytes, name: str) -> dict:
        """Stand-in for GnuPG so the fixture stays hermetic on machines without it."""
        return {
            "name": name,
            "sha256": _sha256(data),
            "primary_fingerprints": [],
            "parse_status": "stubbed",
        }

    def test_fedora_sysimage_rpmdb_and_policy_key_discovery(self) -> None:
        archive = self._archive(
            "fedora.oci.tar.xz",
            [gzip_layer(make_layer(with_selinux_labels(fedora_entries())))],
        )
        with mock.patch.object(oci, "key_fingerprints", self._stub_key_fingerprints):
            output, lock, record = self._build(archive, "fedora")
            summary = verifier.verify(output, lock)

        recorded = record["rootfs_inspection"]
        self.assertEqual(record["schema_version"], 2)
        self.assertEqual(recorded["rpm_database"]["database_path"], "usr/lib/sysimage/rpm/rpmdb.sqlite")
        self.assertEqual(recorded["required_entries"]["usr/bin/dnf"]["resolved"], "/usr/bin/dnf5")
        self.assertIn("usr/lib/sysimage/rpm/rpmdb.sqlite", recorded["required_entries"])
        self.assertNotIn("var/lib/rpm/rpmdb.sqlite", recorded["required_entries"])
        # Keys are only present under /usr/share/pki/rpm-gpg, never /etc/pki.
        self.assertEqual([key["name"] for key in recorded["gpg_keys"]],
                         ["usr/share/pki/rpm-gpg/RPM-GPG-KEY-fedora-45-primary"])
        self.assertEqual(record["package_manager"]["id"], "rpm-dnf5")
        self.assertEqual(record["package_manager"]["command"], "dnf5")
        self.assertEqual(record["package_manager"]["resolved_path"], "/usr/bin/dnf5")
        self.assertEqual(record["distro_policy"]["labeling_granularity"], "full")
        self.assertEqual(record["distro_policy"]["label_count"], recorded["selinux_label_count"])
        self.assertEqual(record["distro_policy"]["selinux_config"],
                         {"present": True, "SELINUX": "enforcing", "SELINUXTYPE": "targeted"})
        self.assertTrue(record["distro_policy"]["selinux_policy_store"]["present"])

        self.assertEqual(summary["distro_id"], "fedora")
        self.assertEqual(summary["version"], "45")
        self.assertEqual(summary["package_manager_facts"]["dnf_resolved_to"], "/usr/bin/dnf5")
        self.assertEqual(summary["selinux_policy"]["labeling_granularity"], "full")

    def test_fedora_rejects_dnf4_and_the_legacy_rpmdb_path(self) -> None:
        """The pinned Fedora identity is dnf5 + sysimage rpmdb; both are enforced."""
        def remodel(entries: list[tuple]) -> list[tuple]:
            return [
                ("usr/bin/dnf", "symlink", "dnf-3")
                if entry[0] == "usr/bin/dnf" else entry
                for entry in entries
            ]

        dnf4 = remodel(fedora_entries()) + [("usr/bin/dnf-3", "file", b"#!/usr/bin/python3\n")]
        archive = self._archive("fedora-dnf4.oci.tar.xz", [gzip_layer(make_layer(dnf4))])
        with mock.patch.object(oci, "key_fingerprints", self._stub_key_fingerprints):
            output, lock, _ = self._build(archive, "fedora-dnf4")
            with self.assertRaises(oci.OciError) as caught:
                verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "PACKAGE_MANAGER_BINARY_MISMATCH")
        self.assertEqual(caught.exception.detail, "/usr/bin/dnf-3")

        legacy = [
            ("var/lib/rpm", "dir") if entry[0] == "usr/lib/sysimage/rpm" else entry
            for entry in fedora_entries()
        ]
        legacy = [
            ("var/lib/rpm/rpmdb.sqlite", *entry[1:]) if entry[0] == "usr/lib/sysimage/rpm/rpmdb.sqlite"
            else entry
            for entry in legacy
        ]
        archive = self._archive("fedora-legacy-rpmdb.oci.tar.xz", [gzip_layer(make_layer(legacy))])
        with mock.patch.object(oci, "key_fingerprints", self._stub_key_fingerprints):
            output, lock, _ = self._build(archive, "fedora-legacy-rpmdb")
            with self.assertRaises(oci.OciError) as caught:
                verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "RPMDB_PATH_INVALID")
        self.assertEqual(caught.exception.detail, "var/lib/rpm/rpmdb.sqlite")

    def test_two_layer_whiteout_merge_leaves_no_whiteout_entries(self) -> None:
        """Whiteout and opaque markers must be consumed while merging the layers."""
        output, _, record = self._build(self._standard_image(), "merge-whiteouts")
        self.assertEqual(record["rootfs_inspection"]["whiteout_entry_count"], 0)
        self.assertEqual(oci.inspect_rootfs(output)["whiteout_entry_count"], 0)

        entries = self._read_tar(output)
        self.assertEqual([name for name in entries if ".wh." in name], [])
        self.assertEqual(entries["remove/me.txt"][1], b"re-added by upper layer\n")
        self.assertNotIn("opaque-dir/lower-a.txt", entries)
        self.assertNotIn("opaque-dir/lower-b.txt", entries)
        self.assertIn("opaque-dir/upper-only.txt", entries)

    def test_dnf_resolves_through_a_symlink_chain_to_dnf5(self) -> None:
        entries = [
            ("usr", "dir"),
            ("usr/lib", "dir"),
            ("usr/lib/os-release", "file", b'ID=fedora\nVERSION_ID="45"\n'),
            ("etc", "dir"),
            ("etc/os-release", "symlink", "../usr/lib/os-release"),
            ("etc/selinux", "dir"),
            ("etc/selinux/config", "file", b"SELINUX=enforcing\nSELINUXTYPE=targeted\n"),
            ("etc/yum.repos.d", "dir"),
            ("etc/yum.repos.d/fedora.repo", "file", b"[fedora]\nenabled=1\ngpgcheck=1\n"),
            ("usr/bin", "dir"),
            ("usr/bin/dnf", "symlink", "dnf5-compat"),
            ("usr/bin/dnf5-compat", "symlink", "dnf5"),
            ("usr/bin/dnf5", "file", b"\x7fELF\x02\x01" + bytes(24)),
            ("usr/bin/rpm", "file", b"\x7fELF\x02\x01" + bytes(24)),
            ("usr/lib/sysimage", "dir"),
            ("usr/lib/sysimage/rpm", "dir"),
            ("usr/lib/sysimage/rpm/rpmdb.sqlite", "file", make_rpmdb([
                ("fedora-release", "45", "1", "noarch"),
            ])),
        ]
        archive = self._archive("dnf-chain.oci.tar.xz", [gzip_layer(make_layer(entries))])
        output = self.root / "dnf-chain.tar.gz"
        oci.write_rootfs(oci.load_image_from_archive(archive), output)
        inspection = oci.inspect_rootfs(output)

        manager = inspection["package_manager_facts"]
        self.assertEqual(manager["dnf_resolved_to"], "/usr/bin/dnf5")
        self.assertTrue(manager["dnf5_is_default"])
        self.assertEqual(inspection["required_entries"]["usr/bin/dnf"]["resolved"], "/usr/bin/dnf5")
        self.assertFalse(manager["binary_resolutions"]["usr/bin/microdnf"]["present"])

        # dnf4 stays the answer when /usr/bin/dnf points at the dnf-3 shim.
        _, _, record = self._build(self._standard_image(), "dnf4")
        manager = record["rootfs_inspection"]["package_manager_facts"]
        self.assertEqual(manager["dnf_resolved_to"], "/usr/bin/dnf-3")
        self.assertFalse(manager["dnf5_is_default"])
        self.assertEqual(record["package_manager"]["id"], "rpm-dnf")
        self.assertEqual(record["package_manager"]["command"], "dnf-3")

    # -- schema-2 declared projection --------------------------------------- #
    def test_schema_two_projection_requires_every_key(self) -> None:
        output, lock, record = self._build(self._standard_image(), "projection-missing")
        del record["rootfs_inspection"]["selinux_policy"]
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "INSPECTION_KEY_MISSING")
        self.assertEqual(caught.exception.detail, "selinux_policy")

    def test_schema_two_projection_rejects_unknown_key(self) -> None:
        output, lock, record = self._build(self._standard_image(), "projection-unknown")
        record["rootfs_inspection"]["never_inspected"] = {"value": 1}
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "INSPECTION_KEY_UNDECLARED")
        self.assertEqual(caught.exception.detail, "never_inspected")

    def test_schema_two_projection_rejects_coarse_or_altered_values(self) -> None:
        output, lock, record = self._build(self._standard_image(), "projection-coarse")
        # Declaring only the top-level key would let a lock hide the fact details.
        record["rootfs_inspection"]["rpm_database"] = {"package_count": 3}
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "INSPECTION_PROJECTION_MISMATCH")
        self.assertTrue(caught.exception.detail.startswith("rpm_database."))

        output, lock, record = self._build(self._standard_image(), "projection-value")
        record["rootfs_inspection"]["selinux_policy"]["label_count"] = 7
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "LOCK_INSPECTION_MISMATCH")
        self.assertEqual(caught.exception.detail, "selinux_policy")

    def test_schema_version_outside_the_catalog_is_rejected(self) -> None:
        output, lock, record = self._build(self._standard_image(), "schema-unknown")
        record["schema_version"] = 3
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "INSPECTION_SCHEMA_UNKNOWN")

    # -- SELinux policy readiness ------------------------------------------- #
    def _policy_inspection(self, name: str, names: set[str] | None) -> dict:
        entries = [
            ("usr", "dir"),
            ("usr/lib", "dir"),
            ("usr/lib/os-release", "file", b'NAME="Fedora Linux"\nID=fedora\nVERSION_ID=45\n'),
            ("etc", "dir"),
            ("etc/os-release", "symlink", "../usr/lib/os-release"),
            ("etc/selinux", "dir"),
            ("etc/selinux/config", "file", b"SELINUX=enforcing\nSELINUXTYPE=targeted\n"),
            ("etc/selinux/targeted", "dir"),
            ("etc/selinux/targeted/policy", "dir"),
            ("etc/selinux/targeted/policy/policy.33", "file", bytes(96)),
            ("usr/share", "dir"),
            ("usr/share/selinux", "dir"),
            ("usr/share/selinux/targeted", "dir"),
            ("usr/bin", "dir"),
            ("usr/bin/dnf", "symlink", "dnf5"),
            ("usr/bin/dnf5", "file", b"\x7fELF\x02\x01" + bytes(24)),
            ("usr/bin/rpm", "file", b"\x7fELF\x02\x01" + bytes(24)),
            ("usr/lib/sysimage", "dir"),
            ("usr/lib/sysimage/rpm", "dir"),
            ("usr/lib/sysimage/rpm/rpmdb.sqlite", "file", make_rpmdb([
                ("fedora-release", "45", "1", "noarch"),
            ])),
        ]
        archive = self._archive(f"{name}.oci.tar.xz",
                               [gzip_layer(make_layer(with_selinux_labels(entries, names)))])
        output = self.root / f"{name}.tar.gz"
        oci.write_rootfs(oci.load_image_from_archive(archive), output)
        return oci.inspect_rootfs(output)

    def test_selinux_policy_granularity_tracks_labelled_entries(self) -> None:
        unlabelled = self._policy_inspection("policy-none", set())
        policy = unlabelled["selinux_policy"]
        self.assertEqual(policy["label_count"], 0)
        self.assertEqual(policy["labeling_granularity"], "none")
        self.assertTrue(policy["config_present"])
        self.assertEqual((policy["selinux"], policy["selinux_type"]), ("enforcing", "targeted"))
        self.assertEqual(policy["policy_files"],
                         [{"path": "etc/selinux/targeted/policy/policy.33", "size_bytes": 96}])
        self.assertTrue(policy["policy_store_present"])
        self.assertFalse(policy["policy_store_path"].startswith("/"))

        partial = self._policy_inspection("policy-partial", {"usr/lib/os-release"})
        policy = partial["selinux_policy"]
        self.assertEqual(policy["label_count"], 1)
        self.assertLess(policy["label_count"], partial["regular_file_count"])
        self.assertEqual(policy["labeling_granularity"], "partial")

        full = self._policy_inspection("policy-full", None)
        policy = full["selinux_policy"]
        self.assertEqual(policy["label_count"], full["regular_file_count"])
        self.assertEqual(policy["labeling_granularity"], "full")

        # The declared policy block is exactly what the verifier recomputes.
        self.assertEqual(oci.distro_policy_facts(full), {
            "selinux_config": {"present": True, "SELINUX": "enforcing", "SELINUXTYPE": "targeted"},
            "selinux_policy_store": {
                "path": "usr/share/selinux/targeted",
                "present": True,
                "policy_files": [{"path": "etc/selinux/targeted/policy/policy.33", "size_bytes": 96}],
            },
            "label_count": full["regular_file_count"],
            "labeling_granularity": "full",
        })

    # -- metalink & schema-1 backward compatibility ------------------------- #
    def test_repo_parser_captures_metalink_and_schema_one_projection_strips_it(self) -> None:
        repo_text = (
            "[fedora]\n"
            "name=Fedora $releasever - $basearch\n"
            "metalink=https://mirrors.fedoraproject.org/metalink?repo=fedora-$releasever&arch=$basearch\n"
            "enabled=1\n"
            "gpgcheck=1\n"
            "repo_gpgcheck=0\n"
            "gpgkey=file:///usr/share/pki/rpm-gpg/RPM-GPG-KEY-fedora-$releasever-$basearch\n\n"
            "[local]\n"
            "baseurl=https://example.invalid/repo/\n"
            "enabled=0\n"
        )
        parsed = oci._parse_repo_file(repo_text, "usr/share/dnf5/repos.d/fedora.repo")
        self.assertEqual(parsed[0]["metalink"], [
            "https://mirrors.fedoraproject.org/metalink?repo=fedora-$releasever&arch=$basearch"
        ])
        self.assertEqual(parsed[1]["metalink"], [])

        # Schema-1 locks (AlmaLinux/Rocky 9.9) predate metalink; verify a schema-1 lock
        # built without metalink still passes verifier.verify() and matches their pinned hashes.
        output, lock, record = self._build(self._standard_image(), "schema1-metalink")
        inspection = record["rootfs_inspection"]
        repos_v1 = [
            {key: value for key, value in repo.items() if key != "metalink"}
            for repo in inspection["repositories"]
        ]
        manifest_v1 = oci.sha256_bytes(
            json.dumps(repos_v1, sort_keys=True, separators=(",", ":")).encode("utf-8")
        )
        inspection_v1 = {
            key: value for key, value in inspection.items()
            if key in verifier.INSPECTION_KEYS_V1
        }
        inspection_v1["rpm_database"] = {
            key: value for key, value in inspection_v1["rpm_database"].items()
            if key != "database_path"
        }
        inspection_v1["repositories"] = repos_v1
        inspection_v1["repository_manifest_sha256"] = manifest_v1
        record_v1 = dict(record, schema_version=1, rootfs_inspection=inspection_v1)
        record_v1.pop("distro_policy", None)
        builder._write_lock(lock, record_v1)

        summary = verifier.verify(output, lock)
        self.assertEqual(summary["schema_version"], 1)

        # Also check the real checked-in AlmaLinux & Rocky 9.9 schema-1 locks.
        distro_dir = Path(__file__).resolve().parent
        for lock_name in (
            "almalinux-9.9-uml-arm64-rootfs.lock.json",
            "rocky-9.9-uml-arm64-rootfs.lock.json",
        ):
            checked_in = json.loads((distro_dir / lock_name).read_text(encoding="utf-8"))
            verifier._check_source(checked_in["source"])
            synthetic_v2 = dict(checked_in["rootfs_inspection"])
            synthetic_v2["repositories"] = [
                dict(repo, metalink=[]) for repo in checked_in["rootfs_inspection"]["repositories"]
            ]
            synthetic_v2["repository_manifest_sha256"] = oci.sha256_bytes(
                json.dumps(synthetic_v2["repositories"], sort_keys=True, separators=(",", ":")).encode("utf-8")
            )
            synthetic_v2["rpm_database"] = dict(
                checked_in["rootfs_inspection"]["rpm_database"],
                database_path="var/lib/rpm/rpmdb.sqlite",
            )
            verifier._verify_inspection(checked_in["rootfs_inspection"], synthetic_v2, schema_version=1)

    # -- rootfs-tar loading and deterministic re-emission ------------------- #
    def test_load_and_reemit_rootfs_tar_normalizes_root_pax_and_rejects_traversal(self) -> None:
        with self.assertRaises(oci.OciError) as caught:
            oci.load_rootfs_tar(self.root / "missing.tar.gz")
        self.assertEqual(caught.exception.reason, "ROOTFS_TAR_MISSING")

        source = self.root / "upstream-rootfs.tar.gz"
        with tarfile.open(source, mode="w:gz", format=tarfile.PAX_FORMAT) as archive:
            archive.addfile(_tarinfo("./", "dir"))
            archive.addfile(_tarinfo(".", "dir"))
            archive.addfile(_tarinfo("./etc", "dir"))
            info = _tarinfo("./etc/labeled", "file", size=5, mode=0o644)
            info.pax_headers = {
                "path": "./etc/labeled",
                SELINUX_XATTR: "system_u:object_r:etc_t:s0",
            }
            archive.addfile(info, io.BytesIO(b"hello"))
            hardlink = _tarinfo("./etc/labeled-link", "hardlink", linkname="./etc/labeled")
            hardlink.pax_headers = {
                "path": "./etc/labeled-link",
                "linkpath": "./etc/labeled",
            }
            archive.addfile(hardlink)

        loaded = oci.load_rootfs_tar(source)
        self.assertEqual(loaded.source_kind, "rootfs-tar")
        self.assertEqual(loaded.reference, source.name)
        self.assertEqual(loaded.archive_sha256, _sha256(source.read_bytes()))
        self.assertEqual(loaded.archive_size_bytes, source.stat().st_size)

        output = self.root / "reemitted.tar.gz"
        stats = oci.reemit_rootfs_tar(source, output)
        self.assertEqual(stats["entry_count"], 3)
        with tarfile.open(output, mode="r:gz") as restored:
            members = {member.name: member for member in restored}
        self.assertEqual(set(members), {"etc", "etc/labeled", "etc/labeled-link"})
        self.assertEqual(members["etc/labeled"].pax_headers.get(SELINUX_XATTR), "system_u:object_r:etc_t:s0")
        self.assertNotIn("path", members["etc/labeled"].pax_headers)
        self.assertEqual(members["etc/labeled-link"].linkname, "etc/labeled")
        self.assertNotIn("linkpath", members["etc/labeled-link"].pax_headers)

        # Hardlink traversal containing /../ must be rejected fail-closed.
        bad_hardlink = self.root / "bad-hardlink.tar.gz"
        with tarfile.open(bad_hardlink, mode="w:gz", format=tarfile.PAX_FORMAT) as archive:
            archive.addfile(_tarinfo("etc/escape", "hardlink", linkname="etc/../outside"))
        with self.assertRaises(oci.OciError) as caught:
            oci.reemit_rootfs_tar(bad_hardlink, self.root / "bad-out.tar.gz")
        self.assertEqual(caught.exception.reason, "ROOTFS_TAR_PATH_INVALID")

    # -- clearsigned checksum verification ---------------------------------- #
    def test_checksum_entry_and_clearsigned_verification_uses_decrypt_and_validsig(self) -> None:
        archive = self.root / "Fedora-WSL-Base-45-1.4.aarch64.wsl"
        archive.write_bytes(b"fedora-wsl-payload")
        digest = _sha256(archive.read_bytes())
        size = archive.stat().st_size

        plaintext = f"# {archive.name}: {size} bytes\nSHA256 ({archive.name}) = {digest.upper()}\n"
        self.assertEqual(oci.checksum_entry(plaintext, archive.name), (digest, size))
        self.assertEqual(oci.checksum_entry(f"SHA256 ({archive.name}) = {digest}\n", archive.name), (digest, None))
        with self.assertRaises(oci.OciError) as caught:
            oci.checksum_entry(plaintext, "other.wsl")
        self.assertEqual(caught.exception.reason, "CHECKSUM_ENTRY_MISSING")

        checksum = self.root / "CHECKSUM"
        release_key = self.root / "release.key"
        release_key.write_bytes(FEDORA_GPG_KEY)
        fingerprint = "4F50A6114CD5C6976A7F1179655A4B02F577861E"

        checksum.write_text(plaintext, encoding="utf-8")
        with self.assertRaises(oci.OciError) as caught:
            oci.verify_clearsigned_checksum(archive, checksum, release_key, expected_fingerprint=fingerprint)
        self.assertEqual(caught.exception.reason, "CHECKSUM_NOT_CLEARSIGNED")

        checksum.write_text(
            f"{oci.CLEARSIGNED_BANNER}\nHash: SHA256\n\n{plaintext}\n"
            "-----BEGIN PGP SIGNATURE-----\nfake\n-----END PGP SIGNATURE-----\n",
            encoding="utf-8",
        )
        invoked_commands: list[list[str]] = []
        key_id_16 = fingerprint[-16:]
        valid_stderr = (
            f"[GNUPG:] GOODSIG {key_id_16} Fedora (45)\n"
            f"[GNUPG:] VALIDSIG {fingerprint} 2026-10-31 1793404800 0 4 0 1 8 00 {fingerprint}\n"
        )

        def fake_run(cmd, **kwargs):
            invoked_commands.append(list(cmd))
            if "--import" in cmd:
                return subprocess.CompletedProcess(cmd, 0, stdout=b"", stderr=b"")
            return subprocess.CompletedProcess(cmd, 0, stdout=plaintext, stderr=valid_stderr)

        with mock.patch.object(oci, "_gpg_binary", return_value="gpg"), \
                mock.patch.object(oci.subprocess, "run", side_effect=fake_run):
            result = oci.verify_clearsigned_checksum(
                archive, checksum, release_key, expected_fingerprint=fingerprint
            )

        self.assertTrue(result["verified"])
        self.assertEqual(result["format"], "clearsigned")
        self.assertEqual(result["primary_fingerprint"], fingerprint)
        self.assertEqual(result["archive_sha256"], digest)
        self.assertEqual(result["archive_size_bytes"], size)
        decrypt_cmd = invoked_commands[-1]
        self.assertIn("--decrypt", decrypt_cmd)
        self.assertNotIn("--verify", decrypt_cmd)
        self.assertIn("--status-fd", decrypt_cmd)
        self.assertEqual(decrypt_cmd[decrypt_cmd.index("--status-fd") + 1], "2")

        # Missing VALIDSIG must be rejected even if GOODSIG is present.
        def missing_validsig(cmd, **kwargs):
            if "--import" in cmd:
                return subprocess.CompletedProcess(cmd, 0, stdout=b"", stderr=b"")
            return subprocess.CompletedProcess(
                cmd, 0, stdout=plaintext, stderr=f"[GNUPG:] GOODSIG {key_id_16} Fedora (45)\n"
            )

        with mock.patch.object(oci, "_gpg_binary", return_value="gpg"), \
                mock.patch.object(oci.subprocess, "run", side_effect=missing_validsig):
            with self.assertRaises(oci.OciError) as caught:
                oci.verify_clearsigned_checksum(
                    archive, checksum, release_key, expected_fingerprint=fingerprint
                )
        self.assertEqual(caught.exception.reason, "CHECKSUM_SIGNATURE_INVALID")

        # Mismatched primary fingerprint must be rejected.
        with mock.patch.object(oci, "_gpg_binary", return_value="gpg"), \
                mock.patch.object(oci.subprocess, "run", side_effect=fake_run):
            with self.assertRaises(oci.OciError) as caught:
                oci.verify_clearsigned_checksum(
                    archive, checksum, release_key, expected_fingerprint="0" * 40
                )
        self.assertEqual(caught.exception.reason, "RELEASE_SIGNER_MISMATCH")

    @unittest.skipUnless(shutil.which("gpg"), "requires GnuPG")
    def test_clearsigned_checksum_real_gpg_verifies_and_rejects_tampering(self) -> None:
        archive = self.root / "Fedora-WSL-Base-45-1.4.aarch64.wsl"
        archive.write_bytes(b"real-gpg-clearsigned-fixture")
        digest = _sha256(archive.read_bytes())
        size = archive.stat().st_size
        raw_checksum = self.root / "RAW-CHECKSUM"
        raw_checksum.write_text(
            f"# {archive.name}: {size} bytes\nSHA256 ({archive.name}) = {digest}\n",
            encoding="utf-8",
        )
        signed_checksum = self.root / "CHECKSUM"
        release_key = self.root / "release-key.asc"
        home = self.root / "clearsign-home"
        home.mkdir(mode=0o700)
        gpg = ["gpg", "--no-options", "--homedir", ".", "--batch", "--no-tty"]
        subprocess.run(
            gpg + ["--pinentry-mode", "loopback", "--passphrase", "", "--quick-generate-key",
                   "Fedora fixture", "ed25519", "sign", "0"],
            cwd=home, capture_output=True, check=True,
        )
        subprocess.run(
            gpg + ["--clearsign", "-o", str(signed_checksum), str(raw_checksum)],
            cwd=home, capture_output=True, check=True,
        )
        release_key.write_bytes(
            subprocess.run(gpg + ["--armor", "--export"], cwd=home, capture_output=True, check=True).stdout
        )
        fingerprint, = oci.key_fingerprints(release_key.read_bytes(), release_key.name)["primary_fingerprints"]

        result = oci.verify_clearsigned_checksum(
            archive, signed_checksum, release_key, expected_fingerprint=fingerprint
        )
        self.assertTrue(result["verified"])
        self.assertEqual(result["format"], "clearsigned")
        self.assertEqual(result["primary_fingerprint"], fingerprint)

        signed_checksum.write_text(
            signed_checksum.read_text(encoding="utf-8").replace(digest, "0" * 64),
            encoding="utf-8",
        )
        with self.assertRaises(oci.OciError) as caught:
            oci.verify_clearsigned_checksum(
                archive, signed_checksum, release_key, expected_fingerprint=fingerprint
            )
        self.assertEqual(caught.exception.reason, "CHECKSUM_SIGNATURE_INVALID")

    # -- RegistryBlobStore auth challenge and 401 handling ------------------ #
    def test_registry_challenge_parsing_and_non_bearer_401_does_not_retry(self) -> None:
        self.assertEqual(
            oci.RegistryBlobStore._parse_challenge(
                'Bearer realm="https://auth.example/token",service="quay.io",scope="repository:org/app:pull"'
            ),
            {
                "realm": "https://auth.example/token",
                "service": "quay.io",
                "scope": "repository:org/app:pull",
            },
        )
        self.assertIsNone(oci.RegistryBlobStore._parse_challenge('Basic realm="registry"'))
        self.assertIsNone(oci.RegistryBlobStore._parse_challenge("Bearer"))
        self.assertIsNone(oci.RegistryBlobStore._parse_challenge(None))

        store = oci.RegistryBlobStore("registry.example", "org/app", self.root / "cache")
        for header in ({}, {"WWW-Authenticate": 'Basic realm="registry"'}):
            calls = 0

            def fake_urlopen(req, timeout=0):
                nonlocal calls
                calls += 1
                raise oci.urllib.error.HTTPError(
                    req.full_url, 401, "Unauthorized", hdrs=header, fp=None
                )

            with mock.patch.object(oci.urllib.request, "urlopen", side_effect=fake_urlopen):
                with self.assertRaises(oci.OciError) as caught:
                    store._request("manifests/latest", "application/json")
            self.assertEqual(caught.exception.reason, "REGISTRY_REQUEST_FAILED")
            self.assertEqual(calls, 1)

    # -- rootfs-tar source checks, boolean rejection, and dnf5 config_path -- #
    def test_check_source_rootfs_tar_pass_and_mismatch_cases(self) -> None:
        valid_sha = "a" * 64
        valid_fpr = "4F50A6114CD5C6976A7F1179655A4B02F577861E"
        base_source = {
            "kind": "rootfs-tar",
            "reference": "Fedora-WSL-Base-45-1.4.aarch64.wsl",
            "archive_sha256": valid_sha,
            "archive_size_bytes": 12345,
            "rootfs_type": "archive",
            "release_signing": {
                "verified": True,
                "format": "clearsigned",
                "primary_fingerprint": valid_fpr,
                "archive_sha256": valid_sha,
                "archive_size_bytes": 12345,
            },
        }
        verifier._check_source(base_source)
        verifier._check_source({
            **base_source,
            "release_signing": {**base_source["release_signing"], "format": "detached"},
        })

        bad_cases = [
            ({**base_source, "rootfs_type": "layers"}, "LOCK_SOURCE_ROOTFS_TYPE_INVALID"),
            ({**base_source, "archive_sha256": "not-a-sha"}, "LOCK_SOURCE_ARCHIVE_DIGEST_INVALID"),
            ({**base_source, "archive_size_bytes": 0}, "LOCK_SOURCE_ARCHIVE_SIZE_INVALID"),
            ({**base_source, "archive_size_bytes": True}, "LOCK_SOURCE_ARCHIVE_SIZE_INVALID"),
            (
                {**base_source, "release_signing": {**base_source["release_signing"], "format": "unknown"}},
                "LOCK_SOURCE_SIGNING_MISSING",
            ),
            (
                {**base_source, "release_signing": {**base_source["release_signing"], "archive_sha256": "b" * 64}},
                "LOCK_SOURCE_SIGNING_MISMATCH",
            ),
            (
                {**base_source, "release_signing": {**base_source["release_signing"], "archive_size_bytes": 99}},
                "LOCK_SOURCE_SIGNING_MISMATCH",
            ),
            (
                {**base_source, "release_signing": {**base_source["release_signing"], "primary_fingerprint": "BAD"}},
                "LOCK_SOURCE_SIGNER_INVALID",
            ),
        ]
        for broken, expected_reason in bad_cases:
            with self.assertRaises(oci.OciError) as caught:
                verifier._check_source(broken)
            self.assertEqual(caught.exception.reason, expected_reason)

    def test_verifier_rejects_boolean_for_schema_version_and_size_bytes(self) -> None:
        output, lock, record = self._build(self._standard_image(), "bool-schema")
        record["schema_version"] = True
        builder._write_lock(lock, record)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, lock)
        self.assertEqual(caught.exception.reason, "INSPECTION_SCHEMA_UNKNOWN")

        _, _, oci_record = self._build(self._standard_image(), "bool-sizes")
        bad_config_size = dict(oci_record["source"], config_size_bytes=True)
        with self.assertRaises(oci.OciError) as caught:
            verifier._check_source(bad_config_size)
        self.assertEqual(caught.exception.reason, "LOCK_SOURCE_CONFIG_SIZE_INVALID")

        bad_layer_size = dict(
            oci_record["source"],
            layers=[dict(oci_record["source"]["layers"][0], size_bytes=True), *oci_record["source"]["layers"][1:]],
        )
        with self.assertRaises(oci.OciError) as caught:
            verifier._check_source(bad_layer_size)
        self.assertEqual(caught.exception.reason, "LOCK_SOURCE_LAYER_SIZE_INVALID")

    def test_build_lock_derives_dnf5_config_path_from_repo_locations(self) -> None:
        dnf5_entries = [
            entry for entry in fedora_entries()
            if entry[0] not in {"etc/yum.repos.d", "etc/yum.repos.d/fedora.repo"}
        ] + [
            ("usr/share/dnf5", "dir"),
            ("usr/share/dnf5/repos.d", "dir"),
            ("usr/share/dnf5/repos.d/fedora.repo", "file", (
                b"[fedora]\nname=Fedora $releasever - $basearch\n"
                b"metalink=https://mirrors.fedoraproject.org/metalink?repo=fedora-$releasever&arch=$basearch\n"
                b"enabled=1\ngpgcheck=1\ngpgkey=file:///usr/share/pki/rpm-gpg/RPM-GPG-KEY-fedora-45-primary\n"
            )),
        ]
        archive = self._archive(
            "fedora-dnf5-repos.oci.tar.xz",
            [gzip_layer(make_layer(with_selinux_labels(dnf5_entries)))],
        )
        with mock.patch.object(oci, "key_fingerprints", self._stub_key_fingerprints):
            _, _, record = self._build(archive, "fedora-dnf5-repos")
        self.assertEqual(record["package_manager"]["config_path"], "/usr/share/dnf5/repos.d")

        _, _, rocky_record = self._build(self._standard_image(), "rocky-yum-repos")
        self.assertEqual(rocky_record["package_manager"]["config_path"], "/etc/yum.repos.d")

    # -- unconverted disk image rejection ----------------------------------- #
    def test_unconverted_disk_images_are_rejected_fail_closed(self) -> None:
        # 1. Suffix-based rejection across public entry points.
        for name in (
            "openSUSE-Leap-16.1.raw",
            "openSUSE-Leap-16.1.raw.xz",
            "openSUSE-Leap-16.1.qcow2",
            "openSUSE-Leap-16.1.iso",
            "disk.img",
            "disk.vmdk",
            "disk.vhdx",
        ):
            disk = self.root / name
            disk.write_bytes(b"not a rootfs")
            for call in (
                lambda p=disk: oci.load_rootfs_tar(p),
                lambda p=disk: oci.load_image_from_archive(p),
                lambda p=disk: oci.reemit_rootfs_tar(p, self.root / "out.tar.gz"),
                lambda p=disk: oci.inspect_rootfs(p),
            ):
                with self.assertRaises(oci.OciError) as caught:
                    call()
                self.assertEqual(caught.exception.reason, "UNCONVERTED_DISK_IMAGE", name)

        # 2. Magic-byte rejection even when renamed to .tar.gz.
        qcow2_disguised = self.root / "disguised-qcow2.tar.gz"
        qcow2_disguised.write_bytes(b"QFI\xfb" + bytes(512))
        with self.assertRaises(oci.OciError) as caught:
            oci.load_rootfs_tar(qcow2_disguised)
        self.assertEqual(caught.exception.reason, "UNCONVERTED_DISK_IMAGE")

        gpt_disguised = self.root / "disguised-gpt.tar.gz"
        gpt_disguised.write_bytes(bytes(512) + b"EFI PART" + bytes(512))
        with self.assertRaises(oci.OciError) as caught:
            oci.load_rootfs_tar(gpt_disguised)
        self.assertEqual(caught.exception.reason, "UNCONVERTED_DISK_IMAGE")

        mbr_disguised = self.root / "disguised-mbr.tar.gz"
        mbr_disguised.write_bytes(bytes(510) + b"\x55\xaa" + bytes(512))
        with self.assertRaises(oci.OciError) as caught:
            oci.load_rootfs_tar(mbr_disguised)
        self.assertEqual(caught.exception.reason, "UNCONVERTED_DISK_IMAGE")

        iso_disguised = self.root / "disguised-iso.tar.gz"
        iso_disguised.write_bytes(bytes(0x8001) + b"CD001" + bytes(64))
        with self.assertRaises(oci.OciError) as caught:
            oci.load_rootfs_tar(iso_disguised)
        self.assertEqual(caught.exception.reason, "UNCONVERTED_DISK_IMAGE")

        # 3. Tar archive wrapping a raw disk image (no rpmdb) is rejected by inspect_rootfs.
        wrapped = self.root / "wrapped-disk.tar.gz"
        with tarfile.open(wrapped, mode="w:gz", format=tarfile.PAX_FORMAT) as archive:
            payload = b"raw-disk-bytes"
            archive.addfile(_tarinfo("disk.raw", "file", size=len(payload)), io.BytesIO(payload))
        with self.assertRaises(oci.OciError) as caught:
            oci.inspect_rootfs(wrapped)
        self.assertEqual(caught.exception.reason, "UNCONVERTED_DISK_IMAGE")

    @unittest.skipUnless(shutil.which("gpg"), "requires GnuPG")
    def test_tar_xz_reemit_and_gnu_sha256sum_detached_checksum_verification(self) -> None:
        source_xz = self.root / "opensuse-fixture.tar.xz"
        with tarfile.open(source_xz, mode="w:xz", format=tarfile.PAX_FORMAT) as archive:
            archive.addfile(_tarinfo("./etc", "dir"))
            archive.addfile(_tarinfo("./etc/hello.txt", "file", size=6, mode=0o644), io.BytesIO(b"hello\n"))

        first = self.root / "from-xz-1.tar.gz"
        second = self.root / "from-xz-2.tar.gz"
        stats = oci.reemit_rootfs_tar(source_xz, first)
        oci.reemit_rootfs_tar(source_xz, second)
        self.assertEqual(stats["entry_count"], 2)
        self.assertEqual(first.read_bytes(), second.read_bytes())
        self.assertEqual(oci._gzip_member_count(first), 1)
        self.assertEqual(set(self._read_tar(first)), {"etc", "etc/hello.txt"})

        digest = _sha256(source_xz.read_bytes())
        self.assertEqual(oci.checksum_entry(f"{digest}  {source_xz.name}\n", source_xz.name), (digest, None))
        self.assertEqual(oci.checksum_entry(f"{digest.upper()} *{source_xz.name}\n", source_xz.name), (digest, None))

        checksum = self.root / f"{source_xz.name}.sha256"
        checksum.write_text(f"{digest}  {source_xz.name}\n", encoding="utf-8")
        signature = self.root / f"{source_xz.name}.sha256.asc"
        release_key = self.root / "opensuse-test-key.asc"
        home = self.root / "opensuse-gpg-home"
        home.mkdir(mode=0o700)
        gpg = ["gpg", "--no-options", "--homedir", ".", "--batch", "--no-tty"]
        subprocess.run(
            gpg + ["--pinentry-mode", "loopback", "--passphrase", "", "--quick-generate-key",
                   "openSUSE fixture", "ed25519", "sign", "0"],
            cwd=home, capture_output=True, check=True,
        )
        subprocess.run(
            gpg + ["--armor", "--detach-sign", "-o", str(signature), str(checksum)],
            cwd=home, capture_output=True, check=True,
        )
        release_key.write_bytes(
            subprocess.run(gpg + ["--armor", "--export"], cwd=home, capture_output=True, check=True).stdout
        )
        fingerprint, = oci.key_fingerprints(release_key.read_bytes(), release_key.name)["primary_fingerprints"]

        signing = oci.verify_detached_checksum(
            source_xz, checksum, signature, release_key, expected_fingerprint=fingerprint
        )
        self.assertTrue(signing["verified"])
        self.assertEqual(signing["format"], "detached")
        self.assertEqual(signing["primary_fingerprint"], fingerprint)
        self.assertEqual(signing["archive_sha256"], digest)
        self.assertEqual(signing["archive_size_bytes"], source_xz.stat().st_size)

    # -- openSUSE Leap 16.1 / ndb / v3 signatures / zypper ------------------ #
    def test_pgp_v3_signature_and_rpm_ndb_database_parsing(self) -> None:
        key_id = bytes.fromhex("35A2F86E 29B700A4")
        self.assertEqual(oci.pgp_signature_issuer(v3_signature_packet(key_id)), key_id.hex().upper())

        ndb_bytes = make_rpm_ndb([
            signed_rpm_blob("openSUSE-release", "16.1", "lp161.1.1", "aarch64", key_id, v3=True),
            rpm_blob("zypper", "1.14.90", "lp161.1.1", "aarch64"),
        ])
        ndb_path = self.root / "Packages.db"
        ndb_path.write_bytes(ndb_bytes)

        record = oci._read_rpm_database(ndb_path)
        self.assertEqual(record["package_count"], 2)
        self.assertEqual(record["signed_package_count"], 1)
        self.assertEqual(record["unsigned_package_count"], 1)
        self.assertEqual(record["signature_key_ids"], ["29b700a4"])
        self.assertEqual(record["architecture_counts"], {"aarch64": 2})

    @unittest.skipUnless(shutil.which("gpg"), "requires GnuPG")
    def test_opensuse_leap_161_ndb_zypper_detached_signing_end_to_end(self) -> None:
        key_id = bytes.fromhex("35A2F86E 29B700A4")
        home = self.root / "leap-gpg-home"
        home.mkdir(mode=0o700)
        gpg = ["gpg", "--no-options", "--homedir", ".", "--batch", "--no-tty"]
        subprocess.run(
            gpg + ["--pinentry-mode", "loopback", "--passphrase", "", "--quick-generate-key",
                   "openSUSE Leap fixture", "ed25519", "sign", "0"],
            cwd=home, capture_output=True, check=True,
        )
        exported_key = subprocess.run(
            gpg + ["--armor", "--export"], cwd=home, capture_output=True, check=True
        ).stdout
        release_key = self.root / "opensuse-leap-16.1-signing.key"
        release_key.write_bytes(exported_key)
        fingerprint, = oci.key_fingerprints(exported_key, release_key.name)["primary_fingerprints"]

        entries = [
            ("usr", "dir"),
            ("usr/lib", "dir"),
            ("usr/lib/os-release", "file", (
                b'NAME="openSUSE Leap"\nVERSION="16.1"\nID="opensuse-leap"\n'
                b'VERSION_ID="16.1"\nPRETTY_NAME="openSUSE Leap 16.1"\n'
            )),
            ("etc", "dir"),
            ("etc/os-release", "symlink", "../usr/lib/os-release"),
            ("etc/zypp", "dir"),
            ("etc/zypp/repos.d", "dir"),
            ("etc/zypp/repos.d/openSUSE:repo-oss.repo", "file", (
                b"[openSUSE:repo-oss]\nname=repo-oss\nenabled=1\n"
                b"baseurl=http://cdn.opensuse.org/distribution/leap/16.1/repo/oss/$basearch\n"
                b"gpgkey=http://cdn.opensuse.org/distribution/leap/16.1/repo/oss/$basearch/repodata/repomd.xml.key\n"
            )),
            ("etc/zypp/repos.d/openSUSE:repo-non-oss.repo", "file", (
                b"[openSUSE:repo-non-oss]\nname=repo-non-oss\nenabled=0\n"
                b"baseurl=http://cdn.opensuse.org/distribution/leap/16.1/repo/non-oss/$basearch\n"
            )),
            ("sbin", "symlink", "usr/sbin"),
            ("usr/sbin", "dir"),
            ("usr/sbin/init", "symlink", "../lib/systemd/systemd"),
            ("usr/lib/systemd", "dir"),
            ("usr/lib/systemd/systemd", "file", ARM64_ELF, {"mode": 0o755}),
            ("usr/bin", "dir"),
            ("usr/bin/zypper", "file", ARM64_ELF, {"mode": 0o755}),
            ("usr/bin/rpm", "file", ARM64_ELF, {"mode": 0o755}),
            ("usr/lib/rpm", "dir"),
            ("usr/lib/rpm/gnupg", "dir"),
            ("usr/lib/rpm/gnupg/keys", "dir"),
            ("usr/lib/rpm/gnupg/keys/gpg-pubkey-29b700a4-6a17fa38.asc", "file", exported_key),
            ("usr/lib/sysimage", "dir"),
            ("usr/lib/sysimage/rpm", "dir"),
            ("usr/lib/sysimage/rpm/Packages.db", "file", make_rpm_ndb([
                signed_rpm_blob("openSUSE-release", "16.1", "lp161.1.1", "aarch64", key_id, v3=True),
                signed_rpm_blob("zypper", "1.14.90", "lp161.1.1", "aarch64", key_id, v3=True),
                signed_rpm_blob("systemd", "257", "lp161.1.1", "aarch64", key_id, v3=True),
            ])),
        ]
        source_xz = self.root / "opensuse-leap-image.aarch64-1.0.0-networkd-Build3.29.tar.xz"
        with tarfile.open(source_xz, mode="w:xz", format=tarfile.PAX_FORMAT) as archive:
            with tarfile.open(fileobj=io.BytesIO(make_layer(entries)), mode="r:") as src:
                for member in src:
                    stream = src.extractfile(member) if member.isfile() else None
                    archive.addfile(member, stream)

        checksum = self.root / f"{source_xz.name}.sha256"
        checksum.write_text(f"{_sha256(source_xz.read_bytes())}  {source_xz.name}\n", encoding="utf-8")
        signature = self.root / f"{source_xz.name}.sha256.asc"
        subprocess.run(
            gpg + ["--armor", "--detach-sign", "-o", str(signature), str(checksum)],
            cwd=home, capture_output=True, check=True,
        )

        signing = oci.verify_detached_checksum(
            source_xz, checksum, signature, release_key, expected_fingerprint=fingerprint
        )
        image = oci.load_rootfs_tar(source_xz)
        output = self.root / "openSUSE-Leap-16.1-Build3.29-aarch64-uml-rootfs.tar.gz"
        oci.reemit_rootfs_tar(source_xz, output)
        inspection = oci.inspect_rootfs(output)
        record = builder.build_lock(image, output, inspection, signing, verified_on="2026-12-02")
        lock = self.root / "opensuse-leap-16.1-uml-arm64-rootfs.lock.json"
        builder._write_lock(lock, record)

        self.assertEqual(record["distro_id"], "opensuse")
        self.assertEqual(record["version"], "16.1")
        self.assertEqual(record["first_verified_on"], "2026-12-02")
        self.assertEqual(record["package_manager"]["id"], "rpm-zypper")
        self.assertEqual(record["package_manager"]["command"], "zypper")
        self.assertEqual(record["package_manager"]["resolved_path"], "/usr/bin/zypper")
        self.assertEqual(record["package_manager"]["config_path"], "/etc/zypp/repos.d")
        self.assertEqual(record["package_manager"]["enabled_repository_ids"], ["openSUSE:repo-oss"])
        self.assertIn("usr/bin/zypper", record["rootfs_inspection"]["required_entries"])
        self.assertNotIn("usr/bin/dnf", record["rootfs_inspection"]["required_entries"])
        self.assertEqual(
            record["rootfs_inspection"]["rpm_database"]["database_path"],
            "usr/lib/sysimage/rpm/Packages.db",
        )
        self.assertEqual(record["rootfs_inspection"]["rpm_database"]["signature_key_ids"], ["29b700a4"])
        self.assertEqual(
            [key["name"] for key in record["rootfs_inspection"]["gpg_keys"]],
            ["usr/lib/rpm/gnupg/keys/gpg-pubkey-29b700a4-6a17fa38.asc"],
        )

        summary = verifier.verify(output, lock)
        self.assertEqual(summary["distro_id"], "opensuse")
        self.assertEqual(summary["version"], "16.1")
        self.assertEqual(summary["package_count"], 3)
        rendered = verifier._render(summary)
        self.assertIn("zypper_resolved_to=/usr/bin/zypper", rendered)
        self.assertNotIn("dnf_resolved_to=None", rendered)

        # Negative check: tampering package_manager.id fails closed.
        tampered = json.loads(lock.read_text(encoding="utf-8"))
        tampered["package_manager"]["id"] = "rpm-dnf5"
        tampered_lock = self.root / "tampered-opensuse.lock.json"
        builder._write_lock(tampered_lock, tampered)
        with self.assertRaises(oci.OciError) as caught:
            verifier.verify(output, tampered_lock)
        self.assertEqual(caught.exception.reason, "PACKAGE_MANAGER_ID_MISMATCH")


if __name__ == "__main__":
    unittest.main()
