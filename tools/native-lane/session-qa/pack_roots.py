# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare an offline fixture from the same pinned inputs as the RAM control."""
import os
from pathlib import Path
import shutil
import stat
import struct
import tempfile

from vm_roots import prepare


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
