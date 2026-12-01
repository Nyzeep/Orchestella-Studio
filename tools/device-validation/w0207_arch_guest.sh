#!/bin/sh
# W02·07 readback and pacman checks inside a disposable QA guest.
set -eu
export LC_ALL=C

probe_dir=/var/tmp/orchestella-w0207
package=tree
instance_user=orchdev
instance_home="/home/$instance_user"
persist="$instance_home/w0207-persist.txt"

reject() {
    printf 'ORC_W0207_FAILURE=%s\n' "$1"
    exit 1
}

check_policy() {
    effective=$(pacman-conf) || reject 'unable to resolve /etc/pacman.conf'
    test "$(pacman-conf DownloadUser)" = alpm || reject 'effective DownloadUser is not alpm'
    if printf '%s\n' "$effective" | grep -Eq '^DisableSandbox|^XferCommand[[:space:]=]'; then
        reject 'pacman download sandbox was disabled or replaced'
    fi
    # pacman expands the shorthand into flag tokens; ordering carries no meaning here.
    normalize() { tr ' ' '\n' | sed '/^$/d' | sort | tr '\n' ' '; }
    expected=$(printf '%s\n' PackageRequired PackageTrustedOnly DatabaseOptional DatabaseTrustedOnly \
        | sort | tr '\n' ' ')
    global=$(pacman-conf SigLevel | normalize)
    test "$global" = "$expected" || reject "unexpected global/DB signature policy: $global"
    repos=$(pacman-conf --repo-list)
    test -n "$repos" || reject 'no sync repositories were resolved'
    for repo in $repos; do
        local_policy=$(pacman-conf --repo "$repo" SigLevel | normalize)
        if [ -n "$local_policy" ] && [ "$local_policy" != "$global" ]; then
            reject "unexpected signature policy in $repo"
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
    printf 'MACHINE_ID_SHA256=%s\n' "$(sha256sum /etc/machine-id | cut -d ' ' -f 1)"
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

run_pacman() {
    name=$1
    attempts=$2
    cap=$3
    shift 3
    log="$probe_dir/$name.log"
    attempt=1
    while :; do
        printf 'PACMAN_%s_ATTEMPT=%s\n' "$name" "$attempt"
        timeout "$cap" pacman --debug --noconfirm --noprogressbar "$@" > "$log" 2>&1 &
        pacman_pid=$!
        # One line a minute keeps a long transaction observable on the console.
        (
            while kill -0 "$pacman_pid" 2>/dev/null; do
                sleep 60
                kill -0 "$pacman_pid" 2>/dev/null || break
                printf 'PACMAN_%s_CACHE_KB=%s\n' "$name" "$(du -sk /var/cache/pacman/pkg 2>/dev/null | cut -f1)"
            done
        ) &
        heartbeat=$!
        rc=0
        wait "$pacman_pid" || rc=$?
        kill "$heartbeat" 2>/dev/null || :
        [ "$rc" -eq 0 ] && break
        # A rolling mirror can stall mid-transaction; cached packages survive the retry.
        grep -E '^(error:|warning:)' "$log" | tail -n 6 || :
        if [ "$attempt" -ge "$attempts" ]; then
            printf 'PACMAN_%s_ATTEMPTS=%s\n' "$name" "$attempt"
            reject "pacman $name failed after $attempt attempt(s)"
        fi
        attempt=$((attempt + 1))
    done
    printf 'PACMAN_%s_ATTEMPTS=%s\n' "$name" "$attempt"
    # Both messages come from the download child after the relevant restrictions are installed.
    # The child's successful downloads also require the UID switch in alpm_sandbox_setup_child.
    fs_count=$(grep -Ec '^debug: filesystem access has been restricted to .*, Landlock ABI is [1-9][0-9]*' "$log" || :)
    filter_count=$(grep -Ec '^debug: successfully restricted [1-9][0-9]* syscalls via seccomp' "$log" || :)
    printf 'PACMAN_%s_LANDLOCK_COUNT=%s\nPACMAN_%s_SECCOMP_COUNT=%s\n' "$name" "$fs_count" "$name" "$filter_count"
    # Cache files are created by the sandboxed download child, so their owner is its identity.
    total=$(find /var/cache/pacman/pkg -maxdepth 1 -name '*.pkg.tar.*' 2>/dev/null | wc -l)
    owned=$(find /var/cache/pacman/pkg -maxdepth 1 -name '*.pkg.tar.*' -user alpm 2>/dev/null | wc -l)
    printf 'PACMAN_%s_CACHE_FILES=%s\nPACMAN_%s_CACHE_ALPM_OWNED=%s\n' \
        "$name" "$total" "$name" "$owned"
}

check_download() {
    name=$1
    shift
    printf 'PACMAN_STEP=begin_%s\n' "$name"
    run_pacman "$name" 1 600 "$@"
    printf 'PACMAN_STEP=end_%s\n' "$name"
}

# Holds the instance in a known-good state when the mirror blocks the paid upgrade stage.
prepare() {
    check_systemd
    check_policy
    printf 'PACMAN_LOG_UPGRADED=%s\n' "$(grep -c '\[ALPM\] upgraded ' /var/log/pacman.log 2>/dev/null || echo 0)"
    printf 'PACMAN_VERSION=%s\n' "$(pacman -Q pacman | cut -d ' ' -f 2)"
    printf '%s\n' 'orchestella w0207 arch persist' > "$probe_dir/persist"
    install -o "$instance_user" -g "$(id -gn "$instance_user")" -m 0640 "$probe_dir/persist" "$persist"
    printf 'ORC_W0207_PREPARE_OK\n'
}

upgrade_and_install() {
    check_systemd
    check_policy
    test "$(id -u alpm)" -gt 0 || reject 'alpm account is absent or privileged'
    if pacman -Q "$package" >/dev/null 2>&1; then
        reject "probe package $package was present before installation"
    fi
    pacman-key --init > "$probe_dir/keyring.log" 2>&1 && \
        pacman-key --populate archlinuxarm >> "$probe_dir/keyring.log" 2>&1 || reject 'official pacman keyring initialization failed'
    printf 'PACMAN_BEFORE=%s\n' "$(pacman -Q pacman | cut -d ' ' -f 2)"
    df -Pk / | awk 'NR == 2 {print "GUEST_PRE_UPGRADE_USED_KIB=" $3 "\nGUEST_PRE_UPGRADE_AVAILABLE_KIB=" $4}'
    count_before=$(grep -Fc '[ALPM] upgraded ' /var/log/pacman.log 2>/dev/null || :)
    # Download and install stay separate so a stalled mirror cannot invalidate a verified local install.
    check_download DOWNLOAD -Syw
    printf 'PACMAN_STEP=begin_INSTALL_UPGRADE\n'
    run_pacman INSTALL_UPGRADE 1 300 -Su
    printf 'PACMAN_STEP=end_INSTALL_UPGRADE\n'
    count_after=$(grep -Fc '[ALPM] upgraded ' /var/log/pacman.log 2>/dev/null || :)
    upgraded_count=$((${count_after:-0} - ${count_before:-0}))
    test "$upgraded_count" -gt 0 || reject 'full system upgrade changed no packages'
    printf 'UPGRADE_COUNT=%s\n' "$upgraded_count"
    printf 'SYNC_CORE_DB_SHA256=%s\n' "$(sha256sum /var/lib/pacman/sync/core.db | cut -d ' ' -f 1)"
    df -Pk / | awk 'NR == 2 {print "GUEST_POST_UPGRADE_USED_KIB=" $3 "\nGUEST_POST_UPGRADE_AVAILABLE_KIB=" $4}'
    check_policy
    check_download INSTALL -S "$package"
    pacman -Qi "$package" | grep -Eq '^Validated By[[:space:]]*:.*[[:space:]]Signature([[:space:]]|$)' || reject 'installed package has no signature validation receipt'
    printf 'PACKAGE_SIGNATURE_VERIFIED=1\n'
    # The cache file is written by the download child, so its owner proves the process identity.
    cache_file=$(ls /var/cache/pacman/pkg/"$package"-*.pkg.tar.* 2>/dev/null | head -n 1 || :)
    test -n "$cache_file" || reject 'the probe package was not fetched into the pacman cache'
    cache_owner=$(stat -c %U "$cache_file")
    test "$cache_owner" = alpm || reject "cached package owner is $cache_owner, not the alpm download user"
    printf 'PACMAN_CACHE_OWNER=%s\n' "$cache_owner"
    printf '%s\n' 'orchestella w0207 arch persist' > "$probe_dir/persist"
    install -o "$instance_user" -g "$(id -gn "$instance_user")" -m 0640 "$probe_dir/persist" "$persist"
    state
    printf 'ORC_W0207_PACKAGES_OK\n'
}

state() {
    check_systemd
    check_policy
    if pacman -Q "$package" >/dev/null 2>&1; then
        version=$(pacman -Q "$package" | cut -d ' ' -f 2)
        tree --version >/dev/null || reject 'installed executable failed'
        printf 'PACKAGE_VERSION=%s\n' "$version"
    else
        # A degraded (network-blocked) run still proves init, identity and persistence.
        printf 'PACKAGE_VERSION=absent\n'
    fi
    test "$(stat -c '%u:%g:%a' "$persist")" = "$(id -u "$instance_user"):$(id -g "$instance_user"):640" || reject 'persisted file metadata differs'
    printf 'PACMAN_VERSION=%s\n' "$(pacman -Q pacman | cut -d ' ' -f 2)"
    printf 'PERSIST_SHA256=%s\n' "$(sha256sum "$persist" | cut -d ' ' -f 1)"
    printf 'ORC_W0207_STATE_OK\n'
}

case "${1-}" in
    kernel) check_kernel ;;
    packages) upgrade_and_install ;;
    prepare) prepare ;;
    state) state ;;
    *) reject 'unknown check' ;;
esac
