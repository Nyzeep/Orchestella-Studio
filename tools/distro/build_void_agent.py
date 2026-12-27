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
SOURCE_SHA256 = "acb5c44b68b73663d69f418d48f5f0b3413b381f6702f26b4b06fd35785d79f2"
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


def build(dest):
    if dest.exists() or dest.is_symlink():
        raise FileExistsError(dest)
    if SOURCE.is_symlink() or digest(SOURCE) != SOURCE_SHA256:
        raise ValueError("Void QA agent source differs")
    for package, expected in PACKAGES.items():
        actual = sp.check_output(["dpkg-query", "-W", "-f=${Version}", package], text=True)
        if actual != expected:
            raise ValueError(f"{package}: expected {expected}, found {actual}")
    with tempfile.TemporaryDirectory() as work:
        tmp = Path(work)
        obj, agent = tmp / "guest-agent.o", tmp / "void-runit-agent"
        sp.run([CC, "-Os", "-c", SOURCE, "-o", obj], check=True)
        sp.run([CC, "-static", "-s", "-Os", obj, "-o", agent], check=True)
        if agent.stat().st_size != 663560 or digest(agent) != AGENT_SHA256:
            raise ValueError("Rebuilt agent differs from the isolated QA pin")
        proof = dict(source=SOURCE.relative_to(ROOT).as_posix(), source_sha256=SOURCE_SHA256,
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
