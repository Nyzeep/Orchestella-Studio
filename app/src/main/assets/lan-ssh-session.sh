# Transient, guest-only OpenSSH. Delivered to a dedicated PTY after an explicit
# confirmation. Never edit the instance's normal sshd, users or authorized_keys.
set -eu
umask 077
PATH=/usr/sbin:/usr/bin:/sbin:/bin
LC_ALL=C
export PATH LC_ALL
refuse() {
    printf '\nORCHSSH:ERROR:%s\n' "$1"
    exit 1
}
[ "$#" = 5 ] || [ "$#" = 6 ] || [ "$#" = 7 ] || [ "$#" = 8 ] || refuse request
account=$1
key=$2
address=$3
port=$4
marker=$5
allow_fwd=no
permit_open=
idle_sec=600
if [ "$#" = 6 ]; then
    idle_sec=$6
elif [ "$#" = 7 ]; then
    allow_fwd=$6
    permit_open=$7
elif [ "$#" = 8 ]; then
    allow_fwd=$6
    permit_open=$7
    idle_sec=$8
fi
# ORCHSSH_STAGE
case "$account" in ''|root|[!a-z_]*|*[!a-z0-9_-]*) refuse account ;; esac
case "$key" in ''|*[!0-9A-Za-z+/]*) refuse key ;; esac
case "$address" in 127.0.0.1|192.168.127.15) ;; *) refuse address ;; esac
case "$port" in ''|*[!0-9]*) refuse port ;; esac
case "$marker" in ''|*[!0-9a-f]*) refuse request ;; esac
case "$allow_fwd" in yes|no) ;; *) refuse request ;; esac
case "$idle_sec" in ''|0*|*[!0-9]*) refuse request ;; esac
[ "$port" -ge 20000 ] && [ "$port" -le 59999 ] || refuse port
[ "${#key}" = 68 ] && [ "${#marker}" = 32 ] || refuse request
[ "$idle_sec" -ge 60 ] && [ "$idle_sec" -le 3600 ] || refuse request
permit_lines=
if [ "$allow_fwd" = yes ]; then
    [ -n "$permit_open" ] || refuse request
    old_ifs=$IFS
    IFS=,
    set -f
    count=0
    for target in $permit_open; do
        count=$((count + 1))
        [ "$count" -le 16 ] || { IFS=$old_ifs; set +f; refuse request; }
        case "$target" in
            127.0.0.1:[0-9]*)
                tport=${target#127.0.0.1:}
                case "$tport" in ''|*[!0-9]*) IFS=$old_ifs; set +f; refuse request ;; esac
                [ "$tport" -ge 1 ] && [ "$tport" -le 65535 ] || { IFS=$old_ifs; set +f; refuse request; }
                [ "$tport" -ne 3632 ] && [ "$tport" -ne 3633 ] || { IFS=$old_ifs; set +f; refuse request; }
                permit_lines="${permit_lines}PermitOpen 127.0.0.1:${tport}
"
                ;;
            *)
                IFS=$old_ifs
                set +f
                refuse request
                ;;
        esac
    done
    IFS=$old_ifs
    set +f
    [ "$count" -ge 1 ] || refuse request
fi
# ORCHSSH_STAGE
[ "$(id -u)" = 0 ] || refuse service
sshd=$(command -v sshd) || refuse server
command -v ssh-keygen >/dev/null || refuse service
# No root aliases, service accounts, locked accounts, or passwordless sudo grants.
uid=$(id -u "$account") || refuse account
[ "$uid" -ge 1000 ] && [ "$uid" -lt 65534 ] || refuse account
awk -F: -v u="$account" '$1==u && $2 !~ /^([!*]|$)/ {ok=1} END{exit !ok}' /etc/shadow || refuse locked
managed=/etc/sudoers.d/99-orchestella-user
if [ -f "$managed" ] && awk -v u="$account" '$1==u && /NOPASSWD/ {found=1} END{exit !found}' "$managed"; then
    refuse privileged
fi
if command -v sudo >/dev/null; then
    if policy=$(sudo -n -l -U "$account" 2>&1); then
        case "$policy" in *NOPASSWD*|*'!authenticate'*) refuse privileged ;; esac
    else
        case "$policy" in *'is not allowed to run sudo'*|*'may not run sudo'*) ;; *) refuse policy ;; esac
    fi
    unset policy
fi
# ORCHSSH_STAGE
# Docker's system socket grants guest administrator privileges even without
# sudo. Check as the target identity, including supplementary groups and ACLs.
# A permission test never connects to or socket-activates the daemon.
groups=$(id -Gn "$account") || refuse docker
case " $groups " in *" docker "*) refuse docker ;; esac
for endpoint in /run/docker.sock /var/run/docker.sock; do
    [ -S "$endpoint" ] || continue
    gid=$(id -g "$account") || refuse docker
    setpriv --reuid="$account" --regid="$gid" --init-groups --no-new-privs \
        /usr/bin/test ! -w "$endpoint" >/dev/null 2>&1 || refuse docker
done
# ORCHSSH_STAGE
host=/etc/ssh/ssh_host_ed25519_key
[ -f "$host" ] || refuse hostkey
fp=$(ssh-keygen -y -P '' -f "$host" | ssh-keygen -l -E sha256 -f - | awk 'NR==1 {print $2}')
case "$fp" in SHA256:*) ;; *) refuse hostkey ;; esac
dir=$(mktemp -d /run/orch-ssh.XXXXXXXX) || refuse service
child=
cleanup() {
    trap - EXIT
    trap - CHLD
    trap '' HUP INT TERM
    # Revoke first, even if a hangup reaches sshd and triggers a reload.
    rm -f "$dir/key" "$dir/config" "$dir/config.probe" "$dir/config.compat"
    if [ -n "$child" ] && [ -r "/proc/$child/status" ] &&
        awk -v p="$$" '$1=="PPid:" && $2==p {ok=1} END{exit !ok}' "/proc/$child/status"; then
        kill -TERM "$child" 2>/dev/null || :
        wait "$child" 2>/dev/null || :
    fi
    rm -f "$dir/pid"
    rmdir "$dir" 2>/dev/null || :
}
trap cleanup EXIT
trap 'exit 0' HUP INT TERM
printf 'ssh-ed25519 %s\n' "$key" > "$dir/key"
# OpenSSH reads this file as the login user. Parent remains root-owned.
chmod 0644 "$dir/key"
chmod 0711 "$dir"
ssh-keygen -l -f "$dir/key" >/dev/null || refuse key
# ORCHSSH_STAGE
cat > "$dir/config" <<CONFIG
AddressFamily inet
Port $port
ListenAddress $address:$port
HostKey $host
PidFile $dir/pid
VersionAddendum orch-$marker
AllowUsers $account
DenyGroups docker
AllowStreamLocalForwarding no
StrictModes yes
PermitRootLogin no
PermitEmptyPasswords no
UsePAM no
PasswordAuthentication no
ChallengeResponseAuthentication no
PubkeyAuthentication yes
AuthenticationMethods publickey
AuthorizedKeysFile $dir/key
PermitUserEnvironment no
PermitUserRC no
AllowAgentForwarding no
GatewayPorts no
X11Forwarding no
PermitTunnel no
LoginGraceTime 30
MaxAuthTries 3
MaxStartups 16:30:32
MaxSessions 16
ClientAliveInterval 20
ClientAliveCountMax 3
Subsystem sftp internal-sftp
CONFIG
if [ "$allow_fwd" = yes ]; then
    printf 'AllowTcpForwarding local\n%s' "$permit_lines" >> "$dir/config"
else
    cat >> "$dir/config" <<'CONFIG'
DisableForwarding yes
CONFIG
fi
if [ -L /run/sshd ]; then
    refuse service
fi
if [ ! -d /run/sshd ]; then
    mkdir -p /run/sshd || refuse service
    chmod 0755 /run/sshd || refuse service
fi
# ORCHSSH_STAGE
cp "$dir/config" "$dir/config.probe"
printf 'ChannelTimeout *=%s\nUnusedConnectionTimeout %s\n' "$idle_sec" "$idle_sec" >> "$dir/config.probe"
if "$sshd" -t -f "$dir/config.probe" >/dev/null 2>&1; then
    mv "$dir/config.probe" "$dir/config"
else
    rm -f "$dir/config.probe"
    # Older OpenSSH (< 9.2) lacks ChannelTimeout/UnusedConnectionTimeout: disable periodic
    # ClientAlive probes so Android's relay idle reaper enforces idle_sec cleanly.
    awk '!/^ClientAliveInterval / && !/^ClientAliveCountMax /' "$dir/config" > "$dir/config.compat"
    printf 'ClientAliveInterval 0\nTCPKeepAlive yes\n' >> "$dir/config.compat"
    mv "$dir/config.compat" "$dir/config"
fi
"$sshd" -t -f "$dir/config" || refuse config
# ORCHSSH_STAGE
supervise() {
    # The shell is fed through a private PTY. Some UML kernels leave a
    # foreground wait running on Ctrl-C and hangup. Use a line-oriented stop
    # request and never execute the contents of a control line.
    if [ -t 0 ]; then
        # The Android watchdog renews every 2 s. Revoke locally after 15 s
        # of silence even when both the final frame and PTY hangup are lost.
        # These settings only affect the private control PTY.
        stty -echo -icanon min 0 time 150 || refuse service
        trap 'exit 1' CHLD
    fi
    "$sshd" -D -e -f "$dir/config" </dev/null &
    child=$!
    printf '\nORCHSSH:HOST:%s\n' "$fp"
    if [ -t 0 ]; then
        while IFS= read -r control; do
            case "$control" in
                ''|ORCHSSH:ALIVE) continue ;;
                ORCHSSH:STOP) exit 0 ;;
                *) exit 1 ;;
            esac
        done
        exit 1
    fi
    wait "$child" || :
    child=
    refuse stopped
}
supervise
