package io.github.nyzeep.orchestella.compat

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.PhoneDocuments
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class CompatFilePickerTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test fun recreationDoesNotRelaunchOrReuseAnExport() {
        CompatSession(app).use { session ->
            val data = byteArrayOf(0, -1, 10)
            val snapshot = CompatExport.document(PhoneDocuments.Document("test.bin", data))
            val pending = FileStep.Picker(session, snapshot)
            assertFalse(pending.takeResult(session, pending))
            assertTrue(pending.launchOnce())
            assertFalse(pending.launchOnce())
            assertTrue(pending.takeResult(session, pending))
            assertSame(snapshot, pending.export)
            assertNotEquals(pending.key, FileStep.Picker(session, snapshot).key)
            assertFalse(pending.takeResult(session, pending))
            assertFalse(pending.launchOnce())
        }
    }

    @Test fun aResultCannotSwitchSessionsOrRequests() {
        CompatSession(app).use { session ->
            val pending = FileStep.Picker(session)
            assertTrue(pending.launchOnce())
            CompatSession(app).use { next ->
                assertFalse(pending.takeResult(next, pending))
            }
            assertFalse(pending.takeResult(session, pending))
            val previous = FileStep.Picker(session, CompatExport.document(PhoneDocuments.Document("a", byteArrayOf())))
            assertTrue(previous.launchOnce())
            val fresh = FileStep.Picker(session)
            assertTrue(fresh.launchOnce())
            assertFalse(previous.takeResult(session, fresh))
            assertTrue(fresh.takeResult(session, fresh))
        }
    }
}
