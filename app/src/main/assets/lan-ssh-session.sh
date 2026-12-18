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
[ "$#" = 5 ] || refuse request
account=$1
key=$2
address=$3
port=$4
marker=$5
case "$account" in ''|root|[!a-z_]*|*[!a-z0-9_-]*) refuse account ;; esac
case "$key" in ''|*[!0-9A-Za-z+/]*) refuse key ;; esac
case "$address" in 127.0.0.1|192.168.127.15) ;; *) refuse address ;; esac
case "$port" in ''|*[!0-9]*) refuse port ;; esac
case "$marker" in ''|*[!0-9a-f]*) refuse request ;; esac
[ "$port" -ge 20000 ] && [ "$port" -le 59999 ] || refuse port
[ "${#key}" = 68 ] && [ "${#marker}" = 32 ] || refuse request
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
host=/etc/ssh/ssh_host_ed25519_key
[ -f "$host" ] || refuse hostkey
fp=$(ssh-keygen -y -P '' -f "$host" | ssh-keygen -l -E sha256 -f - | awk 'NR==1 {print $2}')
case "$fp" in SHA256:*) ;; *) refuse hostkey ;; esac
dir=$(mktemp -d /run/orch-ssh.XXXXXXXX) || refuse service
child=
cleanup() {
    trap - EXIT
    trap '' HUP INT TERM
    # Revoke first, even if a hangup reaches sshd and triggers a reload.
    rm -f "$dir/key" "$dir/config"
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
cat > "$dir/config" <<CONFIG
AddressFamily inet
Port $port
ListenAddress $address:$port
HostKey $host
PidFile $dir/pid
VersionAddendum orch-$marker
AllowUsers $account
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
DisableForwarding yes
X11Forwarding no
PermitTunnel no
LoginGraceTime 30
MaxAuthTries 3
MaxStartups 6
MaxSessions 6
ClientAliveInterval 20
ClientAliveCountMax 3
Subsystem sftp internal-sftp
CONFIG
"$sshd" -t -f "$dir/config" || refuse config
"$sshd" -D -e -f "$dir/config" </dev/null &
child=$!
# Only advertise to Android. Android independently checks the live version
# marker before binding and on every new connection, never falls back to :22.
printf '\nORCHSSH:HOST:%s\n' "$fp"
wait "$child" || :
child=
refuse stopped
