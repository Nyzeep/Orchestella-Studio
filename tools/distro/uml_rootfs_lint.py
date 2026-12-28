# SPDX-License-Identifier: GPL-3.0-or-later
"""Read-only checks of the files used by ARM64 UML trial boots. Never follow guest links."""
from dataclasses import dataclass
import gzip
import hashlib
import lzma
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import tarfile

from nixos import verify_generation as nixos


@dataclass(frozen=True)
class Layout:
    os_id: str
    version: str
    init: str
    shell: str
    programs: tuple[str, ...]
    sbin: str = "usr/sbin"
    links: tuple[tuple[str, str], ...] = ()


# Source versions and digests live in the existing registry and derivation
# locks. These paths describe the final image, never its build inputs.
DNF3 = (("usr/bin/dnf", "dnf-3"),)
LAYOUTS = {
    "ubuntu26": Layout("ubuntu", "26.04", "systemd", "dash", ("usr/bin/apt", "usr/bin/dpkg-query")),
    "void": Layout("void", "", "runit", "dash",
                   ("usr/bin/runit", "usr/bin/runit-init", "etc/runit/1", "etc/runit/2", "etc/runit/3",
                    "usr/bin/xbps-install", "usr/bin/xbps-query", "usr/bin/xbps-pkgdb", "usr/bin/bash"),
                   "usr/bin", (("usr/bin/init", "runit-init"),)),
    "chimera": Layout("chimera", "", "dinit", "sh", ("usr/bin/init", "usr/bin/dinit", "usr/bin/apk"), "usr/bin"),
    "gentoo": Layout("gentoo", "2.18", "systemd", "bash", ("usr/lib/python-exec/python-exec2", "usr/bin/python-exec2c"),
                     "usr/bin", (("usr/bin/emerge", "../lib/python-exec/python-exec2"),)),
    "fedora": Layout("fedora", "45", "systemd", "bash", ("usr/bin/dnf5", "usr/bin/rpm"),
                     links=(("usr/sbin", "bin"), ("usr/bin/dnf", "dnf5"))),
    "almalinux": Layout("almalinux", "9.9", "systemd", "bash",
                        ("usr/bin/dnf-3", "usr/bin/python3.9", "usr/bin/rpm"), links=DNF3),
    "rocky": Layout("rocky", "9.9", "systemd", "bash",
                    ("usr/bin/dnf-3", "usr/bin/python3.9", "usr/bin/rpm"), links=DNF3),
    "opensuse": Layout("opensuse-leap", "16.1", "systemd", "bash", ("usr/bin/zypper", "usr/bin/rpm")),
    "nixos": Layout("nixos", "26.11", "systemd", "", ()),  # store locations come from the system lock
}

RELEASE = "usr/lib/os-release"
MAX_METADATA = 16384
MAX_STORE_PROGRAM = 4 * 1024**2
SCRIPTS = {
    "etc/runit/1": b"/bin/sh", "etc/runit/2": b"/bin/sh", "etc/runit/3": b"/bin/sh",
    "usr/bin/init": b"/bin/sh", "usr/bin/dnf-3": b"/usr/bin/python3.9",
    "usr/lib/python-exec/python-exec2": b"/usr/bin/python-exec2c",
}


def requirements(name):
    layout = LAYOUTS[name]
    if name == "nixos":
        lock = nixos.verify_root_lock()
        base = lock["base_system_path"]
        hashes = {base[1:] + "/" + item: lock["executable_sha256"]["base_" + item]
                  for item in ("init", "activate")}
        hashes[lock["bash_path"][1:] + "/bin/bash"] = lock["executable_sha256"]["bash"]
        return {"sbin/init": base + "/init"}, hashes
    links = {"bin": "usr/bin", "sbin": layout.sbin, "etc/os-release": "../" + RELEASE, **dict(layout.links)}
    programs = {*layout.programs, "usr/bin/" + layout.shell}
    if layout.shell != "sh":
        links["usr/bin/sh"] = layout.shell
    if layout.init == "systemd":
        entry = "usr/bin" if "usr/sbin" in links else layout.sbin
        links[entry + "/init"] = "../lib/systemd/systemd"
        programs.add("usr/lib/systemd/systemd")
    return links, dict.fromkeys(programs)


def check_release(data, layout):
    if len(data) > MAX_METADATA or b"\0" in data:
        raise ValueError("Invalid os-release")
    text = data.decode("utf-8").splitlines()
    for key, expected in (("ID", layout.os_id), ("VERSION_ID", layout.version)):
        values = [line.split("=", 1)[1] for line in text if line.startswith(key + "=")]
        if key == "VERSION_ID" and layout.os_id == "void" and values:
            expected = "rolling"
        if len(values) > 1 or (expected and (len(values) != 1 or values[0] not in
                                             (expected, f'"{expected}"', f"'{expected}'"))):
            raise ValueError(f"Unexpected os-release {key}")


def check_file(name, path, programs, mode, size, stream):
    if mode & 0o022 or size <= 0:
        raise ValueError(f"Empty or writable prerequisite: {path}")
    if path == RELEASE:
        if not mode & stat.S_IROTH:
            raise ValueError("os-release is not readable by ordinary users")
        check_release(stream.read(MAX_METADATA + 1), LAYOUTS[name])
        return
    if not mode & stat.S_IXUSR or not mode & stat.S_IXOTH:
        raise ValueError(f"Missing executable bit: {path}")
    if programs[path]:
        if size > MAX_STORE_PROGRAM or hashlib.file_digest(stream, "sha256").hexdigest() != programs[path]:
            raise ValueError(f"NixOS store content mismatch: {path}")
        return
    header = stream.read(256)
    if path in SCRIPTS:
        if not mode & stat.S_IROTH or not header.startswith(b"#!" + SCRIPTS[path] + b"\n"):
            raise ValueError(f"Unreadable script or wrong interpreter: {path}")
        return
    if not (size >= 64 and header.startswith(b"\x7fELF\x02\x01\x01") and header[18:20] == b"\xb7\x00"):
        raise ValueError(f"Expected AArch64 ELF: {path}")


def inspect_directory(root, name):
    """Inspect a quiescent POSIX directory. Do not resolve /nix/store against the host."""
    if os.name != "posix" or root.is_symlink() or not root.is_dir():
        raise ValueError("Expected a real POSIX root directory")
    links, programs = requirements(name)
    files = set(programs)
    if name != "nixos":
        files.add(RELEASE)
    for item in sorted(links.keys() | files):
        path = root
        for part in item.split("/")[:-1]:
            path /= part
            if not stat.S_ISDIR(path.lstat().st_mode):
                raise ValueError(f"Unexpected guest path component: {item}")
        path = root / item
        info = path.lstat()
        if item in links:
            if not stat.S_ISLNK(info.st_mode) or os.readlink(path) != links[item]:
                raise ValueError(f"Incorrect guest link: {item}")
        else:
            if not stat.S_ISREG(info.st_mode):
                raise ValueError(f"Expected regular file: {item}")
            with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "rb") as stream:
                if not os.path.samestat(info, os.fstat(stream.fileno())):
                    raise ValueError("Guest file changed during inspection")
                check_file(name, item, programs, info.st_mode, info.st_size, stream)
    return dict(links=len(links), executable_files=len(programs))


def inspect_tar(source, name):
    """One forward pass, bounded selected reads. Do not unpack, chmod or run any entry."""
    if name == "nixos":
        raise ValueError("NixOS requires the locked squashfs")
    links, programs = requirements(name)
    missing = links.keys() | programs.keys() | {RELEASE}
    parents = {str(parent) for entry in missing for parent in PurePosixPath(entry).parents}
    seen = set()
    payload = 0
    # Feed an uncompressed stream to tarfile to bound its read-ahead on
    # highly compressible entries, including runs of zeroes.
    codec = lzma if name in ("void", "ubuntu26", "gentoo") else gzip
    with codec.open(source, "rb") as raw, tarfile.open(fileobj=raw, mode="r|", bufsize=65536) as archive:
        for entry in archive:
            # Python <3.13 caches TarInfo even in stream mode.
            archive.members.clear()
            path = entry.name.removeprefix("./")
            if path == "." and entry.isdir():
                continue
            if (not path or len(path) > 4096 or any(p in ("", ".", "..") for p in path.split("/"))
                    or re.search(r"[\x00-\x1f\x7f]|\\(?!x[0-9a-fA-F]{2})", path) or path in seen):
                raise ValueError("Unsafe or duplicate archive entry")
            seen.add(path)
            payload += entry.size
            if len(seen) > 150000 or entry.size < 0 or payload > 3 * 1024**3:
                raise ValueError("Trial archive exceeds inspection limits")
            if path in parents and not entry.isdir():
                raise ValueError(f"Unexpected archive parent: {path}")
            if path not in missing:
                continue
            if entry.uid != 0 or entry.gid != 0:
                raise ValueError(f"Unexpected prerequisite owner: {path}")
            if path in links:
                if not entry.issym() or entry.linkname != links[path]:
                    raise ValueError(f"Incorrect guest link: {path}")
            else:
                if not entry.isfile():
                    raise ValueError(f"Expected regular file: {path}")
                with archive.extractfile(entry) as stream:
                    check_file(name, path, programs, entry.mode, entry.size, stream)
            missing.remove(path)
    if missing:
        raise ValueError(f"Missing prerequisites: {sorted(missing)}")
    return dict(entries=len(seen), payload_bytes=payload, links=len(links), executable_files=len(programs))


def inspect_squashfs(source):
    """Call only after the complete NixOS image pin is verified."""
    links, programs = requirements("nixos")
    # List only locked paths. Reading scripts with -cat avoids writing an
    # activation-owned /etc tree or following absolute symlinks on the host.
    def read(*args):
        return subprocess.check_output(["unsquashfs", "-processors", "1", *args],
                                       stderr=subprocess.PIPE, timeout=60)
    rows = read("-lln", source.resolve(), *links, *programs).decode().splitlines()
    entries = [row.split(maxsplit=5) for row in rows if row.startswith(("-", "l"))]
    for path, target in links.items():
        if sum(r[0].startswith("l") and r[-1] == f"squashfs-root/{path} -> {target}" for r in entries) != 1:
            raise ValueError("Unexpected NixOS init link")
    for path, digest in programs.items():
        files = [row for row in entries if row[-1] == "squashfs-root/" + path]
        if (len(files) != 1 or files[0][:2] != ["-r-xr-xr-x", "0/0"]
                or not 0 < int(files[0][2]) <= MAX_STORE_PROGRAM
                or hashlib.sha256(read("-cat", source.resolve(), path)).hexdigest() != digest):
            raise ValueError(f"Invalid locked NixOS program: {path}")
    return dict(links=len(links), executable_files=len(programs))
