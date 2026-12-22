package com.cornerstone.keyboard.predict

import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/** A ranked swipe candidate with enough detail for confidence checks and diagnostics. */
internal data class SwipeMatch(
    val word: String,
    val score: Double,
    val geometricCost: Double,
)

/**
 * Clean-room SHARK2-inspired glide/swipe typing decoder in pure Kotlin.
 *
 * Combines four signals in normalized key-pitch coordinates:
 *  1. Start/end anchor proximity (with generous corner-cluster candidate retrieval)
 *  2. Ordered monotonic waypoint alignment (immune to speed drift, double-letter loops & rounded corners,
 *     while cleanly separating anagrams like "form" vs "from" or "was" vs "saw")
 *  3. Reverse user-to-ideal coverage weighted on turning points / corners (prevents short words from
 *     stealing long detours)
 *  4. Translation/scale-invariant shape matching (recovers lazy/shifted one-handed thumb glides)
 *
 * Combined with properly calibrated unigram + bigram language-model priors and dwell detection
 * for double-letter words. Zero per-candidate SwipePoint allocations on the hot loop.
 */
object SwipeDecoder {

    private const val USER_SAMPLE_COUNT = 30
    private const val SHAPE_SAMPLE_COUNT = 16
    private const val MIN_SWIPE_KEY_LENGTH = 0.45f
    private const val MAX_ENDPOINT_KEY_DIST = 2.15
    private const val MAX_SHORT_ENDPOINT_DIST = 1.20
    private const val MAX_GEOMETRIC_COST = 1.18
    private const val MAX_SHORT_GEOMETRIC_COST = 0.88
    private const val NON_ALPHA_RANK_PENALTY = 0.085
    private const val NON_ALPHA_CONTEXT_PENALTY = 0.025
    private const val PRIMARY_ENDPOINT_CANDIDATES = 3
    private const val SECONDARY_ENDPOINT_CANDIDATES = 4
    private const val EXPANDED_ENDPOINT_CANDIDATES = 5
    private const val RESCUE_ENDPOINT_CANDIDATES = 6
    private const val FAST_PATH_MAX_COST = 0.38

    /** Hardware FSQRT Euclidean distance (avoids ~8x slower StrictMath.hypot inside hot DP loops). */
    private inline fun fastDist(dx: Float, dy: Float): Float = sqrt(dx * dx + dy * dy)

    // Language-model weights calibrated against geometric cost in key-pitch units.
    // 10x frequency gap (~2.3 log units) ≈ 0.083 key-width advantage.
    private const val UNIGRAM_LM_WEIGHT = 0.036
    private const val BIGRAM_LM_WEIGHT = 0.105
    private const val DOUBLE_LETTER_LOOP_BONUS = 0.060

    private class Scratch {
        val idealX = FloatArray(48)
        val idealY = FloatArray(48)
        val siX = FloatArray(SHAPE_SAMPLE_COUNT)
        val siY = FloatArray(SHAPE_SAMPLE_COUNT)
        val dpPrev = FloatArray(USER_SAMPLE_COUNT)
        val dpCur = FloatArray(USER_SAMPLE_COUNT)
        val idealCum = FloatArray(48)
    }

    private val threadScratch = ThreadLocal.withInitial { Scratch() }

    fun decode(
        rawPoints: List<SwipePoint>,
        keyCenters: List<NormalizedKeyCenter>,
        dictionary: PredictionEngine,
        maxResults: Int = 3,
        previousWord: String? = null,
    ): List<String> = decodeMatches(
        rawPoints = rawPoints,
        keyCenters = keyCenters,
        dictionary = dictionary,
        maxResults = maxResults,
        previousWord = previousWord,
    ).map { it.word }

    /** Ultra-fast top-1 preview for live word pill while the thumb is still moving. */
    fun preview(
        rawPoints: List<SwipePoint>,
        keyCenters: List<NormalizedKeyCenter>,
        dictionary: PredictionEngine,
        previousWord: String? = null,
    ): String? {
        if (rawPoints.size < 2 || keyCenters.isEmpty()) return null
        return decodeMatches(
            rawPoints = rawPoints,
            keyCenters = keyCenters,
            dictionary = dictionary,
            maxResults = 1,
            previousWord = previousWord,
            fastPreviewOnly = true,
        ).firstOrNull()?.word
    }

    internal fun decodeMatches(
        rawPoints: List<SwipePoint>,
        keyCenters: List<NormalizedKeyCenter>,
        dictionary: PredictionEngine,
        maxResults: Int = 3,
        previousWord: String? = null,
        fastPreviewOnly: Boolean = false,
    ): List<SwipeMatch> {
        if (rawPoints.size < 2 || keyCenters.isEmpty() || maxResults <= 0) return emptyList()

        val scale = estimateKeyScale(keyCenters)
        val invX = 1f / scale.x
        val invY = 1f / scale.y

        // Convert raw touch points into key-pitch space (independent X/Y scaling)
        val rawN = rawPoints.size
        val rawX = FloatArray(rawN)
        val rawY = FloatArray(rawN)
        for (i in 0 until rawN) {
            rawX[i] = rawPoints[i].x * invX
            rawY[i] = rawPoints[i].y * invY
        }

        val userLength = polylineLength(rawX, rawY, rawN)
        if (userLength < MIN_SWIPE_KEY_LENGTH) return emptyList()

        // Trim tiny stationary duplicate/micro-wobble ends on longer glides (preserve short flicks)
        val (trimStart, trimEnd) = trimEndpoints(rawX, rawY, rawN, userLength)
        val trimmedLen = trimEnd - trimStart + 1
        if (trimmedLen < 2) return emptyList()

        // Build packed key center lookup for ASCII letters (O(1) in inner loop)
        val keyPresent = BooleanArray(26)
        val keyX = FloatArray(26)
        val keyY = FloatArray(26)
        val centerList = ArrayList<NormalizedKeyCenter>(keyCenters.size)
        for (kc in keyCenters) {
            val ch = kc.char.lowercaseChar()
            val sx = kc.x * invX
            val sy = kc.y * invY
            centerList.add(NormalizedKeyCenter(ch, sx, sy))
            val idx = ch.code - 'a'.code
            if (idx in 0..25) {
                keyPresent[idx] = true
                keyX[idx] = sx
                keyY[idx] = sy
            }
        }

        val startX = rawX[trimStart]
        val startY = rawY[trimStart]
        val endX = rawX[trimEnd]
        val endY = rawY[trimEnd]

        val nearestStartDist = nearestDistance(startX, startY, centerList)
        val nearestEndDist = nearestDistance(endX, endY, centerList)
        val isShortTrail = userLength < 2.15f
        val endLimit = if (isShortTrail) MAX_SHORT_ENDPOINT_DIST else MAX_ENDPOINT_KEY_DIST
        if (nearestStartDist > endLimit || nearestEndDist > endLimit) return emptyList()

        // Resample user trail to packed uniform arc-length arrays
        val ux = FloatArray(USER_SAMPLE_COUNT)
        val uy = FloatArray(USER_SAMPLE_COUNT)
        resampleRange(rawX, rawY, trimStart, trimEnd, ux, uy, USER_SAMPLE_COUNT)

        // Shape-normalized user trace at SHAPE_SAMPLE_COUNT samples
        val usx = FloatArray(SHAPE_SAMPLE_COUNT)
        val usy = FloatArray(SHAPE_SAMPLE_COUNT)
        resampleRange(rawX, rawY, trimStart, trimEnd, usx, usy, SHAPE_SAMPLE_COUNT)
        val userRms = normalizeShapeInPlace(usx, usy, SHAPE_SAMPLE_COUNT)

        // Salient turning points (corners/reversals) + sampled body points for reverse coverage
        val revIdx = IntArray(USER_SAMPLE_COUNT)
        val revWeight = FloatArray(USER_SAMPLE_COUNT)
        val revCount = selectReverseCheckSamples(ux, uy, USER_SAMPLE_COUNT, revIdx, revWeight)

        // Non-maximum-suppressed sharp turning peaks (for corner-to-vertex discrimination:
        // separates "working" from "writing", "world" from "would"/"works", "seriously" from "stupidly")
        val cornerIdx = IntArray(12)
        val cornerSharp = FloatArray(12)
        val cornerCount = extractSalientCorners(ux, uy, USER_SAMPLE_COUNT, cornerIdx, cornerSharp)

        val userHasDoubleCue = detectDoubleLetterCue(ux, uy, USER_SAMPLE_COUNT, rawX, rawY, trimStart, trimEnd)

        val startCount = if (isShortTrail) SECONDARY_ENDPOINT_CANDIDATES else PRIMARY_ENDPOINT_CANDIDATES
        val endCount = if (isShortTrail) SECONDARY_ENDPOINT_CANDIDATES else PRIMARY_ENDPOINT_CANDIDATES
        val startChars = nearestChars(startX, startY, centerList, startCount)
        val endChars = nearestChars(endX, endY, centerList, endCount)
        if (startChars.isEmpty() || endChars.isEmpty()) return emptyList()

        val scratch = threadScratch.get()!!
        val scored = ArrayList<SwipeMatch>(128)
        val effectiveUserLen = polylineLength(ux, uy, USER_SAMPLE_COUNT)
        val prevLower = previousWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        // Precompute user start/end/mid distance cache for fast candidate pruning
        val startKeyDist = FloatArray(26)
        val endKeyDist = FloatArray(26)
        for (k in 0..25) {
            if (keyPresent[k]) {
                startKeyDist[k] = hypot(startX - keyX[k], startY - keyY[k])
                endKeyDist[k] = hypot(endX - keyX[k], endY - keyY[k])
            } else {
                startKeyDist[k] = 99f
                endKeyDist[k] = 99f
            }
        }

        fun scorePass(
            candidates: List<WordEntry>,
            seenWords: HashSet<String>?,
            geoCapOverride: Double? = null,
            endCap: Double = endLimit,
        ) {
            val ix = scratch.idealX
            val iy = scratch.idealY
            val siX = scratch.siX
            val siY = scratch.siY
            val dpPrev = scratch.dpPrev
            val dpCur = scratch.dpCur
            val idealCum = scratch.idealCum

            candLoop@ for (entry in candidates) {
                val lower = entry.lower
                if (seenWords != null && !seenWords.add(lower)) continue

                val alphaLen = lower.length
                if (alphaLen < 2) continue

                var prevIdx = -1
                var idealLen = 0
                var hasDouble = false
                var nonAlpha = false
                var firstIdx = -1
                var lastIdx = -1

                for (cIdx in 0 until alphaLen) {
                    val ch = lower[cIdx]
                    val k = ch.code - 'a'.code
                    if (k !in 0..25) {
                        nonAlpha = true
                        continue
                    }
                    if (!keyPresent[k]) continue@candLoop
                    if (firstIdx < 0) firstIdx = k
                    lastIdx = k
                    if (k == prevIdx) {
                        hasDouble = true
                        continue
                    }
                    if (idealLen >= ix.size) continue@candLoop
                    ix[idealLen] = keyX[k]
                    iy[idealLen] = keyY[k]
                    idealLen++
                    prevIdx = k
                }
                if (idealLen < 2 || firstIdx < 0 || lastIdx < 0) continue

                val sDist = startKeyDist[firstIdx]
                val eDist = endKeyDist[lastIdx]
                if (sDist > endCap || eDist > endCap) continue

                // Compute exact ideal length + cumulative arc lengths
                var totalIdealLen = 0f
                idealCum[0] = 0f
                for (i in 1 until idealLen) {
                    totalIdealLen += fastDist(ix[i] - ix[i - 1], iy[i] - iy[i - 1])
                    idealCum[i] = totalIdealLen
                }
                if (totalIdealLen < 0.25f) continue

                val lengthRatio = max(effectiveUserLen, 0.05f) / totalIdealLen
                val minRatio = if (idealLen == 2) 0.42f else 0.30f
                val maxRatio = if (idealLen == 2) 2.75f else 3.25f
                if (lengthRatio < minRatio || lengthRatio > maxRatio) continue

                val endpointCost = (sDist + eDist) * 0.28
                val maxCost = if (idealLen == 2 && isShortTrail) MAX_SHORT_GEOMETRIC_COST else MAX_GEOMETRIC_COST
                val geoCap = geoCapOverride ?: maxCost
                if (endpointCost > geoCap) continue

                // 1. Ordered monotonic waypoint alignment (prefix-min DP, O(L * N))
                // First waypoint anchored at sample 0, subsequent waypoints advance monotonically.
                var runningMin = fastDist(ix[0] - ux[0], iy[0] - uy[0])
                dpPrev[0] = runningMin
                for (j in 1 until USER_SAMPLE_COUNT) {
                    // Slight cost to delay start waypoint past index 0
                    val d = fastDist(ix[0] - ux[j], iy[0] - uy[j]) + j * 0.04f
                    if (d < runningMin) runningMin = d
                    dpPrev[j] = runningMin
                }
                var maxWpMiss = sDist.toDouble()
                for (k in 1 until idealLen) {
                    val wx = ix[k]
                    val wy = iy[k]
                    var bestMin = Float.MAX_VALUE
                    var rowBestWp = Float.MAX_VALUE
                    val isLast = k == idealLen - 1
                    for (j in 0 until USER_SAMPLE_COUNT) {
                        val d = fastDist(wx - ux[j], wy - uy[j])
                        if (d < rowBestWp) rowBestWp = d
                        val endBias = if (isLast) (USER_SAMPLE_COUNT - 1 - j) * 0.04f else 0f
                        val prevCost = dpPrev[j]
                        if (prevCost < bestMin) bestMin = prevCost
                        dpCur[j] = bestMin + d + endBias
                    }
                    if (rowBestWp > maxWpMiss) maxWpMiss = rowBestWp.toDouble()
                    // Copy dpCur -> dpPrev
                    System.arraycopy(dpCur, 0, dpPrev, 0, USER_SAMPLE_COUNT)
                }
                // Check final waypoint anchored at the tail sample
                val lastWpCost = dpPrev[USER_SAMPLE_COUNT - 1].toDouble()
                val wpMean = lastWpCost / idealLen
                // Soft outlier miss: rounding a corner by 0.38 key widths is free!
                val softOutlier = max(0.0, maxWpMiss - 0.38) * 0.32
                // Keep enough slack before computing the translation/scale-invariant SHARK2 shape
                // channel so shrunk/shifted one-handed glides are NOT prematurely pruned!
                val forwardLowerBound = endpointCost + wpMean * 0.56 + softOutlier
                if (forwardLowerBound > geoCap + (if (idealLen >= 3) 0.72 else 0.0)) continue

                // 2. Reverse user-to-ideal coverage (weighted toward turning points / corners)
                var revSum = 0.0
                var revWTotal = 0.0
                for (r in 0 until revCount) {
                    val j = revIdx[r]
                    val w = revWeight[r].toDouble()
                    revSum += pointToPolylineDist(ux[j], uy[j], ix, iy, idealLen) * w
                    revWTotal += w
                }
                val revMean = if (revWTotal > 0.0) revSum / revWTotal else 0.0

                // 2b. Salient corner-to-vertex alignment: every sharp direction reversal in the
                // user's trace must correspond to an actual letter vertex of the candidate word
                // (not just passing near a straight line between two other letters!).
                val cornerVertexPenalty = if (cornerCount > 0 && idealLen >= 3) {
                    var cSum = 0.0
                    var cW = 0.0
                    val invIdealSpan = 1f / (idealLen - 1).coerceAtLeast(1)
                    val invUserSpan = 1f / (USER_SAMPLE_COUNT - 1)
                    for (ci in 0 until cornerCount) {
                        val uIdx = cornerIdx[ci]
                        val cx = ux[uIdx]
                        val cy = uy[uIdx]
                        val uFrac = uIdx * invUserSpan
                        val w = cornerSharp[ci].toDouble()
                        var bestVertexDist = Double.MAX_VALUE
                        for (k in 0 until idealLen) {
                            val kFrac = k * invIdealSpan
                            if (abs(kFrac - uFrac) <= 0.48f) {
                                val d = fastDist(cx - ix[k], cy - iy[k]).toDouble()
                                if (d < bestVertexDist) bestVertexDist = d
                            }
                        }
                        if (bestVertexDist < Double.MAX_VALUE) {
                            // Soft grace up to 0.45 key widths for rounded human corners
                            cSum += max(0.0, bestVertexDist - 0.45) * w
                            cW += w
                        }
                    }
                    if (cW > 0.0) (cSum / cW) * 0.38 else 0.0
                } else {
                    0.0
                }

                // 3. Smooth length ratio penalty (zero cliff!)
                val lenPenalty = abs(ln(lengthRatio.toDouble())) * 0.22

                // 4. Translation/scale-invariant shape channel (SHARK2) for >= 3 unique letters
                // Gives huge boost to lazy shrunk/shifted one-handed glides & rounded curves!
                var hasValidShape = false
                val shapeDist = if (idealLen >= 3 && userRms >= 0.25f) {
                    resampleArray(ix, iy, idealLen, idealCum, totalIdealLen, siX, siY, SHAPE_SAMPLE_COUNT)
                    val idealRms = normalizeShapeInPlace(siX, siY, SHAPE_SAMPLE_COUNT)
                    if (idealRms >= 0.25f) {
                        hasValidShape = true
                        var shapeSum = 0.0
                        for (i in 0 until SHAPE_SAMPLE_COUNT) {
                            shapeSum += fastDist(usx[i] - siX[i], usy[i] - siY[i])
                        }
                        shapeSum / SHAPE_SAMPLE_COUNT
                    } else {
                        0.0
                    }
                } else {
                    0.0
                }
                val shapePenalty = shapeDist * 0.56

                // Exact-order path check for 2-letter straight swipes: penalize reverse direction strongly
                val directionPenalty = if (idealLen == 2) {
                    val revS = endKeyDist[firstIdx]
                    val revE = startKeyDist[lastIdx]
                    if (revS + revE + 0.05f < sDist + eDist) 0.45 else 0.0
                } else {
                    0.0
                }

                val rawGeoCost = endpointCost * 0.84 +
                    wpMean * 0.44 +
                    revMean * 0.50 +
                    cornerVertexPenalty +
                    softOutlier * 0.78 +
                    lenPenalty * 0.82 +
                    shapePenalty

                // True SHARK2 integration: when a >= 3-letter word matches the scale/translation-
                // invariant shape tightly AND raw location drifted (shrunk/shifted one-handed glide),
                // let shape rescue it without unfairly undercutting clean 2-letter words.
                val shapeRescuedCost = if (hasValidShape && rawGeoCost > 0.58 && shapeDist < 0.44 && endpointCost < 0.96) {
                    shapeDist * 0.84 +
                        endpointCost * 0.34 +
                        wpMean * 0.16 +
                        revMean * 0.16 +
                        cornerVertexPenalty * 0.35 +
                        lenPenalty * 0.30 +
                        0.32
                } else {
                    rawGeoCost
                }

                val geometricCost = kotlin.math.min(rawGeoCost, shapeRescuedCost) + directionPenalty

                if (geometricCost > geoCap) continue
                // In the fallback rescue pass (relaxed/shrunk/shifted real human swipes), still
                // reject pure chaotic noise by requiring reasonable shape alignment.
                if (geoCap > maxCost && idealLen >= 3 && shapeDist > 0.78) continue

                val doubleBonus = if (hasDouble && userHasDoubleCue) DOUBLE_LETTER_LOOP_BONUS else 0.0
                val contextBoost = if (prevLower != null) dictionary.contextBoostFor(lower, prevLower) else 0.0
                val punctuationPenalty = if (nonAlpha) {
                    if (contextBoost > 0.0) NON_ALPHA_CONTEXT_PENALTY else NON_ALPHA_RANK_PENALTY
                } else {
                    0.0
                }
                val learnedBonus = dictionary.learnedWordBoostFor(lower)
                val totalScore = geometricCost + punctuationPenalty -
                    entry.logFreq * UNIGRAM_LM_WEIGHT -
                    contextBoost * BIGRAM_LM_WEIGHT -
                    learnedBonus -
                    doubleBonus

                scored.add(SwipeMatch(entry.word, totalScore, geometricCost))
            }
        }

        val candidates = dictionary.candidatesForStartEnd(startChars, endChars)
        if (fastPreviewOnly) {
            scorePass(candidates, seenWords = null)
        } else {
            val seen = HashSet<String>(candidates.size * 2)
            // Always inject top bigram followers of previousWord (~12 words, <0.05ms) so high-
            // probability next words are never missed when the thumb lands 1-2 keys off.
            if (prevLower != null) {
                val followers = dictionary.topBigramFollowerEntries(prevLower)
                if (followers.isNotEmpty()) {
                    scorePass(followers, seenWords = seen)
                }
            }
            scorePass(candidates, seenWords = seen)
            val bestGeoAfter1 = scored.minOfOrNull { it.geometricCost }
            if (bestGeoAfter1 == null || bestGeoAfter1 > FAST_PATH_MAX_COST) {
                val secStart = nearestChars(startX, startY, centerList, SECONDARY_ENDPOINT_CANDIDATES)
                val secEnd = nearestChars(endX, endY, centerList, SECONDARY_ENDPOINT_CANDIDATES)
                if (secStart != startChars || secEnd != endChars) {
                    scorePass(dictionary.candidatesForStartEnd(secStart, secEnd, perBucketLimit = 220), seenWords = seen)
                }
            }
            val bestGeoAfter2 = scored.minOfOrNull { it.geometricCost }
            if ((bestGeoAfter2 == null || bestGeoAfter2 > 0.65) && !isShortTrail) {
                val expStart = nearestChars(startX, startY, centerList, EXPANDED_ENDPOINT_CANDIDATES)
                val expEnd = nearestChars(endX, endY, centerList, EXPANDED_ENDPOINT_CANDIDATES)
                if (expStart != startChars || expEnd != endChars) {
                    scorePass(dictionary.candidatesForStartEnd(expStart, expEnd, perBucketLimit = 140), seenWords = seen)
                }
            }
            // Rescue pass ONLY when every normal pass returned empty (e.g. long 180-pt curved
            // human glide or shrunk/shifted one-handed thumb glide). Prevents falling back to 1 letter!
            if (scored.isEmpty() && !isShortTrail) {
                val resStart = nearestChars(startX, startY, centerList, RESCUE_ENDPOINT_CANDIDATES)
                val resEnd = nearestChars(endX, endY, centerList, RESCUE_ENDPOINT_CANDIDATES)
                scorePass(
                    candidates = dictionary.candidatesForStartEnd(resStart, resEnd, perBucketLimit = 120),
                    seenWords = HashSet(512),
                    geoCapOverride = 1.65,
                    endCap = 2.65,
                )
            }
        }

        return scored
            .sortedBy { it.score }
            .distinctBy { it.word.lowercase() }
            .take(maxResults)
    }

    private data class KeyScale(val x: Float, val y: Float)

    /** Estimate horizontal key pitch and vertical row pitch independently, then remove both. */
    private fun estimateKeyScale(centers: List<NormalizedKeyCenter>): KeyScale {
        val fallback = typicalKeySpacing(centers).toFloat().coerceAtLeast(0.0001f)
        val horizontalGaps = centers.groupBy { (it.y * 100f).toInt() }.values.flatMap { row ->
            row.sortedBy { it.x }.zipWithNext { a, b -> (b.x - a.x).toDouble() }
                .filter { it > 0.0001 }
        }
        val rowYs = centers.map { it.y }.distinct().sorted()
        val verticalGaps = rowYs.zipWithNext { a, b -> (b - a).toDouble() }.filter { it > 0.02 }
        val x = median(horizontalGaps, fallback.toDouble()).toFloat().coerceAtLeast(0.0001f)
        val y = median(verticalGaps, fallback.toDouble()).toFloat().coerceAtLeast(0.0001f)
        return KeyScale(x, y)
    }

    private fun median(values: List<Double>, default: Double): Double {
        if (values.isEmpty()) return default
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2.0 else sorted[middle]
    }

    private fun nearestDistance(x: Float, y: Float, centers: List<NormalizedKeyCenter>): Double {
        var best = Double.MAX_VALUE
        for (kc in centers) {
            val d = hypot((x - kc.x).toDouble(), (y - kc.y).toDouble())
            if (d < best) best = d
        }
        return best
    }

    private fun typicalKeySpacing(centers: List<NormalizedKeyCenter>): Double {
        if (centers.size < 2) return 0.1
        val nearest = centers.map { center ->
            centers.filter { it !== center }.minOf { other ->
                hypot((center.x - other.x).toDouble(), (center.y - other.y).toDouble())
            }
        }.sorted()
        return nearest[nearest.size / 2]
    }

    private fun nearestChars(
        x: Float,
        y: Float,
        centers: List<NormalizedKeyCenter>,
        count: Int,
    ): Set<Char> = centers
        .sortedWith(
            compareBy(
                { kotlin.math.round(hypot((x - it.x).toDouble(), (y - it.y).toDouble()) * 100.0) },
                { it.char.lowercaseChar() },
            )
        )
        .take(count)
        .map { it.char.lowercaseChar() }
        .toSet()

    private fun trimEndpoints(
        xs: FloatArray,
        ys: FloatArray,
        n: Int,
        totalLen: Float,
    ): Pair<Int, Int> {
        var s = 0
        var e = n - 1
        while (s < e && hypot(xs[s + 1] - xs[s], ys[s + 1] - ys[s]) < 0.015f) s++
        while (e > s && hypot(xs[e] - xs[e - 1], ys[e] - ys[e - 1]) < 0.015f) e--
        // Do not trim hook segments on short words — only tiny idle wobble on longer glides
        if (totalLen >= 2.2f && e - s >= 5) {
            if (hypot(xs[s + 1] - xs[s], ys[s + 1] - ys[s]) < 0.12f) s++
            if (hypot(xs[e] - xs[e - 1], ys[e] - ys[e - 1]) < 0.12f) e--
        }
        return s to e
    }

    /** Pick body samples plus emphasized local turning-point corners for reverse coverage. */
    private fun selectReverseCheckSamples(
        ux: FloatArray,
        uy: FloatArray,
        n: Int,
        outIdx: IntArray,
        outWeight: FloatArray,
    ): Int {
        var count = 0
        val win = 2
        for (i in 0 until n) {
            val isEndpoint = i == 0 || i == n - 1
            var isCorner = false
            if (i >= win && i < n - win) {
                val v1x = ux[i] - ux[i - win]
                val v1y = uy[i] - uy[i - win]
                val v2x = ux[i + win] - ux[i]
                val v2y = uy[i + win] - uy[i]
                val l1 = hypot(v1x, v1y)
                val l2 = hypot(v2x, v2y)
                if (l1 > 0.04f && l2 > 0.04f) {
                    val dot = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
                    if (dot < 0.55f) isCorner = true
                }
            }
            if (isEndpoint || isCorner || i % 3 == 0) {
                outIdx[count] = i
                outWeight[count] = when {
                    isEndpoint -> 1.2f
                    isCorner -> 1.65f
                    else -> 1.0f
                }
                count++
            }
        }
        return count
    }

    /**
     * Extract non-maximum-suppressed sharp turning peaks (direction change >= ~63 deg) from
     * the resampled trace in key-pitch space (scale-invariant across independent X/Y scaling).
     */
    private fun extractSalientCorners(
        ux: FloatArray,
        uy: FloatArray,
        n: Int,
        outIdx: IntArray,
        outSharp: FloatArray,
    ): Int {
        val win = 2
        if (n < win * 2 + 3) return 0
        val severity = FloatArray(n)
        for (i in win until n - win) {
            val v1x = ux[i] - ux[i - win]
            val v1y = uy[i] - uy[i - win]
            val v2x = ux[i + win] - ux[i]
            val v2y = uy[i + win] - uy[i]
            val l1 = hypot(v1x, v1y)
            val l2 = hypot(v2x, v2y)
            if (l1 > 0.06f && l2 > 0.06f) {
                val dot = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
                if (dot < 0.45f) {
                    severity[i] = 1f - dot // in (0.55 .. 2.0]
                }
            }
        }
        var count = 0
        var i = win
        while (i < n - win && count < outIdx.size) {
            val s = severity[i]
            if (s > 0f && s >= severity[i - 1] && s >= severity[i + 1] &&
                (i < win + 2 || s >= severity[i - 2]) &&
                (i > n - win - 3 || s >= severity[i + 2])
            ) {
                outIdx[count] = i
                outSharp[count] = (0.7f + s * 0.65f)
                count++
                i += 3 // non-maximum suppression window
            } else {
                i++
            }
        }
        return count
    }

    /** Detect subtle dwell/reversal loop used by humans when gliding double letters ("ll", "oo", "ee"). */
    private fun detectDoubleLetterCue(
        ux: FloatArray,
        uy: FloatArray,
        n: Int,
        rawX: FloatArray,
        rawY: FloatArray,
        start: Int,
        end: Int,
    ): Boolean {
        // Check tight reversal / self-loop in uniform trace (sharp > 140 deg turnback)
        for (i in 2 until n - 2) {
            val v1x = ux[i] - ux[i - 2]
            val v1y = uy[i] - uy[i - 2]
            val v2x = ux[i + 2] - ux[i]
            val v2y = uy[i + 2] - uy[i]
            val l1 = hypot(v1x, v1y)
            val l2 = hypot(v2x, v2y)
            if (l1 > 0.06f && l2 > 0.06f) {
                val dot = (v1x * v2x + v1y * v2y) / (l1 * l2)
                if (dot < -0.78f) return true
            }
        }
        // Check genuine contiguous mid-swipe stationary dwell (avoids false hits on 120Hz smooth glides)
        val rawLen = end - start + 1
        if (rawLen >= 16) {
            val midStart = start + rawLen / 5
            val midEnd = end - rawLen / 5
            var streak = 0
            for (i in (midStart + 1)..midEnd) {
                if (hypot(rawX[i] - rawX[i - 1], rawY[i] - rawY[i - 1]) < 0.025f) {
                    streak++
                    if (streak >= 5) return true
                } else {
                    streak = 0
                }
            }
        }
        return false
    }

    private fun pointToPolylineDist(
        px: Float,
        py: Float,
        polyX: FloatArray,
        polyY: FloatArray,
        len: Int,
    ): Double {
        if (len <= 0) return 99.0
        if (len == 1) return hypot(px - polyX[0], py - polyY[0]).toDouble()
        var bestSq = Float.MAX_VALUE
        for (i in 1 until len) {
            val ax = polyX[i - 1]
            val ay = polyY[i - 1]
            val dx = polyX[i] - ax
            val dy = polyY[i] - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq <= 1e-10f) {
                0f
            } else {
                (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0f, 1f)
            }
            val ex = px - (ax + t * dx)
            val ey = py - (ay + t * dy)
            val dSq = ex * ex + ey * ey
            if (dSq < bestSq) bestSq = dSq
        }
        return sqrt(bestSq.toDouble())
    }

    private fun polylineLength(xs: FloatArray, ys: FloatArray, n: Int): Float {
        var total = 0f
        for (i in 1 until n) {
            total += hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
        }
        return total
    }

    private fun resampleRange(
        srcX: FloatArray,
        srcY: FloatArray,
        start: Int,
        end: Int,
        dstX: FloatArray,
        dstY: FloatArray,
        outCount: Int,
    ) {
        val len = end - start + 1
        if (len <= 0) return
        if (len == 1 || outCount <= 1) {
            for (i in 0 until outCount) {
                dstX[i] = srcX[start]
                dstY[i] = srcY[start]
            }
            return
        }
        var totalLen = 0f
        for (i in start + 1..end) {
            totalLen += hypot(srcX[i] - srcX[i - 1], srcY[i] - srcY[i - 1])
        }
        if (totalLen <= 1e-5f) {
            for (i in 0 until outCount) {
                dstX[i] = srcX[start]
                dstY[i] = srcY[start]
            }
            return
        }
        val step = totalLen / (outCount - 1)
        dstX[0] = srcX[start]
        dstY[0] = srcY[start]
        var out = 1
        var accum = 0f
        var px = srcX[start]
        var py = srcY[start]
        var idx = start + 1
        while (idx <= end && out < outCount) {
            val cx = srcX[idx]
            val cy = srcY[idx]
            val seg = hypot(cx - px, cy - py)
            if (accum + seg >= step && seg > 1e-6f) {
                val t = ((step - accum) / seg).coerceIn(0f, 1f)
                val ix = px + t * (cx - px)
                val iy = py + t * (cy - py)
                dstX[out] = ix
                dstY[out] = iy
                out++
                px = ix
                py = iy
                accum = 0f
            } else {
                accum += seg
                px = cx
                py = cy
                idx++
            }
        }
        while (out < outCount) {
            dstX[out] = srcX[end]
            dstY[out] = srcY[end]
            out++
        }
    }

    private fun resampleArray(
        srcX: FloatArray,
        srcY: FloatArray,
        len: Int,
        cum: FloatArray,
        totalLen: Float,
        dstX: FloatArray,
        dstY: FloatArray,
        outCount: Int,
    ) {
        if (len <= 1 || totalLen <= 1e-5f) {
            for (i in 0 until outCount) {
                dstX[i] = srcX[0]
                dstY[i] = srcY[0]
            }
            return
        }
        val invSteps = totalLen / (outCount - 1)
        var seg = 0
        for (i in 0 until outCount) {
            val target = i * invSteps
            while (seg < len - 2 && cum[seg + 1] < target) seg++
            val segLen = (cum[seg + 1] - cum[seg]).coerceAtLeast(1e-6f)
            val t = ((target - cum[seg]) / segLen).coerceIn(0f, 1f)
            dstX[i] = srcX[seg] + t * (srcX[seg + 1] - srcX[seg])
            dstY[i] = srcY[seg] + t * (srcY[seg + 1] - srcY[seg])
        }
    }

    private fun normalizeShapeInPlace(xs: FloatArray, ys: FloatArray, n: Int): Float {
        var cx = 0f
        var cy = 0f
        for (i in 0 until n) {
            cx += xs[i]
            cy += ys[i]
        }
        cx /= n
        cy /= n
        var sqSum = 0f
        for (i in 0 until n) {
            val dx = xs[i] - cx
            val dy = ys[i] - cy
            xs[i] = dx
            ys[i] = dy
            sqSum += dx * dx + dy * dy
        }
        val rms = sqrt(sqSum / n)
        if (rms > 1e-4f) {
            val inv = 1f / rms
            for (i in 0 until n) {
                xs[i] *= inv
                ys[i] *= inv
            }
        }
        return rms
    }

    fun polylineLength(points: List<SwipePoint>): Float {
        var total = 0f
        for (i in 1 until points.size) {
            total += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        }
        return total
    }

    fun resamplePolyline(points: List<SwipePoint>, n: Int): List<SwipePoint> {
        if (points.isEmpty()) return emptyList()
        if (points.size == 1 || n <= 1) return List(n.coerceAtLeast(1)) { points.first() }
        val sx = FloatArray(points.size) { points[it].x }
        val sy = FloatArray(points.size) { points[it].y }
        val dx = FloatArray(n)
        val dy = FloatArray(n)
        resampleRange(sx, sy, 0, points.lastIndex, dx, dy, n)
        return List(n) { SwipePoint(dx[it], dy[it]) }
    }
}
