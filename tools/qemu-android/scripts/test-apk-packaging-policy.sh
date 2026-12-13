#!/usr/bin/env bash
set -euo pipefail

TOOLS_DIRECTORY="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
REPOSITORY_DIRECTORY="$(cd -- "$TOOLS_DIRECTORY/../.." && pwd -P)"
APK_PATH="${CI_APK:-}"
MERGED_MANIFEST="${CI_MERGED_MANIFEST:-}"
REQUIRE_APK=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --repo)
      [[ $# -ge 2 ]] || { printf 'missing --repo value\n' >&2; exit 2; }
      REPOSITORY_DIRECTORY="$2"
      shift 2
      ;;
    --apk)
      [[ $# -ge 2 ]] || { printf 'missing --apk value\n' >&2; exit 2; }
      APK_PATH="$2"
      shift 2
      ;;
    --merged-manifest)
      [[ $# -ge 2 ]] || { printf 'missing --merged-manifest value\n' >&2; exit 2; }
      MERGED_MANIFEST="$2"
      shift 2
      ;;
    --require-apk)
      REQUIRE_APK=1
      shift
      ;;
    *)
      printf 'unknown option: %s\n' "$1" >&2
      exit 2
      ;;
  esac
done

PYTHON=""
for candidate in python3 python; do
  if command -v "$candidate" >/dev/null 2>&1 && "$candidate" -c 'pass' >/dev/null 2>&1; then
    PYTHON="$candidate"
    break
  fi
done
[[ -n "$PYTHON" ]] || { printf 'no usable python interpreter\n' >&2; exit 1; }

if command -v cygpath >/dev/null 2>&1; then
  REPO_ARG="$(cygpath -w "$REPOSITORY_DIRECTORY")"
  APK_ARG="${APK_PATH:+$(cygpath -w "$APK_PATH")}"
  MERGED_ARG="${MERGED_MANIFEST:+$(cygpath -w "$MERGED_MANIFEST")}"
else
  REPO_ARG="$REPOSITORY_DIRECTORY"
  APK_ARG="$APK_PATH"
  MERGED_ARG="$MERGED_MANIFEST"
fi

"$PYTHON" - "$REPO_ARG" "$APK_ARG" "$MERGED_ARG" "$REQUIRE_APK" <<'PY'
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import zipfile


def fail(msg):
    print(msg, file=sys.stderr)
    sys.exit(1)


def strip_comments(source):
    """Remove // and /* */ comments while preserving string literals."""
    out = []
    i = 0
    n = len(source)
    in_str = None
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ''
        if in_str:
            out.append(ch)
            if ch == '\\' and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            if ch == in_str:
                in_str = None
            i += 1
            continue
        if ch in ('"', "'"):
            in_str = ch
            out.append(ch)
            i += 1
            continue
        if ch == '/' and nxt == '/':
            i += 2
            while i < n and source[i] != '\n':
                i += 1
            continue
        if ch == '/' and nxt == '*':
            i += 2
            while i + 1 < n and not (source[i] == '*' and source[i + 1] == '/'):
                if source[i] == '\n':
                    out.append('\n')
                i += 1
            i += 2
            continue
        out.append(ch)
        i += 1
    return ''.join(out)


def parse_axml_extract_native_libs(axml_bytes):
    """Pure-Python parser for Android binary AndroidManifest.xml extractNativeLibs."""
    if len(axml_bytes) < 8:
        fail('APK AndroidManifest.xml is truncated')
    chunk_type, hdr_size, _ = struct.unpack_from('<HHI', axml_bytes, 0)
    if chunk_type != 0x0003:
        fail('APK AndroidManifest.xml is not binary AXML')
    pos = hdr_size
    strings = []
    res_ids = []
    found = None

    def read_utf8_len(buf, off):
        b = buf[off]
        if b & 0x80:
            return ((b & 0x7F) << 8) | buf[off + 1], off + 2
        return b, off + 1

    def read_utf16_len(buf, off):
        v = struct.unpack_from('<H', buf, off)[0]
        if v & 0x8000:
            v2 = struct.unpack_from('<H', buf, off + 2)[0]
            return ((v & 0x7FFF) << 16) | v2, off + 4
        return v, off + 2

    while pos + 8 <= len(axml_bytes):
        ctype, chdr, csize = struct.unpack_from('<HHI', axml_bytes, pos)
        if csize < 8 or pos + csize > len(axml_bytes):
            break
        if ctype == 0x0001:  # RES_STRING_POOL_TYPE
            str_count, _, flags, strings_start, _ = struct.unpack_from('<IIIII', axml_bytes, pos + 8)
            is_utf8 = bool(flags & (1 << 8))
            offsets = struct.unpack_from(f'<{str_count}I', axml_bytes, pos + chdr)
            data_base = pos + strings_start
            for off in offsets:
                cur = data_base + off
                if is_utf8:
                    _, cur = read_utf8_len(axml_bytes, cur)
                    byte_len, cur = read_utf8_len(axml_bytes, cur)
                    strings.append(axml_bytes[cur:cur + byte_len].decode('utf-8', 'replace'))
                else:
                    char_len, cur = read_utf16_len(axml_bytes, cur)
                    strings.append(axml_bytes[cur:cur + char_len * 2].decode('utf-16-le', 'replace'))
        elif ctype == 0x0180:  # RES_XML_RESOURCE_MAP_TYPE
            count = (csize - chdr) // 4
            res_ids = list(struct.unpack_from(f'<{count}I', axml_bytes, pos + chdr))
        elif ctype == 0x0102:  # RES_XML_START_ELEMENT_TYPE
            name_idx = struct.unpack_from('<i', axml_bytes, pos + chdr + 4)[0]
            attr_start, attr_size, attr_count = struct.unpack_from('<HHH', axml_bytes, pos + chdr + 8)
            elem_name = strings[name_idx] if 0 <= name_idx < len(strings) else ''
            if elem_name == 'application':
                base = pos + chdr + attr_start
                for idx in range(attr_count):
                    aoff = base + idx * attr_size
                    _, aname_idx, _, _, _, data_type, data_val = struct.unpack_from('<iiiHBBi', axml_bytes, aoff)
                    attr_name = strings[aname_idx] if 0 <= aname_idx < len(strings) else ''
                    attr_res = res_ids[aname_idx] if 0 <= aname_idx < len(res_ids) else 0
                    if attr_name == 'extractNativeLibs' or attr_res == 0x010104EA:
                        if data_type == 0x12:  # TYPE_INT_BOOLEAN
                            found = (data_val != 0)
                        else:
                            fail(f'APK android:extractNativeLibs has unexpected AXML type 0x{data_type:02x}')
        pos += csize
    return found


def verify_apk_manifest_and_layout(apk_path):
    p = Path(apk_path)
    if p.is_symlink() or not p.is_file():
        fail(f'APK missing or not a regular file: {apk_path}')
    aapt2 = os.environ.get('AAPT2') or shutil.which('aapt2')
    if aapt2:
        res = subprocess.run(
            [aapt2, 'dump', 'xmltree', str(p), '--file', 'AndroidManifest.xml'],
            capture_output=True, text=True, encoding='utf-8', errors='replace',
        )
        if res.returncode != 0:
            fail(f'aapt2 dump xmltree failed for {apk_path}: {res.stderr.strip()}')
        m = re.search(r'A:[ \t]+http://schemas\.android\.com/apk/res/android:extractNativeLibs\(0x010104ea\)=\(type 0x12\)0x([0-9a-fA-F]+)', res.stdout)
        if not m:
            fail(f'APK {apk_path} manifest does not declare android:extractNativeLibs')
        if int(m.group(1), 16) == 0:
            fail(f'APK {apk_path} has android:extractNativeLibs=false')
    with zipfile.ZipFile(p) as z:
        axml = z.read('AndroidManifest.xml')
        val = parse_axml_extract_native_libs(axml)
        if val is not True:
            fail(f'APK {apk_path} compiled AndroidManifest.xml extractNativeLibs is {val!r}, expected True')
        qemu_entry = 'lib/arm64-v8a/libdroidlayer_qemu.so'
        if qemu_entry in z.namelist():
            info = z.getinfo(qemu_entry)
            if info.compress_type != zipfile.ZIP_DEFLATED:
                fail(f'APK {apk_path} entry {qemu_entry} is not ZIP_DEFLATED under extractNativeLibs:true')


def verify_merged_manifest(path):
    text = path.read_text(encoding='utf-8')
    if '${orcExtractNativeLibs}' in text:
        fail(f'merged manifest still contains unresolved placeholder: {path}')
    if 'android:extractNativeLibs="false"' in text:
        fail(f'merged manifest sets android:extractNativeLibs="false": {path}')
    if 'android:extractNativeLibs="true"' not in text:
        fail(f'merged manifest does not set android:extractNativeLibs="true": {path}')


repo = Path(sys.argv[1]).resolve()
apk_arg = sys.argv[2]
merged_arg = sys.argv[3]
require_apk = sys.argv[4] == '1'

lock_path = repo / 'tools/qemu-android/qemu-jni.lock'
manifest_path = repo / 'app/src/main/AndroidManifest.xml'
activity_path = repo / 'app/src/main/java/io/github/nyzeep/orchestella/MainActivity.kt'
app_build_path = repo / 'app/build.gradle.kts'
native_manifest_path = repo / 'runtime/engine-qemu/src/main/java/io/github/nyzeep/orchestella/runtime/engineqemu/RuntimeArtifactManifest.java'

for req in (lock_path, manifest_path, activity_path, app_build_path, native_manifest_path):
    if not req.is_file():
        fail(f'required policy input missing: {req}')

lock_text = lock_path.read_text(encoding='utf-8')
if 'apk_packaging_mode=extractNativeLibs:true' not in lock_text:
    fail('QEMU lock does not require explicit native-library extraction')

manifest_text = manifest_path.read_text(encoding='utf-8')
app_build_text = app_build_path.read_text(encoding='utf-8')

if 'android:extractNativeLibs="false"' in manifest_text:
    fail('Android manifest explicitly disables extractNativeLibs')
if 'android:extractNativeLibs="true"' in manifest_text:
    manifest_mode = 'literal'
elif 'android:extractNativeLibs="${orcExtractNativeLibs}"' in manifest_text:
    manifest_mode = 'placeholder'
    if not re.search(r'manifestPlaceholders\["orcExtractNativeLibs"\]\s*=\s*"true"', app_build_text):
        fail('app/build.gradle.kts does not bind manifestPlaceholders["orcExtractNativeLibs"] = "true"')
    if re.search(r'manifestPlaceholders\["orcExtractNativeLibs"\]\s*=\s*"false"', app_build_text):
        fail('app/build.gradle.kts overrides orcExtractNativeLibs to "false"')
else:
    fail('Android manifest does not explicitly require extracted native libraries')

if not re.search(r'^\s*useLegacyPackaging\s*=\s*true\s*$', app_build_text, re.M):
    fail('AGP must explicitly use installer-extracted native-library packaging')

if 'applicationInfo.nativeLibraryDir' not in activity_path.read_text(encoding='utf-8'):
    fail('runtime does not read the installed nativeLibraryDir')

merged_checked = 0
if merged_arg:
    mp = Path(merged_arg)
    if not mp.is_file():
        fail(f'specified merged manifest missing: {merged_arg}')
    verify_merged_manifest(mp)
    merged_checked += 1
else:
    intermediates = repo / 'app/build/intermediates'
    if intermediates.is_dir():
        for mp in sorted(intermediates.glob('merged_manifest*/**/AndroidManifest.xml')):
            if 'androidTest' in mp.parts:
                continue
            verify_merged_manifest(mp)
            merged_checked += 1

apk_checked = 0
if apk_arg:
    verify_apk_manifest_and_layout(apk_arg)
    apk_checked = 1
elif require_apk:
    fail('--require-apk specified but no --apk / CI_APK path provided')

nm_code = strip_comments(native_manifest_path.read_text(encoding='utf-8'))
if re.search(r'(filesDir|cacheDir|getExternalFilesDir|externalCacheDir|ProcessBuilder|Runtime\.getRuntime\(\)\.exec\()', nm_code):
    fail('QEMU installed-path verifier contains a writable execution source or exec call')

SHELL_RE = re.compile(r'("/bin/sh"|/system/bin/sh)')
EXEC_RE = re.compile(r'\bProcessBuilder\b|Runtime\.getRuntime\(\)\.exec\(')

def count_matches(pattern, code):
    return len(re.findall(pattern, code))

def check_qemu_launcher(code):
    if 'QemuLaunchSpec.build' not in code:
        fail('QemuInstanceLauncher must build its command via QemuLaunchSpec')
    if 'NativeExecutableStore.ensure(context, "libdroidlayer_qemu.so")' not in code and 'nativeLibraryDir' not in code:
        fail('QemuInstanceLauncher must resolve QEMU from nativeLibraryDir / NativeExecutableStore')
    if SHELL_RE.search(code) or 'Runtime.getRuntime().exec(' in code:
        fail('QemuInstanceLauncher references a shell or Runtime.exec')
    if count_matches(r'\bProcessBuilder\b', code) != 1:
        fail('QemuInstanceLauncher must contain exactly one ProcessBuilder site')

def check_qemu_seam(code):
    if 'new ProcessBuilder(spec).start()' not in code:
        fail('QemuProcessLauncher must exec the exact spec array directly')
    if re.search(r'(filesDir|cacheDir|getExternalFilesDir|externalCacheDir|Runtime\.getRuntime\(\)\.exec\(|"/bin/sh"|/system/bin/sh)', code):
        fail('QemuProcessLauncher references a writable execution directory or shell')
    if count_matches(r'\bProcessBuilder\b', code) != 1:
        fail('QemuProcessLauncher must contain exactly one ProcessBuilder site')

def check_qemu_probe(code):
    if 'new String[] {qemuBinaryPath, "-device", "help"}' not in code:
        fail('QemuDeviceModelProbe must pass fixed ["-device", "help"] argv array')
    if 'new ProcessBuilder(command).redirectErrorStream(false).start()' not in code:
        fail('QemuDeviceModelProbe must spawn via direct ProcessBuilder(command)')
    if re.search(r'(filesDir|cacheDir|getExternalFilesDir|externalCacheDir|Runtime\.getRuntime\(\)\.exec\(|"/bin/sh"|/system/bin/sh)', code):
        fail('QemuDeviceModelProbe references a writable execution directory or shell')
    if count_matches(r'\bProcessBuilder\b', code) != 1:
        fail('QemuDeviceModelProbe must contain exactly one ProcessBuilder site')

def check_log_viewer(code):
    if re.search(r'\bProcessBuilder\b', code) or SHELL_RE.search(code):
        fail('LogViewerActivity must not use ProcessBuilder or a shell')
    exec_calls = re.findall(r'Runtime\.getRuntime\(\)\.exec\(\s*new String\[\]\s*\{\s*"logcat"', code)
    total_exec = count_matches(r'Runtime\.getRuntime\(\)\.exec\(', code)
    if total_exec != 2 or len(exec_calls) != 2:
        fail(f'LogViewerActivity must contain exactly 2 fixed logcat array exec calls (found total={total_exec}, logcat={len(exec_calls)})')

def check_android_workspace_host_port(code):
    if re.search(r'\bProcessBuilder\b', code) or SHELL_RE.search(code):
        fail('AndroidWorkspaceHostPort must not use ProcessBuilder or a shell')
    exec_calls = re.findall(r'Runtime\.getRuntime\(\)\.exec\(\s*arrayOf\(\s*"logcat"', code)
    total_exec = count_matches(r'Runtime\.getRuntime\(\)\.exec\(', code)
    if total_exec != 2 or len(exec_calls) != 2:
        fail(f'AndroidWorkspaceHostPort must contain exactly 2 fixed logcat array exec calls (found total={total_exec}, logcat={len(exec_calls)})')

def check_network_gateway(code):
    if 'NativeExecutableStore.ensure(context, "libgvproxy.so")' not in code or '"-config"' not in code:
        fail('NetworkGatewayDaemon must spawn packaged libgvproxy.so with fixed -config flag')
    if 'new ProcessBuilder(command).redirectErrorStream(true).start()' not in code:
        fail('NetworkGatewayDaemon must spawn via direct ProcessBuilder(command)')
    if re.search(r'(cacheDir|getExternalFilesDir|externalCacheDir|Runtime\.getRuntime\(\)\.exec\(|"/bin/sh"|/system/bin/sh)', code):
        fail('NetworkGatewayDaemon references forbidden execution dir or shell')
    if count_matches(r'\bProcessBuilder\b', code) != 1:
        fail('NetworkGatewayDaemon must contain exactly one ProcessBuilder site')

def check_uml_face_launcher(code):
    if 'KERNEL_LIB_NAME = "libuml_kernel.so"' not in code or 'STUB_LIB_NAME = "libuml_stub.so"' not in code:
        fail('UmlFaceLauncher must pin libuml_kernel.so and libuml_stub.so')
    if 'new ProcessBuilder(command)' not in code:
        fail('UmlFaceLauncher must spawn via direct ProcessBuilder(command)')
    if re.search(r'(NativeExecutableStore|cacheDir|getExternalFilesDir|externalCacheDir|Runtime\.getRuntime\(\)\.exec\(|"/bin/sh"|/system/bin/sh)', code):
        fail('UmlFaceLauncher references forbidden execution helper or shell')
    if count_matches(r'\bProcessBuilder\b', code) != 2:
        fail('UmlFaceLauncher must contain exactly one ProcessBuilder instantiation')

def check_uml_face_wiring(code):
    if 'NET_HELPER_LIB = "libuml_net.so"' not in code or 'PASST_HELPER_LIB = "libuml_passt.so"' not in code:
        fail('UmlFaceWiring must pin libuml_net.so and libuml_passt.so')
    if 'val libDir = nativeLibraryDir()' not in code or 'ProcessBuilder(command)' not in code:
        fail('UmlFaceWiring must resolve helpers from nativeLibraryDir() and spawn via direct ProcessBuilder(command)')
    if re.search(r'(filesDir|cacheDir|getExternalFilesDir|externalCacheDir|Runtime\.getRuntime\(\)\.exec\(|"/bin/sh"|/system/bin/sh)', code):
        fail('UmlFaceWiring references writable execution directory or shell')
    if count_matches(r'\bProcessBuilder\b', code) != 1:
        fail('UmlFaceWiring must contain exactly one ProcessBuilder site')

reviewed_exec_sites = {
    'app/src/main/java/io/github/nyzeep/orchestella/QemuInstanceLauncher.java': check_qemu_launcher,
    'runtime/engine-qemu/src/main/java/io/github/nyzeep/orchestella/runtime/engineqemu/QemuProcessLauncher.java': check_qemu_seam,
    'runtime/engine-qemu/src/main/java/io/github/nyzeep/orchestella/runtime/engineqemu/QemuDeviceModelProbe.java': check_qemu_probe,
    'app/src/main/java/io/github/nyzeep/orchestella/LogViewerActivity.java': check_log_viewer,
    'app/src/main/java/io/github/nyzeep/orchestella/NetworkGatewayDaemon.java': check_network_gateway,
    'app/src/main/java/io/github/nyzeep/orchestella/UmlFaceLauncher.java': check_uml_face_launcher,
    'app/src/main/java/io/github/nyzeep/orchestella/UmlFaceWiring.kt': check_uml_face_wiring,
    'app/src/main/java/io/github/nyzeep/orchestella/flutterbridge/AndroidWorkspaceHostPort.kt': check_android_workspace_host_port,
}

nes_rel = 'app/src/main/java/io/github/nyzeep/orchestella/NativeExecutableStore.java'
nes_path = repo / nes_rel
if not nes_path.is_file():
    fail('NativeExecutableStore.java missing')
nes_code = strip_comments(nes_path.read_text(encoding='utf-8'))
if EXEC_RE.search(nes_code) or SHELL_RE.search(nes_code):
    fail('NativeExecutableStore must not execute processes directly or reference a shell')
idx_nld = nes_code.find('nativeLibraryDir')
idx_files = nes_code.find('getFilesDir()')
if idx_nld < 0 or (idx_files >= 0 and idx_nld > idx_files):
    fail('NativeExecutableStore must prioritize nativeLibraryDir before any fallback')

for rel, validator in reviewed_exec_sites.items():
    p = repo / rel
    if not p.is_file():
        fail(f'reviewed execution site missing: {rel}')
    validator(strip_comments(p.read_text(encoding='utf-8')))

scan_roots = [
    repo / 'app/src/main/java',
    repo / 'runtime/engine-qemu/src/main/java',
]
unreviewed = []
for root in scan_roots:
    if not root.is_dir():
        fail(f'source root missing: {root}')
    for ext in ('*.java', '*.kt'):
        for src in sorted(root.rglob(ext)):
            rel = src.relative_to(repo).as_posix()
            if rel in reviewed_exec_sites:
                continue
            code = strip_comments(src.read_text(encoding='utf-8'))
            if EXEC_RE.search(code):
                unreviewed.append(rel)

if unreviewed:
    fail('native execution outside the reviewed sites must be separately reviewed: ' + ', '.join(unreviewed))

print(
    f'DROIDLAYER_QEMU_APK_PACKAGING_POLICY_OK '
    f'extracted_native_libs=1 manifest_mode={manifest_mode} '
    f'merged_manifests_checked={merged_checked} apk_checked={apk_checked} '
    f'native_library_dir=1 writable_exec_paths=0 reviewed_exec_sites={len(reviewed_exec_sites)}'
)
PY
