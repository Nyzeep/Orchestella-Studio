"""Turn an OCI container base image into a deterministic UML rootfs tar.gz.

Two input shapes are supported and normalised onto one model:

* ``oci-archive`` -- an OCI image layout on disk (``index.json``, ``oci-layout``,
  ``blobs/sha256/*``), either plain tar or tar.xz/tar.gz.
* ``registry`` -- a registry reference reached through the anonymous pull token,
  resolving tag -> index -> platform manifest -> config -> layers.

Every layer is checked against the manifest (byte count and SHA-256 of the
compressed blob) and against ``config.rootfs.diff_ids`` (SHA-256 of the
uncompressed tar stream).  Layers are merged following the OCI 1.1.1 whiteout
rules and re-emitted in PAX format with the original per-entry metadata so the
result can be untarred straight into a rootfs.  Failures raise :class:`OciError`
with a stable ``reason`` token.
"""

from __future__ import annotations

import gzip
import hashlib
import io
import json
import os
import re
import shutil
import sqlite3
import struct
import subprocess
import tarfile
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zlib
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import BinaryIO

OCI_INDEX_MEDIA = "application/vnd.oci.image.index.v1+json"
DOCKER_INDEX_MEDIA = "application/vnd.docker.distribution.manifest.list.v2+json"
OCI_MANIFEST_MEDIA = "application/vnd.oci.image.manifest.v1+json"
DOCKER_MANIFEST_MEDIA = "application/vnd.docker.distribution.manifest.v2+json"
OCI_CONFIG_MEDIA = "application/vnd.oci.image.config.v1+json"
DOCKER_CONFIG_MEDIA = "application/vnd.docker.container.image.v1+json"
GZIP_LAYER_MEDIA = frozenset({
    "application/vnd.oci.image.layer.v1.tar+gzip",
    "application/vnd.docker.image.rootfs.diff.tar.gzip",
})
PLAIN_LAYER_MEDIA = frozenset({"application/vnd.oci.image.layer.v1.tar"})

INDEX_MEDIA_TYPES = frozenset({OCI_INDEX_MEDIA, DOCKER_INDEX_MEDIA})
MANIFEST_MEDIA_TYPES = frozenset({OCI_MANIFEST_MEDIA, DOCKER_MANIFEST_MEDIA})
CONFIG_MEDIA_TYPES = frozenset({OCI_CONFIG_MEDIA, DOCKER_CONFIG_MEDIA})

TARGET_ARCHITECTURE = "arm64"
TARGET_OS = "linux"
GZIP_COMPRESSLEVEL = 6
WHITEOUT_PREFIX = ".wh."
OPAQUE_MARKER = ".wh..wh..opq"
MAX_METADATA_BYTES = 8 * 1024 * 1024

# RPM moved its database out of /var/lib/rpm in Fedora 41+ and openSUSE Leap 16.1
# (which uses the RPM ndb backend at Packages.db); Alma/Rocky 9 still use /var/lib/rpm.
RPMDB_ENTRY_PATHS = (
    "usr/lib/sysimage/rpm/rpmdb.sqlite",
    "usr/lib/sysimage/rpm/Packages.db",
    "var/lib/rpm/rpmdb.sqlite",
)

# Repository definition directories the package managers actually read. dnf4 and
# dnf5 both use /etc/yum.repos.d; dnf5 adds /usr/share/dnf5/repos.d; zypper uses
# /etc/zypp/repos.d.
REPO_DIRECTORIES = ("etc/yum.repos.d/", "usr/share/dnf5/repos.d/", "etc/zypp/repos.d/")

# dnf5 (Fedora 41+) still exports ``/usr/bin/dnf`` as a symlink; the three paths
# below are the only entry points the pinned catalog installs.
PACKAGE_MANAGER_PATHS = ("usr/bin/dnf", "usr/bin/dnf5", "usr/bin/microdnf")
SELINUX_POLICY_STORE = "usr/share/selinux/targeted"

# PAX records that tarfile regenerates from TarInfo fields; replaying the stale
# copies would duplicate or contradict the freshly written values.
_MANAGED_PAX_KEYS = frozenset({"path", "linkpath", "size", "mtime", "uid", "gid", "uname", "gname"})

_RPM_HEADER_MAGIC = b"\x8e\xad\xe8\x01"
_DISK_IMAGE_SUFFIXES = (
    ".raw",
    ".raw.xz",
    ".raw.gz",
    ".qcow2",
    ".qcow2.xz",
    ".qcow2.gz",
    ".iso",
    ".img",
    ".vmdk",
    ".vhd",
    ".vhdx",
)


class OciError(RuntimeError):
    """Fail-closed OCI/rootfs error carrying a stable machine-readable reason."""

    def __init__(self, reason: str, detail: str = "") -> None:
        self.reason = reason
        self.detail = detail
        super().__init__(f"{reason}: {detail}" if detail else reason)


def reject_unconverted_disk_image(path: Path) -> None:
    """Fail closed if ``path`` looks like a raw/virtual disk image rather than a rootfs tar."""
    lower = path.name.lower()
    for suffix in _DISK_IMAGE_SUFFIXES:
        if lower.endswith(suffix):
            raise OciError("UNCONVERTED_DISK_IMAGE", f"{path.name}: disk image suffix {suffix}")
    if not path.is_file():
        return
    with path.open("rb") as stream:
        header = stream.read(0x8006)
    if header.startswith(b"QFI\xfb"):
        raise OciError("UNCONVERTED_DISK_IMAGE", f"{path.name}: QCOW2 header")
    if len(header) >= 0x8006 and header[0x8001:0x8006] == b"CD001":
        raise OciError("UNCONVERTED_DISK_IMAGE", f"{path.name}: ISO9660 header")
    if len(header) >= 520 and header[512:520] == b"EFI PART":
        raise OciError("UNCONVERTED_DISK_IMAGE", f"{path.name}: GPT header")
    is_compressed_or_tar = (
        header.startswith(b"\x1f\x8b")
        or header.startswith(b"\xfd7zXZ\x00")
        or (len(header) >= 263 and header[257:263] in (b"ustar\x00", b"ustar "))
    )
    if not is_compressed_or_tar and len(header) >= 512 and header[510:512] == b"\x55\xaa":
        raise OciError("UNCONVERTED_DISK_IMAGE", f"{path.name}: MBR boot signature")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def split_digest(digest: str) -> str:
    algorithm, separator, value = digest.partition(":")
    if not separator or algorithm != "sha256" or not re.fullmatch(r"[0-9a-f]{64}", value):
        raise OciError("OCI_DIGEST_INVALID", digest)
    return value


# --------------------------------------------------------------------------- #
# Blob stores
# --------------------------------------------------------------------------- #
class BlobStore:
    """Read-only access to content-addressed blobs plus a few layout files."""

    def open_blob(self, digest: str) -> BinaryIO:
        raise NotImplementedError

    def blob_size(self, digest: str) -> int:
        raise NotImplementedError

    def read_blob(self, digest: str) -> bytes:
        with self.open_blob(digest) as stream:
            return stream.read()

    def close(self) -> None:
        pass


class ArchiveBlobStore(BlobStore):
    """OCI image layout packaged as a tar / tar.gz / tar.xz archive."""

    def __init__(self, path: Path) -> None:
        self.path = path
        try:
            self._archive = tarfile.open(path, mode="r:*")
        except (tarfile.TarError, OSError) as error:
            raise OciError("OCI_ARCHIVE_UNREADABLE", f"{path.name}: {error}") from error
        self._members = {member.name.removeprefix("./"): member for member in self._archive.getmembers()}

    def read_named(self, name: str) -> bytes:
        member = self._members.get(name)
        if member is None or not member.isfile():
            raise OciError("OCI_LAYOUT_FILE_MISSING", name)
        with self._archive.extractfile(member) as stream:  # type: ignore[arg-type]
            return stream.read()

    def has_named(self, name: str) -> bool:
        member = self._members.get(name)
        return member is not None and member.isfile()

    def open_blob(self, digest: str) -> BinaryIO:
        name = f"blobs/sha256/{split_digest(digest)}"
        member = self._members.get(name)
        if member is None or not member.isfile():
            raise OciError("OCI_BLOB_MISSING", digest)
        stream = self._archive.extractfile(member)
        if stream is None:
            raise OciError("OCI_BLOB_MISSING", digest)
        return stream

    def blob_size(self, digest: str) -> int:
        member = self._members.get(f"blobs/sha256/{split_digest(digest)}")
        if member is None:
            raise OciError("OCI_BLOB_MISSING", digest)
        return member.size

    def close(self) -> None:
        self._archive.close()


class RegistryBlobStore(BlobStore):
    """Anonymous pull from a container registry with an on-disk blob cache."""

    def __init__(self, registry: str, repository: str, cache_dir: Path) -> None:
        self.registry = registry
        self.repository = repository
        self.cache_dir = cache_dir / "blobs" / "sha256"
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        self._token: str | None = None

    # -- auth & transport -------------------------------------------------- #
    @staticmethod
    def _parse_challenge(header: str | None) -> dict[str, str] | None:
        """Split a ``WWW-Authenticate: Bearer realm="...",service="..."`` header."""
        if not header:
            return None
        scheme, _, rest = header.partition(" ")
        if scheme.strip().lower() != "bearer":
            return None
        fields = dict(re.findall(r'([A-Za-z_]+)\s*=\s*"([^"]*)"', rest))
        return fields or None

    def _token_from_challenge(self, challenge: dict[str, str]) -> str:
        realm = challenge.get("realm")
        if not realm:
            raise OciError("REGISTRY_AUTH_FAILED", "challenge without realm")
        query = {key: challenge[key] for key in ("service", "scope") if key in challenge}
        url = f"{realm}?{urllib.parse.urlencode(query)}" if query else realm
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                payload = json.load(response)
        except (urllib.error.URLError, OSError, ValueError) as error:
            raise OciError("REGISTRY_AUTH_FAILED", str(error)) from error
        token = payload.get("token") or payload.get("access_token")
        if not token:
            raise OciError("REGISTRY_AUTH_FAILED", "token absent from auth response")
        return token

    def _request(self, path: str, accept: str) -> urllib.response.addinfourl:  # type: ignore[name-defined]
        url = f"https://{self.registry}/v2/{self.repository}/{path}"
        for attempt in (0, 1):
            headers = {"Accept": accept}
            if self._token:
                headers["Authorization"] = f"Bearer {self._token}"
            try:
                return urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=300)
            except urllib.error.HTTPError as error:
                # Anonymous reads (registry.fedoraproject.org) never challenge; a token
                # realm is only consulted when the registry actually asks for one.
                if error.code != 401 or attempt:
                    raise OciError("REGISTRY_REQUEST_FAILED", f"{path}: {error}") from error
                challenge = self._parse_challenge(error.headers.get("WWW-Authenticate"))
                if challenge is None:
                    raise OciError("REGISTRY_REQUEST_FAILED", f"{path}: {error}") from error
                challenge.setdefault("scope", f"repository:{self.repository}:pull")
                challenge.setdefault("service", self.registry)
                self._token = self._token_from_challenge(challenge)
            except (urllib.error.URLError, OSError) as error:
                raise OciError("REGISTRY_REQUEST_FAILED", f"{path}: {error}") from error
        raise OciError("REGISTRY_REQUEST_FAILED", f"{path}: unauthorized")

    def fetch_manifest(self, reference: str) -> tuple[bytes, str, str]:
        accept = ", ".join(sorted(INDEX_MEDIA_TYPES | MANIFEST_MEDIA_TYPES))
        with self._request(f"manifests/{reference}", accept) as response:
            body = response.read()
            media_type = response.headers.get("Content-Type", "").split(";")[0].strip()
            digest = response.headers.get("Docker-Content-Digest") or f"sha256:{sha256_bytes(body)}"
        if f"sha256:{sha256_bytes(body)}" != digest:
            raise OciError("REGISTRY_MANIFEST_DIGEST_MISMATCH", reference)
        if reference.startswith("sha256:") and digest != reference:
            raise OciError("REGISTRY_MANIFEST_DIGEST_MISMATCH", reference)
        return body, digest, media_type

    # -- blob access -------------------------------------------------------- #
    def _cached(self, digest: str) -> Path:
        return self.cache_dir / split_digest(digest)

    def ensure_blob(self, digest: str, expected_size: int | None = None) -> Path:
        target = self._cached(digest)
        if target.is_file():
            size = target.stat().st_size
            if expected_size is not None and size != expected_size:
                target.unlink()
            elif sha256_file(target) == split_digest(digest):
                return target
            else:
                target.unlink()
        target.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as scratch:
            partial = Path(scratch.name)
            digest_hash = hashlib.sha256()
            written = 0
            try:
                with self._request(f"blobs/{digest}", "*/*") as response:
                    while chunk := response.read(1024 * 1024):
                        digest_hash.update(chunk)
                        scratch.write(chunk)
                        written += len(chunk)
            except BaseException:
                scratch.close()
                partial.unlink(missing_ok=True)
                raise
        if digest_hash.hexdigest() != split_digest(digest):
            partial.unlink(missing_ok=True)
            raise OciError("OCI_BLOB_DIGEST_MISMATCH", digest)
        if expected_size is not None and written != expected_size:
            partial.unlink(missing_ok=True)
            raise OciError("OCI_BLOB_SIZE_MISMATCH", f"{digest}: {written} != {expected_size}")
        partial.replace(target)
        return target

    def open_blob(self, digest: str) -> BinaryIO:
        return self.ensure_blob(digest).open("rb")

    def blob_size(self, digest: str) -> int:
        return self.ensure_blob(digest).stat().st_size


# --------------------------------------------------------------------------- #
# Image model
# --------------------------------------------------------------------------- #
@dataclass(frozen=True)
class LayerDescriptor:
    digest: str
    size: int
    media_type: str


@dataclass(frozen=True)
class OciImage:
    source_kind: str
    reference: str
    index_digest: str | None
    manifest_digest: str
    config_digest: str
    config_size: int
    config: dict
    layers: tuple[LayerDescriptor, ...]
    diff_ids: tuple[str, ...]
    store: BlobStore
    origin_path: str | None = None


def _descriptor(document: dict, kind: str) -> LayerDescriptor:
    digest = document.get("digest")
    size = document.get("size")
    media_type = document.get("mediaType")
    if not isinstance(digest, str) or not isinstance(size, int) or not isinstance(media_type, str):
        raise OciError("OCI_DESCRIPTOR_INVALID", kind)
    return LayerDescriptor(digest=digest, size=size, media_type=media_type)


def _select_manifest(index: dict) -> tuple[dict, str | None]:
    entries = index.get("manifests")
    if not isinstance(entries, list) or not entries:
        raise OciError("OCI_INDEX_MISSING", "index has no manifests")
    matching: list[dict] = []
    for entry in entries:
        platform = entry.get("platform") or {}
        if platform.get("architecture") == TARGET_ARCHITECTURE and platform.get("os") == TARGET_OS:
            matching.append(entry)
    if not matching:
        if len(entries) == 1 and not (entries[0].get("platform") or {}):
            # A layout index that already points at a single platform manifest.
            return entries[0], None
        platforms = sorted(
            f"{(entry.get('platform') or {}).get('os', '?')}/"
            f"{(entry.get('platform') or {}).get('architecture', '?')}"
            for entry in entries
        )
        raise OciError("OCI_PLATFORM_MISMATCH", ",".join(platforms))
    if len(matching) > 1:
        raise OciError("OCI_PLATFORM_AMBIGUOUS", ",".join(entry["digest"] for entry in matching))
    return matching[0], matching[0]["digest"]


def _assemble(
    store: BlobStore,
    *,
    source_kind: str,
    reference: str,
    index_bytes: bytes | None,
    index_digest: str | None,
    manifest_bytes: bytes,
    manifest_digest: str,
    origin_path: str | None = None,
) -> OciImage:
    if sha256_bytes(manifest_bytes) != split_digest(manifest_digest):
        raise OciError("OCI_MANIFEST_DIGEST_MISMATCH", manifest_digest)
    try:
        manifest = json.loads(manifest_bytes)
    except ValueError as error:
        raise OciError("OCI_MANIFEST_INVALID", str(error)) from error
    if manifest.get("schemaVersion") != 2:
        raise OciError("OCI_MANIFEST_INVALID", "schemaVersion")

    config_descriptor = _descriptor(manifest.get("config") or {}, "config")
    if config_descriptor.media_type not in CONFIG_MEDIA_TYPES:
        raise OciError("OCI_CONFIG_MEDIA_UNSUPPORTED", config_descriptor.media_type)
    try:
        config_bytes = store.read_blob(config_descriptor.digest)
    except OciError:
        raise
    if len(config_bytes) != config_descriptor.size:
        raise OciError("OCI_BLOB_SIZE_MISMATCH", f"{config_descriptor.digest}: config")
    if sha256_bytes(config_bytes) != split_digest(config_descriptor.digest):
        raise OciError("OCI_BLOB_DIGEST_MISMATCH", f"{config_descriptor.digest}: config")
    try:
        config = json.loads(config_bytes)
    except ValueError as error:
        raise OciError("OCI_CONFIG_INVALID", str(error)) from error

    architecture = config.get("architecture")
    operating_system = config.get("os")
    if architecture != TARGET_ARCHITECTURE or operating_system != TARGET_OS:
        raise OciError(
            "OCI_CONFIG_PLATFORM_MISMATCH",
            f"{operating_system}/{architecture}",
        )

    rootfs = config.get("rootfs") or {}
    diff_ids = rootfs.get("diff_ids")
    if rootfs.get("type") != "layers" or not isinstance(diff_ids, list) or not diff_ids:
        raise OciError("OCI_CONFIG_ROOTFS_INVALID", "rootfs.diff_ids")

    descriptors = [_descriptor(layer, "layer") for layer in manifest.get("layers") or []]
    if len(descriptors) != len(diff_ids):
        raise OciError("OCI_LAYER_COUNT_MISMATCH", f"{len(descriptors)} layers, {len(diff_ids)} diff_ids")
    for descriptor in descriptors:
        if descriptor.media_type not in GZIP_LAYER_MEDIA | PLAIN_LAYER_MEDIA:
            raise OciError("OCI_LAYER_MEDIA_UNSUPPORTED", descriptor.media_type)
    for digest in diff_ids:
        split_digest(digest)

    return OciImage(
        source_kind=source_kind,
        reference=reference,
        index_digest=index_digest,
        manifest_digest=manifest_digest,
        config_digest=config_descriptor.digest,
        config_size=config_descriptor.size,
        config=config,
        layers=tuple(descriptors),
        diff_ids=tuple(diff_ids),
        store=store,
        origin_path=origin_path,
    )


def load_image_from_archive(path: Path) -> OciImage:
    reject_unconverted_disk_image(path)
    store = ArchiveBlobStore(path)
    try:
        if not store.has_named("oci-layout"):
            raise OciError("OCI_LAYOUT_MISSING", "oci-layout")
        layout = json.loads(store.read_named("oci-layout"))
        if layout.get("imageLayoutVersion") != "1.0.0":
            raise OciError("OCI_LAYOUT_UNSUPPORTED", str(layout.get("imageLayoutVersion")))
        if not store.has_named("index.json"):
            raise OciError("OCI_INDEX_MISSING", "index.json")
        index_bytes = store.read_named("index.json")
        index_digest = f"sha256:{sha256_bytes(index_bytes)}"
        index = json.loads(index_bytes)
        reference = path.name

        if index.get("mediaType") in MANIFEST_MEDIA_TYPES:
            manifest_bytes, manifest_digest = index_bytes, index_digest
            index_bytes, index_digest = None, None
        else:
            descriptor, _ = _select_manifest(index)
            manifest_digest = descriptor["digest"]
            manifest_bytes = store.read_blob(manifest_digest)
            if len(manifest_bytes) != descriptor.get("size"):
                raise OciError("OCI_BLOB_SIZE_MISMATCH", f"{manifest_digest}: manifest")

        return _assemble(
            store,
            source_kind="oci-archive",
            reference=reference,
            index_bytes=index_bytes,
            index_digest=index_digest,
            manifest_bytes=manifest_bytes,
            manifest_digest=manifest_digest,
            origin_path=str(path),
        )
    except BaseException:
        store.close()
        raise


def parse_registry_reference(reference: str) -> tuple[str, str, str]:
    registry, _, remainder = reference.partition("/")
    if not remainder or ("." not in registry and ":" not in registry):
        raise OciError("REGISTRY_REFERENCE_INVALID", reference)
    if "@" in remainder:
        repository, _, digest = remainder.partition("@")
        split_digest(digest)
        if not repository or ":" in repository:
            raise OciError("REGISTRY_REFERENCE_INVALID", reference)
        return registry, repository, digest
    repository, tag = remainder, "latest"
    if ":" in remainder.rsplit("/", 1)[-1]:
        repository, _, tag = remainder.rpartition(":")
    return registry, repository, tag


def load_image_from_registry(reference: str, cache_dir: Path) -> OciImage:
    registry, repository, tag = parse_registry_reference(reference)
    store = RegistryBlobStore(registry, repository, cache_dir)
    index_bytes, index_digest, media_type = store.fetch_manifest(tag)
    try:
        index = json.loads(index_bytes)
    except ValueError as error:
        raise OciError("OCI_MANIFEST_INVALID", str(error)) from error

    if media_type in MANIFEST_MEDIA_TYPES or index.get("mediaType") in MANIFEST_MEDIA_TYPES:
        manifest_bytes, manifest_digest = index_bytes, index_digest
        index_bytes, index_digest = None, None
    else:
        descriptor, _ = _select_manifest(index)
        manifest_digest = descriptor["digest"]
        manifest_bytes, resolved_digest, _ = store.fetch_manifest(manifest_digest)
        if resolved_digest != manifest_digest:
            raise OciError("OCI_MANIFEST_DIGEST_MISMATCH", manifest_digest)

    return _assemble(
        store,
        source_kind="registry",
        reference=f"{registry}/{repository}{'@' if tag.startswith('sha256:') else ':'}{tag}",
        index_bytes=index_bytes,
        index_digest=index_digest,
        manifest_bytes=manifest_bytes,
        manifest_digest=manifest_digest,
    )


# --------------------------------------------------------------------------- #
# Layer verification
# --------------------------------------------------------------------------- #
def _hash_stream(stream: BinaryIO) -> tuple[str, int]:
    digest = hashlib.sha256()
    size = 0
    while chunk := stream.read(1024 * 1024):
        digest.update(chunk)
        size += len(chunk)
    return digest.hexdigest(), size


class _HashingStream:
    """Minimal read-only wrapper that hashes everything pulled through it."""

    def __init__(self, stream: BinaryIO, digest: "hashlib._Hash") -> None:
        self._stream = stream
        self._digest = digest

    def read(self, size: int = -1) -> bytes:
        data = self._stream.read(size)
        if data:
            self._digest.update(data)
        return data

    def drain(self) -> None:
        while self.read(1024 * 1024):
            pass


def _layer_reader(descriptor: LayerDescriptor, store: BlobStore) -> tuple[BinaryIO, BinaryIO | None]:
    raw = store.open_blob(descriptor.digest)
    if descriptor.media_type in GZIP_LAYER_MEDIA:
        return gzip.GzipFile(fileobj=raw, mode="rb"), raw
    return raw, None


def verify_layer_blobs(image: OciImage) -> list[dict]:
    """Check compressed digest/size for every layer without decompressing."""
    verified = []
    for descriptor in image.layers:
        with image.store.open_blob(descriptor.digest) as stream:
            digest, size = _hash_stream(stream)
        if size != descriptor.size:
            raise OciError(
                "OCI_BLOB_SIZE_MISMATCH",
                f"{descriptor.digest}: {size} != {descriptor.size}",
            )
        if "sha256:" + digest != descriptor.digest:
            raise OciError("OCI_BLOB_DIGEST_MISMATCH", descriptor.digest)
        verified.append({"digest": descriptor.digest, "size_bytes": size})
    return verified


# --------------------------------------------------------------------------- #
# Whiteout merge + deterministic writer
# --------------------------------------------------------------------------- #
def _normalise(name: str) -> str:
    name = name.removeprefix("./").lstrip("/")
    while name.startswith("./"):
        name = name[2:]
    return name.rstrip("/")


@dataclass
class _Entry:
    info: tarfile.TarInfo
    name: str
    data_offset: int | None
    data_size: int


class _Spool:
    """Append-only scratch file holding payloads until the tar is re-emitted."""

    def __init__(self, directory: Path) -> None:
        self._handle = tempfile.TemporaryFile(dir=directory)
        self._position = 0

    def append(self, stream: BinaryIO, size: int) -> int:
        offset = self._position
        remaining = size
        while remaining:
            chunk = stream.read(min(1024 * 1024, remaining))
            if not chunk:
                raise OciError("OCI_LAYER_TRUNCATED", f"expected {size} bytes")
            self._handle.write(chunk)
            remaining -= len(chunk)
        self._position += size
        return offset

    def read_at(self, offset: int, size: int) -> BinaryIO:
        self._handle.flush()
        self._handle.seek(offset)
        return _WindowReader(self._handle, size)

    def close(self) -> None:
        self._handle.close()


class _WindowReader(io.RawIOBase):
    def __init__(self, handle: BinaryIO, size: int) -> None:
        self._handle = handle
        self._remaining = size

    def readable(self) -> bool:
        return True

    def readinto(self, buffer) -> int:
        if self._remaining <= 0:
            return 0
        chunk = self._handle.read(min(len(buffer), self._remaining))
        buffer[: len(chunk)] = chunk
        self._remaining -= len(chunk)
        return len(chunk)


def _is_whiteout(name: str) -> bool:
    return name.rsplit("/", 1)[-1].startswith(WHITEOUT_PREFIX)


def _whiteout_target(name: str) -> str:
    directory, _, base = name.rpartition("/")
    return f"{directory}/{base[len(WHITEOUT_PREFIX):]}" if directory else base[len(WHITEOUT_PREFIX):]


def _is_opaque(name: str) -> bool:
    return name.rsplit("/", 1)[-1] == OPAQUE_MARKER


def _drop_subtree(entries: dict[str, _Entry], target: str, *, include_root: bool = True) -> None:
    prefix = f"{target}/" if target else ""
    for path in [path for path in entries if path.startswith(prefix) or (include_root and path == target)]:
        del entries[path]


def merge_layers(image: OciImage, spool: _Spool) -> tuple[dict[str, _Entry], dict]:
    """Replay every layer, applying OCI whiteouts, and return final entries."""
    entries: dict[str, _Entry] = {}
    diff_ids: list[str] = []
    total_entries_read = 0

    for index, descriptor in enumerate(image.layers):
        stream, raw = _layer_reader(descriptor, image.store)
        digest = hashlib.sha256()
        hashing = _HashingStream(stream, digest)
        local: dict[str, _Entry] = {}
        whiteouts: list[str] = []
        opaque: list[str] = []
        try:
            archive = tarfile.open(fileobj=hashing, mode="r|")
            try:
                for member in archive:
                    total_entries_read += 1
                    name = _normalise(member.name)
                    if not name or name == ".":
                        continue
                    if _is_opaque(name):
                        opaque.append(name.rsplit("/", 1)[0] if "/" in name else "")
                        continue
                    if _is_whiteout(name):
                        whiteouts.append(_whiteout_target(name))
                        continue
                    offset = None
                    if member.isreg():
                        offset = spool.append(archive.extractfile(member), member.size)  # type: ignore[arg-type]
                    info = _copy_tarinfo(member, name)
                    local.pop(name, None)
                    local[name] = _Entry(info=info, name=name, data_offset=offset, data_size=member.size if member.isreg() else 0)
            finally:
                archive.close()
            hashing.drain()
        finally:
            stream.close()
            if raw is not None:
                raw.close()

        computed = digest.hexdigest()
        if "sha256:" + computed != image.diff_ids[index]:
            raise OciError(
                "OCI_DIFF_ID_MISMATCH",
                f"layer {index} {descriptor.digest}: {computed} != {image.diff_ids[index]}",
            )
        diff_ids.append("sha256:" + computed)

        for target in whiteouts:
            _drop_subtree(entries, target)
        for directory in opaque:
            _drop_subtree(entries, directory, include_root=False)
        for name, entry in local.items():
            replaced = entries.get(name)
            if replaced and replaced.info.isdir() and not entry.info.isdir():
                _drop_subtree(entries, name)
            else:
                entries.pop(name, None)
            entries[name] = entry

    stats = {"entries_read": total_entries_read, "diff_ids": diff_ids}
    return entries, stats


def _copy_tarinfo(member: tarfile.TarInfo, name: str) -> tarfile.TarInfo:
    info = tarfile.TarInfo(name)
    info.type = member.type
    info.mode = member.mode
    info.uid = member.uid
    info.gid = member.gid
    info.uname = member.uname
    info.gname = member.gname
    info.mtime = member.mtime
    info.size = member.size if member.isreg() else 0
    info.linkname = member.linkname
    info.devmajor = member.devmajor
    info.devminor = member.devminor
    info.pax_headers = {
        key: value for key, value in member.pax_headers.items() if key not in _MANAGED_PAX_KEYS
    }
    return info


class _CountingWriter:
    def __init__(self, stream: BinaryIO) -> None:
        self._stream = stream
        self.count = 0

    def write(self, data: bytes) -> int:
        written = self._stream.write(data)
        self.count += written
        return written

    def flush(self) -> None:
        self._stream.flush()


def write_rootfs(image: OciImage, output: Path) -> dict:
    """Merge the image and write a byte-deterministic ``tar.gz`` rootfs."""
    verify_layer_blobs(image)
    entries: dict[str, _Entry] = {}
    total_entries_read = 0
    tar_payload_bytes = 0

    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent, prefix=".oci-rootfs-") as scratch:
        spool = _Spool(Path(scratch))
        try:
            entries, stats = merge_layers(image, spool)
            total_entries_read = stats["entries_read"]

            temporary = Path(scratch) / "rootfs.tar.gz"
            with temporary.open("wb") as raw_output:
                counting = _CountingWriter(raw_output)
                with gzip.GzipFile(
                    filename="", mode="wb", fileobj=counting, mtime=0, compresslevel=GZIP_COMPRESSLEVEL
                ) as compressed:
                    with tarfile.open(fileobj=compressed, mode="w", format=tarfile.PAX_FORMAT) as archive:
                        for entry in entries.values():
                            payload = None
                            if entry.data_offset is not None:
                                payload = spool.read_at(entry.data_offset, entry.data_size)
                            try:
                                archive.addfile(entry.info, payload)
                            finally:
                                if payload is not None:
                                    payload.close()
                tar_payload_bytes = counting.count
            # Only publish after every layer digest has been validated.
            os.replace(temporary, output)
        finally:
            spool.close()

    return {
        "entry_count": len(entries),
        "entries_read": total_entries_read,
        "tar_payload_bytes": tar_payload_bytes,
        "diff_ids": stats["diff_ids"],
    }


# --------------------------------------------------------------------------- #
# Rootfs archives shipped as a release artifact (no OCI envelope)
# --------------------------------------------------------------------------- #
@dataclass
class RootfsTarImage:
    """A bootable rootfs ``tar.gz`` published as a signed release artifact.

    Fedora supplies its full userspace (systemd, SELinux labels, DNF5, repo
    definitions) only as a release tarball; the OCI container base variants ship
    no init.  Provenance for this shape is the release ``-CHECKSUM`` plus the
    archive digest, so the object carries those instead of a layer chain.
    """

    source_kind: str
    reference: str
    archive_sha256: str
    archive_size_bytes: int
    layers: tuple = ()
    diff_ids: tuple = ()
    index_digest: str | None = None
    manifest_digest: str = ""
    config_digest: str = ""
    config_size: int = 0
    config: dict | None = None
    origin_path: str | None = None

    class _NullStore:
        def close(self) -> None:
            return None

    @property
    def store(self) -> "RootfsTarImage._NullStore":
        return RootfsTarImage._NullStore()


def load_rootfs_tar(path: Path) -> RootfsTarImage:
    reject_unconverted_disk_image(path)
    if not path.is_file():
        raise OciError("ROOTFS_TAR_MISSING", path.name)
    return RootfsTarImage(
        source_kind="rootfs-tar",
        reference=path.name,
        archive_sha256=sha256_file(path),
        archive_size_bytes=path.stat().st_size,
        config={"rootfs": {"type": "archive"}},
        origin_path=path.name,
    )


def reemit_rootfs_tar(source: Path, output: Path) -> dict:
    """Re-emit a rootfs ``tar.gz`` deterministically without touching its content.

    Entry order, ownership, modes, timestamps, ACLs and extended attributes
    (including ``security.selinux``) are preserved exactly; only the gzip
    envelope is normalised (no name, no mtime, fixed level) so the same signed
    input always produces the same output bytes.
    """
    reject_unconverted_disk_image(source)
    output.parent.mkdir(parents=True, exist_ok=True)
    entries = 0
    tar_payload_bytes = 0
    with tempfile.TemporaryDirectory(dir=output.parent, prefix=".rootfs-tar-") as scratch:
        temporary = Path(scratch) / "rootfs.tar.gz"
        with tarfile.open(source, mode="r|*", bufsize=1024 * 1024) as archive:
            with temporary.open("wb") as raw_output:
                counting = _CountingWriter(raw_output)
                with gzip.GzipFile(
                    filename="", mode="wb", fileobj=counting, mtime=0, compresslevel=GZIP_COMPRESSLEVEL
                ) as compressed:
                    with tarfile.open(fileobj=compressed, mode="w", format=tarfile.PAX_FORMAT) as emitted:
                        for member in archive:
                            name = _normalise(member.name)
                            if not name or name == ".":
                                continue
                            if name == ".." or name.startswith("../") or "/../" in name or name.endswith("/.."):
                                raise OciError("ROOTFS_TAR_PATH_INVALID", member.name)
                            member.name = name
                            if member.islnk():
                                link = _normalise(member.linkname)
                                if (not link or link == ".." or link.startswith("../")
                                        or "/../" in link or link.endswith("/..")):
                                    raise OciError("ROOTFS_TAR_PATH_INVALID", member.linkname)
                                member.linkname = link
                            if member.pax_headers:
                                member.pax_headers = {
                                    key: value
                                    for key, value in member.pax_headers.items()
                                    if key not in _MANAGED_PAX_KEYS
                                }
                            stream = None
                            if member.isreg():
                                stream = archive.extractfile(member)
                            try:
                                emitted.addfile(member, stream)
                            finally:
                                if stream is not None:
                                    stream.close()
                            entries += 1
                tar_payload_bytes = counting.count
        os.replace(temporary, output)
    return {"entry_count": entries, "entries_read": entries, "tar_payload_bytes": tar_payload_bytes}


# --------------------------------------------------------------------------- #
# Inspection (shared by builder and verifier)
# --------------------------------------------------------------------------- #
def _resolve(entries: dict[str, dict], path: str) -> dict:
    """Resolve ``path`` through symlinks using only archive metadata."""
    chain: list[dict] = []
    parts = [part for part in path.strip("/").split("/") if part]
    current: list[str] = []
    hops = 0
    index = 0
    while index < len(parts):
        part = parts[index]
        if part == ".":
            index += 1
            continue
        if part == "..":
            if current:
                current.pop()
            index += 1
            continue
        current.append(part)
        key = "/".join(current)
        node = entries.get(key)
        if node is not None and node["type"] == tarfile.SYMTYPE:
            hops += 1
            if hops > 40:
                return {"path": path, "present": False, "resolved": None, "chain": chain, "reason": "SYMLINK_LOOP"}
            target = node["linkname"]
            chain.append({"path": "/" + key, "target": target})
            rest = parts[index + 1:]
            target_parts = [piece for piece in target.split("/") if piece]
            if target.startswith("/"):
                current = []
            else:
                current = current[:-1]
            parts = current + target_parts + rest
            current = []
            index = 0
            continue
        index += 1
    resolved_key = "/".join(current)
    node = entries.get(resolved_key)
    return {
        "path": path,
        "present": node is not None,
        "resolved": "/" + resolved_key if node is not None else None,
        "chain": chain,
        "terminal_type": node["type"].decode("latin-1") if node is not None else None,
    }


def _read_member(archive: tarfile.TarFile, member: tarfile.TarInfo, limit: int | None = None) -> bytes:
    stream = archive.extractfile(member)
    if stream is None:
        return b""
    with stream:
        return stream.read() if limit is None else stream.read(limit)


def _parse_os_release(text: str) -> dict:
    fields: dict[str, str] = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        fields[key.strip()] = value
    return {key: fields[key] for key in ("ID", "VERSION_ID", "PRETTY_NAME") if key in fields}


def _parse_selinux(text: str) -> dict:
    fields: dict[str, str] = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        fields[key.strip()] = value.strip()
    return fields


def _split_list(value: str) -> list[str]:
    return [piece for piece in re.split(r"[\s,]+", value.strip()) if piece]


def _parse_repo_file(text: str, source: str) -> list[dict]:
    repos: list[dict] = []
    current: dict | None = None
    last_key: str | None = None
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith(("#", ";")):
            continue
        if line.startswith("[") and line.endswith("]"):
            current = {"id": line[1:-1], "source_file": source}
            repos.append(current)
            last_key = None
            continue
        if current is None:
            continue
        if raw[:1].isspace() and last_key:
            current[last_key] = f"{current[last_key]} {line}".strip()
            continue
        key, _, value = line.partition("=")
        key = key.strip().lower()
        current[key] = value.strip()
        last_key = key

    parsed = []
    for repo in repos:
        parsed.append({
            "id": repo["id"],
            "source_file": repo["source_file"],
            "enabled": str(repo.get("enabled", "1")).strip() in {"1", "true", "yes"},
            "gpgcheck": str(repo.get("gpgcheck", "")).strip(),
            "repo_gpgcheck": str(repo.get("repo_gpgcheck", "")).strip(),
            "gpgkey": _split_list(repo.get("gpgkey", "")),
            "baseurl": _split_list(repo.get("baseurl", "")),
            "mirrorlist": _split_list(repo.get("mirrorlist", "")),
            "metalink": _split_list(repo.get("metalink", "")),
        })
    return parsed


# -- RPM database ----------------------------------------------------------- #
_RPM_TYPES = {1: "char", 2: "int8", 3: "int16", 4: "int32", 5: "int64", 6: "string", 7: "bin", 8: "string_array", 9: "i18n"}
_RPM_ALIGN = {3: 2, 4: 4, 5: 8}


def _rpm_header(blob: bytes) -> tuple[dict[int, tuple[int, int, int]], bytes]:
    start = 8 if blob[:4] == _RPM_HEADER_MAGIC else 0
    if len(blob) < start + 8:
        raise OciError("RPM_HEADER_TRUNCATED", f"{len(blob)} bytes")
    index_count, data_size = struct.unpack_from(">II", blob, start)
    if index_count > 65536 or data_size > 64 * 1024 * 1024:
        raise OciError("RPM_HEADER_INVALID", f"{index_count}/{data_size}")
    index_start = start + 8
    data_start = index_start + index_count * 16
    if data_start + data_size > len(blob):
        raise OciError("RPM_HEADER_TRUNCATED", "index/data overflow")
    index: dict[int, tuple[int, int, int]] = {}
    for position in range(index_count):
        tag, kind, offset, count = struct.unpack_from(">IIiI", blob, index_start + position * 16)
        index[tag] = (kind, offset, count)
    return index, blob[data_start:data_start + data_size]


def _rpm_field(index: dict, data: bytes, tag: int):
    if tag not in index:
        return None
    kind, offset, count = index[tag]
    if kind in (6, 9):
        end = data.find(b"\x00", offset)
        return data[offset:end if end >= 0 else len(data)].decode("utf-8", "replace")
    if kind in (3, 4, 5):
        alignment = _RPM_ALIGN[kind]
        aligned = (offset + alignment - 1) // alignment * alignment
        formats = {3: ">H", 4: ">I", 5: ">Q"}
        return struct.unpack_from(formats[kind], data, aligned)[0] if aligned + struct.calcsize(formats[kind]) <= len(data) else None
    if kind == 8:
        values = []
        cursor = offset
        for _ in range(count):
            end = data.find(b"\x00", cursor)
            if end < 0:
                break
            values.append(data[cursor:end].decode("utf-8", "replace"))
            cursor = end + 1
        return values
    if kind == 7:
        return data[offset:offset + count]
    return None


def _pgp_packet(packet: bytes) -> tuple[int, bytes] | None:
    if not packet:
        return None
    header = packet[0]
    if header & 0x80 == 0:
        return None
    if header & 0x40:  # new format
        tag = header & 0x3F
        length_octet = packet[1]
        if length_octet < 192:
            length, cursor = length_octet, 2
        elif length_octet < 224:
            length, cursor = ((length_octet - 192) << 8) + packet[2] + 192, 3
        elif length_octet == 255:
            length, cursor = struct.unpack(">I", packet[2:6])[0], 6
        else:
            return None
        return tag, packet[cursor:cursor + length]
    tag = (header >> 2) & 0x0F
    length_type = header & 0x03
    if length_type == 0:
        length, cursor = packet[1], 2
    elif length_type == 1:
        length, cursor = struct.unpack(">H", packet[1:3])[0], 3
    elif length_type == 2:
        length, cursor = struct.unpack(">I", packet[1:5])[0], 5
    else:
        return None
    return tag, packet[cursor:cursor + length]


def _pgp_subpacket_issuer(area: bytes) -> str | None:
    cursor = 0
    issuer = None
    while cursor < len(area):
        first = area[cursor]
        if first < 192:
            length, cursor = first, cursor + 1
        elif first < 255:
            if cursor + 1 >= len(area):
                break
            length, cursor = ((first - 192) << 8) + area[cursor + 1] + 192, cursor + 2
        else:
            if cursor + 4 >= len(area):
                break
            length, cursor = struct.unpack(">I", area[cursor + 1:cursor + 5])[0], cursor + 5
        if length <= 0:
            break
        body = area[cursor:cursor + length]
        cursor += length
        if not body:
            continue
        sub_type = body[0] & 0x7F
        if sub_type == 16 and len(body) >= 9:
            key_id = body[1:9].hex().upper()
            issuer = issuer or key_id
        elif sub_type == 33 and len(body) >= 9:
            key_id = body[-8:].hex().upper()
            issuer = issuer or key_id
    return issuer


def pgp_signature_issuer(packet: bytes) -> str | None:
    parsed = _pgp_packet(packet)
    if parsed is None:
        return None
    tag, body = parsed
    if tag not in (0x02, 0x13, 0x00):
        return None
    if len(body) >= 15 and body[0] == 3 and body[1] == 5:
        return body[7:15].hex().upper()
    if len(body) < 6 or body[0] != 4:
        return None
    hashed_length = struct.unpack(">H", body[4:6])[0]
    hashed = body[6:6 + hashed_length]
    issuer = _pgp_subpacket_issuer(hashed)
    if issuer:
        return issuer
    cursor = 6 + hashed_length
    if cursor + 2 > len(body):
        return None
    unhashed_length = struct.unpack(">H", body[cursor:cursor + 2])[0]
    return _pgp_subpacket_issuer(body[cursor + 2:cursor + 2 + unhashed_length])


def _parse_rpm_header_blobs(blobs: list[bytes]) -> dict:
    nevras = []
    architectures: dict[str, int] = {}
    signed = 0
    unsigned = 0
    key_ids: set[str] = set()
    for blob in blobs:
        index, data = _rpm_header(blob)
        name = _rpm_field(index, data, 1000)
        version = _rpm_field(index, data, 1001)
        release = _rpm_field(index, data, 1002)
        epoch = _rpm_field(index, data, 1003)
        arch = _rpm_field(index, data, 1022) or "unknown"
        if not isinstance(name, str) or not isinstance(version, str) or not isinstance(release, str):
            raise OciError("RPM_HEADER_FIELD_MISSING", "NEVRA")
        epoch_text = "0" if epoch is None else str(epoch)
        nevras.append(f"{name}-{epoch_text}:{version}-{release}.{arch}")
        architectures[arch] = architectures.get(arch, 0) + 1
        issuer = None
        for tag in (268, 267):  # RPMTAG_RSAHEADER, RPMTAG_DSAHEADER
            entry = index.get(tag)
            if entry is None or entry[0] != 7:
                continue
            payload = _rpm_field(index, data, tag)
            if isinstance(payload, bytes):
                issuer = pgp_signature_issuer(payload)
                if issuer:
                    break
        if issuer:
            signed += 1
            # Match the short OpenPGP key IDs printed by rpmkeys. Trust comes from the
            # full release fingerprint and isolated verification of the RPM inputs.
            key_ids.add(issuer[-8:].lower())
        else:
            unsigned += 1

    manifest = "".join(f"{nevra}\n" for nevra in sorted(nevras))
    return {
        "package_count": len(nevras),
        "packages": sorted(nevras),
        "nevra_manifest_sha256": hashlib.sha256(manifest.encode("utf-8")).hexdigest(),
        "architecture_counts": {arch: count for arch, count in sorted(architectures.items())},
        "signed_package_count": signed,
        "unsigned_package_count": unsigned,
        "signature_key_ids": sorted(key_ids),
    }


def _read_rpm_ndb_database(path: Path) -> dict:
    """Read RPM header blobs from an RPM ndb ``Packages.db`` file."""
    raw = path.read_bytes()
    if len(raw) < 32:
        raise OciError("RPMDB_NDB_INVALID", f"{path.name}: truncated header")
    magic, _version, _gen, slotnpages = struct.unpack_from("<4sIII", raw, 0)
    if magic != b"RpmP":
        raise OciError("RPMDB_NDB_INVALID", f"{path.name}: bad magic {magic!r}")
    if slotnpages < 1 or slotnpages * 4096 > len(raw):
        raise OciError("RPMDB_NDB_INVALID", f"{path.name}: invalid slotnpages={slotnpages}")

    blobs: list[bytes] = []
    total_slots = (slotnpages * 4096) // 16
    for slot_index in range(2, total_slots):
        slot_offset = slot_index * 16
        smagic, pkgidx, blkoff, blkcnt = struct.unpack_from("<4sIII", raw, slot_offset)
        if smagic != b"Slot" or pkgidx == 0 or blkoff == 0 or blkcnt == 0:
            continue
        blob_offset = blkoff * 16
        if blob_offset + 16 > len(raw):
            raise OciError("RPMDB_NDB_INVALID", f"{path.name}: blob offset overflow {blob_offset}")
        bmagic, bpkgidx, _bgen, blen = struct.unpack_from("<4sIII", raw, blob_offset)
        if bmagic != b"BlbS" or bpkgidx != pkgidx:
            raise OciError("RPMDB_NDB_INVALID", f"{path.name}: invalid blob header at {blob_offset}")
        if blob_offset + 16 + blen > len(raw):
            raise OciError("RPMDB_NDB_INVALID", f"{path.name}: truncated blob at {blob_offset}")
        blobs.append(raw[blob_offset + 16 : blob_offset + 16 + blen])
    return _parse_rpm_header_blobs(blobs)


def _read_rpm_database(path: Path) -> dict:
    with path.open("rb") as stream:
        magic = stream.read(4)
    if magic == b"RpmP":
        return _read_rpm_ndb_database(path)

    database = sqlite3.connect(f"file:{path.as_posix()}?mode=ro&immutable=1", uri=True)
    try:
        tables = {row[0] for row in database.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if "Packages" not in tables:
            raise OciError("RPMDB_TABLE_MISSING", "Packages")
        columns = [row[1] for row in database.execute("PRAGMA table_info(Packages)")]
        if "blob" not in columns:
            raise OciError("RPMDB_COLUMN_MISSING", ",".join(columns))
        rows = [row[0] for row in database.execute("SELECT blob FROM Packages")]
    finally:
        database.close()
    return _parse_rpm_header_blobs(rows)


# -- GnuPG helpers ---------------------------------------------------------- #
def _gpg_binary() -> str:
    gpg = shutil.which("gpg")
    if not gpg:
        raise OciError("GPG_UNAVAILABLE", "gpg not found on PATH")
    return gpg


def _gpg_command(home: Path) -> list[str]:
    # ``--homedir .`` with cwd=home keeps GnuPG away from the system keyring and
    # from any non-ASCII absolute path on Windows.
    return [_gpg_binary(), "--no-options", "--homedir", ".", "--batch", "--no-tty", "--no-auto-key-retrieve",
            "--no-auto-key-import", "--disable-dirmngr"]


def _utc_date(timestamp: str) -> str | None:
    return datetime.fromtimestamp(int(timestamp), timezone.utc).date().isoformat() if timestamp else None


CLEARSIGNED_BANNER = "-----BEGIN PGP SIGNED MESSAGE-----"


def checksum_entry(checksum_text: str, archive_name: str) -> tuple[str, int | None]:
    """Return the SHA-256 digest (BSD or GNU sha256sum format) and optional byte count."""
    digest = None
    for line in checksum_text.splitlines():
        stripped = line.strip()
        bsd = re.match(r"SHA256 \((.+)\) = ([0-9a-fA-F]{64})$", stripped)
        if bsd and bsd.group(1) == archive_name:
            digest = bsd.group(2).lower()
            break
        gnu = re.match(r"([0-9a-fA-F]{64}) [ *](.+)$", stripped)
        if gnu and gnu.group(2) == archive_name:
            digest = gnu.group(1).lower()
            break
    if digest is None:
        raise OciError("CHECKSUM_ENTRY_MISSING", archive_name)
    size = None
    for line in checksum_text.splitlines():
        size_match = re.match(r"# (.+): ([0-9]+) bytes$", line.strip())
        if size_match and size_match.group(1) == archive_name:
            size = int(size_match.group(2))
            break
    return digest, size


def _gpg_statuses(output: str) -> list[list[str]]:
    return [
        line.removeprefix("[GNUPG:] ").split()
        for line in output.splitlines()
        if line.startswith("[GNUPG:] ")
    ]


def _gpg_accept(status_rows: list[list[str]], *, expected_fingerprint: str, returncode: int) -> dict:
    states = {row[0] for row in status_rows}
    rejected = {"BADSIG", "ERRSIG", "EXPSIG", "EXPKEYSIG", "REVKEYSIG", "KEYREVOKED", "NO_PUBKEY", "NODATA"}
    valid = [row for row in status_rows if row[:1] == ["VALIDSIG"]]
    if returncode or "GOODSIG" not in states or len(valid) != 1 or states & rejected:
        raise OciError("CHECKSUM_SIGNATURE_INVALID", ", ".join(sorted(states)))
    signer = valid[0][1]
    primary = valid[0][10] if len(valid[0]) > 10 else signer
    if primary != expected_fingerprint.upper():
        raise OciError("RELEASE_SIGNER_MISMATCH", primary)
    return {"signer_fingerprint": signer, "primary_fingerprint": primary,
            "signed_on": _utc_date(valid[0][3])}


def verify_clearsigned_checksum(
    archive: Path, checksum: Path, release_key: Path, *, expected_fingerprint: str
) -> dict:
    """Verify a clearsigned CHECKSUM file and the entry it makes for ``archive``.

    Fedora signs its release ``-CHECKSUM`` files in place (RFC 4880 clearsigned
    message) instead of publishing a detached ``.asc``, so the payload is compared
    after GnuPG has authenticated the same bytes it hands back.
    """
    archive_sha256 = sha256_file(archive)
    checksum_bytes = checksum.read_bytes()
    if not checksum_bytes.lstrip().startswith(CLEARSIGNED_BANNER.encode("utf-8")):
        raise OciError("CHECKSUM_NOT_CLEARSIGNED", checksum.name)

    with tempfile.TemporaryDirectory(prefix="orchestella-fedora-gpg-") as directory:
        home = Path(directory)
        (home / "CHECKSUM").write_bytes(checksum_bytes)
        (home / "release.key").write_bytes(release_key.read_bytes())
        command = _gpg_command(home)
        imported = subprocess.run(command + ["--import", "release.key"], cwd=home, capture_output=True)
        if imported.returncode:
            raise OciError("RELEASE_KEY_IMPORT_FAILED", "release key")
        checked = subprocess.run(
            # ``--decrypt`` on a clearsigned file writes the authenticated plaintext to
            # stdout while ``--status-fd 2`` reports GOODSIG/VALIDSIG on stderr.
            command + ["--status-fd", "2", "--decrypt", "CHECKSUM"],
            cwd=home, capture_output=True, encoding="utf-8", errors="replace",
        )

    accepted = _gpg_accept(_gpg_statuses(checked.stderr), expected_fingerprint=expected_fingerprint,
                           returncode=checked.returncode)
    declared, declared_size = checksum_entry(checked.stdout, archive.name)
    if declared != archive_sha256:
        raise OciError("CHECKSUM_MISMATCH", f"{archive_sha256} != {declared}")
    if declared_size is not None and declared_size != archive.stat().st_size:
        raise OciError("CHECKSUM_SIZE_MISMATCH", f"{archive.stat().st_size} != {declared_size}")
    return {
        "verified": True,
        "format": "clearsigned",
        **accepted,
        "signature_sha256": sha256_bytes(checksum_bytes),
        "checksum_sha256": sha256_bytes(checksum_bytes),
        "release_key_sha256": sha256_file(release_key),
        "archive_sha256": archive_sha256,
        "archive_size_bytes": archive.stat().st_size,
    }


def key_fingerprints(data: bytes, name: str) -> dict:
    """Primary-key fingerprints for a public key file, inside a throwaway home."""
    with tempfile.TemporaryDirectory(prefix="orchestella-gpg-") as directory:
        home = Path(directory)
        (home / "key.asc").write_bytes(data)
        result = subprocess.run(
            _gpg_command(home) + ["--with-colons", "--show-keys", "key.asc"],
            cwd=home, capture_output=True, encoding="utf-8", errors="replace",
        )
    fingerprints = []
    for line in result.stdout.splitlines():
        if line.startswith("fpr:"):
            fingerprints.append(line.split(":")[9])
    record = {
        "name": name,
        "sha256": sha256_bytes(data),
        "primary_fingerprints": sorted(fingerprints),
        "parse_status": "parsed" if result.returncode == 0 and fingerprints else "unparsed",
    }
    if record["parse_status"] == "unparsed":
        noise = ("keybox", "keyring", "trustdb", "created", "homedir", "directory")
        message = next(
            (line for line in result.stderr.splitlines()
             if line.strip() and not any(word in line.lower() for word in noise)),
            "",
        )
        record["parse_error"] = message.removeprefix("gpg: ")[:200]
    return record


def verify_detached_checksum(
    archive: Path, checksum: Path, signature: Path, release_key: Path, *, expected_fingerprint: str
) -> dict:
    """Verify a detached OpenPGP signature over a CHECKSUM file and the line it makes."""
    archive_sha256 = sha256_file(archive)
    checksum_bytes = checksum.read_bytes()
    checksum_sha256 = sha256_bytes(checksum_bytes)

    with tempfile.TemporaryDirectory(prefix="orchestella-rocky-gpg-") as directory:
        home = Path(directory)
        (home / "CHECKSUM").write_bytes(checksum_bytes)
        (home / "CHECKSUM.asc").write_bytes(signature.read_bytes())
        (home / "release.key").write_bytes(release_key.read_bytes())
        command = _gpg_command(home)
        imported = subprocess.run(command + ["--import", "release.key"], cwd=home, capture_output=True)
        if imported.returncode:
            raise OciError("RELEASE_KEY_IMPORT_FAILED", "release key")
        checked = subprocess.run(
            command + ["--status-fd", "1", "--verify", "CHECKSUM.asc", "CHECKSUM"],
            cwd=home, capture_output=True, encoding="utf-8", errors="replace",
        )
    accepted = _gpg_accept(_gpg_statuses(checked.stdout), expected_fingerprint=expected_fingerprint,
                           returncode=checked.returncode)
    declared, declared_size = checksum_entry(checksum_bytes.decode("utf-8"), archive.name)
    if declared != archive_sha256:
        raise OciError("CHECKSUM_MISMATCH", f"{archive_sha256} != {declared}")
    archive_size = archive.stat().st_size
    if declared_size is not None and declared_size != archive_size:
        raise OciError("CHECKSUM_SIZE_MISMATCH", f"{archive_size} != {declared_size}")
    return {
        "verified": True,
        "format": "detached",
        **accepted,
        "signature_sha256": sha256_file(signature),
        "checksum_sha256": checksum_sha256,
        "release_key_sha256": sha256_file(release_key),
        "archive_sha256": archive_sha256,
        "archive_size_bytes": archive_size,
    }


# --------------------------------------------------------------------------- #
# Full inspection
# --------------------------------------------------------------------------- #
def _package_manager_facts(entries: dict[str, dict]) -> dict:
    """Which package manager backs the rootfs: dnf4, dnf5, or zypper."""
    resolutions = {}
    for path in PACKAGE_MANAGER_PATHS:
        resolution = _resolve(entries, "/" + path)
        resolutions[path] = {
            "present": resolution["present"],
            "resolved": resolution["resolved"],
            "terminal_type": resolution.get("terminal_type"),
        }
    resolved = resolutions["usr/bin/dnf"]["resolved"]
    zypper = _resolve(entries, "/usr/bin/zypper")
    if zypper["present"] and not resolutions["usr/bin/dnf"]["present"]:
        resolutions["usr/bin/zypper"] = {
            "present": zypper["present"],
            "resolved": zypper["resolved"],
            "terminal_type": zypper.get("terminal_type"),
        }
        return {
            "dnf_resolved_to": resolved,
            "dnf5_is_default": resolved == "/usr/bin/dnf5",
            "zypper_resolved_to": zypper["resolved"],
            "zypper_is_default": True,
            "binary_resolutions": resolutions,
        }
    return {
        "dnf_resolved_to": resolved,
        "dnf5_is_default": resolved == "/usr/bin/dnf5",
        "binary_resolutions": resolutions,
    }


def _labeling_granularity(label_count: int, regular_file_count: int) -> str:
    """Bucket a tree by how much of it carries a ``security.selinux`` xattr.

    An SELinux-labelled filesystem labels *every* entry it contains: directories,
    symlinks, device nodes and regular files all get a context.  Regular files
    are the dominant population of a distro userspace and are always a subset of
    the labelled set, so ``label_count >= regular_file_count`` is a conservative
    lower bound for "the whole tree is labelled".  Anything strictly between zero
    and that bound means part of the archive lost its xattrs (a repack without
    ``--xattrs`` is the usual cause), which is exactly the silent degradation the
    lock has to be able to pin, so it gets its own bucket instead of being
    rounded up to "full".
    """
    if label_count == 0:
        return "none"
    if regular_file_count == 0 or label_count >= regular_file_count:
        return "full"
    return "partial"


def distro_policy_facts(inspection: dict) -> dict:
    """Project the SELinux readiness facts a lock declares as its ``distro_policy``.

    Shared by the builder (which records the block) and the verifier (which
    recomputes it from the artifact), so a declared policy is always compared
    against the same derivation.
    """
    policy = inspection["selinux_policy"]
    return {
        "selinux_config": {
            "present": policy["config_present"],
            "SELINUX": policy["selinux"],
            "SELINUXTYPE": policy["selinux_type"],
        },
        "selinux_policy_store": {
            "path": policy["policy_store_path"],
            "present": policy["policy_store_present"],
            "policy_files": policy["policy_files"],
        },
        "label_count": policy["label_count"],
        "labeling_granularity": policy["labeling_granularity"],
    }


def inspect_rootfs(path: Path) -> dict:
    """Recompute every verifiable fact about a frozen rootfs tar.gz."""
    reject_unconverted_disk_image(path)
    entries: dict[str, dict] = {}
    entry_count = 0
    file_payload_bytes = 0
    tar_payload_bytes = 0
    file_types: dict[bytes, int] = {}
    pax_keys: set[str] = set()
    whiteouts: list[str] = []
    texts: dict[str, str] = {}
    repo_files: dict[str, str] = {}
    key_files: dict[str, bytes] = {}
    rpmdb_path: Path | None = None
    rpmdb_entry: str | None = None

    wanted_text = {"usr/lib/os-release", "etc/os-release", "etc/selinux/config"}
    rpm_database: dict | None = None
    executable_arm64_init = False
    selinux_label_count = 0
    selinux_policy_files: list[dict] = []
    with tarfile.open(path, mode="r|gz", bufsize=1024 * 1024) as archive:
        for member in archive:
            entry_count += 1
            name = _normalise(member.name)
            file_types[member.type] = file_types.get(member.type, 0) + 1
            pax_keys.update(key for key in member.pax_headers if ".xattr." in key or ".acl." in key)
            if any(key.endswith(".xattr.security.selinux") for key in member.pax_headers):
                selinux_label_count += 1
            tar_payload_bytes += (getattr(member, "offset_data", member.offset + 512) - member.offset)
            tar_payload_bytes += ((member.size + 511) // 512) * 512 if member.isreg() else 0
            if member.isreg():
                file_payload_bytes += member.size
            if _is_whiteout(name):
                whiteouts.append(name)
            entries[name] = {
                "type": member.type,
                "mode": member.mode,
                "uid": member.uid,
                "gid": member.gid,
                "mtime": member.mtime,
                "size": member.size,
                "linkname": member.linkname,
            }
            if name in wanted_text and member.isfile():
                texts[name] = _read_member(archive, member).decode("utf-8", "replace")
            if (member.isfile() and name.startswith("etc/selinux/targeted/policy/")
                    and name.rsplit("/", 1)[-1].startswith("policy.")):
                selinux_policy_files.append({"path": name, "size_bytes": member.size})
            if name == "usr/lib/systemd/systemd" and member.isfile():
                elf = _read_member(archive, member, 20)
                executable_arm64_init = (bool(member.mode & 0o111)
                                         and elf.startswith(b"\x7fELF\x02\x01")
                                         and elf[18:20] == b"\xb7\x00")
            # dnf5 reads /usr/share/dnf5/repos.d as a default reposdir, which is
            # where Fedora >= 41 ships the distribution repository definitions.
            if name.startswith(REPO_DIRECTORIES) and name.endswith(".repo") and member.isfile():
                repo_files[name] = _read_member(archive, member).decode("utf-8", "replace")
            if name.startswith("etc/pki/rpm-gpg/") and member.isfile() and name.rsplit("/", 1)[-1].startswith("RPM-GPG-KEY"):
                key_files[name] = _read_member(archive, member)
            # Fedora >= 41 ships the distribution keys under /usr/share/pki/rpm-gpg.
            if name.startswith("usr/share/pki/rpm-gpg/") and member.isfile() \
                    and name.rsplit("/", 1)[-1].startswith("RPM-GPG-KEY"):
                key_files[name] = _read_member(archive, member)
            # openSUSE ships RPM GPG public keys under /usr/lib/rpm/gnupg/keys.
            if name.startswith("usr/lib/rpm/gnupg/keys/") and member.isfile() \
                    and name.rsplit("/", 1)[-1].startswith("gpg-pubkey-") and name.endswith(".asc"):
                key_files[name] = _read_member(archive, member)
            if name in RPMDB_ENTRY_PATHS and member.isfile() and rpm_database is None:
                with tempfile.TemporaryDirectory(prefix="orchestella-rpmdb-") as directory:
                    database_file = Path(directory) / Path(name).name
                    with archive.extractfile(member) as stream, database_file.open("wb") as sink:  # type: ignore[arg-type]
                        shutil.copyfileobj(stream, sink)
                    rpm_database = _read_rpm_database(database_file)
                    rpmdb_entry = name

    if rpm_database is None:
        disk_entry = next(
            (
                entry_name for entry_name, meta in entries.items()
                if meta["type"] == tarfile.REGTYPE and entry_name.lower().endswith(_DISK_IMAGE_SUFFIXES)
            ),
            None,
        )
        if disk_entry is not None:
            raise OciError("UNCONVERTED_DISK_IMAGE", f"{path.name}: archive contains {disk_entry}")
        raise OciError("RPMDB_MISSING", " or ".join(RPMDB_ENTRY_PATHS))
    rpm_database["database_path"] = rpmdb_entry

    init_mode = _resolve(entries, "/sbin/init")
    if init_mode["present"]:
        init_mode.update({
            "systemd_included": init_mode["resolved"] == "/usr/lib/systemd/systemd",
            "executable_arm64": executable_arm64_init,
            "expected_target": "/usr/lib/systemd/systemd",
            "expectation": "systemd",
        })
        init_mode.pop("terminal_type", None)
    else:
        init_mode = {
            "path": "/sbin/init",
            "present": False,
            "resolved": None,
            "chain": init_mode.get("chain", []),
            "expected_target": None,
            "systemd_included": False,
            "executable_arm64": False,
            "expectation": "absent",
            "absent_reason": "container base image ships no init executable",
        }

    os_release_text = texts.get("usr/lib/os-release") or texts.get("etc/os-release")
    if os_release_text is None:
        raise OciError("OS_RELEASE_MISSING", "/etc/os-release")
    os_release = _parse_os_release(os_release_text)
    if "VERSION_ID" not in os_release:
        raise OciError("OS_RELEASE_INVALID", "VERSION_ID")

    repositories: list[dict] = []
    for name in sorted(repo_files):
        repositories.extend(_parse_repo_file(repo_files[name], name))
    repositories.sort(key=lambda repo: (repo["id"], repo["source_file"]))
    repository_manifest = json.dumps(repositories, sort_keys=True, separators=(",", ":")).encode("utf-8")

    pm_facts = _package_manager_facts(entries)
    pm_entry = "usr/bin/zypper" if pm_facts.get("zypper_is_default") else "usr/bin/dnf"
    required = {}
    for name, path_ in (
        (pm_entry, "/" + pm_entry),
        ("usr/bin/rpm", "/usr/bin/rpm"),
        (rpmdb_entry or RPMDB_ENTRY_PATHS[-1], "/" + (rpmdb_entry or RPMDB_ENTRY_PATHS[-1])),
    ):
        resolution = _resolve(entries, path_)
        required[name] = {
            "present": resolution["present"],
            "resolved": resolution["resolved"],
            "terminal_type": resolution.get("terminal_type"),
        }

    selinux = _parse_selinux(texts.get("etc/selinux/config", ""))
    regular_file_count = file_types.get(tarfile.REGTYPE, 0)
    return {
        "entry_count": entry_count,
        "file_payload_bytes": file_payload_bytes,
        "tar_payload_bytes": tar_payload_bytes,
        "gzip_member_count": _gzip_member_count(path),
        "regular_file_count": regular_file_count,
        "directory_count": file_types.get(tarfile.DIRTYPE, 0),
        "symlink_count": file_types.get(tarfile.SYMTYPE, 0),
        "hardlink_count": file_types.get(tarfile.LNKTYPE, 0),
        "whiteout_entry_count": len(whiteouts),
        "has_extended_attributes": any(".xattr." in key for key in pax_keys),
        "has_acls": any(".acl." in key for key in pax_keys),
        "init_mode": init_mode,
        "required_entries": required,
        "os_release": os_release,
        "selinux": selinux,
        "selinux_label_count": selinux_label_count,
        "selinux_policy": {
            "config_path": "etc/selinux/config",
            "config_present": "etc/selinux/config" in texts,
            "selinux": selinux.get("SELINUX"),
            "selinux_type": selinux.get("SELINUXTYPE"),
            "policy_files": sorted(selinux_policy_files, key=lambda item: item["path"]),
            "policy_store_path": SELINUX_POLICY_STORE,
            "policy_store_present": SELINUX_POLICY_STORE in entries or any(
                name.startswith(SELINUX_POLICY_STORE + "/") for name in entries),
            "label_count": selinux_label_count,
            "labeling_granularity": _labeling_granularity(selinux_label_count, regular_file_count),
        },
        "package_manager_facts": pm_facts,
        "repositories": repositories,
        "repository_manifest_sha256": sha256_bytes(repository_manifest),
        "gpg_keys": [key_fingerprints(key_files[name], name) for name in sorted(key_files)],
        "rpm_database": rpm_database,
    }


def _gzip_member_count(path: Path) -> int:
    count = 0
    with path.open("rb") as stream:
        rest = stream.read()
    while rest:
        decompressor = zlib.decompressobj(31)
        count += 1
        try:
            while not decompressor.eof:
                chunk, rest = rest[:65536], rest[65536:]
                if not chunk:
                    raise OciError("GZIP_TRUNCATED", f"{count}")
                decompressor.decompress(chunk)
        except zlib.error as error:
            raise OciError("GZIP_INVALID", f"member {count}: {error}") from error
        rest = decompressor.unused_data + rest
    return count


def artifact_facts(path: Path, inspection: dict | None = None) -> dict:
    inspection = inspection or inspect_rootfs(path)
    return {
        "file_name": path.name,
        "size_bytes": path.stat().st_size,
        "sha256": sha256_file(path),
        "entry_count": inspection["entry_count"],
        "tar_payload_bytes": inspection["tar_payload_bytes"],
        "gzip_member_count": inspection["gzip_member_count"],
        "file_payload_bytes": inspection["file_payload_bytes"],
    }
