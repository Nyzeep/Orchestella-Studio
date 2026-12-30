#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Reproduce the isolated Void QA agent and keep the relocatable object.

Run on Ubuntu 24.04 with the pinned cross packages below. Pass a *new*
directory outside the source checkout. Only the executable goes to the QA
picker. This does not update a bundled payload, release lock or shared cache.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess as sp
import tempfile

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "guest-assets/agent/guest-agent.c"
CURRENT_SOURCE_SHA256 = "e8c9e657e6e621e4b8a5d5a15502b3959c25aafd589a8a3be3fdf1afb9728d3d"
SOURCE_SHA256 = "acb5c44b68b73663d69f418d48f5f0b3413b381f6702f26b4b06fd35785d79f2"
OBJECT_SHA256 = "46be76cfbca0d733d76d7df22a96e641ce15fb6e50bba3ae6fbf409a709c0406"
AGENT_SHA256 = "35d6643224662495d60ed3ac6dd59a32b2e0455c86445869bd9d6b1d6c312893"
PACKAGES = {
    "binutils-aarch64-linux-gnu": "2.42-4ubuntu2.12",
    "gcc-13-aarch64-linux-gnu": "13.3.0-6ubuntu2~24.04.2cross1",
    "libc6-dev-arm64-cross": "2.39-0ubuntu8cross1",
    "libgcc-13-dev-arm64-cross": "13.3.0-6ubuntu2~24.04.2cross1",
}
CC = "aarch64-linux-gnu-gcc"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def pinned_source(path=SOURCE):
    """Recover only the isolated runit fixture at 1d8a4e22, also in shallow source archives."""
    if path.is_symlink() or not path.is_file():
        raise ValueError("Expected regular guest-agent source")
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != CURRENT_SOURCE_SHA256:
        raise ValueError("Guest agent source differs from the audited Void delta input")
    # Reverse the timing change on this exact snapshot, in memory. Keep the original
    # picker, object and executable pins until the Void fixture is separately qualified.
    check = (b"        if (clock_gettime(CLOCK_MONOTONIC, &now) != 0\n"
             b"            || now.tv_sec - started.tv_sec >= 3) { valid = 0; break; }\n")
    original = data
    for start, end, replacement in (
        (b"#if !defined(_WIN32)\n/* Keep a single monotonic budget", b"/* The helper only dispatches", b""),
        (b"    struct timespec started;", b"    if (!feature_action_allowed(action)",
         b"    struct timespec started, now;\n"),
        (b"        int wait_ms = feature_wait_ms(started, 100);", b"        if (polled < 0",
         check + b"        int polled = poll(&pending, 1, 100);\n"),
        (b"        int wait_ms = feature_wait_ms(started, 10);", b"    }\n    if (!valid)",
         b"        pid_t completed = waitpid(child, &child_status, WNOHANG);\n"
         b"        if (completed == child) break;\n"
         b"        if (completed < 0 && errno != EINTR) { valid = 0; break; }\n"
         + check + b"        poll(NULL, 0, 10);\n"),
    ):
        begin = original.index(start)
        original = original[:begin] + replacement + original[original.index(end, begin):]
    if hashlib.sha256(original).hexdigest() != SOURCE_SHA256:
        raise ValueError("Reconstructed Void QA agent source differs")
    return original


def build(dest):
    if dest.exists() or dest.is_symlink():
        raise FileExistsError(dest)
    original = pinned_source()
    for package, expected in PACKAGES.items():
        actual = sp.check_output(["dpkg-query", "-W", "-f=${Version}", package], text=True)
        if actual != expected:
            raise ValueError(f"{package}: expected {expected}, found {actual}")
    with tempfile.TemporaryDirectory() as work:
        tmp = Path(work)
        obj, agent = tmp / "guest-agent.o", tmp / "void-runit-agent"
        source = tmp / SOURCE.name
        source.write_bytes(original)
        sp.run([CC, "-Os", "-c", source, "-o", obj], check=True)
        if digest(obj) != OBJECT_SHA256:
            raise ValueError("Void QA relocatable object differs")
        sp.run([CC, "-static", "-s", "-Os", obj, "-o", agent], check=True)
        if agent.stat().st_size != 663560 or digest(agent) != AGENT_SHA256:
            raise ValueError("Rebuilt agent differs from the isolated QA pin")
        proof = dict(source=SOURCE.relative_to(ROOT).as_posix(), source_sha256=SOURCE_SHA256,
                     delta_input_sha256=CURRENT_SOURCE_SHA256,
                     packages=PACKAGES, object_sha256=digest(obj), agent_sha256=AGENT_SHA256,
                     size=agent.stat().st_size, scope="void-musl-qa-only")
        dest.mkdir(parents=True)
        for artifact in (obj, agent):
            with (dest / artifact.name).open("xb") as f:
                f.write(artifact.read_bytes())
        (dest / "build.json").write_text(json.dumps(proof, indent=2) + "\n")
        print(json.dumps(proof))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dest", type=Path)
    build(parser.parse_args().dest)
