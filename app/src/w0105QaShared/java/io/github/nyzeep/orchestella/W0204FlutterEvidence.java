package io.github.nyzeep.orchestella;

import java.util.List;
import java.util.regex.Pattern;

/** Only current, rendered Docker card labels count as evidence. */
record W0204FlutterEvidence(State state, String status, String version) {
    enum State { PLANNED, INSTALLED, STOPPED, ACTIVE, READY, CANCELLED, FAILED, UNSUPPORTED, PENDING }

    private static final Pattern VERSION = Pattern.compile("docker\\.io [a-zA-Z0-9.+:~-]{1,96}");
    private static final Pattern FAILURE = Pattern.compile(".+（[a-z0-9-]+）");

    static W0204FlutterEvidence read(List<String> labels) {
        State state = State.PENDING;
        String status = "";
        String version = "";
        for (String label : labels) {
            if (VERSION.matcher(label).matches()) version = label;
            if (label.startsWith("上次进度：")) continue;
            State next = switch (label) {
                case "尚未安装。安装后可在此实例中启动 Docker 服务。" -> State.PLANNED;
                case "已安装。启动时会联网验证容器运行环境。" -> State.INSTALLED;
                case "服务已停止。启动时会联网验证容器运行环境。" -> State.STOPPED;
                case "后台服务已运行（尚未完成容器验证）。点击“启动”执行完整验证，或点击“停止”关闭服务。" -> State.ACTIVE;
                case "服务运行中，已通过容器运行验证。" -> State.READY;
                case "任务已取消。" -> State.CANCELLED;
                default -> label.startsWith("此实例不支持 Docker Engine。") ? State.UNSUPPORTED
                        : FAILURE.matcher(label).matches() ? State.FAILED : State.PENDING;
            };
            if (next == State.PENDING) continue;
            if (state != State.PENDING) throw new AssertionError("ambiguous Docker status");
            state = next;
            status = label;
        }
        return new W0204FlutterEvidence(state, status, version);
    }

    String rendered() {
        return version.isEmpty() ? status : status + "\n" + version;
    }

    static boolean matchesMirror(String distro, String preview) {
        String expected = switch (distro) {
            case "debian" -> "deb.debian.org";
            case "ubuntu" -> "ports.ubuntu.com";
            default -> throw new IllegalArgumentException("no apt mirror check for " + distro);
        };
        return preview.contains(expected) && !preview.contains("mirrors.aliyun.com")
                && !preview.contains("trusted=yes")
                && !preview.contains("ubuntu".equals(distro) ? "deb.debian.org" : "ports.ubuntu.com");
    }
}
