package io.github.nyzeep.orchestella;

import static org.junit.Assert.*;

import io.github.nyzeep.orchestella.runtime.engineqemu.EmbeddedProvisionInput;
import io.github.nyzeep.orchestella.runtime.engineqemu.QemuLaunchSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.Test;

public class GuestTerminalPayloadTest {
    private static InputStream resource(String path) {
        InputStream data = GuestTerminalPayloadTest.class.getResourceAsStream("/" + path);
        assertNotNull(path, data);
        return data;
    }

    @Test public void compiledProgramMatchesApkDigestAndFitsColdRestartBudget() throws Exception {
        String name = GuestTerminalPayload.NAME;
        byte[] binary;
        try (var program = resource(name); var manifest = resource(name + ".properties")) {
            binary = GuestTerminalPayload.verify(program, manifest);
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (var init = resource("guest_init"); var proxy = resource("proxy_relay")) {
            EmbeddedProvisionInput.writeCredentialsOnlySegment(1024L, "test.tar", "a".repeat(64),
                    null, init.readAllBytes(), proxy.readAllBytes(), "guest", "qa", false,
                    null, null, null, "b".repeat(64), buffer);
        }
        EmbeddedProvisionInput.writeTerminalSegment(binary, buffer);
        assertTrue("budget: " + buffer.size(), buffer.size() <= EmbeddedProvisionInput.CREDENTIALS_ONLY_MAX_BYTES);
        binary[binary.length-1] ^= 1;
        try (var manifest = resource(name + ".properties")) {
            assertThrows(IOException.class, () -> GuestTerminalPayload.verify(
                    new ByteArrayInputStream(binary), manifest));
        }
    }

    @Test public void privateSerialChannelRejectsQemuOptionInjectionAndKeepsTheConsole() {
        String[] original = {"-serial", "chardev:terminal", "-device", "virtio-serial-device"};
        var args = List.of(QemuLaunchSpec.withTerminalChannel(original, "/private/pty"));
        assertEquals("chardev:terminal", args.get(1));
        assertTrue(args.contains("socket,id=pty,path=/private/pty,server=on,wait=off"));
        assertTrue(args.contains("virtserialport,chardev=pty,name=orchestella.pty"));
        assertThrows(IllegalArgumentException.class, () -> QemuLaunchSpec.withTerminalChannel(
                original, "/private/pty,server=off"));
        assertThrows(IllegalArgumentException.class, () -> QemuLaunchSpec.withTerminalChannel(
                original, "relative"));
    }
}
