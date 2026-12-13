#!/usr/bin/env python3
"""Ticket 26 APK post-build record (policy section 3 output-side keys).

Two fail-closed phases with a fixed order:
  1. emit    -- read an ACTUAL APK (zip) plus the build-time lock that was
               verified before the build, and derive a post-build record from
               the real bytes: output path/size/sha256, ABI layout, every
               packaged ELF's DT_NEEDED closure, observed packaging mode, and
               the runtime-artifacts manifest entries.
  2. verify  -- compare that record against separately approved expectations.
               A missing expected value, a digest mismatch, path drift, an
               unexpected/missing native entry, a DT_NEEDED mismatch, or an
               incomplete record/manifest is a rejection (RC 65), never an
               inference. A historical APK digest is never accepted as the
               expectation for a future build; expectations are a separate
               approved input.

This module records and verifies; it does not run builds, sign, or modify any
packaging identity. Lock/APK identity changes still follow policy section 7.
"""
import argparse
import hashlib
import io
import json
import posixpath
import re
import sys
import zipfile

SCHEMA = 'apk-postbuild-v1'
HEX64_RE = re.compile(r'^[0-9a-f]{64}$')
PLACEHOLDER_TOKENS = {'TBD', 'PENDING', 'UNAPPROVED', 'TODO', 'PLACEHOLDER'}
SIGNING_IDENTITY_KINDS = ('pinned-baseline', 'ephemeral-debug')
RAW_RECORD_ONLY_KEYS = ('apk_sha256', 'native_entries', 'prebuild_lock_sha256',
                        'manifest_entries', 'dt_needed_closure')
RECORD_KEYS = ('schema_version', 'apk_output_path', 'apk_bytes', 'apk_sha256',
               'prebuild_lock_path', 'prebuild_lock_sha256', 'lock_pins',
               'abi', 'native_entries', 'packaging_mode_observed',
               'manifest_name', 'manifest_entries')
BIONIC_PLACEHOLDER_NOTE = 'unpackaged DT_NEEDED must be allowed by approved expectations'


class Rejected(ValueError):
    pass


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def read_unique_json(raw):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise Rejected('duplicate-json-field')
            result[key] = value
        return result
    return json.loads(raw.decode('utf-8'), object_pairs_hook=unique)


def check_zip_names(names):
    seen = set()
    for name in names:
        if name in seen:
            raise Rejected('duplicate-zip-member')
        seen.add(name)
    manifests = seen.intersection(('runtime-artifacts-v1.sha256', 'assets/runtime-artifacts-v1.sha256'))
    if not manifests:
        raise Rejected('runtime-artifacts-manifest-missing')
    if len(manifests) != 1:
        raise Rejected('ambiguous-runtime-artifacts-manifest')


def manifest_member(names, target, manifest_name, seen):
    matches = [name for name in (target, 'assets/' + target) if name in names]
    if manifest_name in matches:
        raise Rejected('manifest-self-referencing')
    if not matches:
        raise Rejected('manifest-member-missing:' + target)
    if len(matches) != 1 or matches[0] in seen:
        raise Rejected('ambiguous-manifest-member')
    seen.add(matches[0])
    return matches[0]


def native_by_path(entries):
    result = {}
    for entry in entries:
        if entry['path'] in result:
            raise Rejected('duplicate-native-path')
        result[entry['path']] = entry
    return result


def parse_elf64(data):
    """Minimal ELF64 little-endian reader: class/machine/type + DT_NEEDED."""
    if len(data) < 64 or data[:4] != b'\x7fELF':
        raise Rejected('not-elf')
    if data[4] != 2:
        raise Rejected('elf-not-64bit')
    if data[5] != 1:
        raise Rejected('elf-not-little-endian')
    e_type = int.from_bytes(data[16:18], 'little')
    e_machine = int.from_bytes(data[18:20], 'little')
    e_shoff = int.from_bytes(data[40:48], 'little')
    e_shentsize = int.from_bytes(data[58:60], 'little')
    e_shnum = int.from_bytes(data[60:62], 'little')
    if e_shoff == 0 or e_shnum == 0 or e_shentsize != 64:
        raise Rejected('elf-sections-missing')
    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * 64
        if off + 64 > len(data):
            raise Rejected('elf-section-table-truncated')
        sections.append({
            'type': int.from_bytes(data[off + 4:off + 8], 'little'),
            'offset': int.from_bytes(data[off + 24:off + 32], 'little'),
            'size': int.from_bytes(data[off + 32:off + 40], 'little'),
            'link': int.from_bytes(data[off + 40:off + 44], 'little'),
        })
    dynamic = [s for s in sections if s['type'] == 6]
    if not dynamic:
        raise Rejected('elf-dynamic-section-missing')
    dyn = dynamic[0]
    if not 0 <= dyn['link'] < len(sections):
        raise Rejected('elf-dynamic-strtab-missing')
    strsec = sections[dyn['link']]
    strtab = data[strsec['offset']:strsec['offset'] + strsec['size']]
    needed = []
    for off in range(dyn['offset'], dyn['offset'] + dyn['size'], 16):
        if off + 16 > len(data):
            raise Rejected('elf-dynamic-truncated')
        tag = int.from_bytes(data[off:off + 8], 'little')
        if tag == 0:
            break
        if tag == 1:
            val = int.from_bytes(data[off + 8:off + 16], 'little')
            end = strtab.find(b'\x00', val)
            if end < 0:
                raise Rejected('elf-dt-needed-unterminated')
            needed.append(strtab[val:end].decode('ascii', 'strict'))
    return {'etype': {2: 'ET_EXEC', 3: 'ET_DYN'}.get(e_type, 'ET_OTHER'),
            'machine': {183: 'AArch64'}.get(e_machine, 'EM_%d' % e_machine),
            'dt_needed': needed}


def read_lock_pins(text):
    pins = {}
    for line in text.splitlines():
        if not line or line.startswith('#'):
            continue
        if '=' not in line:
            raise Rejected('invalid-lock-line')
        key, value = line.split('=', 1)
        if key in pins:
            raise Rejected('duplicate-lock-key:' + key)
        pins[key] = value
    for key in ('apk_abi', 'apk_entry', 'apk_packaging_mode', 'runtime_data'):
        if key not in pins:
            raise Rejected('lock-missing-key:' + key)
    return pins


def _validate_hex64(value, reason):
    if not isinstance(value, str):
        raise Rejected(reason)
    upper = value.strip().upper()
    if upper in PLACEHOLDER_TOKENS or upper.startswith('<'):
        raise Rejected('unapproved-or-placeholder:' + reason)
    if not HEX64_RE.fullmatch(value):
        raise Rejected('invalid-sha256:' + reason)
    return value


def emit(apk_path, lock_path, signing_cert_sha256=None, signature_verified=None,
         signing_identity_kind=None, source_commit=None):
    import os
    if os.path.islink(apk_path) or not os.path.isfile(apk_path):
        raise Rejected('missing-or-indirect-apk:' + apk_path)
    if os.path.islink(lock_path) or not os.path.isfile(lock_path):
        raise Rejected('missing-or-indirect-lock:' + lock_path)
    if signing_cert_sha256 is not None:
        signing_cert_sha256 = _validate_hex64(signing_cert_sha256.lower(), 'signing_cert_sha256')
    if signing_identity_kind is not None and signing_identity_kind not in SIGNING_IDENTITY_KINDS:
        raise Rejected('invalid-signing-identity-kind:' + str(signing_identity_kind))
    with open(lock_path, 'rb') as lock:
        lock_bytes = lock.read()
    pins = read_lock_pins(lock_bytes.decode('utf-8'))
    with open(apk_path, 'rb') as f:
        apk_bytes = f.read()
    record = {
        'schema_version': SCHEMA,
        'apk_output_path': apk_path.replace('\\', '/'),
        'apk_bytes': len(apk_bytes),
        'apk_sha256': sha256_bytes(apk_bytes),
        'prebuild_lock_path': lock_path.replace('\\', '/'),
        'prebuild_lock_sha256': sha256_bytes(lock_bytes),
        'lock_pins': {k: pins[k] for k in
                      ('apk_abi', 'apk_entry', 'apk_packaging_mode', 'runtime_data')},
    }
    if source_commit is not None:
        record['source_commit'] = check_source_commit(source_commit, 'record-commit-invalid')
    if signing_cert_sha256 is not None:
        record['signing_cert_sha256'] = signing_cert_sha256
    if signature_verified is not None:
        record['signature_verified'] = bool(signature_verified)
    if signing_identity_kind is not None:
        record['signing_identity_kind'] = signing_identity_kind
    entries = {}
    manifest_name = None
    manifest_lines = []
    # Hashing and ZIP/ELF parsing share exactly the same immutable measured bytes.
    # The external signing verifier must also be bound to this digest before release.
    with zipfile.ZipFile(io.BytesIO(apk_bytes)) as z:
        infos = z.infolist()
        check_zip_names(info.filename for info in infos)
        for info in infos:
            name = info.filename
            if name.endswith('/'):
                continue
            data = z.read(info)
            if name in ('runtime-artifacts-v1.sha256', 'assets/runtime-artifacts-v1.sha256'):
                manifest_name = name
                for line in data.decode('utf-8').splitlines():
                    if line.strip():
                        digest, _, target = line.partition('  ')
                        manifest_lines.append({'sha256': digest,
                                               'name': target.strip()})
            if name.startswith('lib/') and name.endswith('.so'):
                if posixpath.dirname(name) != 'lib/' + pins['apk_abi']:
                    raise Rejected('native-entry-outside-locked-abi:' + name)
                elf = parse_elf64(data)
                if elf['machine'] != 'AArch64':
                    raise Rejected('native-entry-not-AArch64:' + name)
                entries[name] = {
                    'path': name,
                    'bytes': len(data),
                    'sha256': sha256_bytes(data),
                    'stored': info.compress_type == zipfile.ZIP_STORED,
                    'elf': elf,
                }
        if not entries:
            raise Rejected('no-native-entries')
        entry = entries.get(pins['apk_entry'])
        if entry is None:
            raise Rejected('locked-apk-entry-missing:' + pins['apk_entry'])
        packaged_names = {posixpath.basename(p) for p in entries}
        needed_union = sorted({n for e in entries.values()
                               for n in e['elf']['dt_needed']})
        unresolved = [n for n in needed_union if n not in packaged_names]
        record['abi'] = pins['apk_abi']
        record['native_entries'] = [entries[k] for k in sorted(entries)]
        record['dt_needed_closure'] = {
            'needed': needed_union,
            'packaged': sorted(packaged_names),
            'unpackaged': unresolved,
        }
        if all(e['stored'] for e in entries.values()):
            record['packaging_mode_observed'] = 'extractNativeLibs:false'
        elif not any(e['stored'] for e in entries.values()):
            record['packaging_mode_observed'] = 'extractNativeLibs:true'
        else:
            raise Rejected('mixed-native-entry-storage')
        record['manifest_name'] = manifest_name
        namelist = set(z.namelist())
        seen_members = set()
        for row in manifest_lines:
            target_name = row['name']
            member = z.read(manifest_member(namelist, target_name, manifest_name, seen_members))
            if sha256_bytes(member) != row['sha256']:
                raise Rejected('manifest-entry-digest-mismatch:' + target_name)
        record['manifest_entries'] = manifest_lines
    if manifest_name is None:
        raise Rejected('runtime-artifacts-manifest-missing')
    return record


def require(mapping, key, why):
    if key not in mapping or mapping[key] in (None, '', [], {}):
        raise Rejected(why + ':' + key)
    return mapping[key]


def check_source_commit(value, code):
    if not isinstance(value, str) or not re.fullmatch(r'[0-9a-f]{40}', value):
        raise Rejected(code)
    return value


def check_record_fields(record):
    """Only recognized metadata can enter the pinned gate; never echo field values."""
    def fields(obj, allowed):
        if not isinstance(obj, dict) or obj.keys() - set(allowed):
            raise Rejected('unexpected-record-field')

    fields(record, (*RECORD_KEYS, 'dt_needed_closure', 'signature_verified',
                    'signing_cert_sha256', 'signing_identity_kind', 'source_commit'))
    fields(record['lock_pins'], ('apk_abi', 'apk_entry', 'apk_packaging_mode', 'runtime_data'))
    fields(record['dt_needed_closure'], ('packaged', 'unpackaged', 'needed'))
    for entry in record['native_entries']:
        fields(entry, ('path', 'bytes', 'sha256', 'stored', 'elf'))
        fields(entry['elf'], ('etype', 'machine', 'dt_needed'))
    for entry in record['manifest_entries']:
        fields(entry, ('name', 'sha256'))


def check_approval_binding(record, candidate_commit, approved_policy_binding, policy_digest):
    """The caller supplies the trigger and a holder-controlled, out-of-band approval pair.

    Identical strings do not authenticate a source. Never derive the approval pair
    from this checkout, this job's receipt, or a policy calculated on the fly.
    """
    check_source_commit(candidate_commit, 'candidate-commit-invalid')
    checkout = check_source_commit(record.get('source_commit'), 'record-commit-invalid')
    if checkout != candidate_commit:
        raise Rejected('record-candidate-mismatch')
    if not isinstance(approved_policy_binding, str) or not re.fullmatch(
            r'[0-9a-f]{40}:[0-9a-f]{64}', approved_policy_binding):
        raise Rejected('approval-binding-invalid')
    approved_candidate, digest = approved_policy_binding.split(':')
    if approved_candidate != candidate_commit:
        raise Rejected('approval-candidate-mismatch')
    if digest != policy_digest:
        raise Rejected('approval-policy-digest-mismatch')


def verify(record, expectations, require_lock_sha256=False, require_signing_baseline=False,
           *, candidate_commit=None, approved_policy_binding=None, policy_digest=None):
    if any(k in expectations for k in RAW_RECORD_ONLY_KEYS):
        raise Rejected('expectations-must-be-independent-not-raw-record')
    enforce_signing_baseline = bool(
        require_signing_baseline or expectations.get('require_pinned_signing_baseline')
    )
    if enforce_signing_baseline:
        if expectations.get('approval_status') != 'approved':
            raise Rejected('expectations-not-approved')
    elif 'approval_status' in expectations and expectations['approval_status'] != 'approved':
        raise Rejected('expectations-not-approved')
    if require(record, 'schema_version', 'record-incomplete') != SCHEMA:
        raise Rejected('record-schema-unknown')
    if expectations.get('schema_version') not in (None, SCHEMA):
        raise Rejected('expectations-schema-unknown')
    for key in RECORD_KEYS:
        if key != 'schema_version':
            require(record, key, 'record-incomplete')
    scalar_keys = ('expected_apk_output_path', 'expected_apk_sha256',
                   'expected_abi', 'expected_apk_entry',
                   'expected_packaging_mode', 'expected_manifest_name')
    list_keys = ('expected_native_entries', 'expected_manifest_entries',
                 'allowed_unpackaged_dt_needed')
    for key in scalar_keys:
        require(expectations, key, 'missing-expected-value')
    for key in list_keys:
        if key not in expectations:
            raise Rejected('missing-expected-value:' + key)
    expected_apk_sha = _validate_hex64(expectations['expected_apk_sha256'], 'expected_apk_sha256')
    if enforce_signing_baseline or require_lock_sha256 or 'expected_prebuild_lock_sha256' in expectations:
        expected_lock_sha = _validate_hex64(
            require(expectations, 'expected_prebuild_lock_sha256', 'missing-expected-value'),
            'expected_prebuild_lock_sha256',
        )
        if record['prebuild_lock_sha256'] != expected_lock_sha:
            raise Rejected('prebuild-lock-sha256-mismatch')
    if record['apk_output_path'] != expectations['expected_apk_output_path']:
        raise Rejected('apk-path-drift')
    if record['apk_sha256'] != expected_apk_sha:
        raise Rejected('apk-sha256-mismatch')
    if 'expected_apk_bytes' in expectations and record['apk_bytes'] != expectations['expected_apk_bytes']:
        raise Rejected('apk-bytes-mismatch')
    if record['abi'] != expectations['expected_abi']:
        raise Rejected('abi-mismatch')
    if record['lock_pins'].get('apk_entry') != expectations['expected_apk_entry']:
        raise Rejected('apk-entry-mismatch')
    if record['packaging_mode_observed'] != expectations['expected_packaging_mode']:
        raise Rejected('packaging-mode-mismatch')
    if enforce_signing_baseline or expectations.get('require_signature_verified') or 'expected_signing_cert_sha256' in expectations:
        if record.get('signature_verified') is not True:
            raise Rejected('apk-signature-not-verified')
    if enforce_signing_baseline:
        if expectations.get('require_signature_verified') is not True:
            raise Rejected('missing-expected-value:require_signature_verified')
        if record.get('signing_identity_kind') == 'ephemeral-debug':
            raise Rejected('ephemeral-debug-signing-not-pinned-baseline')
        if record.get('signing_identity_kind') != 'pinned-baseline':
            raise Rejected('signing-identity-kind-not-pinned-baseline')
        expected_cert = _validate_hex64(
            require(expectations, 'expected_signing_cert_sha256', 'missing-expected-value').lower(),
            'expected_signing_cert_sha256',
        )
        actual_cert = record.get('signing_cert_sha256')
        if not actual_cert or actual_cert.lower() != expected_cert:
            raise Rejected('signing-cert-sha256-mismatch')
    elif 'expected_signing_cert_sha256' in expectations:
        if record.get('signing_identity_kind') == 'ephemeral-debug':
            raise Rejected('ephemeral-debug-signing-not-pinned-baseline')
        expected_cert = _validate_hex64(
            expectations['expected_signing_cert_sha256'].lower(),
            'expected_signing_cert_sha256',
        )
        actual_cert = record.get('signing_cert_sha256')
        if not actual_cert or actual_cert.lower() != expected_cert:
            raise Rejected('signing-cert-sha256-mismatch')
    expected_entries = native_by_path(expectations['expected_native_entries'])
    actual_entries = native_by_path(record['native_entries'])
    if expectations['expected_apk_entry'] not in actual_entries:
        raise Rejected('apk-entry-mismatch')
    for path in sorted(set(expected_entries) - set(actual_entries)):
        raise Rejected('expected-native-entry-missing:' + path)
    for path in sorted(set(actual_entries) - set(expected_entries)):
        raise Rejected('unexpected-native-entry:' + path)
    for path, expected in sorted(expected_entries.items()):
        actual = actual_entries[path]
        expected_entry_sha = _validate_hex64(expected['sha256'], 'expected_native_entry:' + path)
        if actual['sha256'] != expected_entry_sha:
            raise Rejected('native-entry-sha256-mismatch:' + path)
        require(expected, 'dt_needed', 'missing-expected-value')
        if sorted(actual['elf']['dt_needed']) != sorted(expected['dt_needed']):
            raise Rejected('dt-needed-mismatch:' + path)
    allowed = set(expectations['allowed_unpackaged_dt_needed'])
    extra = [n for n in record['dt_needed_closure']['unpackaged']
             if n not in allowed]
    if extra:
        raise Rejected('dt-needed-unresolved:' + ','.join(sorted(extra)))
    if record['manifest_name'] != expectations['expected_manifest_name']:
        raise Rejected('manifest-name-mismatch')
    expected_manifest = expectations['expected_manifest_entries']
    if len(record['manifest_entries']) != len(expected_manifest):
        raise Rejected('manifest-entry-count-mismatch')
    expected_by_name = {}
    for entry in expected_manifest:
        name = require(entry, 'name', 'missing-expected-value')
        digest = _validate_hex64(require(entry, 'sha256', 'missing-expected-value'), 'manifest:' + name)
        if name in expected_by_name:
            raise Rejected('duplicate-expected-manifest-entry:' + name)
        expected_by_name[name] = digest
    actual_by_name = {}
    for entry in record['manifest_entries']:
        name = require(entry, 'name', 'record-incomplete')
        digest = _validate_hex64(require(entry, 'sha256', 'record-incomplete'), 'record-manifest:' + name)
        if name in actual_by_name:
            raise Rejected('duplicate-record-manifest-entry:' + name)
        actual_by_name[name] = digest
    if sorted(expected_by_name) != sorted(actual_by_name):
        raise Rejected('manifest-entry-set-mismatch')
    for name, expected_digest in sorted(expected_by_name.items()):
        if actual_by_name[name] != expected_digest:
            raise Rejected('manifest-entry-sha256-mismatch:' + name)
    if enforce_signing_baseline:
        check_approval_binding(record, candidate_commit, approved_policy_binding, policy_digest)
        check_record_fields(record)
        # Production identity uses repo-relative paths; workstation paths belong in neither policy nor receipt.
        if record['prebuild_lock_path'] != 'tools/qemu-android/qemu-jni.lock':
            raise Rejected('invalid-public-artifact-path')
        parts = record['apk_output_path'].split('/')
        if any(not re.fullmatch(r'[A-Za-z0-9_-][A-Za-z0-9_.-]*', part) for part in parts):
            raise Rejected('invalid-public-artifact-path')
    return True


def main():
    parser = argparse.ArgumentParser(
        description='Emit a post-build APK record from actual bytes, or verify it '
                    'against approved expectations (fail closed, RC 65).')
    sub = parser.add_subparsers(dest='command', required=True)
    p_emit = sub.add_parser('emit')
    p_emit.add_argument('--source-commit', help='measured full checkout commit')
    p_emit.add_argument('--apk', required=True)
    p_emit.add_argument('--lock', required=True)
    p_emit.add_argument('--out', required=True)
    p_emit.add_argument('--signing-cert-sha256', default=None)
    p_emit.add_argument('--signature-verified', choices=('true', 'false'), default=None)
    p_emit.add_argument('--signing-identity-kind', choices=SIGNING_IDENTITY_KINDS, default=None)
    p_verify = sub.add_parser('verify')
    p_verify.add_argument('--candidate-commit', help='full candidate commit from the trusted trigger')
    p_verify.add_argument('--approved-policy-binding',
                          help='out-of-band holder-approved candidate-commit:policy-file-sha256')
    p_verify.add_argument('--record', required=True)
    p_verify.add_argument('--expectations', required=True)
    p_verify.add_argument('--require-lock-sha256', action='store_true')
    p_verify.add_argument('--require-signing-baseline', action='store_true')
    for subparser in (p_emit, p_verify):
        subparser.add_argument('--public-errors', action='store_true',
                               help='log fixed reason codes only; omit paths and raw input values')
    args = parser.parse_args()
    try:
        if args.command == 'emit':
            sig_verified = None if args.signature_verified is None else (args.signature_verified == 'true')
            record = emit(args.apk, args.lock,
                          signing_cert_sha256=args.signing_cert_sha256,
                          signature_verified=sig_verified,
                          signing_identity_kind=args.signing_identity_kind, source_commit=args.source_commit)
            with open(args.out, 'w', encoding='utf-8', newline='\n') as f:
                json.dump(record, f, sort_keys=True, indent=1)
                f.write('\n')
            print('APK_POSTBUILD_RECORD_EMITTED apk_sha256=%s native_entries=%d'
                  % (record['apk_sha256'], len(record['native_entries'])))
        else:
            with open(args.record, 'rb') as f:
                record = read_unique_json(f.read())
            with open(args.expectations, 'rb') as f:
                policy_bytes = f.read()
            expectations = read_unique_json(policy_bytes)
            verify(record, expectations,
                   require_lock_sha256=args.require_lock_sha256,
                   require_signing_baseline=args.require_signing_baseline,
                   candidate_commit=args.candidate_commit,
                   approved_policy_binding=args.approved_policy_binding,
                   policy_digest=sha256_bytes(policy_bytes))
            if args.require_signing_baseline or expectations.get('require_pinned_signing_baseline'):
                print('PINNED_COMPARISON_MATCHED not-release-signoff')
            else:
                print('APK_POSTBUILD_RECORD_COMPARED not-release-signoff')
    except (TypeError, AttributeError):
        print('APK_POSTBUILD_REJECTED invalid-field-type', file=sys.stderr)
        return 65
    except (Rejected, OSError, UnicodeError, zipfile.BadZipFile,
            KeyError, ValueError) as error:
        if args.public_errors:
            # Every public token is a literal. Other errors are deliberately generic.
            reason = str(error).partition(':')[0] if isinstance(error, Rejected) else ''
            safe = {'expectations-not-approved', 'candidate-commit-invalid', 'record-commit-invalid',
                    'record-candidate-mismatch', 'approval-binding-invalid', 'approval-candidate-mismatch',
                    'approval-policy-digest-mismatch', 'unexpected-record-field', 'missing-expected-value',
                    'ephemeral-debug-signing-not-pinned-baseline', 'signing-identity-kind-not-pinned-baseline',
                    'signing-cert-sha256-mismatch', 'apk-signature-not-verified', 'apk-sha256-mismatch',
                    'record-incomplete', 'prebuild-lock-sha256-mismatch', 'invalid-sha256', 'invalid-public-artifact-path',
                    'duplicate-json-field', 'duplicate-zip-member', 'ambiguous-runtime-artifacts-manifest',
                    'ambiguous-manifest-member', 'runtime-artifacts-manifest-missing', 'duplicate-native-path'}
            detail = reason if reason in safe else 'invalid-postbuild-input'
        else:
            detail = str(error)
        print('APK_POSTBUILD_REJECTED ' + detail, file=sys.stderr)
        return 65
    return 0


if __name__ == '__main__':
    sys.exit(main())
