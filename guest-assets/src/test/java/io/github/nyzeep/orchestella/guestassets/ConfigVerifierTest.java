package io.github.nyzeep.orchestella.guestassets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ConfigVerifierTest {
    @TempDir Path temporaryDirectory;

    @Test
    void dockerBridgeRequiresBuiltInMasqueradeEvenWhenNatIsAvailable() throws Exception {
        Path kernel = Path.of(System.getProperty("guestAssetsProjectDir"), "kernel");
        Path requirements = kernel.resolve("required.config");
        String contract = Files.readString(requirements);
        var fragment = Files.readAllLines(kernel.resolve("droidlayer.fragment"));
        assertEquals(fragment, Files.readAllLines(kernel.resolve("orchestella.fragment")));
        Path config = temporaryDirectory.resolve(".config");

        for (String name :
                List.of(
                        "NF_NAT",
                        "NF_TABLES_INET",
                        "NFT_CT",
                        "NFT_NAT",
                        "NFT_MASQ",
                        "NFT_FIB_IPV4",
                        "NFT_FIB_IPV6",
                        "NFT_FIB_INET",
                        "NETFILTER_XTABLES",
                        "NFT_COMPAT",
                        "NETFILTER_XT_NAT",
                        "NETFILTER_XT_TARGET_MASQUERADE",
                        "NETFILTER_XT_MATCH_ADDRTYPE",
                        "NETFILTER_XT_MATCH_CONNTRACK",
                        "NETFILTER_XT_MATCH_COMMENT",
                        "NETFILTER_XT_MARK",
                        "NF_NAT_MASQUERADE")) {
            String symbol = "CONFIG_" + name;
            String enabled = symbol + "=y";
            assertTrue(contract.lines().anyMatch(enabled::equals), enabled);
            // This one is selected internally by the kernel, not a user setting.
            if (!name.equals("NF_NAT_MASQUERADE")) {
                assertTrue(fragment.contains(enabled), enabled);
            }
            for (String bad : List.of(symbol + "=m", "# " + symbol + " is not set", "")) {
                Files.writeString(config, contract.replace(enabled + "\n", bad + "\n"));
                StringWriter diagnostics = new StringWriter();
                assertEquals(
                        1,
                        ConfigVerifier.run(config, requirements, new PrintWriter(diagnostics, true)),
                        enabled);
                assertTrue(diagnostics.toString().contains(symbol + ": expected y but was "));
            }
        }
    }

    @Test
    void acceptsAConfigThatSatisfiesEveryRequirement() throws Exception {
        Path config = temporaryDirectory.resolve(".config");
        Files.writeString(config, "CONFIG_VIRTIO=y\nCONFIG_EXT4_FS=y\n");
        Path requirements = temporaryDirectory.resolve("required.config");
        Files.writeString(requirements, "CONFIG_EXT4_FS=y\nCONFIG_VIRTIO=y\n");
        StringWriter diagnostics = new StringWriter();

        int exitCode = ConfigVerifier.run(config, requirements, new PrintWriter(diagnostics, true));

        assertEquals(0, exitCode);
        assertTrue(diagnostics.toString().isEmpty());
    }

    @Test
    void rejectsAConfigWithEveryDisabledOrMissingRequirementListed() throws Exception {
        Path config = temporaryDirectory.resolve(".config");
        Files.writeString(config, "# CONFIG_VSOCKETS is not set\nCONFIG_VIRTIO=y\n");
        Path requirements = temporaryDirectory.resolve("required.config");
        Files.writeString(requirements, "CONFIG_VSOCKETS=y\nCONFIG_EXT4_FS=y\n");
        StringWriter diagnostics = new StringWriter();

        int exitCode = ConfigVerifier.run(config, requirements, new PrintWriter(diagnostics, true));

        assertEquals(1, exitCode);
        assertEquals(
                "CONFIG_VSOCKETS: expected y but was n\n"
                        + "CONFIG_EXT4_FS: expected y but was missing\n",
                diagnostics.toString().replace("\r\n", "\n"));
    }

    @Test
    void rejectsARequirementFileWithNoEffectiveEntries() throws Exception {
        Path config = temporaryDirectory.resolve(".config");
        Files.writeString(config, "CONFIG_VIRTIO=y\n");
        Path requirements = temporaryDirectory.resolve("required.config");
        Files.writeString(requirements, "# no requirements\n\n");

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ConfigVerifier.run(
                                config, requirements, new PrintWriter(new StringWriter(), true)));
    }

    @Test
    void rejectsDuplicateRequirementSymbols() throws Exception {
        Path config = temporaryDirectory.resolve(".config");
        Files.writeString(config, "CONFIG_VIRTIO=y\n");
        Path requirements = temporaryDirectory.resolve("required.config");
        Files.writeString(requirements, "CONFIG_VIRTIO=y\nCONFIG_VIRTIO=y\n");

        IllegalArgumentException failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ConfigVerifier.run(
                                        config,
                                        requirements,
                                        new PrintWriter(new StringWriter(), true)));

        assertTrue(failure.getMessage().contains("CONFIG_VIRTIO"));
    }

    @Test
    void rejectsMalformedRequirementLinesInsteadOfIgnoringThem() throws Exception {
        Path config = temporaryDirectory.resolve(".config");
        Files.writeString(config, "CONFIG_VIRTIO=y\n");
        Path requirements = temporaryDirectory.resolve("required.config");
        Files.writeString(requirements, "CONFIG_VIRTIO=y\nCONFIG_EXT4_FS=\n");

        IllegalArgumentException failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ConfigVerifier.run(
                                        config,
                                        requirements,
                                        new PrintWriter(new StringWriter(), true)));

        assertTrue(failure.getMessage().contains("CONFIG_EXT4_FS="));
    }
}
