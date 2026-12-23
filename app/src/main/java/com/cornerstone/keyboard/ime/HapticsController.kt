package com.cornerstone.keyboard.ime

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.cornerstone.keyboard.R
import com.cornerstone.keyboard.data.HapticFeel
import com.cornerstone.keyboard.data.KeySound
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.layout.KeyRole
import kotlin.random.Random

/**
 * Key feel and key sound.
 *
 * Runs on its own high-priority thread: asking the system to vibrate is a call into another
 * process, and it must never hold up drawing or typing.
 *
 * Many phones (the Razr+ 2025 included) report no hardware "click" effects at all. Asking for one
 * there gets a generic system buzz, so those phones get short pulses with a set strength instead.
 */
class HapticsController(private val context: Context) {

    private val thread = HandlerThread("ck-feedback", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }?.takeIf { it.hasVibrator() }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val hasPrimitives = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        vibrator?.areAllPrimitivesSupported(
            VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            VibrationEffect.Composition.PRIMITIVE_CLICK,
        ) == true
    private val hasAmplitude = vibrator?.hasAmplitudeControl() == true

    private enum class Pulse { LETTER, STRONG, TICK, DOUBLE_TICK }

    // Built once per feel/length so a key press allocates nothing. Touched only on `thread`.
    private var builtFor: Pair<HapticFeel, Int>? = null
    private val effects = arrayOfNulls<VibrationEffect>(Pulse.entries.size)

    private var pool: SoundPool? = null
    private var letterSounds = IntArray(0)
    private var spaceSound = 0
    private var enterSound = 0

    fun onKeyPress(settings: KeyboardSettings, strong: Boolean = false) {
        if (!settings.hapticFeedback) return
        vibrate(settings, if (strong) Pulse.STRONG else Pulse.LETTER)
    }

    fun onGestureTick(settings: KeyboardSettings) {
        if (settings.hapticFeedback) vibrate(settings, Pulse.TICK)
    }

    /** Crisp two-tap tactile confirmation for Caps Lock engagement and glide word commits. */
    fun onDoubleTick(settings: KeyboardSettings) {
        if (settings.hapticFeedback) vibrate(settings, Pulse.DOUBLE_TICK)
    }

    fun onKeySound(settings: KeyboardSettings, role: KeyRole) {
        if (!settings.soundOnKeypress) return
        handler.post {
            try {
                // Respect silent/vibrate ringer modes even on phones where SoundPool ignores them.
                if (audioManager != null && audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                    return@post
                }
                if (settings.keySound == KeySound.CLICK) {
                    audioManager?.playSoundEffect(AudioManager.FX_KEY_CLICK, 0.35f)
                } else {
                    playThock(role)
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** Load the sound samples ahead of the first key press, only when sounds are switched on. */
    fun prepare(settings: KeyboardSettings) {
        if (settings.soundOnKeypress && settings.keySound == KeySound.CREAMY) handler.post { loadSounds() }
    }

    fun close() {
        handler.post {
            pool?.release()
            pool = null
        }
        thread.quitSafely()
    }

    private fun loadSounds() {
        if (pool != null) return
        // Sonification follows the ringer, so a silenced phone stays silent.
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val p = SoundPool.Builder().setMaxStreams(6).setAudioAttributes(attrs).build()
        letterSounds = intArrayOf(
            p.load(context, R.raw.thock_1, 1),
            p.load(context, R.raw.thock_2, 1),
            p.load(context, R.raw.thock_3, 1),
        )
        spaceSound = p.load(context, R.raw.thock_space, 1)
        enterSound = p.load(context, R.raw.thock_enter, 1)
        pool = p
    }

    private fun playThock(role: KeyRole) {
        loadSounds()
        val id = when (role) {
            KeyRole.SPACE -> spaceSound
            KeyRole.ENTER, KeyRole.BACKSPACE, KeyRole.SHIFT -> enterSound
            else -> letterSounds[Random.nextInt(letterSounds.size)]
        }
        // A real keyboard never makes the exact same sound twice.
        val rate = 0.96f + Random.nextFloat() * 0.08f
        pool?.play(id, 0.55f, 0.55f, 1, 0, rate)
    }

    private fun vibrate(settings: KeyboardSettings, pulse: Pulse) {
        val v = vibrator ?: return
        val key = settings.hapticFeel to settings.hapticDurationMs
        handler.post {
            try {
                if (builtFor != key) {
                    for (p in Pulse.entries) effects[p.ordinal] = build(p, key.first, key.second)
                    builtFor = key
                }
                effects[pulse.ordinal]?.let(v::vibrate)
            } catch (_: Throwable) {
            }
        }
    }

    private fun build(pulse: Pulse, feel: HapticFeel, baseMs: Int): VibrationEffect {
        if (hasPrimitives && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scale = when (feel) {
                HapticFeel.SOFT -> 0.6f
                HapticFeel.CRISP -> 1f
                HapticFeel.DEEP -> 1.5f
            }
            if (pulse == Pulse.DOUBLE_TICK) {
                return VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, (0.38f * scale).coerceIn(0.05f, 1f))
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, (0.48f * scale).coerceIn(0.05f, 1f), 26)
                    .compose()
            }
            val (primitive, strength) = when (pulse) {
                Pulse.TICK -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK to 0.32f
                Pulse.LETTER -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK to 0.52f
                Pulse.STRONG -> VibrationEffect.Composition.PRIMITIVE_CLICK to 0.42f
                Pulse.DOUBLE_TICK -> VibrationEffect.Composition.PRIMITIVE_CLICK to 0.48f
            }
            return VibrationEffect.startComposition()
                .addPrimitive(primitive, (strength * scale).coerceIn(0.05f, 1f))
                .compose()
        }
        if (pulse == Pulse.DOUBLE_TICK) {
            val (timings, rawAmps) = doubleTickWaveform(feel, baseMs)
            val amps = if (hasAmplitude) {
                rawAmps
            } else {
                intArrayOf(0, VibrationEffect.DEFAULT_AMPLITUDE, 0, VibrationEffect.DEFAULT_AMPLITUDE)
            }
            return VibrationEffect.createWaveform(timings, amps, -1)
        }
        val shape = pulseShape(pulse.ordinal, feel, baseMs)
        return VibrationEffect.createOneShot(
            shape.first,
            if (hasAmplitude) shape.second else VibrationEffect.DEFAULT_AMPLITUDE,
        )
    }

    companion object {
        /** Length in ms and strength 1..255. [pulse]: 0 letter, 1 strong key, 2 gesture tick. */
        fun pulseShape(pulse: Int, feel: HapticFeel, baseMs: Int): Pair<Long, Int> {
            val (extraMs, amplitude) = when (feel) {
                HapticFeel.CRISP -> 2 to 150
                HapticFeel.SOFT -> 4 to 75
                HapticFeel.DEEP -> 9 to 210
            }
            return when (pulse) {
                1 -> (baseMs + extraMs + 3).toLong().coerceIn(4L, 60L) to (amplitude * 1.2f).toInt().coerceAtMost(255)
                2 -> (baseMs + extraMs - 3).toLong().coerceIn(3L, 30L) to (amplitude * 0.6f).toInt()
                else -> (baseMs + extraMs).toLong().coerceIn(4L, 60L) to amplitude
            }
        }

        /** Two-beat tactile waveform (first light tick, 26 ms pause, crisp accent beat) for fallback vibrators. */
        fun doubleTickWaveform(feel: HapticFeel, baseMs: Int): Pair<LongArray, IntArray> {
            val (tickLen, tickAmp) = pulseShape(2, feel, baseMs)
            val (accentLen, accentAmp) = pulseShape(1, feel, baseMs)
            val timings = longArrayOf(0L, tickLen.coerceIn(3L, 20L), 26L, accentLen.coerceIn(4L, 28L))
            val amplitudes = intArrayOf(0, tickAmp.coerceIn(1, 255), 0, accentAmp.coerceIn(1, 255))
            return timings to amplitudes
        }
    }
}
