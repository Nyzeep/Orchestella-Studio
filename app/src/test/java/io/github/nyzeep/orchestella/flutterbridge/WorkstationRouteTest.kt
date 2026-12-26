package io.github.nyzeep.orchestella.flutterbridge

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class WorkstationRouteTest {
    @Test fun unissuedAndReplayedIntentsCannotSelectAWorkspaceDetail() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val previous = WorkstationRoute.guestFeatures(app, "previous")
        assertNull(WorkstationRoute.take(Intent(previous).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
        assertNull(WorkstationRoute.take(previous))
        val detail = WorkstationRoute.instanceDetail(app, "selected")
        assertEquals(listOf("instance_detail", "selected"), WorkstationRoute.take(detail))
        assertNull(WorkstationRoute.take(detail))
        val stale = WorkstationRoute.advanced(app)
        val intent = WorkstationRoute.guestFeatures(app, "test-guest")
        assertNull(WorkstationRoute.take(stale))
        assertNull(WorkstationRoute.take(Intent().putExtra("orchestella.workspace.ticket", "guest_features")))
        assertEquals(listOf("guest_features", "test-guest"), WorkstationRoute.take(intent))
        assertNull(WorkstationRoute.take(intent))
        assertEquals(listOf("system", null), WorkstationRoute.take(WorkstationRoute.advanced(app)))
        assertEquals(listOf("system", "selected"),
            WorkstationRoute.take(WorkstationRoute.advanced(app, "selected")))
    }
}
