"""Exercise the actual W0211 transaction with a local fake XBPS, without a device."""
import os
from pathlib import Path
import shutil
import subprocess
import unittest


@unittest.skipUnless(shutil.which(os.getenv("W0211_SH", "sh")), "requires POSIX sh")
class VoidTransaction(unittest.TestCase):
    def check_plan(self, mode, allowed, code, calls):
        guest = Path(__file__).with_name("w0211_distro_guest.sh").read_text()
        start = guest.index("install_void_tree()")
        # A dash is not valid in a POSIX shell function name.
        function = guest[start:guest.index("\n}", start) + 2].replace("xbps-query", "mock_query")
        mock = """
set -eu
mode=$1 allow_xbps=$2 version=old
mock_query() { echo "$version"; }
timeout() {
    echo "$3 $4" >&2
    case "$3" in
        -n) [ "$mode" != ready ] || return 0
            [ "$mode" != broken ] || return 1
            echo "The 'xbps' package must be updated"; return 1 ;;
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

    def test_update_is_explicit_and_verified(self):
        update = ["-un xbps", "-uy xbps"]
        self.check_plan("ready", "no", 0, ["-y tree"])
        self.check_plan("required", "no", 34, update[:1])
        self.check_plan("required", "yes", 0, update + ["-y tree"])
        self.check_plan("broken", "yes", 33, [])
        self.check_plan("failed", "yes", 7, update)
        self.check_plan("stale", "yes", 35, update)
