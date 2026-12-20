package io.github.nyzeep.orchestella;

import android.os.SystemClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Marker-delimited command runner over the live {@link PersistentTerminalSessionPool.SessionHolder}
 * PTY stream. Commands and outputs are never logged to avoid leaking sensitive clipboard payloads.
 */
final class W04GuestShell {
    private static final Pattern ANSI_PATTERN = Pattern.compile(
            "\\u001B\\[[0-?]*[ -/]*[@-~]|\\u001B\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)");

    private final PersistentTerminalSessionPool.SessionHolder holder;
    private final String tokenPrefix;
    private final AtomicInteger seq = new AtomicInteger();

    record CommandResult(int exitCode, String output, boolean completed) {}

    W04GuestShell(PersistentTerminalSessionPool.SessionHolder holder, String runToken) {
        this.holder = holder;
        this.tokenPrefix = runToken.substring(0, Math.min(8, runToken.length()));
    }

    CommandResult run(String command, long timeoutMs) throws IOException {
        String id = tokenPrefix + "_" + seq.incrementAndGet();
        String beginMarker = "W04_BEG_" + id;
        String endPrefix = "W04_END_" + id + ":";
        Pattern endPattern = Pattern.compile(Pattern.quote(endPrefix) + "(-?[0-9]+)");

        StringBuilder captured = new StringBuilder();
        Object monitor = new Object();
        Consumer<String> listener = chunk -> {
            synchronized (monitor) {
                captured.append(chunk);
                monitor.notifyAll();
            }
        };

        holder.attach(listener);
        try {
            // Split marker literals across printf args so PTY command echo never matches them.
            String wire = "printf '\\n%s%s\\n' 'W04_BEG_' '" + id + "'; "
                    + command
                    + "; __w04_rc=$?; printf '\\n%s%s:%d\\n' 'W04_END_' '" + id + "' \"$__w04_rc\"\n";
            holder.sendBytes(wire.getBytes(StandardCharsets.UTF_8));

            long deadline = SystemClock.elapsedRealtime() + Math.max(500L, timeoutMs);
            while (SystemClock.elapsedRealtime() < deadline) {
                synchronized (monitor) {
                    String clean = sanitize(captured.toString());
                    int beginIdx = clean.indexOf(beginMarker);
                    if (beginIdx >= 0) {
                        int bodyStart = beginIdx + beginMarker.length();
                        if (bodyStart < clean.length() && clean.charAt(bodyStart) == '\n') {
                            bodyStart++;
                        }
                        Matcher m = endPattern.matcher(clean);
                        if (m.find(bodyStart)) {
                            int exitCode = parseExitCode(m.group(1));
                            String body = clean.substring(bodyStart, m.start());
                            if (body.endsWith("\n")) {
                                body = body.substring(0, body.length() - 1);
                            }
                            return new CommandResult(exitCode, body, true);
                        }
                    }
                    long remaining = deadline - SystemClock.elapsedRealtime();
                    if (remaining <= 0L) {
                        break;
                    }
                    try {
                        monitor.wait(Math.min(100L, remaining));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            return new CommandResult(-1, "", false);
        } finally {
            holder.detach(listener);
        }
    }

    /** Runs a shell snippet as the ordinary desktop user with full Wayland/D-Bus/XDG env. */
    static String asDesktopUser(String innerCommand) {
        String script = "H=\"$(getent passwd orchestella | cut -d: -f6)\"; cd \"$H\" && export HOME=\"$H\" USER=orchestella LOGNAME=orchestella; "
                + "XDG_RUNTIME_DIR=\"/run/user/$(id -u)\"; "
                + "export XDG_RUNTIME_DIR; "
                + "export DBUS_SESSION_BUS_ADDRESS=\"unix:path=$XDG_RUNTIME_DIR/bus\"; "
                + "W=$(python3 -c 'import json,os; p=os.environ[\"XDG_RUNTIME_DIR\"]+\"/orchestella/desktop-clients.json\"; "
                + "d=json.load(open(p)) if os.path.isfile(p) else {}; print(d.get(\"display\",d.get(\"wayland_display\",\"\")))' 2>/dev/null || true); "
                + "case \"${W#wayland-}\" in ''|*[!0-9]*) W=;; esac; "
                + "case \"$W\" in wayland-*) [ -S \"$XDG_RUNTIME_DIR/$W\" ] || W=;; *) W=;; esac; "
                + "unset DISPLAY XAUTHORITY; "
                + "if [ -z \"$W\" ]; then "
                + "  for s in \"$XDG_RUNTIME_DIR\"/wayland-*; do "
                + "    if [ -S \"$s\" ]; then W=\"$(basename \"$s\")\"; break; fi; "
                + "  done; "
                + "fi; "
                + "if [ -n \"$W\" ]; then export WAYLAND_DISPLAY=\"$W\"; else export WAYLAND_DISPLAY=wayland-0; fi; "
                + innerCommand;
        return "su -s /bin/sh orchestella -c " + shellQuote(script);
    }

    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String sanitize(String raw) {
        String noAnsi = ANSI_PATTERN.matcher(raw).replaceAll("");
        return noAnsi.replace("\r", "");
    }

    private static int parseExitCode(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
