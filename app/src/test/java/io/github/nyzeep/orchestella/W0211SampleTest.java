package io.github.nyzeep.orchestella;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class W0211SampleTest {
    @Test public void deniedUpdateStillStopsBeforeRetry() throws Exception {
        List<String> events = new ArrayList<>();
        AutoCloseable stop = () -> events.add("stop");
        IOException denied = new IOException("XBPS_SELF_UPDATE=approval_required");
        assertSame(denied, assertThrows(IOException.class, () -> W0211Sample.run(() -> {
            events.add("preview");
            throw denied;
        }, stop)));
        W0211Sample.run(() -> events.add("retry"), stop);
        assertEquals(List.of("preview", "stop", "retry", "stop"), events);
    }

    @Test public void shutdownFailureCannotPassOrHideGuestFailure() {
        AssertionError unclean = new AssertionError("unclean QA shutdown");
        AutoCloseable stop = () -> { throw unclean; };
        assertSame(unclean, assertThrows(AssertionError.class, () -> W0211Sample.run(() -> {}, stop)));
        IOException denied = new IOException("approval_required");
        assertSame(denied, assertThrows(IOException.class,
                () -> W0211Sample.run(() -> { throw denied; }, stop)));
        assertArrayEquals(new Throwable[]{unclean}, denied.getSuppressed());
    }
}
