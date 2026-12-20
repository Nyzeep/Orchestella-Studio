package io.github.nyzeep.orchestella.compat

import org.junit.Assert.*
import org.junit.Test

class VulkanSeriesTest {
    @Test fun linuxDecimalOutputAndScreenCoordinates() {
        val data = requireNotNull(VulkanSeries.parse(" -.5\t+1.5e0\r\n.50  "))
        assertArrayEquals(doubleArrayOf(-.5, 1.5, .5), data.values, 0.0)
        assertArrayEquals(floatArrayOf(.91f, .09f, .5f), data.y, .0001f)
        assertFalse(data.example)
        assertEquals("-0.5", VulkanSeries.format(data.low))
        assertEquals("1000", VulkanSeries.format(1000.0))
        assertEquals("1.2e-09", VulkanSeries.format(1.2e-9))
    }

    @Test fun normalizationKeepsFiniteExtremesFlatLinesAndTinyNumbers() {
        val flat = requireNotNull(VulkanSeries.parse("3 3 3", example = true))
        assertTrue(flat.example)
        assertArrayEquals(floatArrayOf(.5f, .5f, .5f), flat.y, 0f)
        for (values in listOf("-1.7e308 0 1.7e308", "-4.9e-324 0 4.9e-324")) {
            val points = requireNotNull(VulkanSeries.parse(values))
            assertArrayEquals(floatArrayOf(.91f, .5f, .09f), points.y, .0001f)
        }
    }

    @Test fun malformedAndOverLimitFilesNeverBecomeAnExample() {
        for (input in listOf("", "1", "1\u0000 2", "1 NaN", "0 1e999", "0 +Infinity",
            "1 2X", "1,2", "1 0x1f", "3f 2", "1 .", "1 2\n\u001b[2J", "0 ".repeat(2049),
            "1 " + "2".repeat(49), "3 1" + " ".repeat(65534))) {
            assertNull(VulkanSeries.parse(input))
        }
        assertEquals(2048, VulkanSeries.parse("0 ".repeat(2048))?.values?.size)
    }
}
