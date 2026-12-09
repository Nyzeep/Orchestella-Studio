#!/usr/bin/env python3
import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import sys


class Rejected(ValueError):
    pass


def read(path):
    if path.is_symlink() or not path.is_file():
        raise Rejected('missing-or-indirect-input:' + path.name)
    return path.read_text(encoding='utf-8')


def fields(text):
    result = {}
    for line in text.splitlines():
        if not line or line.startswith('#'):
            continue
        if '=' not in line:
            raise Rejected('invalid-record-line')
        key, value = line.split('=', 1)
        if key in result or not value:
            raise Rejected('duplicate-or-empty-key:' + key)
        result[key] = value
    return result


def required(values, key):
    if key not in values:
        raise Rejected('missing-key:' + key)
    return values[key]


def _extract_shell_var(build_text, name):
    matches = re.findall(
        r"^(?:export\s+)?" + re.escape(name) + r"=(?:'([^']*)'|\"([^\"]*)\"|([^\s#]+))",
        build_text,
        re.M,
    )
    if len(matches) != 1:
        raise Rejected('ambiguous-or-missing-build-pin:' + name)
    return next(v for v in matches[0] if v != '')


def _parse_products_sha256(products_path):
    text = read(products_path)
    products = {}
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        parts = line.split(None, 1)
        if len(parts) != 2 or not re.fullmatch(r'[0-9a-f]{64}', parts[0]):
            raise Rejected('invalid-products-sha256-line')
        name = parts[1].strip()
        if name in products:
            raise Rejected('duplicate-product-entry:' + name)
        products[name] = parts[0]
    for required_bin in ('qemu-system-aarch64', 'qemu-img', 'qemu-io'):
        if required_bin not in products:
            raise Rejected('missing-product-entry:' + required_bin)
    return products


def verify_prebuild_inputs(repository):
    tool = repository / 'tools/qemu-android'
    lock_path = tool / 'qemu-jni.lock'
    build_path = tool / 'ci/build-in-container.sh'
    lock_text, build_text = read(lock_path), read(build_path)
    lock = fields(lock_text)
    ordered = required(lock, 'configure_args').split(',')
    if len(ordered) != 9 or len(set(ordered)) != 9:
        raise Rejected('configure-arguments-incomplete')
    matches = re.findall(r'"\$src/qemu-11\.1\.1/configure"\s+(.*?)\s*\)\s*\|\|', build_text, re.S)
    if len(matches) != 1:
        raise Rejected('ambiguous-build-configure')
    actual = shlex.split(matches[0].replace('\\\n', ' '))
    if actual != ordered:
        raise Rejected('build-configure-drift')
    pin_checks = (
        ('SNAP', 'ubuntu_snapshot'),
        ('QEMU_ARCHIVE_SHA', 'qemu_archive_sha256'),
        ('DTC_ARCHIVE_SHA', 'dtc_git_archive_sha256'),
        ('STUB_SHA', 'android_shim_source_sha256'),
        ('SHIM_HDR_SHA', 'android_shim_header_sha256'),
        ('SOURCE_DATE_EPOCH', 'source_date_epoch'),
        ('PYTHONHASHSEED', 'python_hash_seed'),
    )
    for var_name, lock_key in pin_checks:
        if _extract_shell_var(build_text, var_name) != required(lock, lock_key):
            raise Rejected('build-pin-drift:' + lock_key)
    current_hash = hashlib.sha256(lock_path.read_bytes()).hexdigest()
    build_hash = hashlib.sha256(build_path.read_bytes()).hexdigest()
    return lock, ordered, current_hash, build_hash


def verify(repository, record_path=None, gpl_path=None, products_path=None, prebuild_only=False):
    lock, ordered, current_hash, build_hash = verify_prebuild_inputs(repository)
    if prebuild_only:
        print(json.dumps({
            'mode': 'prebuild-only',
            'lock_sha256': current_hash,
            'lock_keys': len(lock),
            'build_entrypoint': 'tools/qemu-android/ci/build-in-container.sh',
            'build_entrypoint_sha256': build_hash,
            'ordered_configure': ordered,
        }, sort_keys=True))
        print(f'PREBUILD_INPUTS_READY ordered_configure=9 lock_keys={len(lock)} lock_sha256={current_hash}')
        return
    tool = repository / 'tools/qemu-android'
    record_path = record_path or tool / 'gpl/QEMU-BUILD-INPUTS'
    gpl_path = gpl_path or tool / 'gpl/QEMU-GPL-SOURCES.md'
    record_text, gpl_text = read(record_path), read(gpl_path)
    record = fields(record_text)
    gpl_args = re.findall(r'^- Configure arguments: `([^`]+)`$', gpl_text, re.M)
    if len(gpl_args) != 1 or shlex.split(gpl_args[0]) != ordered:
        raise Rejected('gpl-configure-drift')
    reference = re.findall(r'\((\d+) keys,\s*\n# sha256 ([0-9a-f]{64})\)', record_text)
    if len(reference) != 1:
        raise Rejected('missing-or-ambiguous-lock-reference')
    count, historical_hash = reference[0]
    print(json.dumps({'lock_sha256': current_hash, 'lock_keys': len(lock),
                      'record_lock_sha256': historical_hash, 'record_lock_keys': int(count),
                      'record_date': required(record, 'date_utc'), 'ordered_configure': ordered}, sort_keys=True))
    if historical_hash != current_hash or int(count) != len(lock):
        raise Rejected('lock-reference-mismatch: historical record is not a current prebuild record')
    if required(record, 'configure_args').split(',') != ordered:
        raise Rejected('record-configure-drift')
    common = ('component_id', 'qemu_version', 'qemu_target_list', 'qemu_archive_url',
              'qemu_archive_sha256', 'qemu_signature_url', 'qemu_signer_fingerprint',
              'qemu_git_tag', 'qemu_git_commit', 'patches', 'builder_image',
              'builder_platform', 'ubuntu_snapshot', 'android_ndk_revision',
              'android_ndk_archive_url', 'android_ndk_metadata_sha1',
              'android_ndk_archive_sha256', 'android_api_level', 'source_date_epoch',
              'python_hash_seed', 'build_network_policy', 'meson_tool_member',
              'meson_tool_sha256', 'apk_abi', 'apk_entry', 'apk_packaging_mode', 'runtime_data')
    for key in common:
        if required(lock, key) != required(record, key):
            raise Rejected('record-identity-drift:' + key)
    for key, value in record.items():
        if key in lock and key != 'configure_args' and value != lock[key]:
            raise Rejected('record-identity-drift:' + key)
    for key in ('qemu_archive_url', 'qemu_archive_sha256', 'qemu_signature_url',
                'qemu_signer_fingerprint', 'qemu_git_tag', 'qemu_git_commit',
                'builder_image', 'ubuntu_snapshot', 'android_ndk_revision',
                'android_ndk_metadata_sha1', 'android_ndk_archive_sha256'):
        if lock[key] not in gpl_text:
            raise Rejected('gpl-identity-missing:' + key)
    entry = required(record, 'build_entrypoint')
    if entry != 'tools/qemu-android/ci/build-in-container.sh':
        raise Rejected('historical-build-entrypoint: current build needs its own execution record')
    if required(record, 'build_entrypoint_sha256') != build_hash:
        raise Rejected('build-entrypoint-hash-mismatch')
    if entry not in gpl_text or build_hash not in gpl_text:
        raise Rejected('gpl-entrypoint-mismatch')
    if products_path is not None:
        products = _parse_products_sha256(products_path)
        product_map = (
            ('qemu-system-aarch64', 'qemu_system_aarch64_sha256'),
            ('qemu-img', 'qemu_img_sha256'),
            ('qemu-io', 'qemu_io_sha256'),
        )
        for bin_name, record_key in product_map:
            expected_digest = products[bin_name]
            if required(record, record_key) != expected_digest:
                raise Rejected('product-digest-mismatch:' + bin_name)
            if expected_digest not in gpl_text:
                raise Rejected('gpl-product-digest-missing:' + bin_name)
    print('BUILD_RECORD_READY ordered_configure=9 current_lock_reference=verified')


def main():
    parser = argparse.ArgumentParser(description='Fail closed before using a current build-input record; historical records remain immutable.')
    parser.add_argument('--repo', type=Path, default=Path(__file__).resolve().parents[3])
    parser.add_argument('--prebuild-only', action='store_true',
                        help='Verify only current lock and build-in-container.sh prebuild input alignment; does not accept historical shipped records.')
    parser.add_argument('--record', type=Path, help='Explicit prospective build record; never overwrites the shipped record.')
    parser.add_argument('--gpl', type=Path, help='Explicit prospective GPL source record matched to the build record.')
    parser.add_argument('--products-sha256', type=Path, help='Actual PRODUCTS.sha256 manifest from two identical clean builds to bind against the receipt.')
    args = parser.parse_args()
    try:
        if args.prebuild_only and (args.record or args.gpl or args.products_sha256):
            raise Rejected('prebuild-only-incompatible-with-record-args')
        if bool(args.record) != bool(args.gpl):
            raise Rejected('prospective-record-and-gpl-must-be-paired')
        verify(
            args.repo.resolve(strict=True),
            args.record,
            args.gpl,
            products_path=args.products_sha256,
            prebuild_only=args.prebuild_only,
        )
    except (Rejected, OSError, UnicodeError) as error:
        print('BUILD_RECORD_REJECTED ' + str(error), file=sys.stderr)
        return 65
    return 0


if __name__ == '__main__':
    sys.exit(main())
