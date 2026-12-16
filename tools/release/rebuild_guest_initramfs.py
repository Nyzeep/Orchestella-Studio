#!/usr/bin/env python3
"""Recreate the historical newc layout with locally rebuilt, replaceable programs."""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
import stat


def digest(data):
    return hashlib.sha256(data).hexdigest()


def unpack(archive):
    """Keep all newc metadata and links. Omit every ELF payload from the source tree."""
    raw = gzip.decompress(archive)
    pos, layout, sources, binaries = 0, [], {}, {}
    while pos + 110 <= len(raw):
        header = raw[pos:pos + 110]
        if header[:6] != b"070701":
            raise ValueError("expected newc")
        fields = [int(header[n:n + 8], 16) for n in range(6, 110, 8)]
        end = pos + 110 + fields[11]
        name = raw[pos + 110:end - 1].decode()
        if name.startswith("/") or ".." in name.split("/") or "\0" in name:
            raise ValueError("unsafe cpio member")
        start = (end + 3) & ~3
        data = raw[start:start + fields[6]]
        pos = (start + fields[6] + 3) & ~3
        item = {"name": name, "fields": fields}
        if stat.S_ISREG(fields[1]):
            key = name.removeprefix("./")
            if data.startswith(b"\x7fELF"):
                binaries[key] = data
                item["binary"] = digest(data)
            else:
                sources["root/" + key] = data
        else:
            item["link"] = data.decode("utf-8")
        layout.append(item)
        if name == "TRAILER!!!":
            if any(raw[pos:]):
                raise ValueError("unexpected cpio trailer")
            return layout, sources, binaries
    raise ValueError("missing cpio trailer")


def repack(layout, read):
    output = bytearray()
    for item in layout:
        name = item["name"].encode() + b"\0"
        fields = item["fields"].copy()
        data = item["link"].encode() if "link" in item else read(item)
        fields[6] = len(data)
        output.extend(b"070701" + b"".join(f"{n:08x}".encode() for n in fields) + name)
        output.extend(b"\0" * (-len(output) % 4))
        output.extend(data)
        output.extend(b"\0" * (-len(output) % 4))
    output.extend(b"\0" * (-len(output) % 512))
    blob = gzip.compress(bytes(output), compresslevel=9, mtime=0)
    # The original archive was emitted with the NTFS gzip OS byte.
    return blob[:9] + b"\x0a" + blob[10:]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, required=True, help="built initramfs staging root")
    parser.add_argument("--agent", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--modified", action="store_true", help="permit local changes for a custom build")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent
    layout = json.loads((root / "layout.json").read_text())
    if not args.modified and digest((args.base / "etc/mke2fs.conf").read_bytes()) != digest(
            (root / "root/etc/mke2fs.conf").read_bytes()):
        raise ValueError("different mke2fs configuration")

    def read(item):
        name = item["name"].removeprefix("./")
        if "binary" not in item:
            return (root / "root" / name).read_bytes()
        path = args.agent if name == "opt/droidlayer/guest-agent" else args.base / name
        data = path.read_bytes()
        if not args.modified and digest(data) != item["binary"]:
            raise ValueError("different executable: " + name)
        return data

    blob = repack(layout, read)
    expected = json.loads((root / "guest-agent-runtime-update.json").read_text())["bundleSha256"]
    if not args.modified and digest(blob) != expected:
        raise ValueError("different initramfs")
    args.output.write_bytes(blob)
    print(digest(blob), args.output.name)


if __name__ == "__main__":
    main()
