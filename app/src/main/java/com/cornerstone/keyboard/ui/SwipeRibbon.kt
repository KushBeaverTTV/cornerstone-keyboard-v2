package com.cornerstone.keyboard.ui

import kotlin.math.hypot

/**
 * The swipe trail: a smooth ribbon whose tail catches up with the finger as it ages.
 *
 * Drawn as one filled outline rather than many overlapping translucent strokes, which is what made
 * the old trail look beaded. Pure math so it can be tested off the phone.
 */
class SwipeRibbon(private val capacity: Int = 160) {
    private val xs = FloatArray(capacity)
    private val ys = FloatArray(capacity)
    private val ts = LongArray(capacity)
    private var count = 0

    /** Outline as x,y pairs: up the left side, back down the right. Valid for [outlineSize] floats. */
    val outline = FloatArray((capacity * SUBDIVISIONS + 2) * 4)
    var outlineSize = 0
        private set
    var headX = 0f
        private set
    var headY = 0f
        private set
    /** 1 while the finger is moving, falling to 0 as the ribbon runs out. */
    var strength = 0f
        private set

    private val px = FloatArray(capacity * SUBDIVISIONS + 2)
    private val py = FloatArray(capacity * SUBDIVISIONS + 2)
    private val pw = FloatArray(capacity * SUBDIVISIONS + 2)

    val isEmpty: Boolean get() = count == 0

    fun clear() {
        count = 0
        outlineSize = 0
        strength = 0f
    }

    fun add(x: Float, y: Float, tMs: Long) {
        if (count == capacity) {
            System.arraycopy(xs, 1, xs, 0, capacity - 1)
            System.arraycopy(ys, 1, ys, 0, capacity - 1)
            System.arraycopy(ts, 1, ts, 0, capacity - 1)
            count--
        }
        xs[count] = x
        ys[count] = y
        ts[count] = tMs
        count++
    }

    /** Drop expired points and rebuild the outline. Returns false once nothing is left to draw. */
    fun build(nowMs: Long, maxWidth: Float): Boolean {
        var first = 0
        while (first < count && nowMs - ts[first] > LIFE_MS) first++
        if (first > 0) {
            val left = count - first
            System.arraycopy(xs, first, xs, 0, left)
            System.arraycopy(ys, first, ys, 0, left)
            System.arraycopy(ts, first, ts, 0, left)
            count = left
        }
        outlineSize = 0
        if (count == 0) {
            strength = 0f
            return false
        }
        headX = xs[count - 1]
        headY = ys[count - 1]
        strength = life(ts[count - 1], nowMs)
        if (count < 2) return true

        // Catmull-Rom through the samples so fast corners stay round.
        var n = 0
        for (i in 0 until count - 1) {
            val a = if (i > 0) i - 1 else i
            val d = if (i + 2 < count) i + 2 else i + 1
            for (s in 0 until SUBDIVISIONS) {
                val u = s.toFloat() / SUBDIVISIONS
                px[n] = spline(xs[a], xs[i], xs[i + 1], xs[d], u)
                py[n] = spline(ys[a], ys[i], ys[i + 1], ys[d], u)
                val age = life(ts[i], nowMs) * (1f - u) + life(ts[i + 1], nowMs) * u
                val along = (i + u) / (count - 1)
                pw[n] = maxWidth * age * (0.25f + 0.75f * along)
                n++
            }
        }
        px[n] = headX
        py[n] = headY
        pw[n] = maxWidth * strength
        n++

        var nx = 0f
        var ny = 0f
        for (i in 0 until n) {
            val p = if (i > 0) i - 1 else i
            val q = if (i < n - 1) i + 1 else i
            val dx = px[q] - px[p]
            val dy = py[q] - py[p]
            val len = hypot(dx, dy)
            if (len > 1e-3f) {
                nx = -dy / len
                ny = dx / len
            }
            val h = pw[i] * 0.5f
            outline[i * 2] = px[i] + nx * h
            outline[i * 2 + 1] = py[i] + ny * h
            val j = (2 * n - 1 - i) * 2
            outline[j] = px[i] - nx * h
            outline[j + 1] = py[i] - ny * h
        }
        outlineSize = n * 4
        return true
    }

    private fun life(t: Long, nowMs: Long): Float {
        val l = 1f - ((nowMs - t).coerceAtLeast(0L).toFloat() / LIFE_MS)
        return (l * (2f - l)).coerceIn(0f, 1f)
    }

    private fun spline(p0: Float, p1: Float, p2: Float, p3: Float, u: Float): Float {
        val u2 = u * u
        val u3 = u2 * u
        return 0.5f * (2f * p1 + (p2 - p0) * u + (2f * p0 - 5f * p1 + 4f * p2 - p3) * u2 + (3f * p1 - p0 - 3f * p2 + p3) * u3)
    }

    companion object {
        const val LIFE_MS = 380L
        const val SUBDIVISIONS = 3
    }
}
