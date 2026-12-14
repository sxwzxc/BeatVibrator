package com.lebaillyapp.beatvibrator.data.service

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.MainThread
import com.lebaillyapp.beatvibrator.domain.HapticPulseCursor
import com.lebaillyapp.beatvibrator.domain.VibrationProfile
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
    val canAdjustStrength: Boolean get() = motor?.hasAmplitudeControl() == true

    @MainThread
    internal suspend fun follow(pulses: List<VibrationPulse>, profile: VibrationProfile, position: () -> Long?) {
        val vibrator = motor ?: return
        val threshold = 0.78f - 0.63f * (profile.sensitivityPercent / 100f)
        val adjusted = pulses.asSequence().filter { it.intensity >= threshold }.map { pulse ->
            pulse.copy(
                timeMs = profile.pulseTimeMs(pulse.timeMs),
                durationMs = duration(pulse.durationMs, profile),
            )
        }.toList()
        if (adjusted.isEmpty()) return
        var start = position()
        while (start == null) {
            delay(12L)
            start = position()
        }
        val cursor = HapticPulseCursor(adjusted, start, allowOpeningBeat = true)
        if (cursor.nextTimeMs == null) return
        try {
            while (true) {
                val now = position()
                if (now == null) {
                    delay(12L)
                    continue
                }
                cursor.advance(now)?.let { pulse ->
                    playPulse(vibrator, pulse.durationMs, pulse.intensity, profile.strengthPercent)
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

    @MainThread
    internal fun preview(profile: VibrationProfile) {
        val vibrator = motor ?: return
        try {
            playPulse(vibrator, duration(90L, profile), 1f, profile.strengthPercent)
        } catch (_: SecurityException) {
            // Keep the settings dialog usable if vibration is denied.
        }
    }

    private fun duration(baseMs: Long, profile: VibrationProfile): Long =
        (baseMs * profile.lengthPercent / 100L).coerceAtLeast(1L)

    private fun playPulse(vibrator: Vibrator, durationMs: Long, strength: Float, strengthPercent: Int) {
        val amplitude = if (vibrator.hasAmplitudeControl()) {
            (strength * 255 * strengthPercent / 100f).roundToInt().coerceIn(1, 255)
        } else VibrationEffect.DEFAULT_AMPLITUDE
        val effect = VibrationEffect.createOneShot(durationMs, amplitude)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
        } else {
            vibrator.vibrate(effect)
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
