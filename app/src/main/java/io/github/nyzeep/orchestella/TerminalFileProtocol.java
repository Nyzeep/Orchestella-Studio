package io.github.nyzeep.orchestella;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** One file on a fresh, private PTY. Nothing from this stream goes to the terminal or its history. */
final class TerminalFileProtocol {
    static final int LIMIT = 256 * 1024;
    static final String DIRECTORY = "/mnt/exchange";
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,59}");
    private static final int WIDTH = 1024;
    private static final String PREFIX = "OE_FILE:";

    enum Reason { SESSION, TOOLS, DIRECTORY, NAME, EXISTS, MISSING, UNSAFE, SIZE, IO, VERIFY, PROTOCOL }

    static final class Failure extends IOException {
        final Reason reason;
        Failure(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }
    }

    // The login shell can echo the command, so the marker must not occur literally in it.
    private static final String PREPARE = "exec /bin/sh -c 'PATH=/usr/bin:/bin; export PATH; "
            + "if ! stty -echo -echonl icanon icrnl || [ ! -x /usr/bin/env ]; then "
            + "printf \"\\n%s%s\\n\" OE_FILE: ETOOLS; exit 1; fi; "
            + "printf \"\\n%s%s\\n\" OE_FILE: READY; "
            + "exec /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /bin/sh -s 2>/dev/null'\r";

    // Stage fixed statements separately, below the UML serial throttle. Pin the cwd under a
    // trusted parent. Neither directory may be writable by another guest account. Disable job
    // control so EXIT cleanup can still run rm/rmdir after the private PTY has hung up.
    private static final String SETUP = """
            set -fuC
            set +m
            umask 077
            fail() {
                if [ -n "${tmp:-}" ]; then trap - 0; clean; fi
                echo "OE_FILE:E$1"
                exit 1
            }
            for cmd in id stat mkdir mktemp rm rmdir chmod ln head base64 sha256sum; do
                command -v "$cmd" >/dev/null || fail TOOLS
            done
            who=$(id -u) || fail TOOLS
            safe_dir() {
                [ ! -L "$1" ] && [ -d "$1" ] || return 1
                case "$(stat -c %u:%a "$1")" in
                    0:[57][0145][0145]|"$who":[57][0145][0145]) return 0;;
                    *) return 1;;
                esac
            }
            here() {
                safe_dir /mnt && safe_dir /mnt/exchange &&
                    [ "$(stat -c %d:%i /mnt/exchange)" = "$dir" ]
            }
            safe_dir /mnt && cd -P /mnt || fail DIRECTORY
            if [ ! -e exchange ] && [ ! -L exchange ]; then mkdir exchange || fail DIRECTORY; fi
            safe_dir exchange && cd -P exchange || fail DIRECTORY
            dir=$(stat -c %d:%i .) || fail TOOLS
            here && [ -w . ] && [ -x . ] || fail DIRECTORY
            echo OE_FILE:DIR
            """;

    // A single shell invocation consumes all variable input via read, never as program text.
    private static final String FILE = """
            regular() {
                [ ! -L "$1" ] && [ -f "$1" ] && [ "$(stat -c %h "$1")" = 1 ]
            }
            stamp=%d:%i:%h:%y:%z:%s
            stable() {
                here && regular "$file" && [ "$(stat -c "$stamp" "$file")" = "$info" ] &&
                    [ "$(stat -Lc "$stamp" /proc/self/fd/3)" = "$info" ]
            }
            clean() {
                [ ! -L "$tmp" ] && rm -f "$tmp/wire" "$tmp/data" && rmdir "$tmp"
            }
            begin() {
                echo OE_FILE:NAME
                read -r name expected || exit 1
                case "$name" in ''|[!a-zA-Z0-9]*|*[!a-zA-Z0-9_.-]*|*..*|*.) fail NAME;; esac
                [ "${#name}" -le 60 ] || fail NAME
                actual=$(printf %s "$name" | sha256sum) || fail IO
                [ "${actual%% *}" = "$expected" ] || fail VERIFY
                file="./$name"
                here || fail DIRECTORY
                trap '' HUP
                tmp=$(mktemp -d ./.oe.XXXXXX) || fail IO
                trap clean 0
                trap 'exit 1' INT TERM
            }
            finish() {
                clean || fail IO
                trap - 0
                echo OE_FILE:DONE
                exit 0
            }
            echo OE_FILE:SETUP
            """;

    private static final String PUT = """
            vacant() { if [ -L "$file" ] || [ -e "$file" ]; then fail EXISTS; fi; }
            put() {
                begin
                vacant
                echo OE_FILE:META
                read -r size digest || exit 1
                case "$size" in ''|*[!0-9]*) fail SIZE;; esac
                [ "$size" -le %LIMIT% ] || fail SIZE
                left=$(( (size + 2) / 3 * 4 ))
                while [ "$left" -gt 0 ]; do
                    echo OE_FILE:NEXT
                    IFS= read -r b || exit 1
                    case "$b" in ''|*[!a-zA-Z0-9+/=]*) fail VERIFY;; esac
                    [ "${#b}" -le %WIDTH% ] || fail SIZE
                    echo "$b" >&3 || fail IO
                    left=$((left - ${#b}))
                done 3>"$tmp/wire" || fail IO
                [ "$left" = 0 ] && base64 -d <"$tmp/wire" >"$tmp/data" || fail VERIFY
                regular "$tmp/data" && [ "$(stat -c %s "$tmp/data")" = "$size" ] || fail VERIFY
                sum=$(sha256sum <"$tmp/data") || fail IO
                [ "${sum%% *}" = "$digest" ] || fail VERIFY
                echo OE_FILE:VERIFIED
                IFS= read -r ok && [ "$ok" = PUBLISH ] || exit 1
                here && safe_dir "$tmp" && regular "$tmp/data" || fail UNSAFE
                chmod 600 "$tmp/data" || fail IO
                vacant
                ln -T "$tmp/data" "$file" || { vacant; fail IO; }
                finish
            }
            put; exit 1
            """;

    // Compare the open descriptor with the lstat identity before reading. Bound the snapshot
    // even if the source grows, then hash and encode the same private copy. Re-read from the
    // pinned inode before DONE for stat implementations with coarse timestamp resolution.
    private static final String GET = """
            get() {
                begin
                [ ! -L "$file" ] || fail UNSAFE
                [ -e "$file" ] || fail MISSING
                regular "$file" || fail UNSAFE
                info=$(stat -c "$stamp" "$file") || fail IO
                size=${info##*:}
                [ "$size" -le %LIMIT% ] || fail SIZE
                [ -r "$file" ] || fail IO
                exec 3<"$file"
                [ -f /proc/self/fd/3 ] && stable || fail VERIFY
                head -c $((size + 1)) <&3 >"$tmp/data" || fail IO
                stable && [ "$(stat -c %s "$tmp/data")" = "$size" ] || fail VERIFY
                sum=$(sha256sum <"$tmp/data") || fail IO
                base64 -w %WIDTH% <"$tmp/data" >"$tmp/wire" || fail TOOLS
                echo "OE_FILE:DATA $size ${sum%% *}"
                while IFS= read -r b <&4 || [ -n "$b" ]; do
                    echo "$b"
                    IFS= read -r ok && [ "$ok" = NEXT ] || exit 1
                done 4<"$tmp/wire"
                [ "$(head -c $((size + 1)) </proc/self/fd/3 | sha256sum)" = "$sum" ] &&
                    stable || fail VERIFY
                exec 3<&-
                finish
            }
            get; exit 1
            """;

    private final InputStream input;
    private final OutputStream output;
    private final BooleanSupplier current;
    private int remaining = LIMIT * 2 + 16384;

    TerminalFileProtocol(InputStream input, OutputStream output, BooleanSupplier current) {
        this.input = new BufferedInputStream(input);
        this.output = output;
        this.current = current;
    }

    static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches() && !name.contains("..") && !name.endsWith(".");
    }

    void put(String name, byte[] data) throws IOException {
        if (data.length > LIMIT) throw new Failure(Reason.SIZE);
        begin(name, PUT);
        expect("META");
        send(data.length + " " + digest(data) + "\n");
        String encoded = Base64.getEncoder().encodeToString(data);
        for (int start = 0; start < encoded.length(); start += WIDTH) {
            expect("NEXT");
            send(encoded.substring(start, Math.min(start + WIDTH, encoded.length())) + "\n");
        }
        expect("VERIFIED");
        send("PUBLISH\n");
        expect("DONE");
        checkSession();
    }

    byte[] get(String name) throws IOException {
        begin(name, GET);
        String[] header = line().split(" ", -1);
        if (header.length != 3 || !header[0].equals(PREFIX + "DATA")
                || !header[1].matches("0|[1-9][0-9]{0,8}") || !header[2].matches("[0-9a-f]{64}")) {
            throw new Failure(Reason.PROTOCOL);
        }
        int size = Integer.parseInt(header[1]);
        if (size > LIMIT) throw new Failure(Reason.SIZE);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(size);
        while (bytes.size() < size) {
            String row = line();
            byte[] part;
            try {
                part = Base64.getDecoder().decode(row);
            } catch (IllegalArgumentException invalid) {
                throw new Failure(Reason.VERIFY);
            }
            if (part.length == 0 || bytes.size() + part.length > size
                    || !Base64.getEncoder().encodeToString(part).equals(row)) {
                throw new Failure(Reason.VERIFY);
            }
            bytes.write(part);
            send("NEXT\n");
        }
        expect("DONE");
        checkSession();
        byte[] result = bytes.toByteArray();
        if (!digest(result).equals(header[2])) throw new Failure(Reason.VERIFY);
        return result;
    }

    private void begin(String name, String script) throws IOException {
        if (!validName(name)) throw new Failure(Reason.NAME);
        send(PREPARE);
        while (!line().equals(PREFIX + "READY")) {
            if (remaining < LIMIT * 2) throw new Failure(Reason.PROTOCOL);
        }
        send(SETUP);
        expect("DIR");
        send(FILE);
        expect("SETUP");
        send(script.replace("%LIMIT%", Integer.toString(LIMIT)).replace("%WIDTH%", Integer.toString(WIDTH)));
        expect("NAME");
        // A dropped character must not silently select another valid leaf.
        send(name + " " + digest(name.getBytes(StandardCharsets.US_ASCII)) + "\n");
    }

    private void expect(String marker) throws IOException {
        if (!line().equals(PREFIX + marker)) throw new Failure(Reason.PROTOCOL);
    }

    private String line() throws IOException {
        StringBuilder text = new StringBuilder();
        while (--remaining >= 0 && text.length() <= WIDTH) {
            int c = input.read();
            if (c == -1) throw new Failure(Reason.PROTOCOL);
            if (c == '\r') continue;
            if (c != '\n') {
                text.append((char) c);
                continue;
            }
            String row = text.toString();
            if (row.startsWith(PREFIX + "E")) {
                for (Reason reason : Reason.values()) {
                    if (row.equals(PREFIX + "E" + reason)) throw new Failure(reason);
                }
                throw new Failure(Reason.PROTOCOL);
            }
            return row;
        }
        throw new Failure(Reason.PROTOCOL);
    }

    private void checkSession() throws Failure {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) throw new Failure(Reason.SESSION);
    }

    private void send(String data) throws IOException {
        checkSession();
        output.write(data.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private static String digest(byte[] bytes) {
        byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : hash) hex.append(Integer.toHexString((b & 0xff) | 0x100), 1, 3);
        return hex.toString();
    }
}
