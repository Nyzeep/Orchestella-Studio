#!/bin/sh
# ---------------------------------------------------------------------------
# W02·10 openSUSE Leap 16.1 ARM64 UML guest evidence probe.
#
# Runs inside the disposable ARM64 UML guest over the orchestrator PTY under
# strict POSIX /bin/sh using only base tools verified present on Leap 16.1
# (reads /proc/mounts directly). Raw outputs stay on stdout; single-line
# KEY=VALUE fields follow so the host runner can grade the stream.
#
#   w0210_opensuse_guest.sh baseline   systemd PID 1, HWCAP/ELF/glibc,
#                                      /proc/mounts & /etc/fstab, accounts, rpmdb
#   w0210_opensuse_guest.sh zypper     native zypper + default GPG policy,
#                                      pre-trusted refresh/download/checksig/install,
#                                      user persistence marker, clean --all
#   w0210_opensuse_guest.sh selinux    honest SELinux observation (and confined
#                                      allow/deny probe only if Enforcing)
#   w0210_opensuse_guest.sh state      post-ready persistent state snapshot
#   w0210_opensuse_guest.sh all        run baseline -> zypper -> selinux -> state
#
# Evidence markers (last line of each successful step):
#   ORC_W0210_BASELINE_OK
#   ORC_W0210_ZYPPER_OK
#   ORC_W0210_SELINUX_OK
#   ORC_W0210_STATE_OK
#   ORC_W0210_ALL_OK
# Failures print `ORC_W0210_FAILURE=<step>:<code>` and exit non-zero.
# ---------------------------------------------------------------------------
set -eu
export LC_ALL=C

probe_dir=/var/tmp/orchestella-w0210
rpmdb_path=/usr/lib/sysimage/rpm/Packages.db
query_format='%{NAME}-%{EPOCHNUM}:%{VERSION}-%{RELEASE}.%{ARCH}'
pkg_candidates="tree ncdu jq which"
pkg_leaf=""

fail_w0210() {
    printf 'ORC_W0210_FAILURE=%s:%s\n' "$1" "$2"
    exit 1
}

emit() {
    printf '%s=%s\n' "$1" "$(printf '%s' "$2" | tr -cd 'A-Za-z0-9_+.,:/=@%?&-')"
}

section() {
    printf '=== %s ===\n' "$1"
}

os_value() {
    sed -n "s/^$1=//p" /etc/os-release | head -n 1 | sed 's/^"//; s/"$//'
}

root_shell_locked() {
    field=$(grep '^root:' /etc/shadow 2>/dev/null | cut -d: -f2 || :)
    case "$field" in
        '!'*|'*'*) printf '1' ;;
        *) printf '0' ;;
    esac
}

detect_default_user() {
    if id -u orchdev >/dev/null 2>&1; then
        printf 'orchdev'
        return 0
    fi
    cand=$(awk -F: '$3 >= 1000 && $1 != "nobody" && $1 != "nfsnobody" { print $1; exit }' /etc/passwd 2>/dev/null || :)
    if [ -n "$cand" ]; then
        printf '%s' "$cand"
    else
        printf 'absent'
    fi
}

wait_system_ready() {
    waited=0
    state=""
    while [ "$waited" -lt 90 ]; do
        state=$(systemctl is-system-running 2>/dev/null || :)
        case "$state" in
            running|degraded|maintenance)
                printf '%s' "$state"
                return 0
                ;;
        esac
        sleep 2
        waited=$((waited + 2))
    done
    printf '%s' "${state:-unknown}"
}

rpm_state() {
    rpm -qa --qf "$query_format\n" > "$probe_dir/rpm-list" || fail_w0210 "$1" rpm_database_unreadable
    test -s "$probe_dir/rpm-list" || fail_w0210 "$1" rpm_database_empty
    emit RPM_COUNT "$(wc -l < "$probe_dir/rpm-list" | tr -d ' ')"
    emit RPMDB_SHA256 "$(sort "$probe_dir/rpm-list" | sha256sum | cut -d ' ' -f 1)"
}

check_fstab_ext4() {
    root_line=$(awk '$2 == "/" && $3 != "rootfs" { line=$3 " " $4 } END { if (line != "") print line }' /proc/mounts 2>/dev/null || :)
    if [ -z "$root_line" ]; then
        root_line=$(awk '$2 == "/" { line=$3 " " $4 } END { print line }' /proc/mounts 2>/dev/null || :)
    fi
    root_fstype=$(printf '%s' "$root_line" | awk '{ print $1 }')
    root_opts=$(printf '%s' "$root_line" | awk '{ print $2 }')
    emit ROOT_FSTYPE "${root_fstype:-unknown}"
    emit ROOT_MOUNT_OPTS "${root_opts:-unknown}"

    fstab_valid=1
    if [ "$root_fstype" != "ext4" ]; then
        fstab_valid=0
    fi
    case ",$root_opts," in
        *,rw,*) ;;
        *) fstab_valid=0 ;;
    esac

    if [ -r /etc/fstab ]; then
        emit FSTAB_PRESENT 1
        emit FSTAB_SHA256 "$(sha256sum /etc/fstab | cut -d ' ' -f 1)"
        fstab_root=$(awk '!/^[[:space:]]*#/ && NF >= 3 && $2 == "/" { print $1 "_" $2 "_" $3 "_" $4; exit }' /etc/fstab 2>/dev/null || :)
        emit FSTAB_ROOT_ENTRY "${fstab_root:-absent}"
        if awk '
            /^[[:space:]]*#/ || /^[[:space:]]*$/ { next }
            {
                spec = tolower($1)
                mp = tolower($2)
                fs = tolower($3)
                if (spec ~ /^(uuid|partuuid|label)=/ || fs ~ /^(btrfs|vfat|swap|xfs)$/ || mp == "swap" || mp == "/boot/efi") {
                    found = 1
                }
            }
            END { exit !found }
        ' /etc/fstab 2>/dev/null; then
            fstab_valid=0
        fi
    else
        emit FSTAB_PRESENT 0
        emit FSTAB_SHA256 absent
        emit FSTAB_ROOT_ENTRY absent
    fi
    emit FSTAB_VALID_FOR_EXT4 "$fstab_valid"
}

check_baseline() {
    test -r /etc/os-release || fail_w0210 baseline os_release_missing
    mkdir -p "$probe_dir"
    ready_state=$(wait_system_ready)
    printf '$ systemd settled as: %s\n' "$ready_state"

    section baseline
    printf '$ uname -a\n'
    uname -a || :
    printf '$ cat /proc/cmdline\n'
    cat /proc/cmdline 2>/dev/null || :
    printf '$ cat /etc/os-release\n'
    cat /etc/os-release 2>/dev/null || :
    printf '$ LD_SHOW_AUXV=1 /usr/bin/true\n'
    auxv_out=$(LD_SHOW_AUXV=1 /usr/bin/true 2>/dev/null || :)
    if [ -n "$auxv_out" ]; then
        printf '%s\n' "$auxv_out" | grep -E '^AT_(HWCAP|HWCAP2|PAGESZ|PLATFORM):' || :
    fi
    printf '$ rpm --version\n'
    rpm --version 2>/dev/null || :
    printf '$ zypper --version\n'
    zypper --version 2>/dev/null || :
    printf '$ readlink /proc/1/exe\n'
    readlink /proc/1/exe 2>/dev/null || :
    printf '$ systemctl is-system-running\n'
    systemctl is-system-running 2>/dev/null || :

    os_id=$(os_value ID)
    os_ver=$(os_value VERSION_ID)
    emit OS_ID "$os_id"
    emit OS_VERSION_ID "$os_ver"
    emit VERSION_ID "$os_ver"
    emit PRETTY_NAME "$(os_value PRETTY_NAME | tr ' ' '_')"
    emit OS_RELEASE_SHA256 "$(sha256sum /etc/os-release | cut -d ' ' -f 1)"
    emit KERNEL_RELEASE "$(uname -r)"
    arch=$(uname -m)
    emit ARCH "$arch"
    emit KERNEL_ARCH "$arch"
    emit CMDLINE_SHA256 "$(sha256sum /proc/cmdline | cut -d ' ' -f 1)"

    page_size=$(getconf PAGESIZE 2>/dev/null || getconf PAGE_SIZE 2>/dev/null || :)
    if [ -z "$page_size" ] && [ -n "$auxv_out" ]; then
        page_size=$(printf '%s\n' "$auxv_out" | awk '$1 == "AT_PAGESZ:" { print $2; exit }')
    fi
    emit GUEST_PAGE_SIZE "${page_size:-0}"

    elf_hwcap=$(printf '%s\n' "$auxv_out" | awk '$1 == "AT_HWCAP:" { print $2; exit }')
    elf_hwcap2=$(printf '%s\n' "$auxv_out" | awk '$1 == "AT_HWCAP2:" { print $2; exit }')
    case "$elf_hwcap" in
        ''|0x*|0X*) ;;
        *) elf_hwcap="0x$elf_hwcap" ;;
    esac
    case "$elf_hwcap2" in
        ''|0x*|0X*) ;;
        *) elf_hwcap2="0x$elf_hwcap2" ;;
    esac
    elf_platform=$(printf '%s\n' "$auxv_out" | awk '$1 == "AT_PLATFORM:" { print $2; exit }')
    cpu_features=$(sed -n 's/^Features[[:space:]]*:[[:space:]]*//p' /proc/cpuinfo 2>/dev/null | head -n 1 | tr -s ' ' ',' | sed 's/^,//; s/,$//')
    emit ELF_HWCAP "${elf_hwcap:-absent}"
    emit ELF_HWCAP2 "${elf_hwcap2:-0x0}"
    emit ELF_PLATFORM "${elf_platform:-$arch}"
    emit CPU_FEATURES "${cpu_features:-absent}"

    glibc_ver=""
    if command -v ldd >/dev/null 2>&1; then
        glibc_ver=$(ldd --version 2>/dev/null | head -n 1 | sed -n 's/.*[[:space:]]\([0-9][0-9.]*\)$/\1/p')
    fi
    if [ -z "$glibc_ver" ] && [ -x /lib64/libc.so.6 ]; then
        glibc_ver=$(/lib64/libc.so.6 2>/dev/null | head -n 1 | sed -n 's/.*release version \([0-9][0-9.]*\).*/\1/p')
    fi
    if [ -z "$glibc_ver" ]; then
        glibc_ver=$(rpm -q --qf '%{VERSION}' glibc 2>/dev/null || :)
    fi
    rpm_ver=$(rpm --version 2>/dev/null | head -n 1 | sed -n 's/.*[[:space:]]\([0-9][0-9.]*\).*/\1/p')
    zypper_ver=$(zypper --version 2>/dev/null | head -n 1 | sed -n 's/^zypper[[:space:]]\{1,\}\([0-9][0-9.]*\).*/\1/p')
    if [ -z "$zypper_ver" ]; then
        zypper_ver=$(zypper --version 2>/dev/null | head -n 1 | sed -n 's/.*[[:space:]]\([0-9][0-9.]*\).*/\1/p')
    fi
    emit GLIBC_VERSION "${glibc_ver:-absent}"
    emit RPM_VERSION "${rpm_ver:-absent}"
    emit ZYPPER_VERSION "${zypper_ver:-absent}"
    if [ -n "$glibc_ver" ] && [ -n "$rpm_ver" ] && [ -n "$zypper_ver" ] && /usr/bin/true; then
        emit CORE_ELF_OK 1
    else
        emit CORE_ELF_OK 0
        fail_w0210 baseline core_elf_failed
    fi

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
    failed_units=$(systemctl list-units --failed --no-legend --no-pager --plain 2>/dev/null | awk 'NF >= 1 { print $1 }' | tr '\n' ',' | sed 's/,$//')
    emit FAILED_UNITS "${failed_units:-none}"
    emit MULTI_USER_ACTIVE "$(systemctl is-active multi-user.target 2>/dev/null || :)"
    emit AGENT_ACTIVE "$(systemctl is-active orchestella-guest-agent.service 2>/dev/null || :)"
    emit AGENT_ENABLED "$(systemctl is-enabled orchestella-guest-agent.service 2>/dev/null || :)"

    check_fstab_ext4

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
    default_user=$(detect_default_user)
    emit DEFAULT_USER "$default_user"
    emit INSTANCE_USER "$default_user"
    if [ "$default_user" != "absent" ]; then
        emit INSTANCE_USER_UID "$(id -u "$default_user" 2>/dev/null || echo 0)"
    else
        emit INSTANCE_USER_UID 0
    fi

    boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null || :)
    test -n "$boot_id" || fail_w0210 baseline boot_id_missing
    emit BOOT_ID "$boot_id"
    emit BOOT_ID_SHA256 "$(printf '%s' "$boot_id" | sha256sum | cut -d ' ' -f 1)"
    test -s /etc/machine-id || fail_w0210 baseline machine_id_missing
    emit MACHINE_ID_SHA256 "$(sha256sum /etc/machine-id | cut -d ' ' -f 1)"

    test -f "$rpmdb_path" || fail_w0210 baseline rpmdb_path_missing
    emit RPMDB_PATH "$rpmdb_path"
    rpm_state baseline

    anomalies=$(find / -xdev -maxdepth 6 \
        \( -path /proc -o -path /sys -o -path /dev -o -path /run \) -prune -o \
        \( -nouser -o -nogroup \) -print 2>/dev/null | wc -l | tr -d ' ')
    emit UID_GID_ANOMALY_COUNT "$anomalies"

    nproc_val=$(getconf _NPROCESSORS_ONLN 2>/dev/null || grep -c '^processor[[:space:]]*:' /proc/cpuinfo 2>/dev/null || echo 0)
    emit NPROC "$nproc_val"
    emit GUEST_NPROC "$nproc_val"
    memtotal_kib=$(sed -n 's/^MemTotal:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo 2>/dev/null | head -n 1)
    memavail_kib=$(sed -n 's/^MemAvailable:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo 2>/dev/null | head -n 1)
    emit MEM_TOTAL_KIB "$memtotal_kib"
    emit GUEST_MEMTOTAL_KIB "$memtotal_kib"
    emit MEM_AVAILABLE_KIB "$memavail_kib"
    if [ -n "$memtotal_kib" ] && [ -n "$memavail_kib" ] && [ "$memtotal_kib" -ge "$memavail_kib" ]; then
        emit MEM_USED_KIB "$((memtotal_kib - memavail_kib))"
        emit MEM_TOTAL_MB "$((memtotal_kib / 1024))"
    else
        emit MEM_USED_KIB ""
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

    printf 'ORC_W0210_BASELINE_OK\n'
}

classify_zypper_failure() {
    log_file=$1
    if grep -Eiq 'timed out|timeout|could not resolve host|connection refused|network is unreachable|download \(curl\) error' "$log_file" 2>/dev/null; then
        printf 'NETWORK_TIMEOUT'
    elif grep -Eiq 'status code: 404|404 not found|valid metadata not found|repository .* is invalid|expired' "$log_file" 2>/dev/null; then
        printf 'REPO_EXPIRED_OR_404'
    elif grep -Eiq 'wrong arch|wrong architecture|x86_64|no provider of .*aarch64|architecture .* not compatible' "$log_file" 2>/dev/null; then
        printf 'WRONG_ARCH_OR_REPO'
    elif grep -Eiq 'badsig|bad signature|package .* is broken|signature verification failed for .*\.rpm' "$log_file" 2>/dev/null; then
        printf 'PKG_SIGNATURE_FAILED'
    elif grep -Eiq 'public key|nokey|unknown key|key verification|key is not trusted|signature verification failed' "$log_file" 2>/dev/null; then
        printf 'GPG_KEY_VERIFY_FAILED'
    elif grep -Eiq 'permission denied|root privileges are required|read-only file system' "$log_file" 2>/dev/null; then
        printf 'PERMISSION_DENIED'
    elif grep -Eiq 'digest verification failed|checksum|repomd\.xml|primary\.xml|media\.1|metadata' "$log_file" 2>/dev/null; then
        printf 'METADATA_CHECKSUM_FAILED'
    else
        printf 'UNKNOWN'
    fi
}

is_trusted_leap_key_id() {
    case "$1" in
        29b700a4|09d9ea69|287a0027|3fa1d6ce|39db7c82|25db7ae0) return 0 ;;
        *) return 1 ;;
    esac
}

known_leap_fingerprint() {
    case "$1" in
        29b700a4) printf 'ad485664e901b867051ab15f35a2f86e29b700a4' ;;
        09d9ea69) printf '1c59d66fcd52563a16933dbcfec28eaf09d9ea69' ;;
        287a0027) printf 'bf3f9a67d3a2ff98a73f5e07488c583d287a0027' ;;
        3fa1d6ce) printf '7f009157b127b994d5cfbe76f74f09bc3fa1d6ce' ;;
        39db7c82) printf 'feab502539d846db2c0961ca70af9e8139db7c82' ;;
        25db7ae0) printf 'f044c2c507a1262b538aaadd8a49eb0325db7ae0' ;;
        *) printf '' ;;
    esac
}

signer_fingerprint() {
    tr 'A-Z' 'a-z' < "$1" 2>/dev/null \
        | sed -n 's/.*key \(id\|fingerprint\)[ :=]*\([0-9a-f][0-9a-f]*\):.*ok[[:space:]]*$/\2/p' \
        | head -n 1
}

signer_key_id() {
    raw=$(signer_fingerprint "$1")
    printf '%s' "$raw" | sed 's/.*\(.\{8\}\)$/\1/'
}

resolve_full_fingerprint() {
    raw_fp=$1
    short_id=$2
    if [ "${#raw_fp}" -eq 40 ]; then
        printf '%s' "$raw_fp"
        return 0
    fi
    if command -v gpg >/dev/null 2>&1; then
        for asc in /usr/lib/rpm/gnupg/keys/gpg-pubkey-"$short_id"*.asc; do
            if [ -f "$asc" ]; then
                fp=$(gpg --show-keys --with-colons "$asc" 2>/dev/null | awk -F: '$1 == "fpr" { print tolower($10); exit }')
                if [ "${#fp}" -eq 40 ]; then
                    printf '%s' "$fp"
                    return 0
                fi
            fi
        done
    fi
    known_leap_fingerprint "$short_id"
}

check_zypp_policy() {
    if [ -f /etc/zypp/zypp.conf ]; then
        zypp_conf=/etc/zypp/zypp.conf
    elif [ -f /usr/etc/zypp/zypp.conf ]; then
        zypp_conf=/usr/etc/zypp/zypp.conf
    else
        zypp_conf=absent
    fi
    emit ZYPP_CONF_PATH "$zypp_conf"

    gpg_effective=1
    for cfg in /etc/zypp/zypp.conf /usr/etc/zypp/zypp.conf /etc/zypp/zypp.conf.d/*.conf /usr/etc/zypp/zypp.conf.d/*.conf; do
        [ -f "$cfg" ] || continue
        if grep -Eiq '^[[:space:]]*(gpgcheck|repo_gpgcheck|pkg_gpgcheck)[[:space:]]*=[[:space:]]*(0|no|false|off)[[:space:]]*$' "$cfg" 2>/dev/null; then
            gpg_effective=0
        fi
    done
    emit ZYPP_GPGCHECK_EFFECTIVE "$gpg_effective"
    test "$gpg_effective" = 1 || fail_w0210 zypper zypp_gpgcheck_disabled

    printf '$ zypper --non-interactive repos -d\n'
    zypper --non-interactive repos -d 2>&1 || :

    enabled_list=""
    repo_count=0
    all_gpg=1
    url_ok=1
    for rf in /etc/zypp/repos.d/*.repo; do
        [ -f "$rf" ] || continue
        eval "$(awk '
            function flush_sec() {
                if (sec == "") return
                if (en == "1" || en == "true" || en == "yes") {
                    printf "enabled_list=\"${enabled_list:+$enabled_list,}%s\"\n", sec
                    printf "repo_count=$((repo_count + 1))\n"
                    if (gpg == "0" || gpg == "no" || gpg == "false" || gpg == "off" \
                        || rgpg == "0" || rgpg == "no" || rgpg == "false" || rgpg == "off" \
                        || pgpg == "0" || pgpg == "no" || pgpg == "false" || pgpg == "off") {
                        printf "all_gpg=0\n"
                    }
                    if (url !~ /^https?:\/\// || url ~ /\/15\.6\// || url ~ /x86_64/) {
                        printf "url_ok=0\n"
                    }
                }
            }
            /^[[:space:]]*\[[^]]+\][[:space:]]*$/ {
                flush_sec()
                sec = $0
                sub(/^[[:space:]]*\[/, "", sec)
                sub(/\][[:space:]]*$/, "", sec)
                en = "0"; gpg = ""; rgpg = ""; pgpg = ""; url = ""
                next
            }
            /^[[:space:]]*[#;]/ || /^[[:space:]]*$/ { next }
            {
                line = $0
                sub(/^[[:space:]]*/, "", line)
                idx = index(line, "=")
                if (idx == 0) next
                k = tolower(substr(line, 1, idx - 1))
                v = substr(line, idx + 1)
                gsub(/[[:space:]]/, "", k)
                sub(/^[[:space:]]*/, "", v)
                sub(/[[:space:]]*$/, "", v)
                vl = tolower(v)
                if (k == "enabled") en = vl
                else if (k == "gpgcheck") gpg = vl
                else if (k == "repo_gpgcheck") rgpg = vl
                else if (k == "pkg_gpgcheck") pgpg = vl
                else if (k == "baseurl" || k == "mirrorlist") { if (url == "") url = v }
            }
            END { flush_sec() }
        ' "$rf")"
    done

    sorted_repos=$(printf '%s' "$enabled_list" | tr ',' '\n' | sed '/^$/d' | sort | tr '\n' ',' | sed 's/,$//')
    test -n "$sorted_repos" || fail_w0210 zypper no_enabled_repository
    emit ENABLED_REPOS "$sorted_repos"
    emit REPO_COUNT "$repo_count"
    emit ALL_ENABLED_GPGCHECK "$all_gpg"
    if [ "$url_ok" = 1 ]; then
        emit REPO_URL_CHECK ok
    else
        emit REPO_URL_CHECK invalid
        fail_w0210 zypper WRONG_ARCH_OR_REPO
    fi
    test "$all_gpg" = 1 || fail_w0210 zypper repo_gpgcheck_disabled
}

zypper_cache_rpm_count() {
    if [ -d /var/cache/zypp/packages ]; then
        find /var/cache/zypp/packages -name '*.rpm' 2>/dev/null | wc -l | tr -d ' '
    else
        printf '0'
    fi
}

zypper_cache_bytes() {
    if [ -d /var/cache/zypp ]; then
        kib=$(du -sk /var/cache/zypp 2>/dev/null | head -n 1 | cut -f1 | tr -d ' ')
        printf '%s' "$((${kib:-0} * 1024))"
    else
        printf '0'
    fi
}

check_zypper() {
    test "$(id -u)" = 0 || fail_w0210 zypper PERMISSION_DENIED
    mkdir -p "$probe_dir"
    log=$probe_dir/zypper.log
    : > "$log"

    section zypper
    zypper_path=$(command -v zypper 2>/dev/null || :)
    test -n "$zypper_path" || fail_w0210 zypper zypper_missing
    zypper_resolved=$(readlink -f "$zypper_path" 2>/dev/null || printf '%s' "$zypper_path")
    case "$zypper_resolved" in
        */zypper) ;;
        *) fail_w0210 zypper "zypper_invalid_path:$zypper_resolved" ;;
    esac
    emit ZYPPER_PATH "$zypper_path"
    emit ZYPPER_RESOLVED "$zypper_resolved"

    printf '$ zypper --version\n'
    zypper --version 2>/dev/null | head -n 2 || :
    zypper_ver=$(zypper --version 2>/dev/null | head -n 1 | sed -n 's/^zypper[[:space:]]\{1,\}\([0-9][0-9.]*\).*/\1/p')
    if [ -z "$zypper_ver" ]; then
        zypper_ver=$(zypper --version 2>/dev/null | head -n 1 | sed -n 's/.*[[:space:]]\([0-9][0-9.]*\).*/\1/p')
    fi
    test -n "$zypper_ver" || fail_w0210 zypper zypper_version_unreadable
    emit ZYPPER_VERSION "$zypper_ver"
    zypper_nevra=$(rpm -q --qf "$query_format" zypper 2>/dev/null || :)
    test -n "$zypper_nevra" || fail_w0210 zypper zypper_rpm_missing
    emit ZYPPER_RPM_NEVRA "$zypper_nevra"

    check_zypp_policy

    emit ZYPPER_STEP refresh
    zypper --non-interactive refresh >> "$log" 2>&1 \
        || fail_w0210 zypper "$(classify_zypper_failure "$log")"

    for candidate in $pkg_candidates; do
        if rpm -q "$candidate" >/dev/null 2>&1; then
            continue
        fi
        if zypper --non-interactive --no-refresh se -s -x -t package -r openSUSE:repo-oss "$candidate" 2>/dev/null \
            | grep -Eq '\|[[:space:]]*(aarch64|noarch)[[:space:]]*\|'; then
            pkg_leaf=$candidate
            break
        fi
    done
    if [ -z "$pkg_leaf" ]; then
        for candidate in $pkg_candidates; do
            if rpm -q "$candidate" >/dev/null 2>&1; then
                continue
            fi
            if zypper --non-interactive --no-refresh se -s -x -t package "$candidate" 2>/dev/null \
                | grep -Eq '\|[[:space:]]*(aarch64|noarch)[[:space:]]*\|'; then
                pkg_leaf=$candidate
                break
            fi
        done
    fi
    test -n "$pkg_leaf" || fail_w0210 zypper no_leaf_package_available
    printf '%s' "$pkg_leaf" > "$probe_dir/leaf-package"
    emit PKG_NAME "$pkg_leaf"
    emit PKG_LEAF "$pkg_leaf"

    transaction=$(mktemp -d "$probe_dir/transaction.XXXXXX") || fail_w0210 zypper mktemp_failed
    trap 'rm -rf "$transaction"' EXIT

    emit ZYPPER_STEP download
    rm -rf /var/cache/zypp/packages
    mkdir -p /var/cache/zypp/packages
    zypper --non-interactive --pkg-cache-dir /var/cache/zypp/packages install --download-only --no-recommends "$pkg_leaf" >> "$log" 2>&1 \
        || fail_w0210 zypper "$(classify_zypper_failure "$log")"

    find /var/cache/zypp/packages -type f -name '*.rpm' 2>/dev/null | sort > "$transaction/rpms.list"
    download_count=$(wc -l < "$transaction/rpms.list" | tr -d ' ')
    test "${download_count:-0}" -ge 1 || fail_w0210 zypper zypper_download_missing_rpm

    pkg_signer=""
    pkg_fingerprint=""
    signer_ids=""
    while IFS= read -r rpm_file; do
        test -f "$rpm_file" || continue
        rpmkeys --checksig --verbose "$rpm_file" > "$transaction/one-checksig" 2>&1 \
            || fail_w0210 zypper "$(classify_zypper_failure "$transaction/one-checksig")"
        signer=$(signer_key_id "$transaction/one-checksig")
        raw_fp=$(signer_fingerprint "$transaction/one-checksig")
        test -n "$signer" || fail_w0210 zypper PKG_SIGNATURE_FAILED
        is_trusted_leap_key_id "$signer" || fail_w0210 zypper GPG_KEY_VERIFY_FAILED
        full_fp=$(resolve_full_fingerprint "$raw_fp" "$signer")
        case " $signer_ids " in
            *" $signer "*) ;;
            *) if [ -z "$signer_ids" ]; then signer_ids=$signer; else signer_ids="$signer_ids $signer"; fi ;;
        esac
        rpm_name=$(rpm -qp --qf '%{NAME}' "$rpm_file" 2>> "$log" || :)
        if [ "$rpm_name" = "$pkg_leaf" ]; then
            pkg_signer=$signer
            pkg_fingerprint=$full_fp
        fi
    done < "$transaction/rpms.list"
    test -n "$pkg_signer" || fail_w0210 zypper requested_rpm_not_verified
    emit RPMKEYS_OK 1
    emit DOWNLOAD_RPM_COUNT "$download_count"
    emit PKG_SIGNER_KEY_ID "$pkg_signer"
    emit PKG_SIGNER_FINGERPRINT "$pkg_fingerprint"
    emit RPM_SIGNER_KEY_IDS "$(printf '%s' "$signer_ids" | tr ' ' ',')"

    emit ZYPPER_STEP install
    zypper --non-interactive install --no-recommends "$pkg_leaf" >> "$log" 2>&1 \
        || fail_w0210 zypper "$(classify_zypper_failure "$log")"

    pkg_nevra=$(rpm -q --qf "$query_format" "$pkg_leaf" 2>> "$log") || fail_w0210 zypper rpm_not_installed
    emit PKG_NEVRA "$pkg_nevra"
    pkg_repo_name=$(zypper --non-interactive --no-refresh info "$pkg_leaf" 2>/dev/null \
        | sed -n 's/^Repository[[:space:]]*:[[:space:]]*//p' | head -n 1 | sed 's/[[:space:]]*$//')
    pkg_repo=$(zypper --non-interactive repos 2>/dev/null | awk -F'|' -v target="$pkg_repo_name" '
        NR > 2 {
            a = $2; n = $3
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", a)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", n)
            if (n == target && a != "") { print a; exit }
        }
    ')
    if [ -z "$pkg_repo" ]; then
        pkg_repo=$pkg_repo_name
    fi
    emit PKG_REPO "${pkg_repo:-unknown}"

    "$pkg_leaf" --version >/dev/null 2>&1 || fail_w0210 zypper pkg_exec_failed
    emit PKG_EXEC_OK 1

    emit ZYPPER_STEP verify
    rpm -V "$pkg_leaf" > "$transaction/rpm-verify" 2>&1 || fail_w0210 zypper rpm_verify_failed
    test ! -s "$transaction/rpm-verify" || fail_w0210 zypper rpm_verify_dirty
    emit PKG_VERIFY_CLEAN 1

    pkg_qf=$(rpm -q --qf "$query_format %{SHA256HEADER}" "$pkg_leaf" 2>/dev/null) || fail_w0210 zypper pkg_query_failed
    emit PKG_QF_SHA256 "$(printf '%s' "$pkg_qf" | sha256sum | cut -d ' ' -f 1)"
    emit PKG_HEADER_SHA256 "$(printf '%s' "$pkg_qf" | sed 's/.* //')"

    default_user=$(detect_default_user)
    if [ "$default_user" != "absent" ] && [ -d "/home/$default_user" ]; then
        user_data_file="/home/$default_user/.orchestella-w0210-user-data"
    else
        user_data_file="$probe_dir/user-data"
    fi
    printf 'W0210_OPENSUSE_PERSIST_%s_%s\n' "$pkg_nevra" "$(cat /etc/machine-id 2>/dev/null || echo nomachineid)" > "$user_data_file"
    if [ "$default_user" != "absent" ] && [ -d "/home/$default_user" ]; then
        chown "$default_user":"$default_user" "$user_data_file" 2>/dev/null || :
    fi
    chmod 0644 "$user_data_file" 2>/dev/null || :
    printf '%s' "$user_data_file" > "$probe_dir/user-data-path"
    emit USER_DATA_PATH "$user_data_file"
    emit USER_DATA_SHA256 "$(sha256sum "$user_data_file" | cut -d ' ' -f 1)"

    emit ZYPPER_STEP clean
    zypper --non-interactive clean --all >> "$log" 2>&1 || fail_w0210 zypper zypper_clean_failed
    residual_rpms=$(zypper_cache_rpm_count)
    emit ZYPPER_CACHE_RPM_COUNT "$residual_rpms"
    emit ZYPPER_CACHE_ENTRIES "$residual_rpms"
    emit ZYPPER_CACHE_BYTES "$(zypper_cache_bytes)"
    test "$residual_rpms" = 0 || fail_w0210 zypper zypper_cache_not_clean

    rpm -qa --qf "$query_format\n" > "$probe_dir/rpm-list-after" || fail_w0210 zypper rpm_database_unreadable
    rpm_count_after=$(wc -l < "$probe_dir/rpm-list-after" | tr -d ' ')
    rpmdb_sha_after=$(sort "$probe_dir/rpm-list-after" | sha256sum | cut -d ' ' -f 1)
    emit RPM_COUNT "$rpm_count_after"
    emit RPM_COUNT_AFTER "$rpm_count_after"
    emit RPMDB_SHA256 "$rpmdb_sha_after"
    emit RPMDB_SHA256_AFTER "$rpmdb_sha_after"

    printf 'ORC_W0210_ZYPPER_OK\n'
}

check_selinux() {
    mkdir -p "$probe_dir"
    section selinux
    printf '$ ls -Zd / /usr/bin/passwd /etc/shadow\n'
    ls -Zd / /usr/bin/passwd /etc/shadow 2>&1 || :
    printf '$ cat /sys/kernel/security/lsm\n'
    cat /sys/kernel/security/lsm 2>/dev/null || :
    printf '$ getenforce\n'
    getenforce 2>/dev/null || :

    if [ -f /etc/selinux/config ]; then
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
        enforce=""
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
    if awk '$2 == "/sys/fs/selinux" { found=1 } END { exit !found }' /proc/mounts 2>/dev/null; then
        selinuxfs=1
    else
        selinuxfs=0
    fi
    emit SELINUXFS_MOUNTED "$selinuxfs"
    case "$lsm" in
        *selinux*) kernel_selinux=1 ;;
        *) kernel_selinux=0 ;;
    esac
    emit SELINUX_KERNEL_SUPPORT "$kernel_selinux"

    if policy_pkg=$(rpm -q --qf "$query_format" selinux-policy-targeted 2>/dev/null); then
        :
    elif policy_pkg=$(rpm -q --qf "$query_format" selinux-policy 2>/dev/null); then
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
        policy_present=0
    else
        policy_present=1
    fi
    emit SELINUX_POLICY_PRESENT "$policy_present"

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

    sample=$probe_dir/selinux-sample
    ls -1 /usr/bin 2>/dev/null | head -n 200 > "$sample" || :
    sampled=$(wc -l < "$sample" | tr -d ' ')
    emit SELINUX_LABELED_DENOM "$sampled"
    emit SELINUX_LABEL_SAMPLE_SIZE "$sampled"
    labeled=0
    if command -v getfattr >/dev/null 2>&1; then
        emit SELINUX_LABEL_TOOL getfattr
        while IFS= read -r name; do
            test -n "$name" || continue
            if getfattr -m - -d "/usr/bin/$name" 2>/dev/null | grep -q '^security\.selinux='; then
                labeled=$((labeled + 1))
            fi
        done < "$sample"
    else
        emit SELINUX_LABEL_TOOL stat
        while IFS= read -r name; do
            test -n "$name" || continue
            ctx=$(stat -c %C "/usr/bin/$name" 2>/dev/null || :)
            case "$ctx" in
                ''|'?'|'(null)') ;;
                *) labeled=$((labeled + 1)) ;;
            esac
        done < "$sample"
    fi
    emit SELINUX_LABELED_SAMPLE "$labeled"
    if [ "$labeled" -gt 0 ] 2>/dev/null; then
        emit SELINUX_LABELS_PRESENT 1
    else
        emit SELINUX_LABELS_PRESENT 0
    fi

    if [ "$kernel_selinux" = 1 ] && [ "$selinuxfs" = 1 ] && [ "$enforce" = "Enforcing" ]; then
        allow_ok=0
        deny_ok=0
        if command -v runcon >/dev/null 2>&1 && command -v chcon >/dev/null 2>&1; then
            test_dir=$(mktemp -d "$probe_dir/selinux-confined.XXXXXX") || test_dir=""
            if [ -n "$test_dir" ]; then
                printf 'allow-check\n' > "$test_dir/allow.txt"
                printf 'deny-check\n' > "$test_dir/deny.txt"
                chcon -t tmp_t "$test_dir/allow.txt" 2>/dev/null || :
                chcon -t shadow_t "$test_dir/deny.txt" 2>/dev/null || :
                if runcon -t httpd_t -- cat "$test_dir/allow.txt" >/dev/null 2>&1 \
                    || runcon -t unconfined_t -- cat "$test_dir/allow.txt" >/dev/null 2>&1; then
                    allow_ok=1
                fi
                if ! runcon -t httpd_t -- cat "$test_dir/deny.txt" >/dev/null 2>&1; then
                    deny_ok=1
                fi
                rm -rf "$test_dir"
            fi
        fi
        emit SELINUX_CONFINED_ALLOW_OK "$allow_ok"
        emit SELINUX_CONFINED_DENY_OK "$deny_ok"
        if [ "$allow_ok" = 1 ] && [ "$deny_ok" = 1 ]; then
            emit SELINUX_STATUS enforcing_verified
        else
            emit SELINUX_STATUS enforcing_access_unproven
        fi
    else
        emit SELINUX_CONFINED_ALLOW_OK not_applicable
        emit SELINUX_CONFINED_DENY_OK not_applicable
        if [ "$kernel_selinux" != 1 ]; then
            emit SELINUX_STATUS not_applicable_kernel_unsupported
        elif [ "$policy_present" != 1 ]; then
            emit SELINUX_STATUS not_applicable_policy_absent
        else
            emit SELINUX_STATUS not_applicable_not_enforcing
        fi
    fi

    printf 'ORC_W0210_SELINUX_OK\n'
}

check_state() {
    wait_system_ready >/dev/null
    mkdir -p "$probe_dir"
    pkg_leaf=$(cat "$probe_dir/leaf-package" 2>/dev/null || :)
    test -n "$pkg_leaf" || fail_w0210 state leaf_package_unknown
    test -s /etc/machine-id || fail_w0210 state machine_id_missing

    section state
    printf '$ cat /proc/sys/kernel/random/boot_id\n'
    cat /proc/sys/kernel/random/boot_id 2>/dev/null || :
    printf '$ cat /proc/uptime\n'
    cat /proc/uptime 2>/dev/null || :
    printf '$ systemctl is-active orchestella-guest-agent\n'
    systemctl is-active orchestella-guest-agent.service 2>/dev/null || :

    boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null || :)
    test -n "$boot_id" || fail_w0210 state boot_id_missing
    emit BOOT_ID "$boot_id"
    emit BOOT_ID_SHA256 "$(printf '%s' "$boot_id" | sha256sum | cut -d ' ' -f 1)"
    emit MACHINE_ID_SHA256 "$(sha256sum /etc/machine-id | cut -d ' ' -f 1)"
    emit RPMDB_PATH "$rpmdb_path"
    rpm_state state

    pkg_nevra=$(rpm -q --qf "$query_format" "$pkg_leaf" 2>/dev/null) || fail_w0210 state pkg_missing
    emit PKG_NAME "$pkg_leaf"
    emit PKG_NEVRA "$pkg_nevra"
    pkg_qf=$(rpm -q --qf "$query_format %{SHA256HEADER}" "$pkg_leaf" 2>/dev/null) || fail_w0210 state pkg_query_failed
    emit PKG_QF_SHA256 "$(printf '%s' "$pkg_qf" | sha256sum | cut -d ' ' -f 1)"
    emit PKG_HEADER_SHA256 "$(printf '%s' "$pkg_qf" | sed 's/.* //')"
    "$pkg_leaf" --version >/dev/null 2>&1 || fail_w0210 state pkg_exec_failed
    emit PKG_EXEC_OK 1
    rpm -V "$pkg_leaf" >/dev/null 2>&1 || fail_w0210 state pkg_verify_dirty
    emit PKG_VERIFY_CLEAN 1

    user_data_file=$(cat "$probe_dir/user-data-path" 2>/dev/null || :)
    test -n "$user_data_file" && test -r "$user_data_file" || fail_w0210 state user_data_missing
    emit USER_DATA_PATH "$user_data_file"
    emit USER_DATA_SHA256 "$(sha256sum "$user_data_file" | cut -d ' ' -f 1)"

    check_fstab_ext4

    emit ZYPPER_CACHE_BYTES "$(zypper_cache_bytes)"
    emit ZYPPER_CACHE_RPM_COUNT "$(zypper_cache_rpm_count)"

    emit AGENT_ACTIVE "$(systemctl is-active orchestella-guest-agent.service 2>/dev/null || :)"
    emit AGENT_ENABLED "$(systemctl is-enabled orchestella-guest-agent.service 2>/dev/null || :)"
    emit SYSTEM_STATE "$(systemctl is-system-running 2>/dev/null || :)"
    failed_units=$(systemctl list-units --failed --no-legend --no-pager --plain 2>/dev/null | awk 'NF >= 1 { print $1 }' | tr '\n' ',' | sed 's/,$//')
    emit FAILED_UNITS "${failed_units:-none}"
    if command -v getenforce >/dev/null 2>&1; then
        state_selinux=$(getenforce 2>/dev/null || echo absent)
    else
        state_selinux=absent
    fi
    if [ -d /sys/fs/selinux ] || grep -qw selinux /sys/kernel/security/lsm 2>/dev/null; then
        state_selinux_kernel=1
    else
        state_selinux_kernel=0
    fi
    emit SELINUX_MODE "$state_selinux"
    emit SELINUX_KERNEL_SUPPORT "$state_selinux_kernel"
    memtotal_kib=$(sed -n 's/^MemTotal:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo 2>/dev/null | head -n 1)
    memavail_kib=$(sed -n 's/^MemAvailable:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo 2>/dev/null | head -n 1)
    emit MEM_TOTAL_KIB "$memtotal_kib"
    emit MEM_AVAILABLE_KIB "$memavail_kib"
    if [ -n "$memtotal_kib" ] && [ -n "$memavail_kib" ] && [ "$memtotal_kib" -ge "$memavail_kib" ]; then
        emit MEM_USED_KIB "$((memtotal_kib - memavail_kib))"
    else
        emit MEM_USED_KIB ""
    fi
    emit LOADAVG_1M "$(cut -d ' ' -f 1 /proc/loadavg 2>/dev/null || :)"
    emit DISK_AVAIL_MB "$(df -Pm / 2>/dev/null | sed -n '2p' | tr -s ' ' | cut -d ' ' -f4)"
    emit UPTIME_SECONDS "$(cut -d ' ' -f 1 /proc/uptime 2>/dev/null | cut -d '.' -f 1)"

    printf 'ORC_W0210_STATE_OK\n'
}

check_all() {
    check_baseline
    check_zypper
    check_selinux
    check_state
    printf 'ORC_W0210_ALL_OK\n'
}

case "${1-}" in
    baseline) check_baseline ;;
    zypper) check_zypper ;;
    selinux) check_selinux ;;
    state) check_state ;;
    all) check_all ;;
    *) fail_w0210 dispatch unknown_check ;;
esac
