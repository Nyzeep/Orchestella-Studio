package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class UmlLaunchSpecTest {

    @Test
    public void buildsExpectedArgvAndEnvironmentWithoutSecrets() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-1");
        Path rootDir = runtimeDir.resolve("ephemeral-rootfs-gen1");
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub.so")
                .memMb(512)
                .ephemeralRootDir(rootDir)
                .runtimeDir(runtimeDir)
                .extraArgs(List.of("hostname=uml-qa"))
                .build();

        assertEquals(
                List.of(
                        "/data/app/lib/arm64/libuml_kernel.so",
                        "mem=512M",
                        "rw",
                        "loglevel=3",
                        "con=null",
                        "ssl=null",
                        "con0=fd:0,fd:1",
                        "ssl0=fd:3,fd:4",
                        "seccomp=on",
                        "panic=1",
                        "stub_exe=/data/app/lib/arm64/libuml_stub.so",
                        "umroot=" + rootDir.toAbsolutePath(),
                        "umrootfstype=hostfs",
                        "um.standalone=1",
                        "hostname=uml-qa"),
                spec.argv());

        Map<String, String> env = spec.environment();
        assertEquals(runtimeDir.resolve("tmp").toAbsolutePath().toString(), env.get("TMPDIR"));
        assertEquals(runtimeDir.toAbsolutePath().toString(), env.get("HOME"));
        assertEquals("/system/bin:/system/xbin:/vendor/bin", env.get("PATH"));
        assertFalse(env.containsKey("BRIDGE_TOKEN"));
        assertTrue(spec.argv().stream().noneMatch(arg -> arg.contains("token")));
        assertEquals(UmlLaunchSpec.RootMode.HOSTFS, spec.rootMode());
    }

    @Test
    public void buildsExt4UbdArgvWithCredsHostfsDirAndWithoutEphemeralRoot() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-2");
        Path rootVolume = Paths.get("/data/user/0/app/files/root-volumes/inst-2.raw");
        Path credsDir = runtimeDir.resolve("boot-creds-gen2");
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub.so")
                .memMb(512)
                .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                .ubd0Path(rootVolume)
                .credsHostfsDir(credsDir)
                .runtimeDir(runtimeDir)
                .extraArgs(List.of("console=tty0"))
                .build();

        assertEquals(UmlLaunchSpec.RootMode.EXT4_UBD, spec.rootMode());
        assertEquals(rootVolume, spec.ubd0Path());
        assertEquals(credsDir, spec.credsHostfsDir());
        assertEquals(
                List.of(
                        "/data/app/lib/arm64/libuml_kernel.so",
                        "mem=512M",
                        "rw",
                        "loglevel=3",
                        "con=null",
                        "ssl=null",
                        "con0=fd:0,fd:1",
                        "ssl0=fd:3,fd:4",
                        "seccomp=on",
                        "panic=1",
                        "stub_exe=/data/app/lib/arm64/libuml_stub.so",
                        "ubd0=" + rootVolume.toAbsolutePath(),
                        "umroot=/dev/ubda",
                        "umrootfstype=ext4",
                        "um.creds=" + credsDir.toAbsolutePath(),
                        "um.standalone=1",
                        "console=tty0"),
                spec.argv());
    }

    @Test
    public void buildsHostfsProvisionSpecWithAttachedUbd0() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-3");
        Path stageDir = runtimeDir.resolve("uml-provision-stage-g1");
        Path tempVolume = Paths.get("/data/user/0/app/files/root-volumes/inst-3.raw.provision-g1.part");
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath("/k")
                .stubExePath("/s")
                .rootMode(UmlLaunchSpec.RootMode.HOSTFS)
                .ephemeralRootDir(stageDir)
                .ubd0Path(tempVolume)
                .runtimeDir(runtimeDir)
                .build();

        assertTrue(spec.argv().contains("ubd0=" + tempVolume.toAbsolutePath()));
        assertTrue(spec.argv().contains("umroot=" + stageDir.toAbsolutePath()));
        assertTrue(spec.argv().contains("umrootfstype=hostfs"));
    }

    @Test
    public void rejectsInvalidRootModeCombinations() {
        Path dir = Paths.get("/tmp/uml-spec");
        Path vol = Paths.get("/tmp/uml-spec/root.raw");

        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/k")
                    .stubExePath("/s")
                    .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                    .runtimeDir(dir)
                    .build();
            fail("expected EXT4_UBD without ubd0Path rejection");
        } catch (IllegalArgumentException | NullPointerException expected) {
            assertTrue(expected.getMessage().contains("ubd0"));
        }

        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/k")
                    .stubExePath("/s")
                    .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                    .ephemeralRootDir(dir)
                    .ubd0Path(vol)
                    .runtimeDir(dir)
                    .build();
            fail("expected EXT4_UBD with ephemeralRootDir rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("ephemeralRootDir"));
        }
    }

    @Test
    public void rejectsInvalidMemoryAndControlFdRanges() {
        Path dir = Paths.get("/tmp/uml-spec");
        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/k")
                    .stubExePath("/s")
                    .memMb(128)
                    .ephemeralRootDir(dir)
                    .runtimeDir(dir)
                    .build();
            fail("expected low memory rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("256"));
        }

        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/k")
                    .stubExePath("/s")
                    .ephemeralRootDir(dir)
                    .runtimeDir(dir)
                    .controlInFd(1)
                    .controlOutFd(4)
                    .build();
            fail("expected stdio collision rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("control"));
        }

        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/k")
                    .stubExePath("/s")
                    .ephemeralRootDir(dir)
                    .runtimeDir(dir)
                    .controlInFd(3)
                    .controlOutFd(3)
                    .build();
            fail("expected identical control fd rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("distinct"));
        }
    }

    @Test
    public void includesExplicitUmInitArgWhenConfiguredAndRejectsInvalidValues() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-deb");
        Path rootVolume = Paths.get("/data/user/0/app/files/root-volumes/deb-1.raw");
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .memMb(1024)
                .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD)
                .ubd0Path(rootVolume)
                .umInitPath("/sbin/init")
                .runtimeDir(runtimeDir)
                .build();

        assertEquals("/sbin/init", spec.umInitPath());
        assertTrue(spec.argv().contains("uminit=/sbin/init"));

        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/k")
                    .stubExePath("/s")
                    .ephemeralRootDir(runtimeDir)
                    .runtimeDir(runtimeDir)
                    .umInitPath("sbin/init")
                    .build();
            fail("expected relative umInitPath rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("umInitPath"));
        }
    }

    @Test
    public void resolvesVcpusForUpAndSmpProfilesAndRejectsInvalidRequests() {
        assertEquals(1, UmlLaunchSpec.resolveVcpus(false, 1));
        assertEquals("an UP kernel resolves every request to its single CPU",
                1, UmlLaunchSpec.resolveVcpus(false, 4));
        assertEquals("a null request resolves to the payload profile default",
                1, UmlLaunchSpec.resolveVcpus(false, null));
        assertEquals("a null request stays meaningful only for the UP profile",
                1, UmlLaunchSpec.resolveVcpus(false, null));
        assertEquals(2, UmlLaunchSpec.resolveVcpus(true, 2));
        assertEquals(16, UmlLaunchSpec.resolveVcpus(true, 16));
        assertEquals("requests above the payload CONFIG_NR_CPUS clamp to the kernel limit",
                16, UmlLaunchSpec.resolveVcpus(true, 32));

        int[] belowSmpFloor = {1};
        for (int requested : belowSmpFloor) {
            try {
                UmlLaunchSpec.resolveVcpus(true, requested);
                fail("expected SMP floor rejection for requested vcpus " + requested);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("full-smp-arm64"));
            }
        }

        int[] invalidRequests = {0, -1, -7};
        for (int requested : invalidRequests) {
            try {
                UmlLaunchSpec.resolveVcpus(true, requested);
                fail("expected SMP rejection for requested vcpus " + requested);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("requested vcpus"));
            }
            try {
                UmlLaunchSpec.resolveVcpus(false, requested);
                fail("expected UP rejection for requested vcpus " + requested);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("requested vcpus"));
            }
        }
    }

    @Test
    public void fastProfileSpecOmitsNcpusKnobAndRejectsMultiVcpuSpecs() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-fast");
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub.so")
                .memMb(512)
                .vcpus(1)
                .smpKernel(false)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .build();
        assertEquals(1, spec.vcpus());
        assertFalse(spec.smpKernel());
        assertTrue("the UP kernel must never see the ncpus knob",
                spec.argv().stream().noneMatch(arg -> arg.startsWith("ncpus=")));

        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/k")
                    .stubExePath("/s")
                    .vcpus(2)
                    .ephemeralRootDir(runtimeDir)
                    .runtimeDir(runtimeDir)
                    .build();
            fail("expected UP kernel multi-vCPU rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("fast-up-arm64"));
        }
    }

    @Test
    public void smpProfileSpecEmitsNcpusForTwoPlusVcpusAndRejectsBeyondPayloadLimit() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-smp");
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .memMb(1024)
                .vcpus(4)
                .smpKernel(true)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .build();
        assertEquals(4, spec.vcpus());
        assertTrue(spec.argv().contains("ncpus=4"));

        // W02·03 device evidence: ncpus=1 on the SMP payload hangs the systemd boot for
        // the whole readiness budget, so a 1-vCPU SMP spec is refused fail-closed and a
        // single-CPU guest belongs to the UP profile.
        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                    .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                    .vcpus(1)
                    .smpKernel(true)
                    .ephemeralRootDir(runtimeDir)
                    .runtimeDir(runtimeDir)
                    .build();
            fail("expected SMP single-vCPU rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("fast-up-arm64"));
        }

        try {
            UmlLaunchSpec.builder()
                    .kernelPath("/k")
                    .stubExePath("/s")
                    .vcpus(17)
                    .smpKernel(true)
                    .ephemeralRootDir(runtimeDir)
                    .runtimeDir(runtimeDir)
                    .build();
            fail("expected beyond-payload-limit rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("16"));
        }
    }

    @Test
    public void smpProfileAlwaysCarriesNcpusKnob() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-smp-knob");
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .vcpus(2)
                .smpKernel(true)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .build();
        // W02·03 device evidence: without ncpus= the SMP payload defaults to every host
        // CPU it can see (measured 7 online), so the knob is always explicit for SMP.
        assertTrue(spec.argv().contains("ncpus=2"));
    }

    @Test
    public void defaultBuilderKeepsLegacySingleCpuArgvWithoutKnob() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-legacy");
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath("/k")
                .stubExePath("/s")
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .build();
        assertEquals("builders that never request CPUs keep the pre-W02·03 default",
                1, spec.vcpus());
        assertFalse(spec.smpKernel());
        assertTrue(spec.argv().stream().noneMatch(arg -> arg.startsWith("ncpus=")));
        assertFalse(spec.environment().containsKey("ORCHESTELLA_GPU_DISABLED"));
    }

    @Test
    public void environmentEmitsGpuDisabledOnlyWhenGpuAccelerationExplicitlyDisabled() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-gpu-env");
        UmlLaunchSpec disabledSpec = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .vcpus(2)
                .smpKernel(true)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .gpuAccelerationEnabled(false)
                .build();
        assertTrue(disabledSpec.argv().contains(UmlLaunchSpec.KERNEL_ARG_GPU_DISABLED));
        assertEquals("1", disabledSpec.environment().get("ORCHESTELLA_GPU_DISABLED"));

        UmlLaunchSpec enabledSpec = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .vcpus(2)
                .smpKernel(true)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .gpuAccelerationEnabled(true)
                .build();
        assertTrue(enabledSpec.argv().contains(UmlLaunchSpec.KERNEL_ARG_GPU_ENABLED));
        assertFalse(enabledSpec.environment().containsKey("ORCHESTELLA_GPU_DISABLED"));
    }

    @Test
    public void emitsGpuHostfsArgOnlyWhenConfigured() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-gpuhfs");
        Path gpuHostfs = runtimeDir.resolve("gpu-inst-gen1/hostfs");
        UmlLaunchSpec withoutHostfs = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .vcpus(2)
                .smpKernel(true)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .build();
        assertEquals(null, withoutHostfs.gpuHostfsDir());
        assertTrue(withoutHostfs.argv().stream().noneMatch(arg -> arg.startsWith("um.gpuhfs=")));

        UmlLaunchSpec withHostfs = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .vcpus(2)
                .smpKernel(true)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .gpuHostfsDir(gpuHostfs)
                .gpuAccelerationEnabled(true)
                .build();
        assertEquals(gpuHostfs, withHostfs.gpuHostfsDir());
        assertTrue(withHostfs.argv().contains("um.gpuhfs=" + gpuHostfs.toAbsolutePath()));
    }

    @Test
    public void emitsDisplayHostfsArgOnlyWhenConfigured() {
        Path runtimeDir = Paths.get("/data/user/0/app/files/runtime/qa-disphfs");
        Path displayHostfs = runtimeDir.resolve("display-inst-gen1/hostfs");
        UmlLaunchSpec withoutDisplayHostfs = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .vcpus(2)
                .smpKernel(true)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .build();
        assertEquals(null, withoutDisplayHostfs.displayHostfsDir());
        assertTrue(withoutDisplayHostfs.argv().stream().noneMatch(arg -> arg.startsWith("um.disphfs=")));

        UmlLaunchSpec withDisplayHostfs = UmlLaunchSpec.builder()
                .kernelPath("/data/app/lib/arm64/libuml_kernel_full.so")
                .stubExePath("/data/app/lib/arm64/libuml_stub_full.so")
                .vcpus(2)
                .smpKernel(true)
                .ephemeralRootDir(runtimeDir)
                .runtimeDir(runtimeDir)
                .displayHostfsDir(displayHostfs)
                .build();
        assertEquals(displayHostfs, withDisplayHostfs.displayHostfsDir());
        assertTrue(withDisplayHostfs.argv().contains("um.disphfs=" + displayHostfs.toAbsolutePath()));
    }
}
