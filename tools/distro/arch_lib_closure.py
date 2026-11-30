"""Compute the dynamic-library closure of an Arch bustub binary inside a tar.gz rootfs."""

import struct
import sys
import tarfile
from collections import defaultdict


def needed(blob: bytes) -> list[str]:
    if blob[:4] != b"\x7fELF" or blob[4] != 2:
        return []
    phoff, = struct.unpack_from("<Q", blob, 0x20)
    phentsize, phnum = struct.unpack_from("<HH", blob, 0x36)
    loads, dynamic = [], None
    for i in range(phnum):
        base = phoff + i * phentsize
        p_type, = struct.unpack_from("<I", blob, base)
        p_offset, p_vaddr, _, p_filesz, _, _ = struct.unpack_from("<QQQQQQ", blob, base + 8)
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dynamic = (p_offset, p_filesz)
    if dynamic is None:
        return []
    strtab = strsz = None
    wanted = []
    for i in range(dynamic[1] // 16):
        tag, val = struct.unpack_from("<QQ", blob, dynamic[0] + i * 16)
        if tag == 1:
            wanted.append(val)
        elif tag == 5:
            strtab = val
        elif tag == 10:
            strsz = val
        elif tag == 0:
            break
    if strtab is None:
        return []
    offset = None
    for vaddr, off, size in loads:
        if vaddr <= strtab < vaddr + size:
            offset = off + (strtab - vaddr)
            break
    if offset is None:
        return []
    end = offset + (strsz or 4096)
    names = []
    for value in wanted:
        stop = blob.index(b"\0", offset + value)
        names.append(blob[offset + value:stop].decode())
    return names


def main(path: str, entry: str) -> int:
    deps: dict[str, list[str]] = {}
    files: list[str] = []
    with tarfile.open(path, "r|gz", bufsize=1 << 20) as archive:
        for member in archive:
            name = member.name.removeprefix("./")
            if not member.isfile():
                continue
            if name.startswith("usr/lib/") and ".so" in name.rsplit("/", 1)[-1]:
                with archive.extractfile(member) as handle:
                    deps[name.rsplit("/", 1)[-1]] = needed(handle.read())
            if name == entry:
                with archive.extractfile(member) as handle:
                    deps["<entry>"] = needed(handle.read())
            if name.startswith("usr/lib/") and name.count("/") == 2:
                files.append(name.rsplit("/", 1)[-1])
    by_stem: dict[str, list[str]] = defaultdict(list)
    for name in files:
        by_stem[name.split(".so")[0]].append(name)

    resolved, pending = set(), list(deps["<entry>"])
    while pending:
        soname = pending.pop()
        if soname in resolved:
            continue
        resolved.add(soname)
        candidates = [soname] if soname in deps else by_stem.get(soname.split(".so")[0], [])
        for candidate in candidates:
            for child in deps.get(candidate, []):
                if child not in resolved:
                    pending.append(child)
    print("\n".join(sorted(resolved)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "usr/bin/bsdtar"))
