package com.cornerstone.keyboard.ui

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Press animation for every key, as plain numbers (no Compose state, no allocation per frame).
 *
 * A key goes fully down in the same frame the finger lands, stays down long enough to be seen even
 * on a tap shorter than one frame, then eases back up with a small overshoot.
 */
class KeyMotion {
    private class Entry(var downAt: Long) {
        var held = true
        var releaseAt = 0L
        var level = 1f
        var glow = 0f
        var bubble = false
    }

    private val entries = HashMap<String, Entry>(12)

    fun press(id: String, nowNs: Long, bubble: Boolean, glow: Float) {
        val e = entries.getOrPut(id) { Entry(nowNs) }
        e.downAt = nowNs
        e.held = true
        e.level = 1f
        e.glow = glow
        e.bubble = bubble
    }

    fun release(id: String, nowNs: Long) {
        val e = entries[id] ?: return
        if (!e.held) return
        e.held = false
        e.releaseAt = maxOf(nowNs, e.downAt + MIN_VISIBLE_NS)
    }

    fun hideBubble(id: String) {
        entries[id]?.bubble = false
    }

    fun clear() = entries.clear()

    /** Advance to [nowNs]. Returns true while another frame is needed. */
    fun step(nowNs: Long): Boolean {
        var active = false
        val it = entries.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.held) continue
            val t = (nowNs - e.releaseAt).toFloat() / RELEASE_NS
            when {
                t <= 0f -> { e.level = 1f; active = true }
                t >= 1f -> it.remove()
                else -> { e.level = releaseCurve(t); active = true }
            }
        }
        return active
    }

    fun isAnimating(id: String): Boolean = id in entries

    /** 1 = fully down, 0 = at rest, slightly negative = the little bounce above rest. */
    fun level(id: String): Float = entries[id]?.level ?: 0f

    fun glow(id: String): Float = entries[id]?.let { it.glow * it.level.coerceIn(0f, 1f) } ?: 0f

    fun hasBubble(id: String): Boolean = entries[id]?.bubble == true

    companion object {
        const val MIN_VISIBLE_NS = 45_000_000L
        const val RELEASE_NS = 170_000_000L
        const val BOUNCE = 0.14f

        /** Falls from 1 to 0 by ~60% of the time, then lifts slightly past rest and settles. */
        fun releaseCurve(t: Float): Float {
            if (t <= 0f) return 1f
            if (t >= 1f) return 0f
            val fall = 0.6f
            return if (t < fall) {
                val u = 1f - t / fall
                u * u * (3f - 2f * u)
            } else {
                -BOUNCE * sin(PI.toFloat() * (t - fall) / (1f - fall))
            }
        }
    }
}

/**
 * How "in the zone" the typist is, 0..1. Builds with steady clean taps, halves on a backspace and
 * cools off within a couple of seconds. It only changes how bright keys glow.
 */
class TypingMomentum {
    private var heat = 0f
    private var lastTapNs = 0L

    fun onTap(nowNs: Long): Float {
        val gap = nowNs - lastTapNs
        heat = if (lastTapNs == 0L || gap > BREAK_NS) 0f else (value(nowNs) + GAIN).coerceAtMost(1f)
        lastTapNs = nowNs
        return heat
    }

    fun onMistake(nowNs: Long) {
        heat = value(nowNs) * 0.5f
        lastTapNs = nowNs
    }

    fun value(nowNs: Long): Float {
        val idle = (nowNs - lastTapNs - GRACE_NS).coerceAtLeast(0L)
        return heat * exp(-idle.toFloat() / COOL_NS)
    }

    companion object {
        const val GAIN = 0.035f
        const val GRACE_NS = 350_000_000L
        const val COOL_NS = 1_200_000_000f
        const val BREAK_NS = 3_000_000_000L
    }
}
