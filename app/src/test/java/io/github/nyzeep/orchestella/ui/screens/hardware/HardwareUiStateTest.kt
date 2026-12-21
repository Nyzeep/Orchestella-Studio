package io.github.nyzeep.orchestella.ui.screens.hardware

import io.github.nyzeep.orchestella.BatteryFactProvider
import io.github.nyzeep.orchestella.flutterbridge.AndroidWorkspaceHostPort
import io.github.nyzeep.orchestella.flutterbridge.HostHardwareInfoData
import io.github.nyzeep.orchestella.flutterbridge.TelemetrySnapshot
import io.github.nyzeep.orchestella.ui.screens.common.formatGigabytes
import java.io.File
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pin the hardware facts and disclosure boundary of the actual Prism bridge. */
class HardwareUiStateTest {
    @Test fun hardwareAndTelemetryCannotAcquireDeviceIdentifiers() {
        fun fields(type: Class<*>) = type.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .map { it.name }.toSet()
        assertEquals(
            setOf(
                "totalCores", "recommendedCores", "totalRamMb", "availRamMb", "recommendedRamMb",
                "maxSafeRamMb", "storageTotalBytes", "storageAvailBytes", "architecture", "pageSizeBytes",
                "kernelVersion", "recommendedEngineId", "recommendedEngineLabel", "engines",
            ),
            fields(HostHardwareInfoData::class.java),
        )
        assertEquals(
            setOf(
                "cpuKnown", "cpuHostCores", "cpuAllocatedCores", "cpuFraction",
                "ramKnown", "ramUsedBytes", "ramTotalBytes", "ramFraction",
                "storageKnown", "storageUsedBytes", "storageTotalBytes", "storageFraction", "sampledAtEpochMs",
            ),
            fields(TelemetrySnapshot::class.java),
        )
        val base = File("src/main/java/io/github/nyzeep/orchestella/flutterbridge/AndroidWorkspaceHostPort.kt")
        val source = (if (base.isFile) base else File("app", base.path)).readText()
        for (method in listOf("readHostHardwareInfo()", "readTelemetry(activeInstanceId:")) {
            val body = source.substringAfter("override fun $method", "").substringBefore("\n    }")
            assertTrue(body.isNotBlank())
            for (token in listOf("TelephonyManager", "getSerial", "ANDROID_ID", "FINGERPRINT", "IMEI", "MacAddress")) {
                assertFalse("$method must not read $token", body.contains(token, ignoreCase = true))
            }
        }
    }

    @Test fun unavailableEnginesAndExperimentalAccelerationAreNeverPresentedAsReady() {
        for (qa in listOf(false, true)) for (fast in listOf(false, true)) for (full in listOf(false, true)) {
            for (pageSize in listOf(0L, 4096L, 16384L)) {
                val result = AndroidWorkspaceHostPort.projectEngineCapabilities(
                    qa, fast, full, "实验选项", "仅用于编译", pageSize,
                )
                val entries = result.engines.associateBy { it.engineId }
                assertEquals(setOf("qemu", "uml_fast", "uml_full", "avf"), entries.keys)
                assertTrue(entries.getValue("qemu").available)
                assertEquals(pageSize == 4096L && fast, entries.getValue("uml_fast").available)
                assertEquals(pageSize == 4096L && full, entries.getValue("uml_full").available)
                assertFalse(entries.getValue("avf").available)
                assertFalse(entries.getValue("avf").recommended)
                assertEquals("仅用于编译", entries.getValue("avf").detail)
                val recommended = result.engines.single { it.recommended }
                assertTrue(recommended.available)
                assertEquals(result.recommendedEngineId, recommended.engineId)
                if (!qa || pageSize != 4096L) assertEquals("qemu", recommended.engineId)
            }
        }
    }

    @Test fun batteryReadingsKeepUnknownSeparateFromZero() {
        for (percent in listOf(0, 50, 100)) {
            val facts = BatteryFactProvider.factsFrom(percent, 100, 365, null)
            assertEquals(percent, facts.percent)
            assertEquals(36.5f, requireNotNull(facts.temperatureCelsius), .0001f)
        }
        val absent = BatteryFactProvider.factsFrom(null, null, 0, null)
        assertNull(absent.percent)
        assertNull(absent.temperatureCelsius)
        assertEquals(HardwareBatteryCharging.Unknown, absent.charging)
    }

    @Test fun gigabytesUseBinaryUnitsAndOneDecimalOnlyWhenNeeded() {
        val gb = 1024L * 1024 * 1024
        assertEquals("0 GB", formatGigabytes(0))
        assertEquals("8 GB", formatGigabytes(8 * gb))
        assertEquals("128 GB", formatGigabytes(128 * gb))
        assertEquals("7.4 GB", formatGigabytes((7.4 * gb).toLong()))
        assertEquals("0 GB", formatGigabytes(-5))
    }
}
