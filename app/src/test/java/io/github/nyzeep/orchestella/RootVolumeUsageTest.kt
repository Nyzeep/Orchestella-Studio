package io.github.nyzeep.orchestella

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Test

class RootVolumeUsageTest {
    private val path = Paths.get("unused.raw")

    @Test
    fun sparseAllocationUsesBlocksIncludingZeroInsteadOfLogicalCapacity() {
        assertEquals(3_826_581_504L, RootVolumeUsage.measure(path, true) { 7_473_792L })
        assertEquals(0L, RootVolumeUsage.measure(path, true) { 0L })
        assertEquals(512L, RootVolumeUsage.measure(path, true) { 1L })
    }

    @Test
    fun unknownAllocationIsNeverDisplayedAsZeroOrFull() {
        assertEquals(-1L, RootVolumeUsage.measure(path, true) { throw IOException("offline") })
        assertEquals(-1L, RootVolumeUsage.measure(path, true) { -1L })
        assertEquals(-1L, RootVolumeUsage.measure(path, true) { Long.MAX_VALUE })
    }

    @Test
    fun nonUmlImagesRetainTheirOriginalFileSizePath() {
        val image = Files.createTempFile("image", ".disk")
        try {
            Files.write(image, byteArrayOf(1, 2, 3))
            assertEquals(3L, RootVolumeUsage.measure(image, false) { throw AssertionError() })
        } finally {
            Files.deleteIfExists(image)
        }
    }
}
