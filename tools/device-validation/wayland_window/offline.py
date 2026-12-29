#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run the Linux client and the APK decoder together without any Android device."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

SOURCE = Path(__file__).resolve().parent
TEST = "io.github.nyzeep.orchestella.qa.s2r04window.WindowLinkTest"


def status(path):
    # Read only regular-file snapshots. A missing newline on a pipe can block
    # even after select() or a process-status check said that data was ready.
    with path.open("rb") as f:
        return f.read(64)


def wait_ready(host, path, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        data = status(path)
        if host.poll() is not None or not b"ready\n".startswith(data):
            raise RuntimeError("no decoder")
        if data == b"ready\n":
            return
        time.sleep(.05)
    raise TimeoutError("decoder readiness")


def reap(*children, timeout=3):
    failures = []
    for child in children:
        if child is None:
            continue
        try:
            if child.poll() is None:
                try:
                    child.terminate()
                    child.wait(timeout=timeout)
                except (OSError, subprocess.TimeoutExpired):
                    if child.poll() is None:
                        child.kill()
                    child.wait(timeout=timeout)
        except Exception as error:
            # Delay even unexpected cleanup failures until every owner has
            # been attempted, then propagate a failure to the test runner.
            failures.append(error)
    if failures:
        raise RuntimeError(f"cleanup incomplete for {len(failures)} process(es)") from failures[0]


def run(out, mode="live"):
    if os.getuid() == 0:
        raise ValueError("run as an unprivileged user")
    out.mkdir(mode=0o700)
    with tempfile.TemporaryDirectory(prefix="notes-") as tmp:
        home = Path(tmp)
        env = dict(PATH=os.environ["PATH"], HOME=tmp, XDG_RUNTIME_DIR=tmp, XDG_CACHE_HOME=tmp,
                   LANG="C.UTF-8", XDG_SESSION_TYPE="wayland", WAYLAND_DISPLAY="wayland-1",
                   WLR_BACKENDS="headless", WLR_RENDERER="pixman", WLR_HEADLESS_OUTPUTS="1")
        config = home / "config"
        config.write_text("xwayland disable\noutput * mode 1280x720\n")
        subprocess.run(["javac", "--release", "8", "-d", tmp, SOURCE / "WindowLink.java",
                        SOURCE / "WindowLinkTest.java"], cwd=tmp, env=env, check=True, timeout=25)
        decoder = out / "decoder.log"
        with (out / "compositor.log").open("xb") as log, decoder.open("xb") as receipt:
            comp = subprocess.Popen(["sway", "-c", config], cwd=tmp, env=env, stdout=log, stderr=log)
            host = None
            try:
                for _ in range(80):
                    if (home / "wayland-1").is_socket():
                        break
                    if comp.poll() is not None:
                        raise RuntimeError("no compositor")
                    time.sleep(.05)
                else:
                    raise TimeoutError("compositor readiness")
                host = subprocess.Popen(["java", "-Xmx96m", "-cp", tmp, TEST, mode],
                                        cwd=tmp, env=env, stdout=receipt)
                wait_ready(host, decoder)
                with (out / "guest.jsonl").open("xb") as trace:
                    subprocess.run(["python3", "-B", SOURCE / "editor.py", "local"], cwd=tmp, env=env,
                                   stdout=trace, check=True, timeout=60)
                if host.wait(timeout=5) or status(decoder) != b"ready\nexit_ack\n":
                    raise RuntimeError("no exit acknowledgement")
                if (home / "oe-qa-notes.txt").read_bytes() != b"Linux notes":
                    raise RuntimeError("different note after reopen")
            finally:
                try:
                    reap(host, comp)
                finally:
                    for name in ("frame-*.z", "received.txt", "timings.txt", "oe-qa-notes.txt"):
                        for file in home.glob(name):
                            shutil.copyfile(file, out / file.name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--mode", choices=("live", "direct", "check"), default="live")
    args = parser.parse_args()
    run(args.output.resolve(), args.mode)
