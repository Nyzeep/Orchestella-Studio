"""Exercise an explicitly selected, stopped Debian W04 QA instance over USB.

The default tests local forwarding and Docker. --verify-lan additionally opens
one random high port on the phone's private Wi-Fi for up to 20 seconds. Use a
trusted network shared with the host. The guest responds only to the QA echo
or serves a static per-run HTTP body when --service-reboot is selected.

Requires a matching W04 debug APK + instrumentation APK and a disposable,
provisioned Debian 13 full UML instance. The probe upgrades managed guest
scripts, installs Docker if needed, tests and stops it, then shuts down the
instance. --forward-only skips Docker checks but a minimal guest without
Python still needs the packaged feature bootstrap.

Use --service-reboot after the managed Docker check. It needs a previously
validated Alpine image or cached rootfs and an enabled docker.service. It
exercises a read-only HTTP container while the app is in the background,
shuts the guest down, and checks automatic recovery with no second docker run.
For an eight-hour USB run add --background-seconds 28800 (maximum 43200).
Keep the host awake. Above one hour HTTP is sampled every five minutes.
Ctrl+C requests cleanup. If USB or the host disappears, the device stops the
background test when its host lease expires. --last-status reads the last
private checkpoint without starting a test. It cannot certify a pass.
--check-ssh instead checks an existing guest OpenSSH listener via a temporary
phone loopback port, without installation, login, saved rules or LAN access.
It also reports managed editor status without starting or exposing it.
During the background phase you may turn off the screen or change the default
network manually. Read a checkpoint with the same --instance-id and --last-status.
For --require-screen-off, turn the screen off after Home and before the first
sample. Every scheduled HTTP sample must observe a noninteractive device,
the instance's foreground service and a held CPU wake lock. These observations
cannot rule out brief changes between samples. The probe stops on a missed check.
Use --wake-for-reboot to request a single display wake for the second UI boot
after a verified background interval and clean shutdown. This never unlocks a device.
If cleanup_pending is true, check the stopped instance and rerun --service-reboot
with its short default on the same disk to reconcile only the marked resources.
The receipt counts observations only. No network addresses or handles are saved.
"""
import argparse
import http.client
import ipaddress
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import time
import uuid


PACKAGE = "io.github.nyzeep.orchestella.qa.w04"
RUNNER = PACKAGE + ".test/io.github.nyzeep.orchestella.W04DesktopAcceptanceProbe"
MAX_SECONDS = 43200


def resolve_adb(explicit):
    """Prefer explicit/SDK adb and refuse Windows' legacy system adb.exe stub."""
    if explicit:
        candidate = explicit
    elif os.name == "nt":
        candidates = [
            os.path.join(root, "platform-tools", "adb.exe")
            for root in (os.environ.get("ANDROID_SDK_ROOT"), os.environ.get("ANDROID_HOME"))
            if root
        ]
        candidate = next((p for p in candidates if os.path.isfile(p)), None) or shutil.which("adb") or "adb"
    else:
        candidate = shutil.which("adb") or "adb"
    if os.name == "nt":
        resolved = candidate if os.path.isabs(candidate) else (shutil.which(candidate) or candidate)
        if resolved.replace("/", "\\").lower().endswith("\\windows\\adb.exe"):
            raise RuntimeError(
                "Legacy Windows adb.exe detected; pass --adb <SDK>/platform-tools/adb.exe or set ADB"
            )
    return candidate


def verified_peer(adb):
    # Use only the attached phone's own Wi-Fi address. No host or port sweep.
    raw = subprocess.check_output([*adb, "shell", "ip -o -4 addr show wlan0"], timeout=10, text=True)
    addresses = re.findall(r"\binet ([0-9.]+/[0-9]+)", raw)
    if len(addresses) != 1:
        raise RuntimeError("Expected one Android Wi-Fi address")
    peer = ipaddress.IPv4Interface(addresses[0])
    if not any(peer.ip in ipaddress.ip_network(net) for net in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
        raise RuntimeError("A private Wi-Fi network is required")
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as route:
        route.connect((str(peer.ip), 9))
        if ipaddress.ip_address(route.getsockname()[0]) not in peer.network:
            raise RuntimeError("Host and phone must share the same subnet")
    return str(peer.ip)


def exchange(adb, peer, token, process, service_reboot=False):
    deadline = time.monotonic() + 600
    while process.poll() is None and time.monotonic() < deadline:
        ready = subprocess.run([*adb, "shell", f"run-as {PACKAGE} cat cache/w04-lan-{token}"],
                               capture_output=True, text=True, timeout=5)
        if ready.returncode != 0:
            time.sleep(0.6)
            continue
        port = int(ready.stdout.strip())
        if not 49152 <= port <= 65535:
            raise RuntimeError("Invalid QA listener")
        endpoint = peer, port
        if service_reboot:
            client = http.client.HTTPConnection(*endpoint, timeout=5)
            try:
                client.request("GET", "/")
                response = client.getresponse()
                if response.status != 200 or response.read(37) != ("w04-" + token).encode("ascii"):
                    raise RuntimeError("Unexpected service response")
            finally:
                client.close()
        else:
            nonce = str(uuid.uuid4()).encode("ascii")
            with socket.create_connection(endpoint, timeout=5) as stream:
                stream.sendall(nonce)
                with stream.makefile("rb") as reply:
                    if reply.read(40) != b"TCP:" + nonce:
                        raise RuntimeError("Unexpected TCP reply")
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as datagram:
                datagram.settimeout(5)
                datagram.connect(endpoint)
                datagram.send(nonce)
                if datagram.recv(64) != b"UDP:" + nonce:
                    raise RuntimeError("Unexpected UDP reply")
        subprocess.run([*adb, "shell", f"run-as {PACKAGE} touch cache/w04-ack-{token}"], check=True, timeout=5)
        return True
    return False


def background_ok(service, seconds, *, require_screen_off=False):
    # Match the on-device sample schedule. A frozen process must not catch up
    # with a burst of successful checks at the end of the requested duration.
    if type(seconds) is not int or not 15 <= seconds <= MAX_SECONDS:
        return False
    cadence = 30 if seconds <= 3600 else 300
    count = max(6, (seconds + cadence - 1) // cadence)
    interval_ms = (seconds * 1000 + count - 1) // count
    keys = ("background_target_s", "background_checks", "background_ms", "max_gap_ms",
            "noninteractive_checks", "network_changes")
    supervised = seconds > 3600 or require_screen_off
    if supervised:
        keys += ("background_planned", "interval_ms", "foreground_service_checks", "wake_lock_checks")
    if not all(type(service.get(k)) is int for k in keys):
        return False
    if supervised:
        if not (service.get("supervised") is True
                and service["background_planned"] == service["foreground_service_checks"] == count
                and service["interval_ms"] == interval_ms and 0 <= service["wake_lock_checks"] <= count
                and service["background_ms"] <= seconds * 1000 + 10000):
            return False
    if require_screen_off and not (service["noninteractive_checks"] == service["wake_lock_checks"] == count):
        return False
    return (service["background_target_s"] == seconds and service["background_checks"] == count
            and seconds * 1000 <= service["background_ms"] <= count * service["max_gap_ms"]
            and 0 < service["max_gap_ms"] <= interval_ms + 10000
            and 0 <= service["noninteractive_checks"] <= count and 0 <= service["network_changes"] <= count)


def valid_receipt(phases, service_reboot, verify_lan, forward_only, background_seconds=15, check_ssh=False,
                  *, require_screen_off=False):
    if not isinstance(phases, dict) or any(not isinstance(phases[k], dict) for k in
            ("service", "stop", "first_stop", "forwarding", "docker", "local_ssh") if k in phases):
        return False

    def stopped(name):
        receipt = phases.get(name, {})
        return receipt.get("stopped") is True and receipt.get("forced") is False

    if not stopped("stop"):
        return False
    if require_screen_off:
        if not service_reboot or check_ssh or forward_only:
            return False
        for name in ("boot", "second_boot"):
            boot = phases.get(name)
            if not isinstance(boot, dict) or type(boot.get("ready_ms")) is not int or boot["ready_ms"] <= 0:
                return False
    if check_ssh:
        ssh = phases.get("local_ssh", {})
        return (not (verify_lan or forward_only or service_reboot)
                and all(ssh.get(k) is True for k in ("relay_ready", "loopback_bound", "openssh_banner", "revoked")))
    if service_reboot:
        service = phases.get("service", {})
        return (stopped("first_stop")
                and service.get("cleanup_pending") is False
                and all(service.get(k) is True for k in ("guest_http", "initial_http", "new_kernel", "same_container",
                                                         "same_backend", "same_volume", "recovered_http", "cleaned",
                                                         "container_listed", "container_stopped", "container_started"))
                and service.get("first_listener_closed") is True
                and background_ok(service, background_seconds, require_screen_off=require_screen_off)
                and (not verify_lan or (service.get("lan_http") is True and service.get("lan_stayed_closed") is True)))
    forwarding = phases.get("forwarding", {})
    return (all(forwarding.get(k) is True for k in ("tcp_round_trip", "udp_round_trip",
                                                    "same_host_port", "listeners_revoked"))
            and (not verify_lan or forwarding.get("lan_tcp_udp") is True)
            and (forward_only or phases.get("docker", {}).get("container_port") is True))


def owner(adb, token, action):
    # A refresh must never recreate a revoked lease.
    command = {"create": "touch", "refresh": "touch -c", "cancel": "rm -f"}[action]
    subprocess.run([*adb, "shell", f"run-as {PACKAGE} {command} cache/w04-owner-{token}"],
                   capture_output=True, check=True, timeout=10)


def reboot_waiting(result, seconds, *, require_screen_off=False):
    """Only a verified end of the background phase may trigger a display wake."""
    phases = result.get("phases")
    if not isinstance(phases, dict) or result.get("stage") != "second_boot" or result.get("status") != "incomplete":
        return False
    stop = phases.get("first_stop")
    service = phases.get("service")
    return (isinstance(stop, dict) and stop.get("stopped") is True and stop.get("forced") is False
            and isinstance(service, dict) and service.get("first_listener_closed") is True
            and (not require_screen_off or (service.get("cleanup_pending") is True
                                            and "second_boot" not in phases and "stop" not in phases))
            and background_ok(service, seconds, require_screen_off=require_screen_off))


def wait_for_result(process, adb, token, seconds, supervised, *, wake_instance=None, require_screen_off=False):
    earliest = time.monotonic() + seconds
    deadline = earliest + 2400
    pending = supervised and wake_instance is not None
    while True:
        now = time.monotonic()
        left = deadline - now
        if left <= 0:
            raise TimeoutError("instrumentation_timeout")
        # Keep normal lease cadence for long soaks. Check more frequently only
        # when the controlled reboot could be waiting for Android's UI thread.
        interval = min(90, max(10, earliest - now)) if pending else 90
        try:
            return process.communicate(timeout=min(interval, left) if supervised else left)[0]
        except subprocess.TimeoutExpired:
            if supervised:
                owner(adb, token, "refresh")
            if pending and time.monotonic() >= earliest:
                status = checkpoint(adb, wake_instance, token)
                if reboot_waiting(status, seconds, require_screen_off=require_screen_off) and process.poll() is None:
                    subprocess.run([*adb, "shell", "input", "keyevent", "KEYCODE_WAKEUP"],
                                   check=True, capture_output=True, timeout=10)
                    pending = False
                    print("Sent one display wake for the second boot after verified background checks.",
                          file=sys.stderr, flush=True)


def checkpoint(adb, instance_id, token=None):
    try:
        raw = subprocess.check_output([*adb, "shell", f"run-as {PACKAGE} cat files/w04-probe-result.json"],
                                      stderr=subprocess.DEVNULL, text=True, timeout=10)
        result = json.loads(raw)
        if (result.get("phase") != "server" or result.get("instance_id") != str(instance_id)
                or token is not None and result.get("run_token") != token):
            return {}
        return {"status": result.get("status"), "stage": result.get("failed_stage", result.get("stage")),
                "error": result.get("error"), "phases": result.get("phases", {})}
    except (OSError, subprocess.SubprocessError, ValueError, AttributeError):
        return {}


def instrumentation_result(output):
    """Pair exactly one probe receipt with Android's terminal result.

    adb can return zero even when Instrumentation was cancelled. A truncated
    stream, crash or second result must never authenticate a partial success.
    """
    prefix = "INSTRUMENTATION_RESULT: w04_desktop_result="
    terminal = "INSTRUMENTATION_CODE:"
    lines = [line.strip() for line in output.splitlines() if line.strip()]
    receipts = [line[len(prefix):] for line in lines if line.startswith(prefix)]
    codes = [line[len(terminal):].strip() for line in lines if line.startswith(terminal)]
    if (len(receipts) != 1 or len(codes) != 1 or not lines[-1].startswith(terminal)
            or codes[0] not in ("-1", "0")
            or any(line.startswith(("INSTRUMENTATION_FAILED:", "INSTRUMENTATION_ABORTED:",
                                    "INSTRUMENTATION_RESULT: shortMsg=", "INSTRUMENTATION_RESULT: longMsg="))
                   for line in lines)):
        raise RuntimeError("Incomplete or ambiguous W04 instrumentation")
    return json.loads(receipts[0]), int(codes[0])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default=os.environ.get("ADB"))
    parser.add_argument("--instance-id", type=uuid.UUID, required=True)
    parser.add_argument("--verify-lan", action="store_true")
    scope = parser.add_mutually_exclusive_group()
    scope.add_argument("--forward-only", action="store_true")
    scope.add_argument("--service-reboot", action="store_true")
    scope.add_argument("--check-ssh", action="store_true")
    scope.add_argument("--last-status", action="store_true")
    parser.add_argument("--background-seconds", type=int, help="15-43200 seconds, with --service-reboot only")
    parser.add_argument("--require-screen-off", action="store_true",
                        help="require noninteractive, foreground service and CPU wake lock at every reboot-test sample")
    parser.add_argument("--wake-for-reboot", action="store_true",
                        help="wake the screen once during the second UI boot, without unlocking")
    args = parser.parse_args()
    if args.wake_for_reboot and not args.service_reboot:
        parser.error("--wake-for-reboot requires --service-reboot")
    if args.require_screen_off and not args.service_reboot:
        parser.error("--require-screen-off requires --service-reboot")
    if args.background_seconds is not None and (not args.service_reboot or not 15 <= args.background_seconds <= MAX_SECONDS):
        parser.error("--background-seconds requires --service-reboot and a value from 15 to 43200")
    if args.verify_lan and (args.check_ssh or args.last_status):
        parser.error("LAN is unavailable for this local check")
    seconds = args.background_seconds or 15
    adb = [resolve_adb(args.adb), "-d"]
    if args.last_status:
        last = checkpoint(adb, args.instance_id)
        print(json.dumps({"observation_only": True, "last": last}, ensure_ascii=True))
        return 0 if last else 1
    peer = verified_peer(adb) if args.verify_lan else None
    token = uuid.uuid4().hex
    command = [*adb, "shell", "am", "instrument", "-w", "-r", "-e", "phase", "server",
               "-e", "run_token", token, "-e", "instance_id", str(args.instance_id),
               "-e", "verify_lan", str(args.verify_lan).lower(),
               "-e", "forward_only", str(args.forward_only).lower(),
               "-e", "check_ssh", str(args.check_ssh).lower(),
               "-e", "supervised", str(args.service_reboot).lower(),
               "-e", "require_screen_off", str(args.require_screen_off).lower(),
               "-e", "background_seconds", str(seconds),
               "-e", "service_reboot", str(args.service_reboot).lower(), RUNNER]
    report = {"require_screen_off": True} if args.require_screen_off else {}
    try:
        if args.service_reboot:
            owner(adb, token, "create")
        with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8",
                              start_new_session=os.name != "nt",
                              creationflags=subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0) as process:
            try:
                lan_ok = not peer or exchange(adb, peer, token, process, args.service_reboot)
                output = wait_for_result(process, adb, token, seconds, args.service_reboot,
                                         wake_instance=args.instance_id if args.wake_for_reboot else None,
                                         require_screen_off=args.require_screen_off)
            except BaseException:
                # Give the device a chance to remove only this run's resources.
                # Killing the adb client alone does not cancel instrumentation.
                try:
                    if args.service_reboot:
                        owner(adb, token, "cancel")
                    process.communicate(timeout=180 if args.service_reboot else 45)
                except (OSError, subprocess.SubprocessError, KeyboardInterrupt):
                    process.kill()
                raise
        report["adb_exit_code"] = process.returncode
        result, code = instrumentation_result(output)
        report["instrumentation_code"] = code
        if (not isinstance(result, dict) or result.get("run_token") != token or result.get("phase") != "server"
                or result.get("instance_id") != str(args.instance_id)):
            raise RuntimeError("Missing or stale W04 receipt")
    except (KeyboardInterrupt, OSError, subprocess.SubprocessError, RuntimeError, ValueError) as failure:
        report.update(passed=False, error=type(failure).__name__, last=checkpoint(adb, args.instance_id, token))
        print(json.dumps(report, ensure_ascii=True))
        return 130 if isinstance(failure, KeyboardInterrupt) else 1
    finally:
        if args.service_reboot:
            try:
                owner(adb, token, "cancel")
            except (OSError, subprocess.SubprocessError):
                pass  # The on-device lease expires independently of the USB client.
    phases = result.get("phases", {})
    valid = (process.returncode == 0 and code == -1 and result.get("status") == "ok" and lan_ok
             and valid_receipt(phases, args.service_reboot, args.verify_lan, args.forward_only, seconds, args.check_ssh,
                               require_screen_off=args.require_screen_off))
    report.update(passed=valid, phases=phases, stage=result.get("failed_stage"), error=result.get("error"))
    if not valid and not report["error"]:
        if process.returncode != 0:
            report["error"] = "adb_failed"
        elif code != -1:
            report["error"] = "instrumentation_cancelled"
        else:
            report["error"] = "strict_service_receipt_rejected" if args.require_screen_off else "receipt_rejected"
    print(json.dumps(report, ensure_ascii=True))
    return 0 if valid else 1


if __name__ == "__main__":
    raise SystemExit(main())
