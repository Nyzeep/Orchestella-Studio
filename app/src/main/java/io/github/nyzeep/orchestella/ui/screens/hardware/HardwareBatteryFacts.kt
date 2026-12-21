package io.github.nyzeep.orchestella.ui.screens.hardware

/** 充电状态；[Unknown] 表示本次读数没有携带该信息，页面不臆测。 */
enum class HardwareBatteryCharging { Unknown, Charging, Full, Discharging }

/** 电池读数；呼入方把 `EXTRA_TEMPERATURE` 的 0.1°C 单位换算后再传入。 */
data class HardwareBatteryFacts(
    val percent: Int? = null,
    val temperatureCelsius: Float? = null,
    val charging: HardwareBatteryCharging = HardwareBatteryCharging.Unknown,
)
