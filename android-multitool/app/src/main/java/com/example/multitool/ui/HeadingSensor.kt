package com.example.multitool.ui

import android.app.Activity
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.example.multitool.scan.Heading

/** Live phone heading. Works from a magnetic compass or, without one, from the gyroscope. */
class HeadingSensor(private val activity: Activity, private val onChange: () -> Unit) :
    SensorEventListener {

    private val manager = activity.getSystemService(Activity.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? =
        manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: manager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
            ?: manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    val available get() = sensor != null
    /** Gyro-only headings restart from a random zero each time, so a set front is lost. */
    val relative get() = sensor?.type == Sensor.TYPE_GAME_ROTATION_VECTOR
    var degrees: Double? = null
        private set
    var needsCalibration = false
        private set

    private val matrix = FloatArray(9)
    private var lastNotifyNs = 0L

    fun start() {
        sensor?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() {
        manager.unregisterListener(this)
        degrees = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        @Suppress("DEPRECATION")
        val now = Heading.of(matrix, activity.windowManager.defaultDisplay.rotation) ?: return
        degrees = degrees?.let { Heading.blend(it, now, 0.25) } ?: now
        if (event.timestamp - lastNotifyNs > 60_000_000L) {
            lastNotifyNs = event.timestamp
            onChange()
        }
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {
        needsCalibration = !relative && (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE ||
                accuracy == SensorManager.SENSOR_STATUS_ACCURACY_LOW)
    }
}
