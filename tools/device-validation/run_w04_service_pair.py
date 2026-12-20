"""Run *inside* a disposable Debian 13 guest after the managed Docker check.

Copy this file and server-compose.yaml together. As an authorized Docker
administrator in the native terminal run python3 run_w04_service_pair.py --hold.
No ADB, package install, registry pull, LAN listener, or daemon start. Compose
v2 is preferred. --engine-only exercises the bridge without the plugin.

While held, open Services on the same workstation instance, inspect both
containers, stop the backend, then start it. Return here and press Enter.
The printed port belongs to guest loopback. For a separate phone-side check
use an explicit loopback TCP rule and remove it afterwards. Never give a
remote SSH account Docker access to run this probe.
"""

import argparse
from contextlib import ExitStack
import hashlib
import http.client
import os
from pathlib import Path
import re
import socket
import subprocess
import time
import uuid


# Keep these in sync with guest-assets/features/inputs.json and W04ServiceContinuity.
OCI = "docker.io/library/alpine@sha256:24bb3511a0db7b5114a4aee033c65a8a4148f39b7b80a398e548546db967a36f"
SHA = "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489"
SIZE = 3981043
ARCHIVE = Path("/var/cache/orchestella/features") / f"alpine-{SHA}.tar.gz"
COMPOSE = Path(__file__).resolve().with_name("server-compose.yaml")
ENV = {"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C", "HOME": "/nonexistent"}


def require(condition, stage):
    if not condition:
        raise RuntimeError(stage)


def docker(*args, data=None, env=None, optional=False):
    command = ["/usr/bin/docker", "--host", "unix:///run/docker.sock", *args]
    try:
        result = subprocess.run(command, env=env or ENV, input=data, capture_output=True, timeout=90)
    except (OSError, subprocess.TimeoutExpired):
        raise RuntimeError(f"Docker unavailable or timed out during {args[0]}") from None
    if result.returncode:
        if optional:
            return None
        raise RuntimeError(f"Docker failed during {args[0]}")
    return result.stdout.decode("ascii").strip()


def offline_image(project, cleanup):
    if docker("image", "inspect", "--format", "{{.Os}}/{{.Architecture}}", OCI, optional=True) == "linux/arm64":
        return OCI
    try:
        with os.fdopen(os.open(ARCHIVE, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as source:
            data = source.read(SIZE + 1)
    except OSError:
        raise RuntimeError("Run the managed Docker check first to cache Alpine") from None
    require(len(data) == SIZE and hashlib.sha256(data).hexdigest() == SHA, "Invalid cached Alpine rootfs")
    tag = f"{project}:probe"
    image = docker("image", "import", "--platform=linux/arm64", f"--message={project}", "-", tag, data=data)
    require(re.fullmatch("sha256:[a-f0-9]{64}", image), "Invalid imported image receipt")
    cleanup.callback(docker, "image", "rm", tag)
    return tag


def healthy(port, proof, *, expect_down=False):
    deadline = time.monotonic() + 20
    while True:
        client = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        try:
            client.request("GET", "/")
            response = client.getresponse()
            require(not expect_down, "Frontend responded without backend")
            require(response.status == 200 and response.read(33) == proof.encode("ascii"), "HTTP proof mismatch")
            return
        except (OSError, http.client.HTTPException):
            if expect_down:
                return
            require(time.monotonic() < deadline, "No valid response through frontend and backend")
            time.sleep(0.5)
        finally:
            client.close()


def deploy(project, image, port, proof, compose, cleanup):
    if compose:
        env = dict(ENV, OE_TEST_IMAGE=image, OE_TEST_PORT=str(port), OE_TEST_PROOF=proof)
        common = ("compose", "--env-file", "/dev/null", "-f", str(COMPOSE), "-p", project)
        cleanup.callback(docker, *common, "down", "--timeout", "5", env=env)
        docker(*common, "up", "--pull", "never", "-d", env=env)
        return [docker(*common, "ps", "-q", service, env=env) for service in ("backend", "frontend")]

    # Managed Docker need not include Compose. Use the same DNS alias, fixed
    # programs and security settings. Never silently retry a failed Compose up.
    network = docker("network", "create", "--driver", "bridge", project)
    require(re.fullmatch("[a-f0-9]{64}", network), "Invalid network receipt")
    cleanup.callback(docker, "network", "rm", network)
    common = ("run", "-d", "--pull=never", "--network", project, "--user=65534:65534", "--read-only",
              "--label=io.orchestella.service=true", "--restart=unless-stopped", "--cap-drop=ALL",
              "--security-opt=no-new-privileges", "--memory=64m", "--pids-limit=32", "--entrypoint=/bin/sh")
    handlers = [
        ("backend", ["--network-alias=backend", "-e", f"PROOF={proof}"],
         'while IFS= read -r line; do [ "${#line}" -gt 1 ] || break; done; '
         'printf "HTTP/1.0 200 OK\\r\\nContent-Length: 32\\r\\n\\r\\n%s" "$PROOF"'),
        ("frontend", ["-p", f"127.0.0.1:{port}:8080"], "exec nc -w 4 backend 8080"),
    ]
    ids = []
    for service, options, handler in handlers:
        name = f"{project}-{service}"
        # A failed run can leave a created container. Clean only our random name.
        cleanup.callback(remove_container, name, project)
        ids.append(docker(*common, "--name", name, "--label", f"orchestella.qa={project}", *options,
                          image, "-ec", f"exec nc -ll -p 8080 -e /bin/busybox sh -ec '{handler}'"))
    return ids


def remove_container(name, project):
    match = docker("container", "ls", "-aq", "--no-trunc", "--filter", f"name=^/{name}$",
                   "--filter", f"label=orchestella.qa={project}")
    if match:
        require(re.fullmatch("[a-f0-9]{64}", match), "Unexpected cleanup target")
        docker("container", "rm", "-f", match)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--engine-only", action="store_true")
    parser.add_argument("--hold", action="store_true")
    args = parser.parse_args()
    pid = Path("/run/docker.pid").read_text().strip()
    require(pid.isdecimal() and Path(f"/proc/{pid}/comm").read_text().strip() == "dockerd",
            "Start the managed Docker engine first")
    project = "oe-pair-" + uuid.uuid4().hex[:12]
    proof = uuid.uuid4().hex
    compose = not args.engine_only and docker("compose", "version", "--short", optional=True) is not None
    with socket.socket() as local:
        local.bind(("127.0.0.1", 0))
        port = local.getsockname()[1]
    with ExitStack() as cleanup:
        image = offline_image(project, cleanup)
        print(f"mode={'compose' if compose else 'engine'} project={project} guest_loopback_port={port}", flush=True)
        backend, frontend = deploy(project, image, port, proof, compose, cleanup)
        require(backend != frontend and all(re.fullmatch("[a-f0-9]{64}", i) for i in (backend, frontend)),
                "Expected two distinct container IDs")
        healthy(port, proof)
        docker("container", "stop", "-t", "10", backend)
        require(docker("container", "inspect", "--format", "{{.State.Status}}", frontend) == "running",
                "Frontend did not survive backend stop")
        healthy(port, proof, expect_down=True)
        docker("container", "start", backend)
        healthy(port, proof)
        print("Backend failure and recovery verified through guest loopback and service DNS.", flush=True)
        if args.hold:
            input("Use the workstation to stop and start the backend. Press Enter to recheck and clean up. ")
            healthy(port, proof)
    print("Test pair cleaned up.")


if __name__ == "__main__":
    main()
