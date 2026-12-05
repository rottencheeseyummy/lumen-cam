package com.littlekenzy.lumencam.feature.eraser.ml

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

data class DeviceHealthSnapshot(
    val thermalThrottled: Boolean,
    val batteryPercent: Int,
    val lowBattery: Boolean,
)

/**
 * Monitors thermal throttling (API 29+ PowerManager) and battery level (<15%) so heavy ML /
 * multi-frame fusion gracefully reduces resolution and informs the user (Section 3).
 */
class ThermalBatteryMonitor(private val context: Context) {

    fun snapshot(): DeviceHealthSnapshot {
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val status = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            status >= PowerManager.THERMAL_STATUS_MODERATE
        } else {
            false
        }

        val batteryPct = runCatching {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0 && scale > 0) (level * 100) / scale else 100
        }.getOrDefault(100)

        return DeviceHealthSnapshot(
            thermalThrottled = thermal,
            batteryPercent = batteryPct,
            lowBattery = batteryPct in 1..14,
        )
    }
}
