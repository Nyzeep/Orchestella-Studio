package io.github.nyzeep.orchestella

import android.os.BatteryManager
import io.github.nyzeep.orchestella.ui.screens.hardware.HardwareBatteryCharging
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Device readings are independent of the workstation UI. */
class BatteryFactProviderTest {
    @Test
    fun collectedFactsPreserveBothCapacityAndChargeStateWhenTemperatureIsMissing() {
        val facts = BatteryFactProvider.factsFrom(
            level = 3,
            scale = 5,
            temperatureTenths = Int.MIN_VALUE,
            capacityPercent = 78,
            status = BatteryManager.BATTERY_STATUS_CHARGING,
        )
        assertEquals(78, facts.percent)
        assertEquals(HardwareBatteryCharging.Charging, facts.charging)
        assertNull(facts.temperatureCelsius)
    }

    @Test
    fun temperatureIsConvertedFromTenthsOfACelsius() {
        val facts = BatteryFactProvider.factsFrom(
            level = 76,
            scale = 100,
            temperatureTenths = 315,
            capacityPercent = null,
        )

        assertEquals(76, facts.percent)
        assertEquals(31.5f, facts.temperatureCelsius!!, 0.0001f)
    }

    @Test
    fun coldReadingsKeepTheirSign() {
        val facts = BatteryFactProvider.factsFrom(80, 100, -50, null)

        assertEquals(-5f, facts.temperatureCelsius!!, 0.0001f)
    }

    @Test
    fun missingTemperatureStaysNullInsteadOfZero() {
        assertNull(BatteryFactProvider.factsFrom(80, 100, null, null).temperatureCelsius)
        assertNull(BatteryFactProvider.factsFrom(80, 100, 0, null).temperatureCelsius)
        assertNull(BatteryFactProvider.factsFrom(80, 100, Int.MIN_VALUE, null).temperatureCelsius)
    }

    @Test
    fun levelOverScaleIsTheFallbackWhenCapacityIsUnavailable() {
        assertEquals(76, BatteryFactProvider.factsFrom(76, 100, null, null).percent)
        assertEquals(21, BatteryFactProvider.factsFrom(42, 200, null, null).percent)
        assertEquals(33, BatteryFactProvider.factsFrom(1, 3, null, null).percent)
    }

    @Test
    fun capacityPropertyWinsOverTheBroadcastLevel() {
        assertEquals(76, BatteryFactProvider.factsFrom(50, 100, null, 76).percent)
    }

    @Test
    fun unusableCapacityFallsBackToTheBroadcastLevel() {
        assertEquals(50, BatteryFactProvider.factsFrom(50, 100, null, -1).percent)
        assertEquals(50, BatteryFactProvider.factsFrom(50, 100, null, 120).percent)
    }

    @Test
    fun brokenScaleAndMissingLevelDegradeToNullInsteadOfThrowing() {
        assertNull(BatteryFactProvider.factsFrom(50, 0, null, null).percent)
        assertNull(BatteryFactProvider.factsFrom(50, -7, null, null).percent)
        assertNull(BatteryFactProvider.factsFrom(null, 100, null, null).percent)

        val empty = BatteryFactProvider.factsFrom(null, null, null, null)
        assertNull(empty.percent)
        assertNull(empty.temperatureCelsius)
    }

    @Test
    fun outOfScaleLevelIsClampedToAValidPercent() {
        assertEquals(100, BatteryFactProvider.factsFrom(120, 100, null, null).percent)
    }

    @Test
    fun absentBroadcastStillKeepsTheCapacityProperty() {
        assertEquals(76, BatteryFactProvider.factsFromIntent(null, 76).percent)
        assertNull(BatteryFactProvider.factsFromIntent(null, 76).temperatureCelsius)
    }

    @Test
    fun chargingStatusMapsToTheProductStates() {
        fun charging(status: Int?) = BatteryFactProvider.factsFrom(50, 100, null, null, status).charging

        assertEquals(HardwareBatteryCharging.Charging, charging(BatteryManager.BATTERY_STATUS_CHARGING))
        assertEquals(HardwareBatteryCharging.Full, charging(BatteryManager.BATTERY_STATUS_FULL))
        assertEquals(HardwareBatteryCharging.Discharging, charging(BatteryManager.BATTERY_STATUS_DISCHARGING))
        // Plugged but not charging, or no status at all: the page must not invent a label.
        assertEquals(HardwareBatteryCharging.Unknown, charging(BatteryManager.BATTERY_STATUS_NOT_CHARGING))
        assertEquals(HardwareBatteryCharging.Unknown, charging(BatteryManager.BATTERY_STATUS_UNKNOWN))
        assertEquals(HardwareBatteryCharging.Unknown, charging(null))
    }
}
