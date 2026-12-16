package com.cornerstone.keyboard.ime

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.cornerstone.keyboard.data.KeyboardSettings

/**
 * Crisp linear-actuator keypress haptics (Pixel Gboard / iOS tactile click feel)
 * and optional system keyclick audio.
 *
 * Uses hardware LRA composition primitives (PRIMITIVE_LOW_TICK / PRIMITIVE_CLICK) on
 * Android 11+ instead of a mushy 12ms one-shot buzz, falling back cleanly to EFFECT_TICK.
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

    private val supportsLowTick: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        (vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK) == true)

    private val supportsClick: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        (vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK) == true)

    // Pre-allocated VibrationEffect instances to avoid per-keystroke allocations on the touch thread
    private val crispLetterEffect: VibrationEffect? = buildEffect(strong = false, tick = false)
    private val crispFuncEffect: VibrationEffect? = buildEffect(strong = true, tick = false)
    private val crispGestureEffect: VibrationEffect? = buildEffect(strong = false, tick = true)

    private fun buildEffect(strong: Boolean, tick: Boolean): VibrationEffect? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && supportsLowTick) {
            return when {
                tick -> VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.32f)
                    .compose()
                strong && supportsClick -> VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.42f)
                    .compose()
                strong -> VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.72f)
                    .compose()
                else -> VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.52f)
                    .compose()
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && supportsClick) {
            val scale = when {
                tick -> 0.25f
                strong -> 0.45f
                else -> 0.30f
            }
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, scale)
                .compose()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return VibrationEffect.createPredefined(
                if (strong) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_TICK
            )
        }
        return null
    }

    fun onKeyPress(settings: KeyboardSettings, strong: Boolean = false) {
        if (settings.hapticFeedback) {
            val v = vibrator
            if (v != null && v.hasVibrator()) {
                try {
                    val effect = if (settings.hapticDurationMs <= 16) {
                        (if (strong) crispFuncEffect else crispLetterEffect)
                            ?: VibrationEffect.createOneShot(
                                (if (strong) settings.hapticDurationMs + 4 else settings.hapticDurationMs).toLong().coerceIn(2L, 35L),
                                if (strong) 140 else 95,
                            )
                    } else {
                        VibrationEffect.createOneShot(
                            (if (strong) settings.hapticDurationMs + 5 else settings.hapticDurationMs).toLong().coerceIn(2L, 45L),
                            VibrationEffect.DEFAULT_AMPLITUDE,
                        )
                    }
                    v.vibrate(effect)
                } catch (_: Throwable) {
                }
            }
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
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            val effect = crispGestureEffect
                ?: VibrationEffect.createOneShot(4L, 80)
            v.vibrate(effect)
        } catch (_: Throwable) {
        }
    }
}
