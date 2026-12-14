package io.github.nyzeep.orchestella;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Properties;

/** Only accept the bounded ARM64 guest program embedded in this application's APK. */
final class GuestTerminalPayload {
    static final String NAME = "terminal_pty_guest";

    private GuestTerminalPayload() {}

    static byte[] load(Context context) {
        if (context == null) return null;
        try (InputStream binary = PackagedAssetStreams.openResource(context, NAME);
                InputStream record = PackagedAssetStreams.openResource(context, NAME + ".properties")) {
            if (binary == null || record == null) return null;
            return verify(binary, record);
        } catch (IOException | RuntimeException unavailable) {
            return null; // a stripped build must keep its primary console
        }
    }

    static byte[] verify(InputStream binary, InputStream record) throws IOException {
        Properties manifest = new Properties();
        manifest.load(record);
        if (!"1".equals(manifest.getProperty("schema"))
                || !"guest-assets/agent/terminal-pty.c".equals(manifest.getProperty("source"))
                || !manifest.getProperty("source_sha256", "").matches("[0-9a-f]{64}")) {
            throw new IOException("invalid terminal payload manifest");
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] bytes = new byte[8192];
        int n;
        while ((n = binary.read(bytes)) >= 0) {
            if (n == 0 || buffer.size() + n > 524288) throw new IOException("invalid terminal payload size");
            buffer.write(bytes, 0, n);
        }
        byte[] result = buffer.toByteArray();
        if (result.length < 64 || result[0] != 127 || result[1] != 'E' || result[2] != 'L'
                || result[3] != 'F' || result[4] != 2 || result[5] != 1 || result[16] != 2
                || result[17] != 0 || (result[18] & 255) != 183 || result[19] != 0) {
            throw new IOException("expected ARM64 guest executable");
        }
        try {
            StringBuilder hash = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(result)) {
                hash.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            if (!hash.toString().equals(manifest.getProperty("sha256"))) {
                throw new IOException("terminal payload digest mismatch");
            }
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 unavailable", impossible);
        }
        return result;
    }
}
