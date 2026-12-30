#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Cold-boot a prepared image with a matching isolated Android QA build.

The image is private to this test. It is never installed as a normal instance.
Only use your own output of prepare_uml_trial.py on an idle, authorized phone.
The default tests the distribution's init. Pass --userspace for a separate,
less demanding shell and package-manager check. Native NixOS runs three boots
to check selection and rollback. Neither mode grants public support.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess as sp
import sys
import time
import zipfile

SOURCE = Path(__file__).resolve().parents[1] / "distro"
sys.path.insert(0, str(SOURCE))
import prepare_uml_trial as preparation
from nixos import verify_generation as nixos

QA = "io.github.nyzeep.orchestella.qa."
KERNEL = "libuml_kernel_full.so"
STUB = "libuml_stub_full.so"
BLOCK_SIZE = 8 * 1024**2
# mksh closes extra descriptors across exec. Duplicate the open file onto
# stdin for stat so the child observes that exact file, even after a rename.
FD_ID = "stat -Lc %d:%i /proc/self/fd/0"


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify_full_payload(name, value):
    lock = SOURCE.parents[1] / "app/src/main/assets/UML-BUILD-INPUTS"
    if f"full_profile_{name}_sha256={value}" not in lock.read_text("utf8").splitlines():
        raise ValueError("Unexpected full UML " + name)


def validate(directory, *, write_fault=False):
    receipt = directory / "trial.json"
    if receipt.is_symlink() or not receipt.is_file():
        raise ValueError("Expected a regular trial receipt")
    record = json.loads(receipt.read_text(encoding="utf8"))
    image = directory / "root.ext4.gz"
    spec = preparation.profiles().get(record.get("profile"))
    if (not spec or record.get("input") != spec["sha256"] or
            record.get("probe") != digest(SOURCE / "uml_trial_init.c") or
            not re.fullmatch("[0-9a-f]{64}", record.get("image", "")) or
            type(record.get("size")) is not int or not 0 < record["size"] <= 3 * 1024**3 or
            image.is_symlink() or not image.is_file() or record.get("gzip") != digest(image)):
        raise ValueError("Local trial receipt mismatch")
    if spec["os"] == "nixos" and (record.get("signer") != spec["trust"]
                                  or record.get("nixos") != preparation.nixos_inputs()):
        raise ValueError("Rebuild the signed NixOS system trial")
    if write_fault or "void_write_fault" in record:
        if (not write_fault or record.get("profile") != "void" or record["size"] != 768 * preparation.MiB
                or set(record) != {"profile", "input", "probe", "size", "image", "gzip", "void_write_fault"}
                or record["void_write_fault"] != preparation.recovery_inputs(write_fault=True)):
            raise ValueError("Expected an explicitly selected disposable Void write fault")
        spec = dict(spec, write_fault=True)
    if "void_recovery" in record:
        if spec["os"] != "void" or record["void_recovery"] != preparation.recovery_inputs():
            raise ValueError("Rebuild the Void recovery trial")
        spec = dict(spec, recovery=True)
    return spec, record


def verify_audit_profile(action, spec, record):
    """A generic smoke disk must never qualify for either three-boot experiment."""
    fields = {"profile", "input", "size", "image", "gzip", "probe"}
    if action not in ("void", "nixos") or record.get("profile") != action or spec.get("os") != action:
        raise ValueError("Audit action disagrees with the prepared system")
    expected = preparation.profiles()[action]
    if action == "void":
        fields.add("void_recovery")
        if (expected["init"] != "runit" or
                expected["url"] != "https://repo-default.voidlinux.org/live/20250202/"
                                   "void-aarch64-musl-ROOTFS-20250202.tar.xz" or
                expected["sha256"] != "8f66e05401a953d151b3e82d132437840e0b24a51edff27f13202c9010dfa27d" or
                spec.get("recovery") is not True or record.get("void_recovery") != preparation.recovery_inputs()):
            raise ValueError("Expected the pinned Void musl recovery fixture")
        expected = dict(expected, recovery=True)
        size = 768 * preparation.MiB
    else:
        fields.update(("nixos", "signer"))
        lock = nixos.verify_root_lock()
        if (expected["init"] != "systemd" or "recovery" in spec or
                record.get("signer") != lock["signer_fingerprint"] or
                record.get("nixos") != preparation.nixos_inputs()):
            raise ValueError("Expected the signed NixOS system fixture")
        size = 2304 * preparation.MiB
    if (spec != expected or set(record) != fields or record["input"] != expected["sha256"]
            or record["size"] != size):
        raise ValueError("Trial profile, release lock or recovery mode mismatch")


TRIAL_PREFIXES = ("OE_TRIAL_", "OE_NIXOS_", "OE_VOID_", "OE_XBPS_", "ORCHESTELLA/",
                  "ORCHESTELLA_GUEST_POWER_", "XBPS_SELF_UPDATE", "XBPS_INDEX=")
FILE_RECEIPT = re.compile(r"^\s*[0-9a-f]{64}  /usr/", re.M)
VOID_CUT_ERRORS = [
    "ERROR: [trans] failed to download `libcrypto3-3.5.10_1' package from `http://127.0.0.1:19223': I/O error",
    "Transaction failed! see above for errors.",
]


def guest_events(output):
    """Keep receipts inside the guest lifetime, before the outer host shuts down."""
    guest, _, host = output.partition("OE_UML_EXIT ")
    powers = list(re.finditer(r"\[[ \t]*\d+\.\d+\] reboot: Power down\r*$", guest, re.M))
    if len(powers) != 1:
        return []
    # Android can flush buffered UML startup diagnostics after the power line.
    # Neither these diagnostics nor the outer QEMU host may carry trial events.
    trailer = guest[powers[0].end():] + "\n" + host
    if (any(prefix in trailer for prefix in TRIAL_PREFIXES) or FILE_RECEIPT.search(trailer)
            or re.search(r"RSA (?:signed|signature)|(?:updated|installed) successfully|building '"
                         r"|Transaction failed!|ERROR:|- runit:|: (?:unpacking|configuring)", trailer)):
        return []
    return [line for line in guest[:powers[0].start()].splitlines() if line]


def classify_void_interruption(output):
    """Separate pre-unpack download cuts from package transaction failures."""
    lines = output.splitlines()
    unpacked = re.search(r":\s*(?:unpacking|configuring)\b", output, re.I) is not None
    if any(line.startswith(("OE_XBPS_WRITE_", "OE_VOID_ERROR")) for line in lines):
        return "package_transaction_interrupted" if unpacked else "error"
    failures = [line for line in lines if "Transaction failed!" in line or "ERROR:" in line]
    if "Transaction failed!" in output and failures != VOID_CUT_ERRORS:
        return "package_transaction_interrupted"
    if "XBPS_SELF_UPDATE=download_failed" in lines or "OE_XBPS_INTERRUPTED" in lines:
        return "package_transaction_interrupted" if unpacked else "download_interrupted"
    if "Transaction failed!" in output or (unpacked and "ERROR:" in output):
        return "package_transaction_interrupted"
    if re.search(r"XBPS_INDEX=unknown|SSL_connect|ERROR: \[reposync\]", output):
        return "package_transaction_interrupted" if unpacked else "index_unconfirmed"
    if "ERROR:" in output:
        return "error"
    if "XBPS_SELF_UPDATE=approval_required" in lines and "OE_XBPS_CUT " not in output:
        return "approval_required"
    if any(line.startswith("OE_VOID_RECOVERY ") for line in lines):
        return "completed_after_retry" if "OE_XBPS_RETRIED offset=32768" in lines else "completed"
    return "unknown"


def write_fault_receipt(output, nonce):
    """Require the actual unpack, mixed file hashes, refusal and late clean shutdown."""
    lines = guest_events(output)
    starts = [line for line in lines if line.startswith("OE_VOID_FAULT ")]
    identities = [line for line in lines if line.startswith("OE_TRIAL_GUEST ")]
    if len(starts) != 1 or len(identities) != 1:
        return None
    match = re.fullmatch(rf"OE_VOID_FAULT nonce={re.escape(nonce)} boot=([a-f0-9]{{32}}) pass=4", starts[0])
    if not match or classify_void_interruption(output) != "package_transaction_interrupted":
        return None
    signatures = ["musl-1.2.6_2: verifying RSA signature...", "libcrypto3-3.5.10_1: verifying RSA signature..."]
    expected = [
        starts[0], identities[0], "OE_VOID_AGENT_MISSING=127", "OE_VOID_AGENT_UNAVAILABLE=65",
        "14196 http://127.0.0.1:19223 (RSA signed)", "XBPS_SELF_UPDATE=approval_required",
        "OE_XBPS_REFUSED_UNCHANGED", "OE_XBPS_APPROVED_DISPOSABLE", *signatures,
        "OE_XBPS_DOWNLOAD_COMPLETE", *signatures, "musl-1.2.6_2: unpacking ...",
        "libcrypto3-3.5.10_1: unpacking ...", "OE_XBPS_WRITE_EXIT=153",
        "2ff1aa314c102ac044c36e55ae5cff389d40af9e080d72cfe9216bd26aff2596  /usr/lib/libc.so",
        "c1fda58651a20ba578a6e5415178dc51ba97e580a1acc5f81aa9c289c7c980ac  /usr/lib/libcrypto.so.3",
        "64fe425a2f1beb1a47eaa454fbee9c1fa090bea05bccbe5ddf8ec451f1fd0038  /usr/bin/xbps-install",
        "OE_XBPS_DB_UNCHANGED_PARTIAL=4194304", "OE_XBPS_WRITE_QUARANTINED",
        "ORCHESTELLA/READY 1", "ORCHESTELLA/OK power", "- runit: enter stage: /etc/runit/3",
        "- runit: leave stage: /etc/runit/3", "- runit: power off...",
    ]
    events = [line for line in lines if line in expected or line.lstrip().startswith(TRIAL_PREFIXES)
              or FILE_RECEIPT.match(line)
              or re.search(r"ERROR:|Transaction failed!|RSA signed|: (?:unpacking|configuring)"
                           r"|(?:installed|updated) successfully", line)]
    if events != expected:
        return None
    return dict(boot=match[1], interruption_kind="package_transaction_interrupted",
                partial_bytes=4194304, runit_stage3=True, disposition="discard_only")


def recovery_receipt(output, nonce, number):
    lines = guest_events(output)
    records = [line for line in lines if line.startswith("OE_VOID_RECOVERY ")]
    identities = [line for line in lines if line.startswith("OE_TRIAL_GUEST ")]
    if number not in (1, 2, 3) or len(records) != 1 or len(identities) != 1:
        return None
    kind = classify_void_interruption(output)
    if kind != ("download_interrupted", "completed_after_retry", "completed")[number - 1]:
        return None
    signed = [line for line in lines if re.fullmatch(r"[1-9]\d* http://127\.0\.0\.1:19223 \(RSA signed\)", line)]
    if len(signed) != int(number != 3):
        return None
    # The guest dumps the server trace *after* XBPS returns. Bind the cut and
    # restart to actual byte ranges for the same package, not just helper labels.
    request = "OE_XBPS_GET libcrypto3-3.5.10_1.aarch64-musl.xbps "
    # The signed, pinned loopback fixture is fetched once for disk sync and once uncached.
    # Only those two exact GETs may repeat. Package range receipts remain unique.
    index = "OE_XBPS_GET aarch64-musl-repodata offset=0 end=2096511"
    # Download-only XBPS emits its own "Transaction failed!" for the intended
    # range cut. Admit just that exact pair, in its original position in pass 1.
    stages = {
        1: ["XBPS_SELF_UPDATE=approval_required", *VOID_CUT_ERRORS,
            "XBPS_SELF_UPDATE=download_failed", "OE_XBPS_LISTEN", index, index,
            request + "offset=0 end=32768", "OE_XBPS_CUT bytes=32768", "OE_XBPS_INTERRUPTED"],
        2: ["libcrypto3-3.5.10_1: verifying RSA signature...",
            "libcrypto3-3.5.10_1: verifying RSA signature...",
            "musl-1.2.6_2: updated successfully.", "libcrypto3-3.5.10_1: updated successfully.",
            "libssl3-3.5.10_1: updated successfully.", "libxbps-0.60.7_1: updated successfully.",
            "xbps-0.60.7_1: updated successfully.", "XBPS_SELF_UPDATE=xbps-0.60.7_1",
            "tree-2.3.2_1: installed successfully.", "OE_XBPS_LISTEN", index, index,
            request + "offset=32768 end=2514068",
            "OE_XBPS_RETRIED offset=32768"],
        3: [],
    }
    ordered = [f"OE_VOID_BOOT pass={number} id=void arch=aarch64 pid1=runit online=0",
               identities[0], *signed, *stages[number], records[0], "ORCHESTELLA/READY 1", "ORCHESTELLA/OK power",
               "- runit: enter stage: /etc/runit/3", "- runit: leave stage: /etc/runit/3",
               "- runit: power off..."]
    events = []
    seen_requests = set()
    for line in lines:
        if line.startswith("OE_XBPS_GET ") and not line.startswith((request, "OE_XBPS_GET aarch64-musl-repodata ")):
            extra = re.fullmatch(r"OE_XBPS_GET ([\w.+-]+) offset=0 end=[1-9]\d*", line)
            if (not extra or extra[1] in seen_requests or not events or
                    events[-1] not in (index, request + "offset=32768 end=2514068")):
                return None
            seen_requests.add(extra[1])
            continue
        if (line.lstrip().startswith(TRIAL_PREFIXES) or line in ordered
                or "ERROR:" in line or "Transaction failed!" in line or "RSA signed" in line
                or line.endswith(("updated successfully.", "installed successfully."))):
            events.append(line)
    if events != ordered:
        return None
    expected = "0.59.2_3" if number == 1 else "0.60.7_1"
    match = re.fullmatch(
        rf"OE_VOID_RECOVERY nonce={re.escape(nonce)} pass={number} boot=(?P<boot>[a-f0-9]{{32}}) "
        rf"uid=1101 xbps=xbps-(?P<version>{re.escape(expected)})", records[0])
    if not match:
        return None
    return dict(match.groupdict(), interruption_kind=kind, runit_stage3=True,
                cut_bytes=32768 if number == 1 else None, resumed_at=32768 if number == 2 else None)


def system_receipt(output, nonce, number, backend="uml"):
    if re.search(r"OE_VOID_|OE_NIXOS_USER_PROFILE|\b(?:profile_scope|generation_scope)=user\b", output):
        return None
    lines = [line for line in guest_events(output) if line.lstrip().startswith((*TRIAL_PREFIXES, "building '"))]
    lock = nixos.load_root_lock()
    build = [f"building '{lock['expected_derivation']}'..."] if number == 1 else []
    if (number not in (1, 2, 3) or len(lines) != 3 + len(build)
            or lines[0] != "OE_NIXOS_BOOT id=nixos version=26.11 arch=aarch64 pid1=systemd online=0"
            or not lines[1].startswith("OE_TRIAL_GUEST ") or lines[2:-1] != build):
        return None
    match = re.fullmatch(
        rf"OE_NIXOS_SYSTEM nonce={re.escape(nonce)} backend={backend} pass={number} "
        r"boot=(?P<boot>[0-9a-f]{32}) running=(?P<running>[a-z0-9]{32}) "
        rf"selected=(?P<selected>[a-z0-9]{{32}}) uid=1101 daemon=active "
        rf"service={int(number == 2)} persisted=1", lines[-1])
    base = lock["base_system_path"].split("/")[-1].split("-")[0]
    second = lock["expected_gen2_hash"]
    if (not match or match["running"] != (second if number == 2 else base)
            or match["selected"] != (second if number == 1 else base)):
        return None
    data = match.groupdict()
    return dict(
        data,
        service=int(number == 2),
        generation_scope="system",
        system_profile_path="/nix/var/nix/profiles/system",
        user_profile_used=False,
        user_profile_generation=None,
        running_system_hash=data["running"],
        selected_system_hash=data["selected"],
    )


def passes(spec, userspace):
    if spec.get("write_fault"):
        if userspace:
            raise ValueError("The Void write fault needs an isolated native runit boot")
        return (4,)
    if not userspace and (spec["os"] == "nixos" or spec.get("recovery")):
        return (1, 2, 3)
    return (1, 2)


def guest_facts(output, spec):
    lines = [line for line in output.splitlines() if line.startswith("OE_TRIAL_GUEST ")]
    if len(lines) != 1:
        return None
    match = re.fullmatch(
        r"OE_TRIAL_GUEST id=(?P<id>\w+) version=(?P<version>[\w.-]+) init=(?P<init>\w+) "
        r"arch=(?P<arch>aarch64) uid=(?P<uid>1101) euid=(?P<euid>1101) "
        r"online=(?P<online>[\d,-]+) affinity=(?P<affinity>[\d,-]+) "
        r"page_bytes=(?P<page_bytes>4096|16384|65536) total_kib=(?P<total_kib>[1-9]\d*) "
        r"available_kib=(?P<available_kib>\d+)", lines[0])
    if (not match or match["id"] != spec["os"] or match["init"] != spec["init"]
            or (spec["os"] == "nixos" and match["version"] != "26.11")
            or (spec["os"] == "void" and match["version"] != "rolling")):
        return None
    return match.groupdict()


def complete(spec, rows, userspace):
    if not all(row.get("passed") is True for row in rows):
        return False
    if len(rows) != len(passes(spec, userspace)):
        return False
    if spec.get("write_fault"):
        row = rows[0]
        fault = row.get("fault") or {}
        return (row.get("returncode") == 0 and row.get("boot") == 4 and spec["os"] == "void"
                and fault.get("interruption_kind") == "package_transaction_interrupted"
                and fault.get("disposition") == "discard_only" and fault.get("runit_stage3") is True
                and fault.get("partial_bytes") == 4194304
                and re.fullmatch("[a-f0-9]{32}", fault.get("boot", "")) is not None)
    if userspace or not (spec.get("recovery") or spec["os"] == "nixos"):
        return True
    if any(row.get("boot") != number or row.get("returncode") != 0
           for number, row in enumerate(rows, 1)):
        return False
    receipts = [row.get("recovery" if spec.get("recovery") else "system") or {} for row in rows]
    if (any(not re.fullmatch(r"[0-9a-f]{32}", item.get("boot", "")) for item in receipts)
            or len({item["boot"] for item in receipts}) != 3):
        return False
    if spec.get("recovery"):
        return (spec["os"] == "void" and all(item.get("runit_stage3") is True for item in receipts)
                and receipts[0].get("cut_bytes") == receipts[1].get("resumed_at") == 32768
                and [item.get("interruption_kind") for item in receipts] ==
                ["download_interrupted", "completed_after_retry", "completed"])
    lock = nixos.load_root_lock()
    base, second = lock["base_system_path"].split("/")[-1][:32], lock["expected_gen2_hash"]
    return ([(item.get("running"), item.get("selected"), item.get("service")) for item in receipts] ==
            [(base, second, 0), (second, base, 1), (base, base, 0)])


def check_output(output, spec, nonce, number, userspace):
    if "Kernel panic" in output or "UM_INIT_ERROR" in output:
        return False
    if not userspace and (spec.get("recovery") or spec.get("write_fault") or spec["os"] == "nixos"):
        # Both trial launchers pin ncpus=1. Keep the observed values in
        # guest_facts for diagnostics even when they disqualify this run.
        facts = guest_facts(output, spec)
        if not facts or facts["online"] != "0" or facts["affinity"] != "0":
            return False
    if spec.get("write_fault"):
        return not userspace and number == 4 and write_fault_receipt(output, nonce) is not None
    if not userspace and spec.get("recovery"):
        return recovery_receipt(output, nonce, number) is not None
    if not userspace and spec["os"] == "nixos":
        return (system_receipt(output, nonce, number) is not None and "OE_NIXOS_ERROR" not in output
                and "missing_dev_fd" not in extract_diagnostics(output))
    expected = "oe-trial" if userspace else spec["init"]
    mode = "userspace" if userspace else "native"
    marker = (f"OE_TRIAL_RESULT id={spec['os']} init={expected} mode={mode} "
              f"pass={number} tools=1 disk=1 nonce={nonce}")
    lines = output.splitlines()
    return lines.count(marker) == 1


DIAGNOSTIC_TOKENS = (
    ("missing_dev_fd", ("/dev/fd/",)),
    ("missing_kexec_sysctl", ("kexec_load_disabled",)),
    ("missing_yama_sysctl", ("yama.ptrace_scope", "yama/ptrace_scope")),
    ("missing_perf_sysctl", ("perf_event_paranoid",)),
    ("missing_securityfs", ("mount: /sys/kernel/security: mount point does not exist",)),
    ("tzdata_provides", ("invalid provides: py3:tzdata",)),
    ("tempdir_disk_backed", ("is not on tmpfs",)),
    ("dinit_start_timeout", ("start-timeout",)),
    ("dinit_stop_timeout", ("stop-timeout",)),
    ("service_timed_out", ("timed out",)),
    ("stage2_init", ("stage-2-init",)),
)


def parse_timing(output, spec, number, userspace, host_seconds):
    expected = "oe-trial" if userspace else spec["init"]
    mode = "userspace" if userspace else "native"
    pattern = re.compile(
        rf"^OE_TRIAL_TIMING id={re.escape(spec['os'])} init={re.escape(expected)} "
        rf"mode={mode} pass={number} "
        r"start_ms=(-?\d+) tools_ms=(-?\d+) disk_ms=(-?\d+) sync_ms=(-?\d+)$"
    )
    matches = [m for line in output.splitlines() if (m := pattern.match(line))]
    if len(matches) != 1:
        return None
    start_ms, tools_ms, disk_ms, sync_ms = (int(v) for v in matches[0].groups())
    if start_ms < 0 or tools_ms < start_ms or disk_ms < tools_ms or sync_ms < disk_ms:
        return None
    sync_s = sync_ms / 1000.0
    shutdown_s = round(host_seconds - sync_s, 3) if host_seconds >= sync_s else None
    return {
        "start_ms": start_ms,
        "tools_ms": tools_ms,
        "disk_ms": disk_ms,
        "sync_ms": sync_ms,
        "userspace_check_ms": tools_ms - start_ms,
        "persistence_ms": disk_ms - tools_ms,
        "sync_wait_ms": sync_ms - disk_ms,
        "estimated_shutdown_s": shutdown_s,
    }


def extract_diagnostics(output):
    lowered = output.lower()
    return [label for label, needles in DIAGNOSTIC_TOKENS
            if any(needle.lower() in lowered for needle in needles)]


def parse_transport(listing):
    rows = [line.split() for line in listing.splitlines()
            if line.strip() and not line.startswith(("*", "List of devices"))]
    if len(rows) != 1 or len(rows[0]) < 3 or rows[0][1] != "device":
        raise RuntimeError("Expected exactly one online device")
    ids = [field.partition(":")[2] for field in rows[0] if re.fullmatch(r"transport_id:[1-9]\d*", field)]
    if len(ids) != 1:
        raise RuntimeError("Missing or ambiguous device transport")
    return rows[0][0], ids[0]


class _TrialDisk:
    """One private staging directory on one live transport. Never adopt a previous run."""

    def __init__(self, phone):
        self.phone = phone
        self.leaf = phone.leaf
        if not re.fullmatch("cache/trial-[a-f0-9]{12}", self.leaf):
            raise ValueError("Invalid trial directory")
        phone.check_identity()
        self.binding = (phone.adb, phone.target, phone.package)
        self._check_session()
        # A setgid Android cache gives new directories 2700 and its cache group.
        # Capture the directory inode and the empty archive inode before sending bytes.
        receipt = phone.private(
            "set -eu; umask 077; test ! -L cache; test -d cache; "
            f'test "$(stat -c %u cache)" = "$(id -u)"; mkdir {self.leaf}; cd {self.leaf}; '
            'test "$(stat -c %u .)" = "$(id -u)"; '
            'case "$(stat -c %a .)" in 700) test "$(stat -c %g .)" = "$(id -g)";; '
            '2700) test -g ..; test "$(stat -c %g .)" = "$(stat -c %g ..)";; *) exit 1;; esac; '
            'mkdir tmp .uml; set -C; test ! -L disk.gz; : > disk.gz; '
            'stat -c %d:%i:%u:%g:%a .; stat -c %d:%i .. tmp .uml disk.gz')
        lines = receipt.splitlines()
        if (len(lines) != 5 or not re.fullmatch(r"\d+:\d+:\d+:\d+:2?700", lines[0])
                or not all(re.fullmatch(r"\d+:\d+", item) for item in lines[1:])):
            raise RuntimeError("Missing private directory ownership receipt")
        self.directory, self.cache, self.tmp, self.uml, self.archive = lines
        self.owner, self.mode = self.directory.split(":", 2)[2].rsplit(":", 1)
        self.disk = None

    def _check_session(self):
        phone = self.phone
        phone.check_identity()
        if ((phone.adb, phone.target, phone.package) != self.binding or phone.leaf != self.leaf
                or phone.call("shell", "am get-current-user") != "0"):
            raise RuntimeError("Trial user, package, directory or transport changed")

    def _command(self, command):
        # Every receiver starts in the application directory. Recheck the binding
        # inside the process that will actually touch the files.
        return (
            'set -eu; umask 077; test ! -L cache; '
            f'test "$(stat -c %d:%i cache)" = {self.cache}; test ! -L {self.leaf}; cd {self.leaf}; '
            f'test "$(stat -c %d:%i:%u:%g:%a .)" = {self.directory}; '
            'test "$(id -u)" = "$(stat -c %u .)"; '
            'subdir() { test ! -L "$1"; test -d "$1"; '
            f'test "$(stat -c %d:%i:%u:%g:%a "$1")" = "$2:{self.owner}:{self.mode}"; }}; '
            f'subdir tmp {self.tmp}; subdir .uml {self.uml}; '
            'regular() { test ! -L "$1"; test -f "$1"; '
            f'test "$(stat -c %u:%g:%a:%h "$1")" = {self.owner}:600:1; }}; '
            f'regular disk.gz; test "$(stat -c %d:%i disk.gz)" = {self.archive}; '
            + (f'regular disk; test "$(stat -c %d:%i disk)" = {self.disk}; ' if self.disk else "")
            + command)

    def _run(self, command, timeout=30):
        return self.phone.private(self._command(command), timeout)

    def _check_file(self, name, size, expected, timeout, guard=""):
        reply = self._run(f'{guard}regular {name}; stat -c %s {name}; sha256sum {name}', timeout)
        if reply.split() != [str(size), expected, name]:
            raise RuntimeError("Trial file length or SHA-256 differs: " + name)

    def _send_piece(self, data):
        self._check_session()
        # exec-in does not relay a remote exit code. Never open a previously
        # checked filename with a second, truncating dd process. The receiver
        # creates its file exclusively and writes to that same descriptor.
        ticket = "receipt-" + secrets.token_hex(12)
        absent = f"test ! -e piece; test ! -L piece; test ! -e {ticket}; test ! -L {ticket}"
        self._run(absent)
        receiver = self._command(f"{absent}; set -C; exec 3>piece; {FD_ID} <&3 > {ticket}; cat >&3")
        phone = self.phone
        try:
            sp.run([phone.adb, *phone.target, "exec-in", "run-as", phone.package,
                    "sh", "-c", receiver], input=data,
                   stdout=sp.DEVNULL, stderr=sp.PIPE, check=True, timeout=120)
        except (sp.CalledProcessError, sp.TimeoutExpired):
            # A lost reply is not an acknowledgement. Only a full readback
            # on the original transport can authorize the next operation.
            pass
        self._check_session()
        inode = self._run(f"regular {ticket}; cat {ticket}")
        if not re.fullmatch(r"\d+:\d+", inode):
            raise RuntimeError("Missing block creation receipt")
        guard = f'regular {ticket}; regular piece; test "$(stat -c %d:%i piece)" = {inode}; '
        self._check_file("piece", len(data), hashlib.sha256(data).hexdigest(), 60, guard)
        return ticket, inode, guard

    def _confirmed_prefix(self, offset, prefix, data):
        self._check_session()
        reply = self._run("stat -c %s disk.gz; sha256sum disk.gz", 240).split()
        if len(reply) != 3 or not reply[0].isdigit() or reply[2] != "disk.gz":
            raise RuntimeError("Missing archive prefix receipt")
        added = int(reply[0]) - offset
        if not 0 <= added <= len(data):
            raise RuntimeError("Archive length outside current block")
        candidate = prefix.copy()
        candidate.update(data[:added])
        if candidate.hexdigest() != reply[1]:
            raise RuntimeError("Archive prefix mismatch")
        return added

    def transfer(self, source, record):
        length = os.fstat(source.fileno()).st_size
        offset = recoveries = 0
        prefix = hashlib.sha256()
        while offset < length:
            data = source.read(min(BLOCK_SIZE, length - offset))
            if not data:
                raise ValueError("Short local archive")
            ticket, inode, guard = self._send_piece(data)
            try:
                acknowledgement = self._run(
                    f'{guard}test "$(stat -c %s disk.gz)" = {offset}; '
                    f'exec 4<piece; test "$({FD_ID} <&4)" = {inode}; '
                    f'exec 3>>disk.gz; test "$({FD_ID} <&3)" = {self.archive}; '
                    'cat <&4 >&3; stat -c %s disk.gz', 60)
            except (sp.CalledProcessError, sp.TimeoutExpired):
                acknowledgement = None
            if acknowledgement == str(offset + len(data)):
                added = len(data)
            else:
                # Never repeat a blind append. The previous command may have
                # committed all, part, or none of the bytes before losing its reply.
                if recoveries >= 2:
                    raise RuntimeError("Block acknowledgement retry limit exceeded")
                recoveries += 1
                added = self._confirmed_prefix(offset, prefix, data)
                source.seek(offset + added)
            prefix.update(data[:added])
            offset += added
            self._run(f"{guard}rm piece {ticket}")
        if source.read(1) or prefix.hexdigest() != record["gzip"]:
            raise ValueError("Local archive changed during transfer")
        self._check_session()
        self._check_file("disk.gz", length, record["gzip"], 240)
        inode = self._run("test ! -e disk; test ! -L disk; set -C; exec 3>disk; "
                          f"{FD_ID} <&3; gzip -dc disk.gz >&3", 480)
        if not re.fullmatch(r"\d+:\d+", inode):
            raise RuntimeError("Missing new disk identity")
        self.disk = inode
        self._check_file("disk", record["size"], record["image"], 480)
        self._check_session()
        self._run("true")

    def release(self):
        name = self.leaf.split("/")[1]
        self._check_session()
        self._run('test -z "$(ls -A tmp)"; test -z "$(ls -A .uml)"; '
                  'test "$(ls -A | sort)" = "$(printf \'.uml\\ndisk\\ndisk.gz\\ntmp\')"; '
                  'rmdir .uml tmp; rm disk.gz disk; cd ..; '
                  f'test "$(stat -c %d:%i .)" = {self.cache}; test ! -L {name}; '
                  f'test "$(stat -c %d:%i:%u:%g:%a {name})" = {self.directory}; '
                  f'rmdir {name}; test ! -e {name}')


class Phone:
    def __init__(self, adb, purpose):
        if purpose not in ("w04", "w0211"):
            raise ValueError("Unsupported QA purpose")
        self.adb = adb
        self.target = ("-d",)
        self._identity = None
        self._trial_disk = None
        self.package = QA + purpose
        self.leaf = "cache/trial-" + secrets.token_hex(6)
        self.owned = False

    def check_identity(self):
        listing = sp.check_output([self.adb, "devices", "-l"], stderr=sp.PIPE, timeout=30)
        identity = parse_transport(listing.decode("utf8", "replace"))
        if self._identity is None:
            self._identity = identity
            self.target = ("-t", identity[1])
        if identity != self._identity or self.target != ("-t", identity[1]):
            raise RuntimeError("Device or transport changed during trial")

    def call(self, *args, timeout=30):
        raw = sp.run([self.adb, *self.target, *args], stdout=sp.PIPE, stderr=sp.STDOUT,
                     timeout=timeout, check=True)
        return raw.stdout.decode("utf8", "replace").strip()

    def private(self, script, timeout=30):
        return self.call("shell", shlex.join(["run-as", self.package, "sh", "-c", script]),
                         timeout=timeout)

    def idle(self):
        if self.call("shell", "pidof libuml_kernel_full.so libuml_kernel.so || true"):
            raise RuntimeError("A UML process is active")
        states = self.private("for f in files/instances/*.properties; do "
                              "if test -f \"$f\"; then grep '^state=' \"$f\" || exit 1; fi; done")
        if any(s != "state=STOPPED" for s in states.splitlines()):
            raise RuntimeError("Stop every instance before a trial")

    def preflight(self, apk):
        self.check_identity()
        if (self.call("shell", "getprop ro.kernel.qemu") == "1" or
                self.call("shell", "getconf PAGE_SIZE") != "4096" or
                self.call("shell", "getprop ro.product.cpu.abi") != "arm64-v8a"):
            raise RuntimeError("Expected a physical 4 KiB ARM64 phone")
        source = self.call("shell", "pm path " + self.package).removeprefix("package:")
        if not re.fullmatch(r"/data/app/[\w~=/+.-]+/base\.apk", source):
            raise RuntimeError("Expected one base APK")
        base = source.removesuffix("/base.apk") + "/lib/arm64/"
        if self.call("shell", "sha256sum " + source).split()[0] != digest(apk):
            raise RuntimeError("Installed APK differs")
        with zipfile.ZipFile(apk) as package:
            for name in (KERNEL, STUB):
                with package.open("lib/arm64-v8a/" + name) as library:
                    wanted = hashlib.file_digest(library, "sha256").hexdigest()
                verify_full_payload("kernel" if name == KERNEL else "stub", wanted)
                if self.private("sha256sum " + base + name).split()[0] != wanted:
                    raise RuntimeError("UML payload differs")
        self.idle()
        return base

    def stage(self, directory, record):
        if self.owned:
            raise RuntimeError("Current trial is still in use")
        packed = Path(directory) / "root.ext4.gz"
        if (packed.resolve() != Path(os.path.abspath(packed)) or not packed.is_file()
                or not re.fullmatch("[0-9a-f]{64}", record.get("gzip", ""))
                or not re.fullmatch("[0-9a-f]{64}", record.get("image", ""))
                or type(record.get("size")) is not int or not 0 < record["size"] <= 3 * 1024**3):
            raise ValueError("Invalid trial archive or receipt")
        identity = packed.lstat()
        with packed.open("rb") as source:
            if not os.path.samestat(identity, os.fstat(source.fileno())):
                raise ValueError("Trial source replaced before opening")
            try:
                disk = _TrialDisk(self)
                disk.transfer(source, record)
            except Exception as error:
                if re.fullmatch("cache/trial-[a-f0-9]{12}", self.leaf):
                    error.add_note(f"Check {self.leaf} manually before cleanup. No automatic reuse.")
                raise
        self._trial_disk = disk
        self.owned = True

    def _require_staged(self):
        if not self.owned or self._trial_disk is None or not self._trial_disk.disk:
            raise RuntimeError("No verified trial disk")
        self._trial_disk._check_session()
        return self._trial_disk._command("")

    def boot(self, base, spec, nonce, number, userspace):
        entry = self._require_staged()
        if number not in passes(spec, userspace):
            raise ValueError("Pass not enabled for this trial")
        self.idle()
        init = "/oe-trial" if userspace else "/sbin/init"
        system = spec["os"] == "nixos" and not userspace
        if system:
            init = "/oe-nixos-init"
        limit = 270 if system or spec.get("recovery") or spec.get("write_fault") else 180
        target = "systemd.unit=oe-trial.service" if spec["init"] == "systemd" and not userspace else ""
        # Keep the standalone probe deterministic. ADB is noninteractive and
        # init writes the receipt through /dev/console, which must reach fd 1.
        command = (f"{entry}export TMPDIR=$PWD/tmp HOME=$PWD && "
                   f"exec timeout -k 8 {limit} {base}{KERNEL} mem=1536M ncpus=1 rw console=tty0 loglevel=4 "
                   f"con=null ssl=null con0=fd:0,fd:1 seccomp=on panic=1 stub_exe={base}{STUB} "
                   f"ubd0=$PWD/disk umroot=/dev/ubda umrootfstype=ext4 uminit={init} "
                   f"um.standalone=1 orchestella.gpu=0 oe.trial={nonce} oe.pass={number} {target} < /dev/null")
        before = time.monotonic()
        try:
            text = self.private(command, limit + 45)
            code = 0
        except sp.CalledProcessError as error:
            text = error.stdout.decode("utf8", "replace")
            code = error.returncode
        elapsed = round(time.monotonic() - before, 3)
        booted = check_output(text, spec, nonce, number, userspace)
        reasons = [word for word in ("Kernel panic", "UM_INIT_ERROR", "Permission denied",
                   "OE_TRIAL_START", "OE_TRIAL_RESULT", "tools=0", "disk=0",
                   "Failed to execute", "No such file")
                   if word in text]
        timing = parse_timing(text, spec, number, userspace, elapsed)
        diagnostics = extract_diagnostics(text)
        self.idle()
        row = dict(boot=number, returncode=code, seconds=elapsed,
                   markers=reasons, timing=timing, diagnostics=diagnostics,
                   passed=booted and code == 0, requested_cpus=1, guest=guest_facts(text, spec))
        if system:
            row["system"] = system_receipt(text, nonce, number)
        if not userspace and spec.get("recovery"):
            row["recovery"] = recovery_receipt(text, nonce, number)
        if spec.get("write_fault"):
            row["fault"] = write_fault_receipt(text, nonce)
        return row

    def release(self):
        if not self.owned:
            return
        self._require_staged()
        self.idle()
        self._trial_disk.release()
        self.owned = False
        self._trial_disk = None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default=os.getenv("ADB", "adb"))
    parser.add_argument("--purpose", choices=("w04", "w0211"), default="w04")
    parser.add_argument("--app-apk", type=Path, required=True)
    parser.add_argument("--trial", type=Path, required=True)
    parser.add_argument("--userspace", action="store_true")
    parser.add_argument("--void-write-fault", action="store_true",
                        help="Allow one disposable package write fault, never a normal recovery pass")
    args = parser.parse_args()
    if args.void_write_fault and args.userspace:
        parser.error("Cannot run the write fault in userspace mode")
    spec, record = validate(args.trial, write_fault=args.void_write_fault)
    phone = Phone(args.adb, args.purpose)
    result = dict(profile=record["profile"], userspace_only=args.userspace, boots=[], passed=False)
    base = phone.preflight(args.app_apk)
    result["host_page_bytes"] = 4096
    nonce = secrets.token_hex(16)
    try:
        phone.stage(args.trial, record)
        for number in passes(spec, args.userspace):
            observation = phone.boot(base, spec, nonce, number, args.userspace)
            result["boots"].append(observation)
            if not observation["passed"]:
                break
        result["passed"] = complete(spec, result["boots"], args.userspace)
    finally:
        phone.release()
        result["released"] = True
    print(json.dumps(result))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
