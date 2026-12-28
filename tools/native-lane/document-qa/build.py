#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Assemble two unsigned QA packages using already compiled Debug export bytecode."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import zipfile

HERE = Path(__file__).resolve().parent
PKG = Path("io/github/nyzeep/orchestella")
SDK = Path(os.environ["ANDROID_HOME"])
TOOLS = SDK / "build-tools/36.1.0"
ANDROID = SDK / "platforms/android-36/android.jar"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def build(out, classes, stdlib, r8):
    out.mkdir(parents=True, exist_ok=False)
    shared = classes / PKG
    compat = shared / "compat"
    bytecode = sorted(compat.glob("CompatExport*.class")) + [
        compat / "FileStep.class", compat / "FileStep$Message.class",
        *(shared / ("PhoneDocuments$" + name + ".class") for name in ("AccessDenied", "Incomplete", "Document", "Occupied")),
    ]
    if not (compat / "CompatExport.class").is_file() or not (compat / "CompatExport$Companion.class").is_file():
        raise ValueError("missing Debug export bytecode")
    if not stdlib.name.startswith("kotlin-stdlib-"):
        raise ValueError("Kotlin stdlib required")
    proof = {p.name: digest(p) for p in [*bytecode, stdlib, *HERE.glob("*.java"), *HERE.glob("*.xml")]}
    if digest(r8) != "1b6a1ae2e088c7821256c71e1e5df7b0d0b1e4ed397bede779bfe116754895ac":
        raise ValueError("expected Google Maven com.android.tools:r8:9.6.3")
    proof["r8-9.6.3.jar"] = digest(r8)
    for app in ("Provider", "Client"):
        directory = out / app
        directory.mkdir()
        (directory / "classes").mkdir()
        (directory / "dex").mkdir()

        def run(*cmd):
            subprocess.run(cmd, cwd=directory, check=True)

        def tool(name):
            return TOOLS / (name + (".exe" if os.name == "nt" else ""))

        client = app == "Client"
        sources = ["Check.java"] if client else ["Store.java", "Issue.java", "Ready.java"]
        run("javac", "-J-Xmx128m", "--release", "11", "-encoding", "UTF-8", "-proc:none",
            "-cp", os.pathsep.join(map(str, (ANDROID, classes, stdlib))), "-d", "classes",
            *(HERE / s for s in sources))
        with zipfile.ZipFile(directory / "inputs.jar", "x") as jar:
            for file in sorted((directory / "classes").rglob("*.class")):
                jar.write(file, file.relative_to(directory / "classes").as_posix())
            if client:
                for file in bytecode:
                    jar.write(file, file.relative_to(classes).as_posix())
        run("java", "-Xmx384m", "-cp", r8, "com.android.tools.r8.D8",
            "--thread-count", "1", "--min-api", "30", "--lib", ANDROID,
            "--output", "dex", "inputs.jar", *([stdlib] if client else []))
        run(tool("aapt2"), "link", "-I", ANDROID, "--manifest", HERE / (app + ".xml"),
            "--version-code", "1", "--version-name", "0.0.1-qa.stream" + app.lower(), "-o", "manifest.apk")
        shutil.copyfile(directory / "manifest.apk", directory / "unaligned.apk")
        with zipfile.ZipFile(directory / "unaligned.apk", "a", compression=zipfile.ZIP_DEFLATED) as apk:
            apk.write(directory / "dex/classes.dex", "classes.dex")
        apk = out / (app + "-unsigned.apk")
        run(tool("zipalign"), "-P", "16", "4", "unaligned.apk", apk)
        run(tool("zipalign"), "-c", "-P", "16", "4", apk)
        proof[apk.name] = digest(apk)
    print(json.dumps(proof, indent=2, sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--classes", type=Path, required=True)
    parser.add_argument("--stdlib", type=Path, required=True)
    parser.add_argument("--r8", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    build(args.out.resolve(), args.classes.resolve(), args.stdlib.resolve(), args.r8.resolve())
