# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare an offline fixture from the same pinned inputs as the RAM control."""
import os
import io
import tarfile
from pathlib import Path
import shutil
import stat
import struct
import tempfile

from vm_roots import PINS, prepare
from build import checked


def alpine_fixture(inputs):
    """Build a single deterministic image, without extracting links on the host."""
    root = checked((inputs / "alpine.tar.gz").read_bytes(), PINS["alpine.tar.gz"])
    tree = checked((inputs / "tree.apk").read_bytes(), PINS["tree.apk"])
    sink = io.BytesIO()
    entry(sink, "alpine", 1, 0)
    links = []
    with tarfile.open(fileobj=io.BytesIO(root), mode="r:gz") as archive:
        for item in sorted(archive.getmembers(), key=lambda m: m.name):
            name = item.name.removeprefix("./")
            if not name or name == "." or name.startswith("dev/"):
                continue
            if name.startswith("/") or ".." in name.split("/") or name == "tmp/tree.apk":
                raise ValueError("invalid Alpine path")
            name = "alpine/" + name
            if item.isdir():
                entry(sink, name, 1, 0)
            elif item.isfile():
                entry(sink, name, 2 if item.mode & 0o100 else 3, item.size)
                shutil.copyfileobj(archive.extractfile(item), sink)
            elif item.issym():
                links.append((name, item.linkname.encode("utf-8")))
            else:
                raise ValueError("unsupported Alpine entry")
    entry(sink, "alpine/tmp/tree.apk", 3, len(tree))
    sink.write(tree)
    for name, target in links:
        entry(sink, name, 4, len(target))
        sink.write(target)
    sink.write(b"\0")
    return sink.getvalue()


def fixture(inputs, output):
    with tempfile.TemporaryDirectory() as folder, output.open("xb") as sink:
        work = Path(folder) / "pair"
        prepare(inputs.resolve(), work)
        # Create links last. Never follow a guest link while writing a file.
        links = []
        paths = sorted(work.rglob("*"))
        for path in paths:
            mode = path.lstat().st_mode
            if stat.S_ISLNK(mode):
                links.append(path)
            elif stat.S_ISDIR(mode):
                entry(sink, path.relative_to(work), 1, 0)
            elif stat.S_ISREG(mode):
                entry(sink, path.relative_to(work), 2 if mode & stat.S_IXUSR else 3, path.stat().st_size)
                with path.open("rb") as src:
                    shutil.copyfileobj(src, sink)
            else:
                raise ValueError("unsupported fixture entry")
        for path in links:
            target = os.readlink(path).encode("utf-8")
            entry(sink, path.relative_to(work), 4, len(target))
            sink.write(target)
        sink.write(b"\0")


def entry(sink, path, kind, length):
    name = str(path).encode("utf-8")
    if not 0 < len(name) < 4096 or not 0 <= length <= 128 * 1024 * 1024:
        raise ValueError("invalid fixture size")
    sink.write(struct.pack(">BHI", kind, len(name), length))
    sink.write(name)
