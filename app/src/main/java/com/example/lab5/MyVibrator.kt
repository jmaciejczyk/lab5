package com.example.lab5

import android.content.Context
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlin.math.roundToInt

/* Tactile impact vibration simulating a ball hitting an obstacle */

class MyVibrator(context: Context) {
    companion object {
        private const val MIN_IMPACT_INTERVAL_MS = 70L
    }

    private val vibrator: Vibrator =
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator

    private val supportsThudPrimitive: Boolean =
        vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD)

    private val hasAmplitudeControl: Boolean = vibrator.hasAmplitudeControl()

    @Volatile
    private var lastVibrationMs = 0L

    fun vibrateImpact(intensity: Float) {
        if (!vibrator.hasVibrator()) return

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastVibrationMs < MIN_IMPACT_INTERVAL_MS) return
        lastVibrationMs = nowMs

        val clamped = intensity.coerceIn(0.25f, 1.0f)

        val effect = when {
            supportsThudPrimitive -> {
                // Hardware thud primitive gives the crispest physical collision feel
                VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, clamped)
                    .compose()
            }

            hasAmplitudeControl -> {
                // Sharp impact attack followed by quick damping tail (ball hitting a wall)
                val peakAmplitude = (90 + (clamped * 165.0f)).roundToInt().coerceIn(1, 255)
                val tailAmplitude = (peakAmplitude * 0.35f).roundToInt().coerceIn(1, 255)
                val peakMs = (22L + (clamped * 18.0f).toLong())
                val tailMs = (14L + (clamped * 12.0f).toLong())
                VibrationEffect.createWaveform(
                    longArrayOf(0L, peakMs, tailMs),
                    intArrayOf(0, peakAmplitude, tailAmplitude),
                    -1,
                )
            }

            else -> {
                // Fallback for motors without amplitude control: short crisp pulse scaled by impact speed
                val durationMs = (25L + (clamped * 35.0f).toLong())
                VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
            }
        }

        vibrator.vibrate(effect)
    }

    fun cancel() {
        vibrator.cancel()
    }
}
