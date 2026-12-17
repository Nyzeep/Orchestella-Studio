package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.*;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/** Synthetic inputs only. No LAN listeners, real SSH servers, keys or user data. */
public class LanSshTest {
    private static final String MARKER = "synthetic-test-session";
    private static final String BANNER = "SSH-2.0-OpenSSH_10.0p1 Debian-1 orch-" + MARKER + "\r\n";

    private static String wire(String algorithm, int size) {
        byte[] bytes = ByteBuffer.allocate(51).putInt(11).put(algorithm.getBytes(US_ASCII))
                .putInt(size).put(new byte[32]).array();
        return Base64.getEncoder().encodeToString(bytes);
    }

    static String publicKey() { return "ssh-ed25519 " + wire("ssh-ed25519", 32); }

    @Test public void keyValidationUsesTheWireTypeAndStripsAllComments() {
        LanSshPolicy.Access valid = new LanSshPolicy.Access("user_1", 1024, publicKey() + " user@test");
        LanSshPolicy.Access other = new LanSshPolicy.Access("user-2", 65535, publicKey() + " $(x);nothing\r\n");
        assertEquals(wire("ssh-ed25519", 32), valid.encodedKey);
        assertEquals(valid.encodedKey, other.encodedKey);
        assertEquals(valid.fingerprint, other.fingerprint);
        assertTrue(valid.fingerprint.matches("SHA256:[A-Za-z0-9+/]{43}"));
        for (String candidate : new String[] { null, "", "not a public key",
                "restrict " + publicKey(), publicKey() + "\n" + publicKey(), publicKey() + "=",
                "ssh-ed25519 " + wire("ssh-ed25518", 32),
                "ssh-ed25519 " + wire("ssh-ed25519", 31), "ssh-rsa " + wire("ssh-ed25519", 32) }) {
            assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access("user", 2222, candidate));
        }
    }

    @Test public void accountCannotChooseRootInjectArgumentsOrUseReservedPorts() {
        for (String user : new String[] {null, "", "root", "-root", "1foo", "a b", "a;id",
                "name\nx", "$user", "user@host", "X", "a".repeat(32)}) {
            assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access(user, 2222, publicKey()));
        }
        for (int port : new int[] {-1, 0, 22, 1023, 3632, 3633, 65536}) {
            assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Access("user", port, publicKey()));
        }
    }

    private static Inet4Address ip(String literal) throws Exception {
        return (Inet4Address) InetAddress.getByName(literal);
    }

    @Test public void peersMustBelongToTheSelectedPrivateSubnet() throws Exception {
        LanSshPolicy.Subnet subnet = new LanSshPolicy.Subnet(ip("192.168.77.142"), 25);
        assertTrue(subnet.permits(ip("192.168.77.129")));
        assertTrue(subnet.permits(ip("192.168.77.254")));
        for (String denied : new String[] {"192.168.77.142", "192.168.77.128", "192.168.77.255",
                "192.168.77.127", "192.168.78.129", "127.0.0.1", "10.10.0.1", "203.0.113.1", "::1"}) {
            assertFalse(denied, subnet.permits(InetAddress.getByName(denied)));
        }
        for (String host : new String[] {"0.0.0.0", "127.0.0.1", "203.0.113.9", "169.254.2.3",
                "100.64.1.1", "172.32.0.1", "10.0.1.0", "10.0.1.255"}) {
            assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Subnet(ip(host), 24));
        }
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Subnet(ip("10.22.4.1"), 7));
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Subnet(ip("172.16.4.1"), 11));
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Subnet(ip("192.168.1.1"), 15));
        assertThrows(IllegalArgumentException.class, () -> new LanSshPolicy.Subnet(ip("10.22.4.1"), 31));
    }

    private static byte[] handshake(String text) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, ip("127.0.0.1")); Socket client = new Socket()) {
            listener.setSoTimeout(2000);
            FutureTask<Void> send = new FutureTask<>(() -> {
                try (Socket peer = listener.accept()) {
                    peer.getOutputStream().write(text.getBytes(US_ASCII));
                }
                return null;
            });
            Thread writer = new Thread(send, "synthetic-ssh-id");
            writer.setDaemon(true);
            writer.start();
            byte[] result = LanSshRelay.handshake(client, listener.getLocalPort(), MARKER);
            send.get(3, TimeUnit.SECONDS);
            assertEquals(5, client.getInputStream().read());
            return result;
        }
    }

    @Test public void exactIdentificationBytesAndEarlyKexArePreserved() throws Exception {
        assertArrayEquals(BANNER.getBytes(US_ASCII), handshake(BANNER + "\005\000"));
    }

    @Test public void oldMarkersNonSshServicesAndMalformedBannersAreNotRelayed() {
        for (String bad : new String[] {"HTTP/1.1 200 OK\r\n", BANNER.replace(MARKER, "previous"),
                BANNER.replace("\r\n", "\n"), BANNER.replace("Debian", "\rDebian"),
                BANNER.replace("Debian", "x".repeat(240)), BANNER.substring(0, 12)}) {
            assertThrows(IOException.class, () -> handshake(bad));
        }
    }

    @Test public void dedicatedServiceCannotInheritTheNormalSshdPolicy() throws Exception {
        Path asset = Path.of("src/main/assets/lan-ssh-session.sh");
        if (!Files.exists(asset)) asset = Path.of("app").resolve(asset);
        String source = new String(Files.readAllBytes(asset), US_ASCII).replace("\r\n", "\n");
        for (String line : new String[] {"PermitRootLogin no", "PasswordAuthentication no",
                "ChallengeResponseAuthentication no", "PermitEmptyPasswords no",
                "AuthenticationMethods publickey", "AllowUsers $account", "AuthorizedKeysFile $dir/key",
                "DisableForwarding yes", "Subsystem sftp internal-sftp", "ClientAliveInterval 20",
                "VersionAddendum orch-$marker", "ListenAddress $address:$port", "trap cleanup EXIT",
                "trap 'exit 0' HUP INT TERM", "\"$sshd\" -t -f \"$dir/config\" || refuse config"}) {
            assertTrue(line, source.contains("\n" + line + "\n"));
        }
        assertTrue(source.contains("refuse privileged"));
        assertTrue(source.contains("refuse locked"));
        assertFalse(source.contains("0.0.0.0"));
        assertFalse(source.contains("sshd_config"));
        assertFalse(source.contains("\nInclude "));
        assertTrue(source.lines().allMatch(line -> line.length() < 1024));
    }
}
