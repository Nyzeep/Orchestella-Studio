package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Explicit, per-launch SSH consent. No wildcard, DNS or persisted LAN rules. */
final class LanSshPolicy {
    static final int MIN_MAX_CLIENTS = 1;
    static final int MAX_MAX_CLIENTS = 16;
    static final int DEFAULT_MAX_CLIENTS = 8;

    static final long MIN_IDLE_TIMEOUT_MS = 60_000L;
    static final long MAX_IDLE_TIMEOUT_MS = 3_600_000L;
    static final long DEFAULT_IDLE_TIMEOUT_MS = 600_000L;

    static final int MAX_PERMIT_OPEN_TARGETS = 16;

    private static final Pattern KEY = Pattern.compile(
            "ssh-ed25519[ \\t]+([A-Za-z0-9+/]{68})(?:[ \\t]+[^\\p{Cntrl}]{0,256})?");
    private static final Pattern PERMIT_OPEN_PATTERN = Pattern.compile(
            "^127\\.0\\.0\\.1:([1-9][0-9]{0,4})$");
    private static final Pattern CIDR_PATTERN = Pattern.compile(
            "^(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})/(\\d{1,2})$");
    private static final byte[] ED25519 = "ssh-ed25519".getBytes(StandardCharsets.US_ASCII);

    private LanSshPolicy() {}

    static final class Access {
        final String account;
        final int port;
        final String encodedKey;
        final String fingerprint;
        final boolean allowTcpForwarding;
        final List<String> permitOpenTargets;
        final int maxClients;
        final long idleTimeoutMs;
        final boolean autoResumeOnRestart;
        final List<CidrBlock> allowedSubnets;

        Access(String user, int port, String publicKey) {
            this(user, port, publicKey, false, Collections.emptyList(),
                    DEFAULT_MAX_CLIENTS, DEFAULT_IDLE_TIMEOUT_MS, false, Collections.emptyList());
        }

        Access(
                String user,
                int port,
                String publicKey,
                boolean allowTcpForwarding,
                List<String> permitOpenTargets,
                int maxClients,
                long idleTimeoutMs,
                boolean autoResumeOnRestart,
                List<String> allowedSubnets) {
            if (user == null || !user.matches("[a-z_][a-z0-9_-]{0,30}") || user.equals("root")) {
                throw new IllegalArgumentException("请填写实例里已有的普通用户名，不能使用 root");
            }
            if (port < 1024 || port > 65535 || PortForwardingRule.isReservedHostPort(port)) {
                throw new IllegalArgumentException("端口须为 1024–65535，3632 和 3633 已保留");
            }
            if (maxClients < MIN_MAX_CLIENTS || maxClients > MAX_MAX_CLIENTS) {
                throw new IllegalArgumentException(
                        "最大并发连接数须在 " + MIN_MAX_CLIENTS + "–" + MAX_MAX_CLIENTS + " 之间");
            }
            if (idleTimeoutMs < MIN_IDLE_TIMEOUT_MS || idleTimeoutMs > MAX_IDLE_TIMEOUT_MS) {
                throw new IllegalArgumentException("空闲超时须在 60–3600 秒之间");
            }
            if (publicKey == null || publicKey.length() > 512) throw badKey();
            Matcher match = KEY.matcher(publicKey.trim());
            if (!match.matches()) throw badKey();
            String raw = match.group(1);
            byte[] binary = Base64.getDecoder().decode(raw);
            ByteBuffer wire = ByteBuffer.wrap(binary);
            byte[] name = new byte[ED25519.length];
            if (binary.length != 51 || wire.getInt() != name.length) throw badKey();
            wire.get(name);
            if (!Arrays.equals(name, ED25519) || wire.getInt() != 32 || wire.remaining() != 32) {
                throw badKey();
            }

            List<String> validatedTargets = validatePermitOpenTargets(allowTcpForwarding, permitOpenTargets);
            List<CidrBlock> validatedSubnets = validateAllowedSubnets(allowedSubnets);

            account = user;
            this.port = port;
            encodedKey = raw; // No options, comments, filenames or user-supplied commands.
            this.allowTcpForwarding = allowTcpForwarding;
            this.permitOpenTargets = validatedTargets;
            this.maxClients = maxClients;
            this.idleTimeoutMs = idleTimeoutMs;
            this.autoResumeOnRestart = autoResumeOnRestart;
            this.allowedSubnets = validatedSubnets;
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(binary);
                fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }

        boolean permitsPeer(Subnet activeSubnet, InetAddress peer) {
            if (activeSubnet == null || !activeSubnet.permits(peer)) return false;
            if (allowedSubnets.isEmpty()) return true;
            for (CidrBlock block : allowedSubnets) {
                if (block.contains(peer)) return true;
            }
            return false;
        }

        private static List<String> validatePermitOpenTargets(
                boolean allowTcpForwarding, List<String> rawTargets) {
            if (!allowTcpForwarding) {
                return Collections.emptyList();
            }
            if (rawTargets == null || rawTargets.isEmpty()) {
                throw new IllegalArgumentException(
                        "开启 TCP 转发时必须显式指定至少一个 127.0.0.1:<port> 目标");
            }
            Set<String> deduplicated = new LinkedHashSet<>();
            for (String candidate : rawTargets) {
                if (candidate == null) {
                    throw new IllegalArgumentException("转发目标不能为空");
                }
                String trimmed = candidate.trim();
                Matcher m = PERMIT_OPEN_PATTERN.matcher(trimmed);
                if (!m.matches()) {
                    throw new IllegalArgumentException(
                            "仅允许显式 127.0.0.1:<port> 目标，禁止通配或任意主机转发");
                }
                int targetPort;
                try {
                    targetPort = Integer.parseInt(m.group(1));
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("无效的转发目标端口：" + trimmed);
                }
                if (targetPort < 1 || targetPort > 65535
                        || PortForwardingRule.isReservedHostPort(targetPort)) {
                    throw new IllegalArgumentException(
                            "转发目标端口须为 1–65535 且不可为保留端口 3632/3633");
                }
                deduplicated.add("127.0.0.1:" + targetPort);
                if (deduplicated.size() > MAX_PERMIT_OPEN_TARGETS) {
                    throw new IllegalArgumentException(
                            "最多允许配置 " + MAX_PERMIT_OPEN_TARGETS + " 个 PermitOpen 转发目标");
                }
            }
            return Collections.unmodifiableList(new ArrayList<>(deduplicated));
        }

        private static List<CidrBlock> validateAllowedSubnets(List<String> rawSubnets) {
            if (rawSubnets == null || rawSubnets.isEmpty()) {
                return Collections.emptyList();
            }
            List<CidrBlock> parsed = new ArrayList<>(rawSubnets.size());
            for (String raw : rawSubnets) {
                if (raw == null || raw.trim().isEmpty()) {
                    throw new IllegalArgumentException("子网白名单规则不能为空");
                }
                parsed.add(CidrBlock.parse(raw.trim()));
            }
            return Collections.unmodifiableList(parsed);
        }

        private static IllegalArgumentException badKey() {
            return new IllegalArgumentException("仅接受一行 ssh-ed25519 公钥（.pub），不要粘贴私钥");
        }
    }

    /** Validated RFC1918 CIDR range for optional peer allowlisting. */
    static final class CidrBlock {
        final String canonical;
        private final int networkBits;
        private final int mask;

        private CidrBlock(String canonical, int networkBits, int mask) {
            this.canonical = canonical;
            this.networkBits = networkBits;
            this.mask = mask;
        }

        static CidrBlock parse(String cidr) {
            Matcher m = CIDR_PATTERN.matcher(cidr);
            if (!m.matches()) {
                throw new IllegalArgumentException("子网格式须为 IPv4 CIDR，例如 192.168.1.0/24");
            }
            InetAddress addr;
            try {
                addr = InetAddress.getByName(m.group(1));
            } catch (UnknownHostException ex) {
                throw new IllegalArgumentException("无效的 IPv4 地址：" + cidr);
            }
            if (!(addr instanceof Inet4Address) || !addr.isSiteLocalAddress()) {
                throw new IllegalArgumentException("允许的客户端子网必须是 RFC1918 私有网段");
            }
            int prefix = Integer.parseInt(m.group(2));
            int minPrefix = Subnet.minPrefix((Inet4Address) addr);
            if (prefix < minPrefix || prefix > 32) {
                throw new IllegalArgumentException("子网掩码前缀须在 " + minPrefix + "–32 之间");
            }
            int mask = prefix == 0 ? 0 : (-1 << (32 - prefix));
            int network = Subnet.bits(addr) & mask;
            byte[] normBytes = ByteBuffer.allocate(4).putInt(network).array();
            try {
                InetAddress normAddr = InetAddress.getByAddress(normBytes);
                return new CidrBlock(normAddr.getHostAddress() + "/" + prefix, network, mask);
            } catch (UnknownHostException impossible) {
                throw new AssertionError(impossible);
            }
        }

        boolean contains(InetAddress peer) {
            if (!(peer instanceof Inet4Address) || !peer.isSiteLocalAddress()) return false;
            return (Subnet.bits(peer) & mask) == networkBits;
        }
    }

    /** Restrict both the local endpoint and remote peer to one private IPv4 subnet. */
    static final class Subnet {
        final Inet4Address address;
        final int prefix;
        private final int mask;
        private final int network;

        Subnet(Inet4Address address, int prefix) {
            if (address == null || !address.isSiteLocalAddress() || prefix > 30
                    || prefix < minPrefix(address)) {
                throw new IllegalArgumentException("需要局域网私有 IPv4 地址和有效子网");
            }
            this.address = address;
            this.prefix = prefix;
            mask = -1 << (32 - prefix);
            int local = bits(address);
            network = local & mask;
            if (!isHost(local)) throw new IllegalArgumentException("网络地址或广播地址不可用");
        }

        static int minPrefix(Inet4Address address) {
            int first = address.getAddress()[0] & 255;
            return first == 10 ? 8 : first == 172 ? 12 : 16;
        }

        boolean permits(InetAddress peer) {
            return peer instanceof Inet4Address && peer.isSiteLocalAddress()
                    && !address.equals(peer) && isHost(bits(peer));
        }

        private boolean isHost(int ip) {
            return (ip & mask) == network && ip != network && ip != (network | ~mask);
        }

        static int bits(InetAddress address) {
            return ByteBuffer.wrap(address.getAddress()).getInt();
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof Subnet)) return false;
            Subnet other = (Subnet) obj;
            return prefix == other.prefix && Objects.equals(address, other.address);
        }

        @Override
        public int hashCode() {
            return Objects.hash(address, prefix);
        }
    }
}
