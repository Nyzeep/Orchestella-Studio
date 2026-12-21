package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/** One bounded project per private PTY. ProjectRules validates both sides of this adapter. */
final class TerminalProjectProtocol {
    private static final int WIDTH = 1024;
    private static final int MAX_PATH = ProjectRules.DEPTH * 61 - 1;
    private static final int MAX_PACKET = ProjectRules.TOTAL + ProjectRules.COUNT * (8 + MAX_PATH);
    private static final String PREFIX = "OE_PROJECT:";
    private static final String INVALID = "未能确认项目传输结果。请检查 /mnt/exchange 和实例状态，再重试。";
    private static final String CHANGED = "终端会话已切换或传输已中断。请核对原实例中的项目。";
    private static final String VERIFY = "项目内容有变化或校验失败。请暂停编辑后重试。";
    private static final String TOOLS = "项目交换需要 stty 和 python3，或 sh、GNU 核心工具与 find。请检查 Linux 工具，或使用单文件交换。";

    // Only the fixed helper with this build's digest can run. No project data, names or
    // credentials in shell arguments. Split the marker so login-shell echo cannot match it.
    private static final String PREPARE = "exec /bin/sh -c 'PATH=/usr/bin:/bin; export PATH; "
            + "if ! stty -echo -echonl icanon icrnl || [ ! -x /usr/bin/env ]; then "
            + "printf \"\\n%s%s\\n\" OE_PROJECT: ETOOLS; exit 1; fi; "
            + "if [ ! -x /usr/bin/python3 ] || ! /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C "
            + "/usr/bin/python3 -ISB -c \"import base64,hashlib,ctypes,fcntl,re,signal,stat,struct; "
            + "ctypes.CDLL(None).renameat2\" >/dev/null 2>&1; then printf \"\\n%s%s\\n\" OE_PROJECT: SHELL; "
            + "exec /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /bin/sh -s -- /mnt 2>/dev/null; fi; "
            + "exec /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /usr/bin/python3 -ISBu -c \"$1\" /mnt 2>/dev/null' sh '"
            + "import base64,hashlib,sys; print(\"\\nOE_PROJECT:\"+\"BOOT\"); "
            + "read=lambda: print(\"OE_PROJECT:NEXT\") or sys.stdin.buffer.readline(1026); "
            + "code=base64.b64decode(b\"\".join(read() for _ in range(%ROWS%))); "
            + "hashlib.sha256(code).hexdigest()==\"%SUM%\" or sys.exit(1); exec(code)'\r";

    private final InputStream input;
    private final OutputStream output;
    private final BooleanSupplier current;
    private int remaining = 16384;

    TerminalProjectProtocol(InputStream input, OutputStream output, BooleanSupplier current) {
        this.input = new BufferedInputStream(input);
        this.output = output;
        this.current = current;
    }

    void publish(String name, Map<String, byte[]> entries) throws IOException {
        byte[] packet = encode(entries);
        String digest = digest(packet);
        begin("PUT", name, " " + packet.length + " " + digest);
        sendRows(Base64.getEncoder().encodeToString(packet));
        expect("VERIFIED " + digest);
        send("PUBLISH\n");
        expect("DONE");
        checkCurrent();
    }

    Map<String, byte[]> snapshot(String name) throws IOException {
        begin("GET", name, "");
        String[] header = line().split(" ", -1);
        if (header.length != 3 || !header[0].equals(PREFIX + "DATA")
                || !header[1].matches("0|[1-9][0-9]{0,5}") || !header[2].matches("[0-9a-f]{64}")) {
            throw new ProjectProblem(INVALID);
        }
        int size = Integer.parseInt(header[1]);
        if (size > MAX_PACKET) throw new ProjectProblem(INVALID);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(size);
        while (bytes.size() < size) {
            send("NEXT\n");
            String row = line();
            byte[] part;
            try {
                part = Base64.getDecoder().decode(row);
            } catch (IllegalArgumentException badRow) {
                throw new ProjectProblem(VERIFY);
            }
            if (part.length != Math.min(WIDTH / 4 * 3, size - bytes.size())
                    || !Base64.getEncoder().encodeToString(part).equals(row)) throw new ProjectProblem(VERIFY);
            bytes.write(part);
        }
        byte[] packet = bytes.toByteArray();
        if (!digest(packet).equals(header[2])) throw new ProjectProblem(VERIFY);
        Map<String, byte[]> entries = decode(packet);
        send("CHECK\n");
        expect("DONE");
        checkCurrent();
        return entries;
    }

    // Same sorted, network-order records as ProjectRules.digest: two i32 lengths
    // (-1 = directory), ASCII path, bytes. The hash covers the entire hierarchy.
    private static byte[] encode(Map<String, byte[]> entries) throws IOException {
        ProjectRules.INSTANCE.check(entries);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        for (var entry : new TreeMap<>(entries).entrySet()) { // parents before children
            String path = entry.getKey();
            byte[] data = entry.getValue();
            out.writeInt(path.length());
            out.writeInt(data == null ? -1 : data.length);
            out.writeBytes(path);
            if (data != null) out.write(data);
        }
        return bytes.toByteArray();
    }

    private static Map<String, byte[]> decode(byte[] packet) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        ByteBuffer in = ByteBuffer.wrap(packet);
        while (in.hasRemaining()) {
            if (in.remaining() < 8 || entries.size() == ProjectRules.COUNT) throw new ProjectProblem(INVALID);
            int length = in.getInt();
            int size = in.getInt();
            if (length < 1 || length > MAX_PATH || size < -1 || size > ProjectRules.EACH
                    || length + Math.max(0, size) > in.remaining()) throw new ProjectProblem(INVALID);
            byte[] path = new byte[length];
            in.get(path);
            String key = new String(path, US_ASCII);
            // Never let an exact duplicate disappear into Map before ProjectRules checks it.
            if (entries.containsKey(key)) throw new ProjectProblem(INVALID);
            byte[] data = size < 0 ? null : new byte[size];
            if (data != null) in.get(data);
            entries.put(key, data);
        }
        ProjectRules.INSTANCE.check(entries);
        return entries;
    }

    private void begin(String method, String name, String meta) throws IOException {
        ProjectRules.INSTANCE.checkRoot(name);
        byte[] code = TerminalProjectGuest.PROGRAM.getBytes(US_ASCII);
        String program = Base64.getEncoder().encodeToString(code);
        send(PREPARE.replace("%ROWS%", Integer.toString((program.length() + WIDTH - 1) / WIDTH))
                .replace("%SUM%", digest(code)));
        String boot;
        do {
            // A login shell may emit OSC 133 with the base64-encoded command before
            // BOOT/SHELL. It is not a data row. Keep the 16 KiB total bootstrap limit.
            boot = line(4096);
        } while (!boot.equals(PREFIX + "BOOT") && !boot.equals(PREFIX + "SHELL"));
        remaining = MAX_PACKET * 2;
        if (boot.equals(PREFIX + "SHELL")) {
            code = TerminalProjectShell.PROGRAM.trim().getBytes(US_ASCII);
            program = Base64.getEncoder().encodeToString(code);
            send(TerminalProjectShell.LOADER.replace("%ROWS%", Integer.toString((program.length() + WIDTH - 1) / WIDTH))
                    .replace("%SUM%", digest(code)));
        }
        sendRows(program);
        expect("READY");
        String request = method + " " + name;
        send(request + " " + digest(request.getBytes(US_ASCII)) + meta + "\n");
    }

    private void sendRows(String data) throws IOException {
        for (int start = 0; start < data.length(); start += WIDTH) {
            expect("NEXT");
            send(data.substring(start, Math.min(start + WIDTH, data.length())) + "\n");
        }
    }

    private void checkCurrent() throws IOException {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) throw new ProjectProblem(CHANGED);
    }

    private void send(String text) throws IOException {
        checkCurrent();
        output.write(text.getBytes(US_ASCII));
        output.flush();
    }

    private void expect(String marker) throws IOException {
        if (!line().equals(PREFIX + marker)) throw new ProjectProblem(INVALID);
    }

    private String line() throws IOException {
        return line(WIDTH + 1);
    }

    private String line(int limit) throws IOException {
        StringBuilder text = new StringBuilder();
        while (--remaining >= 0 && text.length() <= limit) {
            int c = input.read();
            if (c < 0) throw new ProjectProblem(INVALID);
            if (c != '\n') {
                text.append((char) c);
                continue;
            }
            String row = text.toString();
            if (row.endsWith("\r")) row = row.substring(0, row.length() - 1);
            if (!row.startsWith(PREFIX + "E")) return row;
            throw new ProjectProblem(switch (row.substring(PREFIX.length())) {
                case "ETOOLS" -> TOOLS;
                case "EBASE" -> "请检查 /mnt 和 /mnt/exchange 的权限。目录不能是链接，也不能允许其他账号写入。";
                case "EEXISTS" -> "Linux 已有同名项目、文件或链接。请换一个项目名。";
                case "EMISSING" -> "未找到 Linux 项目。请检查 /mnt/exchange 下的目录名和大小写。";
                case "EUNSAFE" -> "请检查目录权限、名称和大小写冲突。项目不能含 .git、.ssh、.env、链接或特殊文件。";
                case "ESIZE" -> "项目最多 64 项、6 层路径。单文件最多 64 KiB，文件合计最多 192 KiB。";
                case "EVERIFY" -> VERIFY;
                case "EIO" -> "Linux 读写失败。请检查权限、可用空间和文件系统的原子重命名支持。";
                default -> INVALID;
            });
        }
        throw new ProjectProblem(INVALID);
    }

    private static String digest(byte[] bytes) {
        try {
            StringBuilder hex = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                hex.append(Integer.toHexString((b & 255) | 256), 1, 3);
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
