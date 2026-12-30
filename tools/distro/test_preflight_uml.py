# SPDX-License-Identifier: GPL-3.0-or-later
"""No network, device or cached images required."""
from contextlib import redirect_stdout
from email.message import Message
import hashlib
import io
import json
import os
from pathlib import Path
import socket
import ssl
import tarfile
import tempfile
import unittest
from unittest.mock import Mock, patch

import preflight_uml as cli
import uml_registry as registry
import uml_rootfs_lint as rootfs
import uml_source_probe as http


class Reply(io.BytesIO):
    def __init__(self, status, body=b"", **headers):
        super().__init__(body)
        self.status = status
        self.headers = Message()
        for key, value in headers.items():
            self.headers[key.replace("_", "-")] = value

    def read(self, size=-1):
        if size != 1:
            raise AssertionError("Only a single byte may be requested")
        return super().read(size)


class SourceTest(unittest.TestCase):
    def probe(self, *replies, offset=None, **options):
        self.connect = Mock()
        self.sleep = Mock()
        self.conn = self.connect.return_value
        self.conn.getresponse.side_effect = replies
        result = http.probe("https://source.example/releases/os.tar.xz", ("source.example", "mirror.example"),
                            123, connect=self.connect, sleep=self.sleep, offset=offset, **options)
        self.assertFalse(result["sha256_verified"])
        self.assertEqual(self.conn.close.call_count, len(result["requests"]))
        return result

    def test_head_and_authorized_redirects(self):
        result = self.probe(Reply(302, Location="../dated/os.tar.xz"),
                            Reply(307, Location="https://mirror.example/os.tar.xz"),
                            Reply(200, Content_Length="123"))
        self.assertTrue(result["ok"])
        self.assertEqual(self.connect.call_args.args[0], "mirror.example")
        self.assertEqual(self.conn.request.call_args.args, ("HEAD", "/os.tar.xz"))
        self.sleep.assert_not_called()

    def test_refuse_before_contacting_invalid_redirect(self):
        for location in ("http://source.example/os.tar.xz", "//unlisted.example/os.tar.xz",
                         "https://source.example:123/os.tar.xz", "//@source.example/os.tar.xz",
                         "./different.tar.xz", "/releases/os.tar.xz", "/bad%2fdir/os.tar.xz",
                         "/os.tar.xz?data=value", "/os.tar.xz#anchor", "/a\\b/os.tar.xz", ""):
            with self.subTest(location=location):
                result = self.probe(Reply(301, Location=location))
                self.assertFalse(result["ok"])
                self.assertEqual(self.connect.call_count, 1)
                self.assertNotIn("data=value", json.dumps(result))
        result = self.probe(*(Reply(308, Location=f"/{n}/os.tar.xz") for n in range(4)))
        self.assertEqual(result["error"], "redirect_limit")

    def test_no_head_falls_back_to_one_byte(self):
        for status in (200, 405, 501):
            for response in (Reply(206, b"x", Content_Range="bytes 0-0/123", Content_Length="1"),
                             Reply(200, b"x", Content_Length="123")):
                self.assertTrue(self.probe(Reply(status), response)["ok"])
                self.assertEqual(self.conn.request.call_args.kwargs["headers"]["Range"], "bytes=0-0")
        duplicate = Reply(206, b"x", Content_Range="bytes 0-0/123", Transfer_Encoding="chunked")
        duplicate.headers["Transfer-Encoding"] = "chunked"
        for reply in (Reply(206, b"x", Content_Range="bytes 0-0/124"), Reply(206, b"x"), duplicate,
                      Reply(206, b"x", Content_Range="bytes 0-0/123", Transfer_Encoding="gzip"),
                      Reply(206, b"", Content_Range="bytes 0-0/123"), Reply(200, b"x"),
                      Reply(206, b"x", Content_Range="bytes 0-1/123", Content_Length="2")):
            self.assertFalse(self.probe(Reply(405), reply)["ok"])

    def test_permanent_errors_and_ambiguous_lengths(self):
        ambiguous = Reply(200, Content_Length="123")
        ambiguous.headers["Content-Length"] = "123"
        for reply in (Reply(404), Reply(403), Reply(204), Reply(200, Content_Length="124"),
                      Reply(200, Content_Length="123", Content_Encoding="gzip"),
                      Reply(200, Content_Length="123", Transfer_Encoding="chunked"),
                      Reply(200, Content_Length="-1"), Reply(429, Retry_After="600"),
                      ssl.SSLCertVerificationError(), ambiguous):
            self.assertFalse(self.probe(reply)["ok"])
            self.sleep.assert_not_called()

    def test_nonzero_range_and_tls_diagnostics(self):
        result = self.probe(Reply(206, b"x", Content_Range="bytes 32-32/123", Content_Length="1"), offset=32)
        self.assertTrue(result["ok"] and result["range_verified"])
        self.assertEqual(result["body_bytes_read"], 1)
        self.assertEqual(self.conn.request.call_args.kwargs["headers"]["Range"], "bytes=32-32")
        for response, code in (
            (Reply(206, b"x", Content_Range="bytes 0-0/123", Content_Length="1"), "range_mismatch"),
            (Reply(200, b"x", Content_Length="123"), "range_ignored"),
            (ssl.SSLCertVerificationError(), "tls_certificate"), (ssl.SSLEOFError(), "tls_eof"),
            (ssl.SSLError(), "tls_error"),
        ):
            self.assertEqual(self.probe(response, offset=32)["error"], code)
        for invalid in (0, True, -1, 123):
            self.assertEqual(self.probe(offset=invalid)["error"], "invalid_offset")

    def test_bounded_retry_and_recovery(self):
        result = self.probe(TimeoutError(), Reply(429, Retry_After="3"), Reply(200, Content_Length="123"))
        self.assertTrue(result["ok"])
        self.assertEqual([r.get("retry_seconds") for r in result["requests"]], [1, 3, None])
        result = self.probe(Reply(502), Reply(503), Reply(504))
        self.assertEqual((self.sleep.call_count, result["error"]), (2, "http_504"))

    def test_host_observations_do_not_diagnose_app_or_guest(self):
        expired = ssl.SSLCertVerificationError()
        expired.verify_code = 10
        for responses, status, action in (
            ([Reply(404)], "http_404", "review_signed_snapshot"),
            ([socket.gaierror()] * 3, "dns_error", "check_host_dns"),
            ([expired], "tls_certificate_expired", "check_host_clock_and_certificate"),
            ([Reply(200, Content_Length="123")], "metadata_ok", "verify_signed_input"),
        ):
            with self.subTest(status=status):
                probe = Mock(return_value=self.probe(*responses))
                with patch.object(cli, "probe", probe), redirect_stdout(io.StringIO()) as output:
                    result = cli.main(["--profile", "nixos", "--urls-only"])
                self.assertEqual(result, 0 if status == "metadata_ok" else 1)
                self.assertTrue(probe.call_args.kwargs["preserve_path"])
                report = json.loads(output.getvalue())
                self.assertEqual(report["observations"], dict(host=status, app="untested", guest="untested"))
                self.assertEqual(report["next_step"], action)
                self.assertFalse(report["sha256_verified"])

    def test_dated_source_cannot_change_build_on_reviewed_host(self):
        reply = Reply(302, Location="https://mirror.example/another/os.tar.xz")
        self.assertEqual(self.probe(reply, preserve_path=True)["error"], "redirect_path_changed")
        self.assertEqual(self.connect.call_count, 1)
        reply = Reply(302, Location="https://mirror.example/releases/os.tar.xz")
        self.assertTrue(self.probe(reply, Reply(200, Content_Length="123"), preserve_path=True)["ok"])

    def test_opensuse_requires_one_reviewed_build_and_signer(self):
        spec = cli.trial.profiles()["opensuse"]
        lock = registry.read_lock(registry.HERE / spec["lock"])
        for field in ("archive_url", "checksum_url", "signature_url", "sbom_url", "release_key_url"):
            changed = {**lock["source"], field: "https://download.opensuse.org/latest/file"}
            with patch.object(registry, "read_lock", return_value={**lock, "source": changed}):
                with self.subTest(field=field), self.assertRaises(ValueError):
                    list(cli.sources("opensuse", spec))
        for field, value in (("primary_fingerprint", "A" * 40), ("format", "clearsigned"),
                             ("signature_sha256", None), ("checksum_sha256", "")):
            signing = {**lock["source"]["release_signing"], field: value}
            changed = {**lock["source"], "release_signing": signing}
            with patch.object(registry, "read_lock", return_value={**lock, "source": changed}):
                with self.subTest(field=field), self.assertRaises(ValueError):
                    list(cli.sources("opensuse", spec))

    def test_offline_default_and_skips_are_not_successes(self):
        with patch.object(cli, "probe", side_effect=AssertionError("offline")), redirect_stdout(io.StringIO()):
            self.assertEqual(cli.main([]), 0)
            self.assertEqual(cli.main(["--lint"]), 0)
            self.assertEqual(cli.main(["--urls-only", "--profile", "almalinux"]), 1)
        profiles = cli.trial.profiles()
        for key in ("rocky", "opensuse", "fedora"):
            tier, _, size, digest = next(cli.sources(key, profiles[key]))
            self.assertEqual(tier, "derivation_input")
            self.assertNotEqual(digest, profiles[key]["sha256"])
            self.assertNotEqual(size, profiles[key]["size"])

    def test_fedora_uses_signed_derivation_input_and_refuses_moving_release(self):
        spec = cli.trial.profiles()["fedora"]
        lock = registry.read_lock(registry.HERE / spec["lock"])
        _, url, length, digest = next(cli.sources("fedora", spec))
        self.assertEqual(length, 156364295)
        self.assertEqual(digest, "9a25779562113c10ce8f480857217d52f6a386cee2301752d2a34a320e8fd35c")
        with patch.object(cli, "probe", return_value={"ok": True}) as probe, redirect_stdout(io.StringIO()):
            self.assertEqual(cli.main(["--profile", "fedora", "--range-only"]), 0)
            probe.assert_called_once_with(url, ("dl.fedoraproject.org",), length, offset=32768, preserve_path=False)
        for field in ("archive_url", "checksum_url"):
            source = {**lock["source"], field: lock["source"][field].replace("/45/", "/latest/")}
            with patch.object(registry, "read_lock", return_value={**lock, "source": source}):
                with self.assertRaises(ValueError):
                    list(cli.sources("fedora", spec))


class FileTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.file = self.root / "fixture.tar.xz"
        self.links, self.programs = rootfs.requirements("void")
        elf = b"\x7fELF\x02\x01\x01" + b"\0" * 11 + b"\xb7\0" + b"\0" * 44
        self.blobs = {k: b"#!/bin/sh\n" if k.startswith("etc/runit/") else elf for k in self.programs}
        self.blobs[rootfs.RELEASE] = b'ID="void"\n'

    def archive(self, *, extra=(), mode=0o755, uid=0):
        with tarfile.open(self.file, "w:xz", preset=0) as tar:
            for path, target in self.links.items():
                member = tarfile.TarInfo("./" + path)
                member.type, member.linkname = tarfile.SYMTYPE, target
                tar.addfile(member)
            for path, data in self.blobs.items():
                member = tarfile.TarInfo(path)
                member.size, member.mode, member.uid = len(data), mode, uid
                tar.addfile(member, io.BytesIO(data))
            for path in extra:
                tar.addfile(tarfile.TarInfo(path))
        return dict(size=self.file.stat().st_size, sha256=hashlib.sha256(self.file.read_bytes()).hexdigest())

    def test_bad_metadata_and_duplicates(self):
        for field, value in (("size", True), ("size", -1), ("trust", ""), ("verification", " "),
                             ("init", "systemd"), ("os", "ubuntu"), ("display", ""),
                             ("sha256", "0"*64), ("url", "https://other.example/aarch64.tar.xz"),
                             ("url", "https://repo-default.voidlinux.org/live/20250202/void-aarch64-glibc.squashfs")):
            profiles = cli.trial.profiles()
            profiles["void"][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                registry.lint(profiles)
        self.file.write_text('{"profiles":{"void":0,"void":1}}')
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            registry.read_lock(self.file)

    def test_hash_precedes_streaming_and_no_extraction(self):
        spec = self.archive()
        with patch.object(tarfile.TarFile, "extractall", side_effect=AssertionError("extraction")), \
             patch.object(tarfile.TarFile, "getmembers", side_effect=AssertionError("index")):
            result = cli.trial.check_archive(self.file, "void", spec)
        self.assertEqual(result["executable_files"], len(self.programs))
        with self.file.open("r+b") as out:
            out.write(b"INVALID")
        with patch.object(cli.trial, "inspect_tar", side_effect=AssertionError("unverified bytes")), \
             self.assertRaisesRegex(ValueError, "pinned"):
            cli.trial.check_archive(self.file, "void", spec)

    def test_archive_roles_and_parent_paths(self):
        for options in (dict(mode=0o644), dict(mode=0o700), dict(mode=0o777), dict(uid=1000), dict(extra=["/bad"]),
                        dict(extra=["./usr/bin/runit"]), dict(extra=["../escape"]), dict(extra=["usr/bin"])):
            spec = self.archive(**options)
            with self.subTest(options=options), self.assertRaises(ValueError):
                cli.trial.check_archive(self.file, "void", spec)
        self.links["usr/bin/init"] = "/sbin/init"
        with self.assertRaisesRegex(ValueError, "guest link"):
            cli.trial.check_archive(self.file, "void", self.archive())

    def test_missing_mismatched_or_oversized_metadata(self):
        for data in (b"ID=ubuntu", b"ID=void\nID=void", b"ID=void\nVERSION_ID=1.2",
                     b"ID=void\n" + b"#" * rootfs.MAX_METADATA):
            self.blobs[rootfs.RELEASE] = data
            with self.assertRaisesRegex(ValueError, "os-release"):
                cli.trial.check_archive(self.file, "void", self.archive())
        self.blobs[rootfs.RELEASE] = b"ID=void"
        self.blobs["etc/runit/1"] = b"#!"
        with self.assertRaisesRegex(ValueError, "interpreter"):
            cli.trial.check_archive(self.file, "void", self.archive())
        self.blobs["etc/runit/1"] = b"#!/bin/sh\n"
        self.blobs["usr/bin/runit"] = b"#!/bin/sh\n"
        with self.assertRaisesRegex(ValueError, "AArch64"):
            cli.trial.check_archive(self.file, "void", self.archive())
        del self.blobs["usr/bin/runit"]
        with self.assertRaisesRegex(ValueError, "Missing"):
            cli.trial.check_archive(self.file, "void", self.archive())

    def make_directory(self):
        for path, data in self.blobs.items():
            p = self.root / path
            p.parent.mkdir(exist_ok=True, parents=True)
            p.write_bytes(data)
            p.chmod(0o755)
        for path, target in self.links.items():
            p = self.root / path
            p.parent.mkdir(exist_ok=True, parents=True)
            p.symlink_to(target)

    @unittest.skipUnless(os.name == "posix", "POSIX executable bits and links")
    def test_real_directory_no_repair_or_follow(self):
        self.make_directory()
        rootfs.inspect_directory(self.root, "void")
        metadata = self.root / rootfs.RELEASE
        metadata.chmod(0o600)
        with self.assertRaisesRegex(ValueError, "ordinary users"):
            rootfs.inspect_directory(self.root, "void")
        metadata.chmod(0o644)
        prog = self.root / "usr/bin/runit"
        prog.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "executable bit"):
            rootfs.inspect_directory(self.root, "void")
        self.assertEqual(prog.stat().st_mode & 0o777, 0o644)
        prog.chmod(0o755)
        original = self.root / "usr/bin"
        original.rename(self.root / "redirect")
        original.symlink_to(self.root / "redirect")
        with self.assertRaisesRegex(ValueError, "component"):
            rootfs.inspect_directory(self.root, "void")

    @unittest.skipUnless(os.name == "posix", "POSIX executable bits and links")
    def test_nixos_uses_absolute_store_link_without_mutating_it(self):
        self.links, self.programs = rootfs.requirements("nixos")
        self.blobs = dict.fromkeys(self.programs, b"#!/bin/sh\nexit 1\n")
        self.make_directory()
        with self.assertRaisesRegex(ValueError, "store content"):
            rootfs.inspect_directory(self.root, "nixos")
        script = self.root / sorted(self.programs)[0]
        script.chmod(0o444)
        with self.assertRaisesRegex(ValueError, "executable bit"):
            rootfs.inspect_directory(self.root, "nixos")
        self.assertEqual(script.stat().st_mode & 0o777, 0o444)
        self.assertEqual(os.readlink(self.root / "sbin/init"), self.links["sbin/init"])
        self.assertFalse((self.root / "etc").exists())


if __name__ == "__main__":
    unittest.main()
