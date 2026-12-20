package io.github.nyzeep.orchestella.compat

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.PhoneDocuments
import org.junit.Assert.assertArrayEquals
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
            val pending = FileStep.Picker(session, PhoneDocuments.Document("test.bin", data))
            assertFalse(pending.takeResult(session, exporting = true))
            assertTrue(pending.launchOnce())
            assertFalse(pending.launchOnce())
            assertTrue(pending.takeResult(session, exporting = true))
            assertArrayEquals(data, pending.export!!.data)
            assertFalse(pending.takeResult(session, exporting = true))
            assertFalse(pending.launchOnce())
        }
    }

    @Test fun aResultCannotSwitchSessionsOrDirections() {
        CompatSession(app).use { session ->
            val pending = FileStep.Picker(session)
            assertTrue(pending.launchOnce())
            CompatSession(app).use { next ->
                assertFalse(pending.takeResult(next, exporting = false))
            }
            assertFalse(pending.takeResult(session, exporting = false))
            val wrongDirection = FileStep.Picker(session)
            assertTrue(wrongDirection.launchOnce())
            assertFalse(wrongDirection.takeResult(session, exporting = true))
            val fresh = FileStep.Picker(session)
            assertTrue(fresh.launchOnce())
            assertTrue(fresh.takeResult(session, exporting = false))
        }
    }
}
