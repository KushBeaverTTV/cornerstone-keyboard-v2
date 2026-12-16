package com.cornerstone.keyboard.predict

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Per-key adaptive touch calibration (what Gboard calls dynamic key geometry).
 *
 * Learns where THIS user actually taps each letter: an exponential moving average
 * of the tap offset from the visual key center, clamped so one bad streak can't
 * drag the hotspot off the key. The stored offsets shift where taps around key
 * borders are judged from, so consistent personal bias (thumb reach, case grip)
 * stops producing borderline typos instead of needing the autocorrect net.
 *
 * Pure Kotlin, no Android deps: 100% unit-testable.
 */
class TouchModel {

    @Serializable
    data class LearnedOffset(val dx: Float, val dy: Float, val samples: Int)

    private val offsets = HashMap<Char, LearnedOffset>()

    /** Current calibrated center offset for [char] as a fraction of key width/height. */
    fun offsetFor(char: Char): Pair<Float, Float> {
        val o = synchronized(offsets) { offsets[char] } ?: return 0f to 0f
        return o.dx to o.dy
    }

    fun snapshot(): Map<Char, Pair<Float, Float>> = synchronized(offsets) {
        offsets.mapValues { it.value.dx to it.value.dy }.toMap()
    }

    /**
     * Fold one committed tap into the model. dx/dy are (tap - key center) as a
     * fraction of the key's width/height. Outliers beyond 60% are ignored.
     */
    fun record(char: Char, dx: Float, dy: Float) {
        if (dx < -MAX_LEARN_FRACTION || dx > MAX_LEARN_FRACTION ||
            dy < -MAX_LEARN_FRACTION || dy > MAX_LEARN_FRACTION
        ) return
        synchronized(offsets) {
            val prev = offsets[char]
            if (prev == null) {
                offsets[char] = LearnedOffset(
                    dx = dx.coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    dy = dy.coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    samples = 1,
                )
            } else {
                val n = (prev.samples + 1).coerceAtMost(EMA_SAMPLE_CAP)
                val alpha = 1f / n
                offsets[char] = LearnedOffset(
                    dx = (prev.dx + alpha * (dx - prev.dx)).coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    dy = (prev.dy + alpha * (dy - prev.dy)).coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    samples = prev.samples + 1,
                )
            }
        }
    }

    fun serialize(): String {
        val map: Map<String, LearnedOffset> = synchronized(offsets) {
            offsets.entries.associate { it.key.toString() to it.value }
        }
        return json.encodeToString(map)
    }

    fun restore(raw: String) {
        val parsed: Map<String, LearnedOffset> = try {
            json.decodeFromString(raw)
        } catch (_: Throwable) {
            return
        }
        synchronized(offsets) {
            offsets.clear()
            for ((k, v) in parsed) {
                val c = k.singleOrNull() ?: continue
                offsets[c] = v
            }
        }
    }

    fun totalSamples(): Int = synchronized(offsets) { offsets.values.sumOf { it.samples } }

    companion object {
        private const val MAX_LEARN_FRACTION = 0.6f
        private const val MAX_APPLY_FRACTION = 0.35f
        private const val EMA_SAMPLE_CAP = 32
        private val json = Json { ignoreUnknownKeys = true }
    }
}
