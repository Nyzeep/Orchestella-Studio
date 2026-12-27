#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run the independent Java 21 window check in an existing ARM64 Wayland guest."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import platform
import re
import struct
import subprocess
import tempfile
import zipfile


def check_elf(data, page):
    """Check the actual ELF64 little-endian load segments against the running guest."""
    if (len(data) < 64 or data[:6] != b"\x7fELF\x02\x01"
            or struct.unpack_from("<HH", data, 16) != (3, 183)):  # ET_DYN, EM_AARCH64
        raise ValueError("expected AArch64 shared library")
    start, = struct.unpack_from("<Q", data, 32)
    size, count = struct.unpack_from("<HH", data, 54)
    if size != 56 or start < 64 or start + size * count > len(data):
        raise ValueError("ELF program headers")
    alignments = []
    for pos in range(start, start + count * size, size):
        kind, _, offset, address, _, length, memory, align = struct.unpack_from("<II6Q", data, pos)
        if kind == 1:
            if (align < page or align & (align - 1) or (offset - address) % align
                    or length > memory or offset + length > len(data)):
                raise ValueError("incompatible PT_LOAD")
            alignments.append(align)
    if not alignments:
        raise ValueError("missing PT_LOAD")
    return min(alignments)


def renderer(name):
    text = name.lower()
    if any(label in text for label in ("llvmpipe", "lavapipe", "softpipe", "pixman",
                                       "swiftshader", "swrast", "software", "cpu")):
        return "software"
    return "zink" if text.startswith("zink ") else "unknown"


def parse(log):
    fields = {}
    for line in log.splitlines():
        if line.startswith("OE_WINDOW "):
            key, sep, value = line[10:].partition("=")
            if not key or not sep or key in fields:
                raise ValueError("malformed or repeated probe field")
            fields[key] = value
    return fields


def failure(fields, rc, requested, require_input, require_focus_recovery=False):
    if fields.get("stage") != "done":
        return fields.get("stage") or "incomplete"
    if rc != 0:
        return "exit"
    for key, value in dict(java="21", arch="aarch64", lwjgl="3.3.3", platform="wayland",
                           api="opengl", egl="true", mapped="true", cleanup="complete").items():
        if fields.get(key) != value:
            return key
    if renderer(fields.get("renderer", "")) != requested:
        return "renderer"
    version = re.fullmatch(r"(\d+)\.(\d+)", fields.get("version", ""))
    if (not version or tuple(map(int, version.groups())) < (3, 2)
            or fields.get("profile") != "core" or fields.get("strict") != "true"):
        return "core-3.2"
    dimensions = re.fullmatch(r"([1-9]\d{0,4})x([1-9]\d{0,4})", fields.get("framebuffer", ""))
    if not dimensions:
        return "framebuffer"
    if fields.get("verifiedPixels") != str(2 * int(dimensions[1]) * int(dimensions[2])):
        return "pixels"
    if fields.get("firstCorrectFrame") != "0" or fields.get("verifiedFrames") != "2":
        return "frames"
    if (require_input or require_focus_recovery) and fields.get("input") != "complete":
        return "input"
    if require_focus_recovery and (fields.get("focusRecovery") != "complete"
                                   or not re.fullmatch(r"[1-9][0-9]*", fields.get("focusLoss", ""))
                                   or fields.get("focusRegain") != fields["focusLoss"]):
        return "focus-recovery"
    return None


def libraries(directory, page, report):
    paths = []
    for module in ("lwjgl", "lwjgl-glfw", "lwjgl-opengl", "lwjgl-vulkan",
                   "lwjgl-freetype", "lwjgl-jemalloc", "lwjgl-openal", "lwjgl-stb", "lwjgl-tinyfd"):
        suffixes = ("",) if module == "lwjgl-vulkan" else ("", "-natives-linux-arm64")
        for suffix in suffixes:
            jar = directory / f"{module}-3.3.3{suffix}.jar"
            info = report[jar.name] = {}
            raw = jar.read_bytes()
            info["sha256"] = hashlib.sha256(raw).hexdigest()
            if suffix:
                with zipfile.ZipFile(io.BytesIO(raw)) as bundle:
                    so, = [entry for entry in bundle.namelist() if entry.endswith(".so")]
                    data = bundle.read(so)
                info["alignment"] = check_elf(data, page)
                info["machine"] = "AArch64"
                info["nativeSha256"] = hashlib.sha256(data).hexdigest()
            paths.append(str(jar))
    return paths


def guest():
    mem = Path("/proc/meminfo").read_text()
    os_info = platform.freedesktop_os_release()
    ncpus = re.search(r"(?:^|\s)ncpus=(\d+)\b", Path("/proc/cmdline").read_text())
    online = Path("/sys/devices/system/cpu/online").read_text().strip()
    counts = {key: int(n) for key, n in re.findall(r"^(MemTotal|MemAvailable):\s+(\d+) kB", mem, re.M)}
    return dict(distro=os_info["ID"], version=os_info["VERSION_ID"], arch=platform.machine(),
                uid=os.getuid(), euid=os.geteuid(), pid1=Path("/proc/1/comm").read_text().strip(),
                ncpus=int(ncpus[1]) if ncpus else None, online=online,
                sysconfVcpus=os.sysconf("SC_NPROCESSORS_ONLN"), affinity=sorted(os.sched_getaffinity(0)),
                guestPageBytes=os.sysconf("SC_PAGE_SIZE"), memTotalKiB=counts.get("MemTotal"),
                memAvailableKiB=counts.get("MemAvailable"))


def environment(driver):
    env = os.environ.copy()
    for key in ("MESA_GL_VERSION_OVERRIDE", "MESA_GLES_VERSION_OVERRIDE", "MESA_GLSL_VERSION_OVERRIDE",
                "MESA_EXTENSION_OVERRIDE", "MESA_VK_VERSION_OVERRIDE", "JAVA_TOOL_OPTIONS",
                "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "WAYLAND_SOCKET", "DISPLAY",
                "ORCHESTELLA_VK_TOKEN"):
        env.pop(key, None)
    env["XDG_SESSION_TYPE"] = "wayland"
    if driver == "software":
        env.update(GALLIUM_DRIVER="llvmpipe", LIBGL_ALWAYS_SOFTWARE="1")
        for key in ("MESA_LOADER_DRIVER_OVERRIDE", "VK_DRIVER_FILES", "VK_ICD_FILENAMES",
                    "ORCHESTELLA_VK_HOST", "ORCHESTELLA_VK_PORT", "ORCHESTELLA_VK_TOKEN_FILE"):
            env.pop(key, None)
    else:
        # Mesa Zink's choose_pdev accepts either switch as a request for a CPU device.
        env.pop("LIBGL_ALWAYS_SOFTWARE", None)
        env.pop("D3D_ALWAYS_SOFTWARE", None)
        env.update(GALLIUM_DRIVER="zink", MESA_LOADER_DRIVER_OVERRIDE="zink")
    return env


def run(args, report):
    info = report["guest"] = guest()
    if info["arch"] != "aarch64" or not info["euid"] or not os.environ.get("WAYLAND_DISPLAY"):
        return "guest"
    env = environment(args.driver)
    report["failure"] = "native-libraries"
    report["libraries"] = {}
    paths = libraries(args.jars.resolve(), info["guestPageBytes"], report["libraries"])
    report["failure"] = "java"
    with tempfile.TemporaryDirectory(prefix="oe-window-") as tmp:
        cmd = [args.java, "-Xmx256m", "-Djava.io.tmpdir=" + tmp, "-cp",
               os.pathsep.join([str(args.classes.resolve()), *paths]), "WindowProbe"]
        if args.input:
            cmd.append("--input")
        try:
            result = subprocess.run(cmd, env=env, cwd=tmp, stdin=subprocess.DEVNULL,
                                    stdout=subprocess.PIPE, timeout=120, text=True, errors="replace")
        except subprocess.TimeoutExpired as error:
            report["window"] = parse((error.stdout or b"").decode(errors="replace"))
            return "timeout"
    fields = report["window"] = parse(result.stdout)
    report["returncode"] = result.returncode
    report["actual"] = renderer(fields.get("renderer", ""))
    if fields.get("mapped") == "true":
        for name, module in (("liblwjgl.so", "lwjgl"), ("libglfw.so", "lwjgl-glfw"),
                             ("liblwjgl_opengl.so", "lwjgl-opengl")):
            native = report["libraries"][module + "-3.3.3-natives-linux-arm64.jar"]
            if fields.get(name) != native["nativeSha256"]:
                return "native-mismatch"
    return failure(fields, result.returncode, args.driver, args.input, args.require_focus_recovery)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jars", type=Path, required=True)
    parser.add_argument("--classes", type=Path, required=True)
    parser.add_argument("--driver", choices=("software", "zink"), required=True)
    parser.add_argument("--input", action="store_true", help="require pointer, buttons, wheel and keys")
    parser.add_argument("--require-focus-recovery", action="store_true",
                        help="require a fresh input sequence after losing focus during capture (implies --input)")
    args = parser.parse_args()
    args.input = args.input or args.require_focus_recovery
    report = dict(requested=args.driver, requireInput=args.input,
                  requireFocusRecovery=args.require_focus_recovery, failure="guest")
    try:
        report["failure"] = run(args, report)
    except (OSError, ValueError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        report["error"] = type(error).__name__
    print(json.dumps(report, sort_keys=True))
    return 1 if report["failure"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
