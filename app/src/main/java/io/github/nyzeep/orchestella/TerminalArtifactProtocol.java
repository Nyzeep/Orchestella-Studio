package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One read-only artifact on a dedicated PTY. The owner closes the PTY on every exit. */
final class TerminalArtifactProtocol {
    static final long LIMIT = 1L << 30;
    static final int WINDOW = 128 * 1024;
    private static final String PREFIX = "OE_ARTIFACT:";
    // No account, file name or other user input is substituted into the command or code.
    // Keep the loader small enough for a canonical Linux tty and hide its markers from echo.
    private static final String PREPARE = "exec /bin/sh -c 'PATH=/usr/bin:/bin; export PATH; "
            + "if ! stty -echo -echonl raw -iexten -ixoff min 1 time 0 || [ ! -x /usr/bin/python3 ]; then "
            + "printf \"\\n%s%s\\n\" OE_ARTIFACT: ETOOLS; exit 1; fi; "
            + "exec /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /usr/bin/python3 -ISBu -c \"$1\" /mnt 2>/dev/null' sh '"
            + "import base64,hashlib,signal,sys; signal.alarm(120); print(\"\\nOE_ARTIFACT:\"+\"BOOT\"); "
            + "n=%LENGTH%; w=%UPLOAD%; "
            + "part=lambda p: (print(\"OE_ARTIFACT:PART \"+str(p)) if p else None) "
            + "or sys.stdin.buffer.read(min(w,n-p)); "
            + "code=base64.b64decode(b\"\".join(part(p) for p in range(0,n,w)),validate=True); "
            + "hashlib.sha256(code).hexdigest()==\"%SUM%\" or sys.exit(1); exec(code)'\r";

    private final InputStream input;
    private final OutputStream output;
    private final BooleanSupplier current;
    private final int upload;
    private final String account;
    private boolean used;

    TerminalArtifactProtocol(InputStream source, OutputStream sink, BooleanSupplier current,
                             boolean umlSerial, String account) {
        if (account != null && (!umlSerial || !account.matches("[a-z_][a-z0-9_-]{1,15}")
                || account.equals("root") || account.equals("nobody"))) {
            throw new IllegalArgumentException("invalid artifact account");
        }
        this.input = new BufferedInputStream(source);
        this.output = sink;
        this.current = current;
        this.upload = umlSerial ? 2048 : WINDOW;
        this.account = account;
    }

    static void checkPath(String path) throws IOException {
        if (path == null || path.length() > ProjectRules.PATH_BYTES + 1 + ProjectRules.LEAF_BYTES) {
            throw new ProjectProblem("请填写成果文件的相对路径。");
        }
        String[] parts = path.split("/", -1);
        if (parts.length > ProjectRules.DEPTH + 1) throw new ProjectProblem("成果文件路径最多 7 段。");
        for (String part : parts) ProjectRules.INSTANCE.checkRoot(part);
    }

    Source open(String relativePath) throws IOException {
        checkPath(relativePath);
        if (used) throw invalid();
        used = true;
        start();
        String request = UUID.randomUUID() + " " + (account == null ? "-" : account) + " " + relativePath;
        String tag = hex(sha().digest(request.getBytes(UTF_8)));
        send(tag + " " + request + "\n");
        String response = line(160);
        String header = PREFIX + tag + " SIZE ";
        if (!response.startsWith(header)) throw invalid();
        String count = response.substring(header.length());
        if (!count.matches("0|[1-9][0-9]{0,9}")) throw invalid();
        long size = Long.parseLong(count);
        if (size > LIMIT) throw tooLarge();
        return new Source(tag, size);
    }

    /** A short read or close never implies success. Only read() == -1 confirms the snapshot. */
    final class Source extends InputStream {
        private final String tag;
        private final long size;
        private final MessageDigest digest = sha();
        private final byte[] single = new byte[1];
        private long offset;
        private int pending;
        private boolean verified;
        private volatile boolean closed;

        private Source(String tag, long size) {
            this.tag = tag;
            this.size = size;
        }

        long size() { return size; }

        @Override public int read() throws IOException {
            return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
        }

        @Override public int read(byte[] buffer, int start, int length) throws IOException {
            if (start < 0 || length < 0 || start > buffer.length - length) throw new IndexOutOfBoundsException();
            if (closed) throw invalid();
            if (length == 0) return 0;
            try {
                active();
                if (verified) return -1;
                if (offset == size) {
                    send("CHECK " + size + "\n");
                    expect(tag + " DONE " + size + " " + hex(digest.digest()));
                    if (closed) throw invalid();
                    verified = true;
                    return -1;
                }
                if (pending == 0) {
                    send("NEXT " + offset + "\n");
                    expect(tag + " DATA " + offset);
                    pending = (int) Math.min(WINDOW, size - offset);
                }
                int count = input.read(buffer, start, Math.min(pending, length));
                if (count <= 0 || closed) throw invalid();
                active();
                digest.update(buffer, start, count);
                pending -= count;
                offset += count;
                return count;
            } catch (IOException | RuntimeException e) {
                closed = true;
                throw e;
            }
        }

        @Override public void close() { closed = true; }
    }

    private void start() throws IOException {
        byte[] code = TerminalArtifactAgent.PROGRAM.getBytes(US_ASCII);
        String encoded = Base64.getEncoder().encodeToString(code);
        send(PREPARE.replace("%UPLOAD%", Integer.toString(upload))
                .replace("%LENGTH%", Integer.toString(encoded.length())).replace("%SUM%", hex(sha().digest(code))));
        int remaining = 16384;
        while (true) {
            String text = line(Math.min(4096, remaining));
            remaining -= text.length() + 1;
            if (text.equals(PREFIX + "BOOT")) break;
            if (remaining <= 0 || text.startsWith(PREFIX)) throw invalid();
        }
        for (int pos = 0; pos < encoded.length(); pos += upload) {
            if (pos != 0) expect("PART " + pos);
            send(encoded.substring(pos, Math.min(pos + upload, encoded.length())));
        }
        expect("READY");
    }

    private void active() throws IOException {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) {
            throw new InterruptedIOException("成果导出已停止，请重新选择文件。");
        }
    }

    private void send(String text) throws IOException {
        active();
        output.write(text.getBytes(UTF_8));
        output.flush();
        active();
    }

    private String line(int limit) throws IOException {
        active();
        StringBuilder text = new StringBuilder();
        while (text.length() <= limit) {
            int c = input.read();
            if (c < 0) throw invalid();
            if (c != '\n') {
                text.append((char) c);
                continue;
            }
            active();
            String value = text.toString();
            if (value.endsWith("\r")) value = value.substring(0, value.length() - 1);
            return switch (value) {
                case PREFIX + "ESIZE" -> throw tooLarge();
                case PREFIX + "ETOOLS" -> throw new ProjectProblem("请确认 Linux 中已安装 Python 3 和 stty。");
                case PREFIX + "EACCESS" -> throw new ProjectProblem("请核对 Linux 普通用户、文件路径与读取权限，不能使用链接或特殊文件。");
                default -> value;
            };
        }
        throw invalid();
    }

    private void expect(String text) throws IOException {
        if (!line(192).equals(PREFIX + text)) throw invalid();
    }

    private static IOException invalid() {
        return new ProjectProblem("源文件已变化或传输校验失败。请确认实例和文件后重试。");
    }

    private static IOException tooLarge() { return new ProjectProblem("单个成果文件不能超过 1 GiB。"); }

    private static MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(Integer.toHexString((b & 255) | 256), 1, 3);
        return out.toString();
    }
}
