#!/bin/sh
# Disposable wizard-created W0211 guests only. The host checks the paired APK and exact seed first.
set -eu
export LC_ALL=C
umask 077
token=$1 distro=$2 sample=$3 allow_xbps=no
if [ "$#" = 4 ]; then
    test "$2/$3/$4" = void/update-xbps/online
    sample=$4 allow_xbps=yes
else
    test "$#" = 3
fi

admin() {
    # The W0211 management fixture requires an explicitly sudo-enabled test
    # account. Never prompt, grant sudo or run a user-writable script as root.
    sudo -n "$@"
}

install_void_tree() {
    if plan=$(admin timeout 60 xbps-install -n tree 2>&1); then
        echo XBPS_SELF_UPDATE=unneeded
    else
        printf '%s\n' "$plan"
        printf '%s\n' "$plan" | grep -Fq "The 'xbps' package must be updated" || exit 33
        before=$(xbps-query -p pkgver xbps)
        test -n "$before"
        admin timeout 60 xbps-install -un xbps
        [ "$allow_xbps" = yes ] || { echo XBPS_SELF_UPDATE=approval_required; exit 34; }
        # Interruptions before unpacking are safe to re-plan on the same disk.
        # Do not retry an ambiguous installation or weaken signature checking.
        if ! admin timeout 180 xbps-install -Duy xbps; then
            test "$(xbps-query -p pkgver xbps)" = "$before" || exit 37
            echo XBPS_SELF_UPDATE=download_failed
            exit 36
        fi
        test "$(xbps-query -p pkgver xbps)" = "$before" || exit 37
        admin timeout 180 xbps-install -uy xbps
        after=$(xbps-query -p pkgver xbps)
        test -n "$after" && test "$before" != "$after" || exit 35
        printf 'XBPS_SELF_UPDATE=%s\n' "$after"
    fi
    admin timeout 240 xbps-install -y tree
}
case "$token" in *[!a-f0-9]*|'') exit 10 ;; esac
test "${#token}" = 32
test "$(uname -n)" = "w0211-$(printf '%.12s' "$token")"
test "$(uname -m)" = aarch64
. /etc/os-release
test "$ID" = "$distro"
case "$sample" in first|online|reboot|restore) ;; *) exit 11 ;; esac
case "$distro" in
    void)
        test "$(id -un)" = orchdev
        test "$(id -u)" -ge 1000
        test "$(id -ru)" = "$(id -u)"
        test "$HOME" = ~orchdev
        test "$(stat -c %u:%g:%a /mnt/exchange)" = "$(id -u):$(id -g):700"
        test -w /mnt/exchange
        echo CONSOLE_USER=orchdev
        test "$(cat /proc/1/comm)" = runit
        test "$(xbps-uhelper arch)" = aarch64-musl
        test -s /usr/lib/libc.so
        test -s /etc/ssl/certs/ca-certificates.crt
        test "$(admin awk -F: '$1=="root"{print $2}' /etc/shadow)" = '!'
        test "$(sha256sum /usr/bin/orchestella-guest-agent | cut -d' ' -f1)" = 35d6643224662495d60ed3ac6dd59a32b2e0455c86445869bd9d6b1d6c312893
        for svc in agent console network; do
            path=/etc/runit/runsvdir/default/orchestella-$svc
            status=$(admin sv status "$path")
            printf '%s\n' "$status" | grep -Eq "^run: $path: \\(pid [1-9][0-9]*\\) "
        done
        source=/usr/share/xbps.d/00-repository-main.conf
        grep -Fxq 'repository=https://repo-default.voidlinux.org/current/aarch64' "$source"
        set -- /var/db/xbps/keys/*.plist
        test -s "$1"
        xbps-query -p pkgver xbps
        echo PID1=runit
        if [ "$sample" != first ]; then
            admin cmp /var/lib/orchestella/provision/last-qa-boot /var/lib/orchestella/provision/runit-stopped
            echo PREVIOUS_STAGE3=verified
        fi
        admin cp /proc/sys/kernel/random/boot_id /var/lib/orchestella/provision/last-qa-boot
        ;;
    fedora)
        test "$(id -u)" = 0
        test "$VERSION_ID" = 45
        test "$(cat /proc/1/comm)" = systemd
        systemctl is-active --quiet orchestella-guest-agent.service
        rpm -q systemd dnf5
        dnf5 --version
        source=/usr/share/dnf5/repos.d/fedora.repo
        if [ ! -f "$source" ]; then source=/etc/yum.repos.d/fedora.repo; fi
        grep -Eq '^(pkg_)?gpgcheck=(1|[Tt]rue)$' "$source"
        grep -q '^gpgkey=' "$source"
        echo PID1=systemd
        ;;
    *) exit 12 ;;
esac
test "$(id -u orchdev)" -ge 1000
if [ "$distro" = void ]; then
    test "$(admin cat /etc/orchestella/instance-user)" = orchdev
else
    test "$(cat /etc/orchestella/instance-user)" = orchdev
fi
printf 'RUN_TOKEN=%s\nUSER_UID=%s\nAGENT=active\n' "$token" "$(id -u orchdev)"
printf 'BOOT_SHA256=%s\n' "$(sha256sum /proc/sys/kernel/random/boot_id | cut -d' ' -f1)"
printf 'SOURCE_SHA256=%s\n' "$(sha256sum "$source" | cut -d' ' -f1)"
if [ "$distro" = void ]; then
    cd "$HOME"
    if [ "$sample" = first ]; then
        mkdir .w0211
        echo "$token-$distro" > .w0211/proof
    fi
    test "$(stat -c %u:%a .w0211/proof)" = "$(id -u):600"
    test "$(cat .w0211/proof)" = "$token-$distro"
elif [ "$sample" = first ]; then
    su -s /bin/sh orchdev -c "cd && umask 077 && mkdir .w0211 && echo '$token-$distro' > .w0211/proof"
fi
if [ "$distro" = fedora ]; then
    test "$(su -s /bin/sh orchdev -c 'cd && cat .w0211/proof')" = "$token-$distro"
fi
echo USER_RW=verified
if [ "$sample" = online ]; then
    case "$distro" in
        void)
            if xbps-query tree >/dev/null 2>&1; then exit 30; fi
            admin timeout 240 xbps-install -S
            repos=$(xbps-query -L)
            printf '%s\n' "$repos" | grep -F 'https://repo-default.voidlinux.org/current/aarch64 (RSA signed)'
            install_void_tree
            xbps-query -p pkgver tree
            tree -a .w0211 | grep -q proof
            admin timeout 120 xbps-remove -y tree
            if xbps-query tree >/dev/null 2>&1; then exit 31; fi
            test ! -e /usr/bin/tree
            echo TOOL_REMOVED=tree
            ;;
        fedora)
            tool=
            for name in bc jq patch dos2unix; do
                if ! rpm -q "$name" >/dev/null 2>&1 && ! command -v "$name" >/dev/null; then
                    tool=$name
                    break
                fi
            done
            test -n "$tool"
            timeout 420 dnf5 -y --refresh --repo=fedora --setopt=fedora.gpgcheck=1 install "$tool"
            rpm -q "$tool"
            su -s /bin/sh orchdev -c "$tool --version"
            timeout 120 dnf5 -y --cacheonly --setopt=clean_requirements_on_remove=False remove "$tool"
            if rpm -q "$tool" >/dev/null 2>&1; then exit 32; fi
            test ! -e "/usr/bin/$tool"
            echo "TOOL_REMOVED=$tool"
            ;;
    esac
    echo SIGNED_UPDATE=verified
    echo TOOL_AS_USER=verified
fi
sync
case "$distro" in
    void) echo ORC_W0211_VOID_OK ;;
    fedora) echo ORC_W0211_FEDORA_OK ;;
esac
