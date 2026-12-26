package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog;

/** Match the selected full UML image and its live os-release independently on every new PTY. */
public enum ServerWorkspacePolicy {
    DEBIAN("debian", "13", "13", "Debian 13"),
    NOBLE("ubuntu", OfficialUbuntuCatalog.UBUNTU_2404_VERSION, "24.04", "Ubuntu 24.04"),
    RESOLUTE("ubuntu", OfficialUbuntuCatalog.UBUNTU_2604_VERSION, "26.04", "Ubuntu 26.04.1");

    final String distro;
    final String version;
    final String title;
    private final String osVersion;

    ServerWorkspacePolicy(String distro, String version, String osVersion, String title) {
        this.distro = distro;
        this.version = version;
        this.title = title;
        this.osVersion = osVersion;
    }

    // Catalog/launch admission is upstream. This only inspects an already running full guest.
    static ServerWorkspacePolicy select(String kernel, String id, String version) {
        if (!"full-smp-arm64".equals(kernel)) return null;
        for (ServerWorkspacePolicy release : values()) {
            if (release.distro.equals(id) && release.version.equals(version)) return release;
        }
        return null;
    }

    // Use fixed strings, not shell evaluation or a regex over an image-supplied value.
    String guestCheck() {
        return """
                match_release() {
                    [ "$(grep -c "^$1=" /etc/os-release)" = 1 ] &&
                      grep -Fxq -e "$1=$2" -e "$1=\\"$2\\"" /etc/os-release
                }
                """ + "match_release ID " + distro + " && match_release VERSION_ID " + osVersion + " || fail DISTRO\n";
    }
}
