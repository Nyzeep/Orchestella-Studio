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
For a longer local run add --background-seconds 600. During the background
phase you may turn off the screen or change the default network manually.
The receipt counts observations only. No network addresses or handles are saved.
"""
import argparse
import http.client
import ipaddress
import json
import os
import re
import socket
import subprocess
import time
import uuid


PACKAGE = "io.github.nyzeep.orchestella.qa.w04"
RUNNER = PACKAGE + ".test/io.github.nyzeep.orchestella.W04DesktopAcceptanceProbe"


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


def background_ok(service, seconds):
    # Match the on-device sample schedule. A frozen process must not catch up
    # with a burst of successful checks at the end of the requested duration.
    if not 15 <= seconds <= 3600:
        return False
    count = max(6, (seconds + 29) // 30)
    interval_ms = (seconds * 1000 + count - 1) // count
    keys = ("background_target_s", "background_checks", "background_ms", "max_gap_ms",
            "noninteractive_checks", "network_changes")
    return (all(type(service.get(k)) is int for k in keys)
            and service["background_target_s"] == seconds and service["background_checks"] == count
            and seconds * 1000 <= service["background_ms"] <= count * service["max_gap_ms"]
            and 0 < service["max_gap_ms"] <= interval_ms + 10000
            and 0 <= service["noninteractive_checks"] <= count and 0 <= service["network_changes"] <= count)


def valid_receipt(phases, service_reboot, verify_lan, forward_only, background_seconds=15):
    def stopped(name):
        receipt = phases.get(name, {})
        return receipt.get("stopped") is True and receipt.get("forced") is False

    if not stopped("stop"):
        return False
    if service_reboot:
        service = phases.get("service", {})
        return (stopped("first_stop")
                and service.get("cleanup_pending") is False
                and all(service.get(k) is True for k in ("guest_http", "initial_http", "new_kernel", "same_container",
                                                         "same_backend", "same_volume", "recovered_http", "cleaned",
                                                         "container_listed", "container_stopped", "container_started"))
                and service.get("first_listener_closed") is True
                and background_ok(service, background_seconds)
                and (not verify_lan or (service.get("lan_http") is True and service.get("lan_stayed_closed") is True)))
    forwarding = phases.get("forwarding", {})
    return (all(forwarding.get(k) is True for k in ("tcp_round_trip", "udp_round_trip",
                                                    "same_host_port", "listeners_revoked"))
            and (not verify_lan or forwarding.get("lan_tcp_udp") is True)
            and (forward_only or phases.get("docker", {}).get("container_port") is True))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default=os.environ.get("ADB", "adb"))
    parser.add_argument("--instance-id", type=uuid.UUID, required=True)
    parser.add_argument("--verify-lan", action="store_true")
    scope = parser.add_mutually_exclusive_group()
    scope.add_argument("--forward-only", action="store_true")
    scope.add_argument("--service-reboot", action="store_true")
    parser.add_argument("--background-seconds", type=int, help="15-3600 seconds, with --service-reboot only")
    args = parser.parse_args()
    if args.background_seconds is not None and (not args.service_reboot or not 15 <= args.background_seconds <= 3600):
        parser.error("--background-seconds requires --service-reboot and a value from 15 to 3600")
    seconds = args.background_seconds or 15
    adb = [args.adb, "-d"]
    peer = verified_peer(adb) if args.verify_lan else None
    token = uuid.uuid4().hex
    command = [*adb, "shell", "am", "instrument", "-w", "-r", "-e", "phase", "server",
               "-e", "run_token", token, "-e", "instance_id", str(args.instance_id),
               "-e", "verify_lan", str(args.verify_lan).lower(),
               "-e", "forward_only", str(args.forward_only).lower(),
               "-e", "background_seconds", str(seconds),
               "-e", "service_reboot", str(args.service_reboot).lower(), RUNNER]
    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True, encoding="utf-8") as process:
        try:
            lan_ok = not peer or exchange(adb, peer, token, process, args.service_reboot)
            output, _ = process.communicate(timeout=2400 + seconds)
        except BaseException:
            process.kill()
            raise
    prefix = "INSTRUMENTATION_RESULT: w04_desktop_result="
    result = next((json.loads(line[len(prefix):]) for line in output.splitlines() if line.startswith(prefix)), {})
    if result.get("run_token") != token or result.get("phase") != "server":
        raise RuntimeError("Missing or stale W04 receipt")
    phases = result.get("phases", {})
    valid = (process.returncode == 0 and result.get("status") == "ok" and lan_ok
             and valid_receipt(phases, args.service_reboot, args.verify_lan, args.forward_only, seconds))
    print(json.dumps({"passed": valid, "phases": phases, "stage": result.get("failed_stage"),
                      "error": result.get("error")}, ensure_ascii=True))
    return 0 if valid else 1


if __name__ == "__main__":
    raise SystemExit(main())
