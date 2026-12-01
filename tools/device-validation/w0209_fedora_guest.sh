#!/bin/sh
# ---------------------------------------------------------------------------
# W02·09 Fedora 45 guest evidence probe.
#
# Runs inside the disposable ARM64 UML guest over the orchestrator PTY, under
# the busybox `sh` the app stages. Every command's raw output stays on stdout;
# short single-line KEY=VALUE fields follow so the runner can grade the stream.
#
#   w0209_fedora_guest.sh baseline   identity, init, agent, shadow, machine-id,
#                                    bounded uid/gid anomaly scan
#   w0209_fedora_guest.sh dnf5       dnf really is dnf5, repo signing policy,
#                                    one real signed transaction + rpm verify
#   w0209_fedora_guest.sh selinux    observed SELinux facts only, never a claim
#   w0209_fedora_guest.sh state      persistent identity; run before stop and
#                                    again after the same-disk restart
#
# Evidence markers (exactly one per successful step, always the last line):
#   ORC_W0209_BASELINE_OK
#   ORC_W0209_DNF5_OK
#   ORC_W0209_SELINUX_OK
#   ORC_W0209_STATE_OK
# A failed assertion prints `ORC_W0209_FAILURE=<step>:<code>` through
# fail_w0209 and exits non-zero, so a partial step can never look like a pass.
# The runner compares BOOT_ID/BOOT_ID_SHA256 across the two STATE runs to prove
# the disk survived the restart while the boot did not.
# ---------------------------------------------------------------------------
set -eu
export LC_ALL=C

probe_dir=/var/tmp/orchestella-w0209
query_format='%{NAME}-%{EPOCHNUM}:%{VERSION}-%{RELEASE}.%{ARCH}'
# Fedora's WSL base already contains "tree", so the transaction package is chosen at
# run time: the first candidate that the enabled repositories can provide and the image
# does not already carry. The guard below still refuses a pre-installed leaf.
pkg_leaf=""
pkg_candidates="ncdu jq bc patch dos2unix hexedit tree"

fail_w0209() {
    printf 'ORC_W0209_FAILURE=%s:%s\n' "$1" "$2"
    exit 1
}

# The probe extracts short, single-line KEY=VALUE fields from the guest PTY.
emit() {
    printf '%s=%s\n' "$1" "$(printf '%s' "$2" | tr -cd 'A-Za-z0-9_+.,:/=@%?&-')"
}

section() {
    printf '=== %s ===\n' "$1"
}

# Fedora 45 ships no awk at all (`/usr/bin/awk`, gawk and mawk are all absent), so every
# field below is parsed with sed/grep/cut instead of the usual awk one-liners.
os_value() {
    sed -n "s/^$1=//p" /etc/os-release | head -n 1 | sed 's/^"//; s/"$//'
}

repo_files() {
    for repo_dir in /etc/yum.repos.d /usr/share/dnf5/repos.d; do
        for repo_file in "$repo_dir"/*.repo; do
            [ -f "$repo_file" ] && printf '%s\n' "$repo_file"
        done
    done
}

repo_key() {
    printf '%s' "$1" | tr 'a-z' 'A-Z' | tr '-' '_'
}

# Reads one key from one [section] of the repository files, comments excluded.
repo_field() {
    want=$1
    key=$2
    repo_files | while IFS= read -r repo_file; do
        current=""
        while IFS= read -r raw || [ -n "$raw" ]; do
            line=$(printf '%s' "$raw" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')
            case "$line" in
                \[*\])
                    current=$(printf '%s' "$line" | sed 's/^\[//; s/\]$//')
                    continue
                    ;;
                \#*|\;*|"") continue ;;
            esac
            [ "$current" = "$want" ] || continue
            case "$line" in
                "$key"*)
                    rest=${line#"$key"}
                    rest=$(printf '%s' "$rest" | sed 's/^[[:space:]]*//')
                    case "$rest" in
                        =*)
                            printf '%s' "${rest#=}" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//'
                            exit 0
                            ;;
                    esac
                    ;;
            esac
        done < "$repo_file"
    done
}

root_shell_locked() {
    field=$(grep '^root:' /etc/shadow 2>/dev/null | cut -d: -f2 || :)
    case "$field" in
        '!'*|'*'*) printf '1' ;;
        *) printf '0' ;;
    esac
}

rpm_state() {
    rpm -qa --qf "$query_format\n" > "$probe_dir/rpm-list" || fail_w0209 "$1" rpm_database_unreadable
    test -s "$probe_dir/rpm-list" || fail_w0209 "$1" rpm_database_empty
    emit RPM_COUNT "$(wc -l < "$probe_dir/rpm-list")"
    emit RPMDB_SHA256 "$(sort "$probe_dir/rpm-list" | sha256sum | cut -d ' ' -f 1)"
}

# Waits (bounded) for systemd to leave "starting", so baseline state is not a race.
wait_system_ready() {
    waited=0
    while [ "$waited" -lt 90 ]; do
        state=$(systemctl is-system-running 2>/dev/null || :)
        case "$state" in
            running|degraded|maintenance) printf '%s' "$state"; return 0 ;;
        esac
        sleep 2
        waited=$((waited + 2))
    done
    printf '%s' "${state:-unknown}"
}

check_baseline() {
    test -r /etc/os-release || fail_w0209 baseline os_release_missing
    mkdir -p "$probe_dir"
    ready_state=$(wait_system_ready)
    printf '$ systemd settled as: %s\n' "$ready_state"

    section baseline
    printf '$ uname -a\n'
    uname -a || :
    printf '$ cat /proc/cmdline\n'
    cat /proc/cmdline 2>/dev/null || :
    printf '$ getconf PAGE_SIZE\n'
    getconf PAGE_SIZE 2>/dev/null || :
    printf '$ /etc/os-release\n'
    cat /etc/os-release 2>/dev/null || :
    printf '$ rpm --version\n'
    rpm --version 2>/dev/null || :
    printf '$ ldd --version | head -n 1\n'
    ldd --version 2>/dev/null | head -n 1 || :
    printf '$ readlink /proc/1/exe\n'
    readlink /proc/1/exe 2>/dev/null || :
    printf '$ systemctl is-system-running\n'
    systemctl is-system-running 2>/dev/null || :
    printf '$ cut -d: passwd uid0 entries\n'
    cut -d: -f1,3,4 /etc/passwd 2>/dev/null | sed -n '/^[^:]*:0:/p' || :

    emit OS_ID "$(os_value ID)"
    emit VERSION_ID "$(os_value VERSION_ID)"
    emit PRETTY_NAME "$(os_value PRETTY_NAME | tr ' ' '_')"
    emit OS_RELEASE_SHA256 "$(sha256sum /etc/os-release | cut -d ' ' -f 1)"
    emit KERNEL_RELEASE "$(uname -r)"
    emit KERNEL_ARCH "$(uname -m)"
    emit CMDLINE_SHA256 "$(sha256sum /proc/cmdline | cut -d ' ' -f 1)"
    emit GUEST_PAGE_SIZE "$(getconf PAGE_SIZE 2>/dev/null || :)"
    emit RPM_VERSION "$(rpm --version 2>/dev/null | sed 's/.* //')"
    emit GLIBC_VERSION "$(ldd --version 2>/dev/null | head -n 1 | sed 's/.* //')"

    emit PID1_COMM "$(cat /proc/1/comm 2>/dev/null || echo unknown)"
    init_target=$(readlink -f /sbin/init 2>/dev/null || :)
    pid1_exe=$(readlink /proc/1/exe 2>/dev/null || :)
    emit INIT_TARGET "$init_target"
    emit PID1_EXE "$pid1_exe"
    native_init=0
    if [ "$init_target" = /usr/lib/systemd/systemd ] && [ "$init_target" = "$pid1_exe" ]; then
        native_init=1
    fi
    emit NATIVE_INIT "$native_init"
    emit SYSTEMD_NEVRA "$(rpm -q --qf "$query_format" systemd 2>/dev/null || :)"
    emit SYSTEMD_VERSION "$(systemctl --version 2>/dev/null | head -n 1 | cut -d ' ' -f2)"
    emit SYSTEM_STATE "$(systemctl is-system-running 2>/dev/null || :)"
    emit MULTI_USER_ACTIVE "$(systemctl is-active multi-user.target 2>/dev/null || :)"
    emit AGENT_ACTIVE "$(systemctl is-active orchestella-guest-agent.service 2>/dev/null || :)"
    emit AGENT_ENABLED "$(systemctl is-enabled orchestella-guest-agent.service 2>/dev/null || :)"

    emit ROOT_SHELL_LOCKED "$(root_shell_locked)"
    shadow_field=$(grep '^root:' /etc/shadow 2>/dev/null | cut -d: -f2 || :)
    case "$shadow_field" in
        '!'*) emit ROOT_SHADOW_STATE bang ;;
        '*'*) emit ROOT_SHADOW_STATE star ;;
        '') emit ROOT_SHADOW_STATE empty ;;
        *) emit ROOT_SHADOW_STATE hash ;;
    esac
    uid0_count=$(cut -d: -f3 /etc/passwd | grep -c '^0$' || true)
    emit ROOT_UID0_COUNT "${uid0_count:-0}"
    if uid=$(id -u orchdev 2>/dev/null); then
        emit INSTANCE_USER orchdev
        emit INSTANCE_USER_UID "$uid"
    else
        emit INSTANCE_USER absent
        emit INSTANCE_USER_UID 0
    fi

    test -s /etc/machine-id || fail_w0209 baseline machine_id_missing
    emit MACHINE_ID_SHA256 "$(sha256sum /etc/machine-id | cut -d ' ' -f 1)"
    rpm_state baseline

    # Bounded scan: a file owned by a uid/gid with no passwd/group entry means the
    # rootfs lost or invented an account. Depth 6 keeps this cheap in a UML guest.
    anomalies=$(find / -xdev -maxdepth 6 \
        \( -path /proc -o -path /sys -o -path /dev -o -path /run \) -prune -o \
        \( -nouser -o -nogroup \) -print 2>/dev/null | wc -l)
    emit UID_GID_ANOMALY_COUNT "$anomalies"

    emit GUEST_NPROC "$(getconf _NPROCESSORS_ONLN 2>/dev/null || :)"
    memtotal_kib=$(sed -n 's/^MemTotal:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo 2>/dev/null | head -n 1)
    memavail_kib=$(sed -n 's/^MemAvailable:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo 2>/dev/null | head -n 1)
    emit GUEST_MEMTOTAL_KIB "$memtotal_kib"
    emit MEM_AVAILABLE_KIB "$memavail_kib"
    # POSIX sh has no arithmetic on multi-digit strings here beyond $(( )), which is fine for
    # signed 64-bit; keep it explicit instead of stripping digits.
    if [ -n "$memtotal_kib" ]; then
        emit MEM_TOTAL_MB "$((memtotal_kib / 1024))"
        if [ -n "$memavail_kib" ] && [ "$memtotal_kib" -ge "$memavail_kib" ]; then
            emit MEM_USED_KIB "$((memtotal_kib - memavail_kib))"
        fi
    else
        emit MEM_TOTAL_MB ""
    fi
    emit LOADAVG_1M "$(cut -d ' ' -f 1 /proc/loadavg 2>/dev/null || :)"
    cpu_line=$(sed -n '1s/^cpu[[:space:]]\{1,\}//p' /proc/stat 2>/dev/null | tr -s ' ')
    cpu_user=$(printf '%s' "$cpu_line" | cut -d ' ' -f 1)
    cpu_sys=$(printf '%s' "$cpu_line" | cut -d ' ' -f 3)
    if [ -n "$cpu_user" ] && [ -n "$cpu_sys" ]; then
        emit CPU_STAT_TICKS "$((cpu_user + cpu_sys))"
    fi
    emit DISK_AVAIL_MB "$(df -Pm / 2>/dev/null | sed -n '2p' | tr -s ' ' | cut -d ' ' -f4)"
    emit ROOT_FSTYPE "$(findmnt -n -o FSTYPE -T / 2>/dev/null || :)"

    printf 'ORC_W0209_BASELINE_OK\n'
}

check_repo_policy() {
    [ -n "$(repo_files)" ] || fail_w0209 dnf5 repo_files_missing
    enabled_repos=$(dnf repolist --enabled 2>/dev/null \
        | sed 's/^[[:space:]]*//' \
        | grep -v -E '^(repo[ -]id|Repo-id|Last metadata|No enabled|$)' \
        | cut -d ' ' -f1 \
        | grep -v '^$' \
        | tr '\n' ',' | sed 's/,$//')
    test -n "$enabled_repos" || fail_w0209 dnf5 no_enabled_repository
    emit ENABLED_REPO_IDS "$enabled_repos"
    repo_count=$(printf '%s' "$enabled_repos" | tr ',' ' ' | wc -w | tr -d ' ')
    emit REPO_COUNT "$repo_count"

    repo_file_count=$(repo_files | wc -l | tr -d ' ')
    emit REPO_FILE_COUNT "$repo_file_count"
    # Signature verification is only on if the repository files themselves say gpgcheck=1.
    gpgcheck_lines=$(repo_files | while IFS= read -r repo_file; do
        grep -E '^[[:space:]]*gpgcheck[[:space:]]*=[[:space:]]*1[[:space:]]*$' "$repo_file" 2>/dev/null || :
    done | wc -l | tr -d ' ')
    emit GPGCHECK_LINES "$gpgcheck_lines"
    test "$gpgcheck_lines" -ge "$repo_count" || fail_w0209 dnf5 repo_gpgcheck_disabled

    if dnf config-manager --help >/dev/null 2>&1; then
        emit DNF_CONFIG_MANAGER present
    else
        emit DNF_CONFIG_MANAGER absent
    fi

    for repo in $(printf '%s' "$enabled_repos" | tr ',' ' '); do
        key=$(repo_key "$repo")
        gpgcheck=$(repo_field "$repo" gpgcheck)
        test "$gpgcheck" = 1 || fail_w0209 dnf5 "repo_gpgcheck_disabled:$repo"
        emit "REPO_${key}_GPGCHECK" "$gpgcheck"
        emit "REPO_${key}_REPO_GPGCHECK" "$(repo_field "$repo" repo_gpgcheck)"

        baseurl=$(repo_field "$repo" baseurl)
        metalink=$(repo_field "$repo" metalink)
        if [ -n "$metalink" ]; then
            emit "REPO_${key}_SOURCE" metalink
            emit "REPO_${key}_URL" "$metalink"
        elif [ -n "$baseurl" ]; then
            emit "REPO_${key}_SOURCE" baseurl
            emit "REPO_${key}_URL" "$baseurl"
        else
            fail_w0209 dnf5 "repo_source_missing:$repo"
        fi
    done
}

# rpm 6 prints "Header OpenPGP V4 RSA/SHA256 signature, key fingerprint: <40 hex>: OK";
# rpm 4 printed "Header V4 RSA/SHA256 Signature, key ID <8 hex>: OK". Both spellings are
# accepted and the value is normalised to the short key id the lock pins.
signer_fingerprint() {
    tr 'A-Z' 'a-z' < "$1" 2>/dev/null \
        | sed -n 's/.*key \(id\|fingerprint\)[ :=]*\([0-9a-f][0-9a-f]*\):.*ok[[:space:]]*$/\2/p' \
        | head -n 1
}

signer_key_id() {
    printf '%s' "$(signer_fingerprint "$1")" | sed 's/.*\(.\{8\}\)$/\1/'
}

dnf_cache_entries() {
    count=0
    for cache_dir in /var/cache/libdnf5 /var/cache/dnf; do
        if [ -d "$cache_dir" ]; then
            dir_count=$(find "$cache_dir" -name '*.rpm' 2>/dev/null | wc -l | tr -d ' ')
            count=$((count + ${dir_count:-0}))
        fi
    done
    printf '%s' "$count"
}

dnf_cache_bytes() {
    total_kib=0
    for cache_dir in /var/cache/libdnf5 /var/cache/dnf; do
        if [ -d "$cache_dir" ]; then
            dir_kib=$(du -sk "$cache_dir" 2>/dev/null | head -n 1 | cut -f1 | tr -d ' ')
            total_kib=$((total_kib + ${dir_kib:-0}))
        fi
    done
    printf '%s' "$((total_kib * 1024))"
}

classify_dnf_failure() {
    default_code=$1
    log_file=$2
    if grep -Eiq 'timed out|timeout|could not resolve host|connection refused|network is unreachable|cannot prepare internal mirrorlist' "$log_file" 2>/dev/null; then
        printf 'dnf_network_timeout'
    elif grep -Eiq 'status code: 404|404 not found|releasever|no such file or directory.*repodata' "$log_file" 2>/dev/null; then
        printf 'dnf_wrong_repo_version'
    elif grep -Eiq 'public key for .* is not installed|nokey|badsig|key import' "$log_file" 2>/dev/null; then
        printf 'dnf_key_verify_failed'
    elif grep -Eiq 'gpg check failed|openpgp|signature verification|bad signature' "$log_file" 2>/dev/null; then
        printf 'dnf_package_sig_failed'
    elif grep -Eiq 'repomd\.xml|metalink|checksum|failed to download metadata|librepo' "$log_file" 2>/dev/null; then
        printf 'dnf_metadata_verify_failed'
    else
        printf '%s' "$default_code"
    fi
}

check_dnf5() {
    test "$(id -u)" = 0 || fail_w0209 dnf5 guest_root_required
    mkdir -p "$probe_dir"
    log=$probe_dir/dnf.log
    : > "$log"

    section dnf5
    dnf_path=$(command -v dnf 2>/dev/null || :)
    test -n "$dnf_path" || fail_w0209 dnf5 dnf_missing
    printf '$ command -v dnf\n%s\n' "$dnf_path"
    dnf_resolved=$(readlink -f "$dnf_path" 2>/dev/null || printf '%s' "$dnf_path")
    printf '$ readlink -f %s\n%s\n' "$dnf_path" "$dnf_resolved"
    case "$dnf_resolved" in
        */dnf5) ;;
        *) fail_w0209 dnf5 "dnf_is_not_dnf5:$dnf_resolved" ;;
    esac
    emit DNF5_PATH "$dnf_path"
    emit DNF5_RESOLVED "$dnf_resolved"

    printf '$ dnf --version\n'
    dnf --version 2>/dev/null | head -n 3 || :
    dnf5_version_line=$(dnf --version 2>/dev/null | head -n 1 || :)
    dnf5_version=$(printf '%s\n' "$dnf5_version_line" \
        | sed -n '1s/^dnf5[[:space:]]\{1,\}version[[:space:]]\{1,\}\([^[:space:]]*\).*/\1/p')
    if [ -z "$dnf5_version" ]; then
        dnf5_version=$(printf '%s\n' "$dnf5_version_line" \
            | sed -n '1s/.*[[:space:]]\([0-9][0-9.]*\).*/\1/p')
    fi
    if [ -z "$dnf5_version" ]; then
        dnf5_version=$(printf '%s\n' "$dnf5_version_line" \
            | sed -n '1s/^\([0-9][0-9.]*\).*/\1/p')
    fi
    test -n "$dnf5_version" || fail_w0209 dnf5 dnf_version_unreadable
    emit DNF5_VERSION "$dnf5_version"
    dnf5_nevra=$(rpm -q --qf "$query_format" dnf5 2>/dev/null || :)
    test -n "$dnf5_nevra" || fail_w0209 dnf5 dnf5_rpm_missing
    emit DNF5_RPM_NEVRA "$dnf5_nevra"

    check_repo_policy

    emit DNF_STEP makecache
    dnf -y makecache >> "$log" 2>&1 || fail_w0209 dnf5 "$(classify_dnf_failure dnf_makecache_failed "$log")"

    for candidate in $pkg_candidates; do
        if rpm -q "$candidate" >/dev/null 2>&1; then
            continue
        fi
        if [ -n "$(dnf -q repoquery --available --arch aarch64 --latest-limit 1 "$candidate" 2>/dev/null)" ]; then
            pkg_leaf=$candidate
            break
        fi
    done
    test -n "$pkg_leaf" || fail_w0209 dnf5 no_leaf_package_available
    printf '%s' "$pkg_leaf" > "$probe_dir/leaf-package"
    emit PKG_LEAF "$pkg_leaf"
    if rpm -q "$pkg_leaf" >/dev/null 2>&1; then
        fail_w0209 dnf5 validation_package_already_installed
    fi

    emit DNF_STEP query
    dnf -q repoquery --available --arch aarch64 --latest-limit 1 \
        --queryformat '%{name} %{name}-%{epoch}:%{version}-%{release}.%{arch} %{repoid}' \
        "$pkg_leaf" > "$probe_dir/repoquery" 2>> "$log" \
        || fail_w0209 dnf5 dnf_repoquery_failed
    query_row=$(grep "^$pkg_leaf " "$probe_dir/repoquery" 2>/dev/null | head -n 1)
    tree_nevra=$(printf '%s' "$query_row" | cut -d ' ' -f2)
    tree_repo=$(printf '%s' "$query_row" | cut -d ' ' -f3)
    test -n "$tree_nevra" || fail_w0209 dnf5 dnf_repoquery_missing
    case "$tree_nevra" in
        "$pkg_leaf"-*:*.*.aarch64) ;;
        *) fail_w0209 dnf5 dnf_repoquery_not_arm64 ;;
    esac
    emit TREE_NEVRA "$tree_nevra"
    emit TREE_REPO "$tree_repo"

    transaction=$(mktemp -d "$probe_dir/transaction.XXXXXX") || fail_w0209 dnf5 mktemp_failed
    trap 'rm -rf "$transaction"' EXIT
    dl_dir=$transaction/downloads
    mkdir "$dl_dir"

    emit DNF_STEP download
    # dnf verifies the transaction with the repo's gpgkey file, but `rpmkeys --checksig`
    # consults the rpm database keyring instead: import the distribution key the image
    # ships before the offline re-check, otherwise every fresh system reports NOKEY.
    version_id=$(os_value VERSION_ID)
    test -n "$version_id" || fail_w0209 dnf5 version_id_missing
    release_key="/usr/share/pki/rpm-gpg/RPM-GPG-KEY-fedora-${version_id}-primary"
    if [ -f "$release_key" ]; then
        rpmkeys --import "$release_key" >> "$log" 2>&1 || fail_w0209 dnf5 rpm_key_import_failed
        emit RPM_KEY_IMPORTED 1
    else
        rpmkeys --import "/etc/pki/rpm-gpg/RPM-GPG-KEY-fedora-${version_id}-primary" >> "$log" 2>&1 \
            || fail_w0209 dnf5 rpm_key_import_failed
        emit RPM_KEY_IMPORTED 1
    fi
    # Fedora ships `dnf download` in dnf5 itself; no plugin is assumed.
    dnf -q download --destdir "$dl_dir" "$tree_nevra" >> "$log" 2>&1 \
        || fail_w0209 dnf5 "$(classify_dnf_failure dnf_download_failed "$log")"

    download_count=0
    tree_signer=
    tree_fingerprint=
    signer_ids=
    : > "$transaction/checksig"
    for rpm_file in "$dl_dir"/*.rpm; do
        test -f "$rpm_file" || fail_w0209 dnf5 dnf_download_missing_rpm
        rpmkeys --checksig --verbose "$rpm_file" > "$transaction/one-checksig" 2>&1 \
            || fail_w0209 dnf5 rpm_checksig_failed
        cat "$transaction/one-checksig" >> "$transaction/checksig"
        signer=$(signer_key_id "$transaction/one-checksig")
        fingerprint=$(signer_fingerprint "$transaction/one-checksig")
        if [ -z "$signer" ]; then
            emit CHECK_SIG_LINES "$(wc -l < "$transaction/one-checksig" | tr -d ' ')"
            emit CHECK_SIG_FIRST "$(head -n 3 "$transaction/one-checksig" | tr '\n' '|')"
            fail_w0209 dnf5 rpm_signature_missing
        fi
        case " $signer_ids " in
            *" $signer "*) ;;
            *) if [ -z "$signer_ids" ]; then signer_ids=$signer; else signer_ids="$signer_ids $signer"; fi ;;
        esac
        nevra=$(rpm -qp --qf "$query_format" "$rpm_file" 2>> "$log") \
            || fail_w0209 dnf5 rpm_nevra_unreadable
        case "$nevra" in
            "$tree_nevra")
                tree_signer=$signer
                tree_fingerprint=$fingerprint
                ;;
        esac
        download_count=$((download_count + 1))
    done
    test -n "$tree_signer" || fail_w0209 dnf5 requested_rpm_not_verified
    emit RPMKEYS_OK 1
    emit DOWNLOAD_RPM_COUNT "$download_count"
    emit TREE_SIGNER_KEY_ID "$tree_signer"
    emit TREE_SIGNER_FINGERPRINT "$tree_fingerprint"
    emit RPM_SIGNER_KEY_IDS "$(printf '%s' "$signer_ids" | tr ' ' ',')"

    emit DNF_STEP install
    dnf -y install --setopt=install_weak_deps=False "$tree_nevra" >> "$log" 2>&1 \
        || fail_w0209 dnf5 "$(classify_dnf_failure dnf_install_failed "$log")"
    installed=$(rpm -q --qf "$query_format" "$pkg_leaf" 2>> "$log") \
        || fail_w0209 dnf5 rpm_not_installed
    test "$installed" = "$tree_nevra" || fail_w0209 dnf5 installed_nevra_changed
    emit RPM_TRANSACTION_VERIFIED 1

    "$pkg_leaf" --version >/dev/null 2>&1 || fail_w0209 dnf5 tree_exec_failed
    emit TREE_RUNS_OK 1

    emit DNF_STEP verify
    rpm -V "$pkg_leaf" > "$transaction/rpm-verify" 2>&1 || fail_w0209 dnf5 rpm_verify_failed
    test ! -s "$transaction/rpm-verify" || fail_w0209 dnf5 rpm_verify_dirty
    emit RPM_VERIFY_CLEAN 1

    emit DNF_STEP clean
    dnf -y clean all >> "$log" 2>&1 || fail_w0209 dnf5 dnf_clean_failed
    emit DNF_CACHE_ENTRIES "$(dnf_cache_entries)"
    # The rpmdb digest must differ from the baseline: a no-op transaction proves nothing.
    rpm_state dnf5

    printf 'ORC_W0209_DNF5_OK\n'
}

check_selinux() {
    section selinux
    printf '$ ls -Zd / /usr/bin/passwd /etc/shadow\n'
    ls -Zd / /usr/bin/passwd /etc/shadow 2>&1 || :
    printf '$ cat /sys/kernel/security/lsm\n'
    cat /sys/kernel/security/lsm 2>/dev/null || :
    printf '$ getenforce\n'
    getenforce 2>/dev/null || :

    if [ -f /etc/selinux/config ]; then
        printf '$ grep -E ^SELINUX /etc/selinux/config\n'
        grep -E '^SELINUX' /etc/selinux/config 2>/dev/null || :
        emit SELINUX_CONFIG_PRESENT 1
        emit SELINUX_CONFIG_MODE "$(sed -n 's/^SELINUX=//p' /etc/selinux/config | head -n 1)"
        emit SELINUX_CONFIG_TYPE "$(sed -n 's/^SELINUXTYPE=//p' /etc/selinux/config | head -n 1)"
    else
        emit SELINUX_CONFIG_PRESENT 0
        emit SELINUX_CONFIG_MODE absent
        emit SELINUX_CONFIG_TYPE absent
    fi

    if command -v getenforce >/dev/null 2>&1; then
        enforce=$(getenforce 2>/dev/null || :)
    else
        enforce=
    fi
    emit GETENFORCE "${enforce:-absent}"
    case "$(printf '%s' "$enforce" | tr 'A-Z' 'a-z')" in
        enforcing) emit SELINUX_MODE enforcing ;;
        permissive) emit SELINUX_MODE permissive ;;
        disabled) emit SELINUX_MODE disabled ;;
        *) emit SELINUX_MODE absent ;;
    esac

    lsm=$(cat /sys/kernel/security/lsm 2>/dev/null || :)
    emit LSM_LIST "${lsm:-absent}"
    if mountpoint -q /sys/fs/selinux 2>/dev/null; then
        emit SELINUXFS_MOUNTED 1
    else
        emit SELINUXFS_MOUNTED 0
    fi
    case "$lsm" in
        *selinux*) emit SELINUX_KERNEL_SUPPORT 1 ;;
        *) emit SELINUX_KERNEL_SUPPORT 0 ;;
    esac

    if policy_pkg=$(rpm -q --qf "$query_format" selinux-policy-targeted 2>/dev/null); then
        :
    else
        policy_pkg=absent
    fi
    if coreutils_pkg=$(rpm -q --qf "$query_format" policycoreutils 2>/dev/null); then
        :
    else
        coreutils_pkg=absent
    fi
    emit POLICY_PKG "$policy_pkg"
    emit POLICYCOREUTILS_PKG "$coreutils_pkg"
    if [ "$policy_pkg" = absent ]; then
        emit SELINUX_POLICY_PRESENT 0
    else
        emit SELINUX_POLICY_PRESENT 1
    fi

    init_label=$(stat -c %C /usr/lib/systemd/systemd 2>/dev/null || :)
    passwd_label=$(stat -c %C /usr/bin/passwd 2>/dev/null || :)
    shadow_label=$(stat -c %C /etc/shadow 2>/dev/null || :)
    root_label=$(stat -c %C / 2>/dev/null || :)
    case "$init_label" in ''|'?') init_label=absent ;; esac
    case "$passwd_label" in ''|'?') passwd_label=absent ;; esac
    case "$shadow_label" in ''|'?') shadow_label=absent ;; esac
    case "$root_label" in ''|'?') root_label=absent ;; esac
    emit INIT_SELINUX_LABEL "$init_label"
    emit PASSWD_SELINUX_LABEL "$passwd_label"
    emit SHADOW_SELINUX_LABEL "$shadow_label"
    emit ROOT_SELINUX_LABEL "$root_label"

    # Bounded sample of the security.selinux xattr: 200 entries under /usr/bin.
    sample=$probe_dir/selinux-sample
    ls -1 /usr/bin 2>/dev/null | head -n 200 > "$sample" || :
    sampled=$(wc -l < "$sample")
    emit SELINUX_LABEL_SAMPLE_SIZE "$sampled"
    if command -v getfattr >/dev/null 2>&1; then
        emit SELINUX_LABEL_TOOL present
        labeled=0
        while IFS= read -r name; do
            test -n "$name" || continue
            if getfattr -m - -d "/usr/bin/$name" 2>/dev/null | grep -q '^security\.selinux='; then
                labeled=$((labeled + 1))
            fi
        done < "$sample"
        emit SELINUX_LABELED_SAMPLE "$labeled"
    else
        emit SELINUX_LABEL_TOOL absent
        emit SELINUX_LABELED_SAMPLE 0
    fi
    if [ "${labeled:-0}" -gt 0 ] 2>/dev/null; then
        emit SELINUX_LABELS_PRESENT 1
    else
        emit SELINUX_LABELS_PRESENT 0
    fi

    printf 'ORC_W0209_SELINUX_OK\n'
}

check_state() {
    wait_system_ready >/dev/null
    pkg_leaf=$(cat "$probe_dir/leaf-package" 2>/dev/null || :)
    test -n "$pkg_leaf" || fail_w0209 state leaf_package_unknown
    test -s /etc/machine-id || fail_w0209 state machine_id_missing
    mkdir -p "$probe_dir"

    section state
    printf '$ cat /proc/sys/kernel/random/boot_id\n'
    cat /proc/sys/kernel/random/boot_id 2>/dev/null || :
    printf '$ cat /proc/uptime\n'
    cat /proc/uptime 2>/dev/null || :
    printf '$ systemctl is-active orchestella-guest-agent\n'
    systemctl is-active orchestella-guest-agent.service 2>/dev/null || :

    boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null || :)
    test -n "$boot_id" || fail_w0209 state boot_id_missing
    emit BOOT_ID "$boot_id"
    emit BOOT_ID_SHA256 "$(printf '%s' "$boot_id" | sha256sum | cut -d ' ' -f 1)"
    emit MACHINE_ID_SHA256 "$(sha256sum /etc/machine-id | cut -d ' ' -f 1)"
    rpm_state state

    tree_nevra=$(rpm -q --qf "$query_format" "$pkg_leaf" 2>/dev/null) || fail_w0209 state tree_missing
    emit TREE_NEVRA "$tree_nevra"
    tree_qf=$(rpm -q --qf "$query_format %{SHA256HEADER}" "$pkg_leaf" 2>/dev/null) \
        || fail_w0209 state tree_query_failed
    emit TREE_QF_SHA256 "$(printf '%s' "$tree_qf" | sha256sum | cut -d ' ' -f 1)"
    emit TREE_HEADER_SHA256 "$(printf '%s' "$tree_qf" | sed 's/.* //')"
    rpm -V "$pkg_leaf" > /dev/null 2>&1 || fail_w0209 state tree_verify_dirty
    emit TREE_VERIFY_CLEAN 1

    emit DNF_CACHE_BYTES "$(dnf_cache_bytes)"
    emit DNF_CACHE_ENTRIES "$(dnf_cache_entries)"

    emit AGENT_ACTIVE "$(systemctl is-active orchestella-guest-agent.service 2>/dev/null || :)"
    emit AGENT_ENABLED "$(systemctl is-enabled orchestella-guest-agent.service 2>/dev/null || :)"
    emit SYSTEM_STATE "$(systemctl is-system-running 2>/dev/null || :)"
    emit DISK_AVAIL_MB "$(df -Pm / 2>/dev/null | sed -n '2p' | tr -s ' ' | cut -d ' ' -f4)"
    emit MEM_AVAILABLE_KIB "$(sed -n 's/^MemAvailable:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo 2>/dev/null | head -n 1)"
    emit LOADAVG_1M "$(cut -d ' ' -f 1 /proc/loadavg 2>/dev/null || :)"
    emit UPTIME_SECONDS "$(cut -d ' ' -f 1 /proc/uptime 2>/dev/null | cut -d '.' -f 1)"

    printf 'ORC_W0209_STATE_OK\n'
}

case "${1-}" in
    baseline) check_baseline ;;
    dnf5) check_dnf5 ;;
    selinux) check_selinux ;;
    state) check_state ;;
    *) fail_w0209 dispatch unknown_check ;;
esac
