#!/usr/bin/env python3
"""Read-only guest attribution check. Does not verify signatures or approve publication."""

import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import stat
import tarfile
import zipfile
import zlib


LOCK = Path(__file__).with_name("guest_agent_runtime.json")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def agent_from_newc(raw, path, other_count):
    """Accept one executable, not a hard link, in one bounded newc stream."""
    pos = count = 0
    agent = None
    while pos + 110 <= len(raw):
        header = raw[pos:pos + 110]
        require(re.fullmatch(rb"070701[0-9a-fA-F]{104}", header), "bad newc header")
        fields = [int(header[i:i + 8], 16) for i in range(6, 110, 8)]
        start = pos + 110
        end = start + fields[11]
        require(1 < fields[11] <= 4096 and end <= len(raw), "bad newc path size")
        require(raw[end - 1] == 0 and b"\0" not in raw[start:end - 1], "bad newc path")
        name = raw[start:end - 1].decode("utf-8")
        data = (end + 3) & ~3
        stop = data + fields[6]
        pos = (stop + 3) & ~3
        require(pos <= len(raw), "truncated newc payload")
        if name == "TRAILER!!!":
            require(not fields[6] and not any(raw[pos:]), "bad newc trailer")
            require(agent is not None, "missing guest-agent")
            require(count == other_count + 1, "unexpected newc entry count")
            return agent
        count += 1
        if name == path:
            require(agent is None, "duplicate guest-agent")
            require(stat.S_ISREG(fields[1]) and fields[1] & 0o111 and fields[4] == 1,
                    "guest-agent is not a standalone executable")
            agent = raw[data:stop]
    raise ValueError("missing newc trailer")


def entry(archive, name, limit=4 << 20):
    info = archive.getinfo(name)
    require(info.file_size <= limit, "oversized " + name)
    return archive.read(info)


def check_text(text, expected, separator):
    lines = text.splitlines()
    for field, value in expected.items():
        key = field + separator
        require([line for line in lines if line.startswith(key)] == [key + str(value)],
                "missing, duplicate or stale attribution: " + field)


def check_apk(archive, pin):
    names = archive.namelist()
    require(len(names) == len(set(names)), "duplicate APK entry")
    blob = entry(archive, "initramfs.cpio.gz", 16 << 20)
    require(digest(blob) == pin["initramfs_sha256"], "wrong initramfs")
    with gzip.GzipFile(fileobj=io.BytesIO(blob)) as stream:
        raw = stream.read((32 << 20) + 1)
    require(len(raw) <= 32 << 20, "oversized newc")
    agent = agent_from_newc(raw, pin["path"], pin["preserved_other_entries"])
    require(len(agent) == pin["agent_bytes"] and digest(agent) == pin["agent_sha256"],
            "packaged guest-agent mismatch")
    notice = entry(archive, "assets/NOTICE.GUEST-RUNTIME").decode("utf-8")
    check_text(notice, {
        "Source commit": pin["source_commit"], "Source path": pin["source_path"],
        "Source SHA-256": pin["source_sha256"], "Agent SHA-256": digest(agent),
        "Agent bytes": len(agent), "Initramfs SHA-256": digest(blob),
        "Reproduced libc": pin["reproduced_libc"], "Reproduced compiler": pin["reproduced_compiler"],
        "Reproduced linker": "GNU binutils " + pin["reproduced_binutils"],
        "Rebuild": pin["reproduced_with"],
    }, ": ")
    check_text(entry(archive, "assets/QEMU-BUILD-INPUTS").decode("utf-8"), {
        "guest_initramfs_sha256": digest(blob), "guest_agent_sha256": digest(agent),
        "guest_agent_bytes": len(agent), "guest_agent_source_commit": pin["source_commit"],
        "guest_agent_source_path": pin["source_path"],
        "guest_agent_source_sha256": pin["source_sha256"],
        "guest_agent_reproduced_libc": pin["reproduced_libc"],
        "guest_agent_reproduced_compiler": pin["reproduced_compiler"],
    }, "=")
    for name, sha in pin["notice_files"].items():
        require(digest(entry(archive, "assets/" + name)) == sha, "wrong notice: " + name)
    for name, sha in pin["license_files"].items():
        require("licenses/" + name in notice, "unreferenced license: " + name)
        require(digest(entry(archive, "assets/licenses/" + name)) == sha, "wrong license: " + name)


def check_sources(path, pin):
    expected = {
        "guest-agent.c": pin["source_sha256"], "guest-agent.o": pin["relink_object_sha256"],
        "guest-agent-runtime-update.json": pin["replay_receipt_sha256"],
    }
    with path.open("rb") as stream:
        checksum = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            checksum.update(chunk)
        require(checksum.hexdigest() == pin["source_bundle_sha256"], "wrong source bundle")
        stream.seek(0)
        with tarfile.open(fileobj=stream, mode="r|gz") as sources:
            seen = set()
            for member in sources:
                require(member.isfile() and member.name not in seen, "invalid source member")
                seen.add(member.name)
                if member.name in expected:
                    data = sources.extractfile(member).read()
                    require(digest(data) == expected[member.name], "wrong " + member.name)
                    if member.name.endswith(".json"):
                        receipt = json.loads(data)
                        for key, field in (
                            ("agentSha256", "agent_sha256"), ("sourceSha256", "source_sha256"),
                            ("agentBytes", "agent_bytes"), ("bundleSha256", "initramfs_sha256"),
                            ("previousBundleSha256", "previous_initramfs_sha256"),
                            ("preservedEntryCount", "preserved_other_entries"),
                        ):
                            require(receipt[key] == pin[field], "wrong replay field: " + key)
            require(set(expected) <= seen, "incomplete source bundle")


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--source-bundle", type=Path, required=True)
    args = parser.parse_args()
    try:
        pin = json.loads(LOCK.read_text(encoding="utf-8"))
        require(pin["schema"] == 1, "unsupported guest lock")
        with zipfile.ZipFile(args.apk) as archive:
            check_apk(archive, pin)
        check_sources(args.source_bundle, pin)
    except (OSError, KeyError, TypeError, ValueError, EOFError, zlib.error,
            zipfile.BadZipFile, tarfile.TarError) as exc:
        parser.exit(1, f"GUEST_ATTRIBUTION_ERROR: {exc}\n")
    print("GUEST_ATTRIBUTION_OK", pin["agent_sha256"], pin["source_bundle_sha256"])


if __name__ == "__main__":
    main()
