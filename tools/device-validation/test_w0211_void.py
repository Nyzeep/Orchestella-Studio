"""Exercise the actual W0211 transaction with a local fake XBPS, without a device."""
import os
import shutil
import subprocess
import unittest

from run_uml_trial import preparation


@unittest.skipUnless(shutil.which(os.getenv("W0211_SH", "sh")), "requires POSIX sh")
class VoidTransaction(unittest.TestCase):
    def sync_result(self, output, status=0, listing=None, fresh=None, fresh_status=0):
        """Replay both streams at the online script's actual sync-to-plan boundary."""
        source = "https://repo-default.voidlinux.org/current/aarch64"
        if listing is None:
            listing = "14196 " + source + " (RSA signed)"
        script = preparation.VOID_CHECK.read_text("utf8")
        functions = script[script.index("admin() {"):script.index('case "$token"')]
        online = script[script.index("            if xbps-query tree"):script.index("            install_void_tree")]
        mock = """
set -eu
mock_query() {
    if [ "$1" = tree ]; then return 1; fi
    if [ "$1" = -iML ]; then
        test "$2" = --repository=https://repo-default.voidlinux.org/current/aarch64 || exit 7
        printf '%s\\n' "$fresh_listing"
        return "$fresh_status"
    fi
    printf '%s\\n' "$listing"
}
timeout() { shift; "$@"; }
admin() { printf '%s\\n' "$receipt" >&2; return "$result"; }
"""
        return subprocess.run([os.getenv("W0211_SH", "sh"), "-c",
                               (functions + mock + online + "\necho READY_TO_PLAN").replace("xbps-query", "mock_query")],
                              capture_output=True, text=True, timeout=10,
                              env=dict(os.environ, listing=listing, receipt=output, result=str(status),
                                       fresh_status=str(fresh_status), fresh_listing=listing if fresh is None else fresh))

    def test_failed_sync_never_uses_cached_signed_index_or_prints_current(self):
        error = ("SSL_connect returned 1\nERROR: [reposync] failed to fetch file: Operation not permitted\n"
                 "Package 'xbps' is up to date.")
        for status in (0, 1):
            result = self.sync_result(error, status)
            self.assertNotIn("up to date", result.stdout + result.stderr)
            self.assertNotIn("READY_TO_PLAN", result.stdout)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("XBPS_INDEX=unknown reason=tls", result.stdout)

    def test_index_requires_fresh_signed_fixed_source_and_successful_sync(self):
        url = "https://repo-default.voidlinux.org/current/aarch64"
        ok = "[*] Updating repository " + url + "/aarch64-musl-repodata ..."
        signed = "14196 " + url + " (RSA signed)"
        success = self.sync_result(ok)
        self.assertEqual(success.returncode, 0, success.stderr)
        self.assertEqual(success.stdout.splitlines(), [signed, "READY_TO_PLAN"])
        for out, options, reason in (
            (ok, dict(status=124), "timeout"),
            (ok, dict(status=1), "sync"),
            (ok + "\nERROR: [reposync] failed to fetch file", {}, "sync"),
            (ok + "\ncertificate verify failed", {}, "certificate"),
            (ok + "\nTemporary failure in name resolution", {}, "dns"),
            ("Package 'xbps' is up to date.", {}, "missing_receipt"),
            (ok, dict(fresh=""), "signature"),
            (ok, dict(fresh=signed, fresh_status=1), "sync"),
            (ok, dict(fresh=signed + "\nSSL_connect returned 1"), "tls"),
            (ok, dict(fresh=signed.replace("14196", "0")), "signature"),
            (ok, dict(fresh=signed.replace("14196", "2")), "stale"),
            (ok, dict(listing=signed.replace("RSA signed", "unsigned"), fresh=signed), "signature"),
            (ok, dict(listing=signed + "\n" + signed), "signature"),
            (ok, dict(fresh=signed.replace("repo-default", "other")), "signature"),
        ):
            with self.subTest(reason=reason, options=options):
                result = self.sync_result(out, **options)
                self.assertEqual(result.returncode, 38, result)
                self.assertEqual(result.stdout.splitlines(), ["XBPS_INDEX=unknown reason=" + reason])
                self.assertEqual(result.stderr, "")

    def check_plan(self, mode, allowed, code, calls, stdout_contains=None, stdout_excludes=()):
        # A dash is not valid in a POSIX shell function name.
        function = preparation.void_transaction().replace("xbps-query", "mock_query")
        mock = """
set -eu
mode=$1 allow_xbps=$2 version=old
mock_query() { echo "$version"; }
admin() { "$@"; }
timeout() {
    echo "$3 $4" >&2
    case "$3" in
        -n) [ "$mode" != ready ] || return 0
            [ "$mode" != broken ] || return 1
            echo "The 'xbps' package must be updated"; return 1 ;;
        -Duy) [ "$mode" != interrupted ] || return 7
              if [ "$mode" = premature ]; then version=new; fi ;;
        -uy) [ "$mode" != failed ] || return 7
             if [ "$mode" != stale ]; then version=new; fi ;;
    esac
}
"""
        # The dry-run stderr is captured by the guest along with its diagnostic.
        result = subprocess.run([os.getenv("W0211_SH", "sh"), "-c",
                                 mock + function + "\ninstall_void_tree", "sh", mode, allowed],
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(code, result.returncode, result.stderr)
        self.assertEqual(calls, result.stderr.splitlines())
        if stdout_contains is not None:
            self.assertIn(stdout_contains, result.stdout)
        for forbidden in stdout_excludes:
            self.assertNotIn(forbidden, result.stdout)

    def test_update_is_explicit_and_verified(self):
        update = ["-un xbps", "-Duy xbps", "-uy xbps"]
        self.check_plan("ready", "no", 0, ["-y tree"], "XBPS_SELF_UPDATE=unneeded")
        self.check_plan("required", "no", 34, update[:1], "XBPS_SELF_UPDATE=approval_required",
                        ("download_failed",))
        self.check_plan("required", "yes", 0, update + ["-y tree"], "XBPS_SELF_UPDATE=new")
        self.check_plan("broken", "yes", 33, [], stdout_excludes=("download_failed",))
        self.check_plan("interrupted", "yes", 36, update[:2], "XBPS_SELF_UPDATE=download_failed")
        self.check_plan("premature", "yes", 37, update[:2], stdout_excludes=("download_failed",))
        # Transaction failure during -uy must never be misclassified as download_failed.
        self.check_plan("failed", "yes", 7, update, stdout_excludes=("download_failed",))
        self.check_plan("stale", "yes", 35, update, stdout_excludes=("download_failed",))
