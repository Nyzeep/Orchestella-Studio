package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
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
    public void ordinaryConsoleStartsSecondaryPtyOnlyAfterChangingIdentity() {
        String agent = UmlPersistentGuestScripts.debianGuestAgentLauncherScript(true);
        assertTrue(agent.contains("exec /usr/bin/orchestella-guest-agent"));
        assertTrue(agent.contains("exec /usr/bin/setpriv --reuid=\"$uid\" --regid=\"$gid\" --init-groups"));
        assertFalse(agent.contains("exec /run/orchestella/terminal-pty"));
        assertTrue(agent.contains("[ \"$gid\" -gt 0 ] || exit 1"));
        assertTrue(UmlPersistentGuestScripts.userPtyProfile().contains("export USER LOGNAME HOME"));
        assertTrue(UmlPersistentGuestScripts.debianGuestAgentLauncherScript().contains("terminal-pty"));
        String login = UmlPersistentGuestScripts.debianLoginShellScript("work", true);
        assertFalse(login.contains("exec /bin/bash"));
        assertFalse(login.contains("exec /bin/sh"));
        assertTrue(login.contains("exec /usr/bin/su - \"$account\""));
    }

    @Test
    public void ordinaryConsoleRequiresANonzeroUidAndSuccessfulLogin() throws Exception {
        String sh = System.getenv("ORCHESTELLA_TEST_SH");
        if (sh == null) sh = "/bin/sh";
        org.junit.Assume.assumeTrue(new java.io.File(sh).isFile());
        String login = UmlPersistentGuestScripts.debianLoginShellScript("work", true);
        String tail = login.substring(login.indexOf("IFS= read -r account"))
                .replace(" < /etc/orchestella/instance-user", "")
                .replace("exec /usr/bin/su", "exec sh -c 'test \"$1\" = - && test \"$2\" = orchdev' sh");
        String script = "id() { case \"$2\" in orchdev) echo 1000 ;; root|alias) echo 0 ;; *) return 1 ;; esac; }\n"
                + tail;
        for (String user : new String[] {"orchdev", "missing", "root", "alias", "-c", "", "bad name"}) {
            Process process = new ProcessBuilder(sh, "-c", script).start();
            try (var input = process.getOutputStream()) {
                input.write((user + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            assertEquals(user, user.equals("orchdev"), process.waitFor() == 0);
        }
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
            assertTrue("long-lived internal display/audio stream must omit -w timeout",
                    script.contains("nc 127.0.0.1 \"$port\""));
            assertTrue("ordinary user port forwards must use default 300s idle timeout",
                    script.contains("nc -w 300 127.0.0.1 \"$port\""));
            assertTrue("forward-slots must default to 32 max connections and support runtime override",
                    script.contains("max_slots=32") && script.contains("/run/orchestella/network.limits"));
            assertTrue("script must support authenticated U1 UDP relay without exec so EXIT trap cleans slot",
                    script.contains("F1|U1")
                            && script.contains("/run/orchestella/udp-relay 127.0.0.1 \"$port\" \"$idle_sec\"")
                            && !script.contains("exec /run/orchestella/udp-relay"));
            assertTrue("script must trap HUP/INT/TERM/PIPE alongside EXIT to prevent forward-slots leaks",
                    script.contains("trap cleanup_slot EXIT")
                            && script.contains("trap 'cleanup_slot; exit 143' HUP INT TERM PIPE"));
        }
        String custom = UmlPersistentGuestScripts.forwardConnectionScript(64, 600);
        assertTrue(custom.contains("max_slots=64"));
        assertTrue(custom.contains("idle_sec=600"));
        assertTrue(custom.contains("nc -w 600 127.0.0.1 \"$port\""));
        assertFalse(custom.contains("exec /run/orchestella/udp-relay"));
    }

    @Test
    public void editorRelayOnlyRunsAfterTheTcpProofAndRetainsTheSlotTrap() {
        String guest = UmlPersistentGuestScripts.debianForwardConnectionScript();
        int editor = guest.indexOf("/run/orchestella/udp-relay --tcp-editor 127.0.0.1 \"$port\" \"$idle_sec\"");
        int proof = guest.indexOf("[ \"$proof\" = \"${expected%% *}\" ]");
        int gate = guest.indexOf("if [ \"$port\" = 8080 ]; then");
        assertTrue(proof > 0 && gate > proof && gate > guest.indexOf("if [ \"$request\" = U1 ]"));
        assertTrue(editor > gate && guest.substring(gate, editor).contains("printf 'OK\\n'"));
        assertFalse(guest.contains("exec /run/orchestella/udp-relay"));
        assertFalse(UmlPersistentGuestScripts.forwardConnectionScript().contains("--tcp-editor"));
    }

    @Test
    public void credsScriptsCopyUdpRelayGuestWhenPresent() {
        for (String script : new String[] {
                UmlPersistentGuestScripts.persistentUmCommandScript(),
                UmlPersistentGuestScripts.debianCredsSetupScript()
        }) {
            assertTrue("must stage udp_relay_guest to /run/orchestella/udp-relay",
                    script.contains("/run/orchestella-creds/udp_relay_guest")
                            && script.contains("/run/orchestella/udp-relay"));
            assertTrue("must stage network.limits to /run/orchestella/network.limits",
                    script.contains("/run/orchestella-creds/network.limits")
                            && script.contains("/run/orchestella/network.limits"));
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
            assertTrue("optional W04 launcher is published in volatile storage before unmount",
                    script.contains("if [ -r /run/orchestella-creds/wl-vk ]; then")
                            && script.contains("chmod 0755 /run/orchestella/bin/wl-vk.next")
                            && script.indexOf("mv -f /run/orchestella/bin/wl-vk.next /run/orchestella/bin/wl-vk") > 0
                            && script.indexOf("/run/orchestella/bin/wl-vk.next") < script.indexOf("umount /run/orchestella-creds")
                            && !script.contains("/usr/local/bin/wl-vk"));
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
