#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Only on the disposable Debian test root, with a private hostfs staging area.
set -eu
umask 077
test "$(uname -m)" = aarch64
grep -qx 'VERSION_ID="13"' /etc/os-release
test "$(id -u oeqa)" = 1000
user_home=$(getent passwd oeqa | cut -d: -f6)
test -d "$user_home" && test ! -L "$user_home" || exit 1
test "$(stat -c %u "$user_home")" = 1000
runtime=/run/user/1000
if [ "$(id -u)" = 0 ]; then
    test -d /run/oeqa
    mkdir -p "$runtime"
    chmod 755 /run/user
    cp /run/oeqa/surface.py /run/oeqa/editor.py /run/oeqa/guest.sh /run/oeqa/endpoint "$runtime/"
    if [ -f /run/oeqa/DroidSansFallbackFull.ttf ]; then
        test ! -L /run/oeqa/DroidSansFallbackFull.ttf
        cp /run/oeqa/DroidSansFallbackFull.ttf "$runtime/"
        echo "acb6440a713d880a13a21b468ba7cd43f5a2b2934972e51be791c880730777b8  $runtime/DroidSansFallbackFull.ttf" | sha256sum -c -
    fi
    chown oeqa:oeqa "$runtime" "$runtime"/*
    chmod 700 "$runtime"
    chmod 600 "$runtime"/*
    rm /run/oeqa/endpoint
    ip link set lo up
    ip link set vec0 up
    ip addr add 10.0.2.15/24 dev vec0
    ip route add default via 10.0.2.2 dev vec0
    rc=0
    timeout -k 5 360 su -s /bin/sh oeqa -c "exec dbus-run-session -- /bin/sh $runtime/guest.sh" || rc=$?
    for f in guest.jsonl compositor.log editor.log; do
        p="$runtime/$f"
        if [ -f "$p" ] && [ ! -L "$p" ] && [ "$(stat -c %u "$p")" = 1000 ] &&
           [ "$(stat -c %s "$p")" -lt 4194304 ]; then
            cp "$p" /run/oeqa/
        fi
    done
    p="$user_home/oe-qa-notes.txt"
    if [ -f "$p" ] && [ ! -L "$p" ] && [ "$(stat -c '%u:%a' "$p")" = 1000:600 ] &&
       [ "$(stat -c %s "$p")" -le 8192 ]; then
        cp "$p" /run/oeqa/oe-qa-notes.txt
    fi
    echo "EDITOR_EXIT=$rc"
    if ps -eo comm | grep -Eq '^(labwc|grim|python3)$'; then exit 3; fi
    echo GUEST_PROCESSES_CLEAR
    exit "$rc"
fi

test "$(id -u)" = 1000
export HOME="$user_home" XDG_RUNTIME_DIR="$runtime" LANG=C.UTF-8
export WLR_BACKENDS=headless WLR_RENDERER=pixman WLR_HEADLESS_OUTPUTS=1
export XDG_SESSION_TYPE=wayland WAYLAND_DISPLAY=wayland-0
unset DISPLAY XAUTHORITY
cd "$runtime"
if [ -f DroidSansFallbackFull.ttf ]; then
    mkdir -m 700 fonts
    mv DroidSansFallbackFull.ttf fonts/
    cat >fonts.conf <<'EOF'
<fontconfig>
  <include>/etc/fonts/fonts.conf</include>
  <dir>/run/user/1000/fonts</dir>
</fontconfig>
EOF
    export FONTCONFIG_FILE="$runtime/fonts.conf"
fi
mkdir lab-config
labwc -C "$runtime/lab-config" >compositor.log 2>&1 &
pid=$!
cleanup() {
    kill -TERM "$pid" 2>/dev/null || :
    wait "$pid" || :
}
trap cleanup EXIT
for _ in $(seq 1 80); do
    test -S wayland-0 && break
    kill -0 "$pid"
    sleep .2
done
test -S wayland-0
test -z "$(wlrctl toplevel list)"
wlr-randr | grep -E 'HEADLESS|current'
python3 -B editor.py uml >guest.jsonl 2>editor.log
test -z "$(wlrctl toplevel list)"
echo WINDOW_GONE
