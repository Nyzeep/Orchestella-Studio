package io.github.nyzeep.orchestella.runtime.engineuml;

/** Stable IPv4 guest-side addresses across replacement passt processes. */
public final class UmlNetworkProfile {
    public static final String GUEST_ADDRESS = "10.0.2.15";
    public static final int PREFIX_LENGTH = 24;
    public static final String GUEST_GATEWAY = "10.0.2.2";
    public static final String GUEST_DNS = "10.0.2.3";
    public static final int GUEST_RELAY_PORT = 65353;
    public static final int GUEST_DISPLAY_RELAY_PORT = 65354;
    public static final int GUEST_AUDIO_RELAY_PORT = 65355;
    public static final int GUEST_GPU_RELAY_PORT = 65356;

    public static final int MIN_FORWARD_SLOTS = 12;
    public static final int DEFAULT_MAX_FORWARD_SLOTS = 32;
    public static final int MAX_FORWARD_SLOTS = 128;

    public static final int MIN_TCP_IDLE_SECONDS = 60;
    public static final int DEFAULT_TCP_IDLE_SECONDS = 300;
    public static final int MAX_TCP_IDLE_SECONDS = 1800;

    public static boolean isInternalRelayPort(int port) {
        return port == GUEST_RELAY_PORT
                || port == GUEST_DISPLAY_RELAY_PORT
                || port == GUEST_AUDIO_RELAY_PORT
                || port == GUEST_GPU_RELAY_PORT;
    }

    /** Returns true iff {@code port} is a valid guest port allowed for user port-forwarding rules. */
    public static boolean isUserForwardableGuestPort(int port) {
        return port >= 1 && port <= 65535 && !isInternalRelayPort(port);
    }

    private UmlNetworkProfile() {}
}
