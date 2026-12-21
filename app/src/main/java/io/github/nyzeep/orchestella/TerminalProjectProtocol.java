package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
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
    // At most 32 full 4 KiB mux frames in flight, out of 128 shared writer slots
    // and 256 receive slots per child. Never queue a whole project on the hub.
    static final int WINDOW = 128 * 1024;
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
            + "if ! stty -echo -echonl raw -iexten -ixoff min 1 time 0 || [ ! -x /usr/bin/env ]; then "
            + "printf \"\\n%s%s\\n\" OE_PROJECT: ETOOLS; exit 1; fi; "
            + "if [ ! -x /usr/bin/python3 ] || ! /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C "
            + "/usr/bin/python3 -ISB -c \"import base64,hashlib,ctypes,fcntl,re,signal,stat,struct; "
            + "ctypes.CDLL(None).renameat2\" >/dev/null 2>&1; then printf \"\\n%s%s\\n\" OE_PROJECT: SHELL; "
            + "exec /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /bin/sh -s -- /mnt 2>/dev/null; fi; "
            + "exec /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /usr/bin/python3 -ISBu -c \"$1\" /mnt 2>/dev/null' sh '"
            + "import base64,hashlib,sys; print(\"\\nOE_PROJECT:\"+\"BOOT\"); "
            + "code=base64.b64decode(sys.stdin.buffer.read(%LENGTH%),validate=True); "
            + "hashlib.sha256(code).hexdigest()==\"%SUM%\" or sys.exit(1); exec(code)'\r";

    private final DataInputStream input;
    private final OutputStream output;
    private final BooleanSupplier current;
    private int remaining = 16384;

    TerminalProjectProtocol(InputStream input, OutputStream output, BooleanSupplier current) {
        this.input = new DataInputStream(new BufferedInputStream(input));
        this.output = output;
        this.current = current;
    }

    void publish(String name, Map<String, byte[]> entries) throws IOException {
        ProjectRules.INSTANCE.checkRoot(name);
        ProjectRules.INSTANCE.check(entries);
        Map<String, byte[]> sorted = new TreeMap<>(entries);
        String digest = ProjectRules.INSTANCE.digest(sorted);
        int size = 0;
        for (var entry : sorted.entrySet()) {
            size += 8 + entry.getKey().length() + (entry.getValue() == null ? 0 : entry.getValue().length);
        }
        begin("PUT", name, " " + size + " " + digest);
        // ProjectRules.digest uses sorted network-order records. Coalesce even tiny
        // records so a directory-heavy tree cannot fill the hub with small frames.
        Sender sender = new Sender(size);
        for (var entry : sorted.entrySet()) {
            byte[] path = entry.getKey().getBytes(US_ASCII);
            byte[] data = entry.getValue();
            sender.append(ByteBuffer.allocate(8).putInt(path.length).putInt(data == null ? -1 : data.length).array());
            sender.append(path);
            if (data != null) sender.append(data);
        }
        sender.drain();
        expect("VERIFIED " + digest);
        send("PUBLISH\n");
        expect("DONE");
        checkCurrent();
    }

    Map<String, byte[]> snapshot(String name) throws IOException {
        ProjectRules.INSTANCE.checkRoot(name);
        begin("GET", name, "");
        String[] header = line().split(" ", -1);
        if (header.length != 3 || !header[0].equals(PREFIX + "DATA")
                || !header[1].matches("0|[1-9][0-9]{0,6}") || !header[2].matches("[0-9a-f]{64}")) {
            throw new ProjectProblem(INVALID);
        }
        int size = Integer.parseInt(header[1]);
        if (size > MAX_PACKET) throw new ProjectProblem(INVALID);
        Map<String, byte[]> entries = new Receiver(size).decode();
        if (!ProjectRules.INSTANCE.digest(entries).equals(header[2])) throw new ProjectProblem(VERIFY);
        send("CHECK\n");
        expect("DONE");
        checkCurrent();
        return entries;
    }

    private final class Sender {
        private final ByteBuffer block;
        private int sent;

        Sender(int size) {
            block = ByteBuffer.allocate(Math.min(WINDOW, size));
        }

        void append(byte[] bytes) throws IOException {
            for (int pos = 0; pos < bytes.length;) {
                int count = Math.min(block.remaining(), bytes.length - pos);
                block.put(bytes, pos, count);
                pos += count;
                if (!block.hasRemaining()) drain();
            }
        }

        void drain() throws IOException {
            if (block.position() == 0) return;
            expect("NEXT " + sent);
            checkCurrent();
            output.write(block.array(), 0, block.position());
            output.flush();
            sent += block.position();
            block.clear();
        }
    }

    private final class Receiver {
        private final int size;
        private int pos;

        Receiver(int size) { this.size = size; }

        // Read directly into the final arrays. A record, even its header, may
        // straddle a credit boundary. Never interpret file contents as control lines.
        private void fill(byte[] bytes) throws IOException {
            for (int offset = 0; offset < bytes.length;) {
                if (pos % WINDOW == 0) send("NEXT " + pos + "\n");
                int count = Math.min(bytes.length - offset, WINDOW - pos % WINDOW);
                input.readFully(bytes, offset, count);
                offset += count;
                pos += count;
            }
        }

        Map<String, byte[]> decode() throws IOException {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            String previous = "";
            int total = 0;
            while (pos < size) {
                if (size - pos < 8 || entries.size() == ProjectRules.COUNT) throw new ProjectProblem(INVALID);
                ByteBuffer header = ByteBuffer.allocate(8);
                fill(header.array());
                int length = header.getInt();
                int count = header.getInt();
                if (length < 1 || length > MAX_PATH || count < -1 || count > ProjectRules.EACH
                        || length + Math.max(0, count) > size - pos) throw new ProjectProblem(INVALID);
                total += Math.max(0, count);
                if (total > ProjectRules.TOTAL) throw new ProjectProblem(INVALID);
                byte[] path = new byte[length];
                fill(path);
                String key = new String(path, US_ASCII);
                // Keep the wire order canonical for ProjectRules.digest and reject duplicates.
                if (key.compareTo(previous) <= 0) throw new ProjectProblem(INVALID);
                previous = key;
                byte[] data = count < 0 ? null : new byte[count];
                if (data != null) fill(data);
                entries.put(key, data);
            }
            return entries;
        }
    }

    private void begin(String method, String name, String meta) throws IOException {
        byte[] code = TerminalProjectGuest.PROGRAM.getBytes(US_ASCII);
        String program = Base64.getEncoder().encodeToString(code);
        send(PREPARE.replace("%LENGTH%", Integer.toString(program.length()))
                .replace("%SUM%", digest(code)));
        String boot;
        do {
            // The OSC 133 login marker can exceed the control line limit. Allow
            // larger lines only until BOOT/SHELL, still within 16 KiB in total.
            boot = line(4096);
        } while (!boot.equals(PREFIX + "BOOT") && !boot.equals(PREFIX + "SHELL"));
        remaining = 16384; // Control lines only. Binary data has its own exact byte budget.
        if (boot.equals(PREFIX + "SHELL")) {
            code = TerminalProjectShell.PROGRAM.trim().getBytes(US_ASCII);
            program = Base64.getEncoder().encodeToString(code);
            send(TerminalProjectShell.LOADER.replace("%LENGTH%", Integer.toString(program.length()))
                    .replace("%SUM%", digest(code)));
            expect("LOAD");
        }
        send(program);
        expect("READY");
        String request = method + " " + name;
        // Bind the byte count too. A damaged count must fail before either peer
        // can wait for a credit or data the other peer will never send.
        send(request + " " + digest((request + meta).getBytes(US_ASCII)) + meta + "\n");
    }

    static String limits(String script) {
        return script.replace("%WINDOW%", Integer.toString(WINDOW))
                .replace("%COUNT%", Integer.toString(ProjectRules.COUNT))
                .replace("%EACH%", Integer.toString(ProjectRules.EACH))
                .replace("%TOTAL%", Integer.toString(ProjectRules.TOTAL))
                .replace("%DEPTH%", Integer.toString(ProjectRules.DEPTH))
                .replace("%MAX_PATH%", Integer.toString(MAX_PATH))
                .replace("%MAX_PACKET%", Integer.toString(MAX_PACKET));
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
        return line(1025);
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
                case "ESIZE" -> "项目最多 " + ProjectRules.COUNT + " 项、" + ProjectRules.DEPTH
                        + " 层路径。单文件最多 " + ProjectRules.EACH / 1048576 + " MiB，文件合计最多 "
                        + ProjectRules.TOTAL / 1048576 + " MiB。";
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
