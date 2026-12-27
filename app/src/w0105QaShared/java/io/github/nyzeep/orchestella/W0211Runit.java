package io.github.nyzeep.orchestella;

import java.util.List;
import java.util.regex.Pattern;

final class W0211Runit {
    private static final Pattern ANSI = Pattern.compile(
            "\\x1b(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\x07\\x1b]*(?:\\x07|\\x1b\\\\))");

    // One short record, constructed only in the guest. Echoed input never contains its prefix.
    // QA tightens provisioning's non-root guard (uid > 0) to uid >= 1000 for orchdev.
    static String command(String nonce) {
        return "([ \"$(id -un)\" = orchdev ] && [ \"$(id -u)\" -ge 1000 ] || exit 1; "
                + "init=$(cat /proc/1/comm) || exit 1; pids=; "
                + "for svc in agent console network; do "
                + "path=/etc/runit/runsvdir/default/orchestella-$svc; "
                + "status=$(sudo -n sv status \"$path\") || exit 1; "
                + "pid=$(printf '%s\\n' \"$status\" | sed -n \"s|^run: $path: (pid \\([1-9][0-9]*\\)) .*|\\1|p\"); "
                + "[ -n \"$pid\" ] || exit 1; pids=$pids,$pid; done; "
                + "printf '\\nORC_%s=%s%s\\n' '" + nonce + "' \"$init\" \"$pids\")";
    }

    static boolean valid(String output, String nonce) {
        String prefix = "ORC_" + nonce + "=";
        List<String> records = ANSI.matcher(output).replaceAll("").lines()
                .filter(line -> line.startsWith(prefix)).collect(java.util.stream.Collectors.toList());
        return records.size() == 1 && records.get(0).substring(prefix.length()).matches("runit(,[1-9][0-9]*){3}");
    }
}
