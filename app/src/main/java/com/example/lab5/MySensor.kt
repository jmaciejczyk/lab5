package com.example.lab5

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp

/* Gyroscope-driven tilt sensor with gravity-based drift correction so flat is always (0, 0) */

class MySensor(
    private val context: Context,
    private val onTiltChanged: (tiltX: Float, tiltY: Float) -> Unit,
) : SensorEventListener {
    companion object {
        // Ignore tiny stationary gyroscope noise (rad/s)
        private const val GYRO_NOISE_THRESHOLD = 0.02f
        // Complementary filter time constant: keeps fast gyro response while correcting drift to true flat
        private const val COMPLEMENTARY_TAU_SEC = 0.25f
        // Low-pass factor when falling back to raw accelerometer instead of TYPE_GRAVITY
        private const val ACCEL_LPF_ALPHA = 0.15f
        private const val MAX_TRACKED_TILT_RAD = 1.1f
        private const val MAX_SENSOR_DT_SEC = 0.1f
    }

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroscope: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravitySensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var lastGyroTimestampNs = 0L
    private var hasGravityRef = false
    private var gravityX = 0.0f
    private var gravityY = 0.0f
    private var gravityZ = SensorManager.GRAVITY_EARTH

    private var tiltX = 0.0f
    private var tiltY = 0.0f

    fun start() {
        resetState()
        gyroscope?.let { sensor ->
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
        gravitySensor?.let { sensor ->
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        resetState()
    }

    private fun resetState() {
        lastGyroTimestampNs = 0L
        hasGravityRef = false
        gravityX = 0.0f
        gravityY = 0.0f
        gravityZ = SensorManager.GRAVITY_EARTH
        tiltX = 0.0f
        tiltY = 0.0f
        onTiltChanged(0.0f, 0.0f)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return

        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY -> {
                gravityX = event.values[0]
                gravityY = event.values[1]
                gravityZ = event.values[2]
                onGravityUpdated()
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (!hasGravityRef) {
                    gravityX = event.values[0]
                    gravityY = event.values[1]
                    gravityZ = event.values[2]
                } else {
                    gravityX += ACCEL_LPF_ALPHA * (event.values[0] - gravityX)
                    gravityY += ACCEL_LPF_ALPHA * (event.values[1] - gravityY)
                    gravityZ += ACCEL_LPF_ALPHA * (event.values[2] - gravityZ)
                }
                onGravityUpdated()
            }

            Sensor.TYPE_GYROSCOPE -> handleGyroscope(event)
        }
    }

    private fun onGravityUpdated() {
        val (refTiltX, refTiltY) = computeGravityTilt()
        if (!hasGravityRef) {
            hasGravityRef = true
            tiltX = refTiltX
            tiltY = refTiltY
            onTiltChanged(tiltX, tiltY)
        } else if (gyroscope == null) {
            tiltX = refTiltX
            tiltY = refTiltY
            onTiltChanged(tiltX, tiltY)
        }
    }

    private fun handleGyroscope(event: SensorEvent) {
        if (lastGyroTimestampNs == 0L) {
            lastGyroTimestampNs = event.timestamp
            return
        }

        val dt = ((event.timestamp - lastGyroTimestampNs) / 1_000_000_000.0f)
            .coerceIn(0.0f, MAX_SENSOR_DT_SEC)
        lastGyroTimestampNs = event.timestamp

        val rawOmegaX = event.values[0]
        val rawOmegaY = event.values[1]

        // Map device gyroscope axes to current screen orientation
        val rotation = runCatching { context.display.rotation }.getOrDefault(Surface.ROTATION_90)
        val (screenOmegaX, screenOmegaY) = when (rotation) {
            Surface.ROTATION_0 -> rawOmegaY to -rawOmegaX
            Surface.ROTATION_90 -> rawOmegaX to rawOmegaY
            Surface.ROTATION_180 -> -rawOmegaY to rawOmegaX
            Surface.ROTATION_270 -> -rawOmegaX to -rawOmegaY
            else -> rawOmegaX to rawOmegaY
        }

        val omegaX = if (abs(screenOmegaX) < GYRO_NOISE_THRESHOLD) 0.0f else screenOmegaX
        val omegaY = if (abs(screenOmegaY) < GYRO_NOISE_THRESHOLD) 0.0f else screenOmegaY

        // Integrate gyroscope angular velocity
        tiltX += omegaX * dt
        tiltY += omegaY * dt

        // Complementary fusion with gravity vector eliminates gyroscope drift and locks flat to (0, 0)
        if (hasGravityRef) {
            val (refTiltX, refTiltY) = computeGravityTilt()
            val alpha = exp(-dt / COMPLEMENTARY_TAU_SEC)
            tiltX = alpha * tiltX + (1.0f - alpha) * refTiltX
            tiltY = alpha * tiltY + (1.0f - alpha) * refTiltY
        }

        tiltX = tiltX.coerceIn(-MAX_TRACKED_TILT_RAD, MAX_TRACKED_TILT_RAD)
        tiltY = tiltY.coerceIn(-MAX_TRACKED_TILT_RAD, MAX_TRACKED_TILT_RAD)

        onTiltChanged(tiltX, tiltY)
    }

    private fun computeGravityTilt(): Pair<Float, Float> {
        val rotation = runCatching { context.display.rotation }.getOrDefault(Surface.ROTATION_90)
        val gz = if (abs(gravityZ) < 0.1f) 0.1f else abs(gravityZ)
        val (screenGx, screenGy) = when (rotation) {
            Surface.ROTATION_0 -> -gravityX to -gravityY
            Surface.ROTATION_90 -> gravityY to -gravityX
            Surface.ROTATION_180 -> gravityX to gravityY
            Surface.ROTATION_270 -> -gravityY to gravityX
            else -> gravityY to -gravityX
        }
        val refX = atan2(screenGx, gz).coerceIn(-MAX_TRACKED_TILT_RAD, MAX_TRACKED_TILT_RAD)
        val refY = atan2(screenGy, gz).coerceIn(-MAX_TRACKED_TILT_RAD, MAX_TRACKED_TILT_RAD)
        return refX to refY
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Not needed
    }
}