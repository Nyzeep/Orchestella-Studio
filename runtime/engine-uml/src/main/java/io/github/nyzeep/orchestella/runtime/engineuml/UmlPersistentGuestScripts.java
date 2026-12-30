package io.github.nyzeep.orchestella.runtime.engineuml;

import java.util.Locale;

/**
 * Single source of truth for UML standalone guest runtime scripts shared by
 * ephemeral HOSTFS fixtures and persistent ext4 {@code ubd0} root volumes.
 */
public final class UmlPersistentGuestScripts {
    private UmlPersistentGuestScripts() {}

    static String persistentUmCommandScript() {
        return """
                #!/bin/busybox sh
                set -u
                PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
                export PATH

                mkdir -p /tmp /run /root 2>/dev/null || :
                chmod 1777 /tmp 2>/dev/null || :
                if ! grep -q ' /tmp ' /proc/mounts 2>/dev/null; then
                    mount -t tmpfs -o mode=1777 tmpfs /tmp 2>/dev/null || :
                fi
                if ! grep -q ' /run ' /proc/mounts 2>/dev/null; then
                    mount -t tmpfs -o mode=0755 tmpfs /run 2>/dev/null || :
                fi

                mkdir -p /run/orchestella /run/orchestella/forward-slots 2>/dev/null || :
                chmod 0755 /run/orchestella 2>/dev/null || :
                chmod 0700 /run/orchestella/forward-slots 2>/dev/null || :

                creds_dir=""
                gpuhfs_dir=""
                disphfs_dir=""
                for word in $(cat /proc/cmdline 2>/dev/null); do
                    case "$word" in
                        um.creds=*) creds_dir=${word#*=} ;;
                        um.gpuhfs=*) gpuhfs_dir=${word#*=} ;;
                        um.disphfs=*) disphfs_dir=${word#*=} ;;
                    esac
                done
                gpu_creds_installed=0
                if [ -n "$creds_dir" ]; then
                    mkdir -p /run/orchestella-creds 2>/dev/null || :
                    if mount -t hostfs -o "$creds_dir" none /run/orchestella-creds 2>/dev/null; then
                        if [ -r /run/orchestella-creds/terminal_pty_guest ]; then
                            cp /run/orchestella-creds/terminal_pty_guest /run/orchestella/terminal-pty \
                                && chmod 0700 /run/orchestella/terminal-pty || :
                        fi
                        if [ -r /run/orchestella-creds/udp_relay_guest ]; then
                            cp /run/orchestella-creds/udp_relay_guest /run/orchestella/udp-relay \
                                && chmod 0755 /run/orchestella/udp-relay || :
                        fi
                        if [ -r /run/orchestella-creds/network.limits ]; then
                            cp /run/orchestella-creds/network.limits /run/orchestella/network.limits 2>/dev/null || :
                            chmod 0644 /run/orchestella/network.limits 2>/dev/null || :
                        fi
                        if [ -r /run/orchestella-creds/bridge.token ]; then
                            cp /run/orchestella-creds/bridge.token /run/orchestella/bridge.token 2>/dev/null || :
                            chmod 0600 /run/orchestella/bridge.token 2>/dev/null || :
                        fi
                        if [ -r /run/orchestella-creds/hostname ]; then
                            cp /run/orchestella-creds/hostname /run/orchestella/hostname 2>/dev/null || :
                            chmod 0644 /run/orchestella/hostname 2>/dev/null || :
                        fi
                        if [ -r /run/orchestella-creds/gpu.token ]; then
                            cp /run/orchestella-creds/gpu.token /run/orchestella/gpu.token 2>/dev/null || :
                            if id orchestella >/dev/null 2>&1; then
                                chown orchestella:orchestella /run/orchestella/gpu.token 2>/dev/null || :
                            fi
                            chmod 0600 /run/orchestella/gpu.token 2>/dev/null || :
                            if [ -r /run/orchestella-creds/gpu.port ]; then
                                cp /run/orchestella-creds/gpu.port /run/orchestella/gpu.port 2>/dev/null || :
                                chmod 0644 /run/orchestella/gpu.port 2>/dev/null || :
                            fi
                            if [ -r /run/orchestella-creds/gpu.probe.json ]; then
                                cp /run/orchestella-creds/gpu.probe.json /run/orchestella/gpu.probe.json 2>/dev/null || :
                                chmod 0644 /run/orchestella/gpu.probe.json 2>/dev/null || :
                            fi
                            gpu_creds_installed=1
                        fi
                        if [ -r /run/orchestella-creds/libvulkan_orchestella.so ] && [ -r /run/orchestella-creds/orchestella_icd.json ]; then
                            mkdir -p /usr/local/lib/orchestella /etc/orchestella/vulkan 2>/dev/null || :
                            if cp /run/orchestella-creds/libvulkan_orchestella.so /usr/local/lib/orchestella/libvulkan_orchestella.so.next 2>/dev/null; then
                                chmod 0755 /usr/local/lib/orchestella/libvulkan_orchestella.so.next 2>/dev/null || :
                                mv -f /usr/local/lib/orchestella/libvulkan_orchestella.so.next /usr/local/lib/orchestella/libvulkan_orchestella.so 2>/dev/null || :
                            fi
                            if cp /run/orchestella-creds/orchestella_icd.json /etc/orchestella/vulkan/orchestella_icd.json.next 2>/dev/null; then
                                chmod 0644 /etc/orchestella/vulkan/orchestella_icd.json.next 2>/dev/null || :
                                mv -f /etc/orchestella/vulkan/orchestella_icd.json.next /etc/orchestella/vulkan/orchestella_icd.json 2>/dev/null || :
                            fi
                        fi
                        if [ -r /run/orchestella-creds/orchestella-shm-capture ]; then
                            mkdir -p /usr/local/lib/orchestella 2>/dev/null || :
                            if cp /run/orchestella-creds/orchestella-shm-capture /usr/local/lib/orchestella/orchestella-shm-capture.next 2>/dev/null; then
                                chmod 0755 /usr/local/lib/orchestella/orchestella-shm-capture.next 2>/dev/null || :
                                mv -f /usr/local/lib/orchestella/orchestella-shm-capture.next /usr/local/lib/orchestella/orchestella-shm-capture 2>/dev/null || :
                            fi
                        fi
                        if [ -r /run/orchestella-creds/wl-vk ]; then
                            mkdir -p /run/orchestella/bin &&
                                cp /run/orchestella-creds/wl-vk /run/orchestella/bin/wl-vk.next &&
                                chmod 0755 /run/orchestella/bin/wl-vk.next &&
                                mv -f /run/orchestella/bin/wl-vk.next /run/orchestella/bin/wl-vk || :
                        fi
                        umount /run/orchestella-creds 2>/dev/null || :
                    fi
                fi
                if [ "$gpu_creds_installed" -eq 0 ]; then
                    rm -f /run/orchestella/gpu.token /run/orchestella/gpu.port /run/orchestella/gpu.probe.json 2>/dev/null || :
                fi
                if [ -n "$gpuhfs_dir" ]; then
                    mkdir -p /run/orchestella/gpu-hostfs 2>/dev/null || :
                    if mount -t hostfs -o "$gpuhfs_dir" none /run/orchestella/gpu-hostfs 2>/dev/null; then
                        chmod 0777 /run/orchestella/gpu-hostfs 2>/dev/null || :
                    fi
                fi
                if [ -n "$disphfs_dir" ]; then
                    mkdir -p /run/orchestella/display-hostfs 2>/dev/null || :
                    chmod 0700 /run/orchestella/display-hostfs 2>/dev/null || :
                    mount -t hostfs -o "$disphfs_dir" none /run/orchestella/display-hostfs 2>/dev/null || :
                fi

                /etc/orchestella/bridge-agent.sh &
                agent_pid=$!
                if [ -x /run/orchestella/terminal-pty ] && [ -c /dev/ttyS1 ]; then
                    (chmod 0600 /dev/ttyS1 && exec /run/orchestella/terminal-pty 0<>/dev/ttyS1 1>&0) 2>/dev/null &
                fi

                """ + startGuestNetwork() + """
                setsid_bin=/usr/bin/setsid
                if [ ! -x "$setsid_bin" ]; then
                    setsid_bin=$(command -v setsid 2>/dev/null || printf /bin/busybox)
                fi
                if [ "$(basename "$setsid_bin")" = "busybox" ]; then
                    "$setsid_bin" setsid /bin/sh -c 'exec </dev/tty0 >/dev/tty0 2>&1; exec /etc/orchestella/login-shell.sh'
                else
                    "$setsid_bin" /bin/sh -c 'exec </dev/tty0 >/dev/tty0 2>&1; exec /etc/orchestella/login-shell.sh'
                fi
                shell_rc=$?

                kill "$agent_pid" "$net_pid" 2>/dev/null || :
                umount /run/orchestella/display-hostfs 2>/dev/null || :
                umount /run/orchestella/gpu-hostfs 2>/dev/null || :
                umount /etc/resolv.conf 2>/dev/null || :
                sync 2>/dev/null || :
                mount -o remount,ro / 2>/dev/null || :
                sync 2>/dev/null || :
                poweroff -f 2>/dev/null || :
                exit "$shell_rc"
                """;
    }

    static String startGuestNetwork() {
        return String.format(Locale.ROOT, """
                # The network is optional. Never wait for a host resolver or DHCP before login.
                (
                    /bin/busybox ip link set lo up
                    /bin/busybox ip link set vec0 up || exit
                    /bin/busybox ip addr add %s/%d dev vec0 || exit
                    /bin/busybox ip route add default via %s dev vec0 || exit
                    mkdir -p /run/orchestella
                    printf 'nameserver %s\\noptions timeout:2 attempts:2\\n' > /run/orchestella/resolv.conf
                    mkdir -p /run/orchestella/forward-slots
                    # A bind mount keeps the user volume's resolver configuration after shutdown.
                    # Touch only a missing regular resolver target from the Alpine image.
                    if [ ! -e /etc/resolv.conf ] && [ ! -L /etc/resolv.conf ]; then
                        touch /etc/resolv.conf
                    fi
                    if [ -f /etc/resolv.conf ] && [ ! -L /etc/resolv.conf ]; then
                        if ! mount -o bind /run/orchestella/resolv.conf /etc/resolv.conf &&
                                [ ! -s /etc/resolv.conf ]; then
                            cp /run/orchestella/resolv.conf /etc/resolv.conf
                        fi
                    fi
                    exec /bin/busybox nc -ll -p %d -e /etc/orchestella/forward-connection.sh
                ) </dev/null >/dev/null 2>&1 &
                net_pid=$!

                """,
                        UmlNetworkProfile.GUEST_ADDRESS, UmlNetworkProfile.PREFIX_LENGTH,
                        UmlNetworkProfile.GUEST_GATEWAY, UmlNetworkProfile.GUEST_DNS,
                        UmlNetworkProfile.GUEST_RELAY_PORT);
    }

    static String forwardConnectionScript() {
        return forwardConnectionScript(
                UmlNetworkProfile.DEFAULT_MAX_FORWARD_SLOTS,
                UmlNetworkProfile.DEFAULT_TCP_IDLE_SECONDS);
    }

    public static String forwardConnectionScript(int maxForwardSlots, int tcpIdleSeconds) {
        return forwardConnectionScript(
                "#!/bin/sh", "/bin/busybox", maxForwardSlots, tcpIdleSeconds, false);
    }

    static boolean usesEditorRelay(UmlDistroRuntimeProfile profile) {
        return profile.usesNativeSystemdInit() && profile.distroId().equals("debian")
                && profile.version().equals("13")
                && profile.profileDescriptor().profile() == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64;
    }

    static String agentForwardConnectionScript(UmlDistroRuntimeProfile profile) {
        return forwardConnectionScript(
                "#!/usr/lib/orchestella/busybox sh", "/usr/lib/orchestella/busybox",
                UmlNetworkProfile.DEFAULT_MAX_FORWARD_SLOTS, UmlNetworkProfile.DEFAULT_TCP_IDLE_SECONDS,
                usesEditorRelay(profile));
    }

    static String debianForwardConnectionScript() {
        return debianForwardConnectionScript(
                UmlNetworkProfile.DEFAULT_MAX_FORWARD_SLOTS,
                UmlNetworkProfile.DEFAULT_TCP_IDLE_SECONDS);
    }

    public static String debianForwardConnectionScript(int maxForwardSlots, int tcpIdleSeconds) {
        return forwardConnectionScript(
                "#!/usr/lib/orchestella/busybox sh",
                "/usr/lib/orchestella/busybox",
                maxForwardSlots,
                tcpIdleSeconds,
                true);
    }

    private static String forwardConnectionScript(
            String shellShebang, String busyboxBin, int maxForwardSlots, int tcpIdleSeconds,
            boolean editorRelay) {
        int clampedSlots = Math.max(
                UmlNetworkProfile.MIN_FORWARD_SLOTS,
                Math.min(UmlNetworkProfile.MAX_FORWARD_SLOTS, maxForwardSlots));
        int clampedIdleSeconds = Math.max(
                UmlNetworkProfile.MIN_TCP_IDLE_SECONDS,
                Math.min(UmlNetworkProfile.MAX_TCP_IDLE_SECONDS, tcpIdleSeconds));
        return """
                @SHELL@
                set -u
                token_file=/run/orchestella/bridge.token
                if [ ! -r "$token_file" ]; then
                    token_file=/etc/orchestella/bridge.token
                fi
                IFS= read -r token < "$token_file" || exit 1

                is_hex64() {
                    [ "${#1}" -eq 64 ] || return 1
                    case "$1" in *[!0-9a-f]*) return 1 ;; esac
                }
                is_hex64 "$token" || exit 1
                max_slots=@MAX_FORWARD_SLOTS@
                idle_sec=@TCP_IDLE_SECONDS@
                if [ -r /run/orchestella/network.limits ]; then
                    while IFS='=' read -r _k _v; do
                        case "$_k" in
                            MAX_FORWARD_SLOTS)
                                case "$_v" in
                                    ''|*[!0-9]*) ;;
                                    *)
                                        if [ "${#_v}" -le 3 ] && [ "$_v" -ge @MIN_FORWARD_SLOTS@ ] && [ "$_v" -le @MAX_ALLOWED_SLOTS@ ]; then
                                            max_slots=$_v
                                        fi
                                        ;;
                                esac
                                ;;
                            TCP_IDLE_SECONDS)
                                case "$_v" in
                                    ''|*[!0-9]*) ;;
                                    *)
                                        if [ "${#_v}" -le 4 ] && [ "$_v" -ge @MIN_TCP_IDLE_SECONDS@ ] && [ "$_v" -le @MAX_ALLOWED_IDLE_SECONDS@ ]; then
                                            idle_sec=$_v
                                        fi
                                        ;;
                                esac
                                ;;
                        esac
                    done < /run/orchestella/network.limits
                fi
                slot=
                i=1
                while [ "$i" -le "$max_slots" ]; do
                    candidate=/run/orchestella/forward-slots/$i
                    if mkdir "$candidate" 2>/dev/null; then
                        slot=$candidate
                        break
                    fi
                    i=$((i + 1))
                done
                [ -n "$slot" ] || exit 1
                cleanup_slot() {
                    trap - EXIT HUP INT TERM PIPE
                    rmdir "$slot" 2>/dev/null || :
                }
                trap cleanup_slot EXIT
                trap 'cleanup_slot; exit 143' HUP INT TERM PIPE

                # Authenticate both ends before relaying application bytes. The token
                # is never written to the socket, command line, environment or logs.
                IFS=' ' read -r -t 3 -n 72 hello challenge extra || exit 1
                [ "$hello" = H1 ] && [ -z "$extra" ] && is_hex64 "$challenge" || exit 1
                nonce=$(@BUSYBOX@ od -An -N32 -tx1 /dev/urandom | @BUSYBOX@ tr -d ' \\n')
                is_hex64 "$nonce" || exit 1
                proof=$(printf 'G1:%s:%s' "$challenge" "$token" | @BUSYBOX@ sha256sum)
                printf 'G1 %s %s\\n' "${proof%% *}" "$nonce"

                IFS=' ' read -r -t 3 -n 80 request port proof extra || exit 1
                [ -z "$extra" ] && is_hex64 "$proof" || exit 1
                case "$request" in
                    F1|U1) ;;
                    *) exit 1 ;;
                esac
                case "$port" in ''|0*|*[!0-9]*) exit 1 ;; esac
                [ "${#port}" -le 5 ] && [ "$port" -le 65535 ] && [ "$port" -ne @RELAY_PORT@ ] || exit 1
                expected=$(printf '%s:%s:%s:%s' "$request" "$nonce" "$port" "$token" | @BUSYBOX@ sha256sum)
                [ "$proof" = "${expected%% *}" ] || exit 1
                if [ "$request" = U1 ]; then
                    case "$port" in
                        @DISPLAY_RELAY_PORT@|@AUDIO_RELAY_PORT@|@GPU_RELAY_PORT@) exit 1 ;;
                    esac
                    [ -x /run/orchestella/udp-relay ] || exit 1
                    printf 'OK\\n'
                    # Do NOT exec: shell EXIT trap must run to release $slot when udp-relay exits.
                    /run/orchestella/udp-relay 127.0.0.1 "$port" "$idle_sec"
                    exit $?
                fi
                @EDITOR_RELAY@printf 'OK\\n'
                case "$port" in
                    @DISPLAY_RELAY_PORT@|@AUDIO_RELAY_PORT@)
                        @BUSYBOX@ nc 127.0.0.1 "$port"
                        ;;
                    *)
                        if [ "$idle_sec" -eq @TCP_IDLE_SECONDS@ ]; then
                            @BUSYBOX@ nc -w @TCP_IDLE_SECONDS@ 127.0.0.1 "$port"
                        else
                            @BUSYBOX@ nc -w "$idle_sec" 127.0.0.1 "$port"
                        fi
                        ;;
                esac
                """
                .replace("@SHELL@", shellShebang)
                // The packaged nc does not propagate a backend FIN to the accepted socket.
                // Keep the worker shell alive so its EXIT trap still returns the slot.
                .replace("@EDITOR_RELAY@", editorRelay ? """
                        if [ "$port" = 8080 ]; then
                            [ -x /run/orchestella/udp-relay ] || exit 1
                            printf 'OK\\n'
                            /run/orchestella/udp-relay --tcp-editor 127.0.0.1 "$port" "$idle_sec"
                            exit $?
                        fi
                        """ : "")
                .replace("@BUSYBOX@", busyboxBin)
                .replace("@MAX_FORWARD_SLOTS@", Integer.toString(clampedSlots))
                .replace("@MIN_FORWARD_SLOTS@", Integer.toString(UmlNetworkProfile.MIN_FORWARD_SLOTS))
                .replace("@MAX_ALLOWED_SLOTS@", Integer.toString(UmlNetworkProfile.MAX_FORWARD_SLOTS))
                .replace("@TCP_IDLE_SECONDS@", Integer.toString(clampedIdleSeconds))
                .replace("@MIN_TCP_IDLE_SECONDS@", Integer.toString(UmlNetworkProfile.MIN_TCP_IDLE_SECONDS))
                .replace("@MAX_ALLOWED_IDLE_SECONDS@", Integer.toString(UmlNetworkProfile.MAX_TCP_IDLE_SECONDS))
                .replace("@RELAY_PORT@", Integer.toString(UmlNetworkProfile.GUEST_RELAY_PORT))
                .replace("@DISPLAY_RELAY_PORT@", Integer.toString(UmlNetworkProfile.GUEST_DISPLAY_RELAY_PORT))
                .replace("@AUDIO_RELAY_PORT@", Integer.toString(UmlNetworkProfile.GUEST_AUDIO_RELAY_PORT))
                .replace("@GPU_RELAY_PORT@", Integer.toString(UmlNetworkProfile.GUEST_GPU_RELAY_PORT));
    }

    private static String loginShellScript(
            String defaultHostname,
            String envPath,
            boolean includeUtf8Locale,
            String execTail) {
        return "#!/bin/sh\n"
                + "export TERM=xterm-256color\n"
                + "export HOME=/root\n"
                + (includeUtf8Locale ? "export LANG=C.UTF-8\n" : "")
                + "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n"
                + "export ENV=" + envPath + "\n"
                + "mkdir -p /root /run 2>/dev/null || :\n"
                + "target_hostname='" + defaultHostname + "'\n"
                + "if [ -r /run/orchestella/hostname ]; then\n"
                + "    runtime_host=$(tr -d '\\r\\n' </run/orchestella/hostname 2>/dev/null || :)\n"
                + "    if [ -n \"$runtime_host\" ]; then\n"
                + "        target_hostname=$runtime_host\n"
                + "    fi\n"
                + "elif [ -r /etc/hostname ]; then\n"
                + "    etc_host=$(tr -d '\\r\\n' </etc/hostname 2>/dev/null || :)\n"
                + "    if [ -n \"$etc_host\" ]; then\n"
                + "        target_hostname=$etc_host\n"
                + "    fi\n"
                + "fi\n"
                + "hostname \"$target_hostname\" 2>/dev/null || :\n"
                + "cd /root 2>/dev/null || :\n"
                + "if [ -r /run/orchestella-winsize ]; then\n"
                + "    read -r _rows _cols </run/orchestella-winsize 2>/dev/null || :\n"
                + "    if [ -n \"${_rows:-}\" ] && [ -n \"${_cols:-}\" ]; then\n"
                + "        stty rows \"$_rows\" cols \"$_cols\" </dev/tty0 2>/dev/null || :\n"
                + "    fi\n"
                + "fi\n"
                + execTail;
    }

    static String persistentLoginShellScript(String defaultHostname) {
        return loginShellScript(
                defaultHostname,
                "/etc/orchestella/ashrc",
                false,
                "exec /bin/sh -i\n");
    }

    static String persistentBridgeAgentScript() {
        return """
                #!/bin/sh
                set -u
                TOKEN_FILE=/run/orchestella/bridge.token
                if [ ! -r "$TOKEN_FILE" ]; then
                    TOKEN_FILE=/etc/orchestella/bridge.token
                fi
                DEV=/dev/ttyS0

                i=0
                while [ ! -e "$DEV" ] && [ "$i" -lt 20 ]; do
                    sleep 0.05 2>/dev/null || sleep 1
                    i=$((i + 1))
                done
                [ -e "$DEV" ] || exit 1

                exec 3<"$DEV" 4>"$DEV" || exit 1
                stty raw -echo -icrnl -onlcr -isig <&3 2>/dev/null || :

                EXPECTED=$(tr -d '\\r\\n' <"$TOKEN_FILE" 2>/dev/null || :)
                [ ${#EXPECTED} -eq 64 ] || exit 1

                is_uint() {
                    case "$1" in
                        ''|*[!0-9]*) return 1 ;;
                        *) return 0 ;;
                    esac
                }

                is_hex64() {
                    [ ${#1} -eq 64 ] || return 1
                    case "$1" in
                        *[!0-9a-f]*) return 1 ;;
                        *) return 0 ;;
                    esac
                }

                authed=0
                while IFS= read -r raw_line <&3; do
                    line=$(printf '%s' "$raw_line" | tr -d '\\r')
                    [ -n "$line" ] || continue
                    case "$line" in
                        ORCHESTELLA/HELLO\\ *|DROIDLAYER/HELLO\\ *|ORCHESTELLA/HELLO|DROIDLAYER/HELLO)
                            set -- $line
                            if [ $# -ne 4 ] || ! is_uint "$2" || ! is_uint "$3" || ! is_hex64 "$4"; then
                                authed=0
                                printf 'ORCHESTELLA/ERROR malformed-handshake\\n' >&4
                                exit 1
                            fi
                            if [ "$2" -gt "$3" ]; then
                                authed=0
                                printf 'ORCHESTELLA/ERROR malformed-handshake\\n' >&4
                                exit 1
                            fi
                            if [ "$4" != "$EXPECTED" ]; then
                                authed=0
                                printf 'ORCHESTELLA/ERROR unauthorized\\n' >&4
                                exit 3
                            fi
                            if [ "$2" -gt 1 ] || [ "$3" -lt 1 ]; then
                                authed=0
                                printf 'ORCHESTELLA/ERROR unsupported-version\\n' >&4
                                exit 2
                            fi
                            authed=1
                            printf 'ORCHESTELLA/READY 1\\n' >&4
                            ;;
                        ORCHESTELLA/PING|DROIDLAYER/PING)
                            if [ "$authed" != 1 ]; then
                                printf 'ORCHESTELLA/ERROR unauthenticated\\n' >&4
                                continue
                            fi
                            printf 'ORCHESTELLA/PONG 1\\n' >&4
                            ;;
                        ORCHESTELLA/RESIZE\\ *|DROIDLAYER/RESIZE\\ *)
                            if [ "$authed" != 1 ]; then
                                printf 'ORCHESTELLA/ERROR unauthenticated\\n' >&4
                                continue
                            fi
                            set -- $line
                            if [ $# -ne 3 ] || ! is_uint "$2" || ! is_uint "$3" || [ "$2" -lt 1 ] || [ "$2" -gt 1000 ] || [ "$3" -lt 1 ] || [ "$3" -gt 1000 ]; then
                                printf 'ORCHESTELLA/ERROR malformed-command\\n' >&4
                                continue
                            fi
                            mkdir -p /run 2>/dev/null || :
                            printf '%s %s\\n' "$3" "$2" >/run/orchestella-winsize 2>/dev/null || :
                            stty rows "$3" cols "$2" </dev/tty0 2>/dev/null || :
                            printf 'ORCHESTELLA/OK resize\\n' >&4
                            ;;
                        "ORCHESTELLA/POWER shutdown"|"ORCHESTELLA/POWER poweroff"|"DROIDLAYER/POWER shutdown"|"DROIDLAYER/POWER poweroff")
                            if [ "$authed" != 1 ]; then
                                printf 'ORCHESTELLA/ERROR unauthenticated\\n' >&4
                                continue
                            fi
                            printf 'ORCHESTELLA/OK power\\n' >&4
                            (sleep 0.05 2>/dev/null || :; sync 2>/dev/null || :; mount -o remount,ro / 2>/dev/null || :; sync 2>/dev/null || :; poweroff -f 2>/dev/null || :) &
                            exit 0
                            ;;
                        *)
                            if [ "$authed" != 1 ]; then
                                printf 'ORCHESTELLA/ERROR unauthenticated\\n' >&4
                            else
                                printf 'ORCHESTELLA/ERROR unsupported-command\\n' >&4
                            fi
                            ;;
                    esac
                done
                """;
    }

    /**
     * Alpine {@code ENV} file. W03-01 moves the body into the authoritative
     * {@code guest-assets/shell} bundle: this is only the POSIX-sh entry point that sources the
     * shared environment and emits the BusyBox-only {@code 133;B} readiness probe.
     */
    static String ashRcScript() {
        return UmlGuestShellAssets.alpineRc();
    }

    public static String debianCredsSetupScript() {
        return """
                #!/bin/sh
                set -u
                BB=/usr/lib/orchestella/busybox
                PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
                export PATH

                "$BB" mkdir -p /run/orchestella /run/orchestella/forward-slots 2>/dev/null || :
                "$BB" chmod 0755 /run/orchestella 2>/dev/null || :
                "$BB" chmod 0700 /run/orchestella/forward-slots 2>/dev/null || :

                creds_dir=""
                gpuhfs_dir=""
                disphfs_dir=""
                for word in $(cat /proc/cmdline 2>/dev/null); do
                    case "$word" in
                        um.creds=*) creds_dir=${word#*=} ;;
                        um.gpuhfs=*) gpuhfs_dir=${word#*=} ;;
                        um.disphfs=*) disphfs_dir=${word#*=} ;;
                    esac
                done
                gpu_creds_installed=0
                if [ -n "$creds_dir" ]; then
                    "$BB" mkdir -p /run/orchestella-creds 2>/dev/null || :
                    if "$BB" mount -t hostfs -o "$creds_dir" none /run/orchestella-creds 2>/dev/null; then
                        if [ -r /run/orchestella-creds/bridge.token ]; then
                            "$BB" cp /run/orchestella-creds/bridge.token /run/orchestella/bridge.token 2>/dev/null || :
                            "$BB" chmod 0600 /run/orchestella/bridge.token 2>/dev/null || :
                        fi
                        if [ -r /run/orchestella-creds/terminal_pty_guest ]; then
                            "$BB" cp /run/orchestella-creds/terminal_pty_guest /run/orchestella/terminal-pty \
                                && "$BB" chmod 0700 /run/orchestella/terminal-pty || :
                        fi
                        if [ -r /run/orchestella-creds/udp_relay_guest ]; then
                            "$BB" cp /run/orchestella-creds/udp_relay_guest /run/orchestella/udp-relay \
                                && "$BB" chmod 0755 /run/orchestella/udp-relay || :
                        fi
                        if [ -r /run/orchestella-creds/network.limits ]; then
                            "$BB" cp /run/orchestella-creds/network.limits /run/orchestella/network.limits 2>/dev/null || :
                            "$BB" chmod 0644 /run/orchestella/network.limits 2>/dev/null || :
                        fi
                        if [ -r /run/orchestella-creds/hostname ]; then
                            "$BB" cp /run/orchestella-creds/hostname /run/orchestella/hostname 2>/dev/null || :
                            "$BB" chmod 0644 /run/orchestella/hostname 2>/dev/null || :
                        fi
                        if [ -r /run/orchestella-creds/gpu.token ]; then
                            "$BB" cp /run/orchestella-creds/gpu.token /run/orchestella/gpu.token 2>/dev/null || :
                            if "$BB" id orchestella >/dev/null 2>&1 || id orchestella >/dev/null 2>&1; then
                                "$BB" chown orchestella:orchestella /run/orchestella/gpu.token 2>/dev/null || chown orchestella:orchestella /run/orchestella/gpu.token 2>/dev/null || :
                            fi
                            "$BB" chmod 0600 /run/orchestella/gpu.token 2>/dev/null || :
                            if [ -r /run/orchestella-creds/gpu.port ]; then
                                "$BB" cp /run/orchestella-creds/gpu.port /run/orchestella/gpu.port 2>/dev/null || :
                                "$BB" chmod 0644 /run/orchestella/gpu.port 2>/dev/null || :
                            fi
                            if [ -r /run/orchestella-creds/gpu.probe.json ]; then
                                "$BB" cp /run/orchestella-creds/gpu.probe.json /run/orchestella/gpu.probe.json 2>/dev/null || :
                                "$BB" chmod 0644 /run/orchestella/gpu.probe.json 2>/dev/null || :
                            fi
                            gpu_creds_installed=1
                        fi
                        if [ -r /run/orchestella-creds/libvulkan_orchestella.so ] && [ -r /run/orchestella-creds/orchestella_icd.json ]; then
                            "$BB" mkdir -p /usr/local/lib/orchestella /etc/orchestella/vulkan 2>/dev/null || :
                            if "$BB" cp /run/orchestella-creds/libvulkan_orchestella.so /usr/local/lib/orchestella/libvulkan_orchestella.so.next 2>/dev/null; then
                                "$BB" chmod 0755 /usr/local/lib/orchestella/libvulkan_orchestella.so.next 2>/dev/null || :
                                "$BB" mv -f /usr/local/lib/orchestella/libvulkan_orchestella.so.next /usr/local/lib/orchestella/libvulkan_orchestella.so 2>/dev/null || :
                            fi
                            if "$BB" cp /run/orchestella-creds/orchestella_icd.json /etc/orchestella/vulkan/orchestella_icd.json.next 2>/dev/null; then
                                "$BB" chmod 0644 /etc/orchestella/vulkan/orchestella_icd.json.next 2>/dev/null || :
                                "$BB" mv -f /etc/orchestella/vulkan/orchestella_icd.json.next /etc/orchestella/vulkan/orchestella_icd.json 2>/dev/null || :
                            fi
                        fi
                        if [ -r /run/orchestella-creds/orchestella-shm-capture ]; then
                            "$BB" mkdir -p /usr/local/lib/orchestella 2>/dev/null || :
                            if "$BB" cp /run/orchestella-creds/orchestella-shm-capture /usr/local/lib/orchestella/orchestella-shm-capture.next 2>/dev/null; then
                                "$BB" chmod 0755 /usr/local/lib/orchestella/orchestella-shm-capture.next 2>/dev/null || :
                                "$BB" mv -f /usr/local/lib/orchestella/orchestella-shm-capture.next /usr/local/lib/orchestella/orchestella-shm-capture 2>/dev/null || :
                            fi
                        fi
                        if [ -r /run/orchestella-creds/wl-vk ]; then
                            "$BB" mkdir -p /run/orchestella/bin &&
                                "$BB" cp /run/orchestella-creds/wl-vk /run/orchestella/bin/wl-vk.next &&
                                "$BB" chmod 0755 /run/orchestella/bin/wl-vk.next &&
                                "$BB" mv -f /run/orchestella/bin/wl-vk.next /run/orchestella/bin/wl-vk || :
                        fi
                        "$BB" umount /run/orchestella-creds 2>/dev/null || :
                    fi
                fi
                if [ "$gpu_creds_installed" -eq 0 ]; then
                    "$BB" rm -f /run/orchestella/gpu.token /run/orchestella/gpu.port /run/orchestella/gpu.probe.json 2>/dev/null || :
                fi
                if [ -n "$gpuhfs_dir" ]; then
                    "$BB" mkdir -p /run/orchestella/gpu-hostfs 2>/dev/null || :
                    if "$BB" mount -t hostfs -o "$gpuhfs_dir" none /run/orchestella/gpu-hostfs 2>/dev/null; then
                        "$BB" chmod 0777 /run/orchestella/gpu-hostfs 2>/dev/null || :
                    fi
                fi
                if [ -n "$disphfs_dir" ]; then
                    "$BB" mkdir -p /run/orchestella/display-hostfs 2>/dev/null || :
                    "$BB" chmod 0700 /run/orchestella/display-hostfs 2>/dev/null || :
                    "$BB" mount -t hostfs -o "$disphfs_dir" none /run/orchestella/display-hostfs 2>/dev/null || :
                fi
                if [ -r /run/orchestella/hostname ]; then
                    target_host=$("$BB" tr -d '\\r\\n' </run/orchestella/hostname 2>/dev/null || :)
                    if [ -n "$target_host" ]; then
                        "$BB" hostname "$target_host" 2>/dev/null || :
                    fi
                fi
                exit 0
                """;
    }

    static String debianGuestAgentLauncherScript() {
        return debianGuestAgentLauncherScript(false);
    }

    private static final String READ_CONSOLE_USER = """
            IFS= read -r account < /etc/orchestella/instance-user || exit 1
            case "$account" in [a-z_]* ) ;; *) exit 1 ;; esac
            case "$account" in *[!a-z0-9_-]*) exit 1 ;; esac
            uid=$(id -u "$account") || exit 1
            [ "$uid" -gt 0 ] || exit 1
            """;

    static String debianGuestAgentLauncherScript(boolean userConsole) {
        // Open the private serial device as root, then drop the helper's real/effective IDs and
        // supplementary groups before it can fork a PTY. Failure must not start a root fallback.
        String secondary = userConsole ? """
                if [ -x /run/orchestella/terminal-pty ] && [ -c /dev/ttyS1 ]; then
                    (
                """ + READ_CONSOLE_USER + """
                        gid=$(id -g "$account") || exit 1
                        [ "$gid" -gt 0 ] || exit 1
                        "$BB" chmod 0600 /dev/ttyS1 || exit 1
                        "$BB" chown "0:$gid" /run/orchestella/terminal-pty || exit 1
                        "$BB" chmod 0750 /run/orchestella/terminal-pty || exit 1
                        exec /usr/bin/setpriv --reuid="$uid" --regid="$gid" --init-groups \
                            /run/orchestella/terminal-pty 0<>/dev/ttyS1 1>&0
                    ) 2>/dev/null &
                fi
                """ : """
                if [ -x /run/orchestella/terminal-pty ] && [ -c /dev/ttyS1 ]; then
                    ("$BB" chmod 0600 /dev/ttyS1 && exec /run/orchestella/terminal-pty 0<>/dev/ttyS1 1>&0) 2>/dev/null &
                fi
                """;
        return """
                #!/bin/sh
                set -u
                BB=/usr/lib/orchestella/busybox
                TOKEN_FILE=/run/orchestella/bridge.token
                if [ ! -r "$TOKEN_FILE" ]; then
                    TOKEN_FILE=/etc/orchestella/bridge.token
                fi
                DEV=/dev/ttyS0

                i=0
                while [ ! -e "$DEV" ] && [ "$i" -lt 40 ]; do
                    "$BB" sleep 0.05 2>/dev/null || "$BB" sleep 1
                    i=$((i + 1))
                done
                [ -e "$DEV" ] || exit 1

                exec <"$DEV" >"$DEV" || exit 1
                "$BB" stty raw -echo -icrnl -onlcr -isig <"$DEV" 2>/dev/null || :
                """ + secondary + """
                exec /usr/bin/orchestella-guest-agent --token-file "$TOKEN_FILE" --terminal-device /dev/tty0
                """;
    }

    static String debianUmlNetworkScript() {
        return String.format(Locale.ROOT, """
                #!/bin/sh
                set -u
                BB=/usr/lib/orchestella/busybox
                "$BB" ip link set lo up 2>/dev/null || :
                "$BB" ip link set vec0 up 2>/dev/null || :
                if ! "$BB" ip addr show dev vec0 2>/dev/null | "$BB" grep -q '%s/%d'; then
                    "$BB" ip addr add %s/%d dev vec0 2>/dev/null || :
                fi
                if ! "$BB" ip route show default 2>/dev/null | "$BB" grep -q 'via %s'; then
                    "$BB" ip route add default via %s dev vec0 2>/dev/null || :
                fi
                "$BB" mkdir -p /run/orchestella /run/orchestella/forward-slots /run/systemd/resolve
                "$BB" chmod 0755 /run/systemd /run/systemd/resolve 2>/dev/null || :
                printf 'nameserver %s\\noptions timeout:3 attempts:4\\n' > /run/systemd/resolve/orchestella-resolv.conf
                "$BB" chmod 0644 /run/systemd/resolve/orchestella-resolv.conf 2>/dev/null || :
                "$BB" cp /run/systemd/resolve/orchestella-resolv.conf /run/systemd/resolve/stub-resolv.conf 2>/dev/null || :
                "$BB" cp /run/systemd/resolve/orchestella-resolv.conf /run/orchestella/resolv.conf 2>/dev/null || :
                if [ -L /etc/resolv.conf ]; then
                    if [ "$("$BB" readlink /etc/resolv.conf 2>/dev/null || :)" != "/run/systemd/resolve/orchestella-resolv.conf" ]; then
                        "$BB" rm -f /etc/resolv.conf
                        "$BB" ln -sf /run/systemd/resolve/orchestella-resolv.conf /etc/resolv.conf 2>/dev/null || "$BB" cp /run/systemd/resolve/orchestella-resolv.conf /etc/resolv.conf
                    fi
                elif [ ! -e /etc/resolv.conf ]; then
                    "$BB" ln -sf /run/systemd/resolve/orchestella-resolv.conf /etc/resolv.conf 2>/dev/null || "$BB" cp /run/systemd/resolve/orchestella-resolv.conf /etc/resolv.conf
                elif [ -f /etc/resolv.conf ]; then
                    if ! "$BB" mount -o bind /run/systemd/resolve/orchestella-resolv.conf /etc/resolv.conf 2>/dev/null; then
                        "$BB" cp /run/systemd/resolve/orchestella-resolv.conf /etc/resolv.conf
                    fi
                fi
                exec "$BB" nc -ll -p %d -e /etc/orchestella/forward-connection.sh
                """,
                        UmlNetworkProfile.GUEST_ADDRESS, UmlNetworkProfile.PREFIX_LENGTH,
                        UmlNetworkProfile.GUEST_ADDRESS, UmlNetworkProfile.PREFIX_LENGTH,
                        UmlNetworkProfile.GUEST_GATEWAY, UmlNetworkProfile.GUEST_GATEWAY,
                        UmlNetworkProfile.GUEST_DNS,
                        UmlNetworkProfile.GUEST_RELAY_PORT);
    }

    static String debianVec0NetworkdConfig() {
        return String.format(Locale.ROOT, """
                [Match]
                Name=vec0

                [Network]
                Address=%s/%d
                Gateway=%s
                DNS=%s
                """,
                        UmlNetworkProfile.GUEST_ADDRESS,
                        UmlNetworkProfile.PREFIX_LENGTH,
                        UmlNetworkProfile.GUEST_GATEWAY,
                        UmlNetworkProfile.GUEST_DNS);
    }

    static String debianLoginShellScript(String defaultHostname) {
        return debianLoginShellScript(defaultHostname, false);
    }

    static String debianLoginShellScript(String defaultHostname, boolean loginAsUser) {
        return loginShellScript(
                defaultHostname,
                "/etc/profile.d/20-orchestella-terminal-integration.sh",
                true,
                loginAsUser ? READ_CONSOLE_USER + "exec /usr/bin/su - \"$account\"\n"
                        : "if [ -x /bin/bash ]; then\n"
                        + "    exec /bin/bash -il\n"
                        + "fi\n"
                        + "exec /bin/sh -i\n");
    }

    /** The bundled PTY resets HOME/USER to root after fork. Fix its login environment before
     * profile hooks run. The actual UID has already been changed by setpriv in the agent launcher. */
    static String userPtyProfile() {
        return """
                if [ "${HOME:-}" = /root ] && [ "$(id -u)" -gt 0 ]; then
                    USER=$(id -un) || exit 1
                    LOGNAME=$USER
                    HOME=/home/$USER
                    export USER LOGNAME HOME
                    cd "$HOME" || exit 1
                fi
                """;
    }

    /**
     * {@code /etc/profile.d/20-orchestella-terminal-integration.sh} for native-systemd
     * distributions. Before W03-01 this text block carried its own readiness/prompt stub; it is now
     * a thin loader for the single authoritative bundle, which is what actually emits
     * {@code 133;A/B/C/D} plus the {@code 133;O} systemd-ready probe.
     */
    static String debianTerminalIntegrationScript() {
        return UmlGuestShellAssets.profileLoader();
    }

    static String debianCredsUnit() {
        return """
                [Unit]
                Description=Orchestella UML Per-Generation Credentials Loader
                DefaultDependencies=no
                Before=orchestella-guest-agent.service orchestella-uml-network.service orchestella-console.service sysinit.target
                Conflicts=shutdown.target

                [Service]
                Type=oneshot
                RemainAfterExit=yes
                ExecStart=/usr/lib/orchestella/setup-creds.sh
                ExecStop=-/usr/lib/orchestella/busybox umount /run/orchestella/display-hostfs

                [Install]
                WantedBy=multi-user.target
                """;
    }

    static String debianGuestAgentUnit() {
        return """
                [Unit]
                Description=Orchestella UML Guest Control Agent
                DefaultDependencies=no
                Requires=orchestella-uml-creds.service
                After=orchestella-uml-creds.service
                Before=sysinit.target multi-user.target
                Conflicts=shutdown.target

                [Service]
                Type=simple
                ExecStart=/usr/lib/orchestella/guest-agent-launcher.sh
                Restart=on-failure
                RestartSec=1
                TimeoutStopSec=3

                [Install]
                WantedBy=multi-user.target
                """;
    }

    static String debianUmlNetworkUnit(String distroId, String version) {
        // Fedora 45 can reach basic.target after all three passt attempts have expired.
        String early = "fedora".equals(distroId) && "45".equals(version) ? """
                DefaultDependencies=no
                Conflicts=shutdown.target
                Before=shutdown.target
                """ : "";
        return """
                [Unit]
                Description=Orchestella UML Passt Network and Forwarder
                Requires=orchestella-uml-creds.service
                After=orchestella-uml-creds.service network-pre.target
                """ + early + """

                [Service]
                Type=simple
                ExecStart=/usr/lib/orchestella/uml-network.sh
                Restart=on-failure
                RestartSec=1
                TimeoutStopSec=3

                [Install]
                WantedBy=multi-user.target
                """;
    }

    static String debianConsoleUnit() {
        return """
                [Unit]
                Description=Orchestella Interactive Shell on tty0
                Requires=orchestella-uml-creds.service
                After=orchestella-uml-creds.service systemd-user-sessions.service
                Conflicts=getty@tty1.service console-getty.service shutdown.target

                [Service]
                Type=idle
                ExecStart=/etc/orchestella/login-shell.sh
                StandardInput=tty
                StandardOutput=tty
                StandardError=tty
                TTYPath=/dev/tty0
                TTYReset=no
                TTYVHangup=yes
                SendSIGHUP=yes
                KillMode=mixed
                TimeoutStopSec=3
                Restart=always
                RestartSec=1
                Environment=TERM=xterm-256color
                Environment=HOME=/root

                [Install]
                WantedBy=multi-user.target
                """;
    }

    /**
     * Multi-user readiness oneshot unit shared by native-systemd UML distributions (Debian now,
     * Ubuntu in W02·05). Publishes both {@code /run/orchestella/systemd-ready} and the persistent
     * {@code /var/lib/orchestella/provision/state} marker with {@code runtime=uml}.
     */
    static String nativeSystemdReadyUnit() {
        return """
                [Unit]
                Description=Orchestella Systemd Multi-User Readiness Marker
                Requires=orchestella-uml-creds.service orchestella-guest-agent.service
                After=orchestella-uml-creds.service orchestella-guest-agent.service systemd-user-sessions.service

                [Service]
                Type=oneshot
                RemainAfterExit=yes
                ExecStart=/usr/lib/orchestella/busybox sh -c 'mkdir -p /run/orchestella /var/lib/orchestella/provision && printf "version=2\\nstatus=ready\\nruntime=uml\\n" > /var/lib/orchestella/provision/state.tmp && chmod 0644 /var/lib/orchestella/provision/state.tmp && mv /var/lib/orchestella/provision/state.tmp /var/lib/orchestella/provision/state && printf "SYSTEMD_READY\\n" > /run/orchestella/systemd-ready && printf "\\nORCHESTELLA_SYSTEMD_READY target=multi-user.target pid1=%s\\n" "$(cat /proc/1/comm 2>/dev/null || printf unknown)" > /dev/kmsg 2>/dev/null || :'

                [Install]
                WantedBy=multi-user.target
                """;
    }

    static String debianSystemdReadyUnit() {
        return nativeSystemdReadyUnit();
    }
}
