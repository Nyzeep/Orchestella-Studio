#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Recheck the pinned Debian 13 ARM64 QA cache or a separately refreshed candidate, offline."""
import argparse
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile


SEED = "e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91"
KEYRING = "506b815cbb32d9b6066b4a2aa524071e071761e7e7f68c3ac74f3061ba852017"
REFERENCE = "88b76c9f3e426fee1c9fbaba6df88083ad946ce783a8b9b944f0438c11945cd2"
SUITES = ("trixie", "trixie-updates", "trixie-security")
INDEX = "main/binary-arm64/Packages"
MIB = 1 << 20
REFRESH = "Refresh signed InRelease and ARM64 Packages into a separate bundle, then recheck with --candidate."


def require(condition, problem):
    if not condition:
        raise ValueError(problem)


def seed_keyring(seed, key):
    with seed.open("rb") as stream:
        require(hashlib.file_digest(stream, "sha256").hexdigest() == SEED, "unrecognized Debian seed")
        stream.seek(0)
        with tarfile.open(fileobj=stream, mode="r|xz") as archive:
            for entry in archive:
                if entry.name.removeprefix("./") == "usr/share/keyrings/debian-archive-keyring.pgp":
                    require(entry.isfile() and 0 < entry.size < MIB, "invalid keyring")
                    data = archive.extractfile(entry).read()
                    require(hashlib.sha256(data).hexdigest() == KEYRING, "wrong Debian keyring")
                    key.write_bytes(data)
                    return
    raise ValueError("missing Debian keyring")


def read_bundle(path, *, reference=False):
    # Hash and parse the same bytes. No tar paths are extracted to disk.
    with path.open("rb") as stream:
        body = stream.read(64 * MIB + 1)
    require(len(body) <= 64 * MIB, "bundle too large")
    digest = hashlib.sha256(body).hexdigest()
    require(not reference or digest == REFERENCE, "unrecognized reference cache")
    expected = {f"dists/{suite}/{name}" for suite in SUITES for name in ("InRelease", INDEX)}
    metadata, pool = {}, {}
    total = 0
    with tarfile.open(fileobj=io.BytesIO(body), mode="r:gz") as archive:
        for item in archive:
            name = item.name
            total += item.size
            require(item.isfile() and not item.issparse() and 0 < item.size and total <= 192 * MIB
                    and name not in metadata and name.encode() not in pool, "invalid bundle member")
            content = archive.extractfile(item)
            if name in expected:
                require(item.size <= (128 * MIB if name.endswith(INDEX) else MIB), "metadata too large")
                metadata[name] = content.read()
            else:
                require(name.startswith("pool/") and name.endswith(".deb") and len(pool) < 25
                        and ".." not in name.split("/"), "unexpected member")
                pool[name.encode()] = (item.size, hashlib.file_digest(content, "sha256").hexdigest())
        # Consume bounded tar padding and require the gzip CRC and trailer too.
        tail = archive.fileobj.read(MIB + 1)
        require(len(tail) <= MIB and not tail.strip(b"\0"), "unexpected data after the tar members")
    require(metadata.keys() == expected and len(pool) == 25 and len(set(pool.values())) == 23,
            "incomplete Debian cache")
    return digest, metadata, pool


def authenticated(signed, key):
    require(signed.startswith(b"-----BEGIN PGP SIGNED MESSAGE-----\n")
            and signed.count(b"-----BEGIN PGP SIGNATURE-----") == 1
            and signed.rstrip().endswith(b"-----END PGP SIGNATURE-----"), "invalid InRelease envelope")
    result = subprocess.run(["gpgv", "--homedir", str(key.parent), "--keyring", str(key),
                             "--status-fd", "2", "--output", "-", "-"],
                            input=signed, capture_output=True, timeout=20)
    require(result.returncode == 0 and re.search(rb"(?m)^\[GNUPG:\] VALIDSIG [A-F0-9]{40,64} ", result.stderr)
            and not re.search(rb"(?m)^\[GNUPG:\] (BADSIG|ERRSIG|REVKEYSIG|EXPSIG|EXPKEYSIG|NO_PUBKEY) ",
                              result.stderr), "invalid Debian signature")
    return result.stdout


def field(blob, name, optional=False):
    matches = re.findall(rb"^" + name + rb":[ \t]*(.*)$", blob, re.M | re.I)
    if optional and not matches:
        return None
    require(len(matches) == 1 and matches[0], "missing or duplicate " + name.decode())
    return matches[0]


def release_info(suite, release, index):
    require(field(release, b"Origin") == b"Debian" and field(release, b"Codename") == suite.encode()
            and b"arm64" in field(release, b"Architectures").split(), "wrong Debian source or architecture")
    issued = parsedate_to_datetime(field(release, b"Date").decode("ascii"))
    until = field(release, b"Valid-Until", optional=suite == "trixie")
    expires = parsedate_to_datetime(until.decode("ascii")) if until else None
    require(issued.tzinfo and (not expires or expires.tzinfo and expires > issued), "invalid index dates")
    sections = re.findall(rb"^SHA256:\n((?: [^\n]+\n)+)", release, re.M)
    require(len(sections) == 1, "missing or duplicate SHA256 section")
    pins = re.findall(rb"^ +([a-f0-9]{64}) +([0-9]+) +" + INDEX.encode() + rb"$", sections[0], re.M)
    require(pins == [(hashlib.sha256(index).hexdigest().encode(), str(len(index)).encode())],
            "Packages does not match signed SHA256")
    return issued, expires


def covered_paths(index, pool):
    found = set()
    for match in re.finditer(rb"^Filename: (.+)$", index, re.M):
        path = match[1]
        if path not in pool:
            continue
        start = index.rfind(b"\n\n", 0, match.start())
        end = index.find(b"\n\n", match.end())
        record = index[start + 2 if start >= 0 else 0:end if end >= 0 else None]
        require(path not in found and field(record, b"Filename") == path
                and field(record, b"Architecture") in (b"arm64", b"all")
                and (int(field(record, b"Size")), field(record, b"SHA256").decode("ascii")) == pool[path],
                "ambiguous or mismatched package record")
        found.add(path)
    return found


def check_update(previous, current):
    issued, expires = current
    before, old_limit = previous
    require(issued > before and (old_limit is None or expires and expires > old_limit),
            "index rollback or conflicting date")


def freshness(dates, now, warn_hours):
    for suite, (issued, _) in dates.items():
        require(issued <= now, f"{suite} index from the future. Check the host clock.")
    expiry, first = min((end, suite) for suite, (_, end) in dates.items() if end)
    require(now < expiry, f"{first} expired at {expiry.isoformat()}. {REFRESH}")
    remaining = expiry - now
    warn = remaining <= timedelta(hours=warn_hours)
    return dict(status="expiring" if warn else "valid", checked=now.isoformat(), first_suite=first,
                expires=expiry.isoformat(), remaining_seconds=int(remaining.total_seconds()),
                warning=REFRESH if warn else None)


def verify(seed, reference, candidate=None, warn_hours=72):
    digest, baseline, packages = read_bundle(reference, reference=True)
    metadata = baseline
    if candidate:
        digest, metadata, pool = read_bundle(candidate)
        require(packages == pool, "fixed package paths or bytes changed")
    dates, covered, renewed = {}, set(), []
    with tempfile.TemporaryDirectory() as tmp:
        key = Path(tmp).resolve() / "debian.gpg"
        seed_keyring(seed, key)
        for suite in SUITES:
            prefix = f"dists/{suite}/"
            signed, index = prefix + "InRelease", prefix + INDEX
            dates[suite] = release_info(suite, authenticated(metadata[signed], key), metadata[index])
            if candidate and metadata[signed] != baseline[signed]:
                old = release_info(suite, authenticated(baseline[signed], key), baseline[index])
                check_update(old, dates[suite])
                renewed.append(suite)
            covered.update(covered_paths(metadata[index], packages))
    require(covered == packages.keys(), "fixed packages missing from signed indexes")
    # An expired reference can establish a floor, never grant permission to reuse stale indexes.
    return dict(sha256=digest, renewed=renewed, package_paths=len(covered), packages=len(set(packages.values())),
                **freshness(dates, datetime.now(timezone.utc), warn_hours))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", required=True, type=Path)
    parser.add_argument("--reference", required=True, type=Path, help="Reviewed, unmodified cache")
    parser.add_argument("--candidate", type=Path, help="Separate bundle with refreshed signed indexes")
    parser.add_argument("--warn-hours", type=int, default=72, help="Warn within this many hours (default 72)")
    args = parser.parse_args()
    if not 0 <= args.warn_hours <= 8760:
        parser.error("--warn-hours must be between 0 and 8760")
    try:
        report = verify(**vars(args))
    except (ValueError, OSError, EOFError, tarfile.TarError, subprocess.SubprocessError) as error:
        print(json.dumps(dict(ok=False, error=str(error) if isinstance(error, ValueError) else type(error).__name__)))
        return 1
    print(json.dumps(dict(ok=True, **report)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
