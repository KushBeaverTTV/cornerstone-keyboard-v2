package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.NeuralSwipeCore
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NeuralSwipeCoreTest {

    private fun fourRowQwertyCenters(): List<NormalizedKeyCenter> {
        val out = ArrayList<NormalizedKeyCenter>(26)
        val row1 = "qwertyuiop"
        val row2 = "asdfghjkl"
        val row3 = "zxcvbnm"
        // Mimics Cornerstone's 4-row portrait layout (bottom row is ?123/Space/Enter at y=0.87)
        row1.forEachIndexed { i, c -> out.add(NormalizedKeyCenter(c, 0.055f + i * 0.097f, 0.27f)) }
        row2.forEachIndexed { i, c -> out.add(NormalizedKeyCenter(c, 0.1035f + i * 0.097f, 0.47f)) }
        row3.forEachIndexed { i, c -> out.add(NormalizedKeyCenter(c, 0.2005f + i * 0.097f, 0.67f)) }
        return out
    }

    @Test
    fun quickSelectTopKMatchesFullSort() {
        val rnd = java.util.Random(7)
        repeat(200) { round ->
            val n = 50 + rnd.nextInt(2600)
            val k = 1 + rnd.nextInt(n)
            val scores = FloatArray(n) { if (round % 3 == 0) rnd.nextInt(20).toFloat() else rnd.nextFloat() * 100f - 50f }
            val ord = IntArray(n) { it }
            NeuralSwipeCore.quickSelectTopK(ord, scores, n, k)
            val picked = (0 until k).map { scores[ord[it]] }.sortedDescending()
            val expected = scores.sortedDescending().take(k)
            assertEquals("round $round n=$n k=$k", expected, picked)
        }
    }

    @Test
    fun homographUsageRatioKeepsWellAheadOfWellContractionWithoutContext() {
        // Bundled dictionary counts: we'll 2.2M > well 1.16M. Real usage is ~14:1 for "well".
        val trie = NeuralSwipeCore.SwipeLexiconTrie.build(
            listOf("well" to 1_156_527L, "we'll" to 2_200_000L, "will" to 3_000_000L, "its" to 315_989L, "it's" to 9_800_000L),
        )
        val lp = FloatArray(NeuralSwipeCore.OUTPUT_STEPS * 27) { -15f }
        fun setFrame(t: Int, c: Int) {
            for (k in 0 until 27) lp[t * 27 + k] = -12f
            lp[t * 27 + c] = -0.05f
        }
        for (t in 0 until NeuralSwipeCore.OUTPUT_STEPS) setFrame(t, NeuralSwipeCore.BLANK_INDEX)
        setFrame(3, 'w' - 'a'); setFrame(8, 'e' - 'a'); setFrame(13, 'l' - 'a'); setFrame(17, 'l' - 'a')
        val out = NeuralSwipeCore.ctcTrieBeamSearch(lp, trie, NeuralSwipeCore.SCORING_ENCODER_DECODER, beamWidth = 32)
        assertEquals("well", out.firstOrNull())
        assertTrue("we'll must stay available as an alternative: $out", "we'll" in out)

        // Pairs whose dictionary order already matches real usage are left alone.
        for (t in 0 until NeuralSwipeCore.OUTPUT_STEPS) setFrame(t, NeuralSwipeCore.BLANK_INDEX)
        setFrame(4, 'i' - 'a'); setFrame(12, 't' - 'a'); setFrame(20, 's' - 'a')
        assertEquals("it's", NeuralSwipeCore.ctcTrieBeamSearch(lp, trie, NeuralSwipeCore.SCORING_ENCODER_DECODER, beamWidth = 32).firstOrNull())
    }

    @Test
    fun doubleLetterNeedsNoBlankBetweenRepeats() {
        // FUTO reference beam semantics: "hello" must be reachable from h,e,l,o emissions with
        // the l held over consecutive frames and no blank, exactly how a thumb glides through ll.
        val trie = NeuralSwipeCore.SwipeLexiconTrie.build(listOf("hello" to 500_000L, "helo" to 10L, "help" to 400_000L))
        val lp = FloatArray(NeuralSwipeCore.OUTPUT_STEPS * 27) { -15f }
        fun setFrame(t: Int, c: Int) {
            for (k in 0 until 27) lp[t * 27 + k] = -12f
            lp[t * 27 + c] = -0.05f
        }
        for (t in 0 until NeuralSwipeCore.OUTPUT_STEPS) setFrame(t, NeuralSwipeCore.BLANK_INDEX)
        setFrame(3, 'h' - 'a'); setFrame(8, 'e' - 'a'); setFrame(12, 'l' - 'a'); setFrame(13, 'l' - 'a'); setFrame(18, 'o' - 'a')
        val out = NeuralSwipeCore.ctcTrieBeamSearch(lp, trie, NeuralSwipeCore.SCORING_ENCODER_DECODER, beamWidth = 32)
        assertTrue("hello must be a candidate without a blank between the l frames: $out", "hello" in out)
        assertEquals("hello", out.first())
    }

    @Test
    fun offKeyboardGlideIsDeclined() {
        val centers = fourRowQwertyCenters()
        val q = centers.first { it.char == 'q' }
        val offBoard = NeuralSwipeCore.prepareInput(
            listOf(
                SwipePoint(q.x, q.y, 0L),
                SwipePoint(q.x, q.y - 0.4f, 120L),
                SwipePoint(q.x, -0.6f, 260L),
                SwipePoint(0.5f, -0.6f, 400L),
                SwipePoint(0.95f, -0.6f, 540L),
            ),
            centers,
        )!!
        assertTrue(NeuralSwipeCore.offKeyboardFraction(offBoard) > 0.25f)
        val p = centers.first { it.char == 'p' }
        val onBoard = NeuralSwipeCore.prepareInput(listOf(SwipePoint(q.x, q.y, 0L), SwipePoint(p.x, p.y, 300L)), centers)!!
        assertEquals(0f, NeuralSwipeCore.offKeyboardFraction(onBoard), 1e-6f)
    }

    @Test
    fun wyHash64MatchesExactReferenceVectors() {
        val expected = listOf(
            Triple("", 0x146a6b2ea9984c76L, 4969 to 26474),
            Triple("a", 0x128c54d5323074bbL, 14655 to 4630),
            Triple("hi", -0x02ac8f20f32af591L, 6411 to 20796),
            Triple("hello", 0x00ec2e2094795ab8L, 22259 to 20925),
            Triple("Supercalifragilistic", -0x3ae382985f487108L, 10146 to 8941),
            Triple(
                "a_very_long_identifier_string_exceeding_forty_eight_bytes_123456",
                -0x2033db1f340d7b70L,
                25807 to 25374,
            ),
        )
        val buckets = IntArray(2)
        for ((text, expHash, expBuckets) in expected) {
            val gotHash = NeuralSwipeCore.WyHash64.hash(text.toByteArray(Charsets.UTF_8))
            assertEquals("wyhash mismatch for '$text'", expHash, gotHash)
            NeuralSwipeCore.WyHash64.hashBuckets(text, 32768, buckets)
            assertEquals("bucket0 mismatch for '$text'", expBuckets.first, buckets[0])
            assertEquals("bucket1 mismatch for '$text'", expBuckets.second, buckets[1])
        }
    }

    @Test
    fun affineNormalizationMapsFourRowBoardToCanonicalFutoFrame() {
        val centers = fourRowQwertyCenters()
        val qCenter = centers.first { it.char == 'q' }
        val pCenter = centers.first { it.char == 'p' }
        val mCenter = centers.first { it.char == 'm' }

        val prepared = NeuralSwipeCore.prepareInput(
            rawPoints = listOf(
                SwipePoint(qCenter.x, qCenter.y, 100L),
                SwipePoint(mCenter.x, mCenter.y, 350L),
                SwipePoint(pCenter.x, pCenter.y, 600L),
            ),
            keyCenters = centers,
        )
        assertNotNull(prepared)
        prepared!!
        assertTrue("Standard 4-row QWERTY must be recognized", prepared.isEnglishQwerty)

        // Check normalized layout key positions match FUTO canonical 3-row [0,1]^2 frame
        val qIdx = 'q' - 'a'
        val pIdx = 'p' - 'a'
        val aIdx = 'a' - 'a'
        val mIdx = 'm' - 'a'
        assertEquals(0.05f, prepared.layoutKeys[qIdx * 2], 1e-3f)
        assertEquals(1f / 6f, prepared.layoutKeys[qIdx * 2 + 1], 1e-3f)
        assertEquals(0.95f, prepared.layoutKeys[pIdx * 2], 1e-3f)
        assertEquals(1f / 6f, prepared.layoutKeys[pIdx * 2 + 1], 1e-3f)
        assertEquals(0.10f, prepared.layoutKeys[aIdx * 2], 1e-3f)
        assertEquals(0.50f, prepared.layoutKeys[aIdx * 2 + 1], 1e-3f)
        assertEquals(0.80f, prepared.layoutKeys[mIdx * 2], 1e-3f)
        assertEquals(5f / 6f, prepared.layoutKeys[mIdx * 2 + 1], 1e-3f)

        // Mask: 26 ones followed by 38 zeros
        for (i in 0 until 26) assertEquals(1.toByte(), prepared.layoutMask[i])
        for (i in 26 until 64) assertEquals(0.toByte(), prepared.layoutMask[i])

        // Start & end points of resampled trajectory align with q and p
        assertEquals(0.05f, prepared.features[0], 1e-3f)
        assertEquals(1f / 6f, prepared.features[64], 1e-3f)
        assertEquals(0.95f, prepared.features[63], 1e-3f)
        assertEquals(1f / 6f, prepared.features[127], 1e-3f)
    }

    @Test
    fun nonQwertyLayoutDisablesQwertySpecificDecoderFlag() {
        // Swap Q<->A and W<->Z (AZERTY)
        val azerty = fourRowQwertyCenters().map { kc ->
            val mapped = when (kc.char) {
                'q' -> 'a'
                'a' -> 'q'
                'w' -> 'z'
                'z' -> 'w'
                else -> kc.char
            }
            kc.copy(char = mapped)
        }
        val p = NeuralSwipeCore.prepareInput(
            rawPoints = listOf(SwipePoint(0.2f, 0.3f, 0L), SwipePoint(0.7f, 0.5f, 200L)),
            keyCenters = azerty,
        )
        assertNotNull(p)
        assertFalse("AZERTY layout must disable fixed-QWERTY decoder", p!!.isEnglishQwerty)
    }

    @Test
    fun timeUniformResamplingPreservesDwellDuration() {
        val centers = fourRowQwertyCenters()
        val q = centers.first { it.char == 'q' }
        val p = centers.first { it.char == 'p' }
        // Fast move from q to p in 100ms, then dwell at p for 400ms
        val prepared = NeuralSwipeCore.prepareInput(
            rawPoints = listOf(
                SwipePoint(q.x, q.y, 0L),
                SwipePoint(p.x, p.y, 100L),
                SwipePoint(p.x, p.y, 500L),
            ),
            keyCenters = centers,
        )!!
        // At 50% of time (index 32, t=250ms), thumb is already dwelling at p (u=0.95)
        assertTrue("Time-uniform resample should place midpoint at dwell key p", abs(prepared.features[32] - 0.95f) < 0.02f)
    }

    @Test
    fun extractContextWordsRespectsSentenceBoundariesAndContractions() {
        assertEquals(
            listOf("I'm", "going", "to"),
            NeuralSwipeCore.extractContextWords("First sentence. I'm going to "),
        )
        assertEquals(
            listOf("don't", "even"),
            NeuralSwipeCore.extractContextWords("Wait!\nWe really? don't, \"even\""),
        )
        assertEquals(
            emptyList<String>(),
            NeuralSwipeCore.extractContextWords("Sentence ended.   "),
        )
        val many = (1..25).joinToString(" ") { "w$it" }
        val capped = NeuralSwipeCore.extractContextWords(many)
        assertEquals(16, capped.size)
        assertEquals("w10", capped.first())
        assertEquals("w25", capped.last())
    }

    @Test
    fun ctcTrieBeamSearchHandlesDoubleLettersAndLmReranking() {
        val trie = NeuralSwipeCore.SwipeLexiconTrie.build(
            listOf(
                "hello" to 500_000L,
                "helo" to 50_000L,
                "help" to 400_000L,
                "it's" to 3_000_000L,
                "its" to 300_000L,
            ),
        )

        // Build clean CTC emissions for h - e - l - <blank> - l - o
        val lp = FloatArray(NeuralSwipeCore.OUTPUT_STEPS * 27) { -15f }
        fun setFrame(t: Int, c: Int) {
            for (k in 0 until 27) lp[t * 27 + k] = -12f
            lp[t * 27 + c] = -0.05f
        }
        for (t in 0 until NeuralSwipeCore.OUTPUT_STEPS) setFrame(t, NeuralSwipeCore.BLANK_INDEX)
        setFrame(2, 'h' - 'a')
        setFrame(6, 'e' - 'a')
        setFrame(10, 'l' - 'a')
        // frame 11..13 remain blank -> allows second 'l'
        setFrame(14, 'l' - 'a')
        setFrame(18, 'o' - 'a')

        val out = NeuralSwipeCore.ctcTrieBeamSearch(
            logProbs27 = lp,
            trie = trie,
            scoring = NeuralSwipeCore.SCORING_ENCODER_DECODER,
            beamWidth = 32,
            maxResults = 3,
        )
        assertEquals("hello", out.firstOrNull())

        // Now test CTC emissions for i - t - s with LM preferring "its" over "it's"
        for (t in 0 until NeuralSwipeCore.OUTPUT_STEPS) setFrame(t, NeuralSwipeCore.BLANK_INDEX)
        setFrame(4, 'i' - 'a')
        setFrame(12, 't' - 'a')
        setFrame(20, 's' - 'a')

        val outLm = NeuralSwipeCore.ctcTrieBeamSearch(
            logProbs27 = lp,
            trie = trie,
            scoring = NeuralSwipeCore.SCORING_ENCODER_DECODER_LM,
            beamWidth = 32,
            maxResults = 3,
            lmScoreFn = { w -> if (w == "its") 8.0f else 1.0f },
        )
        assertEquals("its", outLm.firstOrNull())
    }
}
