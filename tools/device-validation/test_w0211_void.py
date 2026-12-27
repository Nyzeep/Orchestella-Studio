"""Exercise the actual W0211 transaction with a local fake XBPS, without a device."""
import os
import shutil
import subprocess
import unittest

from run_uml_trial import preparation


@unittest.skipUnless(shutil.which(os.getenv("W0211_SH", "sh")), "requires POSIX sh")
class VoidTransaction(unittest.TestCase):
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
