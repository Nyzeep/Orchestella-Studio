package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import io.github.nyzeep.orchestella.runtime.contract.Protocol;
import java.util.List;
import java.util.Objects;

/**
 * Strategy-neutral port validation and conflict detection engine.
 *
 * <p>Enforces:
 * <ul>
 *   <li>Non-privileged port range: [1024, 65535] for unrooted Android environment;</li>
 *   <li>Numeric parsing and non-blank safety;</li>
 *   <li>Controlled bind addresses: {@code 127.0.0.1} or explicitly confirmed {@code 0.0.0.0};</li>
 *   <li>Host port, protocol, and bind-scope collision prevention against existing instance rules.</li>
 * </ul>
 */
public final class PortForwardingRuleValidator {

    public static final int MIN_PORT = 1024;
    public static final int MAX_PORT = 65535;

    public enum ValidationStatus {
        VALID,
        INVALID_HOST_PORT,
        INVALID_GUEST_PORT,
        CONFLICT_HOST_PORT,
        RESERVED_HOST_PORT,
        INVALID_BIND_ADDRESS,
        LAN_EXPOSURE_UNCONFIRMED,
        EMPTY_FIELD
    }

    public static final class Result {
        private final ValidationStatus status;
        private final String errorMessage;
        private final int parsedPort;

        private Result(ValidationStatus status, String errorMessage, int parsedPort) {
            this.status = status;
            this.errorMessage = errorMessage;
            this.parsedPort = parsedPort;
        }

        public static Result valid(int port) {
            return new Result(ValidationStatus.VALID, null, port);
        }

        public static Result error(ValidationStatus status, String errorMessage) {
            return new Result(status, errorMessage, -1);
        }

        public boolean isValid() {
            return status == ValidationStatus.VALID;
        }

        public ValidationStatus getStatus() {
            return status;
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public int getParsedPort() {
            return parsedPort;
        }
    }

    private PortForwardingRuleValidator() {}

    /**
     * Normalizes {@code bindAddress}: blank/null becomes {@value PortForwardingRule#LOOPBACK_ADDRESS}.
     */
    public static String normalizeBindAddress(String bindAddress) {
        if (bindAddress == null || bindAddress.trim().isEmpty()) {
            return PortForwardingRule.LOOPBACK_ADDRESS;
        }
        return bindAddress.trim();
    }

    /**
     * Validates host port string.
     */
    public static Result validateHostPort(String portText) {
        if (portText == null || portText.trim().isEmpty()) {
            return Result.error(ValidationStatus.EMPTY_FIELD, "Host port cannot be empty.");
        }
        try {
            int port = Integer.parseInt(portText.trim());
            if (port < MIN_PORT || port > MAX_PORT) {
                return Result.error(
                        ValidationStatus.INVALID_HOST_PORT,
                        "Host port must be between " + MIN_PORT + " and " + MAX_PORT + ".");
            }
            if (PortForwardingRule.isReservedHostPort(port)) {
                return Result.error(ValidationStatus.RESERVED_HOST_PORT,
                        "Host port " + port + " is reserved for the compiler bridge.");
            }
            return Result.valid(port);
        } catch (NumberFormatException e) {
            return Result.error(ValidationStatus.INVALID_HOST_PORT, "Host port must be a valid number.");
        }
    }

    /**
     * Validates guest port string.
     */
    public static Result validateGuestPort(String portText) {
        if (portText == null || portText.trim().isEmpty()) {
            return Result.error(ValidationStatus.EMPTY_FIELD, "Guest port cannot be empty.");
        }
        try {
            int port = Integer.parseInt(portText.trim());
            if (port < 1 || port > MAX_PORT) {
                return Result.error(
                        ValidationStatus.INVALID_GUEST_PORT,
                        "Guest port must be between 1 and " + MAX_PORT + ".");
            }
            return Result.valid(port);
        } catch (NumberFormatException e) {
            return Result.error(ValidationStatus.INVALID_GUEST_PORT, "Guest port must be a valid number.");
        }
    }

    /**
     * Validates bind address ({@code 127.0.0.1} or explicitly confirmed {@code 0.0.0.0}).
     */
    public static Result validateBindAddress(String bindAddress, boolean allowLanExposure) {
        String normalized = normalizeBindAddress(bindAddress);
        if (PortForwardingRule.LOOPBACK_ADDRESS.equals(normalized)) {
            return Result.valid(0);
        }
        if (PortForwardingRule.LAN_EXPOSED_ADDRESS.equals(normalized)) {
            if (!allowLanExposure) {
                return Result.error(
                        ValidationStatus.LAN_EXPOSURE_UNCONFIRMED,
                        "Binding to 0.0.0.0 requires explicit LAN exposure confirmation.");
            }
            return Result.valid(0);
        }
        return Result.error(
                ValidationStatus.INVALID_BIND_ADDRESS,
                "Bind address must be 127.0.0.1 or 0.0.0.0.");
    }

    /**
     * Checks if host port conflicts with existing rules under the same protocol (assuming loopback).
     */
    public static Result validateConflict(int hostPort, Protocol protocol, List<PortForwardingRule> existingRules) {
        return validateConflict(hostPort, protocol, PortForwardingRule.LOOPBACK_ADDRESS, existingRules);
    }

    /**
     * Checks if host port conflicts with existing rules under the same protocol and overlapping bind scope.
     */
    public static Result validateConflict(
            int hostPort, Protocol protocol, String bindAddress, List<PortForwardingRule> existingRules) {
        Protocol effectiveProtocol = protocol != null ? protocol : Protocol.TCP;
        String normalizedBind = normalizeBindAddress(bindAddress);
        if (existingRules != null) {
            for (PortForwardingRule rule : existingRules) {
                if (rule.hostPort() == hostPort
                        && rule.protocol() == effectiveProtocol
                        && isAddressOverlap(normalizedBind, rule.bindAddress())) {
                    return Result.error(
                            ValidationStatus.CONFLICT_HOST_PORT,
                            "Host port " + hostPort + "/" + effectiveProtocol + " is already mapped by another rule.");
                }
            }
        }
        return Result.valid(hostPort);
    }

    private static boolean isAddressOverlap(String addr1, String addr2) {
        if (Objects.equals(addr1, addr2)) {
            return true;
        }
        return PortForwardingRule.LAN_EXPOSED_ADDRESS.equals(addr1)
                || PortForwardingRule.LAN_EXPOSED_ADDRESS.equals(addr2);
    }

    /**
     * Comprehensive validation of a local (127.0.0.1) port forwarding rule.
     */
    public static Result validateRule(
            String hostPortText,
            String guestPortText,
            Protocol protocol,
            List<PortForwardingRule> existingRules) {
        return validateRule(
                hostPortText,
                guestPortText,
                protocol,
                PortForwardingRule.LOOPBACK_ADDRESS,
                false,
                existingRules);
    }

    /**
     * Comprehensive validation of a controlled TCP/UDP port forwarding rule with bind scope.
     */
    public static Result validateRule(
            String hostPortText,
            String guestPortText,
            Protocol protocol,
            String bindAddress,
            boolean allowLanExposure,
            List<PortForwardingRule> existingRules) {
        Result hostResult = validateHostPort(hostPortText);
        if (!hostResult.isValid()) {
            return hostResult;
        }

        Result guestResult = validateGuestPort(guestPortText);
        if (!guestResult.isValid()) {
            return guestResult;
        }

        Result bindResult = validateBindAddress(bindAddress, allowLanExposure);
        if (!bindResult.isValid()) {
            return bindResult;
        }

        Result conflictResult = validateConflict(
                hostResult.getParsedPort(), protocol, bindAddress, existingRules);
        if (!conflictResult.isValid()) {
            return conflictResult;
        }

        return Result.valid(hostResult.getParsedPort());
    }
}
