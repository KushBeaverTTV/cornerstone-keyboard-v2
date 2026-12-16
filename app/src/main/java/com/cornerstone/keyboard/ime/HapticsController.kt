package com.cornerstone.keyboard.ime

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.cornerstone.keyboard.data.KeyboardSettings

/**
 * Tactile keypress haptics and optional system keyclick audio.
 */
class HapticsController(context: Context) {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    fun onKeyPress(settings: KeyboardSettings, strong: Boolean = false) {
        if (settings.hapticFeedback) {
            vibrate(if (strong) (settings.hapticDurationMs + 8).coerceAtMost(45) else settings.hapticDurationMs)
        }
        if (settings.soundOnKeypress) {
            try {
                audioManager?.playSoundEffect(AudioManager.FX_KEY_CLICK, 0.35f)
            } catch (_: Throwable) {
            }
        }
    }

    fun onGestureTick(settings: KeyboardSettings) {
        if (!settings.hapticFeedback) return
        vibrate((settings.hapticDurationMs / 2).coerceAtLeast(4))
    }

    private fun vibrate(durationMs: Int) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            val effect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && durationMs <= 10) {
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            } else {
                VibrationEffect.createOneShot(durationMs.toLong().coerceIn(1L, 50L), VibrationEffect.DEFAULT_AMPLITUDE)
            }
            v.vibrate(effect)
        } catch (_: Throwable) {
        }
    }
}
