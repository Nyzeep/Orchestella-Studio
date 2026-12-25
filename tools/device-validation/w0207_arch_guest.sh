#!/bin/sh
# W02·07 / R13. Only the run-specific Arch QA guest may start a transaction.
set -eu
export LC_ALL=C
umask 077

probe_dir=/var/tmp/orchestella-w0207
package=tree
instance_user=orchdev
instance_home="/home/$instance_user"
persist="$instance_home/w0207-persist.txt"
config="$probe_dir/pacman.conf"
cache=/var/cache/pacman/pkg
mirror=/run/w0207-cache
state_file="$probe_dir/upgrade-state.env"
backup_dir="$probe_dir/pre-upgrade-backup"
db_lock=/var/lib/pacman/db.lck
min_free_kib=${W0207_MIN_FREE_KIB:-524288}
free_margin_kib=${W0207_FREE_MARGIN_KIB:-262144}
run_token=${1-}
mode=${2-}
cache_digest=${3-}

current_stage=INIT
phase_class=init
install_started=0
backup_ready=0
verified_packages=0
last_failure=NONE
last_retry_safe=0
last_recovery=NONE
last_remaining=none
pacman_pid=
heartbeat=
mirror_mounted=0
in_failure=0

# Vetted HTTPS Arch Linux ARM mirrors (2026-12-25 HEAD probe: 200 OK, TLS valid).
# Plaintext HTTP and mirror.archlinuxarm.org (TLS cert hostname mismatch) are excluded.
is_allowed_https_server() {
    case "$1" in
        "https://ca.us.mirror.archlinuxarm.org/aarch64/$2" | \
        "https://fl.us.mirror.archlinuxarm.org/aarch64/$2" | \
        "https://de3.mirror.archlinuxarm.org/aarch64/$2")
            return 0
            ;;
        *)
            return 1
            ;;
    esac
}

db_lock_present() {
    if [ -e "$db_lock" ] || [ -L "$db_lock" ]; then
        printf '1\n'
    else
        printf '0\n'
    fi
}

active_pacman_pid() {
    if command -v pgrep >/dev/null 2>&1; then
        pgrep -x pacman 2>/dev/null | head -n 1 || :
    fi
}

recovery_hint_for() {
    case "$1" in
        NONE) printf 'NONE|none\n' ;;
        LOW_DISK_SPACE) printf 'FREE_DISK_SPACE|free disk space on / and re-run preflight before downloading\n' ;;
        BAD_SIGNATURE) printf 'CHECK_MIRROR_OR_TLS|do not bypass signatures; verify keyring, TLS mirror and re-download affected packages\n' ;;
        MIRROR_UNREACHABLE) printf 'CHECK_MIRROR_OR_TLS|check network/DNS/TLS and retry download against vetted HTTPS mirrors\n' ;;
        REPOSITORY_DRIFT) printf 'REFRESH_AND_REPLAN|refresh sync metadata (-Syy), re-plan upgrade, then resume download\n' ;;
        TRUNCATED_DOWNLOAD) printf 'RETRY_DOWNLOAD|remove only orphaned .part files in package cache and re-download incomplete packages\n' ;;
        DOWNLOAD_INTERRUPTED | USER_CANCELLED | PROCESS_KILLED)
            if [ "$install_started" = 1 ]; then
                printf 'RESTORE_BACKUP|active install transaction interrupted; do not auto-retry or delete db.lck; restore cold backup\n'
            elif [ "$(db_lock_present)" = 1 ]; then
                printf 'INSPECT_LOCK_AND_PROCESS|db.lck present after interruption; verify no pacman process is alive before any manual recovery\n'
            else
                printf 'RETRY_DOWNLOAD|verified packages and user files preserved; resume download phase safely\n'
            fi
            ;;
        DB_LOCK_ACTIVE) printf 'INSPECT_LOCK_AND_PROCESS|never blindly remove db.lck; confirm pacman PID exited and inspect transaction state\n' ;;
        INTERRUPTED_TRANSACTION) printf 'RESTORE_BACKUP|active install transaction interrupted; do not replay pacman -Su; roll back pre-upgrade backup\n' ;;
        CONFIG_CHANGED | POLICY_VIOLATION) printf 'RESTORE_BACKUP|restore verified system config or inspect pacman policy before retrying\n' ;;
        RECOVERY_FAILED | ROLLBACK_REQUIRED) printf 'RESTORE_BACKUP|in-guest metadata rollback incomplete; restore host-side cold backup\n' ;;
        *)
            if [ "$install_started" = 1 ]; then
                printf 'RESTORE_BACKUP|inspect install failure and restore host-side cold backup\n'
            else
                printf 'INSPECT_LOCK_AND_PROCESS|inspect upgrade log and state before retrying\n'
            fi
            ;;
    esac
}

compute_retry_safe() {
    reason=$1
    if [ "$install_started" = 1 ] || [ "$(db_lock_present)" = 1 ]; then
        printf '0\n'
        return
    fi
    case "$reason" in
        DOWNLOAD_INTERRUPTED | MIRROR_UNREACHABLE | REPOSITORY_DRIFT | TRUNCATED_DOWNLOAD | USER_CANCELLED | PROCESS_KILLED)
            printf '1\n'
            ;;
        *)
            printf '0\n'
            ;;
    esac
}

write_state() {
    current_stage=$1
    phase_class=$2
    last_failure=${3-NONE}
    lock_state=$(db_lock_present)
    last_retry_safe=$(compute_retry_safe "$last_failure")
    if [ "$current_stage" = FINALIZED ]; then
        last_retry_safe=0
    fi
    hint=$(recovery_hint_for "$last_failure")
    last_recovery=${hint%%|*}
    last_remaining=${hint#*|}
    ts=$(date -u '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || printf 'unknown')
    if [ -d "$probe_dir" ] && [ ! -L "$probe_dir" ]; then
        target_state="$probe_dir/upgrade-state.env"
        tmp_state="$probe_dir/.upgrade-state.$$.tmp"
        {
            printf 'STATE_SCHEMA=1\n'
            printf 'RUN_TOKEN=%s\n' "$run_token"
            printf 'MODE=%s\n' "$mode"
            printf 'STAGE=%s\n' "$current_stage"
            printf 'PHASE_CLASS=%s\n' "$phase_class"
            printf 'INSTALL_STARTED=%s\n' "$install_started"
            printf 'DB_LOCK_PRESENT=%s\n' "$lock_state"
            printf 'FAILURE_REASON=%s\n' "$last_failure"
            printf 'RETRY_SAFE=%s\n' "$last_retry_safe"
            printf 'RECOVERY_ACTION=%s\n' "$last_recovery"
            printf 'REMAINING_WORK=%s\n' "$last_remaining"
            printf 'VERIFIED_PACKAGES=%s\n' "$verified_packages"
            printf 'BACKUP_READY=%s\n' "$backup_ready"
            printf 'BACKUP_DIR=%s\n' "$backup_dir"
            printf 'UPDATED_AT_UTC=%s\n' "$ts"
        } > "$tmp_state"
        chmod 600 "$tmp_state"
        sync "$tmp_state" 2>/dev/null || sync
        mv -f "$tmp_state" "$target_state"
    fi
}

load_state() {
    target_state="$probe_dir/upgrade-state.env"
    test -f "$target_state" && test ! -L "$target_state" || return 1
    while IFS='=' read -r k v; do
        case "$k" in
            STAGE) current_stage=$v ;;
            PHASE_CLASS) phase_class=$v ;;
            INSTALL_STARTED) install_started=$v ;;
            FAILURE_REASON) last_failure=$v ;;
            RETRY_SAFE) last_retry_safe=$v ;;
            RECOVERY_ACTION) last_recovery=$v ;;
            REMAINING_WORK) last_remaining=$v ;;
            VERIFIED_PACKAGES) verified_packages=$v ;;
            BACKUP_READY) backup_ready=$v ;;
        esac
    done < "$target_state"
}

emit_recovery_summary() {
    lock_state=$(db_lock_present)
    part_count=$(find "$cache" -maxdepth 2 -type f -name '*.part' 2>/dev/null | wc -l | tr -d ' ' || printf '0')
    pkg_count=$(find "$cache" -maxdepth 1 -type f -name '*.pkg.tar.*' ! -name '*.sig' 2>/dev/null | wc -l | tr -d ' ' || printf '0')
    printf 'UPGRADE_STATE_STAGE=%s\n' "$current_stage"
    printf 'UPGRADE_PHASE_CLASS=%s\n' "$phase_class"
    printf 'INSTALL_STARTED=%s\n' "$install_started"
    printf 'DB_LOCK_PRESENT=%s\n' "$lock_state"
    printf 'FAILURE_REASON=%s\n' "$last_failure"
    printf 'RETRY_SAFE=%s\n' "$last_retry_safe"
    printf 'RECOVERY_ACTION=%s\n' "$last_recovery"
    printf 'REMAINING_WORK=%s\n' "$last_remaining"
    printf 'VERIFIED_PACKAGES=%s\n' "$verified_packages"
    printf 'CACHED_PACKAGE_COUNT=%s\n' "$pkg_count"
    printf 'PARTIAL_FILE_COUNT=%s\n' "$part_count"
    printf 'BACKUP_READY=%s\n' "$backup_ready"
}

unmount_mirror_if_needed() {
    if [ "$mirror_mounted" = 1 ]; then
        umount "$mirror" 2>/dev/null || :
        mirror_mounted=0
    fi
}

fail_with() {
    reason=$1
    message=$2
    code=${3-1}
    if [ "$in_failure" = 0 ]; then
        in_failure=1
        if [ "$install_started" = 1 ] && [ "$reason" != "BAD_SIGNATURE" ] && [ "$reason" != "CONFIG_CHANGED" ]; then
            reason=INTERRUPTED_TRANSACTION
        fi
        write_state FAILED "$phase_class" "$reason"
        emit_recovery_summary
        unmount_mirror_if_needed
    fi
    printf 'ORC_W0207_FAILURE=%s\n' "$message" >&2
    exit "$code"
}

handle_signal() {
    sig_rc=$1
    if [ -n "${pacman_pid:-}" ]; then
        kill -INT "$pacman_pid" 2>/dev/null || :
        wait "$pacman_pid" 2>/dev/null || :
        pacman_pid=
    fi
    if [ -n "${heartbeat:-}" ]; then
        kill "$heartbeat" 2>/dev/null || :
        wait "$heartbeat" 2>/dev/null || :
        heartbeat=
    fi
    if [ "$install_started" = 1 ]; then
        fail_with INTERRUPTED_TRANSACTION "interrupted by signal rc=$sig_rc during install" "$sig_rc"
    elif [ "$sig_rc" -eq 130 ]; then
        fail_with USER_CANCELLED "download cancelled by user rc=$sig_rc" "$sig_rc"
    elif [ "$sig_rc" -eq 129 ]; then
        fail_with PROCESS_KILLED "session hangup/backgrounded rc=$sig_rc" "$sig_rc"
    else
        fail_with PROCESS_KILLED "terminated rc=$sig_rc" "$sig_rc"
    fi
}

install_traps() {
    trap 'handle_signal 130' INT
    trap 'handle_signal 143' TERM
    trap 'handle_signal 129' HUP
    trap 'unmount_mirror_if_needed' EXIT
}

reject() {
    printf 'ORC_W0207_FAILURE=%s\n' "$1" >&2
    exit 1
}

digest() {
    sum=$(sha256sum "$1") || reject "cannot hash $1"
    printf '%s\n' "${sum%% *}"
}

check_target() {
    printf '%s\n' "$run_token" | grep -Eq '^[0-9a-f]{32}$' || reject 'missing run token'
    test "$(uname -n)" = "w0207-arch-$(printf '%.12s' "$run_token")" || reject 'not the new QA instance'
    test "$(id -u)" = 0 || reject 'requires the QA root console'
    test "$(uname -m)" = aarch64 || reject 'wrong guest architecture'
    grep -qx 'ID=archarm' /usr/lib/os-release || reject 'not Arch Linux ARM'
    test "$(stat -c %u:%a "$probe_dir")" = 0:700 || reject 'unsafe fixture permissions'
    test ! -L "$probe_dir" || reject 'unsafe fixture directory'
    printf 'RUN_TOKEN=%s\n' "$run_token"
}

check_policy() {
    effective=$(pacman-conf --config "$1") || reject 'unable to resolve pacman.conf'
    test "$(pacman-conf --config "$1" DownloadUser)" = alpm || reject 'effective DownloadUser is not alpm'
    test "$(id -u alpm)" -gt 0 || reject 'alpm account is absent or privileged'
    if printf '%s\n' "$effective" | grep -Eq '^DisableSandbox|^(XferCommand|IgnorePkg|IgnoreGroup)[[:space:]=]'; then
        reject 'unexpected sandbox, cache or package exclusion setting'
    fi
    if [ "$1" = /etc/pacman.conf ] && printf '%s\n' "$effective" | grep -q '^CacheServer'; then
        reject 'unexpected system cache override'
    fi
    # pacman expands the shorthand into flag tokens; ordering carries no meaning here.
    normalize() { tr ' ' '\n' | sed '/^$/d' | sort | tr '\n' ' '; }
    expected=$(printf '%s\n' PackageRequired PackageTrustedOnly DatabaseOptional DatabaseTrustedOnly \
        | sort | tr '\n' ' ')
    global=$(pacman-conf --config "$1" SigLevel | normalize)
    test "$global" = "$expected" || reject "unexpected global/DB signature policy: $global"
    repos=$(pacman-conf --config "$1" --repo-list)
    test "$repos" = "$(printf '%s\n' core extra alarm aur)" || reject 'unexpected repositories'
    for repo in $repos; do
        policy=$(pacman-conf --config "$1" --repo "$repo" SigLevel) || reject "cannot resolve policy for $repo"
        local_policy=$(printf '%s\n' "$policy" | normalize)
        if [ -n "$local_policy" ] && [ "$local_policy" != "$global" ]; then
            reject "unexpected signature policy in $repo"
        fi
        if [ "$1" = "$config" ]; then
            servers=$(pacman-conf --config "$1" --repo "$repo" Server) || reject "cannot resolve server for $repo"
            test -n "$servers" || reject "missing server for $repo"
            if [ "$mode" = offline ]; then
                test "$servers" = "file://$mirror/$repo" || reject "unexpected server for $repo"
            else
                printf '%s\n' "$servers" | while IFS= read -r line; do
                    is_allowed_https_server "$line" "$repo" || exit 1
                done || reject "unexpected or non-HTTPS server for $repo"
            fi
        fi
    done
    printf 'DOWNLOAD_USER=alpm\nSIGNATURE_POLICY=PackageRequired,PackageTrustedOnly,DatabaseOptional,DatabaseTrustedOnly\n'
}

check_kernel() {
    test "$(uname -m)" = aarch64 || reject 'wrong guest architecture'
    printf 'GUEST_PAGE_SIZE=%s\n' "$(getconf PAGESIZE)"
    test "$(findmnt -n -o FSTYPE -T "$probe_dir")" = ext4 || reject 'probe fixtures are outside ext4'
    mkdir -p "$probe_dir/allow" "$probe_dir/deny"
    printf 'fixture\n' > "$probe_dir/allow/fixture"
    printf 'fixture\n' > "$probe_dir/deny/fixture"
    test_rc=0
    (cd "$probe_dir" && ./sandbox-probe) || test_rc=$?
    rm -f "$probe_dir/allow/fixture" "$probe_dir/deny/fixture"
    test "$test_rc" -eq 0 || reject "kernel sandbox probe rc=$test_rc"
    printf 'ORC_W0207_KERNEL_OK\n'
}

check_systemd() {
    test "$(cat /proc/1/comm)" = systemd || reject 'guest PID 1 is not systemd'
    systemctl is-active --quiet multi-user.target || reject 'multi-user.target inactive'
    systemctl is-active --quiet orchestella-guest-agent.service || reject 'guest agent inactive'
    grep -Eq '^[a-f0-9]{32}$' /etc/machine-id || reject 'machine ID uninitialized'
    printf 'MACHINE_ID_SHA256=%s\n' "$(digest /etc/machine-id)"
    printf 'SYSTEMD_VERSION=%s\n' "$(pacman -Q systemd | cut -d ' ' -f 2)"
    printf 'GUEST_KERNEL=%s\n' "$(uname -r)"
    user_id=$(id -u "$instance_user")
    test "$user_id" -ge 1000 || reject 'unexpected UID for the instance account'
    test "$(stat -c %u "$instance_home")" = "$user_id" || reject 'instance account home ownership differs'
    test "$(passwd -S "$instance_user" | cut -d ' ' -f 2)" = P || reject 'instance account has no password'
    if getent passwd alarm >/dev/null && [ "$(passwd -S alarm | cut -d ' ' -f 2)" = P ]; then
        reject 'upstream alarm account has an active password'
    fi
    # The 2026-10 snapshot ships no sudo; the wizard offers no sudoers grant for Arch.
    if command -v sudo >/dev/null 2>&1 || [ -e /etc/sudoers.d/99-orchestella-user ]; then
        reject 'the Arch instance unexpectedly provides sudo'
    fi
    printf 'SUDO_PRESENT=0\n'
    printf 'INSTANCE_UID=%s\n' "$user_id"
}

check_free_space() {
    required_kib=$1
    target_path=$2
    avail_kib=$(df -Pk "$target_path" | awk 'NR == 2 { print $4 }')
    case "$avail_kib" in
        '' | *[!0-9]*)
            fail_with LOW_DISK_SPACE "cannot determine free disk space on $target_path"
            ;;
    esac
    if [ "$avail_kib" -lt "$required_kib" ]; then
        printf 'FREE_SPACE_AVAILABLE_KIB=%s\nFREE_SPACE_REQUIRED_KIB=%s\n' "$avail_kib" "$required_kib"
        fail_with LOW_DISK_SPACE "insufficient free disk space on $target_path: ${avail_kib} KiB < ${required_kib} KiB"
    fi
    printf 'FREE_SPACE_AVAILABLE_KIB=%s\nFREE_SPACE_REQUIRED_KIB=%s\n' "$avail_kib" "$required_kib"
}

# Parse `pacman -Si` Download Size lines conservatively into KiB (rounding up).
planned_download_kib() {
    if [ ! -s "$probe_dir/plan" ]; then
        printf '%s\n' "$min_free_kib"
        return
    fi
    pkg_names=$(cut -d '=' -f 1 "$probe_dir/plan" | tr '\n' ' ')
    if ! pacman --config "$config" -Si $pkg_names > "$probe_dir/plan-info.log" 2>/dev/null; then
        printf '%s\n' "$min_free_kib"
        return
    fi
    awk '
        /^Download Size[[:space:]]*:/ {
            val=$4; unit=$5
            if (unit == "B") total += val
            else if (unit == "KiB") total += val * 1024
            else if (unit == "MiB") total += val * 1048576
            else if (unit == "GiB") total += val * 1073741824
            else bad=1
        }
        END {
            if (bad || total <= 0) print "'"$min_free_kib"'"
            else printf "%d\n", int((total + 1023) / 1024)
        }
    ' "$probe_dir/plan-info.log"
}

classify_pacman_failure() {
    stage_name=$1
    exit_code=$2
    log_path=$3
    if [ "$install_started" = 1 ] || [ "$stage_name" = INSTALL_UPGRADE ] || [ "$stage_name" = INSTALL ]; then
        if grep -Eiq 'invalid|corrupt|signature.*(unknown|missing|failed|error)|unknown trust' "$log_path" 2>/dev/null; then
            printf 'BAD_SIGNATURE\n'
        elif grep -Eiq 'no space left' "$log_path" 2>/dev/null; then
            printf 'LOW_DISK_SPACE\n'
        else
            printf 'INTERRUPTED_TRANSACTION\n'
        fi
        return
    fi
    if [ "$exit_code" -eq 130 ]; then
        printf 'USER_CANCELLED\n'
    elif [ "$exit_code" -eq 129 ] || [ "$exit_code" -eq 137 ]; then
        printf 'PROCESS_KILLED\n'
    elif [ "$(db_lock_present)" = 1 ] || grep -Eiq 'unable to lock database' "$log_path" 2>/dev/null; then
        printf 'DB_LOCK_ACTIVE\n'
    elif grep -Eiq 'no space left' "$log_path" 2>/dev/null; then
        printf 'LOW_DISK_SPACE\n'
    elif grep -Eiq 'invalid|corrupt|signature.*(unknown|missing|failed|error)|unknown trust' "$log_path" 2>/dev/null; then
        printf 'BAD_SIGNATURE\n'
    elif grep -Eiq 'returned error: 404|404 not found' "$log_path" 2>/dev/null; then
        printf 'REPOSITORY_DRIFT\n'
    elif grep -Eiq 'could not resolve host|failed to connect|certificate|ssl|returned error: (429|50[0234])' "$log_path" 2>/dev/null; then
        printf 'MIRROR_UNREACHABLE\n'
    elif [ "$exit_code" -eq 124 ] || grep -Eiq 'timed out|timeout was reached|operation too slow|connection reset|partial' "$log_path" 2>/dev/null; then
        printf 'DOWNLOAD_INTERRUPTED\n'
    elif grep -Eiq 'permission denied|sandbox.*fail' "$log_path" 2>/dev/null; then
        printf 'POLICY_VIOLATION\n'
    else
        printf 'UNKNOWN\n'
    fi
}

# Only metadata refresh and download-only operations can be retried. A timeout
# may leave a database lock behind. Never remove the lock or replay a commit.
retryable_download() {
    case "$1" in SYNC|DOWNLOAD) ;; *) return 1 ;; esac
    test ! -e "$db_lock" && test ! -L "$db_lock" || return 1
    if grep -Eiq 'invalid|corrupt|signature.*(unknown|missing|failed|error)|unknown trust|sandbox.*fail|no space left|permission denied|certificate|unable to lock database' "$log"; then
        return 1
    fi
    [ "$2" -eq 124 ] || { [ "$2" -eq 1 ] &&
        grep -Eiq 'timed out|timeout was reached|operation too slow|could not resolve host|failed to connect|connection reset|ssl connection timeout|returned error: (429|50[0234])' "$log"; }
}

run_pacman() {
    name=$1
    attempts=$2
    cap=$3
    shift 3
    attempt=1
    while :; do
        log="$probe_dir/$name.$attempt.log"
        if [ "$name" = DOWNLOAD ]; then
            # Pacman 7 gives the temporary download directory to DownloadUser
            # and returns completed files to root before publishing them.
            # Observe a new directory, never a stale one from an older run.
            test -z "$(find "$cache" -mindepth 1 -maxdepth 1 -type d -name 'download-*' -print -quit)" ||
                fail_with TRUNCATED_DOWNLOAD 'stale pacman download directory'
        fi
        printf 'PACMAN_%s_ATTEMPT=%s\n' "$name" "$attempt"
        timeout -s INT -k 30 "$cap" pacman --config "$config" --debug --noconfirm --noprogressbar "$@" > "$log" 2>&1 &
        pacman_pid=$!
        (
            if [ "$name" = DOWNLOAD ]; then
                while kill -0 "$pacman_pid" 2>/dev/null; do
                    if test -n "$(find "$cache" -mindepth 1 -maxdepth 1 -type d -name 'download-*' -user alpm -print -quit 2>/dev/null)"; then
                        printf 'alpm\n' > "$log.temp-owner"
                        break
                    fi
                    sleep 0.2
                done
            fi
            while kill -0 "$pacman_pid" 2>/dev/null; do
                sleep 60
                kill -0 "$pacman_pid" 2>/dev/null || break
                printf 'PACMAN_%s_CACHE_KB=%s\n' "$name" "$(du -sk "$cache" | cut -f1)"
            done
        ) &
        heartbeat=$!
        rc=0
        wait "$pacman_pid" || rc=$?
        pacman_pid=
        kill "$heartbeat" 2>/dev/null || :
        wait "$heartbeat" 2>/dev/null || :
        heartbeat=
        printf 'PACMAN_%s_RC_%s=%s\n' "$name" "$attempt" "$rc"
        if [ "$rc" -eq 0 ] && ! grep -q '^error:' "$log"; then break; fi
        grep -E '^(error:|warning:)' "$log" | tail -n 6 || :
        if [ "$attempt" -ge "$attempts" ] || ! retryable_download "$name" "$rc"; then
            reason=$(classify_pacman_failure "$name" "$rc" "$log")
            fail_with "$reason" "pacman $name attempt=$attempt rc=$rc" "$rc"
        fi
        sleep 5
        attempt=$((attempt + 1))
    done
    printf 'PACMAN_%s_ATTEMPTS=%s\n' "$name" "$attempt"
    if [ "$name" = DOWNLOAD ]; then
        grep -qx alpm "$log.temp-owner" || fail_with POLICY_VIOLATION 'no alpm-owned temporary download observed'
        printf 'PACMAN_DOWNLOAD_TEMP_OWNER=alpm\n'
    fi
    case "$name" in DOWNLOAD|INSTALL)
        fs_count=$(grep -Eic '^debug: filesystem access has been restricted to .*, Landlock ABI is [1-9][0-9]*' "$log" || :)
        filter_count=$(grep -Ec '^debug: successfully restricted [1-9][0-9]* syscalls via seccomp' "$log" || :)
        printf 'PACMAN_%s_LANDLOCK_COUNT=%s\nPACMAN_%s_SECCOMP_COUNT=%s\n' "$name" "$fs_count" "$name" "$filter_count"
        test "$fs_count" -gt 0 || fail_with POLICY_VIOLATION "$name missing Landlock evidence"
        test "$filter_count" -gt 0 || fail_with POLICY_VIOLATION "$name missing seccomp evidence"
        find "$cache" -maxdepth 1 -type f -name '*.pkg.tar.*' -printf '%u\n' > "$probe_dir/owners"
        total=$(wc -l < "$probe_dir/owners")
        owned=$(grep -cx root "$probe_dir/owners" || :)
        printf 'PACMAN_%s_CACHE_FILES=%s\nPACMAN_%s_CACHE_ROOT_OWNED=%s\n' "$name" "$total" "$name" "$owned"
        test "$total" -gt 0 || fail_with POLICY_VIOLATION "$name empty package cache"
        test "$total" = "$owned" || fail_with POLICY_VIOLATION "$name unexpected cache owners"
    ;; esac
}

verify_downloads() {
    write_state VERIFY download NONE
    partials=$(find "$cache" -maxdepth 2 -type f -name '*.part' 2>/dev/null || :)
    if [ -n "$partials" ]; then
        fail_with TRUNCATED_DOWNLOAD 'incomplete .part download files remain in cache'
    fi
    stale_dirs=$(find "$cache" -mindepth 1 -maxdepth 1 -type d -name 'download-*' -print -quit 2>/dev/null || :)
    if [ -n "$stale_dirs" ]; then
        fail_with TRUNCATED_DOWNLOAD 'stale download directory remains in cache'
    fi
    count=0
    while IFS= read -r filename; do
        case "$filename" in */*|'') fail_with TRUNCATED_DOWNLOAD 'invalid package filename' ;; esac
        pkg="$cache/$filename"
        sig="$pkg.sig"
        if [ ! -f "$pkg" ] || [ -L "$pkg" ] || [ ! -s "$pkg" ]; then
            fail_with TRUNCATED_DOWNLOAD "planned package missing, symlink or empty: $filename"
        fi
        if [ ! -f "$sig" ] || [ -L "$sig" ] || [ ! -s "$sig" ]; then
            fail_with BAD_SIGNATURE "detached signature missing or empty: $filename.sig"
        fi
        if ! pacman-key --verify "$sig" "$pkg" > "$probe_dir/sig-verify.log" 2>&1; then
            fail_with BAD_SIGNATURE "signature verification failed for $filename"
        fi
        count=$((count + 1))
    done < "$probe_dir/payloads"
    test "$count" -gt 0 || fail_with TRUNCATED_DOWNLOAD 'no verified packages'
    verified_packages=$count
    printf 'VERIFIED_PACKAGES=%s\n' "$verified_packages"
    write_state VERIFY download NONE
}

prepare_backup_snapshot() {
    write_state BACKUP download NONE
    rm -rf "$backup_dir"
    mkdir -m 700 "$backup_dir"
    cp /etc/pacman.conf "$backup_dir/pacman.conf"
    cp /etc/pacman.d/mirrorlist "$backup_dir/mirrorlist"
    cp "$probe_dir/before" "$backup_dir/before.manifest"
    cp "$probe_dir/plan" "$backup_dir/plan.manifest"
    cp "$probe_dir/payloads" "$backup_dir/payloads.txt"
    cp "$probe_dir/database-hashes" "$backup_dir/database-hashes"
    if [ -d /var/lib/pacman/local ]; then
        tar -cf "$backup_dir/pacman-local-db.tar" -C /var/lib/pacman local
    fi
    (
        cd "$backup_dir"
        if [ -f pacman-local-db.tar ]; then
            sha256sum pacman.conf mirrorlist before.manifest plan.manifest payloads.txt database-hashes pacman-local-db.tar > backup.sha256
        else
            sha256sum pacman.conf mirrorlist before.manifest plan.manifest payloads.txt database-hashes > backup.sha256
        fi
    )
    sync "$backup_dir/backup.sha256" 2>/dev/null || sync
    backup_ready=1
    printf 'BACKUP_READY=1\nBACKUP_DIR=%s\n' "$backup_dir"
    printf 'BACKUP_MANIFEST_SHA256=%s\n' "$(digest "$backup_dir/backup.sha256")"
}

# Hash all four databases, including repositories without any upgrades this run.
sync_digest() {
    sha256sum /var/lib/pacman/sync/core.db /var/lib/pacman/sync/extra.db \
        /var/lib/pacman/sync/alarm.db /var/lib/pacman/sync/aur.db > "$probe_dir/database-hashes" ||
        reject 'missing sync database'
    digest "$probe_dir/database-hashes"
}

manifest() {
    # Same name=version ordering as verify_arch_snapshot_pin.py.
    pacman -Q > "$probe_dir/query"
    sort "$probe_dir/query" > "$probe_dir/sorted"
    sed 's/ /=/' "$probe_dir/sorted" > "$1"
}

plan_upgrade() {
    pacman --noconfirm -Sup --print-format '%n=%v' > "$1" ||
        reject 'cannot resolve the full upgrade'
}

verify_plan() {
    # Replacements can remove old packages. Every new version must be in the
    # planned transaction, and each planned version must actually be installed.
    sort "$probe_dir/before" -o "$probe_dir/before.sorted"
    sort "$probe_dir/after" -o "$probe_dir/after.sorted"
    comm -13 "$probe_dir/before.sorted" "$probe_dir/after.sorted" > "$probe_dir/changed"
    sort "$probe_dir/plan" -o "$probe_dir/plan.sorted"
    test "$(digest "$probe_dir/changed")" = "$(digest "$probe_dir/plan.sorted")" ||
        reject 'installed packages differ from the full upgrade plan'
}

prepare_source() {
    # libalpm must download the packages itself, including file:// transfers.
    # Never seed /var/cache/pacman/pkg or change /etc/pacman.conf.
    case "$mode" in
        https) test "$cache_digest" = none || reject 'unexpected cache' ;;
        packages|offline)
            test "$(findmnt -n -o FSTYPE -M "$mirror")" = hostfs || reject 'cache mount missing'
            findmnt -n -o OPTIONS -M "$mirror" | grep -Eq '(^|,)ro(,|$)' || reject 'cache is writable'
            mirror_mounted=1
            (cd "$mirror" && sha256sum -- */*) > "$probe_dir/cache-files" || reject 'cannot read cache'
            test "$(digest "$probe_dir/cache-files")" = "$cache_digest" || reject 'cache digest mismatch'
            ;;
        *) reject 'unknown package source' ;;
    esac
    printf 'CACHE_MODE=%s\nCACHE_SHA256=%s\n' "$mode" "$cache_digest"
    awk -v mode="$mode" '
        /^[[:space:]]*Include[[:space:]]*=[[:space:]]*\/etc\/pacman.d\/mirrorlist[[:space:]]*$/ {
            if (mode == "packages") print "CacheServer = file:///run/w0207-cache/$repo"
            if (mode == "offline") {
                print "Server = file:///run/w0207-cache/$repo"
            } else {
                print "Server = https://ca.us.mirror.archlinuxarm.org/$arch/$repo"
                print "Server = https://fl.us.mirror.archlinuxarm.org/$arch/$repo"
                print "Server = https://de3.mirror.archlinuxarm.org/$arch/$repo"
            }
            next
        }
        {print}
    ' /etc/pacman.conf > "$config"
    check_policy "$config"
}

upgrade_and_install() {
    install_traps
    check_systemd
    check_policy /etc/pacman.conf
    if [ -e "$persist" ] || [ -L "$persist" ] || ! mkdir "$probe_dir/transaction"; then
        reject 'refusing to reuse an instance'
    fi
    write_state PREFLIGHT download NONE
    if [ "$(db_lock_present)" = 1 ]; then
        fail_with DB_LOCK_ACTIVE 'pacman db.lck present before upgrade'
    fi
    check_free_space "$min_free_kib" /
    manifest "$probe_dir/before"
    before=$(digest "$probe_dir/before")
    printf 'BEFORE_MANIFEST_SHA256=%s\n' "$before"
    test "$before" = '36c299c7040c54be4f002dfa3e88e6c82e60a8bf48968b80e94c0f80e5cf81dc' ||
        fail_with POLICY_VIOLATION 'package set differs from the locked 2026-10 snapshot'
    if pacman -Q "$package" >/dev/null 2>&1; then
        fail_with POLICY_VIOLATION "probe package $package was present before installation"
    fi
    sha256sum /etc/pacman.conf > "$probe_dir/system-config"
    cp /etc/pacman.d/mirrorlist "$probe_dir/original-mirrors"
    prepare_source
    write_state KEYRING download NONE
    pacman-key --init > "$probe_dir/keyring.log" 2>&1 || fail_with POLICY_VIOLATION 'pacman keyring initialization failed'
    pacman-key --populate archlinuxarm >> "$probe_dir/keyring.log" 2>&1 || fail_with POLICY_VIOLATION 'official keyring population failed'
    printf 'PACMAN_BEFORE=%s\n' "$(pacman -Q pacman | cut -d ' ' -f 2)"
    df -Pk / | awk 'NR == 2 {print "GUEST_PRE_UPGRADE_USED_KIB=" $3 "\nGUEST_PRE_UPGRADE_AVAILABLE_KIB=" $4}'

    write_state SYNC download NONE
    run_pacman SYNC 3 180 -Syy
    databases=$(sync_digest)
    write_state PLAN download NONE
    plan_upgrade "$probe_dir/plan"
    test -s "$probe_dir/plan" || fail_with POLICY_VIOLATION 'no system upgrade available'
    pacman --config "$config" --noconfirm -Sup --print-format '%f' > "$probe_dir/payloads"
    dl_kib=$(planned_download_kib)
    check_free_space "$((dl_kib + free_margin_kib))" /
    write_state DOWNLOAD download NONE
    run_pacman DOWNLOAD 3 1500 -Suw
    if [ "$(sync_digest)" != "$databases" ]; then
        fail_with REPOSITORY_DRIFT 'repository drift while downloading'
    fi
    test "$(wc -l < "$probe_dir/payloads")" = "$(wc -l < "$probe_dir/plan")" ||
        fail_with TRUNCATED_DOWNLOAD 'incomplete download plan'
    verify_downloads
    manifest "$probe_dir/downloaded"
    test "$(digest "$probe_dir/downloaded")" = "$before" ||
        fail_with POLICY_VIOLATION 'download changed installed packages'
    # Re-check disk headroom before mutating the installed system.
    check_free_space "$min_free_kib" /
    prepare_backup_snapshot

    count_before=$(grep -Fc '[ALPM] upgraded ' /var/log/pacman.log || :)
    install_started=1
    write_state INSTALL_UPGRADE transaction NONE
    run_pacman INSTALL_UPGRADE 1 1800 -Su
    count_after=$(grep -Fc '[ALPM] upgraded ' /var/log/pacman.log || :)
    upgraded_count=$((count_after - count_before))
    test "$upgraded_count" -gt 0 || fail_with INTERRUPTED_TRANSACTION 'full system upgrade changed no packages'
    printf 'UPGRADE_COUNT=%s\n' "$upgraded_count"
    manifest "$probe_dir/after"
    verify_plan
    df -Pk / | awk 'NR == 2 {print "GUEST_POST_UPGRADE_USED_KIB=" $3 "\nGUEST_POST_UPGRADE_AVAILABLE_KIB=" $4}'
    check_policy /etc/pacman.conf
    check_policy "$config"
    write_state INSTALL_PROBE transaction NONE
    run_pacman INSTALL 1 600 -S "$package"
    test "$(sync_digest)" = "$databases" || fail_with REPOSITORY_DRIFT 'repository drift during install'
    set -- "$cache/$package"-*.pkg.tar.*
    test -f "$1" || fail_with POLICY_VIOLATION 'probe package missing from cache'
    test "$(stat -c %U "$1")" = root || fail_with POLICY_VIOLATION 'unexpected final probe package owner'
    printf 'PACMAN_CACHE_OWNER=root\n'
    rm "$config"
    if [ "$mode" != https ]; then
        umount "$mirror" || fail_with POLICY_VIOLATION 'cache still mounted'
        mirror_mounted=0
    fi
    write_state POST_CHECK post NONE
    printf 'orchestella w0207 arch %s\n' "$run_token" > "$probe_dir/persist"
    install -o "$instance_user" -g "$(id -gn "$instance_user")" -m 0640 "$probe_dir/persist" "$persist"
    state > "$probe_dir/baseline"
    cat "$probe_dir/baseline"
    record_boot packages
    write_state FINALIZED done NONE
    emit_recovery_summary
    printf 'UPGRADE_FINAL_STAGE=FINALIZED\n'
    printf 'ORC_W0207_PACKAGES_OK\n'
}

recover_upgrade() {
    execute=${1-plan}
    if ! load_state; then
        printf 'UPGRADE_STATE_STAGE=UNKNOWN\nFAILURE_REASON=UNKNOWN\nRETRY_SAFE=0\nRECOVERY_ACTION=INSPECT_LOCK_AND_PROCESS\n'
        return 1
    fi
    lock_state=$(db_lock_present)
    live_pid=$(active_pacman_pid || :)
    if [ -n "$live_pid" ]; then
        last_failure=DB_LOCK_ACTIVE
        last_retry_safe=0
        last_recovery=INSPECT_LOCK_AND_PROCESS
        last_remaining="pacman PID $live_pid is still running; wait for completion"
        emit_recovery_summary
        return 1
    fi
    if [ "$lock_state" = 1 ]; then
        last_failure=DB_LOCK_ACTIVE
        last_retry_safe=0
        last_recovery=INSPECT_LOCK_AND_PROCESS
        last_remaining="db.lck present; never blindly remove db.lck; inspect transaction or restore cold backup"
        emit_recovery_summary
        return 1
    fi
    if [ "$install_started" = 1 ]; then
        last_failure=INTERRUPTED_TRANSACTION
        last_retry_safe=0
        last_recovery=RESTORE_BACKUP
        last_remaining="install transaction started; do not rerun pacman -Su; restore pre-upgrade cold backup"
        emit_recovery_summary
        return 1
    fi
    last_retry_safe=$(compute_retry_safe "$last_failure")
    hint=$(recovery_hint_for "$last_failure")
    last_recovery=${hint%%|*}
    last_remaining=${hint#*|}
    emit_recovery_summary
    if [ "$execute" != execute ]; then
        return 0
    fi
    if [ "$last_retry_safe" != 1 ]; then
        printf 'ORC_W0207_FAILURE=refusing unsafe retry for %s\n' "$last_failure" >&2
        return 1
    fi
    # Clean ONLY orphaned .part files in package cache; preserve verified packages and user files.
    find "$cache" -maxdepth 2 -type f -name '*.part' -delete 2>/dev/null || :
    printf 'SAFE_RETRY_EXECUTED=1\nPRESERVED_CACHE_PACKAGES=%s\n' \
        "$(find "$cache" -maxdepth 1 -type f -name '*.pkg.tar.*' ! -name '*.sig' 2>/dev/null | wc -l | tr -d ' ')"
    return 0
}

rollback_meta() {
    apply=${1-verify}
    load_state || {
        printf 'ROLLBACK_STATUS=NO_STATE\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    }
    if [ -n "$(active_pacman_pid || :)" ]; then
        printf 'ROLLBACK_STATUS=BLOCKED_ACTIVE_PACMAN\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    if [ "$backup_ready" != 1 ] || [ ! -f "$backup_dir/backup.sha256" ]; then
        printf 'ROLLBACK_STATUS=NO_BACKUP\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    if ! (cd "$backup_dir" && sha256sum --check --status backup.sha256); then
        printf 'ROLLBACK_STATUS=BACKUP_CORRUPT\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    if [ "$apply" = apply ]; then
        cp "$backup_dir/pacman.conf" /etc/pacman.conf
        cp "$backup_dir/mirrorlist" /etc/pacman.d/mirrorlist
        sync
    fi
    if [ "$install_started" = 1 ]; then
        printf 'ROLLBACK_STATUS=METADATA_ONLY_COLD_BACKUP_REQUIRED\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
    else
        write_state ROLLED_BACK done NONE
        printf 'ROLLBACK_STATUS=CONFIG_RESTORED\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=0\n'
    fi
}

verify_signatures() {
    pacman -Qi > "$probe_dir/details" || reject 'cannot read installed package validation'
    awk '
        /^Name[[:space:]]*:/ { name=$3 }
        /^Version[[:space:]]*:/ { version=$3 }
        /^Validated By[[:space:]]*:/ && /[[:space:]]Signature([[:space:]]|$)/ { print name "=" version }
    ' "$probe_dir/details" > "$probe_dir/signed"
    version=$(pacman -Q "$package") || reject 'missing tree package'
    grep -Fxq "tree=${version#* }" "$probe_dir/signed" || reject 'tree signature missing'
    if grep -Fxv -f "$probe_dir/signed" "$probe_dir/plan" > /dev/null; then
        reject 'upgraded package signature missing'
    else
        test "$?" -eq 1 || reject 'cannot verify upgrade signatures'
        test -s "$probe_dir/plan" || reject 'empty upgrade plan'
    fi
    printf 'PACKAGE_VERSION=%s\nPACKAGE_SIGNATURE_VERIFIED=1\n' "${version#* }"
}

check_mirrorlist() {
    original=$(digest "$1")
    current=$(digest "$2")
    printf 'MIRRORLIST_SHA256=%s\n' "$current"
    if test "$original" = "$current"; then
        printf 'SYSTEM_CONFIG_UNCHANGED=1\nMIRRORLIST_REFRESH=unchanged\n'
        return
    fi
    sed '/^[[:space:]]*#/d' "$1" > "$probe_dir/before-directives"
    sed '/^[[:space:]]*#/d' "$2" > "$probe_dir/after-directives"
    test "$(digest "$probe_dir/before-directives")" = "$(digest "$probe_dir/after-directives")" ||
        reject 'active mirrors changed'
    if [ "$mode" = https ]; then
        if ! grep -Eq '^pacman-mirrorlist=[0-9A-Za-z._+-]+$' "$probe_dir/plan"; then
            reject 'mirrorlist changed without planned pacman-mirrorlist upgrade'
        fi
        printf 'SYSTEM_CONFIG_UNCHANGED=0\nMIRRORLIST_REFRESH=signed_comments_online\n'
        return
    fi
    # Offline/pinned mode only accepts the exact signed 20261124-2 file replacing the dated seed.
    if test "$original" != e25f0bc284287342b221377d2a0ca0203eaf13f52d369d6676c4730a8e2b1de1 ||
        test "$current" != f6b8e8a22e6cb5008fe86455c3ae24b2965f210162819dfc663dcf42c5433344 ||
        ! grep -Fxq 'pacman-mirrorlist=20261124-2' "$probe_dir/plan"; then
        reject 'unrecognized mirrorlist change'
    fi
    printf 'SYSTEM_CONFIG_UNCHANGED=0\nMIRRORLIST_REFRESH=signed_comments\n'
}

state() {
    check_systemd
    check_policy /etc/pacman.conf
    sha256sum --check --status "$probe_dir/system-config" || reject 'system mirror or policy changed'
    test ! -e "$config" || reject 'temporary pacman configuration still present'
    if findmnt -n -M "$mirror" >/dev/null; then reject 'unexpected QA cache mount'; fi
    check_mirrorlist "$probe_dir/original-mirrors" /etc/pacman.d/mirrorlist
    pacman -Dk > "$probe_dir/db-check.log" 2>&1 || reject 'inconsistent package database'
    plan_upgrade "$probe_dir/pending"
    test ! -s "$probe_dir/pending" || reject 'pending system upgrades remain'
    verify_signatures
    tree --version >/dev/null || reject 'installed executable failed'
    test "$(stat -c '%u:%g:%a' "$persist")" = "$(id -u "$instance_user"):$(id -g "$instance_user"):640" || reject 'persisted file metadata differs'
    test "$(digest "$persist")" = "$(digest "$probe_dir/persist")" || reject 'persisted content changed'
    manifest "$probe_dir/current"
    printf 'TREE_SHA256=%s\n' "$(digest /usr/bin/tree)"
    printf 'PACMAN_VERSION=%s\n' "$(pacman -Q pacman | cut -d ' ' -f 2)"
    printf 'PERSIST_SHA256=%s\n' "$(digest "$persist")"
    printf 'PENDING_UPGRADES=0\n'
    printf 'SIGNED_PLAN_COUNT=%s\n' "$(wc -l < "$probe_dir/plan")"
    printf 'PLAN_SHA256=%s\n' "$(digest "$probe_dir/plan")"
    printf 'PACKAGE_SET_SHA256=%s\n' "$(digest "$probe_dir/current")"
    printf 'SYNC_CORE_DB_SHA256=%s\n' "$(digest /var/lib/pacman/sync/core.db)"
    printf 'SYNC_DB_SHA256=%s\n' "$(sync_digest)"
}

record_boot() {
    grep -Eq '^[0-9a-f-]{36}$' /proc/sys/kernel/random/boot_id || reject 'missing guest boot ID'
    boot=$(digest /proc/sys/kernel/random/boot_id)
    if [ "$1" != packages ]; then
        test "$boot" != "$(cat "$probe_dir/packages.boot")" || reject 'guest never rebooted'
    fi
    if [ "$1" = restore ]; then
        test -s "$probe_dir/reboot.boot" || reject 'missing cold boot before restore'
        test "$boot" != "$(cat "$probe_dir/reboot.boot")" || reject 'guest never restarted after restore'
    fi
    (set -C; printf '%s\n' "$boot" > "$probe_dir/$1.boot") || reject 'duplicate lifecycle stage'
    sync
    printf 'BOOT_ID_SHA256=%s\n' "$boot"
}

check_target
case "${4-}" in
    kernel) check_kernel ;;
    packages) upgrade_and_install ;;
    status)
        if load_state; then
            emit_recovery_summary
        else
            printf 'UPGRADE_STATE_STAGE=UNINITIALIZED\nDB_LOCK_PRESENT=%s\n' "$(db_lock_present)"
        fi
        ;;
    recover) recover_upgrade "${5-plan}" ;;
    rollback_meta) rollback_meta "${5-verify}" ;;
    seedless_reboot|saf_seedless_restore)
        test -s "$probe_dir/packages.boot" || reject 'upgrade was not completed'
        state > "$probe_dir/readback"
        cat "$probe_dir/readback"
        test "$(digest "$probe_dir/readback")" = "$(digest "$probe_dir/baseline")" || reject 'guest state changed'
        if [ "$4" = seedless_reboot ]; then record_boot reboot; else record_boot restore; fi
        printf 'ORC_W0207_STATE_OK\n'
        ;;
    *) reject 'unknown check' ;;
esac
