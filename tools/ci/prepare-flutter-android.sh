#!/usr/bin/env bash
set -euo pipefail

# Produce the local Maven artifacts that the host Android Gradle project consumes.
if [[ $# -lt 1 || $# -gt 2 || ( $# -eq 2 && $2 != --verify ) ]]; then
  printf 'usage: %s {debug|debug-and-release} [--verify]\n' "$0" >&2
  exit 2
fi
case "$1" in
  debug) release_args=(--no-release) ;;
  debug-and-release) release_args=(--release) ;;
  *) printf 'unknown Flutter build mode: %s\n' "$1" >&2; exit 2 ;;
esac

if [[ "$(uname -sm)" != 'Linux x86_64' ]]; then
  printf 'The Flutter CI SDK pin applies to Linux x86_64.\n' >&2
  exit 2
fi

repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)"
work_dir="$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/orchestella-flutter.XXXXXXXX")"
trap 'rm -rf -- "$work_dir"' EXIT
version=3.50.2
# Linux x64 stable, from flutter_infra_release/releases/releases_linux.json.
archive_sha256=7a625ddf6a3370342e36e9a8b81092150f02455457ba81a17286e1ad0fd71462
archive="flutter_linux_${version}-stable.tar.xz"
url="https://storage.googleapis.com/flutter_infra_release/releases/stable/linux/$archive"
curl --proto '=https' --proto-redir '=https' --fail --silent --show-error --location \
  --retry 4 --retry-all-errors --connect-timeout 20 --speed-limit 32768 --speed-time 60 \
  --output "$work_dir/$archive" "$url"
(
  cd "$work_dir"
  printf '%s  %s\n' "$archive_sha256" "$archive" | sha256sum --check --strict
  tar --no-same-owner -xJf "$archive"
  rm -- "$archive"
)

export FLUTTER_SUPPRESS_ANALYTICS=true
export FLUTTER_ROOT="$work_dir/flutter"
flutter="$work_dir/flutter/bin/flutter"
cd "$repo_root/orchestella_flutter"
"$flutter" pub get --enforce-lockfile
if [[ "${2:-}" == --verify ]]; then
  if [[ ! -f /usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc ]] && command -v sudo >/dev/null 2>&1 && command -v apt-get >/dev/null 2>&1; then
    sudo apt-get update -qq
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends fonts-noto-cjk
  fi
  "$flutter" analyze --no-pub
  "$flutter" test --no-pub
fi

# Match the Android SDK and NDK pin used by tools/flutter/build_flutter_aar.ps1.
generated_gradle=.android/Flutter/build.gradle
sed -i -E \
  -e 's/compileSdk[[:space:]]*=[[:space:]]*flutter\.compileSdkVersion/compileSdk = 36/' \
  -e 's/ndkVersion[[:space:]]*=[[:space:]]*flutter\.ndkVersion/ndkVersion = "27.0.12077973"/' \
  "$generated_gradle"
grep -Eq '^[[:space:]]*compileSdk[[:space:]]*=[[:space:]]*36[[:space:]]*$' "$generated_gradle"
grep -Eq '^[[:space:]]*ndkVersion[[:space:]]*=[[:space:]]*"27\.0\.12077973"[[:space:]]*$' "$generated_gradle"

# The included Flutter Gradle build resolves the Kotlin plugin's transitive
# Maven dependencies before the host application's mirrors can take effect.
# Google Cloud's Maven Central mirror avoids runner-wide Central 429s without
# changing versions or repositories in the app or on the developer's machine.
sdk_gradle_settings="$FLUTTER_ROOT/packages/flutter_tools/gradle/settings.gradle.kts"
if ! grep -q '^pluginManagement[[:space:]]*{' "$sdk_gradle_settings"; then
  {
    cat <<'GRADLE'
pluginManagement {
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        gradlePluginPortal()
    }
}

GRADLE
    cat "$sdk_gradle_settings"
  } > "$work_dir/flutter-gradle-settings.kts"
  mv -- "$work_dir/flutter-gradle-settings.kts" "$sdk_gradle_settings"
fi
# integration_test has its own buildscript classpath and does not inherit
# either settings repository list. Scope the mirror to the CI SDK and host.
sed -i '/^[[:space:]]*mavenCentral()[[:space:]]*$/i\        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }' \
  "$sdk_gradle_settings" \
  "$FLUTTER_ROOT/packages/integration_test/android/build.gradle.kts" \
  .android/settings.gradle .android/build.gradle

# The pinned engine AARs exist only in Flutter's own Maven repository. Put
# that repository before Central in the generated project so a rate-limited
# Central lookup cannot block Gradle before it reaches the engine artifacts.
sed -i '/^[[:space:]]*repositories[[:space:]]*{/a\        maven { url = uri("https://storage.googleapis.com/download.flutter.io"); content { includeGroup("io.flutter") } }' \
  .android/build.gradle

# Omit --no-pub so Flutter regenerates GeneratedPluginRegistrant.java per build mode
# (excluding dev_dependencies such as integration_test from release AAR compilation).
# Retry transient Maven Central HTTP 429 rate limits when multiple CI workflows run concurrently.
aar_ok=0
for attempt in 1 2 3; do
  if "$flutter" build aar --target-platform android-arm64 --no-tree-shake-icons \
    --debug --no-profile "${release_args[@]}"; then
    aar_ok=1
    break
  fi
  if [[ "$attempt" != 3 ]]; then
    echo "::warning::flutter build aar attempt $attempt/3 failed; retrying in 20s" >&2
    sleep 20
  fi
done
if [[ "$aar_ok" != 1 ]]; then
  echo "::error::flutter build aar failed after 3 attempts" >&2
  exit 1
fi
git diff --exit-code -- pubspec.lock
