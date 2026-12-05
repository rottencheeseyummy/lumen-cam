package com.littlekenzy.lumencam.feature.cleanshot.processing

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Gyroscope-based handheld vs tripod stability detector (Section 7):
 *  - Detects rock-steady tripod placement (`meanAngularRate < 0.015 rad/s` for > 1 s) so Smart Duration
 *    can comfortably extend up to 15–30 s.
 *  - Detects excessive camera shake (`peakRate > 0.45 rad/s`) so UI displays `"Keep the phone still"`.
 */
class TripodDetector(context: Context) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    @Volatile var isOnTripod: Boolean = false
        private set
    @Volatile var isMovingTooMuch: Boolean = false
        private set

    private var emaRate = 0.08f
    private var steadySinceMs = 0L
    private var started = false

    fun start() {
        if (started || gyro == null) return
        started = true
        emaRate = 0.08f
        steadySinceMs = 0L
        isOnTripod = false
        isMovingTooMuch = false
        sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        if (!started) return
        started = false
        sm.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val rx = event.values[0]
        val ry = event.values[1]
        val rz = event.values[2]
        val mag = sqrt(rx * rx + ry * ry + rz * rz)
        emaRate += (mag - emaRate) * 0.15f
        val now = System.currentTimeMillis()
        isMovingTooMuch = emaRate > 0.42f
        if (emaRate < 0.018f) {
            if (steadySinceMs == 0L) steadySinceMs = now
            isOnTripod = (now - steadySinceMs) >= 1_000L
        } else {
            steadySinceMs = 0L
            isOnTripod = false
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
