#!/usr/bin/env python3
"""Positive and fail-closed negative tests for test-apk-packaging-policy.sh."""
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile


def build_minimal_axml(extract_native_libs):
    """Build a minimal valid Android binary XML with <application android:extractNativeLibs=...>."""
    strings = ['http://schemas.android.com/apk/res/android', 'application', 'extractNativeLibs']
    # UTF-16LE string pool
    pool_data = bytearray()
    offsets = []
    for s in strings:
        offsets.append(len(pool_data))
        encoded = s.encode('utf-16-le')
        pool_data += struct.pack('<H', len(s)) + encoded + b'\x00\x00'
    while len(pool_data) % 4 != 0:
        pool_data += b'\x00'
    sp_hdr_size = 28
    strings_start = sp_hdr_size + 4 * len(strings)
    sp_size = strings_start + len(pool_data)
    sp_chunk = (
        struct.pack('<HHIIIIII', 0x0001, sp_hdr_size, sp_size, len(strings), 0, 0, strings_start, 0)
        + b''.join(struct.pack('<I', o) for o in offsets)
        + bytes(pool_data)
    )
    res_map_chunk = struct.pack('<HHIIII', 0x0180, 8, 20, 0, 0, 0x010104EA)
    attr_val = -1 if extract_native_libs else 0
    attr = struct.pack('<iiiHBBi', 0, 2, -1, 8, 0, 0x12, attr_val)
    elem_body = struct.pack('<iiHHHHHH', -1, 1, 20, 20, 1, 0, 0, 0) + attr
    elem_hdr = struct.pack('<HHIIii', 0x0102, 16, 16 + len(elem_body), 1, -1, 0)[:16]
    elem_chunk = elem_hdr + elem_body
    total = 8 + len(sp_chunk) + len(res_map_chunk) + len(elem_chunk)
    return struct.pack('<HHI', 0x0003, 8, total) + sp_chunk + res_map_chunk + elem_chunk


def make_synthetic_apk(path, extract_native_libs, qemu_compress=zipfile.ZIP_DEFLATED):
    with zipfile.ZipFile(path, 'w') as z:
        z.writestr(zipfile.ZipInfo('AndroidManifest.xml'), build_minimal_axml(extract_native_libs), zipfile.ZIP_DEFLATED)
        z.writestr(zipfile.ZipInfo('lib/arm64-v8a/libdroidlayer_qemu.so'), b'\x7fELFdummy', qemu_compress)


def main():
    repo = Path(__file__).resolve().parents[3]
    script = repo / 'tools/qemu-android/scripts/test-apk-packaging-policy.sh'
    with tempfile.TemporaryDirectory(prefix='apk-policy-test-') as tmp:
        work = Path(tmp)
        fixture = work / 'repo'
        needed = [
            'tools/qemu-android/qemu-jni.lock',
            'app/src/main/AndroidManifest.xml',
            'app/build.gradle.kts',
            'app/src/main/java/io/github/nyzeep/orchestella/startup/RuntimeVerification.kt',
            'app/src/main/java/io/github/nyzeep/orchestella/QemuInstanceLauncher.java',
            'app/src/main/java/io/github/nyzeep/orchestella/NetworkGatewayDaemon.java',
            'app/src/main/java/io/github/nyzeep/orchestella/UmlFaceLauncher.java',
            'app/src/main/java/io/github/nyzeep/orchestella/UmlFaceWiring.kt',
            'app/src/main/java/io/github/nyzeep/orchestella/flutterbridge/AndroidWorkspaceHostPort.kt',
            'app/src/main/java/io/github/nyzeep/orchestella/NativeExecutableStore.java',
            'runtime/engine-qemu/src/main/java/io/github/nyzeep/orchestella/runtime/engineqemu/RuntimeArtifactManifest.java',
            'runtime/engine-qemu/src/main/java/io/github/nyzeep/orchestella/runtime/engineqemu/QemuProcessLauncher.java',
            'runtime/engine-qemu/src/main/java/io/github/nyzeep/orchestella/runtime/engineqemu/QemuDeviceModelProbe.java',
        ]
        for rel in needed:
            dst = fixture / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(repo / rel, dst)

        good_merged = work / 'merged-good.xml'
        good_merged.write_text('<manifest><application android:extractNativeLibs="true"/></manifest>\n', encoding='utf-8')
        good_apk = work / 'good.apk'
        make_synthetic_apk(good_apk, True)

        def run_policy(target_repo, extra=None):
            cmd = ['bash', str(script), '--repo', str(target_repo)] + (extra or [])
            return subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8', errors='replace')

        # Positive 1: real repository
        res = run_policy(repo, ['--apk', str(good_apk), '--require-apk', '--merged-manifest', str(good_merged)])
        assert res.returncode == 0 and 'DROIDLAYER_QEMU_APK_PACKAGING_POLICY_OK' in res.stdout, res.stdout + res.stderr

        # Negative 1: Gradle flips orcExtractNativeLibs to false
        gb = fixture / 'app/build.gradle.kts'
        orig_gb = gb.read_text(encoding='utf-8')
        gb.write_text(orig_gb.replace('manifestPlaceholders["orcExtractNativeLibs"] = "true"',
                                      'manifestPlaceholders["orcExtractNativeLibs"] = "false"'), encoding='utf-8')
        res = run_policy(fixture)
        assert res.returncode != 0 and 'orcExtractNativeLibs' in res.stderr, res.stdout + res.stderr
        gb.write_text(orig_gb, encoding='utf-8')

        # Negative 2: merged manifest leaves placeholder unresolved
        bad_merged = work / 'merged-bad.xml'
        bad_merged.write_text('<manifest><application android:extractNativeLibs="${orcExtractNativeLibs}"/></manifest>\n', encoding='utf-8')
        res = run_policy(fixture, ['--merged-manifest', str(bad_merged)])
        assert res.returncode != 0 and 'unresolved placeholder' in res.stderr, res.stdout + res.stderr

        # Negative 3: APK compiled manifest has extractNativeLibs=false
        bad_apk = work / 'bad.apk'
        make_synthetic_apk(bad_apk, False)
        res = run_policy(fixture, ['--apk', str(bad_apk), '--require-apk'])
        assert res.returncode != 0 and 'extractNativeLibs' in res.stderr, res.stdout + res.stderr

        # Negative 4: APK has stored libdroidlayer_qemu.so under extractNativeLibs:true
        stored_apk = work / 'stored.apk'
        make_synthetic_apk(stored_apk, True, qemu_compress=zipfile.ZIP_STORED)
        res = run_policy(fixture, ['--apk', str(stored_apk), '--require-apk'])
        assert res.returncode != 0 and 'ZIP_DEFLATED' in res.stderr, res.stdout + res.stderr

        # Negative 5: unreviewed file introduces ProcessBuilder
        rogue = fixture / 'app/src/main/java/io/github/nyzeep/orchestella/RogueExec.java'
        rogue.write_text('package io.github.nyzeep.orchestella;\nclass RogueExec { void f() throws Exception { new ProcessBuilder("id").start(); } }\n', encoding='utf-8')
        res = run_policy(fixture)
        assert res.returncode != 0 and 'RogueExec.java' in res.stderr, res.stdout + res.stderr
        rogue.unlink()

        # Negative 6: the removed XML viewer must not become an unreviewed execution site.
        viewer = fixture / 'app/src/main/java/io/github/nyzeep/orchestella/LogViewerActivity.java'
        viewer.write_text('class LogViewerActivity { void read() throws Exception { Runtime.getRuntime().exec(new String[]{"logcat", "-d"}); } }', encoding='utf-8')
        res = run_policy(fixture)
        assert res.returncode != 0 and 'LogViewerActivity.java' in res.stderr, res.stdout + res.stderr
        viewer.unlink()

        # Negative 7: --require-apk without --apk fails closed
        res = run_policy(fixture, ['--require-apk'])
        assert res.returncode != 0 and '--require-apk' in res.stderr, res.stdout + res.stderr

        # Negative 8: reviewed AndroidWorkspaceHostPort introduces /bin/sh
        ahp = fixture / 'app/src/main/java/io/github/nyzeep/orchestella/flutterbridge/AndroidWorkspaceHostPort.kt'
        orig_ahp = ahp.read_text(encoding='utf-8')
        ahp.write_text(orig_ahp.replace('"logcat", "-c"', '"/bin/sh", "-c"'), encoding='utf-8')
        res = run_policy(fixture)
        assert res.returncode != 0, res.stdout + res.stderr
        ahp.write_text(orig_ahp, encoding='utf-8')

        print('APK_PACKAGING_POLICY_TEST_OK positives=1 negatives=8')


if __name__ == '__main__':
    main()
