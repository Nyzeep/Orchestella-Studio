#!/bin/sh
# Run these checks inside a disposable W02·08 ARM64 RPM guest.
set -eu
export LC_ALL=C

probe_dir=/var/tmp/orchestella-w0208
persist=/root/w0208-persist.txt
pkg_tree=tree
pkg_cron=cronie
query_format='%{NAME}-%{EPOCHNUM}:%{VERSION}-%{RELEASE}.%{ARCH}'

reject() {
    printf 'ORC_W0208_FAILURE=%s\n' "$1"
    exit 1
}

# Java extracts short, single-line KEY=VALUE fields from the guest PTY.
emit() {
    printf '%s=%s\n' "$1" "$(printf '%s' "$2" | tr -cd 'A-Za-z0-9_+.,:/=-')"
}

os_value() {
    awk -F= -v key="$1" '$1 == key { gsub(/^"|"$/, "", $2); print $2; exit }' /etc/os-release
}

select_vendor() {
    distro=$(os_value ID)
    case "$distro" in
        almalinux)
            vendor_key=/etc/pki/rpm-gpg/RPM-GPG-KEY-AlmaLinux-9
            vendor_key_sha256=387a8be6b70ecff4949d28778bf8abd06231654283b6e9515afc9305a1391458
            signer_ids='b86b3716 c9ba6caa'
            ;;
        rocky)
            vendor_key=/etc/pki/rpm-gpg/RPM-GPG-KEY-Rocky-9
            vendor_key_sha256=3a66e521e7a4abac9768d889c7cd60a8250f59512b275cf576c8a10ff34624c1
            signer_ids=350d275d
            ;;
        *) reject 'unexpected_guest_vendor' ;;
    esac
}

require_vendor_signer() {
    test -n "$1" || reject 'missing_rpm_signature'
    case " $signer_ids " in
        *" $1 "*) ;;
        *) reject 'unexpected_rpm_signing_key' ;;
    esac
}

check_repo_policy() {
    select_vendor
    test -r "$vendor_key" || reject 'vendor_key_missing'
    key_digest=$(sha256sum "$vendor_key" | cut -d ' ' -f 1)
    test "$key_digest" = "$vendor_key_sha256" || reject 'vendor_key_digest_mismatch'
    emit RPM_VENDOR_KEY_SHA256 "$key_digest"
    # Read the resolved DNF4 configuration without initializing the network or changing any options.
    python3 - "$distro" "$vendor_key" <<'PY' || reject 'effective_dnf_policy_mismatch'
import sys

import dnf
import dnf.rpm


def require(condition, field):
    if not condition:
        sys.exit("DNF_POLICY_ERROR=" + field)


distro, vendor_key = sys.argv[1:]
repo_ids = ("appstream", "baseos", "extras")
with dnf.Base() as base:
    conf = base.conf
    conf.read()
    conf.substitutions.update_from_etc(conf.installroot)
    conf.substitutions.setdefault("releasever", dnf.rpm.detect_releasever(conf.installroot))
    base.read_all_repos()
    repos = {repo.id: repo for repo in base.repos.iter_enabled()}
    require(tuple(sorted(repos)) == repo_ids, "enabled_repos")
    require(conf.substitutions.get("releasever") == "9", "releasever")
    require(conf.substitutions.get("basearch") == "aarch64", "basearch")
    print("DNF_RELEASEVER=" + conf.substitutions["releasever"])
    print("DNF_BASEARCH=" + conf.substitutions["basearch"])
    print("DNF_CONF_GPGCHECK=" + str(int(conf.gpgcheck)))
    print("DNF_CONF_REPO_GPGCHECK=" + str(int(conf.repo_gpgcheck)))
    require(conf.gpgcheck and not conf.repo_gpgcheck, "main_gpgcheck")
    print("ENABLED_REPO_IDS=" + ",".join(repo_ids))
    for name in repo_ids:
        repo = repos[name]
        if distro == "almalinux":
            mirrorlist = "https://mirrors.almalinux.org/mirrorlist/9/" + name
        else:
            upstream_name = {"appstream": "AppStream", "baseos": "BaseOS", "extras": "extras"}[name]
            mirrorlist = "https://mirrors.rockylinux.org/mirrorlist?arch=aarch64&repo=" + upstream_name + "-9"
        require(repo.mirrorlist == mirrorlist and not repo.metalink and not repo.baseurl, name + "_source")
        require(repo.gpgcheck and not repo.repo_gpgcheck and repo.sslverify, name + "_signature_policy")
        require(list(repo.gpgkey) == ["file://" + vendor_key], name + "_vendor_key")
        print(name.upper() + "_GPGCHECK=" + str(int(repo.gpgcheck)))
        print(name.upper() + "_REPO_GPGCHECK=" + str(int(repo.repo_gpgcheck)))
PY
}

root_shell_locked() {
    field=$(awk -F: '$1 == "root" { print $2 }' /etc/shadow 2>/dev/null || :)
    case "$field" in
        '!'*|'*'*) printf '1' ;;
        *) printf '0' ;;
    esac
}

rpm_state() {
    rpm -qa --qf "$query_format\n" > "$probe_dir/rpm-list" || reject 'rpm_database_unreadable'
    test -s "$probe_dir/rpm-list" || reject 'rpm_database_empty'
    emit RPM_COUNT "$(wc -l < "$probe_dir/rpm-list")"
    emit RPMDB_SHA256 "$(sort "$probe_dir/rpm-list" | sha256sum | cut -d ' ' -f 1)"
}

check_baseline() {
    test -r /etc/os-release || reject 'os_release_missing'
    mkdir -p "$probe_dir"
    emit OS_ID "$(os_value ID)"
    emit VERSION_ID "$(os_value VERSION_ID)"
    emit PID1_COMM "$(cat /proc/1/comm 2>/dev/null || echo unknown)"
    init_target=$(readlink -f /sbin/init 2>/dev/null || :)
    pid1_exe=$(readlink /proc/1/exe 2>/dev/null || :)
    emit INIT_TARGET "$init_target"
    emit PID1_EXE "$pid1_exe"
    require_native_init=0
    if [ "$init_target" = /usr/lib/systemd/systemd ] && [ "$init_target" = "$pid1_exe" ]; then
        require_native_init=1
    fi
    emit NATIVE_INIT "$require_native_init"
    emit SYSTEMD_NEVRA "$(rpm -q --qf "$query_format" systemd 2>/dev/null || :)"
    systemd_version=$(systemctl --version 2>/dev/null | awk 'NR == 1 {print $2}')
    emit SYSTEMD_VERSION "$systemd_version"
    emit SYSTEM_STATE "$(systemctl is-system-running 2>/dev/null || :)"
    emit MULTI_USER_ACTIVE "$(systemctl is-active multi-user.target 2>/dev/null || :)"
    emit AGENT_ACTIVE "$(systemctl is-active orchestella-guest-agent.service 2>/dev/null || :)"

    rpm_state
    dnf --version >/dev/null 2>&1 || reject 'dnf_missing'
    emit DNF_VERSION "$(dnf --version 2>/dev/null | awk 'NR == 1 {print $1}')"
    check_repo_policy

    emit ROOT_SHELL_LOCKED "$(root_shell_locked)"
    if uid=$(id -u orchdev 2>/dev/null); then
        emit INSTANCE_USER orchdev
        emit INSTANCE_USER_UID "$uid"
    else
        emit INSTANCE_USER absent
        emit INSTANCE_USER_UID 0
    fi
    emit GUEST_PAGE_SIZE "$(getconf PAGESIZE 2>/dev/null || :)"
    emit GUEST_NPROC "$(getconf _NPROCESSORS_ONLN 2>/dev/null || :)"
    emit GUEST_MEMTOTAL_KIB "$(awk '/^MemTotal:/ {print $2}' /proc/meminfo 2>/dev/null || :)"
    emit MEM_TOTAL_MB "$(awk '/^MemTotal:/ {printf "%d", $2 / 1024}' /proc/meminfo 2>/dev/null || :)"
    emit DISK_AVAIL_MB "$(df -Pm / 2>/dev/null | awk 'NR == 2 {print $4}')"
    emit ROOT_FSTYPE "$(findmnt -n -o FSTYPE -T / 2>/dev/null || :)"

    printf 'ORC_W0208_BASELINE_OK\n'
}

reject_dnf() {
    diagnostic=$(grep -E '(^Error:|Curl error|^Problem:)' "$log" | tail -n 1 | cut -c 1-100 || :)
    test -z "$diagnostic" || emit DNF_ERROR "$diagnostic"
    reject "$1"
}

query_nevra() {
    awk -v package="$1" '$1 == package && NF == 3 { print $2 }' "$probe_dir/repoquery"
}

query_repo() {
    awk -v package="$1" '$1 == package && NF == 3 { print $3 }' "$probe_dir/repoquery"
}

assert_official_query() {
    case "$2" in
        "$1"-*:*.*.aarch64|"$1"-*:*.aarch64) ;;
        *) reject 'dnf_repoquery_missing_nevra' ;;
    esac
    case "$3" in
        appstream|baseos|extras) ;;
        *) reject 'dnf_repoquery_unexpected_source' ;;
    esac
}

verify_download() {
    rpmkeys --dbpath "$keyring" --checksig --verbose "$1" > "$probe_dir/rpm-checksig" 2>&1 \
        || reject 'rpm_checksig_failed'
    signing_key=$(awk '
        {
            line = tolower($0)
            if (line ~ /signature, key id [0-9a-f]+: ok$/) {
                sub(/.*key id /, "", line)
                sub(/:.*/, "", line)
                print line
                exit
            }
        }' "$probe_dir/rpm-checksig")
    require_vendor_signer "$signing_key"
}

check_packages() {
    test "$(id -u)" = 0 || reject 'guest_root_required'
    command -v dnf >/dev/null 2>&1 || reject 'dnf_missing'
    check_repo_policy
    mkdir -p "$probe_dir"
    log=$probe_dir/dnf.log
    if rpm -q "$pkg_tree" >/dev/null 2>&1 || rpm -q "$pkg_cron" >/dev/null 2>&1; then
        reject 'validation_packages_already_installed'
    fi

    emit DNF_STEP refresh
    dnf -y --refresh makecache > "$log" 2>&1 || reject_dnf 'dnf_makecache_failed'
    emit DNF_STEP query
    dnf -q repoquery --available --arch aarch64 --latest-limit 1 \
        --queryformat '%{name} %{name}-%{epoch}:%{version}-%{release}.%{arch} %{reponame}' \
        "$pkg_tree" "$pkg_cron" > "$probe_dir/repoquery" 2>> "$log" || reject_dnf 'dnf_repoquery_failed'
    tree_nevra=$(query_nevra "$pkg_tree")
    tree_repo=$(query_repo "$pkg_tree")
    cronie_nevra=$(query_nevra "$pkg_cron")
    cronie_repo=$(query_repo "$pkg_cron")
    assert_official_query "$pkg_tree" "$tree_nevra" "$tree_repo"
    assert_official_query "$pkg_cron" "$cronie_nevra" "$cronie_repo"
    emit TREE_REPO "$tree_repo"
    emit CRONIE_REPO "$cronie_repo"

    transaction=$(mktemp -d "$probe_dir/transaction.XXXXXX")
    trap 'rm -rf "$transaction"' EXIT
    dl_dir=$transaction/downloads
    keyring=$transaction/keyring
    mkdir "$dl_dir" "$keyring"
    rpm --dbpath "$keyring" --import "$vendor_key" >> "$log" 2>&1 || reject 'rpm_vendor_key_unusable'
    emit DNF_STEP download
    dnf -y install --downloadonly --downloaddir "$dl_dir" "$tree_nevra" "$cronie_nevra" >> "$log" 2>&1 \
        || reject_dnf 'dnf_download_failed'

    download_count=0
    tree_signer=
    cronie_signer=
    : > "$transaction/verified"
    for rpm_file in "$dl_dir"/*.rpm; do
        test -f "$rpm_file" || reject 'dnf_download_missing_rpm'
        verify_download "$rpm_file"
        name=$(rpm -qp --qf '%{NAME}' "$rpm_file" 2>> "$log") || reject 'rpm_name_unreadable'
        nevra=$(rpm -qp --qf "$query_format" "$rpm_file" 2>> "$log") || reject 'rpm_nevra_unreadable'
        header=$(rpm -qp --qf '%{SHA256HEADER}' "$rpm_file" 2>> "$log") || reject 'rpm_header_digest_unreadable'
        test "$header" != '(none)' || reject 'rpm_header_digest_missing'
        case "$nevra" in
            "$tree_nevra") tree_signer=$signing_key ;;
            "$cronie_nevra") cronie_signer=$signing_key ;;
        esac
        printf '%s %s %s\n' "$name" "$nevra" "$header" >> "$transaction/verified"
        download_count=$((download_count + 1))
    done
    if [ -z "$tree_signer" ] || [ -z "$cronie_signer" ]; then
        reject 'dnf_requested_rpm_not_verified'
    fi
    test "$download_count" -gt 2 || reject 'dnf_no_dependency_installed'
    emit PKG_CHECKSIG_OK 1
    emit TREE_SIGNER_KEY_ID "$tree_signer"
    emit CRONIE_SIGNER_KEY_ID "$cronie_signer"
    emit SIGNED_TRANSACTION_COUNT "$download_count"

    emit DNF_STEP install
    dnf -y install "$tree_nevra" "$cronie_nevra" >> "$log" 2>&1 || reject_dnf 'dnf_install_failed'
    while read -r name nevra header; do
        actual=$(rpm -q --qf "$query_format %{SHA256HEADER}" "$name" 2>> "$log") \
            || reject 'rpm_dependency_not_installed'
        test "$actual" = "$nevra $header" || reject 'installed_rpm_identity_changed'
    done < "$transaction/verified"
    emit RPM_TRANSACTION_VERIFIED 1

    "$pkg_tree" --version >/dev/null 2>&1 || reject 'tree_exec_failed'
    emit TREE_RUNS_OK 1
    rpm -V "$pkg_tree" > "$transaction/rpm-verify" 2>&1 || reject 'rpm_verify_failed'
    test ! -s "$transaction/rpm-verify" || reject 'rpm_verify_dirty'
    emit RPM_VERIFY_CLEAN 1

    systemctl enable --now crond >> "$log" 2>&1 || reject 'crond_enable_failed'
    crond_pid=$(systemctl show -p MainPID --value crond 2>/dev/null || :)
    test "${crond_pid:-0}" -gt 0 || reject 'crond_pid_missing'
    emit CROND_PID "$crond_pid"

    (umask 077; cat /proc/sys/kernel/random/uuid > "$persist") || reject 'persist_write_failed'
    test -s "$persist" || reject 'persist_missing'
    emit DNF_STEP clean
    dnf -y clean packages >> "$log" 2>&1 || reject_dnf 'dnf_clean_failed'
    emit DNF_CACHE_ENTRIES "$(find /var/cache/dnf -name '*.rpm' 2>/dev/null | wc -l)"

    check_state
    printf 'ORC_W0208_PACKAGES_OK\n'
}

check_state() {
    test -s /etc/machine-id || reject 'machine_id_missing'
    test -s "$persist" || reject 'persist_missing_after_reboot'
    emit MACHINE_ID_SHA256 "$(sha256sum /etc/machine-id | cut -d ' ' -f 1)"
    boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null || :)
    test -n "$boot_id" || reject 'boot_id_missing'
    emit BOOT_ID_SHA256 "$(printf '%s' "$boot_id" | sha256sum | cut -d ' ' -f 1)"
    emit PERSIST_SHA256 "$(sha256sum "$persist" | cut -d ' ' -f 1)"
    rpm_state
    emit SYSTEMD_VERSION "$(systemctl --version 2>/dev/null | awk 'NR == 1 {print $2}')"
    tree_nevra=$(rpm -q --qf "$query_format" "$pkg_tree" 2>/dev/null) || reject 'tree_missing_after_reboot'
    cronie_nevra=$(rpm -q --qf "$query_format" "$pkg_cron" 2>/dev/null) || reject 'cronie_missing_after_reboot'
    emit TREE_NEVRA "$tree_nevra"
    emit CRONIE_NEVRA "$cronie_nevra"
    emit TREE_VERSION "$(rpm -q --qf '%{VERSION}-%{RELEASE}' "$pkg_tree")"
    crond_active=$(systemctl is-active crond 2>/dev/null || :)
    crond_enabled=$(systemctl is-enabled crond 2>/dev/null || :)
    test "$crond_active" = active || reject 'crond_inactive_after_reboot'
    test "$crond_enabled" = enabled || reject 'crond_not_enabled_after_reboot'
    "$pkg_tree" --version >/dev/null 2>&1 || reject 'tree_exec_failed'
    emit CROND_ACTIVE "$crond_active"
    emit CROND_ENABLED "$crond_enabled"
    printf 'ORC_W0208_STATE_OK\n'
}

check_selinux() {
    enforce=$(getenforce 2>/dev/null || echo absent)
    emit GETENFORCE "$enforce"
    if findmnt -n -t selinuxfs -M /sys/fs/selinux >/dev/null 2>&1; then
        emit SELINUXFS_PRESENT 1
    else
        emit SELINUXFS_PRESENT 0
    fi
    policy=$(rpm -q --qf "$query_format" selinux-policy-targeted 2>/dev/null) || policy=absent
    emit POLICY_PKG "$policy"
    lsm=$(cat /sys/kernel/security/lsm 2>/dev/null || :)
    emit LSM_LIST "${lsm:-absent}"
    if [ -r /etc/selinux/config ]; then
        emit SELINUX_CONFIG_MODE "$(awk -F= '$1 == "SELINUX" {print $2; exit}' /etc/selinux/config)"
        emit SELINUX_CONFIG_TYPE "$(awk -F= '$1 == "SELINUXTYPE" {print $2; exit}' /etc/selinux/config)"
    else
        emit SELINUX_CONFIG_MODE absent
        emit SELINUX_CONFIG_TYPE absent
    fi
    label=$(stat -c %C /usr/lib/systemd/systemd 2>/dev/null) || label=absent
    case "$label" in ''|'?') label=absent ;; esac
    emit INIT_SELINUX_LABEL "$label"
    printf 'ORC_W0208_SELINUX_OK\n'
}

case "${1-}" in
    baseline) check_baseline ;;
    packages) check_packages ;;
    state) check_state ;;
    selinux) check_selinux ;;
    *) reject 'unknown_check' ;;
esac
