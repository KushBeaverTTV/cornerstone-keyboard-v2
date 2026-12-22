package com.cornerstone.keyboard.predict

import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Clean-room pure-Kotlin neural swipe decoding core:
 *  - Compact CSR lexicon trie with AOSP log10 [0..255] frequency mapping
 *  - Affine normalization from any 4-row keyboard layout into [0,1]^2 3-row letter coordinates
 *  - 60 Hz time-uniform + 64-step trajectory resampling
 *  - Zero-GC primitive-array trie-constrained CTC prefix beam search with length-aware pruning
 *  - Pure-Kotlin 64-bit wyhash + multiply-shift bucket assignment for OOV context-LM scoring
 *
 * Zero Android dependencies so every component is directly unit-testable on the JVM.
 */
object NeuralSwipeCore {

    const val INPUT_STEPS = 64
    const val OUTPUT_STEPS = 32
    const val MAX_LAYOUT_KEYS = 64
    const val NUM_ENGLISH_LETTERS = 26
    const val BLANK_INDEX = 26
    const val ENCODER_BLANK_INDEX = 64
    const val ENCODER_COEFF_DIM = 64
    const val DECODER_INPUT_DIM = (NUM_ENGLISH_LETTERS + 1) + ENCODER_COEFF_DIM + 1 // 92
    const val LM_MAX_CONTEXT = 16
    const val LM_NUM_HASHES = 2

    private const val NEG_INF = -1e30f
    private const val ACTIVE_CHAR_LOGPROB_FLOOR = -12.0f

    /** Scoring hyperparameters tuned for each active model combination (from FUTO Swipe metadata). */
    data class ScoringConfig(
        val gamma: Float,
        val lambdaFreq: Float,
        val betaLen: Float,
        val alphaLm: Float,
        val gammaPrune: Float,
        val betaPrune: Float,
    )

    val SCORING_ENCODER_ONLY = ScoringConfig(
        gamma = 0.4056f,
        lambdaFreq = 0.0176f,
        betaLen = 0.9866f,
        alphaLm = 0.0f,
        gammaPrune = 0.4234f,
        betaPrune = 1.0382f,
    )

    val SCORING_ENCODER_DECODER = ScoringConfig(
        gamma = 0.5949f,
        lambdaFreq = 0.0134f,
        betaLen = 0.7271f,
        alphaLm = 0.0f,
        gammaPrune = 0.1902f,
        betaPrune = 1.2727f,
    )

    val SCORING_ENCODER_DECODER_LM = ScoringConfig(
        gamma = 0.1017f,
        lambdaFreq = 0.0059f,
        betaLen = 2.3241f,
        alphaLm = 0.7016f,
        gammaPrune = 0.1902f,
        betaPrune = 1.2727f,
    )

    val SCORING_ENCODER_LM = ScoringConfig(
        gamma = 0.0422f,
        lambdaFreq = 0.0244f,
        betaLen = 3.049f,
        alphaLm = 0.6638f,
        gammaPrune = 0.2566f,
        betaPrune = 1.0054f,
    )

    // Canonical QWERTY letter rows used to detect standard English QWERTY & compute affine frame.
    private val ROW1 = charArrayOf('q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p')
    private val ROW2 = charArrayOf('a', 's', 'd', 'f', 'g', 'h', 'j', 'k', 'l')
    private val ROW3 = charArrayOf('z', 'x', 'c', 'v', 'b', 'n', 'm')

    // Canonical QWERTY normalized centers for layout compatibility check.
    private val CANONICAL_QWERTY_X = FloatArray(26).apply {
        ROW1.forEachIndexed { idx, c -> this[c - 'a'] = (idx + 0.5f) / 10f }
        ROW2.forEachIndexed { idx, c -> this[c - 'a'] = (idx + 1.0f) / 10f }
        ROW3.forEachIndexed { idx, c -> this[c - 'a'] = (idx + 2.0f) / 10f }
    }
    private val CANONICAL_QWERTY_Y = FloatArray(26).apply {
        ROW1.forEach { this[it - 'a'] = 1f / 6f }
        ROW2.forEach { this[it - 'a'] = 3f / 6f }
        ROW3.forEach { this[it - 'a'] = 5f / 6f }
    }

    /**
     * Real-usage ratio (plain / apostrophe form) for swipe homographs that share one letter path
     * but whose bundled dictionary counts are in the wrong order. Measured with `wordfreq` 3.x
     * (Twitter, Reddit, subtitles, web; apostrophes kept as part of the word). Without context
     * the neural trie ranks same-path words purely by frequency, so these decide e.g. "well" vs
     * "we'll" at the start of a message. Applied to the swipe trie only (tap typing unchanged).
     */
    val SWIPE_HOMOGRAPH_USAGE_RATIO: Map<String, Double> = mapOf(
        "we'll" to 13.79, "we're" to 8.73, "band's" to 6.45, "he'll" to 3.63, "master's" to 3.63,
        "bride's" to 2.69, "brown's" to 2.23, "narrator's" to 2.19, "queen's" to 1.95,
        "uncle's" to 1.87, "duo's" to 1.86, "wearer's" to 1.86, "peter's" to 1.66,
        "she'll" to 1.62, "john's" to 1.29, "groom's" to 1.29, "she'd" to 1.13, "two's" to 1.10,
    )

    /** Prepared encoder inputs in canonical [0,1]^2 3-row letter space. */
    class PreparedInput(
        /** [1, 2, 64] planar float tensor: [x0..x63, y0..y63]. */
        val features: FloatArray,
        /** [1, 64, 2] interleaved (x, y) coordinates for keys a..z in slots 0..25, 0 padded. */
        val layoutKeys: FloatArray,
        /** [1, 64] boolean mask as 0/1 bytes: 1 for valid letters a..z, 0 for padding. */
        val layoutMask: ByteArray,
        /** True when the live layout is standard English QWERTY (enabling magic_macaw refinement). */
        val isEnglishQwerty: Boolean,
    )

    /**
     * Affine-normalize [rawPoints] and [keyCenters] into the 3-row [0,1]^2 letter frame expected
     * by the neural encoder, then resample the trajectory to 64 steps (60 Hz time-uniform when
     * timestamps are available, index-uniform otherwise).
     */
    fun prepareInput(
        rawPoints: List<SwipePoint>,
        keyCenters: List<NormalizedKeyCenter>,
    ): PreparedInput? {
        if (rawPoints.size < 2 || keyCenters.size < 26) return null

        val keyX = FloatArray(26) { Float.NaN }
        val keyY = FloatArray(26) { Float.NaN }
        for (kc in keyCenters) {
            val idx = kc.char.lowercaseChar() - 'a'
            if (idx in 0..25) {
                keyX[idx] = kc.x
                keyY[idx] = kc.y
            }
        }
        for (i in 0..25) {
            if (keyX[i].isNaN() || keyY[i].isNaN()) return null
        }

        // Estimate robust horizontal key pitch and vertical row pitch from the 3 letter rows
        val hGaps = ArrayList<Float>(24)
        collectRowGaps(ROW1, keyX, hGaps)
        collectRowGaps(ROW2, keyX, hGaps)
        collectRowGaps(ROW3, keyX, hGaps)
        val pitchX = medianFloat(hGaps).takeIf { it > 1e-4f } ?: return null

        val y1 = medianRowY(ROW1, keyY)
        val y2 = medianRowY(ROW2, keyY)
        val y3 = medianRowY(ROW3, keyY)
        val pitchY = ((y3 - y1) * 0.5f).takeIf { it > 1e-4f } ?: return null

        // Robust left edge from all 10 top-row keys so per-key TouchModel drift doesn't skew the frame
        val leftEstimates = ArrayList<Float>(10)
        for (col in ROW1.indices) {
            leftEstimates.add(keyX[ROW1[col] - 'a'] - (col + 0.5f) * pitchX)
        }
        val leftEdgeX = medianFloat(leftEstimates)
        val spanX = 10f * pitchX
        val topEdgeY = y1 - 0.5f * pitchY
        val spanY = 3f * pitchY
        val invSpanX = 1f / spanX
        val invSpanY = 1f / spanY

        val layoutKeys = FloatArray(MAX_LAYOUT_KEYS * 2)
        val layoutMask = ByteArray(MAX_LAYOUT_KEYS)
        var maxLayoutDev = 0f
        for (i in 0 until NUM_ENGLISH_LETTERS) {
            val u = (keyX[i] - leftEdgeX) * invSpanX
            val v = (keyY[i] - topEdgeY) * invSpanY
            layoutKeys[i * 2] = u
            layoutKeys[i * 2 + 1] = v
            layoutMask[i] = 1
            val dev = max(abs(u - CANONICAL_QWERTY_X[i]), abs(v - CANONICAL_QWERTY_Y[i]))
            if (dev > maxLayoutDev) maxLayoutDev = dev
        }
        // Per-key TouchModel shifts are small (<= 0.08); another layout (AZERTY/DVORAK) has dev > 0.3
        val isQwerty = maxLayoutDev <= 0.14f

        val n = rawPoints.size
        val ux = DoubleArray(n)
        val uy = DoubleArray(n)
        val ts = DoubleArray(n)
        val t0 = rawPoints[0].tMs
        var hasMonotonicTime = true
        for (i in 0 until n) {
            val p = rawPoints[i]
            ux[i] = ((p.x - leftEdgeX) * invSpanX).toDouble()
            uy[i] = ((p.y - topEdgeY) * invSpanY).toDouble()
            val relT = (p.tMs - t0).toDouble()
            ts[i] = relT
            if (i > 0 && relT < ts[i - 1]) hasMonotonicTime = false
        }

        val totalTimeMs = ts[n - 1]
        val srcX: DoubleArray
        val srcY: DoubleArray
        if (hasMonotonicTime && totalTimeMs > 1.0) {
            // 60 Hz uniform time resample matching the encoder's training preprocessing
            val n60 = max(2, (totalTimeMs / (1000.0 / 60.0)).roundToInt() + 1).coerceAtMost(512)
            srcX = DoubleArray(n60)
            srcY = DoubleArray(n60)
            var seg = 0
            for (i in 0 until n60) {
                val targetT = totalTimeMs * i / (n60 - 1)
                while (seg + 1 < n - 1 && ts[seg + 1] < targetT) seg++
                val tA = ts[seg]
                val tB = ts[seg + 1]
                val frac = if (tB > tA + 1e-9) ((targetT - tA) / (tB - tA)).coerceIn(0.0, 1.0) else 0.0
                srcX[i] = ux[seg] + frac * (ux[seg + 1] - ux[seg])
                srcY[i] = uy[seg] + frac * (uy[seg + 1] - uy[seg])
            }
        } else {
            srcX = ux
            srcY = uy
        }

        val features = FloatArray(2 * INPUT_STEPS)
        val srcLast = (srcX.size - 1).coerceAtLeast(1)
        for (i in 0 until INPUT_STEPS) {
            val pos = srcLast.toDouble() * i / (INPUT_STEPS - 1)
            val lo = pos.toInt().coerceIn(0, srcX.size - 1)
            val hi = (lo + 1).coerceAtMost(srcX.size - 1)
            val frac = pos - lo
            features[i] = (srcX[lo] + frac * (srcX[hi] - srcX[lo])).toFloat()
            features[INPUT_STEPS + i] = (srcY[lo] + frac * (srcY[hi] - srcY[lo])).toFloat()
        }

        return PreparedInput(
            features = features,
            layoutKeys = layoutKeys,
            layoutMask = layoutMask,
            isEnglishQwerty = isQwerty,
        )
    }

    /**
     * Share of the 64 resampled points that left the letter area (with one row of slack above
     * and ~1.5 rows below for the space bar). A glide that mostly runs off the keyboard is not a
     * word: the neural model would still name one, so the caller declines and lets the geometric
     * decoder reject it (which falls back to the touched key).
     */
    fun offKeyboardFraction(prepared: PreparedInput): Float {
        var off = 0
        for (i in 0 until INPUT_STEPS) {
            val u = prepared.features[i]
            val v = prepared.features[INPUT_STEPS + i]
            if (u < -0.08f || u > 1.08f || v < -0.34f || v > 1.45f) off++
        }
        return off.toFloat() / INPUT_STEPS
    }

    /**
     * Extract up to [maxWords] preceding words from the current sentence/clause before the cursor.
     * Drops anything prior to the last sentence boundary (`.`, `!`, `?`, `\n`) so the context LM
     * sees only the active sentence.
     */
    fun extractContextWords(textBeforeCursor: String, maxWords: Int = LM_MAX_CONTEXT): List<String> {
        if (textBeforeCursor.isBlank()) return emptyList()
        val lastBoundary = textBeforeCursor.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'))
        val slice = if (lastBoundary >= 0) {
            textBeforeCursor.substring(lastBoundary + 1)
        } else {
            textBeforeCursor
        }
        if (slice.isBlank()) return emptyList()

        val tokens = ArrayList<String>(maxWords)
        var i = 0
        val len = slice.length
        while (i < len) {
            while (i < len && slice[i].isWhitespace()) i++
            if (i >= len) break
            val start = i
            while (i < len && !slice[i].isWhitespace()) i++
            var s = start
            var e = i
            while (s < e && !isWordChar(slice[s])) s++
            while (e > s && !isWordChar(slice[e - 1])) e--
            if (e > s) {
                tokens.add(slice.substring(s, e))
            }
        }
        return if (tokens.size <= maxWords) tokens else tokens.subList(tokens.size - maxWords, tokens.size)
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '\''

    private fun collectRowGaps(row: CharArray, keyX: FloatArray, out: MutableList<Float>) {
        for (i in 1 until row.size) {
            val gap = keyX[row[i] - 'a'] - keyX[row[i - 1] - 'a']
            if (gap > 1e-4f) out.add(gap)
        }
    }

    private fun medianRowY(row: CharArray, keyY: FloatArray): Float {
        val ys = ArrayList<Float>(row.size)
        for (ch in row) ys.add(keyY[ch - 'a'])
        return medianFloat(ys)
    }

    private fun medianFloat(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) * 0.5f else sorted[mid]
    }

    /**
     * Compact flat CSR-encoded English lexicon trie (~600 KB for 45k words).
     * Each word is indexed along its ASCII lowercase letter path (apostrophes preserved on output).
     */
    class SwipeLexiconTrie private constructor(
        val nodeCount: Int,
        val edgeStart: IntArray,
        val edgeEnd: IntArray,
        val edgeChar: ByteArray,
        val edgeTarget: IntArray,
        val wordStart: IntArray,
        val wordEnd: IntArray,
        val termWords: Array<String>,
        val termLower: Array<String>,
        val termAospFreq: ShortArray,
        val termAlphaLen: ByteArray,
    ) {
        fun findChild(node: Int, charIdx: Int): Int {
            val s = edgeStart[node]
            val e = edgeEnd[node]
            val target = charIdx.toByte()
            for (i in s until e) {
                if (edgeChar[i] == target) return edgeTarget[i]
            }
            return -1
        }

        companion object {
            fun build(entries: List<Pair<String, Long>>): SwipeLexiconTrie {
                data class CleanEntry(val word: String, val lower: String, val alpha: String, val freq: Long)

                val plainFreq = HashMap<String, Long>(entries.size * 2)
                for ((word, f) in entries) {
                    if ('\'' !in word) plainFreq.merge(word.lowercase(), f) { a, b -> max(a, b) }
                }

                val cleaned = ArrayList<CleanEntry>(entries.size)
                var logMin = Double.POSITIVE_INFINITY
                var logMax = Double.NEGATIVE_INFINITY
                val sb = StringBuilder(24)

                for ((word, rawFreq0) in entries) {
                    var rawFreq = rawFreq0
                    val lw = word.lowercase()
                    val ratio = SWIPE_HOMOGRAPH_USAGE_RATIO[lw]
                    if (ratio != null) {
                        val pf = plainFreq[lw.replace("'", "")]
                        if (pf != null) rawFreq = min(rawFreq, (pf / ratio).toLong())
                    }
                    val freq = rawFreq.coerceAtLeast(1L)
                    sb.setLength(0)
                    for (ch in word) {
                        val lc = ch.lowercaseChar()
                        if (lc in 'a'..'z') sb.append(lc)
                    }
                    if (sb.length < 2 || sb.length > 32) continue
                    val alpha = sb.toString()
                    val lf = log10(freq.toDouble())
                    if (lf < logMin) logMin = lf
                    if (lf > logMax) logMax = lf
                    cleaned.add(CleanEntry(word, word.lowercase(), alpha, freq))
                }

                if (cleaned.isEmpty()) {
                    return SwipeLexiconTrie(
                        nodeCount = 1,
                        edgeStart = intArrayOf(0),
                        edgeEnd = intArrayOf(0),
                        edgeChar = ByteArray(0),
                        edgeTarget = IntArray(0),
                        wordStart = intArrayOf(0),
                        wordEnd = intArrayOf(0),
                        termWords = emptyArray(),
                        termLower = emptyArray(),
                        termAospFreq = ShortArray(0),
                        termAlphaLen = ByteArray(0),
                    )
                }

                val logRange = (logMax - logMin).coerceAtLeast(1e-6)

                // Temporary builder arrays (flattened immediately into compact CSR arrays)
                class TempNode {
                    var childChars: ByteArray? = null
                    var childNodes: IntArray? = null
                    var childCount: Int = 0
                    var words: ArrayList<Int>? = null

                    fun getChild(c: Byte): Int {
                        val cc = childChars ?: return -1
                        for (i in 0 until childCount) {
                            if (cc[i] == c) return childNodes!![i]
                        }
                        return -1
                    }

                    fun addChild(c: Byte, nodeIdx: Int) {
                        var cc = childChars
                        var cn = childNodes
                        if (cc == null) {
                            cc = ByteArray(2)
                            cn = IntArray(2)
                            childChars = cc
                            childNodes = cn
                        } else if (childCount == cc.size) {
                            val newCap = (cc.size * 2).coerceAtMost(26)
                            cc = cc.copyOf(newCap)
                            cn = cn!!.copyOf(newCap)
                            childChars = cc
                            childNodes = cn
                        }
                        cc[childCount] = c
                        cn!![childCount] = nodeIdx
                        childCount++
                    }
                }

                val nodes = ArrayList<TempNode>(cleaned.size * 2)
                nodes.add(TempNode())

                val aospFreqs = ShortArray(cleaned.size)
                var totalEdges = 0
                for (i in cleaned.indices) {
                    val ce = cleaned[i]
                    aospFreqs[i] = (255.0 * (log10(ce.freq.toDouble()) - logMin) / logRange)
                        .roundToInt()
                        .coerceIn(0, 255)
                        .toShort()
                    var cur = 0
                    val alpha = ce.alpha
                    for (k in 0 until alpha.length) {
                        val c = (alpha[k] - 'a').toByte()
                        var nxt = nodes[cur].getChild(c)
                        if (nxt < 0) {
                            nxt = nodes.size
                            nodes.add(TempNode())
                            nodes[cur].addChild(c, nxt)
                            totalEdges++
                        }
                        cur = nxt
                    }
                    val wl = nodes[cur].words ?: ArrayList<Int>(1).also { nodes[cur].words = it }
                    wl.add(i)
                }

                val nodeCount = nodes.size
                val edgeStart = IntArray(nodeCount)
                val edgeEnd = IntArray(nodeCount)
                val edgeChar = ByteArray(totalEdges)
                val edgeTarget = IntArray(totalEdges)
                val wordStart = IntArray(nodeCount)
                val wordEnd = IntArray(nodeCount)
                val termWords = Array(cleaned.size) { "" }
                val termLower = Array(cleaned.size) { "" }
                val termAospFreq = ShortArray(cleaned.size)
                val termAlphaLen = ByteArray(cleaned.size)

                var eCursor = 0
                var wCursor = 0
                for (nIdx in 0 until nodeCount) {
                    val tn = nodes[nIdx]
                    edgeStart[nIdx] = eCursor
                    val cc = tn.childChars
                    val cn = tn.childNodes
                    for (j in 0 until tn.childCount) {
                        edgeChar[eCursor] = cc!![j]
                        edgeTarget[eCursor] = cn!![j]
                        eCursor++
                    }
                    edgeEnd[nIdx] = eCursor

                    wordStart[nIdx] = wCursor
                    val wl = tn.words
                    if (wl != null) {
                        if (wl.size > 1) {
                            wl.sortByDescending { aospFreqs[it] }
                        }
                        for (entryIdx in wl) {
                            val ce = cleaned[entryIdx]
                            termWords[wCursor] = ce.word
                            termLower[wCursor] = ce.lower
                            termAospFreq[wCursor] = aospFreqs[entryIdx]
                            termAlphaLen[wCursor] = ce.alpha.length.toByte()
                            wCursor++
                        }
                    }
                    wordEnd[nIdx] = wCursor
                }

                return SwipeLexiconTrie(
                    nodeCount = nodeCount,
                    edgeStart = edgeStart,
                    edgeEnd = edgeEnd,
                    edgeChar = edgeChar,
                    edgeTarget = edgeTarget,
                    wordStart = wordStart,
                    wordEnd = wordEnd,
                    termWords = termWords,
                    termLower = termLower,
                    termAospFreq = termAospFreq,
                    termAlphaLen = termAlphaLen,
                )
            }
        }
    }

    /**
     * Reusable zero-GC scratch workspace for [ctcTrieBeamSearch].
     * Not thread-safe — guard with the owning engine's lock or a ThreadLocal.
     */
    class BeamScratch(maxBeam: Int = 128) {
        val maxStates = maxBeam * 28 + 64
        var curSize = 0
        val curNode = IntArray(maxStates)
        val curPb = FloatArray(maxStates)
        val curPnb = FloatArray(maxStates)
        val curDepth = ShortArray(maxStates)
        val curLastChar = ByteArray(maxStates)

        var nxtSize = 0
        val nxtNode = IntArray(maxStates)
        val nxtPb = FloatArray(maxStates)
        val nxtPnb = FloatArray(maxStates)
        val nxtDepth = ShortArray(maxStates)
        val nxtLastChar = ByteArray(maxStates)

        val pruneScores = FloatArray(maxStates)
        val orderIdx = IntArray(maxStates)
        val activeChars = IntArray(NUM_ENGLISH_LETTERS)

        // Open-addressing generation-counted hash table: trieNode -> index in nxt* arrays
        private val tableCap: Int
        private val tableMask: Int
        private val tableKeys: IntArray
        private val tableVals: IntArray
        private val tableGen: IntArray
        private var gen = 0

        init {
            var cap = 1024
            while (cap < maxStates * 2) cap = cap shl 1
            tableCap = cap
            tableMask = cap - 1
            tableKeys = IntArray(cap)
            tableVals = IntArray(cap)
            tableGen = IntArray(cap)
        }

        fun resetNext() {
            nxtSize = 0
            gen++
            if (gen == 0) {
                tableGen.fill(0)
                gen = 1
            }
        }

        fun getOrInsertNext(node: Int, depth: Short, lastChar: Byte): Int {
            var h = node * 0x9E3779B9.toInt()
            h = (h xor (h ushr 16)) and tableMask
            val g = gen
            while (true) {
                if (tableGen[h] == g) {
                    if (tableKeys[h] == node) return tableVals[h]
                } else {
                    val idx = nxtSize
                    if (idx >= maxStates) return -1
                    nxtSize = idx + 1
                    nxtNode[idx] = node
                    nxtPb[idx] = NEG_INF
                    nxtPnb[idx] = NEG_INF
                    nxtDepth[idx] = depth
                    nxtLastChar[idx] = lastChar
                    tableKeys[h] = node
                    tableVals[h] = idx
                    tableGen[h] = g
                    return idx
                }
                h = (h + 1) and tableMask
            }
        }
    }

    /**
     * Trie-constrained CTC prefix beam search with length-aware pruning and optional LM rescoring.
     *
     * @param logProbs27 Row-major `[OUTPUT_STEPS * 27]` log-probabilities (`0..25` = `a..z`, `26` = blank).
     */
    fun ctcTrieBeamSearch(
        logProbs27: FloatArray,
        trie: SwipeLexiconTrie,
        scoring: ScoringConfig,
        beamWidth: Int = 100,
        maxResults: Int = 3,
        scratch: BeamScratch = BeamScratch(max(beamWidth, 128)),
        lmScoreFn: ((String) -> Float)? = null,
        learnedBoostFn: ((String) -> Double)? = null,
    ): List<String> {
        if (logProbs27.size < OUTPUT_STEPS * (NUM_ENGLISH_LETTERS + 1) || trie.nodeCount <= 1) {
            return emptyList()
        }

        // Precompute depth^gamma_prune lookup for lengths 1..32
        val prunePow = FloatArray(34) { d ->
            val eff = if (d <= 0) 1f else d.toFloat()
            eff.pow(scoring.gammaPrune)
        }
        val finalPow = FloatArray(34) { d ->
            val eff = if (d <= 0) 1f else d.toFloat()
            eff.pow(scoring.gamma)
        }

        scratch.curSize = 1
        scratch.curNode[0] = 0
        scratch.curPb[0] = 0f
        scratch.curPnb[0] = NEG_INF
        scratch.curDepth[0] = 0
        scratch.curLastChar[0] = -1

        val activeChars = scratch.activeChars

        for (t in 0 until OUTPUT_STEPS) {
            val base = t * 27
            val lpBlank = logProbs27[base + BLANK_INDEX]
            var activeCount = 0
            var bestChar = 0
            var bestCharLp = Float.NEGATIVE_INFINITY
            for (c in 0 until NUM_ENGLISH_LETTERS) {
                val lp = logProbs27[base + c]
                if (lp > bestCharLp) {
                    bestCharLp = lp
                    bestChar = c
                }
                if (lp > ACTIVE_CHAR_LOGPROB_FLOOR) {
                    activeChars[activeCount++] = c
                }
            }
            if (activeCount == 0) {
                activeChars[0] = bestChar
                activeCount = 1
            }

            scratch.resetNext()
            val curSize = scratch.curSize
            for (bi in 0 until curSize) {
                val node = scratch.curNode[bi]
                val pb = scratch.curPb[bi]
                val pnb = scratch.curPnb[bi]
                val depth = scratch.curDepth[bi]
                val lastC = scratch.curLastChar[bi]
                val pTot = logAddExp(pb, pnb)

                // 1. Blank transition (stays on same trie node)
                val stayIdx = scratch.getOrInsertNext(node, depth, lastC)
                if (stayIdx >= 0) {
                    scratch.nxtPb[stayIdx] = logAddExp(scratch.nxtPb[stayIdx], pTot + lpBlank)
                    // 2. Repeat last character without intervening blank
                    if (lastC >= 0 && pnb > NEG_INF * 0.5f) {
                        val repLp = logProbs27[base + lastC.toInt()]
                        scratch.nxtPnb[stayIdx] = logAddExp(scratch.nxtPnb[stayIdx], pnb + repLp)
                    }
                }

                // 3. Advance along trie edges for active characters
                val eStart = trie.edgeStart[node]
                val eEnd = trie.edgeEnd[node]
                if (eStart < eEnd) {
                    val nextDepth = (depth + 1).toShort()
                    for (ai in 0 until activeCount) {
                        val c = activeChars[ai]
                        val child = trie.findChild(node, c)
                        if (child < 0) continue
                        // FUTO reference semantics (swipe-library beam_search.cpp, step B): a child
                        // with the same letter may be entered without an intervening blank. Thumbs
                        // don't pause on double letters, so textbook CTC made "hello"/"too"/"off"
                        // needlessly hard (real-swipe dev: double-letter words 82.7% -> 83.2%).
                        val srcP = pTot
                        if (srcP <= NEG_INF * 0.5f) continue
                        val childIdx = scratch.getOrInsertNext(child, nextDepth, c.toByte())
                        if (childIdx >= 0) {
                            scratch.nxtPnb[childIdx] = logAddExp(
                                scratch.nxtPnb[childIdx],
                                srcP + logProbs27[base + c],
                            )
                        }
                    }
                }
            }

            // Prune to top beamWidth states using length-aware pruning key
            val nxtSize = scratch.nxtSize
            if (nxtSize <= beamWidth) {
                scratch.curSize = nxtSize
                System.arraycopy(scratch.nxtNode, 0, scratch.curNode, 0, nxtSize)
                System.arraycopy(scratch.nxtPb, 0, scratch.curPb, 0, nxtSize)
                System.arraycopy(scratch.nxtPnb, 0, scratch.curPnb, 0, nxtSize)
                System.arraycopy(scratch.nxtDepth, 0, scratch.curDepth, 0, nxtSize)
                System.arraycopy(scratch.nxtLastChar, 0, scratch.curLastChar, 0, nxtSize)
            } else {
                val pScores = scratch.pruneScores
                val ord = scratch.orderIdx
                val bp = scoring.betaPrune
                for (i in 0 until nxtSize) {
                    val pt = logAddExp(scratch.nxtPb[i], scratch.nxtPnb[i])
                    val d = scratch.nxtDepth[i].toInt().coerceIn(0, 33)
                    pScores[i] = pt / prunePow[d] + bp * d
                    ord[i] = i
                }
                // Partial selection via quickselect puts top beamWidth elements in ord[0..beamWidth-1]
                quickSelectTopK(ord, pScores, nxtSize, beamWidth)
                scratch.curSize = beamWidth
                for (k in 0 until beamWidth) {
                    val src = ord[k]
                    scratch.curNode[k] = scratch.nxtNode[src]
                    scratch.curPb[k] = scratch.nxtPb[src]
                    scratch.curPnb[k] = scratch.nxtPnb[src]
                    scratch.curDepth[k] = scratch.nxtDepth[src]
                    scratch.curLastChar[k] = scratch.nxtLastChar[src]
                }
            }
        }

        // Rescore terminal words in the final beam
        data class ScoredWord(val word: String, val lower: String, val score: Float)
        val candidates = ArrayList<ScoredWord>(scratch.curSize)
        val useLm = lmScoreFn != null && scoring.alphaLm > 0f

        for (i in 0 until scratch.curSize) {
            val node = scratch.curNode[i]
            val ws = trie.wordStart[node]
            val we = trie.wordEnd[node]
            if (ws >= we) continue
            val ctcLp = logAddExp(scratch.curPb[i], scratch.curPnb[i])
            for (wi in ws until we) {
                val word = trie.termWords[wi]
                val lower = trie.termLower[wi]
                val aospFreq = trie.termAospFreq[wi].toInt()
                val alphaLen = trie.termAlphaLen[wi].toInt().coerceIn(1, 33)
                var sc = ctcLp / finalPow[alphaLen] +
                    scoring.lambdaFreq * aospFreq +
                    scoring.betaLen * alphaLen
                if (useLm) {
                    sc += scoring.alphaLm * lmScoreFn!!.invoke(word)
                }
                if (learnedBoostFn != null) {
                    val lb = learnedBoostFn(lower)
                    if (lb > 0.0) sc += (lb * 3.5).toFloat()
                }
                candidates.add(ScoredWord(word, lower, sc))
            }
        }

        if (candidates.isEmpty()) return emptyList()
        candidates.sortByDescending { it.score }

        val out = ArrayList<String>(maxResults)
        val seen = HashSet<String>(maxResults * 2)
        for (c in candidates) {
            if (seen.add(c.lower)) {
                out.add(c.word)
                if (out.size >= maxResults) break
            }
        }
        return out
    }

    private fun logAddExp(a: Float, b: Float): Float {
        if (a <= NEG_INF * 0.5f) return b
        if (b <= NEG_INF * 0.5f) return a
        return if (a >= b) {
            a + ln(1.0 + exp((b - a).toDouble())).toFloat()
        } else {
            b + ln(1.0 + exp((a - b).toDouble())).toFloat()
        }
    }

    /** In-place Hoare quickselect placing the [k] largest scores (any order) in `ord[0..k-1]`. */
    internal fun quickSelectTopK(ord: IntArray, scores: FloatArray, n: Int, k: Int) {
        if (k <= 0 || k >= n) return
        val target = k - 1
        var left = 0
        var right = n - 1
        while (left < right) {
            val pivot = scores[ord[(left + right) ushr 1]]
            var i = left
            var j = right
            while (i <= j) {
                while (scores[ord[i]] > pivot) i++
                while (scores[ord[j]] < pivot) j--
                if (i <= j) {
                    val tmp = ord[i]
                    ord[i] = ord[j]
                    ord[j] = tmp
                    i++
                    j--
                }
            }
            when {
                target <= j -> right = j
                target >= i -> left = i
                else -> return
            }
        }
    }

    /**
     * Exact pure-Kotlin 64-bit wyhash + multiply-shift bucket assignment for OOV context-LM words.
     */
    object WyHash64 {
        private const val S0 = -0x5f89e29b87429bd1L // 0xa0761d6478bd642f
        private const val S1 = -0x18fc812e5f4bd725L // 0xe7037ed1a0b428db
        private const val S2 = -0x7143950f6377391dL // 0x8ebc6af09c88c6e3
        private const val S3 = 0x589965cc75374cc3L
        private const val MULSHIFT_A0 = -0x61c8864680b583ebL // 0x9E3779B97F4A7C15
        private const val MULSHIFT_A1 = 0x517CC1B727220A95L

        private fun wymix(a: Long, b: Long): Long {
            val ua = a.toULong()
            val ub = b.toULong()
            val ha = ua shr 32
            val la = ua and 0xFFFFFFFFUL
            val hb = ub shr 32
            val lb = ub and 0xFFFFFFFFUL
            val rh = ha * hb
            val rl = la * lb
            val rm0 = ha * lb
            val rm1 = hb * la
            val t = rl + (rm0 shl 32)
            val lo = t + (rm1 shl 32)
            var hi = rh + (rm0 shr 32) + (rm1 shr 32)
            if (t < rl) hi += 1UL
            if (lo < t) hi += 1UL
            return (lo xor hi).toLong()
        }

        private fun wyr8(p: ByteArray, o: Int): Long =
            (p[o].toLong() and 0xFFL) or
                ((p[o + 1].toLong() and 0xFFL) shl 8) or
                ((p[o + 2].toLong() and 0xFFL) shl 16) or
                ((p[o + 3].toLong() and 0xFFL) shl 24) or
                ((p[o + 4].toLong() and 0xFFL) shl 32) or
                ((p[o + 5].toLong() and 0xFFL) shl 40) or
                ((p[o + 6].toLong() and 0xFFL) shl 48) or
                ((p[o + 7].toLong() and 0xFFL) shl 56)

        private fun wyr4(p: ByteArray, o: Int): Long =
            (p[o].toLong() and 0xFFL) or
                ((p[o + 1].toLong() and 0xFFL) shl 8) or
                ((p[o + 2].toLong() and 0xFFL) shl 16) or
                ((p[o + 3].toLong() and 0xFFL) shl 24)

        private fun wyr3(p: ByteArray, o: Int, k: Int): Long =
            ((p[o].toLong() and 0xFFL) shl 16) or
                ((p[o + (k ushr 1)].toLong() and 0xFFL) shl 8) or
                (p[o + k - 1].toLong() and 0xFFL)

        fun hash(data: ByteArray, seedInit: Long = 0L): Long {
            val len = data.size
            var seed = seedInit xor wymix(seedInit xor S0, S1)
            val a: Long
            val b: Long
            if (len <= 16) {
                if (len >= 4) {
                    val shift = (len ushr 3) shl 2
                    a = (wyr4(data, 0) shl 32) or wyr4(data, shift)
                    b = (wyr4(data, len - 4) shl 32) or wyr4(data, len - 4 - shift)
                } else if (len > 0) {
                    a = wyr3(data, 0, len)
                    b = 0L
                } else {
                    a = 0L
                    b = 0L
                }
            } else if (len <= 48) {
                var i = 0
                while (i + 16 <= len) {
                    seed = wymix(wyr8(data, i) xor S1, wyr8(data, i + 8) xor seed)
                    i += 16
                }
                a = wyr8(data, len - 16)
                b = wyr8(data, len - 8)
            } else {
                var i = 0
                var see1 = seed
                var see2 = seed
                while (i + 48 <= len) {
                    seed = wymix(wyr8(data, i) xor S1, wyr8(data, i + 8) xor seed)
                    see1 = wymix(wyr8(data, i + 16) xor S2, wyr8(data, i + 24) xor see1)
                    see2 = wymix(wyr8(data, i + 32) xor S3, wyr8(data, i + 40) xor see2)
                    i += 48
                }
                while (i + 16 <= len) {
                    seed = wymix(wyr8(data, i) xor S1, wyr8(data, i + 8) xor seed)
                    i += 16
                }
                seed = seed xor see1 xor see2
                a = wyr8(data, len - 16)
                b = wyr8(data, len - 8)
            }
            return wymix(S1 xor len.toLong(), wymix(a xor S1, b xor seed))
        }

        fun hashBuckets(word: String, numBuckets: Int, outBuckets: IntArray) {
            val shift = 64 - Integer.numberOfTrailingZeros(numBuckets)
            val key = hash(word.toByteArray(Charsets.UTF_8))
            outBuckets[0] = ((MULSHIFT_A0 * key) ushr shift).toInt()
            outBuckets[1] = ((MULSHIFT_A1 * key) ushr shift).toInt()
        }
    }

    /**
     * Preloaded embedding table for the causal DFSMN context language model (`chosen_planarian`).
     * Scores any candidate word with a single 16-float dot product + bias (exact vocab or 2-hash OOV).
     */
    class ContextLmTable(
        vocabLines: List<String>,
        private val exactEmbed: FloatArray,
        private val exactBias: FloatArray,
        private val hashEmbed: FloatArray,
        private val hashBias: FloatArray,
        val embedDim: Int,
    ) {
        val numExact: Int = exactBias.size
        val numBuckets: Int = hashBias.size

        private val word2Id = HashMap<String, Int>(vocabLines.size * 2)
        private val lower2Id = HashMap<String, Int>(vocabLines.size * 2)
        private val tmpBuckets = IntArray(2)

        init {
            // Token 0 is reserved (<BOS>/<UNK>); vocabLines[i] maps to token ID i + 1
            for (i in vocabLines.indices) {
                val tid = i + 1
                if (tid >= numExact) break
                val w = vocabLines[i]
                if (w.isEmpty()) continue
                word2Id.putIfAbsent(w, tid)
                lower2Id.putIfAbsent(w.lowercase(), tid)
            }
        }

        /** Populate `[1, 16]` token IDs and `[1, 16, 2]` OOV hash buckets; returns active length. */
        fun fillContextTensors(
            contextWords: List<String>,
            outIds: LongArray,
            outHashes: LongArray,
        ): Int {
            outIds.fill(0L)
            outHashes.fill(0L)
            val nCtx = min(contextWords.size, LM_MAX_CONTEXT)
            val start = contextWords.size - nCtx
            for (i in 0 until nCtx) {
                val w = contextWords[start + i]
                val tid = word2Id[w] ?: lower2Id[w.lowercase()]
                if (tid != null) {
                    outIds[i] = tid.toLong()
                } else {
                    outIds[i] = numExact.toLong()
                    WyHash64.hashBuckets(w, numBuckets, tmpBuckets)
                    outHashes[i * 2] = tmpBuckets[0].toLong()
                    outHashes[i * 2 + 1] = tmpBuckets[1].toLong()
                }
            }
            return nCtx
        }

        /** Compute raw unnormalized context-LM score `dot(h, emb(word)) + bias(word)`. */
        fun scoreWord(h: FloatArray, word: String): Float {
            val tid = word2Id[word] ?: lower2Id[word.lowercase()]
            val d = embedDim
            if (tid != null) {
                var sum = exactBias[tid]
                val off = tid * d
                for (i in 0 until d) sum += h[i] * exactEmbed[off + i]
                return sum
            }
            WyHash64.hashBuckets(word, numBuckets, tmpBuckets)
            val b0 = tmpBuckets[0]
            val b1 = tmpBuckets[1]
            var sum = hashBias[b0] + hashBias[b1]
            val off0 = b0 * d
            val off1 = b1 * d
            for (i in 0 until d) {
                sum += h[i] * (hashEmbed[off0 + i] + hashEmbed[off1 + i])
            }
            return sum
        }
    }
}
