package io.github.nyzeep.orchestella.runtime.engineuml;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable result of an isolated {@code libuml_vk_host.so --probe} execution.
 *
 * <p>Rejects CPU-only renderers ({@code deviceType == "CPU"} or {@code tier == LLVMPIPE}) as
 * unavailable for hardware acceleration and never throws uncaught exceptions on malformed probe
 * JSON.
 */
public record UmlGpuPreflightResult(
        boolean available,
        UmlGpuTier tier,
        String deviceName,
        String instanceApiVersion,
        String deviceApiVersion,
        String deviceType,
        long quotaBytes,
        long probeLatencyMs,
        boolean renderSmokePassed,
        List<String> missingCapabilities,
        String diagnosticReason) {

    public UmlGpuPreflightResult {
        tier = tier != null ? tier : UmlGpuTier.UNAVAILABLE;
        deviceName = deviceName != null ? deviceName : "";
        instanceApiVersion = instanceApiVersion != null ? instanceApiVersion : "";
        deviceApiVersion = deviceApiVersion != null ? deviceApiVersion : "";
        deviceType = deviceType != null ? deviceType : "";
        quotaBytes = Math.max(0L, quotaBytes);
        probeLatencyMs = Math.max(0L, probeLatencyMs);
        missingCapabilities =
                missingCapabilities != null ? List.copyOf(missingCapabilities) : List.of();
        diagnosticReason = diagnosticReason != null ? diagnosticReason : "";
    }

    /** Convenience factory for honest unavailable preflight results. */
    public static UmlGpuPreflightResult unavailable(String diagnosticReason) {
        return unavailable(diagnosticReason, 0L);
    }

    /** Convenience factory for honest unavailable preflight results with observed latency. */
    public static UmlGpuPreflightResult unavailable(String diagnosticReason, long probeLatencyMs) {
        String reason =
                (diagnosticReason == null || diagnosticReason.isBlank())
                        ? "GPU preflight unavailable"
                        : diagnosticReason.trim();
        return new UmlGpuPreflightResult(
                false,
                UmlGpuTier.UNAVAILABLE,
                "",
                "",
                "",
                "",
                0L,
                Math.max(0L, probeLatencyMs),
                false,
                List.of(),
                reason);
    }

    /**
     * Parses anonymized probe JSON produced by {@code libuml_vk_host.so --probe} using a zero-
     * dependency pure-JDK parser. Never throws uncaught exceptions.
     */
    public static UmlGpuPreflightResult fromProbeJson(String json) {
        if (json == null || json.isBlank()) {
            return unavailable("GPU probe output is empty");
        }
        try {
            Object parsed = new MinimalJsonParser(json).parseRoot();
            if (!(parsed instanceof Map<?, ?> rawMap)) {
                return unavailable("GPU probe output is not a JSON object");
            }
            Map<String, Object> map = toStringKeyedMap(rawMap);

            Object availableRaw = map.get("available");
            if (availableRaw != null && !(availableRaw instanceof Boolean)) {
                return unavailable("GPU probe field 'available' is not a boolean");
            }
            boolean rawAvailable = Boolean.TRUE.equals(availableRaw);

            String tierWire = getString(map, "tier", "gpu_tier");
            UmlGpuTier tier = UmlGpuTier.fromWireValue(tierWire);
            String deviceName = getString(map, "deviceName", "device_name");
            String instanceApiVersion =
                    getString(map, "instanceApiVersion", "instance_api_version");
            String deviceApiVersion = getString(map, "deviceApiVersion", "device_api_version");
            String deviceType = getString(map, "deviceType", "device_type");
            long quotaBytes = getLong(map, "quotaBytes", "quota_bytes");
            long probeLatencyMs = getLong(map, "probeLatencyMs", "probe_latency_ms");
            Boolean renderSmokeOpt =
                    getBoolean(map, "renderSmokePassed", "render_smoke_passed", "mapMemorySmokeOk");
            boolean renderSmokePassed = Boolean.TRUE.equals(renderSmokeOpt);
            List<String> missingCaps =
                    getStringList(map, "missingCapabilities", "missing_capabilities");
            String diagnosticReason =
                    getString(map, "diagnosticReason", "diagnostic_reason", "reason");

            boolean isCpuOnly =
                    "CPU".equalsIgnoreCase(deviceType.trim()) || tier == UmlGpuTier.LLVMPIPE;
            if (isCpuOnly) {
                String reason =
                        diagnosticReason.isBlank()
                                ? "CPU-only Vulkan device (llvmpipe) rejected for hardware acceleration"
                                : diagnosticReason;
                return new UmlGpuPreflightResult(
                        false,
                        UmlGpuTier.LLVMPIPE,
                        deviceName,
                        instanceApiVersion,
                        deviceApiVersion,
                        deviceType,
                        quotaBytes,
                        probeLatencyMs,
                        renderSmokePassed,
                        missingCaps,
                        reason);
            }

            if (!rawAvailable || !tier.isHardwareAccelerated()) {
                String reason =
                        diagnosticReason.isBlank()
                                ? "Host GPU preflight reported unavailable tier: "
                                        + tier.wireValue()
                                : diagnosticReason;
                return new UmlGpuPreflightResult(
                        false,
                        tier,
                        deviceName,
                        instanceApiVersion,
                        deviceApiVersion,
                        deviceType,
                        quotaBytes,
                        probeLatencyMs,
                        renderSmokePassed,
                        missingCaps,
                        reason);
            }

            if (!renderSmokePassed) {
                String reason =
                        diagnosticReason.isBlank()
                                ? "Host GPU render smoke check did not pass"
                                : diagnosticReason;
                return new UmlGpuPreflightResult(
                        false,
                        tier,
                        deviceName,
                        instanceApiVersion,
                        deviceApiVersion,
                        deviceType,
                        quotaBytes,
                        probeLatencyMs,
                        false,
                        missingCaps,
                        reason);
            }

            return new UmlGpuPreflightResult(
                    true,
                    tier,
                    deviceName,
                    instanceApiVersion,
                    deviceApiVersion,
                    deviceType,
                    quotaBytes,
                    probeLatencyMs,
                    true,
                    missingCaps,
                    diagnosticReason);
        } catch (RuntimeException parseFailure) {
            String msg = parseFailure.getMessage();
            return unavailable(
                    "Malformed GPU probe JSON"
                            + (msg != null && !msg.isBlank() ? ": " + msg : ""));
        }
    }

    private static Map<String, Object> toStringKeyedMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() instanceof String key) {
                out.put(key, entry.getValue());
            }
        }
        return out;
    }

    private static Object getFirst(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            if (map.containsKey(key)) {
                return map.get(key);
            }
        }
        return null;
    }

    private static String getString(Map<String, Object> map, String... keys) {
        Object value = getFirst(map, keys);
        return value instanceof String s ? s : "";
    }

    private static Boolean getBoolean(Map<String, Object> map, String... keys) {
        Object value = getFirst(map, keys);
        return value instanceof Boolean b ? b : null;
    }

    private static long getLong(Map<String, Object> map, String... keys) {
        Object value = getFirst(map, keys);
        if (value instanceof Number n) {
            return Math.max(0L, n.longValue());
        }
        return 0L;
    }

    private static List<String> getStringList(Map<String, Object> map, String... keys) {
        Object value = getFirst(map, keys);
        if (!(value instanceof List<?> rawList)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(rawList.size());
        for (Object item : rawList) {
            if (item instanceof String s && !s.isBlank()) {
                out.add(s);
            }
        }
        return List.copyOf(out);
    }

    /** Minimal bounded-depth RFC-8259 JSON parser using only JDK standard library types. */
    private static final class MinimalJsonParser {
        private static final int MAX_DEPTH = 32;

        private final String input;
        private int pos;
        private int depth;

        MinimalJsonParser(String input) {
            this.input = input;
        }

        Object parseRoot() {
            skipWhitespace();
            Object value = parseValue();
            skipWhitespace();
            if (pos != input.length()) {
                throw new IllegalArgumentException("unexpected trailing content at offset " + pos);
            }
            return value;
        }

        private Object parseValue() {
            skipWhitespace();
            if (pos >= input.length()) {
                throw new IllegalArgumentException("unexpected end of JSON");
            }
            char c = input.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw new IllegalArgumentException(
                            "unexpected token '" + c + "' at offset " + pos);
                }
            };
        }

        private Map<String, Object> parseObject() {
            enterDepth();
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek('}')) {
                pos++;
                depth--;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (!peek('"')) {
                    throw new IllegalArgumentException("expected object key at offset " + pos);
                }
                String key = parseString();
                skipWhitespace();
                expect(':');
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    depth--;
                    return map;
                } else {
                    throw new IllegalArgumentException("expected ',' or '}' at offset " + pos);
                }
            }
        }

        private List<Object> parseArray() {
            enterDepth();
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek(']')) {
                pos++;
                depth--;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    depth--;
                    return list;
                } else {
                    throw new IllegalArgumentException("expected ',' or ']' at offset " + pos);
                }
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= input.length()) {
                        throw new IllegalArgumentException("unterminated escape sequence");
                    }
                    char esc = input.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > input.length()) {
                                throw new IllegalArgumentException("truncated unicode escape");
                            }
                            String hex = input.substring(pos, pos + 4);
                            pos += 4;
                            sb.append((char) Integer.parseInt(hex, 16));
                        }
                        default ->
                                throw new IllegalArgumentException(
                                        "invalid escape '\\" + esc + "'");
                    }
                } else if (c < 0x20) {
                    throw new IllegalArgumentException("unescaped control character in string");
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated JSON string");
        }

        private Number parseNumber() {
            int start = pos;
            if (peek('-')) {
                pos++;
            }
            int digitsStart = pos;
            while (pos < input.length() && isDigit(input.charAt(pos))) {
                pos++;
            }
            if (pos == digitsStart) {
                throw new IllegalArgumentException("invalid number at offset " + start);
            }
            boolean isFloat = false;
            if (peek('.')) {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < input.length() && isDigit(input.charAt(pos))) {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new IllegalArgumentException("invalid fraction at offset " + start);
                }
            }
            if (pos < input.length() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < input.length()
                        && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < input.length() && isDigit(input.charAt(pos))) {
                    pos++;
                }
                if (pos == expStart) {
                    throw new IllegalArgumentException("invalid exponent at offset " + start);
                }
            }
            String token = input.substring(start, pos);
            if (isFloat) {
                return Double.parseDouble(token);
            }
            try {
                return Long.parseLong(token);
            } catch (NumberFormatException overflow) {
                return Double.parseDouble(token);
            }
        }

        private Object parseLiteral(String literal, Object value) {
            if (!input.regionMatches(pos, literal, 0, literal.length())) {
                throw new IllegalArgumentException(
                        "expected '" + literal.toLowerCase(Locale.ROOT) + "' at offset " + pos);
            }
            pos += literal.length();
            return value;
        }

        private void enterDepth() {
            depth++;
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting exceeds limit of " + MAX_DEPTH);
            }
        }

        private void skipWhitespace() {
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private boolean peek(char expected) {
            return pos < input.length() && input.charAt(pos) == expected;
        }

        private void expect(char expected) {
            if (!peek(expected)) {
                throw new IllegalArgumentException(
                        "expected '" + expected + "' at offset " + pos);
            }
            pos++;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }
}
