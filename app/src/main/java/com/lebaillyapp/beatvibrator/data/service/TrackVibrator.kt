package com.lebaillyapp.beatvibrator.data.service

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.MainThread
import com.lebaillyapp.beatvibrator.domain.HapticPulseCursor
import com.lebaillyapp.beatvibrator.domain.VibrationPulse
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import javax.inject.Inject
import kotlin.math.roundToInt

class TrackVibrator @Inject constructor(@ApplicationContext context: Context) {
    private val motor = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        context.getSystemService(Vibrator::class.java)
    })?.takeIf { it.hasVibrator() }

    val available: Boolean get() = motor != null

    @MainThread
    suspend fun follow(pulses: List<VibrationPulse>, position: () -> Long?) {
        val vibrator = motor ?: return
        val start = position() ?: return
        val cursor = HapticPulseCursor(pulses, start)
        if (cursor.nextTimeMs == null) return
        try {
            while (true) {
                val now = position() ?: return
                cursor.advance(now)?.let { pulse ->
                    val amplitude = if (vibrator.hasAmplitudeControl()) {
                        (pulse.intensity * 255).roundToInt().coerceIn(1, 255)
                    } else VibrationEffect.DEFAULT_AMPLITUDE
                    val effect = VibrationEffect.createOneShot(pulse.durationMs, amplitude)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
                    } else {
                        vibrator.vibrate(effect)
                    }
                }
                val next = cursor.nextTimeMs ?: awaitCancellation()
                delay((next - now).coerceIn(4L, 25L))
            }
        } catch (_: SecurityException) {
            // System restrictions on vibration should never stop audio playback.
        } finally {
            cancel()
        }
    }

    fun cancel() {
        try {
            motor?.cancel()
        } catch (_: SecurityException) {
            // The OS can deny the vibration request.
        }
    }
}
