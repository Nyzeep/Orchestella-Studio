package io.github.nyzeep.orchestella;

import static io.github.nyzeep.orchestella.W0204ScrollGeometry.Move.FORWARD;
import static io.github.nyzeep.orchestella.W0204ScrollGeometry.Move.NUDGE_BACK;
import static io.github.nyzeep.orchestella.W0204ScrollGeometry.Move.NUDGE_FORWARD;
import static io.github.nyzeep.orchestella.W0204ScrollGeometry.Move.STOP;
import static io.github.nyzeep.orchestella.W0204ScrollGeometry.Position.ABOVE_TOP;
import static io.github.nyzeep.orchestella.W0204ScrollGeometry.Position.BELOW_BOTTOM;
import static io.github.nyzeep.orchestella.W0204ScrollGeometry.Position.MISSING;
import static io.github.nyzeep.orchestella.W0204ScrollGeometry.Position.VISIBLE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class W0204ScrollGeometryTest {
    private static final W0204ScrollGeometry PORTRAIT = new W0204ScrollGeometry(0, 264, 1080, 1840);

    @Test
    public void expandedUmlRootfsDoesNotSendRockyTitleBehindTopBar() {
        // Synthetic 1080 x 1920 layout after expansion. The old 78% -> 22% gesture
        // moved content by 1075 px even before any fling.
        assertEquals(ABOVE_TOP, PORTRAIT.positionOf(560, 175, 820, 239));

        W0204ScrollGeometry.Swipe swipe = PORTRAIT.swipe(FORWARD);
        int distance = swipe.startY() - swipe.endY();
        assertEquals(540, swipe.x());
        assertTrue(distance > 0 && distance <= 600);
        assertTrue(swipe.startY() < 1840 && swipe.endY() >= 264);
        assertEquals(VISIBLE, PORTRAIT.positionOf(560, 1250 - distance, 820, 1314 - distance));
    }

    @Test
    public void waitsForATappableCenterClearOfTheHeaderAndBottomEdge() {
        assertEquals(ABOVE_TOP, PORTRAIT.positionOf(560, 225, 820, 290));
        assertEquals(VISIBLE, PORTRAIT.positionOf(560, 225, 820, 305));
        assertEquals(BELOW_BOTTOM, PORTRAIT.positionOf(560, 1824, 820, 1870));
        assertEquals(MISSING, PORTRAIT.positionOf(560, 600, 560, 650));
        assertEquals(MISSING, PORTRAIT.positionOf(1081, 600, 1330, 650));
    }

    @Test
    public void shortRollbackCanRecoverTheRockyTitleFromBehindTheTopBar() {
        W0204ScrollGeometry.Search search = new W0204ScrollGeometry.Search(6);
        assertEquals(NUDGE_FORWARD, search.next(VISIBLE, false));
        assertEquals(NUDGE_BACK, search.next(ABOVE_TOP, true));

        W0204ScrollGeometry.Swipe rollback = PORTRAIT.swipe(NUDGE_BACK);
        int distance = rollback.endY() - rollback.startY();
        assertTrue(distance > 0 && distance <= 180);
        assertTrue(rollback.startY() >= 264 && rollback.endY() < 1840);
        assertEquals(VISIBLE, PORTRAIT.positionOf(560, 225 + distance, 820, 290 + distance));
    }

    @Test
    public void confirmedListEndRecoversAnUnseenRockyTitle() {
        W0204ScrollGeometry.Search search = new W0204ScrollGeometry.Search(6);
        assertEquals(FORWARD, search.next(MISSING, false));
        assertEquals(NUDGE_FORWARD, search.next(MISSING, true));

        W0204ScrollGeometry.Move move = search.next(MISSING, true);
        assertEquals(NUDGE_BACK, move);
        W0204ScrollGeometry.Swipe rollback = PORTRAIT.swipe(move);
        int distance = rollback.endY() - rollback.startY();
        // The title is wholly behind the bar at the list end, so the lookup yields no node.
        assertEquals(VISIBLE, PORTRAIT.positionOf(560, 146 + distance, 820, 210 + distance));
    }

    @Test
    public void rockyCardActionNearBottomUsesAShortForwardStep() {
        W0204ScrollGeometry.Search search = new W0204ScrollGeometry.Search(6);
        assertEquals(VISIBLE, PORTRAIT.positionOf(560, 1494, 820, 1558));
        assertEquals(BELOW_BOTTOM, PORTRAIT.positionOf(545, 1803, 970, 1935));
        W0204ScrollGeometry.Swipe swipe = PORTRAIT.swipe(search.next(BELOW_BOTTOM, false));
        int distance = swipe.startY() - swipe.endY();
        assertTrue(distance > 0 && distance <= 250);
        assertEquals(VISIBLE, PORTRAIT.positionOf(545, 1803 - distance, 970, 1935 - distance));
    }

    @Test
    public void disappearingMarkerGetsBoundedRollback() {
        W0204ScrollGeometry.Search search = new W0204ScrollGeometry.Search(6);
        assertEquals(NUDGE_FORWARD, search.next(VISIBLE, false));
        assertEquals(NUDGE_BACK, search.next(MISSING, true));
        assertEquals(NUDGE_BACK, search.next(MISSING, true));
        assertEquals(STOP, search.next(MISSING, true));
    }

    @Test
    public void absentTargetStopsAfterOneBackscanAtConfirmedListEnd() {
        W0204ScrollGeometry.Search missingTarget = new W0204ScrollGeometry.Search(6);
        assertEquals(FORWARD, missingTarget.next(MISSING, false));
        // A lazy list can announce its last item before it has fully entered the viewport.
        assertEquals(NUDGE_FORWARD, missingTarget.next(MISSING, true));
        assertEquals(FORWARD, missingTarget.next(MISSING, false));
        assertEquals(NUDGE_FORWARD, missingTarget.next(MISSING, true));
        assertEquals(NUDGE_BACK, missingTarget.next(MISSING, true));
        assertEquals(STOP, missingTarget.next(MISSING, false));
    }

    @Test
    public void rollbackHasAFiniteBudgetWithoutBoundaryEvents() {
        W0204ScrollGeometry.Search search = new W0204ScrollGeometry.Search(4);
        assertEquals(NUDGE_BACK, search.next(ABOVE_TOP, false));
        assertEquals(NUDGE_BACK, search.next(ABOVE_TOP, false));
        assertEquals(STOP, search.next(ABOVE_TOP, false));
    }

    @Test
    public void coordinateOnlySearchBackscansOnceAfterTheForwardBudget() {
        W0204ScrollGeometry.Search missingTarget = new W0204ScrollGeometry.Search(2);
        assertEquals(FORWARD, missingTarget.next(MISSING, false));
        assertEquals(FORWARD, missingTarget.next(MISSING, false));
        assertEquals(NUDGE_BACK, missingTarget.next(MISSING, false));
        assertEquals(STOP, missingTarget.next(MISSING, false));
    }

    @Test
    public void gestureStaysInsideAnOffsetContainerInLandscape() {
        W0204ScrollGeometry landscape = new W0204ScrollGeometry(0, 175, 1920, 1010);
        W0204ScrollGeometry container = landscape.within(120, 130, 900, 620);
        W0204ScrollGeometry.Swipe swipe = container.swipe(FORWARD);
        assertEquals(510, swipe.x());
        assertTrue(swipe.startY() < 620 && swipe.endY() >= 175);
        assertTrue(swipe.startY() > swipe.endY());
        assertNull(landscape.within(120, 22, 900, 164).swipe(FORWARD));
    }
}
