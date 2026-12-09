#!/usr/bin/env bash
# Install the interpreter needed by prebuild verification and NDK extraction.
# Run only inside the digest-pinned, disposable amd64 builder container.
set -euo pipefail

tool="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
lock="$tool/qemu-jni.lock"
bash "$tool/scripts/verify-qemu-jni-lock.sh" "$lock"

value() {
  sed -n "s/^$1=//p" "$lock"
}

[[ "$(id -u)" == 0 && "$(dpkg --print-architecture)" == amd64 ]]
snapshot="$(value ubuntu_snapshot)"
version="$(value hostpkg_python3_version)"
size="$(value hostpkg_python3_size)"
sha="$(value hostpkg_python3_sha256)"
file="$(value hostpkg_python3_file)"

work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
chmod 0755 "$work"
mkdir -p "$work/archives"
printf 'Types: deb\nURIs: %s\nSuites: noble noble-updates noble-security\nComponents: main\nArchitectures: amd64\nSigned-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n' \
  "$snapshot" > "$work/ubuntu.sources"

# APT verifies the archived Release signatures and resolves dependencies there.
apt_options=(-o "Dir::Etc::sourcelist=$work/ubuntu.sources" -o 'Dir::Etc::sourceparts=-'
  -o "Dir::Cache::archives=$work/archives"
  -o Acquire::Check-Valid-Until=false -o Acquire::https::AllowRedirect=false
  -o APT::Update::Error-Mode=any)
apt-get "${apt_options[@]}" update
apt-get "${apt_options[@]}" install --download-only --yes --no-install-recommends "python3=$version"
deb="$work/archives/${file##*/}"
[[ "$(stat -c '%s' "$deb")" == "$size" ]]
printf '%s  %s\n' "$sha" "$deb" | sha256sum --check --status
printf 'QEMU_BUILDER_PYTHON_PACKAGE_OK version=%s sha256=%s\n' "$version" "$sha"
DEBIAN_FRONTEND=noninteractive apt-get "${apt_options[@]}" install --no-download --yes \
  --no-install-recommends "python3=$version"
[[ "$(dpkg-query -W -f='${Version}' python3)" == "$version" ]]
dpkg-query -W -f='${binary:Package}=${Version}\n' python3 python3-minimal python3.12 python3.12-minimal \
  libpython3-stdlib libpython3.12-minimal libpython3.12-stdlib media-types
python3 -c 'import zipfile; print("QEMU_BUILDER_PYTHON_READY")'
