package io.github.nyzeep.orchestella.runtime.capability;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable pure-JVM representation of a Guest graphics probe / desktop status receipt
 * ({@code profilectl.py} {@code FEATURE desktop-labwc} / {@code DISPLAY status}).
 *
 * <p>Enforces the W04-08 honesty invariant at construction time: any software/CPU renderer
 * ({@code llvmpipe}, {@code lavapipe}, {@code pixman}, {@code softpipe}, {@code swiftshader},
 * {@code swrast}, {@code software}, {@code cpu}) or unrecognized renderer forces
 * {@code hardwareAccelerated=false} and clears hardware productivity flags even if the incoming
 * payload claimed {@code hardware_accelerated=true}.
 */
public record UmlGpuRuntimeReceipt(
        String renderer,
        String glVersion,
        String vkApiVersion,
        boolean hardwareAccelerated,
        String fallbackReason,
        boolean blenderGl43Supported,
        boolean blenderVk12Supported) {

    public static final String FALLBACK_REASON_EMPTY_GUEST_RECEIPT = "EMPTY_GUEST_RECEIPT";
    public static final String FALLBACK_REASON_MALFORMED_GUEST_RECEIPT = "MALFORMED_GUEST_RECEIPT";

    public UmlGpuRuntimeReceipt {
        renderer = renderer != null ? renderer.trim() : "";
        glVersion = glVersion != null ? glVersion.trim() : "";
        vkApiVersion = vkApiVersion != null ? vkApiVersion.trim() : "";
        fallbackReason = fallbackReason != null ? fallbackReason.trim() : "";

        boolean softwareRenderer = UmlGpuCapabilityEvaluator.isSoftwareRendererToken(renderer);
        UmlGpuCapabilityEvaluator.Tier parsedTier =
                UmlGpuCapabilityEvaluator.Tier.fromWireOrRenderer(renderer);
        boolean honestHardware =
                hardwareAccelerated && !softwareRenderer && parsedTier.isHardwareAccelerated();

        if (!honestHardware) {
            if (hardwareAccelerated) {
                if (fallbackReason.isEmpty()
                        || UmlGpuCapabilityEvaluator.FALLBACK_REASON_NONE.equalsIgnoreCase(
                                fallbackReason)) {
                    fallbackReason =
                            softwareRenderer
                                    ? UmlGpuCapabilityEvaluator
                                            .FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED
                                    : UmlGpuCapabilityEvaluator
                                            .FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE;
                }
            }
            hardwareAccelerated = false;
            blenderGl43Supported = false;
            blenderVk12Supported = false;
        }
    }

    /** Convenience JavaBeans-style alias for {@link #hardwareAccelerated()}. */
    public boolean isHardwareAccelerated() {
        return hardwareAccelerated;
    }

    /** Effective tier derived from the validated hardware state and renderer token. */
    public UmlGpuCapabilityEvaluator.Tier tier() {
        if (!hardwareAccelerated) {
            return UmlGpuCapabilityEvaluator.isSoftwareRendererToken(renderer)
                    ? UmlGpuCapabilityEvaluator.Tier.LLVMPIPE
                    : UmlGpuCapabilityEvaluator.Tier.UNAVAILABLE;
        }
        return UmlGpuCapabilityEvaluator.Tier.fromWireOrRenderer(renderer);
    }

    /** Convenience factory for honest software-fallback receipts. */
    public static UmlGpuRuntimeReceipt softwareFallback(String renderer, String fallbackReason) {
        String safeRenderer = (renderer == null || renderer.isBlank()) ? "llvmpipe" : renderer.trim();
        String safeReason =
                (fallbackReason == null || fallbackReason.isBlank())
                        ? UmlGpuCapabilityEvaluator.FALLBACK_REASON_RUNTIME_FALLBACK
                        : fallbackReason.trim();
        return new UmlGpuRuntimeReceipt(safeRenderer, "", "", false, safeReason, false, false);
    }

    /**
     * Constructs a receipt from a key-value map supporting both {@code profilectl.py} snake_case
     * and Java/Kotlin camelCase keys. Never throws on missing or mistyped entries.
     */
    public static UmlGpuRuntimeReceipt fromMap(Map<String, ?> rawMap) {
        if (rawMap == null || rawMap.isEmpty()) {
            return new UmlGpuRuntimeReceipt(
                    "", "", "", false, FALLBACK_REASON_EMPTY_GUEST_RECEIPT, false, false);
        }
        String renderer = getString(rawMap, "renderer", "graphics_backend", "graphicsBackend");
        String glVersion = getString(rawMap, "gl_version", "glVersion");
        String vkApiVersion = getString(rawMap, "vk_api_version", "vkApiVersion");
        boolean claimedHardware =
                Boolean.TRUE.equals(
                        getBoolean(rawMap, "hardware_accelerated", "hardwareAccelerated"));
        String fallbackReason = getString(rawMap, "fallback_reason", "fallbackReason");

        Boolean explicitGl43 =
                getBoolean(rawMap, "blender_gl43_supported", "blenderGl43Supported");
        Boolean explicitVk12 =
                getBoolean(rawMap, "blender_vk12_supported", "blenderVk12Supported");

        boolean gl43 =
                explicitGl43 != null
                        ? explicitGl43
                        : (claimedHardware && meetsMinVersion(glVersion, 4, 3));
        boolean vk12 =
                explicitVk12 != null
                        ? explicitVk12
                        : (claimedHardware && meetsMinVersion(vkApiVersion, 1, 2));

        return new UmlGpuRuntimeReceipt(
                renderer, glVersion, vkApiVersion, claimedHardware, fallbackReason, gl43, vk12);
    }

    /**
     * Parses a Guest graphics status JSON object using a zero-dependency pure-JDK RFC-8259 parser.
     * Never throws uncaught exceptions; malformed or empty input fails closed.
     */
    public static UmlGpuRuntimeReceipt fromJson(String json) {
        if (json == null || json.isBlank()) {
            return new UmlGpuRuntimeReceipt(
                    "", "", "", false, FALLBACK_REASON_EMPTY_GUEST_RECEIPT, false, false);
        }
        try {
            Object parsed = new MinimalJsonParser(json).parseRoot();
            if (!(parsed instanceof Map<?, ?> rawMap)) {
                return new UmlGpuRuntimeReceipt(
                        "", "", "", false, FALLBACK_REASON_MALFORMED_GUEST_RECEIPT, false, false);
            }
            Map<String, Object> stringMap = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                if (entry.getKey() instanceof String key) {
                    stringMap.put(key, entry.getValue());
                }
            }
            return fromMap(stringMap);
        } catch (RuntimeException parseFailure) {
            return new UmlGpuRuntimeReceipt(
                    "", "", "", false, FALLBACK_REASON_MALFORMED_GUEST_RECEIPT, false, false);
        }
    }

    private static Object getFirst(Map<String, ?> map, String... keys) {
        for (String key : keys) {
            if (map.containsKey(key)) {
                return map.get(key);
            }
        }
        return null;
    }

    private static String getString(Map<String, ?> map, String... keys) {
        Object value = getFirst(map, keys);
        return value instanceof String s ? s : "";
    }

    private static Boolean getBoolean(Map<String, ?> map, String... keys) {
        Object value = getFirst(map, keys);
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            String norm = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(norm) || "1".equals(norm)) {
                return Boolean.TRUE;
            }
            if ("false".equals(norm) || "0".equals(norm)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static boolean meetsMinVersion(String versionText, int minMajor, int minMinor) {
        if (versionText == null || versionText.isBlank()) {
            return false;
        }
        int len = versionText.length();
        int i = 0;
        while (i < len && !Character.isDigit(versionText.charAt(i))) {
            i++;
        }
        if (i >= len) {
            return false;
        }
        int majorStart = i;
        while (i < len && Character.isDigit(versionText.charAt(i))) {
            i++;
        }
        if (i >= len || versionText.charAt(i) != '.') {
            return false;
        }
        int major;
        try {
            major = Integer.parseInt(versionText.substring(majorStart, i));
        } catch (NumberFormatException overflow) {
            return false;
        }
        i++; // skip '.'
        int minorStart = i;
        while (i < len && Character.isDigit(versionText.charAt(i))) {
            i++;
        }
        if (minorStart == i) {
            return false;
        }
        int minor;
        try {
            minor = Integer.parseInt(versionText.substring(minorStart, i));
        } catch (NumberFormatException overflow) {
            return false;
        }
        return major > minMajor || (major == minMajor && minor >= minMinor);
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
                throw new IllegalArgumentException("expected '" + literal + "' at offset " + pos);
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
