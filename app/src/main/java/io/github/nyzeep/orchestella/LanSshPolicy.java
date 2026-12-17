package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.contract.PortForwardingRule;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Explicit, per-launch SSH consent. No wildcard, DNS or persisted LAN rules. */
final class LanSshPolicy {
    private static final Pattern KEY = Pattern.compile(
            "ssh-ed25519[ \\t]+([A-Za-z0-9+/]{68})(?:[ \\t]+[^\\p{Cntrl}]{0,256})?");
    private static final byte[] ED25519 = "ssh-ed25519".getBytes(StandardCharsets.US_ASCII);

    private LanSshPolicy() {}

    static final class Access {
        final String account;
        final int port;
        final String encodedKey;
        final String fingerprint;

        Access(String user, int port, String publicKey) {
            if (user == null || !user.matches("[a-z_][a-z0-9_-]{0,30}") || user.equals("root")) {
                throw new IllegalArgumentException("请填写实例里已有的普通用户名，不能使用 root");
            }
            if (port < 1024 || port > 65535 || PortForwardingRule.isReservedHostPort(port)) {
                throw new IllegalArgumentException("端口须为 1024–65535，3632 和 3633 已保留");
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
            account = user;
            this.port = port;
            encodedKey = raw; // No options, comments, filenames or user-supplied commands.
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(binary);
                fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }

        private static IllegalArgumentException badKey() {
            return new IllegalArgumentException("仅接受一行 ssh-ed25519 公钥（.pub），不要粘贴私钥");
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

        private static int minPrefix(Inet4Address address) {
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

        private static int bits(InetAddress address) {
            return ByteBuffer.wrap(address.getAddress()).getInt();
        }
    }
}
