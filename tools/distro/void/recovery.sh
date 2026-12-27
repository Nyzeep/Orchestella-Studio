#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Dedicated Void recovery disk only. No upstream or host network is needed.
set -euo pipefail
export PATH=/usr/bin:/usr/sbin:/bin:/sbin LC_ALL=C HOME=/root
exec </dev/null >/dev/console 2>&1
mkdir /run/oe-void-once 2>/dev/null || exit 1
trap 'echo "OE_VOID_ERROR line=$LINENO rc=$?"; sync; /sbin/init 0' ERR
umask 077
. /etc/os-release
[[ $ID == void && $(uname -m) == aarch64 && $(cat /proc/1/comm) == runit ]]
[[ $(xbps-uhelper arch) == aarch64-musl ]]
nonce= pass=
for part in $(cat /proc/cmdline); do
    case $part in
        oe.trial=*) nonce=${part#*=} ;;
        oe.pass=*) pass=${part#*=} ;;
    esac
done
[[ $nonce =~ ^[a-f0-9]{32}$ && $pass =~ ^[123]$ ]]
echo "OE_VOID_BOOT pass=$pass id=$ID arch=$(uname -m) pid1=runit online=$(cat /sys/devices/system/cpu/online)"
state=/oe-void
boot=$(cat /proc/sys/kernel/random/boot_id)
if [[ $pass == 1 ]]; then
    usermod -p '!' root
    useradd -u 1101 -m -s /bin/bash orchdev
    echo "$nonce" | su - orchdev -c 'umask 077; cat > proof'
else
    cmp "$state/last" "$state/stopped"
    [[ $(cat "$state/last") != "$boot" ]]
fi
echo "$boot" > "$state/last"
[[ $(su - orchdev -c 'id -u; cat proof') == $'1101\n'"$nonce" ]]
[[ $(stat -c %u:%a ~orchdev/proof) == 1101:600 ]]
su - orchdev -c '/bin/sh /oe-identity'
if [[ $pass != 3 ]]; then
    [[ $(xbps-query -p pkgver xbps) == xbps-0.59.2_3 ]]
    ip link set lo up
    "$state/server" "$pass" > /run/oe-http.log &
    server=$!
    for i in {1..50}; do
        if grep -q OE_XBPS_LISTEN /run/oe-http.log; then break; fi
        sleep .1
    done
    grep -q OE_XBPS_LISTEN /run/oe-http.log
    timeout 120 xbps-install -S
    xbps-query -L | grep -F 'http://127.0.0.1:19223 (RSA signed)'
    if [[ $pass == 1 ]]; then
        rc=0
        /bin/sh "$state/transaction" no || rc=$?
        [[ $rc == 34 ]]
        rc=0
        /bin/sh "$state/transaction" yes || rc=$?
        cat /run/oe-http.log
        grep -Fxq 'OE_XBPS_CUT bytes=32768' /run/oe-http.log
        [[ $rc == 36 && $(xbps-query -p pkgver xbps) == xbps-0.59.2_3 ]]
        echo OE_XBPS_INTERRUPTED
    else
        /bin/sh "$state/transaction" yes
        cat /run/oe-http.log
        grep -Fxq 'OE_XBPS_GET libcrypto3-3.5.10_1.aarch64-musl.xbps offset=32768 end=2514068' /run/oe-http.log
        echo 'OE_XBPS_RETRIED offset=32768'
    fi
    kill "$server"
    wait "$server" || :
fi
if [[ $pass != 1 ]]; then
    [[ $(xbps-query -p pkgver xbps) == xbps-0.60.7_1 ]]
    [[ $(xbps-query -p pkgver tree) == tree-2.3.2_1 ]]
    xbps-pkgdb xbps tree
    su - orchdev -c 'tree -a .' | grep -w proof
fi
sync
echo "OE_VOID_RECOVERY nonce=$nonce pass=$pass boot=${boot//-/} uid=1101 xbps=$(xbps-query -p pkgver xbps)"
# Real agent protocol over private guest pipes. No credentials leave the disk.
key=$(head -c 32 /dev/urandom | sha256sum | cut -d' ' -f1)
echo "$key" > /run/oe-agent-key
printf 'ORCHESTELLA/HELLO 1 1 %s\nORCHESTELLA/POWER shutdown\n' "$key" |
    "$state/agent" --token-file /run/oe-agent-key --terminal-device /dev/tty0
sleep 20
false
