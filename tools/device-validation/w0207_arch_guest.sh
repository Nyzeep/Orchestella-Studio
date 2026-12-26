#!/bin/sh
# W02·07 / R15. Only the run-specific Arch QA guest may start or recover a transaction.
# The isolated QA detail screen also uses this protocol over an authenticated session.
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
system_pacman_conf=/etc/pacman.conf
system_mirrorlist=/etc/pacman.d/mirrorlist
state_file="$probe_dir/upgrade-state.env"
backup_dir="$probe_dir/pre-upgrade-backup"
db_lock=/var/lib/pacman/db.lck
sync_dir=/var/lib/pacman/sync
payloads_sha256=none
pinned_snapshot_id=2026-10
pinned_before_manifest=36c299c7040c54be4f002dfa3e88e6c82e60a8bf48968b80e94c0f80e5cf81dc
min_free_kib=${W0207_MIN_FREE_KIB:-524288}
free_margin_kib=${W0207_FREE_MARGIN_KIB:-262144}
run_token=${1-}
mode=${2-}
cache_digest=${3-}

state_schema=2
operation_id=
state_op_id=
state_run_token=
state_host=
state_workdir=
state_mode=
state_cache_digest=
state_snapshot_id=
state_input_snapshot=
state_db_lock_present=0
state_backup_dir=
state_updated_at_utc=
committed_state_path=
committed_state_sha=
owned_runner_path=
owned_runner_sha=
state_error=NONE
state_detail=
current_stage=INIT
phase_class=init
install_started=0
install_ever_started=0
install_completed=0
backup_ready=0
backup_kind=none
verified_packages=0
plan_sha256=none
sync_db_sha256=none
last_failure=NONE
last_retry_safe=0
last_recovery=NONE
last_remaining=none
pacman_pid=
heartbeat=
mirror_mounted=0
in_failure=0
resume_mode=0
last_pacman_log=
abrupt_exit_verified=0
inferred_failure_reason=NONE

# Vetted HTTPS Arch Linux ARM mirrors (2026-12-25 HEAD probe: 200 OK, TLS valid,
# identical core.db Last-Modified & Content-Length across CN academic + official nodes).
# Plaintext HTTP and mirror.archlinuxarm.org (TLS cert hostname mismatch) are excluded.
is_allowed_https_server() {
    case "$1" in
        "https://mirrors.ustc.edu.cn/archlinuxarm/aarch64/$2" | \
        "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/aarch64/$2" | \
        "https://mirrors.bfsu.edu.cn/archlinuxarm/aarch64/$2" | \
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
    if matches=$(pgrep -x pacman 2>/dev/null); then
        printf '%s\n' "$matches" | head -n 1
    elif [ "$?" != 1 ]; then
        # An unavailable process table is not proof of an idle package manager.
        echo unknown
    fi
}

generate_operation_id() {
    if [ -r /proc/sys/kernel/random/uuid ]; then
        tr -d -- '-\n' < /proc/sys/kernel/random/uuid
    else
        od -An -tx1 -N16 /dev/urandom | tr -d -- ' \n'
    fi
}

is_hex32() {
    printf '%s\n' "$1" | grep -Eq '^[0-9a-f]{32}$'
}

is_hex64() {
    printf '%s\n' "$1" | grep -Eq '^[0-9a-f]{64}$'
}

is_complete_pkg_name() {
    case "$1" in
        */* | '' | *.part | *.sig) return 1 ;;
        *.pkg.tar.xz | *.pkg.tar.zst | *.pkg.tar.gz) return 0 ;;
        *) return 1 ;;
    esac
}

is_owned_part_basename() {
    base=$1
    case "$base" in
        *.part) stripped=${base%.part} ;;
        *) return 1 ;;
    esac
    case "$stripped" in
        *.sig) stripped=${stripped%.sig} ;;
    esac
    is_complete_pkg_name "$stripped" || return 1
    [ -f "$probe_dir/payloads" ] && [ ! -L "$probe_dir/payloads" ] && [ -s "$probe_dir/payloads" ] || return 1
    grep -Fxq -- "$stripped" "$probe_dir/payloads"
}

count_complete_cache_packages() {
    cnt=0
    for pkg in "$cache"/*.pkg.tar.*; do
        is_complete_pkg_name "${pkg##*/}" || continue
        if [ -f "$pkg" ] && [ ! -L "$pkg" ] && [ -s "$pkg" ]; then
            cnt=$((cnt + 1))
        fi
    done
    printf '%s\n' "$cnt"
}

count_planned_cached_packages() {
    cnt=0
    if [ -f "$probe_dir/payloads" ] && [ ! -L "$probe_dir/payloads" ] && [ -s "$probe_dir/payloads" ]; then
        while IFS= read -r fname; do
            is_complete_pkg_name "$fname" || continue
            pkg="$cache/$fname"
            if [ -f "$pkg" ] && [ ! -L "$pkg" ] && [ -s "$pkg" ]; then
                cnt=$((cnt + 1))
            fi
        done < "$probe_dir/payloads"
    fi
    printf '%s\n' "$cnt"
}

read_proc_start_ticks() {
    pid=$1
    if [ -r "/proc/$pid/stat" ]; then
        awk '{
            sub(/^[^)]*\) /, "")
            print $20
        }' "/proc/$pid/stat" 2>/dev/null || printf ''
    fi
}

current_boot_id_sha256() {
    if [ -r /proc/sys/kernel/random/boot_id ]; then
        digest /proc/sys/kernel/random/boot_id
    else
        printf 'unknown\n'
    fi
}

write_active_pid_marker() {
    if [ -d "$probe_dir/transaction" ] && [ ! -L "$probe_dir/transaction" ]; then
        cur_boot=$(current_boot_id_sha256)
        cur_ticks=$(read_proc_start_ticks "$$")
        tmp_pid="$probe_dir/transaction/.active.pid.$$.tmp"
        {
            printf 'PID=%s\n' "$$"
            printf 'OPERATION_ID=%s\n' "${operation_id:-none}"
            printf 'BOOT_ID_SHA256=%s\n' "$cur_boot"
            printf 'START_TICKS=%s\n' "${cur_ticks:-unknown}"
        } > "$tmp_pid"
        chmod 600 "$tmp_pid"
        sync "$tmp_pid" && mv -fT "$tmp_pid" "$probe_dir/transaction/active.pid" &&
            sync "$probe_dir/transaction" && runner_marker_valid || state_commit_error runner
        owned_runner_path="$probe_dir/transaction/active.pid"
        owned_runner_sha=$(digest "$owned_runner_path") || state_commit_error runner
        grep -qx "PID=$$" "$owned_runner_path" || state_commit_error runner
    fi
}

check_runner_ownership() {
    [ "$owned_runner_path" = "$probe_dir/transaction/active.pid" ] || return 0
    runner_marker_valid && [ "$(digest "$owned_runner_path")" = "$owned_runner_sha" ] &&
        [ -f "$probe_dir/transaction/op.id" ] && [ ! -L "$probe_dir/transaction/op.id" ] &&
        [ "$(cat "$probe_dir/transaction/op.id")" = "$operation_id" ] || state_commit_error ownership
}

clear_active_pid_marker() {
    [ "$owned_runner_path" = "$probe_dir/transaction/active.pid" ] || return 0
    check_runner_ownership
    rm -- "$owned_runner_path" &&
        sync "$probe_dir/transaction" || state_commit_error release
    owned_runner_path=
    owned_runner_sha=
}

runner_marker_valid() {
    marker="$probe_dir/transaction/active.pid"
    [ -f "$marker" ] && [ ! -L "$marker" ] && [ ! -L "$probe_dir/transaction" ] || return 1
    awk -v expected="$operation_id" '
        /^PID=[1-9][0-9]*$/ { pid++ }
        $0 == "OPERATION_ID=" expected { op++ }
        /^BOOT_ID_SHA256=[0-9a-f]+$/ && length($0) == 79 { boot++ }
        /^START_TICKS=[0-9]+$/ { ticks++ }
        END { exit !(NR == 4 && pid == 1 && op == 1 && boot == 1 && ticks == 1) }
    ' "$marker"
}

sync_files_match() {
    [ -f "$probe_dir/database-hashes" ] && [ ! -L "$probe_dir/database-hashes" ] &&
        [ "$(digest "$probe_dir/database-hashes")" = "$sync_db_sha256" ] || return 1
    observed=$(
        for repo in core extra alarm aur; do
            db="$sync_dir/$repo.db"
            [ -f "$db" ] && [ ! -L "$db" ] || exit 1
            printf '%s  /var/lib/pacman/sync/%s.db\n' "$(digest "$db")" "$repo"
        done
    ) || return 1
    [ "$(printf '%s\n' "$observed" | sha256sum | cut -d ' ' -f 1)" = "$sync_db_sha256" ]
}

runner_process_still_alive() {
    marker="$probe_dir/transaction/active.pid"
    [ -f "$marker" ] && [ ! -L "$marker" ] || return 1
    rec_pid=
    rec_boot=
    rec_ticks=
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            PID=*) rec_pid=${line#PID=} ;;
            BOOT_ID_SHA256=*) rec_boot=${line#BOOT_ID_SHA256=} ;;
            START_TICKS=*) rec_ticks=${line#START_TICKS=} ;;
        esac
    done < "$marker"
    case "$rec_pid" in
        '' | *[!0-9]*) return 1 ;;
    esac
    cur_boot=$(current_boot_id_sha256)
    if ! is_hex64 "$cur_boot"; then return 2; fi
    if [ "$rec_boot" != "$cur_boot" ]; then
        return 1
    fi
    # During failure handling we validate input while still owning this marker.
    if [ "$rec_pid" = "$$" ] && [ "$in_failure" = 1 ]; then return 1; fi
    if ! kill -0 "$rec_pid" 2>/dev/null; then
        [ ! -d "/proc/$rec_pid" ] || return 2
        return 1
    fi
    live_ticks=$(read_proc_start_ticks "$rec_pid")
    case "$live_ticks" in '' | *[!0-9]*) return 2 ;; esac
    [ "$live_ticks" = "$rec_ticks" ] || return 1
    return 0
}

runner_status() {
    marker="$probe_dir/transaction/active.pid"
    if [ ! -e "$marker" ] && [ ! -L "$marker" ]; then
        echo ABSENT
    elif ! runner_marker_valid; then
        echo UNVERIFIED
    elif runner_process_still_alive; then
        echo ACTIVE
    elif [ "$?" = 1 ]; then
        echo STALE
    else
        echo UNVERIFIED
    fi
}

current_installed_manifest_sha256() {
    pacman -Q 2>/dev/null | sort | sed 's/ /=/' | sha256sum | cut -d ' ' -f 1
}

is_terminal_stage() {
    case "$1" in
        FINALIZED | CONFIG_RESTORED | ROLLED_BACK) return 0 ;;
        *) return 1 ;;
    esac
}

recovery_hint_for() {
    case "$1" in
        NONE) printf 'NONE|none\n' ;;
        LOW_DISK_SPACE) printf 'FREE_DISK_SPACE|free disk space on / and re-run preflight before downloading\n' ;;
        BAD_SIGNATURE) printf 'CHECK_MIRROR_OR_TLS|do not bypass signatures; verify keyring, TLS mirror and re-download affected packages\n' ;;
        MIRROR_UNREACHABLE) printf 'CHECK_MIRROR_OR_TLS|check network/DNS/TLS and retry download against vetted HTTPS mirrors\n' ;;
        REPOSITORY_DRIFT) printf 'REFRESH_AND_REPLAN|refresh sync metadata (-Syy), re-plan upgrade, then resume download\n' ;;
        TRUNCATED_DOWNLOAD) printf 'RETRY_DOWNLOAD|remove only orphaned .part files in package cache and re-download incomplete packages\n' ;;
        PART_CLEANUP_FAILED) printf 'INSPECT_CACHE|failed to remove orphaned .part download files; do not retry until cache is clean\n' ;;
        DOWNLOAD_INTERRUPTED | USER_CANCELLED | PROCESS_KILLED | ABRUPT_PROCESS_EXIT)
            if [ "$install_started" = 1 ] || [ "$install_ever_started" = 1 ]; then
                printf 'RESTORE_BACKUP|active install transaction interrupted; do not auto-retry or delete db.lck; restore cold backup\n'
            elif [ "$(db_lock_present)" = 1 ]; then
                printf 'INSPECT_LOCK_AND_PROCESS|db.lck present after interruption; verify no pacman process is alive before any manual recovery\n'
            else
                printf 'RETRY_DOWNLOAD|verified packages and user files preserved; resume download phase safely\n'
            fi
            ;;
        UPGRADE_PROCESS_ACTIVE) printf 'INSPECT_LOCK_AND_PROCESS|upgrade runner process is still active; wait for completion before any recovery\n' ;;
        SYSTEM_MODIFIED_UNEXPECTEDLY) printf 'RESTORE_BACKUP|live installed packages differ from pre-upgrade snapshot without completed install; do not retry; restore cold backup\n' ;;
        DB_LOCK_ACTIVE) printf 'INSPECT_LOCK_AND_PROCESS|never blindly remove db.lck; confirm pacman PID exited and inspect transaction state\n' ;;
        INTERRUPTED_TRANSACTION) printf 'RESTORE_BACKUP|active install transaction interrupted; do not replay pacman -Su; roll back pre-upgrade cold backup\n' ;;
        CONFIG_CHANGED | POLICY_VIOLATION) printf 'RESTORE_BACKUP|restore verified system config or inspect pacman policy before retrying\n' ;;
        RECOVERY_FAILED | ROLLBACK_REQUIRED) printf 'RESTORE_BACKUP|in-guest metadata rollback incomplete; restore host-side cold backup\n' ;;
        LEGACY_STATE_SCHEMA | STATE_SCHEMA_MISMATCH | CORRUPT_STATE | STATE_CONTRADICTION | \
        INSTANCE_MISMATCH | INSTANCE_HOST_MISMATCH | WORKDIR_MISMATCH | INPUT_SOURCE_MISMATCH | \
        INPUT_SNAPSHOT_MISMATCH | OPERATION_ID_MISMATCH | BACKUP_DIR_MISMATCH)
            printf 'INSPECT_STATE|state validation failed (%s); stopped read-only without mutating files\n' "$1"
            ;;
        *)
            if [ "$install_started" = 1 ] || [ "$install_ever_started" = 1 ]; then
                printf 'RESTORE_BACKUP|inspect install failure and restore host-side cold backup\n'
            else
                printf 'INSPECT_LOCK_AND_PROCESS|inspect upgrade log and state before retrying\n'
            fi
            ;;
    esac
}

compute_retry_safe() {
    reason=$1
    if [ "$install_started" = 1 ] || [ "$install_ever_started" = 1 ] || [ "$install_completed" = 1 ] || [ "$(db_lock_present)" = 1 ]; then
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

reset_state_vars() {
    state_schema=
    state_op_id=
    state_run_token=
    state_host=
    state_workdir=
    state_mode=
    state_cache_digest=
    state_snapshot_id=
    state_input_snapshot=
    state_db_lock_present=0
    state_backup_dir=
    state_updated_at_utc=
    state_error=NONE
    state_detail=
    current_stage=INIT
    phase_class=init
    install_started=0
    install_ever_started=0
    install_completed=0
    last_failure=NONE
    last_retry_safe=0
    last_recovery=NONE
    last_remaining=none
    plan_sha256=none
    sync_db_sha256=none
    payloads_sha256=none
    verified_packages=0
    backup_ready=0
    backup_kind=none
}

ensure_operation_id() {
    if [ -z "${operation_id:-}" ]; then
        if [ -f "$probe_dir/transaction/op.id" ] && [ ! -L "$probe_dir/transaction/op.id" ]; then
            candidate_op=$(tr -d '\n' < "$probe_dir/transaction/op.id")
            if is_hex32 "$candidate_op"; then
                operation_id=$candidate_op
            fi
        fi
    fi
    if [ -z "${operation_id:-}" ]; then
        operation_id=$(generate_operation_id)
    fi
}

# Leave interrupted commits visible across guest restarts. A staged file is
# never authoritative, even when its operation and plan match the main file.
state_commit_error() {
    printf 'STATE_VALID=0\nFAILURE_REASON=STATE_COMMIT_FAILED\nRETRY_SAFE=0\nRECOVERY_ACTION=INSPECT_STATE\n'
    printf 'ORC_W0207_FAILURE=state commit failed at %s\n' "$1" >&2
    exit 74
}

state_commit_pending() {
    for artifact in "$probe_dir"/.upgrade-state.pending "$probe_dir"/.upgrade-state.*.tmp; do
        if [ -e "$artifact" ] || [ -L "$artifact" ]; then return 0; fi
    done
    return 1
}

write_state() {
    current_stage=$1
    phase_class=$2
    last_failure=${3-NONE}
    ensure_operation_id
    if [ -s "$probe_dir/payloads" ] && [ ! -L "$probe_dir/payloads" ]; then
        payloads_sha256=$(digest "$probe_dir/payloads")
    fi
    case "$current_stage" in
        FINALIZED)
            install_started=0
            install_ever_started=1
            install_completed=1
            last_failure=NONE
            ;;
        CONFIG_RESTORED | ROLLED_BACK)
            install_started=0
            install_completed=0
            last_failure=NONE
            ;;
        INSTALL_UPGRADE | INSTALL_PROBE)
            install_started=1
            install_ever_started=1
            install_completed=0
            ;;
    esac
    if [ "$backup_ready" = 1 ]; then
        backup_kind=config_and_metadata
    else
        backup_kind=none
    fi
    lock_state=$(db_lock_present)
    if is_terminal_stage "$current_stage"; then
        last_retry_safe=0
    else
        last_retry_safe=$(compute_retry_safe "$last_failure")
    fi
    hint=$(recovery_hint_for "$last_failure")
    last_recovery=${hint%%|*}
    last_remaining=${hint#*|}
    host_name=$(uname -n)
    ts=$(date -u '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || printf 'unknown')
    if [ -d "$probe_dir" ] && [ ! -L "$probe_dir" ]; then
        target_state="$probe_dir/upgrade-state.env"
        tmp_state="$probe_dir/.upgrade-state.$$.tmp"
        record=$(
            printf 'STATE_SCHEMA=2\n'
            printf 'OPERATION_ID=%s\n' "$operation_id"
            printf 'RUN_TOKEN=%s\n' "$run_token"
            printf 'INSTANCE_HOST=%s\n' "$host_name"
            printf 'WORKDIR=%s\n' "$probe_dir"
            printf 'MODE=%s\n' "$mode"
            printf 'CACHE_DIGEST=%s\n' "$cache_digest"
            printf 'SNAPSHOT_ID=%s\n' "$pinned_snapshot_id"
            printf 'INPUT_SNAPSHOT=%s\n' "$pinned_before_manifest"
            printf 'STAGE=%s\n' "$current_stage"
            printf 'PHASE_CLASS=%s\n' "$phase_class"
            printf 'INSTALL_STARTED=%s\n' "$install_started"
            printf 'INSTALL_EVER_STARTED=%s\n' "$install_ever_started"
            printf 'INSTALL_COMPLETED=%s\n' "$install_completed"
            printf 'DB_LOCK_PRESENT=%s\n' "$lock_state"
            printf 'FAILURE_REASON=%s\n' "$last_failure"
            printf 'RETRY_SAFE=%s\n' "$last_retry_safe"
            printf 'RECOVERY_ACTION=%s\n' "$last_recovery"
            printf 'REMAINING_WORK=%s\n' "$last_remaining"
            printf 'PLAN_SHA256=%s\n' "$plan_sha256"
            printf 'PAYLOADS_SHA256=%s\n' "$payloads_sha256"
            printf 'SYNC_DB_SHA256=%s\n' "$sync_db_sha256"
            printf 'VERIFIED_PACKAGES=%s\n' "$verified_packages"
            printf 'BACKUP_READY=%s\n' "$backup_ready"
            printf 'BACKUP_KIND=%s\n' "$backup_kind"
            printf 'BACKUP_DIR=%s\n' "$backup_dir"
            printf 'UPDATED_AT_UTC=%s\n' "$ts"
        ) || state_commit_error serialize
        pending="$probe_dir/.upgrade-state.pending"
        check_runner_ownership
        if state_commit_pending || [ -L "$target_state" ]; then state_commit_error conflict; fi
        if [ "$committed_state_path" = "$target_state" ] &&
           { [ ! -f "$target_state" ] || [ "$(digest "$target_state")" != "$committed_state_sha" ]; }; then
            state_commit_error drift
        fi
        mkdir -m 700 "$pending" && sync "$probe_dir" || state_commit_error begin
        (set -C; printf '%s\n' "$record" > "$tmp_state") || state_commit_error write
        chmod 600 "$tmp_state" && sync "$tmp_state" || state_commit_error flush
        mv -fT "$tmp_state" "$target_state" || state_commit_error replace
        # fsync(file) alone does not commit the directory entry. Check the
        # exact bytes before releasing ownership or acknowledging the change.
        sync "$probe_dir" || state_commit_error directory
        expected=$(printf '%s\n' "$record" | sha256sum) || state_commit_error checksum
        [ ! -e "$tmp_state" ] && [ ! -L "$tmp_state" ] && [ -f "$target_state" ] && [ ! -L "$target_state" ] &&
            [ "$(digest "$target_state")" = "${expected%% *}" ] || state_commit_error readback
        committed_state_path=$target_state
        committed_state_sha=${expected%% *}
        if [ "$current_stage" = FINALIZED ] || [ "$in_failure" = 1 ]; then
            clear_active_pid_marker
        fi
        rmdir "$pending" && sync "$probe_dir" || state_commit_error finish
        state_updated_at_utc=$ts
    else
        state_commit_error workdir
    fi
}

state_fail() {
    state_error=$1
    state_detail=$2
    last_failure=$1
    last_retry_safe=0
    last_recovery=INSPECT_STATE
    last_remaining=$2
    return 1
}

load_state() {
    reset_state_vars
    target_state="$probe_dir/upgrade-state.env"
    if [ ! -e "$target_state" ] && [ ! -L "$target_state" ]; then
        state_fail STATE_MISSING "upgrade state file not found"
        return 1
    fi
    if [ ! -f "$target_state" ] || [ -L "$target_state" ]; then
        state_fail CORRUPT_STATE "upgrade state file is not a regular file"
        return 1
    fi
    size_bytes=$(wc -c < "$target_state" | tr -d ' ')
    case "$size_bytes" in
        '' | *[!0-9]*) state_fail CORRUPT_STATE "cannot determine state file size"; return 1 ;;
    esac
    if [ "$size_bytes" -eq 0 ] || [ "$size_bytes" -gt 16384 ]; then
        state_fail CORRUPT_STATE "upgrade state file empty or oversized"
        return 1
    fi
    perm=$(stat -c %a "$target_state" 2>/dev/null || printf '')
    if [ "$(id -u)" = 0 ] && [ "$probe_dir" = /var/tmp/orchestella-w0207 ]; then
        if [ "$(stat -c %u:%a "$target_state" 2>/dev/null || printf '')" != 0:600 ]; then
            state_fail CORRUPT_STATE "unsafe state file ownership or permissions"
            return 1
        fi
    else
        case "$perm" in
            '' | *[2367]? | *[2367]) state_fail CORRUPT_STATE "state file is group/world writable"; return 1 ;;
        esac
    fi
    committed_state_path=$target_state
    committed_state_sha=$(digest "$target_state") || { state_fail CORRUPT_STATE "cannot read state"; return 1; }
    if grep -q "$(printf '\r')" "$target_state"; then
        state_fail CORRUPT_STATE "state file contains CR characters"
        return 1
    fi
    last_byte=$(awk 'END { if (NR == 0) print "empty" }' "$target_state")
    if [ "$last_byte" = empty ]; then
        state_fail CORRUPT_STATE "state file has no entries"
        return 1
    fi
    seen_keys=' '
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            *=*) ;;
            *) state_fail CORRUPT_STATE "malformed line in state file"; return 1 ;;
        esac
        k=${line%%=*}
        v=${line#*=}
        case "$seen_keys" in
            *" $k "*) state_fail CORRUPT_STATE "duplicate key $k in state file"; return 1 ;;
        esac
        seen_keys="$seen_keys$k "
        case "$k" in
            STATE_SCHEMA) state_schema=$v ;;
            OPERATION_ID) state_op_id=$v ;;
            RUN_TOKEN) state_run_token=$v ;;
            INSTANCE_HOST) state_host=$v ;;
            WORKDIR) state_workdir=$v ;;
            MODE) state_mode=$v ;;
            CACHE_DIGEST) state_cache_digest=$v ;;
            SNAPSHOT_ID) state_snapshot_id=$v ;;
            INPUT_SNAPSHOT) state_input_snapshot=$v ;;
            STAGE) current_stage=$v ;;
            PHASE_CLASS) phase_class=$v ;;
            INSTALL_STARTED) install_started=$v ;;
            INSTALL_EVER_STARTED) install_ever_started=$v ;;
            INSTALL_COMPLETED) install_completed=$v ;;
            DB_LOCK_PRESENT) state_db_lock_present=$v ;;
            FAILURE_REASON) last_failure=$v ;;
            RETRY_SAFE) last_retry_safe=$v ;;
            RECOVERY_ACTION) last_recovery=$v ;;
            REMAINING_WORK) last_remaining=$v ;;
            PLAN_SHA256) plan_sha256=$v ;;
            PAYLOADS_SHA256) payloads_sha256=$v ;;
            SYNC_DB_SHA256) sync_db_sha256=$v ;;
            VERIFIED_PACKAGES) verified_packages=$v ;;
            BACKUP_READY) backup_ready=$v ;;
            BACKUP_KIND) backup_kind=$v ;;
            BACKUP_DIR) state_backup_dir=$v ;;
            UPDATED_AT_UTC) state_updated_at_utc=$v ;;
            *) state_fail CORRUPT_STATE "unknown key $k in state file"; return 1 ;;
        esac
    done < "$target_state"

    if [ "$state_schema" = 1 ]; then
        state_fail LEGACY_STATE_SCHEMA "legacy schema v1 state requires read-only inspection"
        return 1
    fi
    if [ "$state_schema" != 2 ]; then
        state_fail STATE_SCHEMA_MISMATCH "unsupported state schema version: ${state_schema:-missing}"
        return 1
    fi
    for req_key in OPERATION_ID RUN_TOKEN INSTANCE_HOST WORKDIR MODE CACHE_DIGEST SNAPSHOT_ID INPUT_SNAPSHOT \
        STAGE PHASE_CLASS INSTALL_STARTED INSTALL_EVER_STARTED INSTALL_COMPLETED DB_LOCK_PRESENT \
        FAILURE_REASON RETRY_SAFE RECOVERY_ACTION REMAINING_WORK PLAN_SHA256 SYNC_DB_SHA256 \
        VERIFIED_PACKAGES BACKUP_READY BACKUP_KIND BACKUP_DIR UPDATED_AT_UTC; do
        case "$seen_keys" in
            *" $req_key "*) ;;
            *) state_fail CORRUPT_STATE "missing required key $req_key in state file"; return 1 ;;
        esac
    done
    is_hex32 "$state_op_id" || { state_fail CORRUPT_STATE "invalid OPERATION_ID format"; return 1; }
    if [ -d "$probe_dir/transaction" ] || [ -e "$probe_dir/transaction/op.id" ] || [ -L "$probe_dir/transaction/op.id" ]; then
        if [ ! -f "$probe_dir/transaction/op.id" ] || [ -L "$probe_dir/transaction/op.id" ]; then
            state_fail OPERATION_ID_MISMATCH "transaction op.id missing or unsafe"
            return 1
        fi
        tx_op_id=$(tr -d '\n' < "$probe_dir/transaction/op.id")
        if [ "$tx_op_id" != "$state_op_id" ]; then
            state_fail OPERATION_ID_MISMATCH "state OPERATION_ID does not match transaction/op.id"
            return 1
        fi
    fi
    operation_id=$state_op_id
    if [ -n "${W0207_EXPECTED_OP_ID:-}" ] && [ "$operation_id" != "$W0207_EXPECTED_OP_ID" ]; then
        state_fail OPERATION_ID_MISMATCH "transaction changed after inspection"
        return 1
    fi

    if [ -n "${run_token:-}" ] && [ "$state_run_token" != "$run_token" ]; then
        state_fail INSTANCE_MISMATCH "state RUN_TOKEN does not match target run token"
        return 1
    fi
    expected_host=$(uname -n)
    if [ "$state_host" != "$expected_host" ]; then
        state_fail INSTANCE_HOST_MISMATCH "state INSTANCE_HOST does not match current host"
        return 1
    fi
    if [ "$state_workdir" != "$probe_dir" ]; then
        state_fail WORKDIR_MISMATCH "state WORKDIR does not match probe directory"
        return 1
    fi
    if [ -n "${mode:-}" ] && [ "$state_mode" != "$mode" ]; then
        state_fail INPUT_SOURCE_MISMATCH "state MODE does not match requested mode"
        return 1
    fi
    if [ -n "${cache_digest:-}" ] && [ "$state_cache_digest" != "$cache_digest" ]; then
        state_fail INPUT_SOURCE_MISMATCH "state CACHE_DIGEST does not match requested cache digest"
        return 1
    fi
    if [ "$state_snapshot_id" != "$pinned_snapshot_id" ] || [ "$state_input_snapshot" != "$pinned_before_manifest" ]; then
        state_fail INPUT_SNAPSHOT_MISMATCH "state snapshot does not match pinned 2026-10 input"
        return 1
    fi
    if [ "$state_backup_dir" != "$backup_dir" ]; then
        state_fail BACKUP_DIR_MISMATCH "state BACKUP_DIR does not match expected backup directory"
        return 1
    fi
    case "$current_stage" in
        INIT | PREFLIGHT | KEYRING | SYNC | PLAN | DOWNLOAD | VERIFY | BACKUP | \
        INSTALL_UPGRADE | INSTALL_PROBE | POST_CHECK | FINALIZED | FAILED | CONFIG_RESTORED | ROLLED_BACK) ;;
        *) state_fail CORRUPT_STATE "unknown STAGE value: $current_stage"; return 1 ;;
    esac
    case "$phase_class" in
        init | download | transaction | post | done) ;;
        *) state_fail CORRUPT_STATE "unknown PHASE_CLASS value: $phase_class"; return 1 ;;
    esac
    for flag_val in "$install_started" "$install_ever_started" "$install_completed" "$state_db_lock_present" "$last_retry_safe" "$backup_ready"; do
        case "$flag_val" in
            0 | 1) ;;
            *) state_fail CORRUPT_STATE "boolean field outside {0,1}"; return 1 ;;
        esac
    done
    case "$verified_packages" in
        '' | *[!0-9]*) state_fail CORRUPT_STATE "invalid VERIFIED_PACKAGES integer"; return 1 ;;
    esac
    if [ "$plan_sha256" != none ] && ! is_hex64 "$plan_sha256"; then
        state_fail CORRUPT_STATE "invalid PLAN_SHA256 digest"
        return 1
    fi
    if [ "$sync_db_sha256" != none ] && ! is_hex64 "$sync_db_sha256"; then
        state_fail CORRUPT_STATE "invalid SYNC_DB_SHA256 digest"
        return 1
    fi
    if [ "$backup_ready" = 1 ] && [ "$backup_kind" != config_and_metadata ]; then
        state_fail STATE_CONTRADICTION "backup_ready=1 requires BACKUP_KIND=config_and_metadata"
        return 1
    fi
    if [ "$backup_ready" = 0 ] && [ "$backup_kind" != none ]; then
        state_fail STATE_CONTRADICTION "backup_ready=0 requires BACKUP_KIND=none"
        return 1
    fi
    if [ "$current_stage" = FINALIZED ]; then
        if [ "$install_started" != 0 ] || [ "$install_completed" != 1 ] || [ "$install_ever_started" != 1 ] || \
           [ "$last_failure" != NONE ] || [ "$last_retry_safe" != 0 ] || [ "$state_db_lock_present" != 0 ]; then
            state_fail STATE_CONTRADICTION "FINALIZED state carries contradictory or stale in-flight flags"
            return 1
        fi
    fi
    if [ "$current_stage" = CONFIG_RESTORED ] || [ "$current_stage" = ROLLED_BACK ]; then
        if [ "$install_started" != 0 ] || [ "$install_completed" != 0 ] || [ "$install_ever_started" != 0 ] || \
           [ "$last_failure" != NONE ] || [ "$last_retry_safe" != 0 ]; then
            state_fail STATE_CONTRADICTION "restored terminal state carries contradictory flags"
            return 1
        fi
    fi
    if [ "$install_completed" = 1 ] && [ "$current_stage" != FINALIZED ]; then
        state_fail STATE_CONTRADICTION "INSTALL_COMPLETED=1 outside FINALIZED stage"
        return 1
    fi
    if [ "$install_started" = 1 ] && { [ "$install_ever_started" != 1 ] || [ "$install_completed" != 0 ]; }; then
        state_fail STATE_CONTRADICTION "INSTALL_STARTED=1 conflicts with lifecycle flags"
        return 1
    fi
    case "$current_stage" in
        INSTALL_UPGRADE | INSTALL_PROBE)
            if [ "$install_started" != 1 ]; then
                state_fail STATE_CONTRADICTION "install stage requires INSTALL_STARTED=1"
                return 1
            fi
            ;;
    esac
    # Validate the main record first. Interrupted publication forbids recovery
    # but a validated owner is still needed for a safe, graceful shutdown.
    if [ "$(digest "$target_state")" != "$committed_state_sha" ]; then
        state_fail STATE_CONTRADICTION "state changed during inspection"
        return 1
    fi
    if state_commit_pending; then
        state_fail STATE_COMMIT_INCOMPLETE "uncommitted state found; inspect read-only"
        return 1
    fi
    return 0
}

emit_recovery_summary() {
    lock_state=$(db_lock_present)
    if [ "$lock_state" = 1 ]; then last_retry_safe=0; fi
    part_count=$(find "$cache" -maxdepth 2 -type f -name '*.part' 2>/dev/null | wc -l | tr -d ' ' || printf '0')
    pkg_count=$(count_complete_cache_packages)
    planned_cached_count=$(count_planned_cached_packages)
    printf 'STATE_SCHEMA=%s\n' "${state_schema:-2}"
    printf 'OPERATION_ID=%s\n' "${operation_id:-none}"
    printf 'UPGRADE_STATE_STAGE=%s\n' "$current_stage"
    printf 'UPGRADE_PHASE_CLASS=%s\n' "$phase_class"
    printf 'INSTALL_STARTED=%s\n' "$install_started"
    printf 'INSTALL_EVER_STARTED=%s\n' "$install_ever_started"
    printf 'INSTALL_COMPLETED=%s\n' "$install_completed"
    printf 'DB_LOCK_PRESENT=%s\n' "$lock_state"
    printf 'FAILURE_REASON=%s\n' "$last_failure"
    printf 'ABRUPT_EXIT_VERIFIED=%s\n' "${abrupt_exit_verified:-0}"
    printf 'INFERRED_FAILURE_REASON=%s\n' "${inferred_failure_reason:-NONE}"
    printf 'RETRY_SAFE=%s\n' "$last_retry_safe"
    printf 'RECOVERY_ACTION=%s\n' "$last_recovery"
    printf 'REMAINING_WORK=%s\n' "$last_remaining"
    printf 'VERIFIED_PACKAGES=%s\n' "$verified_packages"
    printf 'CACHED_PACKAGE_COUNT=%s\n' "$pkg_count"
    printf 'PLANNED_CACHED_PACKAGES=%s\n' "$planned_cached_count"
    printf 'PARTIAL_FILE_COUNT=%s\n' "$part_count"
    printf 'BACKUP_READY=%s\n' "$backup_ready"
    printf 'BACKUP_KIND=%s\n' "$backup_kind"
    printf 'STATE_UPDATED_AT_UTC=%s\n' "${state_updated_at_utc:-unknown}"
    printf 'RECOVERY_LAYER=qa_guest_shell\n'
}

# Evaluate pre-install STAGE with FAILURE_REASON=NONE (e.g. abrupt SIGKILL / power loss
# where no exit trap ran). Never blindly whitelist NONE: every identity, lock, process,
# baseline config, and live installed package manifest invariant must match read-only.
evaluate_abrupt_exit_recovery() {
    abrupt_exit_verified=0
    inferred_failure_reason=NONE
    [ "$last_failure" = NONE ] && [ "$phase_class" = download ] || return 1
    case "$current_stage" in
        PREFLIGHT | KEYRING | SYNC | PLAN | DOWNLOAD | VERIFY | BACKUP) ;;
        *) return 1 ;;
    esac
    verify_retry_inputs abrupt || return 2
    abrupt_exit_verified=1
    inferred_failure_reason=ABRUPT_PROCESS_EXIT
    last_retry_safe=1
    last_recovery=RETRY_DOWNLOAD
    last_remaining='abrupt pre-install exit verified unmodified; clean owned partials and resume download safely'
    return 0
}

# Trapped failures clear the PID marker, unlike a SIGKILL. A surviving marker
# must still identify this transaction and a dead runner before any mutation.
verify_retry_inputs() {
    if [ "$phase_class" != download ] || [ -L "$probe_dir/transaction" ]; then
        last_failure=STATE_CONTRADICTION
        last_retry_safe=0
        last_recovery=INSPECT_STATE
        last_remaining='invalid recovery phase or transaction directory'
        return 2
    fi
    if [ "$install_started" != 0 ] || [ "$install_ever_started" != 0 ] || [ "$install_completed" != 0 ] || [ "$state_db_lock_present" != 0 ]; then
        last_failure=STATE_CONTRADICTION
        last_retry_safe=0
        last_recovery=INSPECT_STATE
        last_remaining='abrupt-exit state conflicts with install or lock flags; stopped read-only'
        return 2
    fi
    if [ "$(db_lock_present)" = 1 ]; then
        last_failure=DB_LOCK_ACTIVE
        last_retry_safe=0
        last_recovery=INSPECT_LOCK_AND_PROCESS
        last_remaining='db.lck present after abrupt exit; never remove db.lck blindly'
        return 2
    fi
    if { [ "$1" = abrupt ] || [ -e "$probe_dir/transaction/active.pid" ] ||
         [ -L "$probe_dir/transaction/active.pid" ]; } && ! runner_marker_valid; then
        last_failure=STATE_CONTRADICTION
        last_retry_safe=0
        last_recovery=INSPECT_STATE
        last_remaining='missing or inconsistent runner identity; stopped read-only'
        return 2
    fi
    if [ -n "$(active_pacman_pid || :)" ] || runner_process_still_alive; then
        last_failure=UPGRADE_PROCESS_ACTIVE
        last_retry_safe=0
        last_recovery=INSPECT_LOCK_AND_PROCESS
        last_remaining='upgrade runner or pacman process is still active; wait before recovery'
        return 2
    fi
    if [ -e "$persist" ] || [ -L "$persist" ]; then
        last_failure=STATE_CONTRADICTION
        last_retry_safe=0
        last_recovery=INSPECT_STATE
        last_remaining='persist marker already exists despite incomplete DOWNLOAD/NONE state; stopped read-only'
        return 2
    fi
    if [ ! -d "$probe_dir/transaction" ] || [ ! -f "$probe_dir/transaction/op.id" ] || [ -L "$probe_dir/transaction/op.id" ]; then
        last_failure=OPERATION_ID_MISMATCH
        last_retry_safe=0
        last_recovery=INSPECT_STATE
        last_remaining='transaction op.id missing for abrupt-exit verification; stopped read-only'
        return 2
    fi
    if [ "$(tr -d '\n' < "$probe_dir/transaction/op.id")" != "$operation_id" ]; then
        last_failure=OPERATION_ID_MISMATCH
        last_retry_safe=0
        last_recovery=INSPECT_STATE
        last_remaining='transaction op.id disagrees with state OPERATION_ID; stopped read-only'
        return 2
    fi
    if [ ! -f "$probe_dir/before" ] || [ -L "$probe_dir/before" ] || [ "$(digest "$probe_dir/before")" != "$pinned_before_manifest" ]; then
        last_failure=INPUT_SNAPSHOT_MISMATCH
        last_retry_safe=0
        last_recovery=INSPECT_STATE
        last_remaining='pre-upgrade manifest missing or differs from pinned snapshot; stopped read-only'
        return 2
    fi
    live_manifest_sha=$(current_installed_manifest_sha256)
    if ! is_hex64 "$live_manifest_sha" || [ "$live_manifest_sha" != "$pinned_before_manifest" ]; then
        last_failure=SYSTEM_MODIFIED_UNEXPECTEDLY
        last_retry_safe=0
        last_recovery=RESTORE_BACKUP
        last_remaining='live installed package set differs from pre-upgrade baseline; restore cold backup'
        return 2
    fi
    if [ "$current_stage" != PREFLIGHT ]; then
        if [ ! -f "$probe_dir/system-config" ] || [ -L "$probe_dir/system-config" ] || ! sha256sum --check --status "$probe_dir/system-config" 2>/dev/null; then
            last_failure=CONFIG_CHANGED
            last_retry_safe=0
            last_recovery=RESTORE_BACKUP
            last_remaining='system pacman.conf missing baseline or changed since upgrade start; stopped read-only'
            return 2
        fi
        if [ ! -f "$probe_dir/original-mirrors" ] || [ -L "$probe_dir/original-mirrors" ] || \
           [ "$(digest "$probe_dir/original-mirrors")" != "$(digest "$system_mirrorlist")" ]; then
            last_failure=CONFIG_CHANGED
            last_retry_safe=0
            last_recovery=RESTORE_BACKUP
            last_remaining='system mirrorlist missing baseline or changed since upgrade start; stopped read-only'
            return 2
        fi
    fi
    # An interrupted initial sync has no plan to reuse. Execution must replan.
    if [ "$current_stage" = FAILED ] && [ "$plan_sha256" = none ] &&
       [ "$sync_db_sha256" = none ] && [ "$payloads_sha256" = none ]; then
        return 0
    fi
    case "$current_stage" in
        DOWNLOAD | VERIFY | BACKUP | FAILED)
            if [ ! -f "$probe_dir/plan" ] || [ -L "$probe_dir/plan" ] || [ ! -s "$probe_dir/plan" ] || \
               [ ! -f "$probe_dir/payloads" ] || [ -L "$probe_dir/payloads" ] || [ ! -s "$probe_dir/payloads" ] || \
               [ "$(digest "$probe_dir/payloads")" != "$payloads_sha256" ] || \
               { [ "$last_failure" != REPOSITORY_DRIFT ] && ! sync_files_match; } || \
               [ "$(digest "$probe_dir/plan")" != "$plan_sha256" ]; then
                last_failure=STATE_CONTRADICTION
                last_retry_safe=0
                last_recovery=INSPECT_STATE
                last_remaining='download-stage plan/payloads/database metadata inconsistent with persisted state; stopped read-only'
                return 2
            fi
            ;;
    esac
    return 0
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
    if [ "$code" -eq 0 ]; then
        code=1
    fi
    if [ "$in_failure" = 0 ]; then
        in_failure=1
        if [ "$install_started" = 1 ] && [ "$reason" != "BAD_SIGNATURE" ] && [ "$reason" != "CONFIG_CHANGED" ]; then
            reason=INTERRUPTED_TRANSACTION
        fi
        # Check the pinned inputs before write_state can recalculate a payload
        # hash. Never promise a retry that a fresh recover plan would reject.
        if [ -n "$state_updated_at_utc" ] && [ "$(compute_retry_safe "$reason")" = 1 ] &&
           ! (current_stage=FAILED; last_failure=$reason; verify_retry_inputs trapped); then
            reason=STATE_CONTRADICTION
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
    if [ "$1" = "$system_pacman_conf" ] && printf '%s\n' "$effective" | grep -q '^CacheServer'; then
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

# Match diagnostic patterns only on non-debug lines so package filenames such as
# `libgpg-error` inside `debug: checking signature for ...` never trip failure rules.
non_debug_match() {
    { grep -v '^debug:' "$1" 2>/dev/null || :; } | grep -Eiq "$2"
}

classify_pacman_failure() {
    stage_name=$1
    exit_code=$2
    log_path=$3
    if [ "$install_started" = 1 ] || [ "$stage_name" = INSTALL_UPGRADE ] || [ "$stage_name" = INSTALL ]; then
        if non_debug_match "$log_path" 'invalid|corrupt|signature.*(unknown|missing|failed|error)|unknown trust'; then
            printf 'BAD_SIGNATURE\n'
        elif non_debug_match "$log_path" 'no space left'; then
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
    elif [ "$(db_lock_present)" = 1 ] || non_debug_match "$log_path" 'unable to lock database'; then
        printf 'DB_LOCK_ACTIVE\n'
    elif non_debug_match "$log_path" 'no space left'; then
        printf 'LOW_DISK_SPACE\n'
    elif non_debug_match "$log_path" 'invalid|corrupt|signature.*(unknown|missing|failed|error)|unknown trust'; then
        printf 'BAD_SIGNATURE\n'
    elif non_debug_match "$log_path" 'returned error: 404|404 not found'; then
        printf 'REPOSITORY_DRIFT\n'
    elif non_debug_match "$log_path" 'could not resolve host|failed to connect|certificate|ssl|returned error: (429|50[0234])'; then
        printf 'MIRROR_UNREACHABLE\n'
    elif [ "$exit_code" -eq 124 ] || non_debug_match "$log_path" 'timed out|timeout was reached|operation too slow|connection reset|partial'; then
        printf 'DOWNLOAD_INTERRUPTED\n'
    elif non_debug_match "$log_path" 'permission denied|sandbox.*fail'; then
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
    if non_debug_match "$log" 'invalid|corrupt|signature.*(unknown|missing|failed|error)|unknown trust|sandbox.*fail|no space left|permission denied|certificate|unable to lock database'; then
        return 1
    fi
    [ "$2" -eq 124 ] || { [ "$2" -eq 1 ] &&
        non_debug_match "$log" 'timed out|timeout was reached|operation too slow|could not resolve host|failed to connect|connection reset|ssl connection timeout|returned error: (429|50[0234])'; }
}

transient_mirror_errors_only() {
    case "$1" in SYNC|DOWNLOAD) ;; *) return 1 ;; esac
    log_path=$2
    if grep '^error:' "$log_path" | grep -Evq '^error: failed retrieving file '; then
        return 1
    fi
    if grep '^error:' "$log_path" | grep -Eiq 'certificate|invalid|corrupt|signature|unknown trust|no space left|permission denied|sandbox'; then
        return 1
    fi
    return 0
}

run_pacman() {
    name=$1
    attempts=$2
    cap=$3
    shift 3
    attempt=1
    mkdir -p -m 700 "$probe_dir/attempts"
    run_logs=$(mktemp -d "$probe_dir/attempts/${operation_id}-$name.XXXXXXXX") ||
        fail_with POLICY_VIOLATION 'cannot isolate pacman attempt'
    printf 'PACMAN_%s_RUN=%s\n' "$name" "${run_logs##*/}"
    while :; do
        log="$run_logs/$name.$attempt.log"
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
            hb_sleep=
            trap 'if [ -n "$hb_sleep" ]; then kill "$hb_sleep" 2>/dev/null || :; fi; exit 0' TERM INT
            if [ "$name" = DOWNLOAD ]; then
                while kill -0 "$pacman_pid" 2>/dev/null; do
                    if test -n "$(find "$cache" -mindepth 1 -maxdepth 1 -type d -name 'download-*' -user alpm -print -quit 2>/dev/null)"; then
                        printf 'alpm\n' > "$log.temp-owner"
                        break
                    fi
                    sleep 0.2 &
                    hb_sleep=$!
                    wait "$hb_sleep" 2>/dev/null || :
                    hb_sleep=
                done
            fi
            while kill -0 "$pacman_pid" 2>/dev/null; do
                sleep 60 &
                hb_sleep=$!
                wait "$hb_sleep" 2>/dev/null || :
                hb_sleep=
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
        if [ "$rc" -eq 0 ]; then
            if ! grep -q '^error:' "$log"; then
                break
            fi
            if transient_mirror_errors_only "$name" "$log"; then
                transient_count=$(grep -c '^error: failed retrieving file ' "$log" || :)
                printf 'PACMAN_%s_TRANSIENT_MIRROR_ERRORS=%s\n' "$name" "$transient_count"
                grep -E '^(error:|warning:)' "$log" | tail -n 6 || :
                break
            fi
        fi
        grep -E '^(error:|warning:)' "$log" | tail -n 6 || :
        if [ "$attempt" -ge "$attempts" ] || ! retryable_download "$name" "$rc"; then
            reason=$(classify_pacman_failure "$name" "$rc" "$log")
            fail_rc=$rc
            [ "$fail_rc" -ne 0 ] || fail_rc=1
            fail_with "$reason" "pacman $name attempt=$attempt rc=$rc" "$fail_rc"
        fi
        sleep 5
        attempt=$((attempt + 1))
    done
    printf 'PACMAN_%s_ATTEMPTS=%s\n' "$name" "$attempt"
    last_pacman_log="$log"
    if [ "$name" = DOWNLOAD ]; then
        cat "$run_logs"/DOWNLOAD.*.log > "$run_logs/transfers" || fail_with POLICY_VIOLATION 'missing transfer logs'
        last_pacman_log="$run_logs/transfers"
        if [ -f "$log.temp-owner" ] && grep -qx alpm "$log.temp-owner"; then
            printf 'PACMAN_DOWNLOAD_TEMP_OWNER=alpm\n'
        elif [ "$resume_mode" = 1 ] && ! grep -Eiq 'downloading |retrieving ' "$log"; then
            printf 'PACMAN_DOWNLOAD_TEMP_OWNER=not_required_all_cached\n'
        else
            fail_with POLICY_VIOLATION 'no alpm-owned temporary download observed'
        fi
    fi
    # Verify planned downloaded packages and signatures are root-owned;
    # keep the find command compatible with existing test stubs and verify
    # no .part files remain in verify_downloads.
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
    printf 'UPGRADE_STATE_STAGE=VERIFY\n'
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
        if [ "$resume_mode" = 1 ]; then printf 'VERIFIED_PACKAGES=%s\n' "$count"; fi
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
    cp "$system_pacman_conf" "$backup_dir/pacman.conf"
    cp "$system_mirrorlist" "$backup_dir/mirrorlist"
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
    backup_kind=config_and_metadata
    printf 'BACKUP_READY=1\nBACKUP_KIND=config_and_metadata\nBACKUP_SCOPE=metadata_and_config_only\nFULL_COLD_BACKUP_AVAILABLE=0\nBACKUP_DIR=%s\n' "$backup_dir"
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
                print "Server = https://mirrors.ustc.edu.cn/archlinuxarm/$arch/$repo"
                print "Server = https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/$arch/$repo"
                print "Server = https://mirrors.bfsu.edu.cn/archlinuxarm/$arch/$repo"
                print "Server = https://ca.us.mirror.archlinuxarm.org/$arch/$repo"
                print "Server = https://fl.us.mirror.archlinuxarm.org/$arch/$repo"
                print "Server = https://de3.mirror.archlinuxarm.org/$arch/$repo"
            }
            next
        }
        {print}
    ' "$system_pacman_conf" > "$config"
    check_policy "$config"
}

# Only signature-checked payloads from this attempt reduce the space requirement.
cached_planned_kib() {
    awk -F'|' 'NF == 5 && $2 ~ /^[0-9]+$/ { n+=$2 } END { print int(n/1024) }' "$1"
}

# Clean ONLY temporary .part objects owned by this transaction (present in
# $probe_dir/payloads), with explicit directory depth bounds:
# - depth 1: $cache/<planned>.part or $cache/<planned>.sig.part
# - depth 2: $cache/download-*/<planned>.part (regular non-symlink download-* dir
#   containing no nested directories, symlinks, or unknown non-planned entries)
# Any unowned .part, unknown file in download-*, symlink, or deeper nesting fails closed.
cleanup_partial_downloads() {
    cleaned_parts=0
    remaining_parts=0
    unowned_objects=0
    cleanup_failed=0

    # Fail closed if any cache entry deeper than depth 2 exists under download-*.
    deep_check="$probe_dir/.deep-check.$$"
    if find "$cache" -mindepth 3 -maxdepth 3 -path "$cache/download-*/*" > "$deep_check" 2>/dev/null; then
        if [ -s "$deep_check" ]; then
            rm -f -- "$deep_check"
            printf 'PART_CLEANUP_FAILED=1\nUNOWNED_CACHE_OBJECT_DETECTED=1\nCLEANED_PART_FILES=0\nREMAINING_PART_FILES=nested\n'
            return 1
        fi
    fi
    rm -f -- "$deep_check"

    # Depth 1: top-level $cache/*.part files owned by this transaction.
    top_parts="$probe_dir/.part-top.$$"
    if ! find "$cache" -mindepth 1 -maxdepth 1 -name '*.part' > "$top_parts"; then
        rm -f -- "$top_parts"
        printf 'PART_CLEANUP_FAILED=1\nCLEANED_PART_FILES=0\nREMAINING_PART_FILES=unknown\n'
        return 1
    fi
    while IFS= read -r part; do
        [ -n "$part" ] || continue
        base=${part##*/}
        if [ -L "$part" ] || [ ! -f "$part" ]; then
            cleanup_failed=1
            unowned_objects=$((unowned_objects + 1))
            continue
        fi
        if ! is_owned_part_basename "$base"; then
            cleanup_failed=1
            unowned_objects=$((unowned_objects + 1))
            continue
        fi
        if rm -- "$part"; then
            if [ -e "$part" ] || [ -L "$part" ]; then
                cleanup_failed=1
            else
                cleaned_parts=$((cleaned_parts + 1))
            fi
        else
            cleanup_failed=1
        fi
    done < "$top_parts"
    rm -f -- "$top_parts"

    # Depth 1/2: stale download-* directories owned by pacman 7 DownloadUser.
    # Only remove owned .part files inside a non-symlink download-* dir that has
    # zero unknown files or subdirectories, then rmdir the empty dir.
    stale_list="$probe_dir/.stale-dirs.$$"
    if ! find "$cache" -mindepth 1 -maxdepth 1 -type d -name 'download-*' > "$stale_list"; then
        rm -f -- "$stale_list"
        printf 'STALE_DOWNLOAD_DIR_CHECK_FAILED=1\nCLEANED_PART_FILES=%s\nREMAINING_PART_FILES=unknown\n' "$cleaned_parts"
        return 1
    fi
    while IFS= read -r sdir; do
        [ -n "$sdir" ] || continue
        if [ -L "$sdir" ] || [ ! -d "$sdir" ]; then
            cleanup_failed=1
            unowned_objects=$((unowned_objects + 1))
            continue
        fi
        dir_entries="$probe_dir/.sdir-entries.$$"
        if ! find "$sdir" -mindepth 1 -maxdepth 1 > "$dir_entries"; then
            rm -f -- "$dir_entries"
            cleanup_failed=1
            continue
        fi
        dir_has_unknown=0
        while IFS= read -r entry; do
            [ -n "$entry" ] || continue
            ebase=${entry##*/}
            if [ -L "$entry" ] || [ ! -f "$entry" ] || ! is_owned_part_basename "$ebase"; then
                dir_has_unknown=1
                unowned_objects=$((unowned_objects + 1))
                break
            fi
        done < "$dir_entries"
        if [ "$dir_has_unknown" = 1 ]; then
            rm -f -- "$dir_entries"
            rm -f -- "$stale_list"
            printf 'PART_CLEANUP_FAILED=1\nUNOWNED_CACHE_OBJECT_DETECTED=1\nSTALE_DOWNLOAD_DIR_REMAINS=%s\nCLEANED_PART_FILES=%s\nREMAINING_PART_FILES=unknown\n' \
                "$sdir" "$cleaned_parts"
            return 1
        fi
        while IFS= read -r entry; do
            [ -n "$entry" ] || continue
            if rm -- "$entry"; then
                if [ -e "$entry" ] || [ -L "$entry" ]; then
                    cleanup_failed=1
                else
                    cleaned_parts=$((cleaned_parts + 1))
                fi
            else
                cleanup_failed=1
            fi
        done < "$dir_entries"
        rm -f -- "$dir_entries"
        if ! rmdir -- "$sdir"; then
            rm -f -- "$stale_list"
            printf 'STALE_DOWNLOAD_DIR_REMAINS=%s\nCLEANED_PART_FILES=%s\nREMAINING_PART_FILES=0\n' "$sdir" "$cleaned_parts"
            return 1
        fi
    done < "$stale_list"
    rm -f -- "$stale_list"

    # Fail closed if any non-download-* subdirectory under cache still hides .part files.
    rem_list="$probe_dir/.rem-list.$$"
    if ! find "$cache" -maxdepth 2 -type f -name '*.part' > "$rem_list"; then
        rm -f -- "$rem_list"
        printf 'PART_CLEANUP_FAILED=1\nCLEANED_PART_FILES=%s\nREMAINING_PART_FILES=unknown\n' "$cleaned_parts"
        return 1
    fi
    remaining_parts=$(wc -l < "$rem_list" | tr -d ' ')
    rm -f -- "$rem_list"
    if [ "$unowned_objects" -gt 0 ]; then
        printf 'UNOWNED_CACHE_OBJECT_DETECTED=1\nUNOWNED_CACHE_OBJECT_COUNT=%s\n' "$unowned_objects"
    fi
    if [ "$cleanup_failed" = 1 ] || [ "$remaining_parts" -gt 0 ]; then
        printf 'PART_CLEANUP_FAILED=1\nCLEANED_PART_FILES=%s\nREMAINING_PART_FILES=%s\n' "$cleaned_parts" "$remaining_parts"
        return 1
    fi
    printf 'PART_CLEANUP_OK=1\nCLEANED_PART_FILES=%s\nREMAINING_PART_FILES=0\n' "$cleaned_parts"
    return 0
}

# Snapshot only planned packages that are ALREADY complete and pass detached
# GPG signature verification BEFORE run_pacman DOWNLOAD. Unverified, corrupt,
# sigless, .part, or unrelated files are never admitted as reusable cache.
snapshot_pre_download_verified_cache() {
    out_verified=$1
    out_existed=$2
    : > "$out_verified"
    : > "$out_existed"
    while IFS= read -r filename; do
        is_complete_pkg_name "$filename" || continue
        pkg="$cache/$filename"
        sig="$pkg.sig"
        if [ -f "$pkg" ] && [ ! -L "$pkg" ] && [ -s "$pkg" ]; then
            psha=$(digest "$pkg")
            printf '%s|%s\n' "$filename" "$psha" >> "$out_existed"
            if [ -f "$sig" ] && [ ! -L "$sig" ] && [ -s "$sig" ]; then
                if pacman-key --verify "$sig" "$pkg" > "$probe_dir/pre-sig-verify.log" 2>&1; then
                    sz=$(wc -c < "$pkg" | tr -d ' ')
                    ssha=$(digest "$sig")
                    identity=$(stat -c '%d:%i:%z' "$pkg")
                    printf '%s|%s|%s|%s|%s\n' "$filename" "$sz" "$psha" "$ssha" "$identity" >> "$out_verified"
                fi
            fi
        fi
    done < "$probe_dir/payloads"
}

package_transferred_in_log() {
    fname=$1
    log_path=$2
    [ -n "$log_path" ] && [ -f "$log_path" ] || return 1
    # libalpm 7 prefixes curl records with "debug: <file>: ". Compare the entire
    # literal basename (including epoch colons). A signature or failed mirror
    # cannot supply the HTTP result for a different transfer. Once libalpm 7
    # debug transfer lines exist for this exact filename, a bare "downloading"
    # progress line must never override a failed or truncated curl transfer.
    awk -v name="$fname" '
        BEGIN { prefix="debug: " name ": " }
        index($0,prefix)==1 {
            event=substr($0,length(prefix)+1)
            if (event ~ /^(url is |maxsize |opened tempfile |curl returned result |response code )/) {
                saw_curl_debug=1
            }
            if (event ~ /^(url is |maxsize |opened tempfile )/) pending=0
            if (event ~ /^curl returned result /) {
                pending=(event=="curl returned result 0 from transfer")
            }
            if (event ~ /^response code /) {
                if (pending && event ~ /^response code (200|206)$/) curl_found=1
                pending=0
            }
            next
        }
        /^[[:space:]]*(downloading|retrieving)[[:space:]]/ {
            rest=$0
            offset=0
            while ((rel=index(rest,name)) > 0) {
                start=offset+rel
                suffix=substr($0,start+length(name))
                prev_ok=(start == 1 || substr($0,start-1,1) !~ /[A-Za-z0-9@._+:-]/)
                sig_hit=(suffix ~ /^\.sig/)
                next_ok=(suffix == "" || suffix ~ /^\.\.\./ || suffix ~ /^[^A-Za-z0-9@._+:-]/)
                if (prev_ok && !sig_hit && next_ok) {
                    fallback_found=1
                    break
                }
                step=rel+length(name)
                offset+=step
                rest=substr(rest,step+1)
            }
        }
        END { exit !(saw_curl_debug ? curl_found : fallback_found) }
    ' "$log_path"
}

reconcile_download_cache_reuse() {
    pre_verified=$1
    pre_existed=$2
    dl_log=$3
    reused_pkgs=0
    reused_bytes=0
    added_pkgs=0
    added_bytes=0
    replaced_pkgs=0
    signature_only=0
    uncertain_pkgs=0
    planned_pkgs=0

    while IFS= read -r filename; do
        is_complete_pkg_name "$filename" || continue
        planned_pkgs=$((planned_pkgs + 1))
        pkg="$cache/$filename"
        sig="$pkg.sig"
        after_sz=$(wc -c < "$pkg" | tr -d ' ')
        after_psha=$(digest "$pkg")
        after_ssha=$(digest "$sig")
        after_identity=$(stat -c '%d:%i:%z' "$pkg")
        expected_row="${filename}|${after_sz}|${after_psha}|${after_ssha}|${after_identity}"
        if package_transferred_in_log "$filename" "$dl_log"; then
            added_pkgs=$((added_pkgs + 1))
            added_bytes=$((added_bytes + after_sz))
            if awk -F'|' -v f="$filename" '$1 == f { found=1; exit } END { exit !found }' "$pre_existed"; then
                replaced_pkgs=$((replaced_pkgs + 1))
            fi
        elif [ -f "$dl_log" ] && grep -Fxq -- "$expected_row" "$pre_verified"; then
            reused_pkgs=$((reused_pkgs + 1))
            reused_bytes=$((reused_bytes + after_sz))
        elif grep -Fxq -- "$filename|$after_psha" "$pre_existed" &&
             package_transferred_in_log "$filename.sig" "$dl_log"; then
            signature_only=$((signature_only + 1))
        else
            uncertain_pkgs=$((uncertain_pkgs + 1))
        fi
    done < "$probe_dir/payloads"

    # Count complete top-level cache packages NOT in this transaction's plan/payloads
    # so unrelated cache artifacts are explicitly tracked and excluded from reuse.
    unrelated_pkgs=0
    all_scan="$probe_dir/.unrelated-scan.$$"
    if find "$cache" -maxdepth 1 -type f ! -name '*.sig' ! -name '*.part' -name '*.pkg.tar.*' -printf '%f\n' > "$all_scan" 2>/dev/null; then
        while IFS= read -r cfname; do
            is_complete_pkg_name "$cfname" || continue
            if ! grep -Fxq -- "$cfname" "$probe_dir/payloads"; then
                unrelated_pkgs=$((unrelated_pkgs + 1))
            fi
        done < "$all_scan"
    fi
    rm -f -- "$all_scan"

    if [ $((reused_pkgs + added_pkgs + signature_only + uncertain_pkgs)) -ne "$planned_pkgs" ]; then
        fail_with POLICY_VIOLATION 'download reuse accounting does not sum to planned package count'
    fi
    added_new_pkgs=$((added_pkgs - replaced_pkgs))

    mkdir -p -m 700 "$probe_dir/attempts"
    attempt_receipt=$(mktemp "$probe_dir/attempts/${operation_id}-XXXXXXXX.env")
    {
        printf 'OPERATION_ID=%s\n' "$operation_id"
        printf 'RESUME_MODE=%s\n' "$resume_mode"
        printf 'PLAN_SHA256=%s\n' "$plan_sha256"
        printf 'SYNC_DB_SHA256=%s\n' "$sync_db_sha256"
        printf 'PLANNED_PACKAGE_COUNT=%s\n' "$planned_pkgs"
        printf 'DOWNLOAD_REUSED_CACHED_PACKAGES=%s\n' "$reused_pkgs"
        printf 'DOWNLOAD_REUSED_BYTES=%s\n' "$reused_bytes"
        printf 'DOWNLOAD_ADDED_PACKAGES=%s\n' "$added_pkgs"
        printf 'DOWNLOAD_ADDED_NEW_PACKAGES=%s\n' "$added_new_pkgs"
        printf 'DOWNLOAD_ADDED_BYTES=%s\n' "$added_bytes"
        printf 'DOWNLOAD_REPLACED_PACKAGES=%s\n' "$replaced_pkgs"
        printf 'DOWNLOAD_REPLACED_SUBSET_OF_ADDED=1\n'
        printf 'DOWNLOAD_SIGNATURE_ONLY=%s\nDOWNLOAD_UNCONFIRMED_PACKAGES=%s\n' "$signature_only" "$uncertain_pkgs"
        printf 'UNRELATED_CACHE_PACKAGES=%s\n' "$unrelated_pkgs"
        printf 'BYTE_RANGE_RESUME_VERIFIED=0\n'
    } > "$attempt_receipt"
    chmod 600 "$attempt_receipt"

    printf 'PLANNED_PACKAGE_COUNT=%s\n' "$planned_pkgs"
    printf 'DOWNLOAD_REUSED_CACHED_PACKAGES=%s\n' "$reused_pkgs"
    printf 'DOWNLOAD_REUSED_BYTES=%s\n' "$reused_bytes"
    printf 'DOWNLOAD_ADDED_PACKAGES=%s\n' "$added_pkgs"
    printf 'DOWNLOAD_ADDED_NEW_PACKAGES=%s\n' "$added_new_pkgs"
    printf 'DOWNLOAD_ADDED_BYTES=%s\n' "$added_bytes"
    printf 'DOWNLOAD_REPLACED_PACKAGES=%s\n' "$replaced_pkgs"
    printf 'DOWNLOAD_REPLACED_SUBSET_OF_ADDED=1\n'
    printf 'DOWNLOAD_SIGNATURE_ONLY=%s\nDOWNLOAD_UNCONFIRMED_PACKAGES=%s\n' "$signature_only" "$uncertain_pkgs"
    printf 'UNRELATED_CACHE_PACKAGES=%s\n' "$unrelated_pkgs"
    printf 'BYTE_RANGE_RESUME_VERIFIED=0\n'
}

complete_upgrade_pipeline() {
    need_resync=${1-1}
    before=$(digest "$probe_dir/before")
    if [ "$need_resync" = 1 ]; then
        write_state SYNC download NONE
        run_pacman SYNC 3 180 -Syy
        databases=$(sync_digest)
        sync_db_sha256=$databases
        write_state PLAN download NONE
        plan_upgrade "$probe_dir/plan"
        test -s "$probe_dir/plan" || fail_with POLICY_VIOLATION 'no system upgrade available'
        plan_sha256=$(digest "$probe_dir/plan")
        write_state PLAN download NONE
        pacman --config "$config" --noconfirm -Sup --print-format '%f' > "$probe_dir/payloads"
    else
        databases=$(sync_digest)
        if [ "$databases" != "$sync_db_sha256" ]; then
            printf 'REPOSITORY_DRIFT_DETECTED=1\n'
            fail_with REPOSITORY_DRIFT 'sync databases changed before download resume'
        fi
        test -s "$probe_dir/plan" || fail_with POLICY_VIOLATION 'saved upgrade plan is missing'
        test "$(digest "$probe_dir/plan")" = "$plan_sha256" || fail_with POLICY_VIOLATION 'saved upgrade plan digest mismatch'
        test -s "$probe_dir/payloads" || fail_with POLICY_VIOLATION 'saved upgrade payloads list is missing'
    fi
    dl_kib=$(planned_download_kib)
    pre_verified_list=$(mktemp "$probe_dir/.pre-verified.XXXXXXXX")
    pre_existed_list=$(mktemp "$probe_dir/.pre-existed.XXXXXXXX")
    snapshot_pre_download_verified_cache "$pre_verified_list" "$pre_existed_list"
    cached_dl_kib=0
    if [ "$resume_mode" = 1 ]; then
        cached_dl_kib=$(cached_planned_kib "$pre_verified_list")
    fi
    if [ "$cached_dl_kib" -ge "$dl_kib" ]; then
        remaining_dl_kib=0
    else
        remaining_dl_kib=$((dl_kib - cached_dl_kib))
    fi
    if [ "$resume_mode" = 1 ]; then
        printf 'PLANNED_DOWNLOAD_KIB=%s\nCACHED_PLANNED_KIB=%s\nREMAINING_DOWNLOAD_KIB=%s\n' \
            "$dl_kib" "$cached_dl_kib" "$remaining_dl_kib"
    fi
    check_free_space "$((remaining_dl_kib + free_margin_kib))" /
    last_pacman_log=
    write_state DOWNLOAD download NONE
    run_pacman DOWNLOAD 3 1500 -Suw
    download_log_used=$last_pacman_log
    if [ "$(sync_digest)" != "$databases" ]; then
        rm -f -- "$pre_verified_list" "$pre_existed_list"
        fail_with REPOSITORY_DRIFT 'repository drift while downloading'
    fi
    test "$(wc -l < "$probe_dir/payloads")" = "$(wc -l < "$probe_dir/plan")" || {
        rm -f -- "$pre_verified_list" "$pre_existed_list"
        fail_with TRUNCATED_DOWNLOAD 'incomplete download plan'
    }
    verify_downloads
    reconcile_download_cache_reuse "$pre_verified_list" "$pre_existed_list" "$download_log_used"
    rm -f -- "$pre_verified_list" "$pre_existed_list"
    manifest "$probe_dir/downloaded"
    test "$(digest "$probe_dir/downloaded")" = "$before" ||
        fail_with POLICY_VIOLATION 'download changed installed packages'
    # Re-check disk headroom before mutating the installed system.
    check_free_space "$min_free_kib" /
    prepare_backup_snapshot

    count_before=$(grep -Fc '[ALPM] upgraded ' /var/log/pacman.log || :)
    install_started=1
    install_ever_started=1
    install_completed=0
    write_state INSTALL_UPGRADE transaction NONE
    run_pacman INSTALL_UPGRADE 1 1800 -Su
    count_after=$(grep -Fc '[ALPM] upgraded ' /var/log/pacman.log || :)
    upgraded_count=$((count_after - count_before))
    test "$upgraded_count" -gt 0 || fail_with INTERRUPTED_TRANSACTION 'full system upgrade changed no packages'
    printf 'UPGRADE_COUNT=%s\n' "$upgraded_count"
    manifest "$probe_dir/after"
    verify_plan
    df -Pk / | awk 'NR == 2 {print "GUEST_POST_UPGRADE_USED_KIB=" $3 "\nGUEST_POST_UPGRADE_AVAILABLE_KIB=" $4}'
    check_policy "$system_pacman_conf"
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

upgrade_and_install() {
    resume_mode=0
    install_traps
    check_systemd
    check_policy "$system_pacman_conf"
    if [ -e "$persist" ] || [ -L "$persist" ] || ! mkdir "$probe_dir/transaction"; then
        reject 'refusing to reuse an instance'
    fi
    operation_id=$(generate_operation_id)
    (set -C; printf '%s\n' "$operation_id" > "$probe_dir/transaction/op.id") || reject 'cannot persist operation id'
    chmod 600 "$probe_dir/transaction/op.id"
    sync "$probe_dir/transaction/op.id" && sync "$probe_dir/transaction" || state_commit_error identity
    write_active_pid_marker
    write_state PREFLIGHT download NONE
    if [ "$(db_lock_present)" = 1 ]; then
        fail_with DB_LOCK_ACTIVE 'pacman db.lck present before upgrade'
    fi
    check_free_space "$min_free_kib" /
    manifest "$probe_dir/before"
    before=$(digest "$probe_dir/before")
    printf 'BEFORE_MANIFEST_SHA256=%s\n' "$before"
    test "$before" = "$pinned_before_manifest" ||
        fail_with POLICY_VIOLATION 'package set differs from the locked 2026-10 snapshot'
    if pacman -Q "$package" >/dev/null 2>&1; then
        fail_with POLICY_VIOLATION "probe package $package was present before installation"
    fi
    sha256sum "$system_pacman_conf" > "$probe_dir/system-config"
    cp "$system_mirrorlist" "$probe_dir/original-mirrors"
    prepare_source
    write_state KEYRING download NONE
    pacman-key --init > "$probe_dir/keyring.log" 2>&1 || fail_with POLICY_VIOLATION 'pacman keyring initialization failed'
    pacman-key --populate archlinuxarm >> "$probe_dir/keyring.log" 2>&1 || fail_with POLICY_VIOLATION 'official keyring population failed'
    : > "$probe_dir/keyring.ready"
    printf 'PACMAN_BEFORE=%s\n' "$(pacman -Q pacman | cut -d ' ' -f 2)"
    df -Pk / | awk 'NR == 2 {print "GUEST_PRE_UPGRADE_USED_KIB=" $3 "\nGUEST_PRE_UPGRADE_AVAILABLE_KIB=" $4}'
    complete_upgrade_pipeline 1
}

recover_upgrade() {
    action=${1-plan}
    case "$action" in
        plan | cleanup | execute) ;;
        *)
            printf 'RECOVERY_RESULT=UNKNOWN_SUBCOMMAND\nREAD_ONLY=1\n'
            printf 'ORC_W0207_FAILURE=unknown recover subcommand: %s\n' "$action" >&2
            return 1
            ;;
    esac
    if ! load_state; then
        if [ "$action" = plan ] && [ "$state_error" = STATE_COMMIT_INCOMPLETE ] &&
           [ -f "$probe_dir/transaction/op.id" ] && [ ! -L "$probe_dir/transaction" ] &&
           [ "$(db_lock_present)" = 0 ] && [ -z "$(active_pacman_pid)" ]; then
            runner=$(runner_status)
            case "$runner" in
                STALE | ABSENT)
                    printf 'POWER_GRACEFUL_ONLY=1\nRUNNER_STATUS=%s\nPACMAN_ACTIVE=0\nDB_LOCK_PRESENT=0\nOPERATION_ID=%s\n' \
                        "$runner" "$operation_id"
                    ;;
            esac
        fi
        printf 'STATE_VALID=0\nREAD_ONLY=1\nUPGRADE_STATE_STAGE=INVALID\nFAILURE_REASON=%s\nRETRY_SAFE=0\nRECOVERY_ACTION=INSPECT_STATE\nREMAINING_WORK=%s\n' \
            "$state_error" "$state_detail"
        return 1
    fi
    printf 'STATE_VALID=1\n'
    lock_state=$(db_lock_present)
    live_pid=$(active_pacman_pid || :)
    runner=$(runner_status)
    printf 'RUNNER_STATUS=%s\n' "$runner"
    if [ -n "$live_pid" ]; then echo PACMAN_ACTIVE=1; else echo PACMAN_ACTIVE=0; fi
    if [ "$runner" = ACTIVE ] || [ "$runner" = UNVERIFIED ]; then
        if [ "$runner" = ACTIVE ]; then
            last_failure=UPGRADE_PROCESS_ACTIVE
        else
            last_failure=STATE_CONTRADICTION
        fi
        last_retry_safe=0
        last_recovery=INSPECT_LOCK_AND_PROCESS
        last_remaining='upgrade runner is active or its identity cannot be verified; wait and inspect'
        emit_recovery_summary
        printf 'READ_ONLY=1\n'
        return 1
    fi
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
    if is_terminal_stage "$current_stage"; then
        last_retry_safe=0
        last_recovery=NONE
        last_remaining=none
        printf 'IDEMPOTENT_TERMINAL=1\nNOOP=1\nCLEANUP_ONLY=0\nRETRY_RESUMED=0\nSAFE_RETRY_EXECUTED=0\n'
        emit_recovery_summary
        return 0
    fi
    if [ "$install_started" = 1 ] || [ "$install_ever_started" = 1 ]; then
        last_failure=INTERRUPTED_TRANSACTION
        last_retry_safe=0
        last_recovery=RESTORE_BACKUP
        last_remaining="install transaction started; do not rerun pacman -Su; restore pre-upgrade cold backup"
        emit_recovery_summary
        return 1
    fi
    abrupt_exit_verified=0
    inferred_failure_reason=NONE
    if [ "$last_failure" = NONE ]; then
        abrupt_rc=0
        evaluate_abrupt_exit_recovery || abrupt_rc=$?
        if [ "$abrupt_rc" -eq 0 ]; then
            :
        elif [ "$abrupt_rc" -eq 2 ]; then
            emit_recovery_summary
            printf 'READ_ONLY=1\nSAFE_RETRY_EXECUTED=0\nRETRY_RESUMED=0\n'
            return 1
        else
            last_retry_safe=0
            hint=$(recovery_hint_for "$last_failure")
            last_recovery=${hint%%|*}
            last_remaining=${hint#*|}
        fi
    else
        last_retry_safe=$(compute_retry_safe "$last_failure")
        hint=$(recovery_hint_for "$last_failure")
        last_recovery=${hint%%|*}
        last_remaining=${hint#*|}
        if [ "$last_retry_safe" = 1 ] && ! verify_retry_inputs trapped; then
            emit_recovery_summary
            printf 'READ_ONLY=1\nSAFE_RETRY_EXECUTED=0\nRETRY_RESUMED=0\n'
            return 1
        fi
    fi
    if [ "$action" = plan ]; then
        emit_recovery_summary
        printf 'READ_ONLY=1\n'
        return 0
    fi
    if [ "$last_retry_safe" != 1 ]; then
        emit_recovery_summary
        printf 'READ_ONLY=1\nSAFE_RETRY_EXECUTED=0\nRETRY_RESUMED=0\n'
        printf 'ORC_W0207_FAILURE=refusing unsafe retry for %s\n' "$last_failure" >&2
        return 1
    fi
    if [ ! -d "$probe_dir/transaction" ] || [ -L "$probe_dir/transaction" ] ||
       [ ! -f "$probe_dir/transaction/op.id" ] || [ -L "$probe_dir/transaction/op.id" ] ||
       { [ -e "$probe_dir/payloads" ] && { [ -L "$probe_dir/payloads" ] ||
         [ "$(digest "$probe_dir/payloads")" != "$payloads_sha256" ]; }; }; then
        printf 'READ_ONLY=1\nRETRY_SAFE=0\nFAILURE_REASON=STATE_CONTRADICTION\n'
        return 1
    fi
    # The read-only plan is no longer current once mutation begins. In
    # particular, do not leak its RETRY_SAFE=1 into a failed action receipt.
    printf 'OPERATION_ID=%s\n' "$operation_id"
    if [ "$action" = cleanup ]; then
        if ! cleanup_partial_downloads; then
            write_state FAILED "$phase_class" PART_CLEANUP_FAILED
            printf 'CLEANUP_ONLY=1\nRETRY_RESUMED=0\nSAFE_RETRY_EXECUTED=0\nUPGRADE_COMPLETED=0\nRECOVERY_RESULT=CLEANUP_FAILED\n'
            printf 'ORC_W0207_FAILURE=failed to clean partial download files\n' >&2
            return 1
        fi
        printf 'CLEANUP_ONLY=1\nRETRY_RESUMED=0\nSAFE_RETRY_EXECUTED=0\nUPGRADE_COMPLETED=0\nRECOVERY_RESULT=CLEANUP_ONLY_OK\nPRESERVED_CACHE_PACKAGES=%s\n' \
            "$(count_planned_cached_packages)"
        return 0
    fi

    # Full validated recovery execution: clean owned .part files, verify inputs, and
    # actually resume through download, signature verification, install, and finalize.
    if [ ! -d "$probe_dir/transaction" ] || [ ! -f "$probe_dir/transaction/op.id" ] || [ -L "$probe_dir/transaction/op.id" ]; then
        printf 'READ_ONLY=1\nSAFE_RETRY_EXECUTED=0\nRETRY_RESUMED=0\n'
        printf 'ORC_W0207_FAILURE=missing transaction directory or op.id for resume\n' >&2
        return 1
    fi
    if [ -e "$persist" ] || [ -L "$persist" ]; then
        printf 'READ_ONLY=1\nSAFE_RETRY_EXECUTED=0\nRETRY_RESUMED=0\n'
        printf 'ORC_W0207_FAILURE=refusing to resume when persist marker already exists\n' >&2
        return 1
    fi
    if [ "$abrupt_exit_verified" = 1 ]; then
        resumed_from_failure=$inferred_failure_reason
    else
        resumed_from_failure=$last_failure
    fi
    resumed_from_stage=$current_stage
    resume_mode=1
    install_traps
    write_active_pid_marker
    check_systemd
    check_policy "$system_pacman_conf"
    test -f "$probe_dir/system-config" || fail_with CONFIG_CHANGED 'missing baseline system-config digest'
    sha256sum --check --status "$probe_dir/system-config" || fail_with CONFIG_CHANGED 'system pacman.conf changed before resume'
    test -f "$probe_dir/original-mirrors" || fail_with CONFIG_CHANGED 'missing original mirrorlist snapshot'
    test -f "$probe_dir/before" || fail_with INPUT_SNAPSHOT_MISMATCH 'missing before package manifest'
    test "$(digest "$probe_dir/before")" = "$pinned_before_manifest" || fail_with INPUT_SNAPSHOT_MISMATCH 'before manifest differs from pinned 2026-10 snapshot'
    if ! cleanup_partial_downloads; then
        fail_with PART_CLEANUP_FAILED 'failed to clean partial download files before resume'
    fi
    preserved_before=$(count_planned_cached_packages)
    printf 'RESUMED_FROM_FAILURE=%s\nRESUMED_FROM_STAGE=%s\nPRESERVED_CACHE_PACKAGES=%s\n' \
        "$resumed_from_failure" "$resumed_from_stage" "$preserved_before"
    check_free_space "$min_free_kib" /
    prepare_source
    if [ "$resumed_from_stage" = INIT ] || [ "$resumed_from_stage" = PREFLIGHT ] || [ "$resumed_from_stage" = KEYRING ] || \
       { [ "$sync_db_sha256" = none ] && [ ! -f "$probe_dir/keyring.ready" ]; }; then
        write_state KEYRING download NONE
        pacman-key --init > "$probe_dir/keyring.log" 2>&1 || fail_with POLICY_VIOLATION 'pacman keyring initialization failed'
        pacman-key --populate archlinuxarm >> "$probe_dir/keyring.log" 2>&1 || fail_with POLICY_VIOLATION 'official keyring population failed'
        : > "$probe_dir/keyring.ready"
        printf 'PACMAN_KEYRING_REINITIALIZED=1\n'
    fi
    need_resync=0
    if [ "$resumed_from_failure" = REPOSITORY_DRIFT ] || [ "$sync_db_sha256" = none ] || [ "$plan_sha256" = none ] || \
       [ ! -s "$probe_dir/plan" ] || [ ! -s "$probe_dir/payloads" ] || [ ! -s "$probe_dir/database-hashes" ]; then
        need_resync=1
    fi
    printf 'CLEANUP_ONLY=0\nRETRY_RESUMED=1\nSAFE_RETRY_EXECUTED=1\nRESUME_REPLAN=%s\n' "$need_resync"
    complete_upgrade_pipeline "$need_resync"
}

rollback_meta() {
    apply=${1-verify}
    case "$apply" in
        verify | apply) ;;
        *)
            printf 'ROLLBACK_STATUS=UNKNOWN_SUBCOMMAND\nREAD_ONLY=1\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
            return 1
            ;;
    esac
    if ! load_state; then
        printf 'ROLLBACK_STATUS=INVALID_STATE\nSTATE_ERROR=%s\nREAD_ONLY=1\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n' "$state_error"
        return 1
    fi
    if [ -n "$(active_pacman_pid || :)" ]; then
        printf 'ROLLBACK_STATUS=BLOCKED_ACTIVE_PACMAN\nREAD_ONLY=1\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    if [ "$current_stage" = FINALIZED ]; then
        printf 'ROLLBACK_STATUS=TERMINAL_FINALIZED\nIDEMPOTENT_TERMINAL=1\nREAD_ONLY=1\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=0\nBACKUP_KIND=%s\n' "$backup_kind"
        return 0
    fi
    if [ "$current_stage" = CONFIG_RESTORED ] || [ "$current_stage" = ROLLED_BACK ]; then
        printf 'ROLLBACK_STATUS=ALREADY_CONFIG_RESTORED\nIDEMPOTENT_TERMINAL=1\nREAD_ONLY=1\nCONFIG_RESTORED=1\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=0\nBACKUP_KIND=%s\n' "$backup_kind"
        return 0
    fi
    if [ "$backup_ready" != 1 ] || [ ! -f "$backup_dir/backup.sha256" ] || [ -L "$backup_dir/backup.sha256" ]; then
        printf 'ROLLBACK_STATUS=NO_BACKUP\nREAD_ONLY=1\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    if ! (cd "$backup_dir" && sha256sum --check --status backup.sha256); then
        printf 'ROLLBACK_STATUS=BACKUP_CORRUPT\nREAD_ONLY=1\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    printf 'BACKUP_KIND=config_and_metadata\nFULL_COLD_BACKUP=0\nMETADATA_BACKUP_VERIFIED=1\n'
    if [ "$apply" = verify ]; then
        printf 'READ_ONLY=1\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\n'
        if [ "$install_started" = 1 ] || [ "$install_ever_started" = 1 ]; then
            printf 'ROLLBACK_STATUS=METADATA_ONLY_COLD_BACKUP_REQUIRED\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        else
            printf 'ROLLBACK_STATUS=VERIFY_OK_CONFIG_BACKUP_ONLY\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=0\n'
        fi
        return 0
    fi
    # apply path: strictly refuse if db.lck exists or install ever started.
    if [ "$(db_lock_present)" = 1 ]; then
        printf 'ROLLBACK_STATUS=BLOCKED_DB_LOCK\nREAD_ONLY=1\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    if [ "$install_started" = 1 ] || [ "$install_ever_started" = 1 ]; then
        printf 'ROLLBACK_STATUS=REFUSED_INSTALL_STARTED_COLD_BACKUP_REQUIRED\nREAD_ONLY=1\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    tmp_conf="$system_pacman_conf.w0207.$$.tmp"
    tmp_mirrors="$system_mirrorlist.w0207.$$.tmp"
    if ! cp "$backup_dir/pacman.conf" "$tmp_conf" || ! chmod 644 "$tmp_conf" || ! mv -f "$tmp_conf" "$system_pacman_conf"; then
        rm -f -- "$tmp_conf"
        printf 'ROLLBACK_STATUS=CONFIG_RESTORE_FAILED\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    if ! cp "$backup_dir/mirrorlist" "$tmp_mirrors" || ! chmod 644 "$tmp_mirrors" || ! mv -f "$tmp_mirrors" "$system_mirrorlist"; then
        rm -f -- "$tmp_mirrors"
        printf 'ROLLBACK_STATUS=CONFIG_RESTORE_FAILED\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    sync
    if [ "$(digest "$system_pacman_conf")" != "$(digest "$backup_dir/pacman.conf")" ] || \
       [ "$(digest "$system_mirrorlist")" != "$(digest "$backup_dir/mirrorlist")" ]; then
        printf 'ROLLBACK_STATUS=CONFIG_RESTORE_VERIFY_FAILED\nCONFIG_RESTORED=0\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=1\n'
        return 1
    fi
    install_started=0
    write_state CONFIG_RESTORED done NONE
    printf 'ROLLBACK_STATUS=CONFIG_RESTORED\nCONFIG_RESTORED=1\nFULL_COLD_BACKUP_RESTORED=0\nHOST_COLD_BACKUP_ROLLBACK_REQUIRED=0\n'
    return 0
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
    check_policy "$system_pacman_conf"
    sha256sum --check --status "$probe_dir/system-config" || reject 'system mirror or policy changed'
    test ! -e "$config" || reject 'temporary pacman configuration still present'
    if findmnt -n -M "$mirror" >/dev/null; then reject 'unexpected QA cache mount'; fi
    check_mirrorlist "$probe_dir/original-mirrors" "$system_mirrorlist"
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

verify_restored_boot() {
    alias_label=${1:-$(uname -n)}
    case "$alias_label" in '' | *[!a-zA-Z0-9_.-]*) reject 'invalid restore alias' ;; esac
    check_systemd
    cur_boot=$(current_boot_id_sha256)
    lock_state=$(db_lock_present)
    test "$lock_state" = 0 || reject 'db.lck present on restored boot'
    pacman -Dk > "$probe_dir/restore-db-check.log" 2>&1 || reject 'pacman -Dk failed on restored boot'
    pkg_list_tmp="$probe_dir/.restore-pkgs.$$"
    manifest "$pkg_list_tmp"
    pkg_count=$(wc -l < "$pkg_list_tmp" | tr -d ' ')
    pkg_sha=$(digest "$pkg_list_tmp")
    rm -f -- "$pkg_list_tmp"
    load_state || reject 'missing or invalid cold-backup transaction'
    state_op=$operation_id
    test "$install_ever_started" = 0 && test "$pkg_sha" = "$pinned_before_manifest" ||
        reject 'restored package set is not the pre-install snapshot'
    nonce=$(generate_operation_id)
    rw_dir="$instance_home/r15-restore-rw-$nonce"
    rw_file="$rw_dir/check.txt"
    payload="restore-rw alias=$alias_label boot=$cur_boot op=$state_op pkgs=$pkg_sha"
    expected_sha=$(printf '%s\n' "$payload" | sha256sum | cut -d ' ' -f 1)
    expected_uid=$(id -u "$instance_user")
    expected_gid=$(id -g "$instance_user")
    su -s /bin/sh "$instance_user" -c "umask 077 && mkdir -m 700 '$rw_dir' && printf '%s\n' '$payload' > '$rw_file' && chmod 600 '$rw_file'" ||
        reject 'ordinary user write in dedicated restore dir failed'
    actual_sha=$(su -s /bin/sh "$instance_user" -c "sha256sum '$rw_file' | cut -d ' ' -f 1") ||
        reject 'ordinary user readback in dedicated restore dir failed'
    actual_content=$(su -s /bin/sh "$instance_user" -c "cat '$rw_file'") ||
        reject 'ordinary user cat readback failed'
    actual_dir_stat=$(stat -c '%u:%g:%a' "$rw_dir")
    actual_file_stat=$(stat -c '%u:%g:%a' "$rw_file")
    su -s /bin/sh "$instance_user" -c "rm -f '$rw_file' && rmdir '$rw_dir'" ||
        reject 'ordinary user cleanup of dedicated restore dir failed'
    test "$actual_sha" = "$expected_sha" || reject 'ordinary user readback SHA-256 mismatch'
    test "$actual_content" = "$payload" || reject 'ordinary user readback content mismatch'
    test "$actual_dir_stat" = "$expected_uid:$expected_gid:700" || reject "unexpected restore rw dir stat: $actual_dir_stat"
    test "$actual_file_stat" = "$expected_uid:$expected_gid:600" || reject "unexpected restore rw file stat: $actual_file_stat"
    printf 'RESTORE_INSTANCE_ALIAS=%s\n' "$alias_label"
    printf 'RESTORE_BOOT_ID_SHA256=%s\n' "$cur_boot"
    printf 'RESTORE_OPERATION_ID=%s\n' "$state_op"
    printf 'RESTORE_DB_LOCK_PRESENT=%s\n' "$lock_state"
    printf 'RESTORE_PACMAN_DK=OK\n'
    printf 'RESTORE_SVC_MULTI_USER=ACTIVE\n'
    printf 'RESTORE_SVC_AGENT=ACTIVE\n'
    printf 'RESTORE_PKG_COUNT=%s\n' "$pkg_count"
    printf 'RESTORE_PKG_SET_SHA256=%s\n' "$pkg_sha"
    printf 'RESTORE_USER_RW_DIR=%s\n' "$rw_dir"
    printf 'RESTORE_USER_RW_SHA256=%s\n' "$actual_sha"
    printf 'RESTORE_USER_RW_DIR_STAT=%s\n' "$actual_dir_stat"
    printf 'RESTORE_USER_RW_FILE_STAT=%s\n' "$actual_file_stat"
    printf 'RESTORE_USER_RW_CHECK=PASS\n'
    printf 'RESTORE_VERIFY_EXIT=0\n'
    printf 'ORC_W0207_RESTORE_BOOT_OK\n'
}

check_target
case "${4-}" in
    kernel) check_kernel ;;
    packages) upgrade_and_install ;;
    status)
        if load_state; then
            printf 'STATE_VALID=1\nREAD_ONLY=1\n'
            if is_terminal_stage "$current_stage"; then
                printf 'IDEMPOTENT_TERMINAL=1\n'
            elif [ "$last_failure" = NONE ]; then
                evaluate_abrupt_exit_recovery || :
            fi
            emit_recovery_summary
        elif [ "$state_error" = STATE_MISSING ]; then
            printf 'STATE_VALID=0\nREAD_ONLY=1\nUPGRADE_STATE_STAGE=UNINITIALIZED\nDB_LOCK_PRESENT=%s\nRECOVERY_LAYER=qa_guest_shell\n' "$(db_lock_present)"
        else
            printf 'STATE_VALID=0\nREAD_ONLY=1\nUPGRADE_STATE_STAGE=INVALID\nFAILURE_REASON=%s\nRETRY_SAFE=0\nRECOVERY_ACTION=INSPECT_STATE\nREMAINING_WORK=%s\nRECOVERY_LAYER=qa_guest_shell\n' \
                "$state_error" "$state_detail"
            exit 1
        fi
        ;;
    recover) recover_upgrade "${5-plan}" ;;
    rollback_meta) rollback_meta "${5-verify}" ;;
    verify_restored_boot) verify_restored_boot "${5-}" ;;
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
