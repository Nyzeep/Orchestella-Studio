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
import sys
import tarfile
import zipfile

HERE = Path(__file__).resolve().parent
LOCK = HERE.parent / "tools.lock.json"
PROOT = "05e07c2dca260a720b3c191bb1c85c80126bb28991ba9060115bf19c8ba0a9a0"
LOADER = "2ce2923d28939c1166e6e7b0676a4fcc3eb741d6fe1feb3e3dcd15819d58eef8"
SAMPLE = "b1b20c96da331fbdc236b3759eda4eb1066717aee400688cb700a94032ed399f"
ROOTS = "5a52532500389cfa5ddd666754d23a99e108b3c6b64946438bc7cc482e192497"
ALPINE = "dc1a6391fb5daa50bfa936e8a1ffb55240bd69a5134f1e1fd5e47c25d56b3d30"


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


def build(archive, output, roots=None, alpine=None, archive_dir=None):
    if roots and alpine:
        raise ValueError("choose exactly one fixture")
    if alpine:
        from pack_roots import alpine_fixture
        fixture = checked(alpine_fixture(alpine), ALPINE)
        if not archive_dir:
            raise ValueError("missing offline source archive")
        sys.path.insert(0, str(HERE.parent))
        import proot_compliance as compliance
        manifest = compliance.load_manifest()
        proof = compliance.verify_archive(archive, archive_dir, manifest)
        if not proof["ok"] or not proof["signature_verified"]:
            raise ValueError("unverified QA materials")
        notice = compliance.qa_notice(archive_dir, manifest)
        sbom = json.dumps(compliance.emit_sbom(manifest), ensure_ascii=False, indent=2).encode() + b"\n"
    proot, loader = images(archive)
    if roots:
        with roots.open("rb") as src:
            if hashlib.file_digest(src, "sha256").hexdigest() != ROOTS:
                raise ValueError("wrong signed root fixture")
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
    programs = {"libalpinepty.so": "alpine_pty.c"} if alpine else {"libsession.so": "session.c"}
    if roots or alpine:
        programs["libroots.so"] = "root_probe.c"
    for target, source in programs.items():
        run(*cc, "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2", "-pie", HERE / source, "-o", target)
    if not alpine:
        run(*cc, "-nostdlib", "-static-pie", HERE / "sample.S", "-o", "libsample.so")
        checked((output / "libsample.so").read_bytes(), SAMPLE)
    activity = ["AlpineActivity.java", "AlpineTerminal.java"] if alpine else ["SessionActivity.java"]
    run("javac", "--release", "11", "-encoding", "UTF-8", "-classpath", android, "-d", "classes",
        *(HERE / name for name in activity), HERE / "RootSession.java")
    run(tools / ("d8.bat" if windows else "d8"), "--min-api", "30", "--lib", android,
        "--output", "dex", *sorted(p.relative_to(output) for p in (output / "classes").rglob("*.class")))
    rename = ["--rename-manifest-package", "io.github.nyzeep.orchestella.qa.litepair"] if roots else []
    manifest = HERE / ("AlpineManifest.xml" if alpine else "AndroidManifest.xml")
    run(tools / ("aapt2" + exe), "link", "--manifest", manifest,
        "-I", android, "-o", "manifest.apk", *rename)
    shutil.copyfile(output / "manifest.apk", output / "unaligned.apk")
    with zipfile.ZipFile(output / "unaligned.apk", "a", compression=zipfile.ZIP_DEFLATED) as apk:
        apk.write(output / "dex/classes.dex", "classes.dex")
        for name in (*programs, *([] if alpine else ["libsample.so"])):
            apk.write(output / name, "lib/arm64-v8a/" + name)
        apk.writestr("lib/arm64-v8a/libproot.so", proot)
        apk.writestr("lib/arm64-v8a/libloader.so", loader)
        if roots:
            apk.write(roots, "assets/pair.bin", compresslevel=1)
        if alpine:
            apk.writestr("assets/alpine.bin", fixture)
            apk.writestr("assets/NOTICE.txt", notice)
            apk.writestr("assets/proot.spdx.json", sbom)
    align = tools / ("zipalign" + exe)
    run(align, "-P", "16", "4", "unaligned.apk", "session-unsigned.apk")
    run(align, "-c", "-P", "16", "4", "session-unsigned.apk")
    if roots:
        with zipfile.ZipFile(output / "session-unsigned.apk") as apk, apk.open("assets/pair.bin") as src:
            if hashlib.file_digest(src, "sha256").hexdigest() != ROOTS:
                raise ValueError("root fixture changed during packaging")
    print("QA_UNSIGNED_SHA256", hashlib.sha256((output / "session-unsigned.apk").read_bytes()).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--proot-apk", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True, help="a new local build directory")
    parser.add_argument("--roots", type=Path, help="opt in to a separate package with the pinned fixture")
    parser.add_argument("--alpine", type=Path, help="pinned Alpine inputs for the isolated interactive companion")
    parser.add_argument("--archive-dir", type=Path, help="verified source materials required with --alpine")
    args = parser.parse_args()
    build(args.proot_apk, args.out.resolve(), args.roots, args.alpine, args.archive_dir)
