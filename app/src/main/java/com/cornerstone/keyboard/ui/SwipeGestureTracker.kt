package com.cornerstone.keyboard.ui

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure Kotlin gesture tracker & tap-vs-swipe classifier shared by KeyboardSurface and unit tests.
 *
 * Keeps full touch-down trail history (including batched historical samples at 120Hz/165Hz),
 * cancels long-press popups as soon as the thumb starts gliding, and accepts fast short flicks
 * (even 2-3 motion events total) without turning real swipes into single-letter taps.
 */
class SwipeGestureTracker(
    val downX: Float,
    val downY: Float,
    downTimeMs: Long = 0L,
    private val minPointStepPx: Float = 3f,
    private val maxPoints: Int = 220,
) {
    private val xs = FloatArray(maxPoints + 16)
    private val ys = FloatArray(maxPoints + 16)
    private val ts = LongArray(maxPoints + 16)
    var pointCount: Int = 1
        private set

    var lastX: Float = downX
        private set
    var lastY: Float = downY
        private set
    var totalPathPx: Float = 0f
        private set
    var maxDisplacementPx: Float = 0f
        private set

    init {
        xs[0] = downX
        ys[0] = downY
        ts[0] = downTimeMs
    }

    /** Record one raw sample (historical or current move/up). Returns true if point list grew. */
    fun addSample(x: Float, y: Float, tMs: Long = 0L, force: Boolean = false): Boolean {
        val step = hypot(x - lastX, y - lastY)
        if (!force && step < minPointStepPx) return false
        totalPathPx += step
        lastX = x
        lastY = y
        val disp = hypot(x - downX, y - downY)
        if (disp > maxDisplacementPx) maxDisplacementPx = disp

        if (step <= 0.001f && pointCount > 0) return false
        val prevX = xs[pointCount - 1]
        val prevY = ys[pointCount - 1]
        if (hypot(x - prevX, y - prevY) < if (force) 0.5f else minPointStepPx) return false

        if (pointCount >= xs.size - 1) {
            compactPreservingCorners()
        }
        xs[pointCount] = x
        ys[pointCount] = y
        ts[pointCount] = tMs
        pointCount++
        return true
    }

    /** Preserve start, end, and high-curvature points instead of blindly chopping early samples. */
    private fun compactPreservingCorners() {
        val n = pointCount
        if (n < 6) return
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        var kept = 2
        for (i in 1 until n - 1) {
            val isCorner = turnSeverity(
                xs[i - 1], ys[i - 1],
                xs[i], ys[i],
                xs[i + 1], ys[i + 1],
            ) > 0.25f
            if (isCorner && kept < maxPoints) {
                keep[i] = true
                kept++
            }
        }
        val stride = ((n - 2).toFloat() / (maxPoints - kept).coerceAtLeast(1)).coerceAtLeast(2f)
        var nextPick = stride
        for (i in 1 until n - 1) {
            if (kept >= maxPoints) break
            if (!keep[i] && i >= nextPick.toInt()) {
                keep[i] = true
                kept++
                nextPick += stride
            }
        }
        val newX = FloatArray(xs.size)
        val newY = FloatArray(ys.size)
        val newT = LongArray(ts.size)
        var out = 0
        for (i in 0 until n) {
            if (keep[i]) {
                newX[out] = xs[i]
                newY[out] = ys[i]
                newT[out] = ts[i]
                out++
            }
        }
        System.arraycopy(newX, 0, xs, 0, out)
        System.arraycopy(newY, 0, ys, 0, out)
        System.arraycopy(newT, 0, ts, 0, out)
        pointCount = out
    }

    fun shouldCancelPopup(popupCancelMovePx: Float): Boolean =
        maxDisplacementPx >= popupCancelMovePx

    fun shouldEngageSwipe(swipeEngagePx: Float): Boolean =
        maxDisplacementPx >= swipeEngagePx || totalPathPx >= swipeEngagePx * 1.15f

    /**
     * Accept even fast 2-event flicks across adjacent keys, as long as travel clears
     * [minSwipeCommitPx] and displacement actually left the starting key's neighborhood.
     */
    fun shouldCommitAsSwipe(minSwipeCommitPx: Float): Boolean =
        pointCount >= 2 &&
            totalPathPx >= minSwipeCommitPx &&
            maxDisplacementPx >= minSwipeCommitPx * 0.72f

    inline fun forEachSample(block: (x: Float, y: Float, tMs: Long) -> Unit) {
        for (i in 0 until pointCount) block(sampleX(i), sampleY(i), sampleT(i))
    }

    fun sampleX(i: Int): Float = xs[i]
    fun sampleY(i: Int): Float = ys[i]
    fun sampleT(i: Int): Long = ts[i]

    fun toRawOffsets(): List<Pair<Float, Float>> {
        val out = ArrayList<Pair<Float, Float>>(pointCount)
        for (i in 0 until pointCount) {
            out.add(xs[i] to ys[i])
        }
        return out
    }

    fun toNormalizedSwipePoints(boardWidthPx: Float, boardHeightPx: Float): List<SwipePoint> {
        val invW = 1f / boardWidthPx.coerceAtLeast(1f)
        val invH = 1f / boardHeightPx.coerceAtLeast(1f)
        val out = ArrayList<SwipePoint>(pointCount)
        for (i in 0 until pointCount) {
            out.add(SwipePoint(xs[i] * invW, ys[i] * invH, ts[i]))
        }
        return out
    }

    companion object {
        const val SWIPE_ENGAGE_DP = 18f
        const val MIN_SWIPE_COMMIT_DP = 24f
        const val POPUP_CANCEL_MOVE_DP = 12f
        const val STATIONARY_ROLL_SLOP_DP = 5f
        const val SHORT_DRAG_GUARD_DP = 32f

        /** Approximate direction-change score in [0..2]: 0 = straight, 1 = 90deg, 2 = reversal. */
        private fun turnSeverity(
            ax: Float, ay: Float,
            bx: Float, by: Float,
            cx: Float, cy: Float,
        ): Float {
            val v1x = bx - ax
            val v1y = by - ay
            val v2x = cx - bx
            val v2y = cy - by
            val l1 = hypot(v1x, v1y)
            val l2 = hypot(v2x, v2y)
            if (l1 < 1e-4f || l2 < 1e-4f) return 0f
            val dot = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
            return abs(1f - dot)
        }
    }
}
