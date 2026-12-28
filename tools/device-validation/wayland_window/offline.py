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
TEST = "io.github.nyzeep.orchestella.qa.s2r03window.WindowLinkTest"


def run(out):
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
        with (out / "compositor.log").open("xb") as log:
            comp = subprocess.Popen(["sway", "-c", config], cwd=tmp, env=env, stdout=log, stderr=log)
            host = None
            try:
                for _ in range(80):
                    if (home / "wayland-1").is_socket():
                        break
                    if comp.poll() is not None:
                        raise RuntimeError("no compositor")
                    time.sleep(.05)
                host = subprocess.Popen(["java", "-Xmx96m", "-cp", tmp, TEST, "live"],
                                        cwd=tmp, env=env, stdout=subprocess.PIPE)
                if host.stdout.readline().strip() != b"ready":
                    raise RuntimeError("no decoder")
                with (out / "guest.jsonl").open("xb") as trace:
                    subprocess.run(["python3", "-B", SOURCE / "editor.py", "local"], cwd=tmp, env=env,
                                   stdout=trace, check=True, timeout=60)
                if host.wait(timeout=5) or host.stdout.read().strip() != b"exit_ack":
                    raise RuntimeError("no exit acknowledgement")
                if (home / "oe-qa-notes.txt").read_bytes() != b"Linux notes":
                    raise RuntimeError("different note after reopen")
            finally:
                for child in (host, comp):
                    if child and child.poll() is None:
                        child.terminate()
                        child.wait(timeout=5)
                for name in ("frame-*.z", "received.txt", "oe-qa-notes.txt"):
                    for file in home.glob(name):
                        shutil.copyfile(file, out / file.name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    run(parser.parse_args().output.resolve())
