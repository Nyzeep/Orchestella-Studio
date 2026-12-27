#!/nix/store/wxr1n8i5v5sk40jmmqryf9p7vn4aw3r3-bash-interactive-5.3p20/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Stage 1 for the pinned Linux Containers image only. Never run on the host.
set -euo pipefail
[[ $$ == 1 ]]
export PATH=/nix/store/ywi10s7z3fa20vwhfcf0a5sp5z9a18vv-coreutils-9.12/bin:/nix/store/41swl66j1zsq8jqkgcdfib75rvwhv7mf-util-linux-2.42.4-bin/bin
if [[ ! -e /proc/1 ]]; then mount -n -t proc -o nosuid,noexec,nodev proc /proc; fi
[[ -r /proc/cmdline && -r /proc/1/status ]]
specialMount() {
    local device=$1 target=$2 opts=$3 type=$4
    if ! mountpoint -q "$target"; then
        install -d -m 0755 "$target"
        mount -n -t "$type" -o "$opts" "$device" "$target"
    fi
    [[ $(findmnt -n -o FSTYPE -M "$target") == "$type" ]]
}
source /nix/store/xx9rgfqnqf2z7qsjddyxhn6qxaiddg7f-mounts.sh
if [[ ! -L /dev/fd ]]; then ln -s /proc/self/fd /dev/fd; fi
[[ $(readlink /dev/fd) == /proc/self/fd && $(cat <(echo ready)) == ready ]]

# A minimal boot target avoids bringing up udev, networking and Incus.
# Keep the vendor registration, store mounts, daemon and socket conditions.
install -d -m 0755 /run/systemd/system
install -m 0644 /oe-nixos/oe-trial.service /run/systemd/system/
if [[ ! -e /nix/var/nix/daemon-socket ]]; then
    install -d -o 0 -g 0 -m 0755 /nix/var/nix/daemon-socket
fi
for unit in nix-daemon.socket nix-daemon.service; do
    install -d -m 0755 "/run/systemd/system/$unit.d"
    printf '%s\n' '[Unit]' 'DefaultDependencies=no' 'After=register-nix-paths.service' \
        'Before=shutdown.target' 'Conflicts=shutdown.target' > "/run/systemd/system/$unit.d/50-oe.conf"
done

# Only the initial image has no system profile. A broken selection must fail.
if [[ -f /nix-path-registration ]]; then
    exec /sbin/init "$@"
fi
selected=$(readlink -e /nix/var/nix/profiles/system)
[[ $selected =~ ^/nix/store/[a-z0-9]{32}-nixos-system-[a-zA-Z0-9.-]+$ ]]
exec "$selected/init" "$@"
