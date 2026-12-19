package io.github.nyzeep.orchestella;

import java.util.Objects;

/**
 * Bounded concurrency and idle-timeout policy for UML forwarding channels
 * and LAN SSH server sessions.
 */
public final class NetworkLimitPolicy {
    public static final int DEFAULT_UML_MAX_CONNECTIONS = 32;
    public static final int MIN_UML_MAX_CONNECTIONS = 12;
    public static final int MAX_UML_MAX_CONNECTIONS = 128;

    public static final int DEFAULT_UML_TCP_IDLE_TIMEOUT_MS = 300_000;
    public static final int MIN_UML_TCP_IDLE_TIMEOUT_MS = 60_000;
    public static final int MAX_UML_TCP_IDLE_TIMEOUT_MS = 1_800_000;

    public static final int DEFAULT_LAN_SSH_MAX_CLIENTS = 8;
    public static final int MIN_LAN_SSH_MAX_CLIENTS = 1;
    public static final int MAX_LAN_SSH_MAX_CLIENTS = 16;

    public static final int DEFAULT_LAN_SSH_IDLE_TIMEOUT_MS = 600_000;
    public static final int MIN_LAN_SSH_IDLE_TIMEOUT_MS = 60_000;
    public static final int MAX_LAN_SSH_IDLE_TIMEOUT_MS = 3_600_000;

    private static final NetworkLimitPolicy DEFAULTS = new NetworkLimitPolicy(
            DEFAULT_UML_MAX_CONNECTIONS,
            DEFAULT_UML_TCP_IDLE_TIMEOUT_MS,
            DEFAULT_LAN_SSH_MAX_CLIENTS,
            DEFAULT_LAN_SSH_IDLE_TIMEOUT_MS);

    private final int umlMaxConnections;
    private final int umlTcpIdleTimeoutMs;
    private final int lanSshMaxClients;
    private final int lanSshIdleTimeoutMs;

    private NetworkLimitPolicy(
            int umlMaxConnections,
            int umlTcpIdleTimeoutMs,
            int lanSshMaxClients,
            int lanSshIdleTimeoutMs) {
        if (umlMaxConnections < MIN_UML_MAX_CONNECTIONS || umlMaxConnections > MAX_UML_MAX_CONNECTIONS) {
            throw new IllegalArgumentException(
                    "umlMaxConnections must be within [" + MIN_UML_MAX_CONNECTIONS
                            + ", " + MAX_UML_MAX_CONNECTIONS + "]: " + umlMaxConnections);
        }
        if (umlTcpIdleTimeoutMs < MIN_UML_TCP_IDLE_TIMEOUT_MS
                || umlTcpIdleTimeoutMs > MAX_UML_TCP_IDLE_TIMEOUT_MS) {
            throw new IllegalArgumentException(
                    "umlTcpIdleTimeoutMs must be within [" + MIN_UML_TCP_IDLE_TIMEOUT_MS
                            + ", " + MAX_UML_TCP_IDLE_TIMEOUT_MS + "]: " + umlTcpIdleTimeoutMs);
        }
        if (lanSshMaxClients < MIN_LAN_SSH_MAX_CLIENTS || lanSshMaxClients > MAX_LAN_SSH_MAX_CLIENTS) {
            throw new IllegalArgumentException(
                    "lanSshMaxClients must be within [" + MIN_LAN_SSH_MAX_CLIENTS
                            + ", " + MAX_LAN_SSH_MAX_CLIENTS + "]: " + lanSshMaxClients);
        }
        if (lanSshIdleTimeoutMs < MIN_LAN_SSH_IDLE_TIMEOUT_MS
                || lanSshIdleTimeoutMs > MAX_LAN_SSH_IDLE_TIMEOUT_MS) {
            throw new IllegalArgumentException(
                    "lanSshIdleTimeoutMs must be within [" + MIN_LAN_SSH_IDLE_TIMEOUT_MS
                            + ", " + MAX_LAN_SSH_IDLE_TIMEOUT_MS + "]: " + lanSshIdleTimeoutMs);
        }
        this.umlMaxConnections = umlMaxConnections;
        this.umlTcpIdleTimeoutMs = umlTcpIdleTimeoutMs;
        this.lanSshMaxClients = lanSshMaxClients;
        this.lanSshIdleTimeoutMs = lanSshIdleTimeoutMs;
    }

    public static NetworkLimitPolicy defaults() {
        return DEFAULTS;
    }

    public static NetworkLimitPolicy of(
            int umlMaxConnections,
            int umlTcpIdleTimeoutMs,
            int lanSshMaxClients,
            int lanSshIdleTimeoutMs) {
        return new NetworkLimitPolicy(
                umlMaxConnections, umlTcpIdleTimeoutMs, lanSshMaxClients, lanSshIdleTimeoutMs);
    }

    public static NetworkLimitPolicy clamped(
            int umlMaxConnections,
            int umlTcpIdleTimeoutMs,
            int lanSshMaxClients,
            int lanSshIdleTimeoutMs) {
        return new NetworkLimitPolicy(
                clamp(umlMaxConnections, MIN_UML_MAX_CONNECTIONS, MAX_UML_MAX_CONNECTIONS),
                clamp(umlTcpIdleTimeoutMs, MIN_UML_TCP_IDLE_TIMEOUT_MS, MAX_UML_TCP_IDLE_TIMEOUT_MS),
                clamp(lanSshMaxClients, MIN_LAN_SSH_MAX_CLIENTS, MAX_LAN_SSH_MAX_CLIENTS),
                clamp(lanSshIdleTimeoutMs, MIN_LAN_SSH_IDLE_TIMEOUT_MS, MAX_LAN_SSH_IDLE_TIMEOUT_MS));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    public int umlMaxConnections() {
        return umlMaxConnections;
    }

    public int umlTcpIdleTimeoutMs() {
        return umlTcpIdleTimeoutMs;
    }

    public int umlTcpIdleTimeoutSeconds() {
        return umlTcpIdleTimeoutMs / 1000;
    }

    public int lanSshMaxClients() {
        return lanSshMaxClients;
    }

    public int lanSshIdleTimeoutMs() {
        return lanSshIdleTimeoutMs;
    }

    public int lanSshIdleTimeoutSeconds() {
        return lanSshIdleTimeoutMs / 1000;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof NetworkLimitPolicy that)) return false;
        return umlMaxConnections == that.umlMaxConnections
                && umlTcpIdleTimeoutMs == that.umlTcpIdleTimeoutMs
                && lanSshMaxClients == that.lanSshMaxClients
                && lanSshIdleTimeoutMs == that.lanSshIdleTimeoutMs;
    }

    @Override
    public int hashCode() {
        return Objects.hash(umlMaxConnections, umlTcpIdleTimeoutMs, lanSshMaxClients, lanSshIdleTimeoutMs);
    }

    @Override
    public String toString() {
        return "NetworkLimitPolicy{"
                + "umlMaxConnections=" + umlMaxConnections
                + ", umlTcpIdleTimeoutMs=" + umlTcpIdleTimeoutMs
                + ", lanSshMaxClients=" + lanSshMaxClients
                + ", lanSshIdleTimeoutMs=" + lanSshIdleTimeoutMs
                + '}';
    }
}
