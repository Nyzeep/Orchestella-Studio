package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.junit.Test;

public class DebianSetupTest {
    private final ByteArrayOutputStream sent = new ByteArrayOutputStream() {
        @Override public void write(byte[] b, int off, int len) {
            assertTrue("a UML burst must stay below ttyS1 throttle", len <= 2048);
            super.write(b, off, len);
        }
    };

    private DebianSetup guest(String replies) {
        return guest("ADMIN", replies);
    }

    private DebianSetup guest(String role, String replies) {
        String wire = "login\r\nOE_ENV:READY\r\nOE_ENV:BASE " + role + " 2048\r\n" + replies;
        return new DebianSetup(new ByteArrayInputStream(wire.getBytes(US_ASCII)), sent, () -> true,
                ServerWorkspacePolicy.DEBIAN);
    }

    @Test public void workspaceMatchesOnlyRecordedFullImages() {
        String full = "full-smp-arm64";
        assertEquals(ServerWorkspacePolicy.DEBIAN, ServerWorkspacePolicy.select(full, "debian", "13"));
        assertEquals(ServerWorkspacePolicy.NOBLE, ServerWorkspacePolicy.select(full, "ubuntu", "24.04"));
        assertEquals(ServerWorkspacePolicy.RESOLUTE, ServerWorkspacePolicy.select(full, "ubuntu", "26.04.1"));
        assertNull(ServerWorkspacePolicy.select(full, "ubuntu", "26.04"));
        assertNull(ServerWorkspacePolicy.select(full, "ubuntu", "13"));
        assertNull(ServerWorkspacePolicy.select(full, "fedora", "45"));
        assertNull(ServerWorkspacePolicy.select(null, "debian", "13"));
        assertNull(ServerWorkspacePolicy.select("fast", "ubuntu", "24.04"));
    }

    @Test public void webLabPlansOnlyPythonAndReadOnlyNeverOffersInstallation() throws Exception {
        var report = guest("OE_ENV:TOOLS 0\nOE_ENV:PLAN 123\n").inspect(DebianSetup.Profile.WEB);
        assertEquals(List.of("python3"), report.missing);
        assertEquals(123L, report.downloadBytes);
        assertTrue(report.canInstall());
        assertFalse(guest("USER", "OE_ENV:TOOLS U\n").inspect(DebianSetup.Profile.WEB).canInstall());
        assertFalse(sent.toString(US_ASCII).contains("--yes"));
    }

    @Test public void readyDeveloperChecksLocallyWithoutApt() throws Exception {
        DebianSetup.Report state = guest("OE_ENV:TOOLS 1111\nOE_ENV:VERIFIED\n")
                .inspect(DebianSetup.Profile.DEVELOPMENT);
        assertEquals(List.of(), state.missing);
        assertEquals(2048, state.freeMiB);
        assertTrue(state.admin && state.projectVerified());
        assertFalse(sent.toString(US_ASCII).contains("apt-get"));
    }

    @Test public void readOnlyToolsDoNotCreateProjectsOrSuggestInstallation() throws Exception {
        var usable = guest("USER", "OE_ENV:TOOLS 1111\n").inspect(DebianSetup.Profile.DEVELOPMENT);
        assertFalse(usable.admin || usable.canInstall() || usable.projectVerified());
        assertTrue(usable.missing.isEmpty() && usable.unknown.isEmpty());
        var limited = guest("USER", "OE_ENV:TOOLS 01U1\n").inspect(DebianSetup.Profile.DEVELOPMENT);
        assertEquals(List.of("git"), limited.missing);
        assertEquals(List.of("python3-venv"), limited.unknown);
        assertFalse(limited.canInstall());
        assertThrows(DebianSetup.Problem.class, () -> guest("").install(limited));
        String wire = sent.toString(US_ASCII);
        assertFalse(wire.contains("TemporaryDirectory") || wire.contains("apt-get") || wire.contains("sudo"));
    }

    @Test public void readOnlyServerNeverConnectsOrWritesEvenWithAStaleApproval() throws Exception {
        var approval = guest("OE_ENV:TOOLS 0111\nOE_ENV:PLAN unknown\n").inspect(DebianSetup.Profile.DEVELOPMENT);
        sent.reset();
        var report = guest("USER", "OE_ENV:TOOLS 110\nOE_ENV:SERVICES UNKNOWN UFA\n")
                .inspect(DebianSetup.Profile.SERVER);
        assertFalse(report.admin || report.canInstall() || report.canStartNotes());
        assertEquals(DebianSetup.UnitState.UNKNOWN, report.docker);
        assertEquals(DebianSetup.UnitState.FAILED, report.ssh);
        assertEquals(DebianSetup.UnitState.ACTIVE, report.sshSocket);
        assertThrows(DebianSetup.Problem.class, () -> guest("USER", "").install(approval));
        assertThrows(DebianSetup.Problem.class, () -> guest("USER", "").startNotes("notes-api-abc123", new byte[0]));
        assertThrows(DebianSetup.Problem.class, () -> guest("USER", "").backupNotes("notes-api-abc123", "notes-backup-abc123"));
        String wire = sent.toString(US_ASCII);
        assertTrue(wire.contains("systemctl is-active"));
        for (String forbidden : List.of("sudo", "apt-get", "HTTPConnection", "notes.sqlite3", "server.py", "mkdir")) {
            assertFalse(forbidden, wire.contains(forbidden));
        }
    }

    @Test public void invalidIdentityOrUnexpectedHealthCannotEnableServiceActions() {
        for (String role : List.of("ROOT", "UNKNOWN", "", "ADMIN EXTRA")) {
            assertThrows(DebianSetup.Problem.class, () -> guest(role, "").inspect(DebianSetup.Profile.SERVER));
        }
        assertFalse(sent.toString(US_ASCII).contains("probe python3"));
        assertThrows(DebianSetup.Problem.class, () -> guest("USER", "OE_ENV:TOOLS 111\nOE_ENV:SERVICES UP AAA\n")
                .inspect(DebianSetup.Profile.SERVER));
    }

    @Test public void installedCommandsAloneCannotConfirmAWorkingProject() {
        var error = assertThrows(DebianSetup.Problem.class, () ->
                guest("OE_ENV:TOOLS 1111\nOE_ENV:PROJECT_ERROR\n").inspect(DebianSetup.Profile.DEVELOPMENT));
        assertTrue(error.getMessage().contains("Git"));
        assertFalse(sent.toString(US_ASCII).contains("apt-get"));
    }

    @Test public void planUsesLocalIndexAndOnlyNamesUnavailableTools() throws Exception {
        DebianSetup.Report state = guest("OE_ENV:TOOLS 1001\nOE_ENV:PLAN 3584000\n")
                .inspect(DebianSetup.Profile.DEVELOPMENT);
        assertEquals(List.of("python3", "python3-venv"), state.missing);
        assertEquals(3584000, state.downloadBytes);
        String wire = sent.toString(US_ASCII);
        assertTrue(wire.contains("--print-uris"));
        assertFalse(wire.contains(" update"));
        assertFalse(wire.contains("--yes"));
    }

    @Test public void rechecksApprovalAndOnlyInstallsRemainingPackages() throws Exception {
        DebianSetup.Report approval = guest("OE_ENV:TOOLS 1001\nOE_ENV:PLAN unknown\n")
                .inspect(DebianSetup.Profile.DEVELOPMENT);
        sent.reset();
        assertThrows(DebianSetup.Problem.class, () ->
                guest("OE_ENV:TOOLS 0001\nOE_ENV:PLAN unknown\n").install(approval));
        assertFalse(sent.toString(US_ASCII).contains("--yes"));
        sent.reset();
        DebianSetup.Report done = guest("OE_ENV:TOOLS 1101\nOE_ENV:PLAN 4000\nOE_ENV:SAFE\n"
                + "OE_ENV:UPDATED\nOE_ENV:INSTALLED\nOE_ENV:TOOLS 1111\nOE_ENV:VERIFIED\n").install(approval);
        assertTrue(done.missing.isEmpty());
        String wire = sent.toString(US_ASCII);
        assertTrue(wire.contains("--yes --no-remove --no-install-recommends install python3-venv\n"));
        assertTrue(wire.contains("Acquire::AllowInsecureRepositories=false"));
        assertTrue(wire.contains("APT::Get::AllowUnauthenticated=false"));
        assertFalse(wire.contains("sudo"));
    }

    @Test public void notesHealthIsIndependentOfOptionalDiagnosticsAndManagedServices() throws Exception {
        DebianSetup.Report state = guest("OE_ENV:TOOLS 110\nOE_ENV:SERVICES UP AIA\nOE_ENV:PLAN unknown\n")
                .inspect(DebianSetup.Profile.SERVER);
        assertEquals(List.of("iproute2"), state.missing);
        assertEquals(DebianSetup.Api.UP, state.api);
        assertEquals(DebianSetup.UnitState.ACTIVE, state.docker);
        assertEquals(DebianSetup.UnitState.INACTIVE, state.ssh);
        assertEquals(DebianSetup.UnitState.ACTIVE, state.sshSocket);
        String wire = sent.toString(US_ASCII);
        assertTrue(wire.contains("127.0.0.1"));
        assertFalse(wire.contains("systemctl start"));
        assertFalse(wire.contains("openssh-server"));
    }

    @Test public void onlyOfferRecoveryForAnIdlePortAndWorkingPython() throws Exception {
        for (String state : List.of("UP", "OTHER", "UNKNOWN", "CLOSED")) {
            var report = guest("OE_ENV:TOOLS 100\nOE_ENV:SERVICES " + state + " SFU\nOE_ENV:PLAN unknown\n")
                    .inspect(DebianSetup.Profile.SERVER);
            assertEquals(DebianSetup.UnitState.STARTING, report.docker);
            assertEquals(DebianSetup.UnitState.FAILED, report.ssh);
            assertEquals(DebianSetup.UnitState.UNKNOWN, report.sshSocket);
            assertEquals(state.equals("CLOSED"), report.canStartNotes());
            assertFalse(report.serving("some-other-run"));
        }
        var missing = guest("OE_ENV:TOOLS 011\nOE_ENV:SERVICES CLOSED UUU\nOE_ENV:PLAN unknown\n")
                .inspect(DebianSetup.Profile.SERVER);
        assertFalse(missing.canStartNotes());
        assertFalse(sent.toString(US_ASCII).contains("systemctl start"));
    }

    @Test public void cachedInstallSkipsRefreshAndFailsIfVerificationFails() throws Exception {
        String cached = "OE_ENV:TOOLS 0111\nOE_ENV:PLAN 0\n";
        DebianSetup.Report approval = guest(cached).inspect(DebianSetup.Profile.DEVELOPMENT);
        sent.reset();
        var error = assertThrows(DebianSetup.Problem.class, () ->
                guest(cached + "OE_ENV:SAFE\nOE_ENV:INSTALLED\nOE_ENV:TOOLS 0111\n").install(approval));
        assertTrue(error.getMessage().contains("git"));
        String wire = sent.toString(US_ASCII);
        assertTrue(wire.contains("--no-download"));
        assertFalse(wire.contains("INDEX update"));
    }

    @Test public void failureOrSwitchNeverReplaysAnInstall() throws Exception {
        String plan = "OE_ENV:TOOLS 0111\nOE_ENV:PLAN unknown\n";
        DebianSetup.Report approval = guest(plan).inspect(DebianSetup.Profile.DEVELOPMENT);
        for (String result : List.of("OE_ENV:TRUST", "OE_ENV:SAFE\nOE_ENV:INDEX",
                "OE_ENV:SAFE\nOE_ENV:UPDATED extra", "private-mirror-error")) {
            sent.reset();
            var error = assertThrows(DebianSetup.Problem.class, () -> guest(plan + result + "\n").install(approval));
            assertFalse(error.getMessage().contains("private-mirror"));
            assertFalse(sent.toString(US_ASCII).contains("--yes"));
        }
        sent.reset();
        String wire = "OE_ENV:READY\nOE_ENV:BASE ADMIN 2048\n" + plan + "OE_ENV:SAFE\nOE_ENV:UPDATED\n";
        var stale = new DebianSetup(new ByteArrayInputStream(wire.getBytes(US_ASCII)), sent,
                () -> !sent.toString(US_ASCII).contains("INDEX update"), ServerWorkspacePolicy.DEBIAN);
        assertThrows(DebianSetup.Problem.class, () -> stale.install(approval));
        assertFalse(sent.toString(US_ASCII).contains("--yes"));
    }

    @Test public void rejectsInvalidProjectBeforeOpeningShell() {
        for (String input : List.of("notes-api-123456;pwd", "../notes-api-000000", "notes-api-abcdef\n")) {
            assertThrows(DebianSetup.Problem.class, () -> guest("").startNotes(input, new byte[0]));
        }
        assertEquals(0, sent.size());
    }

    @Test public void failedStartExplainsWhichPortToCheck() {
        var problem = assertThrows(DebianSetup.Problem.class,
                () -> guest("").startNotes("notes-api-000000", new byte[0]));
        assertTrue(problem.getMessage().contains("8001"));
    }

    @Test public void backupCannotSelectArbitraryGuestPaths() {
        assertThrows(DebianSetup.Problem.class, () -> guest("").backupNotes("../source", "notes-backup-abcdef"));
        assertThrows(DebianSetup.Problem.class, () -> guest("").backupNotes("notes-api-ab1234", "../other"));
        assertEquals(0, sent.size());
    }
}
