#!/usr/bin/env python3
"""Fail-closed pinned asset downloader with HTTP 503 retry and mirror fallback (W05-13).

Enforces exact SHA-256 verification on primary and mirror URLs; never skips checksums
or substitutes unpinned versions. Standard library only.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

_HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
_RETRYABLE_HTTP_CODES = frozenset({429, 502, 503, 504})


def _validate_url(url: str, *, allow_loopback_http: bool) -> None:
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme == "https" and parsed.netloc:
        return
    if (
        allow_loopback_http
        and parsed.scheme == "http"
        and parsed.hostname in {"127.0.0.1", "localhost", "::1"}
    ):
        return
    raise ValueError(f"FETCH_PINNED_ASSET_FAIL: URL must use https:// (got {url!r})")


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(64 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def fetch_pinned(
    urls: list[str],
    expected_sha256: str,
    dest: Path,
    *,
    retries: int = 3,
    retry_delay: float = 2.0,
    timeout: float = 30.0,
    allow_loopback_http: bool = False,
) -> str:
    expected = expected_sha256.strip().lower()
    if not _HEX64_RE.fullmatch(expected):
        raise ValueError(f"FETCH_PINNED_ASSET_FAIL: invalid sha256 {expected_sha256!r}")
    if not urls:
        raise ValueError("FETCH_PINNED_ASSET_FAIL: at least one URL is required")
    for url in urls:
        _validate_url(url, allow_loopback_http=allow_loopback_http)

    if dest.is_symlink():
        raise ValueError(f"FETCH_PINNED_ASSET_FAIL: destination cannot be a symlink: {dest}")
    if dest.is_file() and _sha256_file(dest) == expected:
        return urls[0]

    dest.parent.mkdir(parents=True, exist_ok=True)
    partial = dest.with_name(dest.name + ".partial")
    errors: list[str] = []

    for url in urls:
        for attempt in range(retries + 1):
            partial.unlink(missing_ok=True)
            try:
                req = urllib.request.Request(url, headers={"User-Agent": "orchestella-pinned-fetch/1"})
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    if getattr(resp, "status", 200) != 200:
                        raise urllib.error.HTTPError(url, resp.status, "unexpected status", resp.headers, None)
                    h = hashlib.sha256()
                    with partial.open("wb") as out:
                        while True:
                            chunk = resp.read(64 * 1024)
                            if not chunk:
                                break
                            h.update(chunk)
                            out.write(chunk)
                actual = h.hexdigest()
                if actual != expected:
                    partial.unlink(missing_ok=True)
                    raise ValueError(
                        f"SHA256_MISMATCH for {url}: expected={expected} actual={actual}"
                    )
                os.replace(partial, dest)
                return url
            except urllib.error.HTTPError as exc:
                partial.unlink(missing_ok=True)
                errors.append(f"{url} HTTP {exc.code}")
                if exc.code in _RETRYABLE_HTTP_CODES and attempt < retries:
                    time.sleep(retry_delay * (attempt + 1))
                    continue
                break
            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                partial.unlink(missing_ok=True)
                errors.append(f"{url} {exc}")
                if attempt < retries:
                    time.sleep(retry_delay * (attempt + 1))
                    continue
                break

    partial.unlink(missing_ok=True)
    raise RuntimeError("FETCH_PINNED_ASSET_FAIL: " + "; ".join(errors))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True, help="primary HTTPS URL")
    parser.add_argument("--mirror-url", action="append", default=[], help="approved fallback mirror URL(s)")
    parser.add_argument("--sha256", "--expected-sha256", dest="sha256", required=True, help="locked 64-hex lowercase SHA-256")
    parser.add_argument("--out", "--output", dest="out", required=True, type=Path, help="output file path")
    parser.add_argument("--retries", type=int, default=3)
    parser.add_argument("--retry-delay", type=float, default=2.0)
    parser.add_argument("--timeout", type=float, default=30.0)
    parser.add_argument("--allow-loopback-http-for-test", action="store_true")
    args = parser.parse_args(argv)

    try:
        used_url = fetch_pinned(
            [args.url, *args.mirror_url],
            args.sha256,
            args.out,
            retries=args.retries,
            retry_delay=args.retry_delay,
            timeout=args.timeout,
            allow_loopback_http=args.allow_loopback_http_for_test,
        )
    except (ValueError, RuntimeError) as exc:
        print(str(exc), file=sys.stderr)
        return 1

    print(f"FETCH_PINNED_ASSET_OK sha256={args.sha256.lower()} source={used_url}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
