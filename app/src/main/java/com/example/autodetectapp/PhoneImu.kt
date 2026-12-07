package com.example.autodetectapp

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.atan2
import kotlin.math.asin
import kotlin.math.sqrt

data class ImuSample(
    val timestampNs: Long,
    val angularVelocityX: Float,
    val angularVelocityY: Float,
    val angularVelocityZ: Float,
    val linearAccelerationX: Float,
    val linearAccelerationY: Float,
    val linearAccelerationZ: Float,
    val orientationValid: Boolean,
    val orientationX: Float,
    val orientationY: Float,
    val orientationZ: Float,
    val orientationW: Float,
    val orientationAccuracyRad: Float,
) {
    /** Yaw, pitch, roll in degrees from the fused rotation vector. */
    fun yawPitchRollDegrees(): FloatArray {
        val x = orientationX
        val y = orientationY
        val z = orientationZ
        val w = orientationW
        val yaw = atan2(2f * (w * z + x * y), 1f - 2f * (y * y + z * z))
        val sinPitch = (2f * (w * y - z * x)).coerceIn(-1f, 1f)
        val pitch = asin(sinPitch)
        val roll = atan2(2f * (w * x + y * z), 1f - 2f * (x * x + y * y))
        return floatArrayOf(
            Math.toDegrees(yaw.toDouble()).toFloat(),
            Math.toDegrees(pitch.toDouble()).toFloat(),
            Math.toDegrees(roll.toDouble()).toFloat(),
        )
    }
}

/**
 * Accelerometer, gyroscope, and the fused rotation vector.
 * Rotation vector is the phone's attitude quaternion (accelerometer + gyro + magnetometer).
 * Axes: +X right, +Y up, +Z out of the screen in natural orientation.
 */
class PhoneImu(
    context: Context,
    private val onSample: (ImuSample) -> Unit,
) : SensorEventListener {
    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val rotationVector = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    val available: Boolean = accelerometer != null && gyroscope != null && rotationVector != null

    private val lock = Any()
    private var ax = 0f
    private var ay = 0f
    private var az = 0f
    private var hasAccel = false
    private var ox = 0f
    private var oy = 0f
    private var oz = 0f
    private var ow = 1f
    private var orientationAccuracy = -1f
    private var hasOrientation = false

    fun start() {
        if (!available) return
        sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_FASTEST)
        sensorManager.registerListener(this, gyroscope, SensorManager.SENSOR_DELAY_FASTEST)
        sensorManager.registerListener(this, rotationVector, SensorManager.SENSOR_DELAY_FASTEST)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val sample = synchronized(lock) {
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    ax = event.values[0]
                    ay = event.values[1]
                    az = event.values[2]
                    hasAccel = true
                    null
                }
                Sensor.TYPE_ROTATION_VECTOR -> {
                    ox = event.values[0]
                    oy = event.values[1]
                    oz = event.values[2]
                    ow = quaternionW(event.values)
                    orientationAccuracy = if (event.values.size >= 5) event.values[4] else -1f
                    hasOrientation = true
                    null
                }
                Sensor.TYPE_GYROSCOPE -> {
                    if (!hasAccel || !hasOrientation) return
                    ImuSample(
                        timestampNs = toUnixNanos(event.timestamp),
                        angularVelocityX = event.values[0],
                        angularVelocityY = event.values[1],
                        angularVelocityZ = event.values[2],
                        linearAccelerationX = ax,
                        linearAccelerationY = ay,
                        linearAccelerationZ = az,
                        orientationValid = true,
                        orientationX = ox,
                        orientationY = oy,
                        orientationZ = oz,
                        orientationW = ow,
                        orientationAccuracyRad = orientationAccuracy,
                    )
                }
                else -> null
            }
        } ?: return
        onSample(sample)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun quaternionW(values: FloatArray): Float {
        if (values.size >= 4) return values[3]
        val w2 = 1f - values[0] * values[0] - values[1] * values[1] - values[2] * values[2]
        return if (w2 > 0f) sqrt(w2) else 0f
    }

    private fun toUnixNanos(elapsedRealtimeNs: Long): Long {
        val elapsedNow = SystemClock.elapsedRealtimeNanos()
        val wallNow = System.currentTimeMillis() * 1_000_000L
        return wallNow + (elapsedRealtimeNs - elapsedNow)
    }

}
