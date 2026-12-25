#!/bin/sh
# W02·07. Only the run-specific Arch QA guest may start a transaction.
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
run_token=${1-}
mode=${2-}
cache_digest=${3-}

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
            server=https://ca.us.mirror.archlinuxarm.org/aarch64/$repo
            if [ "$mode" = offline ]; then server="file://$mirror/$repo"; fi
            test "$(pacman-conf --config "$1" --repo "$repo" Server)" = "$server" ||
                reject "unexpected server for $repo"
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

# Only metadata refresh and download-only operations can be retried. A timeout
# may leave a database lock behind. Never remove the lock or replay a commit.
retryable_download() {
    case "$1" in SYNC|DOWNLOAD) ;; *) return 1 ;; esac
    test ! -e /var/lib/pacman/db.lck || return 1
    if grep -Eiq 'invalid|corrupt|signature.*(unknown|missing|failed|error)|unknown trust|sandbox.*fail|no space left|permission denied|certificate' "$log"; then
        return 1
    fi
    [ "$2" -eq 124 ] || { [ "$2" -eq 1 ] &&
        grep -Eiq 'timed out|timeout was reached|operation too slow|could not resolve host|failed to connect|connection reset|returned error: (429|50[0234])' "$log"; }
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
                reject 'stale pacman download directory'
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
        kill "$heartbeat" 2>/dev/null || :
        wait "$heartbeat" 2>/dev/null || :
        printf 'PACMAN_%s_RC_%s=%s\n' "$name" "$attempt" "$rc"
        if [ "$rc" -eq 0 ] && ! grep -q '^error:' "$log"; then break; fi
        grep -E '^(error:|warning:)' "$log" | tail -n 6 || :
        if [ "$attempt" -ge "$attempts" ] || ! retryable_download "$name" "$rc"; then
            reject "pacman $name attempt=$attempt rc=$rc"
        fi
        sleep 5
        attempt=$((attempt + 1))
    done
    printf 'PACMAN_%s_ATTEMPTS=%s\n' "$name" "$attempt"
    if [ "$name" = DOWNLOAD ]; then
        grep -qx alpm "$log.temp-owner" || reject 'no alpm-owned temporary download observed'
        printf 'PACMAN_DOWNLOAD_TEMP_OWNER=alpm\n'
    fi
    case "$name" in DOWNLOAD|INSTALL)
        fs_count=$(grep -Eic '^debug: filesystem access has been restricted to .*, Landlock ABI is [1-9][0-9]*' "$log" || :)
        filter_count=$(grep -Ec '^debug: successfully restricted [1-9][0-9]* syscalls via seccomp' "$log" || :)
        printf 'PACMAN_%s_LANDLOCK_COUNT=%s\nPACMAN_%s_SECCOMP_COUNT=%s\n' "$name" "$fs_count" "$name" "$filter_count"
        test "$fs_count" -gt 0 || reject "$name missing Landlock evidence"
        test "$filter_count" -gt 0 || reject "$name missing seccomp evidence"
        find "$cache" -maxdepth 1 -type f -name '*.pkg.tar.*' -printf '%u\n' > "$probe_dir/owners"
        total=$(wc -l < "$probe_dir/owners")
        owned=$(grep -cx root "$probe_dir/owners" || :)
        printf 'PACMAN_%s_CACHE_FILES=%s\nPACMAN_%s_CACHE_ROOT_OWNED=%s\n' "$name" "$total" "$name" "$owned"
        test "$total" -gt 0 || reject "$name empty package cache"
        test "$total" = "$owned" || reject "$name unexpected cache owners"
    ;; esac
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
            trap 'umount "$mirror"' EXIT
            (cd "$mirror" && sha256sum -- */*) > "$probe_dir/cache-files" || reject 'cannot read cache'
            test "$(digest "$probe_dir/cache-files")" = "$cache_digest" || reject 'cache digest mismatch'
            ;;
        *) reject 'unknown package source' ;;
    esac
    printf 'CACHE_MODE=%s\nCACHE_SHA256=%s\n' "$mode" "$cache_digest"
    awk -v mode="$mode" '
        /^[[:space:]]*Include[[:space:]]*=[[:space:]]*\/etc\/pacman.d\/mirrorlist[[:space:]]*$/ {
            if (mode == "packages") print "CacheServer = file:///run/w0207-cache/$repo"
            if (mode == "offline") print "Server = file:///run/w0207-cache/$repo"
            else print "Server = https://ca.us.mirror.archlinuxarm.org/$arch/$repo"
            next
        }
        {print}
    ' /etc/pacman.conf > "$config"
    check_policy "$config"
}

upgrade_and_install() {
    check_systemd
    check_policy /etc/pacman.conf
    if [ -e "$persist" ] || [ -L "$persist" ] || ! mkdir "$probe_dir/transaction"; then
        reject 'refusing to reuse an instance'
    fi
    manifest "$probe_dir/before"
    before=$(digest "$probe_dir/before")
    printf 'BEFORE_MANIFEST_SHA256=%s\n' "$before"
    test "$before" = '36c299c7040c54be4f002dfa3e88e6c82e60a8bf48968b80e94c0f80e5cf81dc' ||
        reject 'package set differs from the locked 2026-10 snapshot'
    if pacman -Q "$package" >/dev/null 2>&1; then
        reject "probe package $package was present before installation"
    fi
    sha256sum /etc/pacman.conf > "$probe_dir/system-config"
    cp /etc/pacman.d/mirrorlist "$probe_dir/original-mirrors"
    prepare_source
    pacman-key --init > "$probe_dir/keyring.log" 2>&1 || reject 'pacman keyring initialization failed'
    pacman-key --populate archlinuxarm >> "$probe_dir/keyring.log" 2>&1 || reject 'official keyring population failed'
    printf 'PACMAN_BEFORE=%s\n' "$(pacman -Q pacman | cut -d ' ' -f 2)"
    df -Pk / | awk 'NR == 2 {print "GUEST_PRE_UPGRADE_USED_KIB=" $3 "\nGUEST_PRE_UPGRADE_AVAILABLE_KIB=" $4}'

    run_pacman SYNC 3 180 -Syy
    databases=$(sync_digest)
    plan_upgrade "$probe_dir/plan"
    test -s "$probe_dir/plan" || reject 'no system upgrade available'
    pacman --config "$config" --noconfirm -Sup --print-format '%f' > "$probe_dir/payloads"
    run_pacman DOWNLOAD 3 1500 -Suw
    test "$(sync_digest)" = "$databases" || reject 'repository drift while downloading'
    test "$(wc -l < "$probe_dir/payloads")" = "$(wc -l < "$probe_dir/plan")" || reject 'incomplete download plan'
    while IFS= read -r filename; do
        case "$filename" in */*|'') reject 'invalid package filename' ;; esac
        test -s "$cache/$filename" || reject 'planned package missing after download'
    done < "$probe_dir/payloads"
    manifest "$probe_dir/downloaded"
    test "$(digest "$probe_dir/downloaded")" = "$before" || reject 'download changed installed packages'
    count_before=$(grep -Fc '[ALPM] upgraded ' /var/log/pacman.log || :)
    run_pacman INSTALL_UPGRADE 1 1800 -Su
    count_after=$(grep -Fc '[ALPM] upgraded ' /var/log/pacman.log || :)
    upgraded_count=$((count_after - count_before))
    test "$upgraded_count" -gt 0 || reject 'full system upgrade changed no packages'
    printf 'UPGRADE_COUNT=%s\n' "$upgraded_count"
    manifest "$probe_dir/after"
    verify_plan
    df -Pk / | awk 'NR == 2 {print "GUEST_POST_UPGRADE_USED_KIB=" $3 "\nGUEST_POST_UPGRADE_AVAILABLE_KIB=" $4}'
    check_policy /etc/pacman.conf
    check_policy "$config"
    run_pacman INSTALL 1 600 -S "$package"
    test "$(sync_digest)" = "$databases" || reject 'repository drift during install'
    set -- "$cache/$package"-*.pkg.tar.*
    test -f "$1" || reject 'probe package missing from cache'
    test "$(stat -c %U "$1")" = root || reject 'unexpected final probe package owner'
    printf 'PACMAN_CACHE_OWNER=root\n'
    rm "$config"
    if [ "$mode" != https ]; then
        umount "$mirror" || reject 'cache still mounted'
        trap - EXIT
    fi
    printf 'orchestella w0207 arch %s\n' "$run_token" > "$probe_dir/persist"
    install -o "$instance_user" -g "$(id -gn "$instance_user")" -m 0640 "$probe_dir/persist" "$persist"
    state > "$probe_dir/baseline"
    cat "$probe_dir/baseline"
    record_boot packages
    printf 'ORC_W0207_PACKAGES_OK\n'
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
    # Only accept the exact signed 20261124-2 file replacing the dated seed.
    # Its comments change, but no active directive may change or move.
    if test "$original" != e25f0bc284287342b221377d2a0ca0203eaf13f52d369d6676c4730a8e2b1de1 ||
        test "$current" != f6b8e8a22e6cb5008fe86455c3ae24b2965f210162819dfc663dcf42c5433344 ||
        ! grep -Fxq 'pacman-mirrorlist=20261124-2' "$probe_dir/plan"; then
        reject 'unrecognized mirrorlist change'
    fi
    sed '/^[[:space:]]*#/d' "$1" > "$probe_dir/before-directives"
    sed '/^[[:space:]]*#/d' "$2" > "$probe_dir/after-directives"
    test "$(digest "$probe_dir/before-directives")" = "$(digest "$probe_dir/after-directives")" ||
        reject 'active mirrors changed'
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
