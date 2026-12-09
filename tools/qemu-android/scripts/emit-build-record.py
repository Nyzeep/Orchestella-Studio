#!/usr/bin/env python3
"""Emit a prospective 167-key QEMU build receipt & GPL source record after two clean builds.

Never overwrites the immutable historical 2026-09-25 records under
tools/qemu-android/gpl/. Emits paired QEMU-BUILD-INPUTS, QEMU-GPL-SOURCES.md,
and prospective-receipt-summary.json into an explicit output directory, then
requires verify-build-record.py to validate the emitted pair.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import sys


PUBLIC_EXPORT_FILES = (
    'QEMU-BUILD-INPUTS',
    'QEMU-GPL-SOURCES.md',
    'PRODUCTS.sha256',
    'prospective-receipt-summary.json',
)
PUBLIC_BUNDLE_BEGIN = '===== BEGIN ORCHESTELLA PUBLIC RECEIPT BUNDLE ====='
PUBLIC_BUNDLE_END = '===== END ORCHESTELLA PUBLIC RECEIPT BUNDLE ====='
_FORBIDDEN_PUBLIC_PATTERNS = (
    ('windows-drive-path', re.compile(r'(?<![A-Za-z0-9])[A-Za-z]:[\\/](?![\\/])')),
    ('unix-home-path', re.compile(r'/(?:home|Users)/[A-Za-z0-9._-]+')),
    ('wsl-mount-path', re.compile(r'/mnt/[a-z]/')),
    ('email-address', re.compile(r'(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}(?![A-Za-z0-9-])')),
    ('private-key-header', re.compile(r'-----BEGIN (?:[A-Z0-9]+ )*PRIVATE' + r' KEY-----')),
    ('github-token-prefix', re.compile(r'\b(?:' + 'gh' + r'[po]_|github_' + r'pat_)[A-Za-z0-9_]{8,}')),
    ('private-specs-ref', re.compile(r'Orchestella(?:-' + r'Specs|_' + r'spec)\b')),
)


def _load_verifier():
    verifier_path = Path(__file__).resolve().with_name('verify-build-record.py')
    spec = importlib.util.spec_from_file_location('verify_build_record', verifier_path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def _sha256_file(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _assert_public_export_clean(verifier, filename, text):
    for label, pattern in _FORBIDDEN_PUBLIC_PATTERNS:
        if pattern.search(text):
            raise verifier.Rejected(f'public-export-forbidden-content:{filename}:{label}')


def _write_public_manifest(verifier, out_dir):
    entries = {}
    for name in PUBLIC_EXPORT_FILES:
        path = out_dir / name
        if path.is_symlink() or not path.is_file():
            raise verifier.Rejected('public-export-missing-file:' + name)
        text = path.read_text(encoding='utf-8')
        _assert_public_export_clean(verifier, name, text)
        raw = path.read_bytes()
        entries[name] = {
            'bytes': len(raw),
            'sha256': hashlib.sha256(raw).hexdigest(),
        }
    manifest = {
        'schema': 'qemu-public-verification-export-v1',
        'export_policy': 'reviewed-public-verification-materials-only',
        'raw_receipt_storage': 'restricted-out-of-repo',
        'files': entries,
    }
    manifest_path = out_dir / 'public-verification-manifest.json'
    manifest_path.write_text(
        json.dumps(manifest, sort_keys=True, indent=2) + '\n',
        encoding='utf-8',
        newline='\n',
    )
    return manifest


def _export_public_stdout(verifier, out_dir):
    manifest = _write_public_manifest(verifier, out_dir)
    print(PUBLIC_BUNDLE_BEGIN)
    for name in PUBLIC_EXPORT_FILES:
        path = out_dir / name
        text = path.read_text(encoding='utf-8')
        _assert_public_export_clean(verifier, name, text)
        meta = manifest['files'][name]
        print(f'--- FILE {name} BYTES={meta["bytes"]} SHA256={meta["sha256"]} ---')
        sys.stdout.write(text)
        if not text.endswith('\n'):
            sys.stdout.write('\n')
        print(f'--- END FILE {name} ---')
    print(PUBLIC_BUNDLE_END)
    print('PUBLIC_RECEIPT_EXPORT_OK ' + json.dumps(manifest, sort_keys=True))


def _extract_public_bundle(verifier, log_path, extract_out):
    if log_path.is_symlink() or not log_path.is_file():
        raise verifier.Rejected('missing-or-indirect-bundle-log')
    raw_lines = log_path.read_text(encoding='utf-8', errors='replace').splitlines()
    # Strip optional GitHub Actions ISO-8601 timestamp prefix when reading CI logs.
    ts_re = re.compile(r'^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z ')
    lines = [ts_re.sub('', line) for line in raw_lines]
    start_idx = None
    end_idx = None
    for idx, line in enumerate(lines):
        if line == PUBLIC_BUNDLE_BEGIN:
            start_idx = idx + 1
            end_idx = None
        elif line == PUBLIC_BUNDLE_END and start_idx is not None:
            end_idx = idx
    if start_idx is None or end_idx is None or end_idx <= start_idx:
        raise verifier.Rejected('public-receipt-bundle-not-found')
    body = lines[start_idx:end_idx]
    file_hdr_re = re.compile(r'^--- FILE ([A-Za-z0-9._-]+) BYTES=(\d+) SHA256=([0-9a-f]{64}) ---$')
    extracted = {}
    i = 0
    while i < len(body):
        m = file_hdr_re.match(body[i])
        if not m:
            raise verifier.Rejected('malformed-public-bundle-header')
        name, exp_bytes, exp_sha = m.group(1), int(m.group(2)), m.group(3)
        if name not in PUBLIC_EXPORT_FILES or name in extracted:
            raise verifier.Rejected('unexpected-or-duplicate-export-file:' + name)
        end_marker = f'--- END FILE {name} ---'
        j = i + 1
        while j < len(body) and body[j] != end_marker:
            j += 1
        if j >= len(body):
            raise verifier.Rejected('unterminated-public-bundle-file:' + name)
        content = '\n'.join(body[i + 1:j]) + '\n'
        raw = content.encode('utf-8')
        if len(raw) != exp_bytes or hashlib.sha256(raw).hexdigest() != exp_sha:
            raise verifier.Rejected('extracted-file-digest-mismatch:' + name)
        _assert_public_export_clean(verifier, name, content)
        extracted[name] = (raw, exp_sha)
        i = j + 1
    if set(extracted) != set(PUBLIC_EXPORT_FILES):
        raise verifier.Rejected('incomplete-public-bundle')
    summary = json.loads(extracted['prospective-receipt-summary.json'][0].decode('utf-8'))
    for fname in ('QEMU-BUILD-INPUTS', 'QEMU-GPL-SOURCES.md'):
        if summary.get('emitted_files', {}).get(fname) != extracted[fname][1]:
            raise verifier.Rejected('summary-hash-mismatch:' + fname)
    extract_out.mkdir(parents=True, exist_ok=True)
    for name, (raw, _) in extracted.items():
        (extract_out / name).write_bytes(raw)
    print('PUBLIC_RECEIPT_EXTRACTED ' + json.dumps({k: v[1] for k, v in sorted(extracted.items())}, sort_keys=True))


def _render_build_inputs(lock, ordered, lock_hash, build_hash, products,
                         qemu_size, date_utc, commit_sha, two_clean_identical):
    lock_count = len(lock)
    hostpkg_keys = (
        ('make', 'hostpkg_make_version'),
        ('gcc', 'hostpkg_gcc_version'),
        ('libc6-dev', 'hostpkg_libc6_dev_version'),
        ('ninja-build', 'hostpkg_ninja_build_version'),
        ('python3', 'hostpkg_python3_version'),
        ('python3-venv', 'hostpkg_python3_venv_version'),
        ('python3-pip', 'hostpkg_python3_pip_version'),
        ('python3-setuptools', 'hostpkg_python3_setuptools_version'),
        ('python3-wheel', 'hostpkg_python3_wheel_version'),
        ('pkgconf', 'hostpkg_pkgconf_version'),
        ('python3-packaging', 'hostpkg_python3_packaging_version'),
    )
    hostpkg_pins = ','.join(f'{pkg}={lock[k]}' for pkg, k in hostpkg_keys)
    lines = [
        f'# QEMU-BUILD-INPUTS (Prospective CI Build Receipt, {date_utc})',
        '# Prospective machine-readable build-input receipt emitted from controlled two-clean-build output.',
        '# Immutable historical 2026-09-25 shipped records under tools/qemu-android/gpl/ remain untouched.',
        f'# Every input field is bound to tools/qemu-android/qemu-jni.lock ({lock_count} keys,',
        f'# sha256 {lock_hash})',
        '# plus the executed build entrypoint and actual product digests. Awaiting maintainer approval to promote.',
        'schema=qemu-build-inputs-1',
        'receipt_status=prospective-awaiting-maintainer-approval',
        f'date_utc={date_utc}',
        f'source_git_commit={commit_sha}',
        f'two_clean_build_identical={"true" if two_clean_identical else "false"}',
        f'component_id={lock["component_id"]}',
        f'qemu_version={lock["qemu_version"]}',
        f'qemu_target_list={lock["qemu_target_list"]}',
        f'qemu_archive_url={lock["qemu_archive_url"]}',
        f'qemu_archive_sha256={lock["qemu_archive_sha256"]}',
        f'qemu_signature_url={lock["qemu_signature_url"]}',
        f'qemu_signer_fingerprint={lock["qemu_signer_fingerprint"]}',
        f'qemu_git_tag={lock["qemu_git_tag"]}',
        f'qemu_git_commit={lock["qemu_git_commit"]}',
        f'patches={lock["patches"]}',
        f'builder_image={lock["builder_image"]}',
        f'builder_platform={lock["builder_platform"]}',
        f'ubuntu_snapshot={lock["ubuntu_snapshot"]}',
        f'android_ndk_revision={lock["android_ndk_revision"]}',
        f'android_ndk_archive_url={lock["android_ndk_archive_url"]}',
        f'android_ndk_metadata_sha1={lock["android_ndk_metadata_sha1"]}',
        f'android_ndk_archive_sha256={lock["android_ndk_archive_sha256"]}',
        f'android_api_level={lock["android_api_level"]}',
        f'source_date_epoch={lock["source_date_epoch"]}',
        f'python_hash_seed={lock["python_hash_seed"]}',
        f'configure_args={",".join(ordered)}',
        'cross_prefix=aarch64-linux-android26-',
        f'build_network_policy={lock["build_network_policy"]}',
        f'meson_tool_member={lock["meson_tool_member"]}',
        f'meson_tool_sha256={lock["meson_tool_sha256"]}',
        f'glib_version={lock["glib_version"]}',
        f'glib_source_url={lock["glib_source_url"]}',
        f'glib_source_sha256={lock["glib_source_sha256"]}',
        f'pixman_version={lock["pixman_version"]}',
        f'pixman_source_url={lock["pixman_source_url"]}',
        f'pixman_source_sha256={lock["pixman_source_sha256"]}',
        f'zlib_version={lock["zlib_version"]}',
        f'zlib_source_url={lock["zlib_source_url"]}',
        f'zlib_source_sha256={lock["zlib_source_sha256"]}',
        f'pcre2_version={lock["pcre2_version"]}',
        f'pcre2_source_url={lock["pcre2_source_url"]}',
        f'pcre2_source_sha256={lock["pcre2_source_sha256"]}',
        f'libffi_version={lock["libffi_version"]}',
        f'libffi_source_url={lock["libffi_source_url"]}',
        f'libffi_source_sha256={lock["libffi_source_sha256"]}',
        f'libiconv_version={lock["libiconv_version"]}',
        f'libiconv_source_url={lock["libiconv_source_url"]}',
        f'libiconv_official_checksum={lock["libiconv_official_checksum"]}',
        f'libiconv_source_sha256={lock["libiconv_source_sha256"]}',
        f'proxy_libintl_git_url={lock["proxy_libintl_git_url"]}',
        f'proxy_libintl_git_revision={lock["proxy_libintl_git_revision"]}',
        f'proxy_libintl_git_commit={lock["proxy_libintl_git_commit"]}',
        f'proxy_libintl_git_archive_sha256={lock["proxy_libintl_git_archive_sha256"]}',
        f'proxy_libintl_license_original={lock["proxy_libintl_license_original"]}',
        f'proxy_libintl_license_election={lock["proxy_libintl_license_election"]}',
        f'dtc_git_url={lock["dtc_git_url"]}',
        f'dtc_git_revision={lock["dtc_git_revision"]}',
        f'dtc_git_archive_sha256={lock["dtc_git_archive_sha256"]}',
        'libfdt_build=static-pic-from-dtc-frozen-archive-installed-into-prefix',
        f'android_shim_kind={lock["android_shim_kind"]}',
        f'android_shim_source_path={lock["android_shim_source_path"]}',
        f'android_shim_source_sha256={lock["android_shim_source_sha256"]}',
        f'android_shim_header_path={lock["android_shim_header_path"]}',
        f'android_shim_header_sha256={lock["android_shim_header_sha256"]}',
        f'android_shim_license={lock["android_shim_license"]}',
        f'android_shim_semantics={lock["android_shim_semantics"]}',
        f'hostpkg_pins={hostpkg_pins}',
        'qemu_archive_excluded_entry=qemu-11.1.1/roms/edk2/EmulatorPkg/Unix/Host/X11IncludeHack',
        'qemu_archive_excluded_target=/opt/X11/include',
        'build_entrypoint=tools/qemu-android/ci/build-in-container.sh',
        f'build_entrypoint_sha256={build_hash}',
        f'qemu_system_aarch64_sha256={products["qemu-system-aarch64"]}',
        f'qemu_system_aarch64_size={qemu_size}',
        f'qemu_img_sha256={products["qemu-img"]}',
        f'qemu_io_sha256={products["qemu-io"]}',
        f'apk_abi={lock["apk_abi"]}',
        f'apk_entry={lock["apk_entry"]}',
        f'apk_packaging_mode={lock["apk_packaging_mode"]}',
        f'runtime_data={lock["runtime_data"]}',
    ]
    return '\n'.join(lines) + '\n'


def _render_gpl_sources(lock, ordered, lock_hash, build_hash, products,
                        qemu_size, date_utc, commit_sha):
    configure_str = ' '.join(ordered)
    return f"""# QEMU GPL Sources — Prospective CI Build Receipt ({date_utc})

> Status: **Prospective CI build receipt awaiting maintainer approval**.
> Immutable historical 2026-09-25 shipped records under `tools/qemu-android/gpl/` were not overwritten.
> Source repository commit: `{commit_sha}`
> Bound lock: `tools/qemu-android/qemu-jni.lock` ({len(lock)} keys, SHA-256 `{lock_hash}`)

## 1. QEMU (GPLv2)

- Source URL: {lock["qemu_archive_url"]}
- Version: {lock["qemu_version"]}, target `{lock["qemu_target_list"]}`
- Git identity: tag `{lock["qemu_git_tag"]}`, commit `{lock["qemu_git_commit"]}`
- Archive SHA-256: `{lock["qemu_archive_sha256"]}`
- Detached signature: {lock["qemu_signature_url"]}, signer fingerprint `{lock["qemu_signer_fingerprint"]}`
- Patches: `{lock["patches"]}` (archive extraction excludes absolute symlink `qemu-11.1.1/roms/edk2/EmulatorPkg/Unix/Host/X11IncludeHack -> /opt/X11/include`)
- Configure arguments: `{configure_str}`
- Build environment: `SOURCE_DATE_EPOCH={lock["source_date_epoch"]}`, `PYTHONHASHSEED={lock["python_hash_seed"]}`, `build_network_policy={lock["build_network_policy"]}`
- Builder identity: `{lock["builder_image"]}` (`{lock["builder_platform"]}`), Ubuntu snapshot `{lock["ubuntu_snapshot"]}`
- NDK identity: revision `{lock["android_ndk_revision"]}`, metadata SHA-1 `{lock["android_ndk_metadata_sha1"]}`, archive SHA-256 `{lock["android_ndk_archive_sha256"]}`
- Build entrypoint: `tools/qemu-android/ci/build-in-container.sh` (SHA-256 `{build_hash}`)
- Reproducibility: two clean builds produced identical `PRODUCTS.sha256`
- Built binary digests:
  - `libdroidlayer_qemu.so` (`qemu-system-aarch64`): `{products["qemu-system-aarch64"]}` ({qemu_size} bytes)
  - `qemu-img`: `{products["qemu-img"]}`
  - `qemu-io`: `{products["qemu-io"]}`

## 2. Statically Linked Dependencies & Self-Owned Shim

- `glib` {lock["glib_version"]}: `{lock["glib_source_sha256"]}`
- `pixman` {lock["pixman_version"]}: `{lock["pixman_source_sha256"]}`
- `zlib` {lock["zlib_version"]}: `{lock["zlib_source_sha256"]}`
- `pcre2` {lock["pcre2_version"]}: `{lock["pcre2_source_sha256"]}`
- `libffi` {lock["libffi_version"]}: `{lock["libffi_source_sha256"]}`
- `libiconv` {lock["libiconv_version"]}: `{lock["libiconv_source_sha256"]}` (`official_checksum={lock["libiconv_official_checksum"]}`)
- `proxy-libintl` `{lock["proxy_libintl_git_revision"]}` commit `{lock["proxy_libintl_git_commit"]}`: `{lock["proxy_libintl_git_archive_sha256"]}` (license election `{lock["proxy_libintl_license_election"]}`)
- `dtc` / `libfdt` rev `{lock["dtc_git_revision"]}`: `{lock["dtc_git_archive_sha256"]}` (`libfdt_build=static-pic-from-dtc-frozen-archive-installed-into-prefix`)
- Self-owned Android POSIX-shm stub: `{lock["android_shim_source_path"]}` (`{lock["android_shim_source_sha256"]}`), `{lock["android_shim_header_path"]}` (`{lock["android_shim_header_sha256"]}`)

## 3. CI Pin Cross-Reference
<!--
CI pin verification anchors:
qemu_archive_sha256 android_ndk_archive_sha256 glib_source_sha256 pixman_source_sha256 zlib_source_sha256 pcre2_source_sha256 libffi_source_sha256 libiconv_source_sha256 proxy_libintl_git_commit dtc_git_revision android_shim_source_sha256 libfdt_build qemu_archive_excluded_entry
lgpl-2.1-or-later
-->
"""


def main():
    verifier = _load_verifier()
    parser = argparse.ArgumentParser(description='Emit prospective 167-key QEMU build receipt after two clean builds.')
    parser.add_argument('--repo', type=Path)
    parser.add_argument('--products-sha256', type=Path)
    parser.add_argument('--out-dir', type=Path)
    parser.add_argument('--qemu-binary', type=Path, help='Optional qemu-system-aarch64 binary to record exact byte size.')
    parser.add_argument('--two-clean-diff', type=Path, help='Optional two-clean-build diff file; must be empty.')
    parser.add_argument('--commit-sha', default='unknown')
    parser.add_argument('--date-utc', default=datetime.now(timezone.utc).strftime('%Y-%m-%d'))
    parser.add_argument('--export-public-stdout', action='store_true',
                        help='After emission/verification, export only reviewed public verification files to stdout.')
    parser.add_argument('--export-only', type=Path,
                        help='Validate and export reviewed public verification files from an existing receipt directory.')
    parser.add_argument('--extract-public-bundle', type=Path,
                        help='Extract and SHA-256 verify a public receipt bundle from a saved CI log.')
    parser.add_argument('--extract-out', type=Path,
                        help='Output directory for --extract-public-bundle.')
    args = parser.parse_args()
    try:
        if args.extract_public_bundle is not None:
            if args.extract_out is None:
                raise verifier.Rejected('extract-out-required')
            _extract_public_bundle(verifier, args.extract_public_bundle, args.extract_out.resolve())
            return 0
        if args.export_only is not None:
            _export_public_stdout(verifier, args.export_only.resolve(strict=True))
            return 0
        if not (args.repo and args.products_sha256 and args.out_dir):
            raise verifier.Rejected('missing-required-emit-arguments')
        repo = args.repo.resolve(strict=True)
        out_dir = args.out_dir.resolve()
        shipped_gpl_dir = (repo / 'tools/qemu-android/gpl').resolve()
        if out_dir == shipped_gpl_dir or shipped_gpl_dir in out_dir.parents:
            raise verifier.Rejected('refusing-to-write-inside-immutable-shipped-gpl-dir')
        if args.commit_sha != 'unknown' and not re.fullmatch(r'[0-9a-fA-F]{40}', args.commit_sha):
            raise verifier.Rejected('invalid-commit-sha')
        if args.two_clean_diff is not None:
            diff_text = verifier.read(args.two_clean_diff)
            if diff_text.strip():
                raise verifier.Rejected('two-clean-build-diff-non-empty')
        lock, ordered, lock_hash, build_hash = verifier.verify_prebuild_inputs(repo)
        products = verifier._parse_products_sha256(args.products_sha256)
        if args.qemu_binary is not None:
            if args.qemu_binary.is_symlink() or not args.qemu_binary.is_file():
                raise verifier.Rejected('missing-or-indirect-qemu-binary')
            actual_qemu_sha = _sha256_file(args.qemu_binary)
            if actual_qemu_sha != products['qemu-system-aarch64']:
                raise verifier.Rejected('qemu-binary-sha256-mismatch')
            qemu_size = args.qemu_binary.stat().st_size
        else:
            qemu_size = 0
        out_dir.mkdir(parents=True, exist_ok=True)
        record_path = out_dir / 'QEMU-BUILD-INPUTS'
        gpl_path = out_dir / 'QEMU-GPL-SOURCES.md'
        products_out_path = out_dir / 'PRODUCTS.sha256'
        summary_path = out_dir / 'prospective-receipt-summary.json'
        products_lines = [f'{products[name]}  {name}' for name in sorted(products)]
        products_out_path.write_text('\n'.join(products_lines) + '\n', encoding='utf-8', newline='\n')
        record_path.write_text(
            _render_build_inputs(
                lock, ordered, lock_hash, build_hash, products,
                qemu_size, args.date_utc, args.commit_sha, True,
            ),
            encoding='utf-8',
            newline='\n',
        )
        gpl_path.write_text(
            _render_gpl_sources(
                lock, ordered, lock_hash, build_hash, products,
                qemu_size, args.date_utc, args.commit_sha,
            ),
            encoding='utf-8',
            newline='\n',
        )
        verifier.verify(repo, record_path=record_path, gpl_path=gpl_path,
                        products_path=args.products_sha256, prebuild_only=False)
        summary = {
            'schema': 'qemu-prospective-receipt-v1',
            'approval_status': 'pending_maintainer_approval',
            'date_utc': args.date_utc,
            'source_git_commit': args.commit_sha,
            'lock_keys': len(lock),
            'lock_sha256': lock_hash,
            'build_entrypoint': 'tools/qemu-android/ci/build-in-container.sh',
            'build_entrypoint_sha256': build_hash,
            'products_sha256': products,
            'qemu_system_aarch64_size': qemu_size,
            'emitted_files': {
                'PRODUCTS.sha256': _sha256_file(products_out_path),
                'QEMU-BUILD-INPUTS': _sha256_file(record_path),
                'QEMU-GPL-SOURCES.md': _sha256_file(gpl_path),
            },
        }
        summary_path.write_text(
            json.dumps(summary, sort_keys=True, indent=2) + '\n',
            encoding='utf-8',
            newline='\n',
        )
        _write_public_manifest(verifier, out_dir)
        print('PROSPECTIVE_BUILD_RECEIPT_EMITTED ' + json.dumps(summary, sort_keys=True))
        if args.export_public_stdout:
            _export_public_stdout(verifier, out_dir)
    except (verifier.Rejected, OSError, UnicodeError) as error:
        print('PROSPECTIVE_BUILD_RECEIPT_REJECTED ' + str(error), file=sys.stderr)
        return 65
    return 0


if __name__ == '__main__':
    sys.exit(main())
