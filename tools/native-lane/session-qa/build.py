#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Build a standalone, unsigned ARM64 QA APK. No device, network or signing operations."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import zipfile

HERE = Path(__file__).resolve().parent
LOCK = HERE.parent / "tools.lock.json"
PROOT = "05e07c2dca260a720b3c191bb1c85c80126bb28991ba9060115bf19c8ba0a9a0"
LOADER = "2ce2923d28939c1166e6e7b0676a4fcc3eb741d6fe1feb3e3dcd15819d58eef8"
SAMPLE = "b1b20c96da331fbdc236b3759eda4eb1066717aee400688cb700a94032ed399f"


def checked(data, expected):
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError("QA input digest mismatch")
    return data


def images(archive):
    pin = json.loads(LOCK.read_text(encoding="utf-8"))["artifacts"]["proot-static"]
    if archive.stat().st_size != pin["bytes"]:
        raise ValueError("QA input length mismatch")
    checked(archive.read_bytes(), pin["sha256"])
    with tarfile.open(archive, "r:gz", ignore_zeros=True) as package:
        entry = package.getmember(pin["member"])
        if not entry.isfile() or entry.size != 402600:
            raise ValueError("unexpected PRoot member")
        proot = checked(package.extractfile(entry).read(), PROOT)
    # Embedded AArch64 loader in Alpine proot-static 5.4.0-r2, packaged unchanged.
    # Do not let the tracer create an executable under writable application data.
    return proot, checked(proot[0x41960:0x41960 + 131896], LOADER)


def build(archive, output):
    proot, loader = images(archive)
    sdk = Path(os.environ["ANDROID_HOME"])
    windows = os.name == "nt"
    exe = ".exe" if windows else ""
    host = "windows-x86_64" if windows else "linux-x86_64"
    clang = sdk / "ndk/27.0.12077973/toolchains/llvm/prebuilt" / host / "bin" / ("clang" + exe)
    tools = sdk / "build-tools/36.1.0"
    android = sdk / "platforms/android-36/android.jar"
    output.mkdir(parents=True, exist_ok=False)
    (output / "classes").mkdir()
    (output / "dex").mkdir()

    def run(*cmd):
        subprocess.run(cmd, cwd=output, check=True)

    cc = (clang, "--target=aarch64-linux-android30", "-fPIE", "-Wl,-z,max-page-size=16384")
    run(*cc, "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2", "-pie", HERE / "session.c", "-o", "libsession.so")
    run(*cc, "-nostdlib", "-static-pie", HERE / "sample.S", "-o", "libsample.so")
    checked((output / "libsample.so").read_bytes(), SAMPLE)
    run("javac", "--release", "11", "-encoding", "UTF-8", "-classpath", android, "-d", "classes",
        HERE / "SessionActivity.java")
    run(tools / ("d8.bat" if windows else "d8"), "--min-api", "30", "--lib", android,
        "--output", "dex", *sorted(p.relative_to(output) for p in (output / "classes").rglob("*.class")))
    run(tools / ("aapt2" + exe), "link", "--manifest", HERE / "AndroidManifest.xml",
        "-I", android, "-o", "manifest.apk")
    shutil.copyfile(output / "manifest.apk", output / "unaligned.apk")
    with zipfile.ZipFile(output / "unaligned.apk", "a", compression=zipfile.ZIP_DEFLATED) as apk:
        apk.write(output / "dex/classes.dex", "classes.dex")
        for name in ("libsession.so", "libsample.so"):
            apk.write(output / name, "lib/arm64-v8a/" + name)
        apk.writestr("lib/arm64-v8a/libproot.so", proot)
        apk.writestr("lib/arm64-v8a/libloader.so", loader)
    align = tools / ("zipalign" + exe)
    run(align, "-P", "16", "4", "unaligned.apk", "session-unsigned.apk")
    run(align, "-c", "-P", "16", "4", "session-unsigned.apk")
    print("QA_UNSIGNED_SHA256", hashlib.sha256((output / "session-unsigned.apk").read_bytes()).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--proot-apk", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True, help="a new local build directory")
    args = parser.parse_args()
    build(args.proot_apk, args.out.resolve())
