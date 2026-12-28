package com.yovaraj.scannora.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Spirit level. The gravity sensor blends the gyroscope with the accelerometer, so the bubble stays
 * calm in the hand. Phones without a gyroscope fall back to a smoothed accelerometer.
 */
class Level(c: Context, private val change: (x: Float, y: Float, degrees: Float) -> Unit) : SensorEventListener {
    private val sm = c.getSystemService(SensorManager::class.java)
    private val gravity: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val sensor = gravity ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val v = FloatArray(3)

    val available get() = sensor != null

    fun start() {
        sensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() = sm.unregisterListener(this)

    override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit

    override fun onSensorChanged(e: SensorEvent) {
        val k = if (gravity != null) 0.6f else 0.12f
        for (i in 0..2) v[i] += (e.values[i] - v[i]) * k
        val g = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (g < 1f) return
        val degrees = Math.toDegrees(acos((abs(v[2]) / g).coerceAtMost(1f)).toDouble()).toFloat()
        // The bubble floats to the high side, like a real one.
        change(v[0] / g, -v[1] / g, degrees)
    }
}
