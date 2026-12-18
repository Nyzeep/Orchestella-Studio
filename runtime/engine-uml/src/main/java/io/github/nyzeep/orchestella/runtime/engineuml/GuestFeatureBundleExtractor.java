package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the canonical {@code install_guest_optional_features} payload embedded in {@code guest_init}.
 *
 * <p>Extracting these exact files from {@code guest_init} gives native-systemd UML provisioning
 * (Debian, and later Ubuntu) and the old-rootfs component upgrader the same signed-path scripts
 * and {@code inputs.json} as the QEMU runtime without duplicating guest Python scripts in Java.
 */
public final class GuestFeatureBundleExtractor {

    private static final Pattern HEREDOC_START_PATTERN = Pattern.compile(
            "^\\s*cat > \"\\$1/usr/local/lib/orchestella/([A-Za-z0-9._-]+)\\.next\" <<'(ORCHESTELLA_FEATURE_[0-9A-F]+)' \\|\\| return 1$");
    private static final Pattern CHMOD_PATTERN = Pattern.compile(
            "^\\s*chmod (0[0-7]{3}) \"\\$1/usr/local/lib/orchestella/([A-Za-z0-9._-]+)\\.next\" \\|\\| return 1$");
    private static final Pattern MV_PATTERN = Pattern.compile(
            "^\\s*mv \"\\$1/usr/local/lib/orchestella/([A-Za-z0-9._-]+)\\.next\" \"\\$1/usr/local/lib/orchestella/([A-Za-z0-9._-]+)\" \\|\\| return 1$");

    public static final Set<String> REQUIRED_FILES = Set.of(
            "profilectl",
            "profilectl.py",
            "inputs.json",
            "bootstrap-python.sh",
            "feature-session.py",
            "orchestella-clipboard-agent",
            "rootless-probe.py",
            "display-relay.py",
            "audio-relay.py",
            "desktop-labwc-rc.xml",
            "desktop-labwc-menu.xml",
            "desktop-pulse-default.pa",
            "orchestella-desktop-launch.sh");

    private GuestFeatureBundleExtractor() {}

    /** Immutable representation of a single extracted guest feature file. */
    public record ExtractedFile(String fileName, int modeOctal, byte[] content, String sha256) {
        public ExtractedFile {
            Objects.requireNonNull(fileName, "fileName");
            if (fileName.isBlank() || fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
                throw new IllegalArgumentException("unsafe feature fileName: " + fileName);
            }
            if (modeOctal != 0755 && modeOctal != 0644) {
                throw new IllegalArgumentException("unsupported mode for " + fileName + ": 0" + Integer.toOctalString(modeOctal));
            }
            content = Objects.requireNonNull(content, "content").clone();
            sha256 = Objects.requireNonNull(sha256, "sha256");
        }

        @Override
        public byte[] content() {
            return content.clone();
        }
    }

    /** Extracted feature file collection paired with the SHA-256 of the sorted bundle manifest. */
    public record Bundle(List<ExtractedFile> files, String bundleSha256) {
        public Bundle {
            files = List.copyOf(Objects.requireNonNull(files, "files"));
            bundleSha256 = Objects.requireNonNull(bundleSha256, "bundleSha256");
        }

        /** Returns an immutable map keyed by feature file name. */
        public Map<String, ExtractedFile> byName() {
            Map<String, ExtractedFile> map = new LinkedHashMap<>();
            for (ExtractedFile file : files) {
                map.put(file.fileName(), file);
            }
            return Map.copyOf(map);
        }
    }

    /** Extracts all required guest feature files from UTF-8 {@code guest_init} text. */
    public static Bundle extractUtf8(String guestInitContent) throws IOException {
        Objects.requireNonNull(guestInitContent, "guestInitContent");
        return extract(new ByteArrayInputStream(guestInitContent.getBytes(StandardCharsets.UTF_8)));
    }

    /** Extracts and SHA-256 verifies all required guest feature files from a {@code guest_init} stream. */
    public static Bundle extract(InputStream guestInitStream) throws IOException {
        Objects.requireNonNull(guestInitStream, "guestInitStream");
        BufferedReader reader = new BufferedReader(new InputStreamReader(guestInitStream, StandardCharsets.UTF_8));
        Map<String, ExtractedFile> collected = new LinkedHashMap<>();
        boolean inFunction = false;
        String line;
        while ((line = reader.readLine()) != null) {
            if (!inFunction) {
                if ("install_guest_optional_features() {".equals(line.trim())) {
                    inFunction = true;
                }
                continue;
            }
            if ("}".equals(line.trim())) {
                break;
            }
            Matcher startMatcher = HEREDOC_START_PATTERN.matcher(line);
            if (!startMatcher.matches()) {
                continue;
            }
            String fileName = startMatcher.group(1);
            String delimiter = startMatcher.group(2);
            if (collected.containsKey(fileName)) {
                throw new IOException("duplicate feature entry in guest_init: " + fileName);
            }
            StringBuilder body = new StringBuilder();
            boolean closed = false;
            String inner;
            while ((inner = reader.readLine()) != null) {
                if (delimiter.equals(inner)) {
                    closed = true;
                    break;
                }
                body.append(inner).append('\n');
            }
            if (!closed) {
                throw new IOException("unterminated feature heredoc in guest_init for " + fileName);
            }
            String chmodLine = reader.readLine();
            String mvLine = reader.readLine();
            if (chmodLine == null || mvLine == null) {
                throw new IOException("missing chmod/mv lines after feature heredoc for " + fileName);
            }
            Matcher chmodMatcher = CHMOD_PATTERN.matcher(chmodLine);
            Matcher mvMatcher = MV_PATTERN.matcher(mvLine);
            if (!chmodMatcher.matches() || !fileName.equals(chmodMatcher.group(2))) {
                throw new IOException("unexpected chmod line for feature " + fileName + ": " + chmodLine);
            }
            if (!mvMatcher.matches()
                    || !fileName.equals(mvMatcher.group(1))
                    || !fileName.equals(mvMatcher.group(2))) {
                throw new IOException("unexpected mv line for feature " + fileName + ": " + mvLine);
            }
            int mode = Integer.parseInt(chmodMatcher.group(1), 8);
            byte[] contentBytes = body.toString().getBytes(StandardCharsets.UTF_8);
            collected.put(fileName, new ExtractedFile(fileName, mode, contentBytes, sha256Hex(contentBytes)));
        }

        if (!inFunction) {
            throw new IOException("guest_init missing install_guest_optional_features() block");
        }
        for (String required : REQUIRED_FILES) {
            if (!collected.containsKey(required)) {
                throw new IOException("guest_init missing required feature file: " + required);
            }
        }
        List<ExtractedFile> ordered = new ArrayList<>(collected.values());
        List<ExtractedFile> sortedForDigest = ordered.stream()
                .sorted(Comparator.comparing(ExtractedFile::fileName))
                .toList();
        StringBuilder digestManifest = new StringBuilder();
        for (ExtractedFile file : sortedForDigest) {
            digestManifest
                    .append(file.fileName())
                    .append(":0")
                    .append(Integer.toOctalString(file.modeOctal()))
                    .append(':')
                    .append(file.sha256())
                    .append('\n');
        }
        String bundleSha256 = sha256Hex(digestManifest.toString().getBytes(StandardCharsets.UTF_8));
        return new Bundle(ordered, bundleSha256);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = Character.forDigit(v >>> 4, 16);
            out[i * 2 + 1] = Character.forDigit(v & 0x0F, 16);
        }
        return new String(out);
    }
}
