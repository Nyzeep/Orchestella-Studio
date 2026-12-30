#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Validate the UML trial registry offline unless a source or range probe is selected."""
import argparse
import json
import lzma
from pathlib import Path
import subprocess
import sys
import tarfile

import prepare_uml_trial as trial
from oci_rootfs import OciError
from uml_registry import HOSTS, sources
from uml_rootfs_lint import LAYOUTS, inspect_directory
from uml_source_probe import probe


def host_diagnosis(status):
    if status == "metadata_ok":
        action = "verify_signed_input"
    elif status == "dns_error":
        action = "check_host_dns"
    elif status.startswith("tls_certificate"):
        action = "check_host_clock_and_certificate"
    elif status.startswith("tls_"):
        action = "check_host_tls"
    elif status in ("timeout", "transport_error", "retry_deferred", "http_408", "http_429",
                    "http_500", "http_502", "http_503", "http_504"):
        action = "retry_host_later"
    elif status == "range_ignored":
        action = "restart_and_verify_full_input"
    else:
        action = "review_signed_snapshot"
    return dict(observations=dict(host=status, app="untested", guest="untested"), next_step=action)


def run(args):
    profiles = trial.profiles()
    selected = [args.profile] if args.profile else list(profiles)
    ok = True
    for name in selected:
        spec = profiles[name]
        if args.urls_only or args.range_only:
            entries = list(sources(name, spec))
            if not entries:
                status = "oci_digest_only" if name == "almalinux" else "no_pinned_url"
                print(json.dumps(dict(profile=name, stage="source", status=status,
                                      ok=False, sha256_verified=False, requests=[], **host_diagnosis("untested"))))
                if args.profile:
                    return 1
            for tier, url, size, _ in entries:
                report = probe(url, HOSTS[name], size, offset=32768 if args.range_only else None,
                               preserve_path=name in ("nixos", "opensuse"))
                stage = "range" if args.range_only else "source"
                status = "metadata_ok" if report["ok"] else report["error"]
                print(json.dumps(dict(profile=name, stage=stage, tier=tier, **report, **host_diagnosis(status))),
                      flush=True)
                ok &= report["ok"]
        elif args.archive:
            details = trial.check_archive(args.archive, name, spec)
            print(json.dumps(dict(profile=name, stage="archive", sha256_verified=True,
                                  sha256=spec["sha256"], **details)))
        elif args.directory:
            details = inspect_directory(args.directory, name)
            print(json.dumps(dict(profile=name, stage="directory", sha256_verified=False, **details)))
        else:
            print(json.dumps(dict(profile=name, stage="metadata", init=spec["init"], bytes=spec["size"])))
    return 0 if ok else 1


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=sorted(LAYOUTS))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--lint", action="store_true", help="Check all metadata offline (default)")
    mode.add_argument("--urls-only", action="store_true", help="Check HTTPS response metadata only")
    mode.add_argument("--range-only", action="store_true", help="Require a one-byte HTTPS range at offset 32768")
    mode.add_argument("--archive", type=Path, help="Check pinned bytes and required files without extracting")
    mode.add_argument("--directory", type=Path, help="Check a quiescent, unpacked POSIX root without repairs")
    args = parser.parse_args(argv)
    if (args.archive or args.directory) and not args.profile:
        parser.error("Choose --profile for a local check")
    try:
        return run(args)
    except (KeyError, TypeError, ValueError, OSError, EOFError, tarfile.TarError, OciError,
            lzma.LZMAError, subprocess.SubprocessError) as error:
        print(f"UML preflight rejected: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
