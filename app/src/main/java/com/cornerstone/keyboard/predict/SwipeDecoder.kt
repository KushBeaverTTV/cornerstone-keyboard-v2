package com.cornerstone.keyboard.predict

import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Clean-room geometric glide/swipe typing decoder in pure Kotlin.
 *
 * No native crash-prone binaries: resamples the finger's polyline to fixed
 * equidistant points in normalized keyboard coordinates, prunes the dictionary
 * by start/end key proximity, and scores each candidate by geometric template
 * similarity + key waypoint coverage + word frequency prior.
 */
object SwipeDecoder {

    private const val SAMPLE_COUNT = 24

    fun decode(
        rawPoints: List<SwipePoint>,
        keyCenters: List<NormalizedKeyCenter>,
        dictionary: PredictionEngine,
        maxResults: Int = 3,
        previousWord: String? = null,
    ): List<String> {
        if (rawPoints.size < 3 || keyCenters.isEmpty()) return emptyList()

        val centerByChar = HashMap<Char, SwipePoint>(keyCenters.size)
        for (kc in keyCenters) {
            centerByChar[kc.char.lowercaseChar()] = SwipePoint(kc.x, kc.y)
        }

        val startPt = rawPoints.first()
        val endPt = rawPoints.last()
        // 3 nearest keys at each end: imprecise finger starts/stops still reach the right bucket
        val startChars = nearestChars(startPt, keyCenters, count = 3)
        val endChars = nearestChars(endPt, keyCenters, count = 3)
        if (startChars.isEmpty() || endChars.isEmpty()) return emptyList()

        val candidates = dictionary.candidatesForStartEnd(startChars, endChars)
        if (candidates.isEmpty()) return emptyList()

        val userResampled = resamplePolyline(rawPoints, SAMPLE_COUNT)
        val userLength = polylineLength(rawPoints)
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
            // Reject words whose ideal path length is wildly off from the gesture length
            val lengthRatio = max(userLength, 0.01f) / max(idealLength, 0.01f)
            if (lengthRatio > 2.8f || lengthRatio < 0.36f) continue

            val idealResampled = resamplePolyline(idealRaw, SAMPLE_COUNT)

            // 1. Mean Euclidean shape distance between resampled polylines
            var shapeDistSum = 0.0
            for (i in 0 until SAMPLE_COUNT) {
                val u = userResampled[i]
                val v = idealResampled[i]
                shapeDistSum += hypot((u.x - v.x).toDouble(), (u.y - v.y).toDouble())
            }
            val meanShapeDist = shapeDistSum / SAMPLE_COUNT

            // 2. Waypoint coverage: every letter in the word should lie close to some point on the swipe
            var maxMiss = 0.0
            var missSum = 0.0
            for (wp in idealRaw) {
                var minD = Double.MAX_VALUE
                for (u in userResampled) {
                    val d = hypot((u.x - wp.x).toDouble(), (u.y - wp.y).toDouble())
                    if (d < minD) minD = d
                }
                missSum += minD
                if (minD > maxMiss) maxMiss = minD
            }
            val meanWaypointDist = missSum / idealRaw.size

            // 3. Exact start/end key bonus
            val startPenalty = if (alpha.first() == startNearestChar) 0.0 else 0.045
            val endPenalty = if (alpha.last() == endNearestChar) 0.0 else 0.045

            // Combined cost (lower is better), gently nudged by log frequency + bigram context
            val geometricCost = meanShapeDist * 1.15 + meanWaypointDist * 0.95 + maxMiss * 0.35 + startPenalty + endPenalty
            if (geometricCost > 0.42) continue
            val totalScore = geometricCost -
                entry.logFreq * 0.0045 -
                dictionary.contextBoostFor(entry.lower, previousWord) * 0.012
            scored.add(entry.word to totalScore)
        }

        return scored
            .sortedBy { it.second }
            .map { it.first }
            .distinctBy { it.lowercase() }
            .take(maxResults)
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
