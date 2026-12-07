package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Contract for the UML adapters that embed the authoritative shell bundle (W03-01).
 *
 * <p>The point of these assertions is the split of responsibility: the adapters only decide
 * <em>where</em> the bundle is installed and which login shell sources it. Everything about the
 * prompt, the OSC 133 block and LS_COLORS lives in {@code guest-assets/shell}.
 */
public final class UmlPersistentGuestScriptsTest {

    @Test
    public void alpineRcSourcesTheSharedEnvironmentAndNeverOpensABlock() {
        String ashrc = UmlPersistentGuestScripts.ashRcScript();
        assertTrue(ashrc.contains("case \"$-\" in"));
        assertTrue(ashrc.contains("*i*"));
        assertTrue(ashrc.contains("/etc/orchestella/shell/00-orchestella-env.sh"));
        assertTrue("Alpine keeps the BusyBox readiness probe",
                ashrc.contains("133;B;orchestella=prompt"));
        assertFalse("BusyBox ash must never emit 133;A;orchestella=1",
                ashrc.contains("133;A;orchestella=1"));
        assertFalse("BusyBox ash must never write an OSC 133;A sequence",
                ashrc.contains("]133;A"));
        assertFalse("the POSIX path must not install a PROMPT_COMMAND hook",
                ashrc.contains("PROMPT_COMMAND="));
    }

    @Test
    public void systemdProfileEntryPointIsAThinLoader() {
        String loader = UmlPersistentGuestScripts.debianTerminalIntegrationScript();
        assertTrue(loader.contains("/etc/orchestella/shell/20-orchestella-terminal-integration.sh"));
        assertTrue(loader.contains("Orchestella-managed loader"));
        assertFalse("the loader must not keep a second prompt stub", loader.contains("PS1="));
        assertFalse("the loader must not re-implement the readiness probe",
                loader.contains("133;O"));
    }

    @Test
    public void alpineLoginShellKeepsTermAndEnvContractWithoutUtf8Locale() {
        String login = UmlPersistentGuestScripts.persistentLoginShellScript("qa-uml-alpine");
        assertTrue(login.contains("export TERM=xterm-256color"));
        assertTrue(login.contains("export ENV=/etc/orchestella/ashrc"));
        assertTrue(login.contains("exec /bin/sh -i"));
        assertFalse("Alpine minirootfs has no C.UTF-8 locale", login.contains("LANG=C.UTF-8"));
    }

    @Test
    public void systemdLoginShellKeepsUtf8LocaleAndProfileEntryPoint() {
        String login = UmlPersistentGuestScripts.debianLoginShellScript("qa-uml-debian");
        assertTrue(login.contains("export TERM=xterm-256color"));
        assertTrue(login.contains("export LANG=C.UTF-8"));
        assertTrue(login.contains("export ENV=/etc/profile.d/20-orchestella-terminal-integration.sh"));
        assertTrue(login.contains("exec /bin/bash -il"));
    }

    @Test
    public void readinessUnitStillPublishesBothMarkers() {
        String unit = UmlPersistentGuestScripts.nativeSystemdReadyUnit();
        assertTrue(unit.contains("/run/orchestella/systemd-ready"));
        assertTrue(unit.contains("/var/lib/orchestella/provision/state"));
        assertTrue(unit.contains("runtime=uml"));
    }

    @Test
    public void forwardConnectionScriptDisablesIdleTimeoutOnlyForInternalDisplayAndAudioRelays() {
        for (String script : new String[] {
                UmlPersistentGuestScripts.forwardConnectionScript(),
                UmlPersistentGuestScripts.debianForwardConnectionScript()
        }) {
            assertTrue("script must special-case display and audio relay ports",
                    script.contains("65354|65355"));
            assertTrue("long-lived internal display/audio stream must omit -w 60",
                    script.contains("nc 127.0.0.1 \"$port\""));
            assertTrue("ordinary user port forwards must retain -w 60 idle timeout",
                    script.contains("nc -w 60 127.0.0.1 \"$port\""));
        }
    }

    @Test
    public void credsScriptsInstallGpuCredentialsGuestIcdAndMountGpuHostfs() {
        for (String script : new String[] {
                UmlPersistentGuestScripts.persistentUmCommandScript(),
                UmlPersistentGuestScripts.debianCredsSetupScript()
        }) {
            assertTrue("must keep /run/orchestella traversable for non-root desktop user",
                    script.contains("chmod 0755 /run/orchestella"));
            assertTrue("must keep bridge.token owner-only 0600",
                    script.contains("chmod 0600 /run/orchestella/bridge.token"));
            assertTrue("must parse um.gpuhfs= from /proc/cmdline",
                    script.contains("um.gpuhfs=*)"));
            assertTrue("must copy gpu.token when present",
                    script.contains("/run/orchestella-creds/gpu.token"));
            assertTrue("must grant orchestella user 0600 ownership of gpu.token when user exists",
                    script.contains("chown orchestella:orchestella /run/orchestella/gpu.token"));
            assertTrue("must copy gpu.port and gpu.probe.json",
                    script.contains("/run/orchestella/gpu.port")
                            && script.contains("/run/orchestella/gpu.probe.json"));
            assertTrue("must clean stale gpu files when gpu.token is absent",
                    script.contains("rm -f /run/orchestella/gpu.token /run/orchestella/gpu.port /run/orchestella/gpu.probe.json"));
            assertTrue("must atomically install guest Vulkan ICD shared library and JSON",
                    script.contains("/usr/local/lib/orchestella/libvulkan_orchestella.so")
                            && script.contains("/etc/orchestella/vulkan/orchestella_icd.json"));
            assertTrue("must mount hostfs on /run/orchestella/gpu-hostfs",
                    script.contains("mount -t hostfs -o \"$gpuhfs_dir\" none /run/orchestella/gpu-hostfs"));
        }
    }

    @Test
    public void credsScriptsMountDisplayHostfsPrivatelyInstallShmCaptureAndUnmountOnStop() {
        for (String script : new String[] {
                UmlPersistentGuestScripts.persistentUmCommandScript(),
                UmlPersistentGuestScripts.debianCredsSetupScript()
        }) {
            assertTrue("must parse um.disphfs= from /proc/cmdline",
                    script.contains("um.disphfs=*)"));
            assertTrue("must atomically install orchestella-shm-capture with 0755",
                    script.contains("/run/orchestella-creds/orchestella-shm-capture")
                            && script.contains("/usr/local/lib/orchestella/orchestella-shm-capture.next")
                            && script.contains("chmod 0755 /usr/local/lib/orchestella/orchestella-shm-capture.next")
                            && script.contains("/usr/local/lib/orchestella/orchestella-shm-capture"));
            assertTrue("must mount hostfs on /run/orchestella/display-hostfs",
                    script.contains("mount -t hostfs -o \"$disphfs_dir\" none /run/orchestella/display-hostfs"));
            assertFalse("must NOT chmod 0777 display-hostfs (display.shm stays private)",
                    script.contains("chmod 0777 /run/orchestella/display-hostfs"));
        }
        assertTrue("persistent stop tail must unmount /run/orchestella/display-hostfs",
                UmlPersistentGuestScripts.persistentUmCommandScript()
                        .contains("umount /run/orchestella/display-hostfs"));
        assertTrue("systemd creds unit must unmount /run/orchestella/display-hostfs on stop",
                UmlPersistentGuestScripts.debianCredsUnit()
                        .contains("umount /run/orchestella/display-hostfs"));
    }
}
