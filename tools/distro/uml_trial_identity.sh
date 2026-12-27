#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Run inside the actual unprivileged session. The outer host has its own page size.
set -eu
. /etc/os-release
uid=$(id -ru)
euid=$(id -u)
test "$uid" = 1101
test "$euid" = "$uid"
online=$(cat /sys/devices/system/cpu/online)
allowed=$(awk '/^Cpus_allowed_list:/ {print $2}' /proc/self/status)
page=$(awk '/^KernelPageSize:/ {print $2 * 1024; exit}' /proc/self/smaps)
total=$(awk '/^MemTotal:/ {print $2}' /proc/meminfo)
available=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
echo "OE_TRIAL_GUEST id=$ID version=${VERSION_ID:-rolling} init=$(cat /proc/1/comm) arch=$(uname -m) uid=$uid euid=$euid online=$online affinity=$allowed page_bytes=$page total_kib=$total available_kib=$available"
