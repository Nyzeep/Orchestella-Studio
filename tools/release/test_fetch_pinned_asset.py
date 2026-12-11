#!/usr/bin/env python3
"""Unit tests for HTTP 503 retry + fail-closed SHA-256 mirror fallback (W05-13)."""

from __future__ import annotations

import hashlib
import http.server
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name("fetch_pinned_asset.py")


class _StubServer:
    def __init__(self, routes: dict[str, list[tuple[int, bytes]]]) -> None:
        self.routes = {k: list(v) for k, v in routes.items()}
        self.requests: list[str] = []
        parent = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802
                parent.requests.append(self.path)
                queue = parent.routes.get(self.path)
                if not queue:
                    self.send_response(404)
                    self.end_headers()
                    return
                status, body = queue.pop(0) if len(queue) > 1 else queue[0]
                self.send_response(status)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if status == 200:
                    self.wfile.write(body)

            def log_message(self, format: str, *args: object) -> None:  # noqa: A002
                return

        self._server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self._server.server_address[1]
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)

    def __enter__(self) -> "_StubServer":
        self._thread.start()
        return self

    def __exit__(self, *args: object) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=5)


class FetchPinnedAssetTest(unittest.TestCase):
    def _run(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, "-B", str(SCRIPT), *args],
            capture_output=True,
            text=True,
            check=False,
        )

    def test_positive_recovers_after_transient_503_retries(self) -> None:
        payload = b"ubuntu-24.04-pinned-deb-content-v1"
        digest = hashlib.sha256(payload).hexdigest()
        with _StubServer({
            "/primary.deb": [(503, b"busy"), (503, b"busy"), (200, payload)],
        }) as srv, tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "out.deb"
            res = self._run(
                "--url", f"http://127.0.0.1:{srv.port}/primary.deb",
                "--sha256", digest,
                "--out", str(dest),
                "--retries", "2",
                "--retry-delay", "0.01",
                "--allow-loopback-http-for-test",
            )
            self.assertEqual(0, res.returncode, res.stdout + res.stderr)
            self.assertTrue(dest.is_file())
            self.assertEqual(payload, dest.read_bytes())
            self.assertFalse((Path(tmp) / "out.deb.partial").exists())
            self.assertEqual(3, srv.requests.count("/primary.deb"))

    def test_positive_falls_back_to_approved_mirror_on_503_with_exact_sha256(self) -> None:
        payload = b"snapshot-archive-verified-bytes"
        digest = hashlib.sha256(payload).hexdigest()
        with _StubServer({
            "/primary.deb": [(503, b"service unavailable")],
            "/mirror.deb": [(200, payload)],
        }) as srv, tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "pkg.deb"
            res = self._run(
                "--url", f"http://127.0.0.1:{srv.port}/primary.deb",
                "--mirror-url", f"http://127.0.0.1:{srv.port}/mirror.deb",
                "--sha256", digest,
                "--out", str(dest),
                "--retries", "1",
                "--retry-delay", "0.01",
                "--allow-loopback-http-for-test",
            )
            self.assertEqual(0, res.returncode, res.stdout + res.stderr)
            self.assertEqual(payload, dest.read_bytes())
            self.assertIn("FETCH_PINNED_ASSET_OK", res.stdout)

    def test_negative_one_byte_tampered_mirror_fails_closed(self) -> None:
        good = b"snapshot-archive-verified-bytes"
        tampered = b"X" + good[1:]
        digest = hashlib.sha256(good).hexdigest()
        with _StubServer({
            "/primary.deb": [(503, b"service unavailable")],
            "/mirror.deb": [(200, tampered)],
        }) as srv, tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "pkg.deb"
            res = self._run(
                "--url", f"http://127.0.0.1:{srv.port}/primary.deb",
                "--mirror-url", f"http://127.0.0.1:{srv.port}/mirror.deb",
                "--sha256", digest,
                "--out", str(dest),
                "--retries", "1",
                "--retry-delay", "0.01",
                "--allow-loopback-http-for-test",
            )
            self.assertNotEqual(0, res.returncode)
            self.assertIn("SHA256_MISMATCH", res.stderr)
            self.assertFalse(dest.exists())
            self.assertFalse((Path(tmp) / "pkg.deb.partial").exists())

    def test_negative_all_sources_503_fails_closed(self) -> None:
        digest = hashlib.sha256(b"anything").hexdigest()
        with _StubServer({
            "/primary.deb": [(503, b"down")],
            "/mirror.deb": [(503, b"also down")],
        }) as srv, tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "pkg.deb"
            res = self._run(
                "--url", f"http://127.0.0.1:{srv.port}/primary.deb",
                "--mirror-url", f"http://127.0.0.1:{srv.port}/mirror.deb",
                "--sha256", digest,
                "--out", str(dest),
                "--retries", "1",
                "--retry-delay", "0.01",
                "--allow-loopback-http-for-test",
            )
            self.assertNotEqual(0, res.returncode)
            self.assertIn("503", res.stderr)
            self.assertFalse(dest.exists())

    def test_negative_rejects_non_https_and_bad_sha256(self) -> None:
        digest = hashlib.sha256(b"x").hexdigest()
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "pkg.deb"
            res_http = self._run(
                "--url", "http://snapshot.ubuntu.com/ubuntu/test.deb",
                "--sha256", digest,
                "--out", str(dest),
            )
            self.assertNotEqual(0, res_http.returncode)
            self.assertIn("https://", res_http.stderr)

            res_sha = self._run(
                "--url", "https://snapshot.ubuntu.com/ubuntu/test.deb",
                "--sha256", "not-a-sha",
                "--out", str(dest),
            )
            self.assertNotEqual(0, res_sha.returncode)

    def test_positive_accepts_expected_sha256_and_output_cli_aliases(self) -> None:
        payload = b"guest-assets-common-sh-alias-check"
        digest = hashlib.sha256(payload).hexdigest()
        with _StubServer({"/asset.tar.gz": [(503, b"busy"), (200, payload)]}) as srv, tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "asset.tar.gz"
            res = self._run(
                "--url", f"http://127.0.0.1:{srv.port}/asset.tar.gz",
                "--expected-sha256", digest,
                "--output", str(dest),
                "--retries", "1",
                "--retry-delay", "0.01",
                "--allow-loopback-http-for-test",
            )
            self.assertEqual(0, res.returncode, res.stdout + res.stderr)
            self.assertEqual(payload, dest.read_bytes())


if __name__ == "__main__":
    unittest.main()
