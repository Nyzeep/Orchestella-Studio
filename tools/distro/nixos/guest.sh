#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# The pinned image supplies Bash as /bin/sh. Run only in the standalone QA guest.
set -eu
trap 'echo "OE_NIXOS_ERROR line=$LINENO rc=$?" >&2' ERR
export PATH=/run/current-system/sw/bin:/nix/store/41swl66j1zsq8jqkgcdfib75rvwhv7mf-util-linux-2.42.4-bin/bin:/nix/store/l3d4hclp8wss5pbwbafqa5bp3f67f0r7-shadow-4.20.4/bin:/bin
export LC_ALL=C TERM=dumb PAGER=cat SYSTEMD_PAGER=cat NIX_PAGER=cat
umask 077
nonce= pass= backend=
for part in $(cat /proc/cmdline); do
    case "$part" in
        oe.trial=*) nonce=${part#*=} ;;
        oe.pass=*) pass=${part#*=} ;;
        root=/dev/vda) backend=qemu ;;
        umroot=/dev/ubda) backend=uml ;;
    esac
done
echo "$nonce" | grep -Eq '^[0-9a-f]{32}$'
case "$pass" in 1|2|3) ;; *) exit 2 ;; esac
test -n "$backend"
profile=/nix/var/nix/profiles/system
base=/nix/store/zvfha8f575qhvhrbiq7gdaqxc55cpv5x-nixos-system-nixos-lxc-26.11.3468.a70507a5bf7d
boot=$(tr -d - < /proc/sys/kernel/random/boot_id)
if [ "$(id -u)" = 1101 ]; then
    cd ~oecheck
    test "$HOME" = "$PWD"
    test "$(id -ru):$(id -g)" = 1101:100
    test ! -w /nix/store
    test ! -w /nix/var/nix/profiles
    test "$NIX_REMOTE" = daemon
    /bin/sh /oe-identity
    nix-store --query --hash "$(readlink -e /run/current-system)"
    if [ "$pass" = 1 ]; then
        test ! -e marker
        printf '%s\n' "$nonce" > marker
    fi
    test "$(cat marker)" = "$nonce"
    test "$(stat -c %u:%a marker)" = 1101:600
    if [ "$pass" != 1 ]; then
        test "$(cat service-uid)" = 1101
        test "$(stat -c %u:%a service-uid)" = 1101:600
    fi
    exit 0
fi

test "$(id -u)" = 0
test "$(uname -m)" = aarch64
test "$(cat /proc/1/comm)" = systemd
. /etc/os-release
test "$ID:$VERSION_ID" = nixos:26.11
test "$(findmnt -n -o FSTYPE -M /)" = ext4
opts=$(findmnt -n -o OPTIONS -M /nix/store | tail -1)
for flag in ro nodev nosuid; do
    case ",$opts," in *",$flag,"*) ;; *) exit 4 ;; esac
done
test -s /nix/var/nix/db/db.sqlite
test ! -e /nix-path-registration
systemctl is-active nix-daemon.socket
running=$(readlink -e /run/current-system)
test "$(readlink -e /run/booted-system)" = "$running"
test "$(readlink -e "$profile")" = "$running"
test "$(readlink -e "$profile-1-link")" = "$base"
nix-store --verify-path "$running"
if [ "$pass" = 1 ]; then
    systemctl is-active register-nix-paths.service
    useradd -u 1101 -g users -m -s /bin/sh oecheck
fi
test "$(id -u oecheck)" = 1101
user_home=~oecheck
test "$(stat -c %u "$user_home")" = 1101
echo "OE_NIXOS_BOOT id=$ID version=$VERSION_ID arch=$(uname -m) pid1=$(cat /proc/1/comm) online=$(cat /sys/devices/system/cpu/online)"
service=0
if [ "$pass" = 2 ]; then
    test "$running" != "$base"
    test "$(readlink -e "$profile-2-link")" = "$running"
    test "$(readlink -e /etc/systemd/system/oe-generation.service)" = "$running/units/oe-generation.service"
    systemctl start oe-generation.service
    systemctl is-active oe-generation.service
    service=1
else
    test "$running" = "$base"
    test ! -e /etc/systemd/system/oe-generation.service
fi
setpriv --reuid=oecheck --regid=users --clear-groups env -i PATH="$PATH" USER=oecheck \
    HOME="$user_home" NIX_REMOTE=daemon /bin/sh /oe-nixos/guest.sh
systemctl is-active nix-daemon.service
test "$(systemctl show -p MainPID --value nix-daemon.service)" -gt 1
case "$pass" in
    1)
        test ! -e "$user_home/service-uid"
        second=$(nix-build --no-out-link --option substitute false /oe-nixos/system.nix)
        test "$second" != "$base"
        nix-store --verify-path "$second"
        nix-env -p "$profile" --set "$second"
        test "$(readlink -e "$profile")" = "$second"
        ;;
    2) nix-env -p "$profile" --rollback ;;
    3)
        test "$(readlink -e "$profile-2-link")" != "$base"
        nix-store --verify-path "$(readlink -e "$profile-2-link")"
        ;;
esac
selected=$(readlink -e "$profile")
if [ "$pass" != 1 ]; then test "$selected" = "$base"; fi
nix-env -p "$profile" --list-generations
sync
running=${running##*/}
selected=${selected##*/}
echo "OE_NIXOS_SYSTEM nonce=$nonce backend=$backend pass=$pass boot=$boot running=${running%%-*} selected=${selected%%-*} uid=1101 daemon=active service=$service persisted=1"
