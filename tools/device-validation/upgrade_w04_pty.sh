#!/bin/sh
# Run in a stopped-workload W04 Debian QA guest as guest root, then reboot it.
# The two hashes cover the original launcher and debianGuestAgentLauncherScript().
# Never rewrite a custom launcher or touch users, host keys or sshd settings.
set -eu
file=/usr/lib/orchestella/guest-agent-launcher.sh
old=b6ab2705ae089e7c741910d71ec1b54588647a8f8b4beca11c49bafc93ca4d6c
new=05b49dcdbd9ea6981ecb668b405cec20c4aef73f8c6795dfff121df612a00274
test "$(id -u)" = 0
test -f "$file" && test ! -L "$file"
test -x /run/orchestella/terminal-pty && test -c /dev/ttyS1
digest() { sha256sum "$1" | cut -d ' ' -f1; }
case "$(digest "$file")" in
    "$new") echo "Launcher already current"; exit 0 ;;
    "$old") ;;
    *) echo "Unrecognized launcher, leaving it untouched" >&2; exit 1 ;;
esac
umask 077
stage=$(mktemp "$file.XXXXXX")
trap 'rm -f "$stage"' EXIT
sed '/^exec \/usr\/bin\/orchestella-guest-agent /,$d' "$file" > "$stage"
cat >> "$stage" <<'EOF'
if [ -x /run/orchestella/terminal-pty ] && [ -c /dev/ttyS1 ]; then
    ("$BB" chmod 0600 /dev/ttyS1 && exec /run/orchestella/terminal-pty 0<>/dev/ttyS1 1>&0) 2>/dev/null &
fi
EOF
tail -n 1 "$file" >> "$stage"
test "$(digest "$stage")" = "$new"
chmod 0755 "$stage"
test "$(digest "$file")" = "$old"
mv -f "$stage" "$file"
echo "Launcher updated. Restart the instance."
