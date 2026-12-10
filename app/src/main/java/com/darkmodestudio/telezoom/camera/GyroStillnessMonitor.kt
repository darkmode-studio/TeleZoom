package com.darkmodestudio.telezoom.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.sqrt

enum class StillnessState {
    STEADY,
    HOLD,
    SHAKY
}

class GyroStillnessMonitor(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val _angularSpeed = MutableStateFlow(0f)
    val angularSpeed: StateFlow<Float> = _angularSpeed.asStateFlow()

    private val _state = MutableStateFlow(StillnessState.STEADY)
    val state: StateFlow<StillnessState> = _state.asStateFlow()

    private var smoothedSpeed = 0f

    fun start() {
        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val wx = event.values[0]
            val wy = event.values[1]
            val wz = event.values[2]
            val mag = sqrt(wx * wx + wy * wy + wz * wz)
            smoothedSpeed = smoothedSpeed * 0.65f + mag * 0.35f
            _angularSpeed.value = smoothedSpeed
            _state.value = when {
                smoothedSpeed < 0.12f -> StillnessState.STEADY
                smoothedSpeed < 0.35f -> StillnessState.HOLD
                else -> StillnessState.SHAKY
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    suspend fun awaitStillness(maxWaitMs: Long = 450L) {
        if (gyroSensor == null) return
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            if (_angularSpeed.value < 0.14f) return
            delay(25L)
        }
    }
}
