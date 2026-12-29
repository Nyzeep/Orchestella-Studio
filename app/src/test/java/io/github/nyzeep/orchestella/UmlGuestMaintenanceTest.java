package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class UmlGuestMaintenanceTest {
    private static UmlGuestMaintenance.Identity selected(String id, String path) {
        return new UmlGuestMaintenance.Identity(id, 1, 2, Path.of(path), "debian", "13",
                "full-smp-arm64", "1".repeat(64));
    }

    @Test public void onlyAnUnexpiredMatchingVolumeAndBundleCanBeApproved() {
        var source = selected("first", "one.raw");
        var ticket = new UmlGuestMaintenance.Ticket(source, "2".repeat(64), "target", "confirmed", 5);
        assertTrue(ticket.matches(source, "target", "confirmed", 6));
        assertFalse(ticket.matches(selected("second", "one.raw"), "target", "confirmed", 6));
        assertFalse(ticket.matches(selected("first", "other.raw"), "target", "confirmed", 6));
        assertFalse(ticket.matches(source, "new", "confirmed", 6));
        assertFalse(ticket.matches(source, "target", "wrong", 6));
        assertFalse(ticket.matches(source, "target", "confirmed", 4));
        assertFalse(ticket.matches(source, "target", "confirmed", TimeUnit.MINUTES.toNanos(11)));
    }

    @Test public void missingOrReplayedConfirmationCannotOpenAnyDisk() {
        for (String confirmation : new String[]{null, "", " ", "not-issued"}) {
            var result = UmlGuestMaintenance.apply(null, "first", confirmation);
            assertEquals("BLOCKED", result.state());
            assertEquals("", result.confirmationToken());
        }
    }

    @Test public void staleApprovalDoesNotConsumeAReplacementTicket() {
        var queue = new UmlGuestMaintenance.Confirmations();
        var first = new UmlGuestMaintenance.Ticket(selected("first", "one.raw"), "old", "t", "a", 1);
        var next = new UmlGuestMaintenance.Ticket(selected("first", "one.raw"), "new", "t", "b", 2);
        queue.issue(first);
        queue.issue(next);
        assertEquals(null, queue.consume("first", "a"));
        assertEquals(next, queue.consume("first", "b"));
        assertEquals(null, queue.consume("first", "b"));
        assertEquals("IDLE", UmlGuestMaintenance.phase("first"));
    }
}
