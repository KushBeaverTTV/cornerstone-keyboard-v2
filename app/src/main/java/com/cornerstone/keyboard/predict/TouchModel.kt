package com.cornerstone.keyboard.predict

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Per-key adaptive touch calibration (dynamic key geometry) with Bayesian shrinkage.
 *
 * Unlike a raw un-damped EMA — which can yank a key hotspot 35% sideways on a single
 * sloppy tap — every key starts with a virtual prior of [PRIOR_WEIGHT] centered taps
 * at (0, 0). The learned center moves smoothly as real clean taps accumulate and is
 * tightly bounded to [MAX_APPLY_FRACTION] so calibration helps consistent thumb bias
 * without ever poisoning borderline hit-testing.
 *
 * Pure Kotlin, no Android deps: 100% unit-testable.
 */
class TouchModel {

    @Serializable
    data class LearnedOffset(val dx: Float, val dy: Float, val samples: Int)

    private val offsets = HashMap<Char, LearnedOffset>()

    /**
     * Current damped hotspot offset for [char] as a fraction of key width/height.
     * Shrinkage factor = samples / (samples + PRIOR_WEIGHT) so 1-2 taps barely nudge
     * the key, while 20+ consistent taps apply reliable personal calibration.
     */
    fun offsetFor(char: Char): Pair<Float, Float> {
        val o = synchronized(offsets) { offsets[char] } ?: return 0f to 0f
        val weight = o.samples.toFloat() / (o.samples + PRIOR_WEIGHT).toFloat()
        return (o.dx * weight).coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION) to
            (o.dy * weight).coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION)
    }

    fun snapshot(): Map<Char, Pair<Float, Float>> = synchronized(offsets) {
        val out = HashMap<Char, Pair<Float, Float>>(offsets.size)
        for ((ch, o) in offsets) {
            val weight = o.samples.toFloat() / (o.samples + PRIOR_WEIGHT).toFloat()
            out[ch] = (o.dx * weight).coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION) to
                (o.dy * weight).coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION)
        }
        out
    }

    /**
     * Fold one confirmed clean tap into the model. dx/dy are (tap - key center) as a
     * fraction of the key's width/height. Outliers beyond [MAX_LEARN_FRACTION] are ignored.
     */
    fun record(char: Char, dx: Float, dy: Float) {
        if (!dx.isFinite() || !dy.isFinite()) return
        if (dx < -MAX_LEARN_FRACTION || dx > MAX_LEARN_FRACTION ||
            dy < -MAX_LEARN_FRACTION || dy > MAX_LEARN_FRACTION
        ) return
        val lower = char.lowercaseChar()
        synchronized(offsets) {
            val prev = offsets[lower]
            if (prev == null) {
                offsets[lower] = LearnedOffset(
                    dx = dx.coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    dy = dy.coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    samples = 1,
                )
            } else {
                val n = (prev.samples + 1).coerceAtMost(EMA_SAMPLE_CAP)
                val alpha = 1f / n
                offsets[lower] = LearnedOffset(
                    dx = (prev.dx + alpha * (dx - prev.dx)).coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    dy = (prev.dy + alpha * (dy - prev.dy)).coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    samples = prev.samples + 1,
                )
            }
        }
    }

    /** Fold a batch of confirmed clean word taps (only called when word commits without undo/typo). */
    fun recordBatch(samples: List<Triple<Char, Float, Float>>) {
        for ((ch, dx, dy) in samples) {
            record(ch, dx, dy)
        }
    }

    fun calibratedKeyCount(): Int = synchronized(offsets) {
        offsets.values.count { it.samples >= MIN_CALIBRATED_SAMPLES }
    }

    fun totalSamples(): Int = synchronized(offsets) { offsets.values.sumOf { it.samples } }

    fun reset() = synchronized(offsets) { offsets.clear() }

    fun serialize(): String {
        val map: Map<String, LearnedOffset> = synchronized(offsets) {
            offsets.entries.associate { it.key.toString() to it.value }
        }
        return json.encodeToString(map)
    }

    fun restore(raw: String) {
        if (raw.isBlank()) return
        val parsed: Map<String, LearnedOffset> = try {
            json.decodeFromString(raw)
        } catch (_: Throwable) {
            return
        }
        synchronized(offsets) {
            offsets.clear()
            for ((k, v) in parsed) {
                val c = k.singleOrNull()?.lowercaseChar() ?: continue
                if (!v.dx.isFinite() || !v.dy.isFinite() || v.samples <= 0) continue
                offsets[c] = LearnedOffset(
                    dx = v.dx.coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    dy = v.dy.coerceIn(-MAX_APPLY_FRACTION, MAX_APPLY_FRACTION),
                    samples = v.samples,
                )
            }
        }
    }

    companion object {
        const val PRIOR_WEIGHT = 12
        const val MAX_LEARN_FRACTION = 0.50f
        const val MAX_APPLY_FRACTION = 0.18f
        private const val MIN_CALIBRATED_SAMPLES = 4
        private const val EMA_SAMPLE_CAP = 48
        private val json = Json { ignoreUnknownKeys = true }
    }
}
