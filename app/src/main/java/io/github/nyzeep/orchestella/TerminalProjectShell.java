package io.github.nyzeep.orchestella;

/** Debian minimal fallback. The loader accepts only this build's fixed program.
 * No project bytes are sent until exec has replaced the bootstrap shell. */
final class TerminalProjectShell {
    private TerminalProjectShell() {}

    static final String LOADER = """
            load() {
                for tool in base64 sha256sum dd; do
                    command -v "$tool" >/dev/null || { echo OE_PROJECT:ETOOLS; exit 1; }
                done
                echo OE_PROJECT:LOAD
                exec 3>&1
                script=$(
                    pos=0
                    while [ "$pos" -lt %LENGTH% ]; do
                        if [ "$pos" -gt 0 ]; then echo "OE_PROJECT:PART $pos" >&3 || exit 1; fi
                        width=$((%LENGTH%-pos))
                        if [ "$width" -gt %UPLOAD% ]; then width=%UPLOAD%; fi
                        dd bs="$width" iflag=fullblock count=1 status=none || exit 1
                        pos=$((pos+width))
                    done | base64 -d
                ) || exit 1
                exec 3>&-
                hash=$(printf %s "$script" | sha256sum) || exit 1
                [ "${hash%% *}" = %SUM% ] || exit 1
                exec /bin/sh -c "$script" sh "$1"
            }
            load "$1"; exit 1
            """;

    static final String PROGRAM = TerminalProjectProtocol.limits("""
            set -fuC
            set +m
            umask 077
            exec 5>&1
            reply() { printf 'OE_PROJECT:%s\\n' "$1" >&5; }
            fail() {
                # The host releases this PTY as soon as it sees a terminal error.
                if [ -n "${tid:-}" ]; then trap - 0; clean; fi
                reply "E$1"
                exit 1
            }
            for cmd in base64 sha256sum stat id mktemp mkdir mv rm find sort head dd od wc; do
                command -v "$cmd" >/dev/null || fail TOOLS
            done
            who=$(id -u) || fail TOOLS
            safe() {
                [ ! -L "$1" ] && [ -d "$1" ] || return 1
                case "$(stat -c %u:%a -- "$1")" in
                    0:[57][0145][0145]|"$who":[57][0145][0145]) return 0;;
                    *) return 1;;
                esac
            }
            valid() {
                # LC_ALL=C keeps byte lengths and packet order stable. Use UTF-8
                # only for the character test, without changing the path bytes.
                [ "${#1}" -le %LEAF% ] || return 1
                case "$1" in
                    ''|*..*|*.|*[[:cntrl:][:space:]]*) return 1;;
                    [!A-Za-z0-9]*|*[!A-Za-z0-9_.-]*)
                        command -v grep >/dev/null || fail TOOLS
                        printf '%s\\n' "$1" | LC_ALL=C.UTF-8 grep -aPqx '[\\p{L}\\p{Nd}][\\p{L}\\p{Nd}\\p{M}_.-]*';;
                    *) return 0;;
                esac
            }
            path_ok() {
                case "$1" in ''|/*|*/|*//*) return 1;; esac
                IFS=/; set -- $1; IFS=' '
                [ "$#" -le %DEPTH% ] || return 1
                for part do
                    case "$part" in .gitignore|.editorconfig) ;; *) valid "$part" || return 1;; esac
                done
            }
            hash() {
                sum=$(sha256sum <"$1") || exit 1
                printf %s "${sum%% *}"
            }
            identity() { stat -c %d:%i -- "$1"; }
            stamp() { stat -c %d:%i:%u:%a:%y:%z -- "$1"; }
            here() {
                safe "$mount" && safe "$mount/exchange" &&
                    [ "$(identity "$mount")" = "$mnt" ] &&
                    [ "$(identity "$mount/exchange")" = "$base" ] || fail BASE
            }
            root_list() {
                # Keep raw filenames out of shell variables. A slash cannot be
                # a leaf, so it authenticates completion of find, even on EOF.
                { find -P . -mindepth 1 -maxdepth 1 -printf '%f\\000' && printf /; } |
                    head -c 65538 >"$work/names" || fail IO
                roots_size=$(stat -c %s "$work/names") || fail IO
                [ "$roots_size" -le 65537 ] || fail SIZE
                roots_sum=$(hash "$work/names") || fail IO
            }
            slot() {
                here
                matches=$({ LC_ALL=C.UTF-8 find -P . -mindepth 1 -maxdepth 1 -iname "$name" -printf x && printf /; } |
                    head -c 3) || fail IO
                if [ "$op" = PUT ]; then
                    [ "$matches" = / ] || fail EXISTS
                else
                    [ -e "./$name" ] || fail MISSING
                    [ "$matches" = x/ ] && safe "./$name" || fail UNSAFE
                fi
                if [ -n "${approved:-}" ]; then
                    root_list
                    [ "$approved" = "$roots_sum" ] || fail VERIFY
                    rm -- "$work/names" || fail IO
                fi
            }
            clean() (
                cd -P /proc/self/fd/7 || exit 1
                [ "$(identity "$tmp")" = "$tid" ] && safe "$tmp" || exit 1
                if [ -d "$tmp/tree" ]; then
                    [ "$(identity "$tmp/tree")" = "${tree:-}" ] || exit 1
                fi
                find -P "$tmp" -xdev -depth -delete
            )

            # Find never descends into links. Reject non-record characters before printing
            # names. END distinguishes a complete traversal from truncation or a read error.
            list() {
                { find -P . -xdev -mindepth 1 -maxdepth $((%DEPTH%+1)) \\
                    -name '*[[:space:][:cntrl:]]*' -printf '!\\n' -quit -o \\
                    -printf '%P %y %D %i %m %U %n %s %T@ %C@ %d\\n' && printf '/\\n'; } |
                    head -c $(((%MAX_PATH%+256)*%COUNT%+2)) >"$1" || fail IO
            }
            # Two signed network-order i32s. printf emits the NULs directly to the file.
            header() {
                n=$1; b=$2
                escapes=$(printf '\\\\0%03o\\\\0%03o\\\\0%03o\\\\0%03o\\\\0%03o\\\\0%03o\\\\0%03o\\\\0%03o' \\
                    0 0 "$((n / 256))" "$((n % 256))" "$((b >> 24 & 255))" \\
                    "$((b >> 16 & 255))" "$((b >> 8 & 255))" "$((b & 255))") || fail IO
                printf '%b%s' "$escapes" "$path" || fail IO
            }
            # Each operation uses a pinned cwd and a single leaf. Check every component
            # on the way down and the physical destination before touching file bytes.
            enter_parent() {
                leaf=${path##*/}
                rest=$path
                while [ "${rest#*/}" != "$rest" ]; do
                    part=${rest%%/*}
                    [ ! -L "$part" ] && cd -P "$part" || return 1
                    rest=${rest#*/}
                done
                [ "$(pwd -P)/$leaf" = "$root/$path" ]
            }
            read_file() (
                enter_parent && [ ! -L "$leaf" ] && [ -f "$leaf" ] &&
                    [ "$(stat -c %d:%i:%h -- "$leaf")" = "$dev:$ino:1" ] || exit 1
                exec dd if="$leaf" iflag=nofollow,nonblock,count_bytes bs=65536 count="$((size+1))" status=none
            )
            snapshot() (
                safe "$1" || fail UNSAFE
                initial=$(stamp "$1") || fail IO
                cd -P "$1" && [ "$(stamp .)" = "$initial" ] || fail VERIFY
                root=$(pwd -P) || fail IO
                list "$work/list$2"
                sort -k1,1 "$work/list$2" >"$work/sorted$2" || fail IO
                sort -fu -k1,1 "$work/list$2" >"$work/unique$2" || fail IO
                [ "$(wc -l <"$work/sorted$2")" = "$(wc -l <"$work/unique$2")" ] || fail UNSAFE
                count=0 total=0 length=0 end=0
                while read -r path kind dev ino mode uid links size mtime ctime depth; do
                    if [ "$path" = / ]; then end=1; continue; fi
                    count=$((count + 1))
                    [ "$count" -le %COUNT% ] || fail SIZE
                    path_ok "$path" && [ "$dev" = "${base%:*}" ] || fail UNSAFE
                    length=$((length + 8 + ${#path}))
                    case "$kind" in
                        d)
                            case "$uid:$mode" in
                                0:[57][0145][0145]|"$who":[57][0145][0145]) ;;
                                *) fail UNSAFE;;
                            esac
                            header "${#path}" -1;;
                        f)
                            [ "$links" = 1 ] || fail UNSAFE
                            total=$((total + size))
                            [ "$size" -le %EACH% ] && [ "$total" -le %TOTAL% ] || fail SIZE
                            header "${#path}" "$size"
                            read_file || fail VERIFY
                            length=$((length + size));;
                        *) fail UNSAFE;;
                    esac
                done <"$work/sorted$2" >"$work/data$2" || fail IO
                [ "$end" = 1 ] && [ "$(stat -c %s "$work/data$2")" = "$length" ] || fail VERIFY
                list "$work/after$2"
                before=$(hash "$work/list$2") && after=$(hash "$work/after$2") &&
                    [ "$before" = "$after" ] &&
                    [ "$(stamp .)" = "$initial" ] || fail VERIFY
                printf '%s\\n' "$initial" >"$work/root$2" || fail IO
            )
            check_tree() {
                # The caller has hashed and released data1 before the second snapshot.
                snapshot "$1" 2 || exit 1
                [ "$(hash "$work/data2")" = "$2" ] || fail VERIFY
                for key in root sorted; do
                    first=$(hash "$work/${key}1") && second=$(hash "$work/${key}2") &&
                        [ "$first" = "$second" ] || fail VERIFY
                done
            }
            receive() {
                case "$size" in ''|*[!0-9]*|0?*) fail SIZE;; esac
                [ "${#size}" -le 7 ] && [ "$size" -le %MAX_PACKET% ] || fail SIZE
                pos=0
                # Never put binary data in a shell variable. A PTY may return short
                # reads, so accumulate exactly one window before granting more credit.
                while [ "$pos" -lt "$size" ]; do
                    width=$((size-pos))
                    if [ "$width" -gt %UPLOAD% ]; then width=%UPLOAD%; fi
                    reply "NEXT $pos" || exit 1
                    dd bs="$width" count=1 iflag=fullblock status=none || fail IO
                    pos=$((pos+width))
                done >"$work/packet" || fail IO
                [ "$(stat -c %s "$work/packet")" = "$size" ] &&
                    [ "$(hash "$work/packet")" = "$expected" ] || fail VERIFY
            }
            create_entry() (
                enter_parent || exit 1
                if [ "$1" = 4294967295 ]; then
                    exec mkdir -- "$leaf"
                fi
                exec dd if="$work/packet" iflag=skip_bytes,count_bytes skip="$pos" count="$1" \\
                    bs=65536 of="$leaf" oflag=nofollow conv=excl status=none
            )
            unpack() (
                cd -P "$work/tree" && [ "$(identity .)" = "$tree" ] || fail VERIFY
                root=$(pwd -P) || fail IO
                pos=0 count=0 total=0
                while [ "$pos" -lt "$size" ]; do
                    count=$((count + 1))
                    [ "$count" -le %COUNT% ] || fail SIZE
                    words=$(od --endian=big -An -tu4 -j "$pos" -N 8 "$work/packet") || fail VERIFY
                    set -- $words
                    [ "$#" -eq 2 ] && [ "$1" -ge 1 ] && [ "$1" -le %MAX_PATH% ] || fail VERIFY
                    pos=$((pos + 8))
                    path=$(dd if="$work/packet" iflag=skip_bytes,count_bytes skip="$pos" count="$1" status=none) || fail IO
                    [ "${#path}" = "$1" ] && path_ok "$path" || fail UNSAFE
                    pos=$((pos + $1))
                    if [ "$2" != 4294967295 ]; then
                        total=$((total + $2))
                        [ "$2" -le %EACH% ] && [ "$total" -le %TOTAL% ] && [ "$((pos+$2))" -le "$size" ] || fail SIZE
                    fi
                    create_entry "$2" || fail IO
                    if [ "$2" != 4294967295 ]; then pos=$((pos + $2)); fi
                done
                [ "$pos" = "$size" ] || fail VERIFY
            )
            put() {
                receive
                mkdir "$work/tree" || fail IO
                tree=$(identity "$work/tree") || fail IO
                unpack || exit 1
                rm -- "$work/packet" || fail IO
                snapshot "$work/tree" 1 || exit 1
                [ "$(hash "$work/data1")" = "$expected" ] || fail VERIFY
                rm -- "$work/data1" || fail IO
                reply "VERIFIED $expected"
                IFS= read -r ok && [ "$ok" = PUBLISH ] || exit 1
                check_tree "$work/tree" "$expected"
                if command -v flock >/dev/null; then flock -xn 7 || fail IO; fi
                slot
                [ "$(identity "$work/tree")" = "$tree" ] || fail VERIFY
                mv -nT -- "$work/tree" "./$name" || { slot; fail IO; }
                [ ! -e "$work/tree" ] && [ ! -L "$work/tree" ] || fail EXISTS
                here
                [ "$(identity "./$name")" = "$tree" ] || fail VERIFY
            }
            get() {
                snapshot "./$name" 1 || exit 1
                slot
                [ "$(stamp "./$name")" = "$(head -1 "$work/root1")" ] || fail VERIFY
                bytes=$(stat -c %s "$work/data1") && digest=$(hash "$work/data1") || fail IO
                reply "DATA $bytes $digest"
                pos=0
                while [ "$pos" -lt "$bytes" ]; do
                    IFS= read -r ok && [ "$ok" = "NEXT $pos" ] || exit 1
                    dd bs=%WINDOW% count=1 iflag=fullblock status=none <&4 || exit 1
                    pos=$((pos+%WINDOW%))
                done 4<"$work/data1"
                rm -- "$work/data1" || fail IO
                IFS= read -r ok && [ "$ok" = CHECK ] || exit 1
                slot
                check_tree "./$name" "$digest"
                [ "$(stamp "./$name")" = "$(head -1 "$work/root1")" ] || fail VERIFY
                here
            }
            reply READY
            read -r op name check size expected extra || exit 1
            case "$op" in
                PUT) request="PUT $name $size $expected";;
                GET) [ -z "$size$expected" ] || fail VERIFY; request="GET $name";;
                *) fail VERIFY;;
            esac
            valid "$name" && [ -z "$extra" ] || fail UNSAFE
            sum=$(printf %s "$request" | sha256sum) || fail IO
            [ "${sum%% *}" = "$check" ] || fail VERIFY
            case "$1" in /*) mount=$1;; *) mount=$(pwd -P)/$1;; esac
            safe "$mount" && mnt=$(identity "$mount") &&
                cd -P "$mount" && [ "$(identity .)" = "$mnt" ] || fail BASE
            if [ ! -e exchange ] && [ ! -L exchange ]; then
                [ "$op" = PUT ] || fail MISSING
                mkdir exchange || fail BASE
            fi
            safe exchange && cd -P exchange || fail BASE
            base=$(identity .) || fail BASE
            exec 7<.
            slot
            trap '' HUP
            tmp=$(mktemp -d ./.oe-project.XXXXXXXX) || fail IO
            tid=$(identity "$tmp") || fail IO
            trap clean 0
            trap 'exit 1' INT TERM
            exec 8<"$tmp"
            work=/proc/self/fd/8
            [ "$(identity "$work/.")" = "$tid" ] || fail BASE
            root_list
            reply "ROOTS $roots_size"
            dd if="$work/names" bs=65536 status=none || fail IO
            IFS= read -r ok && [ "$ok" = "ALLOW $roots_sum" ] || exit 1
            approved=$roots_sum
            rm -- "$work/names" || fail IO
            if [ "$op" = PUT ]; then put; else get; fi
            clean || fail IO
            trap - 0
            reply DONE
            """);
}
