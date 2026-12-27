# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline dual-root control inputs. No APK path or Android permissions are added."""
import hashlib
import itertools
import lzma
from pathlib import Path
import shutil
import subprocess

from build import checked


# Sources and trust chains are documented in README.md. Only these pinned inputs
# may be unpacked into a fresh temporary tree or executed in the Linux guest.
PINS = {
    "alpine.tar.gz": "4d3f80afaebd447c5591a63a73bde380a149fe8b2d85488cafabb2ff97551f50",
    "debian.tar.xz": "e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91",
    "tree.apk": "c418246d31557331f188b8bb01201323ad08d4466dbd8636ceba07c701f2776d",
    "hello.deb": "7a917c7f44fbd3373dff0f35a0b6bdf8ef564ff90579d8b130ff52fbf33fce1f",
}


def verify_debian(inputs, root):
    keyring = root / "usr/share/keyrings/debian-archive-keyring.pgp"
    release = inputs / "InRelease"
    signed = subprocess.check_output(["gpgv", "--keyring", keyring, "--output", "-", release])
    index = inputs / "Packages.xz"
    digest = hashlib.sha256(index.read_bytes()).hexdigest()
    lines = signed.decode("utf-8").splitlines()
    if "Codename: trixie" not in lines or not any(
        line.split() == [digest, str(index.stat().st_size), "main/binary-arm64/Packages.xz"] for line in lines
    ):
        raise ValueError("wrong signed suite or index")
    with lzma.open(index, "rt", encoding="utf-8") as records:
        for line in records:
            if line != "Package: hello\n":
                continue
            record = set(itertools.takewhile(lambda field: field != "\n", records))
            if {"Version: 2.10-5\n", "Architecture: arm64\n", "SHA256: " + PINS["hello.deb"] + "\n"} <= record:
                return
            break
    raise ValueError("hello not found in signed index")


def verify_inputs(inputs):
    for filename, digest in PINS.items():
        path = inputs / filename
        checked(path.read_bytes(), digest)


def prepare(inputs, work):
    verify_inputs(inputs)
    work.mkdir()
    for name, archive in (("alpine", "alpine.tar.gz"), ("debian", "debian.tar.xz")):
        folder = work / name
        folder.mkdir()
        subprocess.run(["tar", "--no-same-owner", "--no-same-permissions", "--exclude=./dev/*",
                        "--exclude=dev/*", "-xf", inputs / archive], cwd=folder, check=True)
    verify_debian(inputs, work / "debian")
    for name, package in (("alpine", "tree.apk"), ("debian", "hello.deb")):
        tmp = work / name / "tmp"
        if tmp.is_symlink() or not tmp.is_dir() or (tmp / package).exists():
            raise ValueError("bad fixture temp directory")
        shutil.copyfile(inputs / package, tmp / package)


def append_roots(inputs: Path, root: Path, ram: Path):
    work = root / "fixtures"
    work.mkdir()
    prepare(inputs, work / "pair")
    names = subprocess.check_output(["find", "pair", "-print0"], cwd=work)
    with ram.open("ab") as sink, subprocess.Popen(["gzip", "-1"], stdin=subprocess.PIPE, stdout=sink) as gzip:
        subprocess.run(["cpio", "--quiet", "--null", "-o", "-H", "newc", "--owner=1001:1001"],
                       input=names, cwd=work, stdout=gzip.stdin, check=True)
        gzip.stdin.close()
        if gzip.wait() != 0:
            raise RuntimeError("root compression failed")
