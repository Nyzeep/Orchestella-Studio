#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Disposable trial only. Do not retry an interrupted write on this disk.
set -euo pipefail
export PATH=/usr/bin:/usr/sbin:/bin:/sbin LC_ALL=C HOME=/root
exec </dev/null >/dev/console 2>&1
mkdir /run/oe-void-once 2>/dev/null || exit 1
trap 'echo "OE_VOID_ERROR line=$LINENO rc=$?"; sync; /sbin/init 0' ERR
umask 077
ulimit -c 0
cd /oe-void
. /etc/os-release
[[ $ID == void && $(cat /proc/1/comm) == runit && $(xbps-uhelper arch) == aarch64-musl ]]
nonce= pass=
for part in $(cat /proc/cmdline); do
    case $part in
        oe.trial=*) nonce=${part#*=} ;;
        oe.pass=*) pass=${part#*=} ;;
    esac
done
# No ordinary boot (passes 1–3) may reach the fault, even with a stale
# host receipt. Check before altering users, agents, or packages.
[[ $nonce =~ ^[a-f0-9]{32}$ && $pass == 4 ]]
mkdir write-once
boot=$(cat /proc/sys/kernel/random/boot_id)
echo "OE_VOID_FAULT nonce=$nonce boot=${boot//-/} pass=4"
usermod -p '!' root
useradd -u 1101 -m -s /bin/bash orchdev
su - orchdev -c '/bin/sh /oe-identity'

# Exercise genuine start failures. Neither may acknowledge a power request.
key=$(head -c 32 /dev/urandom | sha256sum | cut -d' ' -f1)
printf 'ORCHESTELLA/HELLO 1 1 %s\nORCHESTELLA/POWER shutdown\n' "$key" > /run/oe-request
shutdown_request() {
    ./agent --token-file /run/oe-key --terminal-device /dev/tty0 </run/oe-request
}
mv agent agent.off
rc=0
shutdown_request >/run/oe-reply 2>/run/oe-stderr || rc=$?
[[ $rc == 127 && ! -s /run/oe-reply && ! -e agent ]]
echo OE_VOID_AGENT_MISSING=127
mv agent.off agent
rc=0
shutdown_request >/run/oe-reply 2>/run/oe-stderr || rc=$?
[[ $rc == 65 && ! -s /run/oe-reply && $(cat /run/oe-stderr) == 'ORCHESTELLA/ERROR token-unavailable' ]]
echo OE_VOID_AGENT_UNAVAILABLE=65

ip link set lo up
./server full > /run/oe-http.log &
server=$!
for i in {1..50}; do
    if grep -q OE_XBPS_LISTEN /run/oe-http.log; then break; fi
    sleep .1
done
grep -q OE_XBPS_LISTEN /run/oe-http.log
timeout 120 xbps-install -S
xbps-query -L | grep -F 'http://127.0.0.1:19223 (RSA signed)'
[[ $(xbps-query -p pkgver xbps) == xbps-0.59.2_3 ]]
installed() {
    sha256sum /var/db/xbps/pkgdb-*.plist /usr/bin/xbps-install /usr/lib/{libc.so,libcrypto.so.3}
}
installed > before
grep -Fxq 'ad7f3fcb885e88bd47de9d89fac191a582242a6d0f1625e6e64baabfff1b9be8  /usr/lib/libc.so' before
grep -Fxq '8091a0879514cea72076d4d968d74f17ad41e571bd937240dad3ae90396fef64  /usr/lib/libcrypto.so.3' before
rc=0
/bin/sh transaction no || rc=$?
[[ $rc == 34 ]]
installed | cmp before -
echo OE_XBPS_REFUSED_UNCHANGED

# Explicit approval applies only to this QA copy, after a read-only plan.
echo OE_XBPS_APPROVED_DISPOSABLE
timeout 180 xbps-install -Duy xbps
installed | cmp before -
kill "$server"
wait "$server" || :
grep -Fxq 'OE_XBPS_GET libcrypto3-3.5.10_1.aarch64-musl.xbps offset=0 end=2514068' /run/oe-http.log
echo OE_XBPS_DOWNLOAD_COMPLETE

# Linux RLIMIT_FSIZE applies only to the installer child. musl's new libc
# fits (4050376 bytes), libcrypto.so.3 (5647272 bytes) crosses 4 MiB.
rc=0
(ulimit -f 4096 && exec xbps-install -uy xbps) || rc=$?
echo "OE_XBPS_WRITE_EXIT=$rc"
[[ $rc == 153 ]]
installed > after
[[ $(head -n 2 before) == "$(head -n 2 after)" ]]
[[ $(stat -c %s /usr/lib/libcrypto.so.3) == 4194304 ]]
sha256sum /usr/lib/libc.so /usr/lib/libcrypto.so.3 /usr/bin/xbps-install
grep -Fxq '2ff1aa314c102ac044c36e55ae5cff389d40af9e080d72cfe9216bd26aff2596  /usr/lib/libc.so' after
grep -Fxq 'c1fda58651a20ba578a6e5415178dc51ba97e580a1acc5f81aa9c289c7c980ac  /usr/lib/libcrypto.so.3' after
grep -Fxq '64fe425a2f1beb1a47eaa454fbee9c1fa090bea05bccbe5ddf8ec451f1fd0038  /usr/bin/xbps-install' after
echo OE_XBPS_DB_UNCHANGED_PARTIAL=4194304
echo OE_XBPS_WRITE_QUARANTINED
sync
echo "$key" > /run/oe-key
shutdown_request
sleep 20
false
