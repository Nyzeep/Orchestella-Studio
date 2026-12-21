package io.github.nyzeep.orchestella.ui.screens.distros

import android.app.Activity
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nyzeep.orchestella.UmlRootfsCardState
import io.github.nyzeep.orchestella.flutterbridge.AndroidWorkspaceHostPort
import io.github.nyzeep.orchestella.flutterbridge.CatalogPayloadFacts
import io.github.nyzeep.orchestella.flutterbridge.CatalogPayloadStatus
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.ui.oe3.icons.Oe3DistroIcons
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DistrosUiStateTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun prismCatalogPreservesInstalledManifestIdentityWithoutCreatingAnInstance() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val store = InstanceLifecycle.FileStore(tmp.newFolder().toPath())
            val port = AndroidWorkspaceHostPort(
                activity.get(), store, { error("Unexpected launch") }, { _, _ -> error("Unexpected stop") },
            )
            val catalog = DistroCatalogRegistry.getInstance().listAll()
            val entries = port.listDistroCatalog()
            assertTrue(catalog.isNotEmpty())
            assertEquals(catalog.map { it.id() }, entries.take(catalog.size).map { it.id })
            assertEquals(entries.size, entries.distinctBy { it.id }.size)
            for ((manifest, entry) in catalog.zip(entries)) {
                assertEquals(manifest.version(), entry.version)
                assertEquals(manifest.architecture(), entry.architecture)
                assertEquals(manifest.rootfsFileName(), entry.rootfsFileName)
                assertEquals(manifest.sizeBytes(), entry.rootfsSizeBytes)
                assertEquals(manifest.sha256().take(8), entry.sha256Prefix)
                assertEquals(Oe3DistroIcons.brandOf(manifest.id())?.displayName, entry.displayName)
                assertTrue(entry.recommendedEngine.isEmpty())
                if (!entry.creatable) assertFalse(entry.refusalReason.isNullOrBlank())
            }
            assertTrue(store.list().isEmpty())
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun verifiedPayloadNeverOverridesPerDistributionEligibility() {
        for (status in CatalogPayloadStatus.entries) for (qemu in listOf(true, false, null)) {
            for (uml in listOf(true, false)) {
                val options = CatalogPayloadFacts.options(status, qemu, uml)
                assertEquals(status == CatalogPayloadStatus.VERIFIED && qemu == true, options.qemu)
                assertEquals(uml, options.uml)
                assertEquals(options.qemu || uml, options.configurable)
                assertEquals(!options.configurable, !options.reason.isNullOrBlank())
                assertTrue(options.recommended.isEmpty())
            }
        }
    }

    @Test fun rootfsProgressAndFailureKeepTheOriginalSafetyContract() {
        assertEquals(UmlRootfsCardState.Phase.DISABLED, UmlRootfsCardState.disabled().phase())
        assertEquals(UmlRootfsCardState.Phase.NOT_READY, UmlRootfsCardState.notReady().phase())
        val connecting = UmlRootfsCardState.downloading(-1, 100)
        assertEquals(UmlRootfsCardState.CardModel.PROGRESS_INDETERMINATE, connecting.progressPercent())
        assertEquals(42, UmlRootfsCardState.downloading(42, 100).progressPercent())
        assertEquals(100, UmlRootfsCardState.downloading(101, 100).progressPercent())
        val failure = UmlRootfsCardState.failed(IOException("private transport details"))
        assertEquals(UmlRootfsCardState.Phase.FAILED, failure.phase())
        assertEquals("uml-rootfs-transport-failure", failure.failureReason())
    }
}
