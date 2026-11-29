package com.akshat.claudebot

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Which way the robot is facing, from the phone's gyroscope (game rotation vector: gyro + accelerometer,
 * no compass, so fridges and wires don't confuse it).
 *
 * The phone stands upright on the robot with the screen facing forward, so the robot's "forward" is the
 * screen's normal (device +Z). We project that onto the floor and take its angle. [yaw] is unwrapped
 * (keeps counting past 360) and counter-clockwise positive, like the map.
 */
class Heading(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val r = FloatArray(9)

    val available: Boolean get() = sensor != null
    @Volatile var yaw = 0.0
        private set
    @Volatile private var updatedAt = 0L
    private var lastRaw = Double.NaN

    /** True if we got a reading in the last half second. */
    val fresh: Boolean get() = SystemClock.elapsedRealtime() - updatedAt < 500

    fun start() {
        sensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(r, e.values)
        // world coordinates of the device's +Z axis (screen normal) = 3rd column; fall back to +Y if the phone lies flat
        var fx = r[2].toDouble(); var fy = r[5].toDouble()
        if (hypot(fx, fy) < 0.3) { fx = r[1].toDouble(); fy = r[4].toDouble() }
        val raw = atan2(fy, fx)
        if (lastRaw.isNaN()) {
            yaw = raw
        } else {
            var d = raw - lastRaw
            if (d > PI) d -= 2 * PI
            if (d < -PI) d += 2 * PI
            yaw += d
        }
        lastRaw = raw
        updatedAt = SystemClock.elapsedRealtime()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
