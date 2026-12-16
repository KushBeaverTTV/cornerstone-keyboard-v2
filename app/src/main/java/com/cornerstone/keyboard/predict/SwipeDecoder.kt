package com.cornerstone.keyboard.predict

import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Clean-room geometric glide/swipe typing decoder in pure Kotlin.
 *
 * Improvements over naive template matching:
 *  - Minimum swipe length guard prevents short sloppy taps from triggering bogus swipe words
 *  - Corner/inflection waypoint detection: sharp direction reversals in the finger trail
 *    must match letters in the candidate word (dramatically cuts false positives)
 *  - Monotonic ordered waypoint alignment (prevents anagram/backwards false matches)
 *  - Real 55k English bigram + clean unigram frequency weighting
 */
object SwipeDecoder {

    private const val SAMPLE_COUNT = 24
    private const val MIN_SWIPE_NORM_LENGTH = 0.095f

    fun decode(
        rawPoints: List<SwipePoint>,
        keyCenters: List<NormalizedKeyCenter>,
        dictionary: PredictionEngine,
        maxResults: Int = 3,
        previousWord: String? = null,
    ): List<String> {
        if (rawPoints.size < 3 || keyCenters.isEmpty()) return emptyList()

        val userLength = polylineLength(rawPoints)
        if (userLength < MIN_SWIPE_NORM_LENGTH) return emptyList()

        val centerByChar = HashMap<Char, SwipePoint>(keyCenters.size)
        for (kc in keyCenters) {
            centerByChar[kc.char.lowercaseChar()] = SwipePoint(kc.x, kc.y)
        }

        val startPt = rawPoints.first()
        val endPt = rawPoints.last()
        val startChars = nearestChars(startPt, keyCenters, count = 3)
        val endChars = nearestChars(endPt, keyCenters, count = 3)
        if (startChars.isEmpty() || endChars.isEmpty()) return emptyList()

        val candidates = dictionary.candidatesForStartEnd(startChars, endChars)
        if (candidates.isEmpty()) return emptyList()

        val userResampled = resamplePolyline(rawPoints, SAMPLE_COUNT)
        val inflectionPts = detectInflectionPoints(userResampled)
        val startNearestChar = nearestChars(startPt, keyCenters, count = 1).firstOrNull()
        val endNearestChar = nearestChars(endPt, keyCenters, count = 1).firstOrNull()

        val scored = ArrayList<Pair<String, Double>>(candidates.size.coerceAtMost(256))
        for (entry in candidates) {
            val alpha = entry.lower.filter { it in 'a'..'z' }
            if (alpha.length < 2) continue

            // Build ideal key-center path (collapsing adjacent repeated letters like "ll" in "hello")
            val idealRaw = ArrayList<SwipePoint>(alpha.length)
            var prev: Char = '\u0000'
            var missingKey = false
            for (ch in alpha) {
                if (ch == prev) continue
                val pt = centerByChar[ch]
                if (pt == null) {
                    missingKey = true
                    break
                }
                idealRaw.add(pt)
                prev = ch
            }
            if (missingKey || idealRaw.size < 2) continue

            val idealLength = polylineLength(idealRaw)
            val lengthRatio = max(userLength, 0.01f) / max(idealLength, 0.01f)
            if (lengthRatio > 2.5f || lengthRatio < 0.40f) continue

            val idealResampled = resamplePolyline(idealRaw, SAMPLE_COUNT)

            // 1. Mean Euclidean shape distance between resampled polylines
            var shapeDistSum = 0.0
            for (i in 0 until SAMPLE_COUNT) {
                val u = userResampled[i]
                val v = idealResampled[i]
                shapeDistSum += hypot((u.x - v.x).toDouble(), (u.y - v.y).toDouble())
            }
            val meanShapeDist = shapeDistSum / SAMPLE_COUNT

            // 2. Monotonic waypoint coverage: each letter should appear near the swipe in order
            var maxMiss = 0.0
            var missSum = 0.0
            var cursorIdx = 0
            for (wpIdx in idealRaw.indices) {
                val wp = idealRaw[wpIdx]
                var minD = Double.MAX_VALUE
                var bestI = cursorIdx
                val searchEnd = if (wpIdx == idealRaw.lastIndex) SAMPLE_COUNT - 1 else min(SAMPLE_COUNT - 1, cursorIdx + 14)
                for (i in cursorIdx..searchEnd) {
                    val u = userResampled[i]
                    val d = hypot((u.x - wp.x).toDouble(), (u.y - wp.y).toDouble())
                    if (d < minD) {
                        minD = d
                        bestI = i
                    }
                }
                cursorIdx = bestI
                missSum += minD
                if (minD > maxMiss) maxMiss = minD
            }
            val meanWaypointDist = missSum / idealRaw.size

            // 3. Inflection coverage: sharp turns in the user's swipe should correspond to keys in the word
            var inflectionPenalty = 0.0
            if (inflectionPts.isNotEmpty()) {
                var sumInfl = 0.0
                for (ip in inflectionPts) {
                    var bestD = Double.MAX_VALUE
                    for (wp in idealRaw) {
                        val d = hypot((ip.x - wp.x).toDouble(), (ip.y - wp.y).toDouble())
                        if (d < bestD) bestD = d
                    }
                    sumInfl += bestD
                }
                inflectionPenalty = (sumInfl / inflectionPts.size) * 0.45
            }

            // 4. Exact start/end key proximity penalty
            val startPenalty = if (alpha.first() == startNearestChar) 0.0 else 0.042
            val endPenalty = if (alpha.last() == endNearestChar) 0.0 else 0.042

            val geometricCost = meanShapeDist * 1.10 +
                meanWaypointDist * 0.90 +
                maxMiss * 0.35 +
                inflectionPenalty +
                startPenalty +
                endPenalty
            if (geometricCost > 0.38) continue

            val totalScore = geometricCost -
                entry.logFreq * 0.0050 -
                dictionary.contextBoostFor(entry.lower, previousWord) * 0.016
            scored.add(entry.word to totalScore)
        }

        return scored
            .sortedBy { it.second }
            .map { it.first }
            .distinctBy { it.lowercase() }
            .take(maxResults)
    }

    /** Finds sharp corners (direction changes > ~65°) in a resampled swipe trajectory. */
    private fun detectInflectionPoints(pts: List<SwipePoint>): List<SwipePoint> {
        if (pts.size < 5) return emptyList()
        val corners = ArrayList<SwipePoint>(6)
        for (i in 2 until pts.size - 2) {
            val v1x = pts[i].x - pts[i - 2].x
            val v1y = pts[i].y - pts[i - 2].y
            val v2x = pts[i + 2].x - pts[i].x
            val v2y = pts[i + 2].y - pts[i].y
            val m1 = hypot(v1x.toDouble(), v1y.toDouble())
            val m2 = hypot(v2x.toDouble(), v2y.toDouble())
            if (m1 < 0.015 || m2 < 0.015) continue
            val cosAngle = (v1x * v2x + v1y * v2y) / (m1 * m2)
            if (cosAngle < 0.42) {
                corners.add(pts[i])
            }
        }
        return corners
    }

    private fun nearestChars(
        pt: SwipePoint,
        centers: List<NormalizedKeyCenter>,
        count: Int,
    ): Set<Char> = centers
        .sortedBy { hypot((it.x - pt.x).toDouble(), (it.y - pt.y).toDouble()) }
        .take(count)
        .map { it.char.lowercaseChar() }
        .toSet()

    fun polylineLength(points: List<SwipePoint>): Float {
        var total = 0f
        for (i in 1 until points.size) {
            total += hypot((points[i].x - points[i - 1].x).toDouble(), (points[i].y - points[i - 1].y).toDouble()).toFloat()
        }
        return total
    }

    fun resamplePolyline(points: List<SwipePoint>, n: Int): List<SwipePoint> {
        if (points.isEmpty()) return emptyList()
        if (points.size == 1 || n <= 1) return List(n.coerceAtLeast(1)) { points.first() }
        val totalLen = polylineLength(points)
        if (totalLen <= 1e-5f) return List(n) { points.first() }

        val step = totalLen / (n - 1)
        val out = ArrayList<SwipePoint>(n)
        out.add(points.first())

        var accum = 0f
        var prev = points.first()
        var idx = 1
        while (idx < points.size && out.size < n) {
            val cur = points[idx]
            val seg = hypot((cur.x - prev.x).toDouble(), (cur.y - prev.y).toDouble()).toFloat()
            if (accum + seg >= step && seg > 1e-6f) {
                val t = ((step - accum) / seg).coerceIn(0f, 1f)
                val interp = SwipePoint(
                    x = prev.x + t * (cur.x - prev.x),
                    y = prev.y + t * (cur.y - prev.y),
                )
                out.add(interp)
                prev = interp
                accum = 0f
            } else {
                accum += seg
                prev = cur
                idx++
            }
        }
        while (out.size < n) {
            out.add(points.last())
        }
        return out
    }
}
