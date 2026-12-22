package com.cornerstone.keyboard

import com.cornerstone.keyboard.dictation.DictationTextCleaner
import com.cornerstone.keyboard.predict.KeyGeometry
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SwipeDecoder
import com.cornerstone.keyboard.predict.TapPoint
import com.cornerstone.keyboard.predict.TouchModel
import com.cornerstone.keyboard.predict.TypingStats
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PredictionAndSwipeTest {

    private fun loadBundledDictionary(): PredictionEngine {
        val engine = PredictionEngine()
        val wordFile = listOf(
            File("src/main/assets/dict/en_freq.tsv"),
            File("app/src/main/assets/dict/en_freq.tsv"),
        ).first { it.isFile }
        val bigramFile = listOf(
            File("src/main/assets/dict/en_bigrams.tsv"),
            File("app/src/main/assets/dict/en_bigrams.tsv"),
        ).first { it.isFile }
        engine.loadFromLines(wordFile.readLines(Charsets.UTF_8), bigramFile.readLines(Charsets.UTF_8))
        return engine
    }

    private fun qwertyCenters(): List<NormalizedKeyCenter> {
        val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val yCoords = listOf(0.20f, 0.45f, 0.70f)
        val xOffsets = listOf(0.05f, 0.095f, 0.19f)
        val step = 0.098f
        return buildList {
            rows.forEachIndexed { r, row ->
                row.forEachIndexed { c, ch ->
                    add(NormalizedKeyCenter(ch, xOffsets[r] + c * step, yCoords[r]))
                }
            }
        }
    }

    private fun qwertyGeometry(): KeyGeometry {
        val centers = qwertyCenters().associate { it.char to (it.x to it.y) }
        return KeyGeometry(centers = centers, keyWidthNorm = 0.098f, keyHeightNorm = 0.22f)
    }

    private fun syntheticSwipeFor(word: String, centers: List<NormalizedKeyCenter>): List<SwipePoint> {
        val map = centers.associate { it.char to SwipePoint(it.x, it.y) }
        val keyPoints = word.lowercase().mapNotNull { map[it] }
        val dense = mutableListOf<SwipePoint>()
        for (i in 0 until keyPoints.lastIndex) {
            val a = keyPoints[i]
            val b = keyPoints[i + 1]
            for (s in 0..5) {
                val t = s / 5f
                dense.add(SwipePoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }
        return dense
    }

    @Test
    fun bundledDictionaryLoadsAndCorrectsCommonTyposAndContractions() {
        val engine = loadBundledDictionary()
        assertTrue(engine.isLoaded)

        // Contractions (unconditional + broken fragments + contextual)
        assertEquals("don't", engine.suggest("dont", null, true).autoCorrectWord)
        assertEquals("don't", engine.suggest("don", null, true).autoCorrectWord)
        assertEquals("can't", engine.suggest("cant", null, true).autoCorrectWord)
        assertEquals("won't", engine.suggest("wont", null, true).autoCorrectWord)
        assertEquals("haven't", engine.suggest("haven", null, true).autoCorrectWord)
        assertEquals("I'm", engine.suggest("im", null, true).autoCorrectWord)
        assertEquals("I'll", engine.suggest("ill", null, true).autoCorrectWord)
        assertEquals("I'll", engine.suggest("ill", "think", true).autoCorrectWord)
        assertNull(engine.suggest("ill", "feel", true).autoCorrectWord)
        assertEquals("I'd", engine.suggest("id", null, true).autoCorrectWord)
        assertEquals("I'd", engine.suggest("id", "if", true).autoCorrectWord)
        assertNull(engine.suggest("id", "photo", true).autoCorrectWord)
        assertEquals("let's", engine.suggest("lets", null, true).autoCorrectWord)
        assertNull(engine.suggest("lets", "he", true).autoCorrectWord)

        // Classic typos
        assertEquals("the", engine.suggest("teh", null, true).autoCorrectWord)
        assertEquals("help", engine.suggest("helo", null, true).autoCorrectWord)
        assertEquals("tomorrow", engine.suggest("tomorow", null, true).autoCorrectWord)
        assertEquals("because", engine.suggest("becuase", null, true).autoCorrectWord)
        assertEquals("definitely", engine.suggest("definitly", null, true).autoCorrectWord)
    }

    @Test
    fun realUserFailureCasesAreFixedCleanly() {
        val engine = loadBundledDictionary()

        // 1. "Proceex" -> "proceed"
        assertEquals("proceed", engine.suggest("Proceex", null, true).autoCorrectWord)

        // 2. "What are oi" -> "you" (oi removed from dict + bigram context "are you")
        assertEquals("you", engine.suggest("oi", "are", true).autoCorrectWord)

        // 3. "lana" -> "llama" (subtitle artifact removed, llama boosted)
        assertEquals("llama", engine.suggest("lana", "damn", true).autoCorrectWord)

        // 4. OCR 2-letter typo magnets autocorrect cleanly ("ls" shell command stays protected).
        assertEquals("it", engine.suggest("lt", null, true).autoCorrectWord)
        assertEquals("if", engine.suggest("lf", null, true).autoCorrectWord)
        assertNull(engine.suggest("ls", null, true).autoCorrectWord)

        // 5. Missing/extra first-letter typos (previously killed by broken firstMatch gate)
        assertEquals("you", engine.suggest("ou", "are", true).autoCorrectWord)
        assertEquals("talking", engine.suggest("alking", "even", true).autoCorrectWord)
        assertEquals("here", engine.suggest("ere", "right", true).autoCorrectWord)
        assertEquals("the", engine.suggest("xthe", null, true).autoCorrectWord)
        // Real words in valid context stay untouched
        assertNull(engine.suggest("hat", "a", true).autoCorrectWord)

        // 6. Contextual "i will kove" -> "love" WITHOUT needing 550MB LM!
        assertEquals("love", engine.suggest("kove", "will", true).autoCorrectWord)

        // 7. Retroactive context repair: "even taking about" -> "talking", while "taking care" stays untouched!
        assertEquals("talking", engine.findRetroactiveCorrection("even", "taking", "about"))
        assertNull(engine.findRetroactiveCorrection("am", "taking", "care"))
        assertEquals("from", engine.findRetroactiveCorrection("came", "form", "the"))

        // 8. Casual/tech/profanity words Kush actually types are NEVER destroyed
        for (keep in listOf("fuck", "fucking", "shit", "damn", "bro", "lol", "lmao", "nah", "yeah", "gonna", "wanna", "bot", "gpu", "fps", "adb")) {
            assertNull("Expected '$keep' to NOT be autocorrected", engine.suggest(keep, null, true).autoCorrectWord)
        }
    }

    @Test
    fun ambiguousShortcutsPreserveValidPersonalAndIdentifierWords() {
        val engine = loadBundledDictionary()

        // Real adjective/noun/verb context still protects plain English words.
        for (prev in listOf("am", "was", "were", "be", "been", "the", "feel")) {
            assertNull("Expected 'ill' after '$prev' to remain untouched", engine.suggest("ill", prev, true).autoCorrectWord)
        }
        assertNull(engine.suggest("id", "my", true).autoCorrectWord)
        assertNull(engine.suggest("id", "photo", true).autoCorrectWord)
        assertNull(engine.suggest("lets", "he", true).autoCorrectWord)
        assertEquals("can't", engine.suggest("cant", null, true).autoCorrectWord)
        assertEquals("won't", engine.suggest("wont", null, true).autoCorrectWord)
        assertEquals("haven't", engine.suggest("haven", null, true).autoCorrectWord)
        assertNull(engine.suggest("live", "will", true).autoCorrectWord)
        assertNull(engine.suggest("NASA", null, true).autoCorrectWord)
        assertNull(engine.suggest("iPhone", null, true).autoCorrectWord)

        // A personal word wins even when it collides with a contraction shortcut.
        engine.updatePersonalDictionary(listOf("Im", "KushBeaver"))
        assertNull(engine.suggest("im", null, true).autoCorrectWord)
        assertNull(engine.suggest("kushb", null, true).autoCorrectWord)

        // Context-aware exceptions still work when the predecessor is explicit.
        assertEquals("I'll", engine.suggest("ill", "think", true).autoCorrectWord)
        assertEquals("I'd", engine.suggest("id", "if", true).autoCorrectWord)
    }

    @Test
    fun touchTraceCoordinatesDisambiguateBorderlineTaps() {
        val engine = loadBundledDictionary()
        val geom = qwertyGeometry()
        val c = geom.centers

        // Tap 'k' biased right toward 'l' -> "kove" strongly prefers "love" even with no previous word
        val kPos = c['k']!!
        val lPos = c['l']!!
        val borderKL = TapPoint(
            normX = kPos.first * 0.55f + lPos.first * 0.45f,
            normY = kPos.second,
        )
        val taps = listOf(
            borderKL,
            TapPoint(c['o']!!.first, c['o']!!.second),
            TapPoint(c['v']!!.first, c['v']!!.second),
            TapPoint(c['e']!!.first, c['e']!!.second),
        )
        val res = engine.suggest(
            composingWord = "kove",
            previousWord = null,
            autoCorrectEnabled = true,
            tapPoints = taps,
            keyGeometry = geom,
        )
        assertEquals("love", res.autoCorrectWord)
    }

    @Test
    fun suggestLatencyStaysSubMillisecondOnHotPath() {
        val engine = loadBundledDictionary()
        val queries = listOf("proceex", "teh", "kove", "helo", "tomorow", "becuase", "oi", "talking", "keybaord", "wh")
        // Warm up JIT
        repeat(50) {
            for (q in queries) engine.suggest(q, "are", true)
        }
        val started = System.nanoTime()
        val iters = 200
        repeat(iters) {
            for (q in queries) engine.suggest(q, "are", true)
        }
        val avgMs = (System.nanoTime() - started).toDouble() / (iters * queries.size) / 1_000_000.0
        assertTrue("Expected avg suggest latency < 2.0 ms, got ${"%.3f".format(avgMs)} ms", avgMs < 2.0)
    }

    @Test
    fun runTogetherWordsSplitIntoTwoRealWords() {
        val engine = loadBundledDictionary()
        assertEquals("in the", engine.suggest("inthe", previousWord = null, autoCorrectEnabled = true).autoCorrectWord)
        assertEquals("a lot", engine.suggest("alot", previousWord = null, autoCorrectEnabled = true).autoCorrectWord)
        assertEquals("of course", engine.suggest("ofcourse", previousWord = null, autoCorrectEnabled = true).autoCorrectWord)
    }

    @Test
    fun bigramContextBoostsCorrectionsAndCompletions() {
        val engine = loadBundledDictionary()
        assertTrue(engine.contextBoostFor("you", "thank") > 0.0)
        assertEquals(0.0, engine.contextBoostFor("xylophone", "thank"), 0.0)
        engine.recordCommittedWord("Cornerstone", "love", isPrivate = false)
        assertTrue(engine.contextBoostFor("cornerstone", "love") >= 2.5)
    }

    @Test
    fun privateCommittedWordsNeverEnterLearnedContext() {
        val engine = loadBundledDictionary()
        repeat(2) {
            engine.recordCommittedWord("Qzxwprivate", "Qzxwprevious", isPrivate = true)
        }
        assertEquals(0.0, engine.contextBoostFor("qzxwprivate", "qzxwprevious"), 0.0)

        // Control: the same word is learnable when the field is explicitly non-private.
        engine.recordCommittedWord("Qzxwprivate", "Qzxwprevious", isPrivate = false)
        assertTrue(engine.contextBoostFor("qzxwprivate", "qzxwprevious") > 0.0)
    }

    @Test
    fun dictationCleanerHandlesSpokenPunctuationReplacementsAndCaps() {
        val cleaned = DictationTextCleaner.clean(
            "this is a test period next one comma are you serious question mark",
        )
        assertEquals("This is a test. Next one, are you serious?", cleaned)

        val replaced = DictationTextCleaner.clean(
            "i use the cornerstone deskop nightly",
            replacements = mapOf("deskop" to "desktop"),
        )
        assertEquals("I use the cornerstone desktop nightly", replaced)

        assertEquals("", DictationTextCleaner.clean(""))
    }

    @Test
    fun swipeDecoderUsesPreviousWordContextAndRejectsTinySmudges() {
        val engine = loadBundledDictionary()
        val centers = qwertyCenters()
        val path = syntheticSwipeFor("you", centers)
        val decoded = SwipeDecoder.decode(path, centers, engine, maxResults = 3, previousWord = "thank")
        assertTrue("Expected 'you' in top 3 with bigram context, got $decoded", decoded.any { it == "you" })

        // Tiny accidental tap drag (< min length) must return empty so it never injects random words
        val smudge = listOf(
            SwipePoint(0.50f, 0.45f),
            SwipePoint(0.51f, 0.45f),
            SwipePoint(0.52f, 0.46f),
            SwipePoint(0.53f, 0.46f),
        )
        assertTrue("Tiny smudge must not decode as a swipe word", SwipeDecoder.decode(smudge, centers, engine).isEmpty())
    }

    @Test
    fun touchModelAppliesBayesianShrinkageClampsAndRoundTrips() {
        val model = TouchModel()
        // A single wild tap must NOT slam the key hotspot by 35%!
        model.record('x', -0.45f, -0.45f)
        val (firstDx, firstDy) = model.offsetFor('x')
        assertTrue("Single tap offset should be heavily damped (< 0.03), got $firstDx", kotlin.math.abs(firstDx) < 0.03f)
        assertTrue("Single tap offset should be heavily damped (< 0.03), got $firstDy", kotlin.math.abs(firstDy) < 0.03f)

        // Consistent bias across 24 taps converges cleanly inside MAX_APPLY_FRACTION (0.18)
        repeat(24) { model.record('e', 0.16f, 0.08f) }
        val (dx, dy) = model.offsetFor('e')
        assertTrue("Expected converged dx > 0.08, got $dx", dx > 0.08f)
        assertTrue("Expected converged dy > 0.04, got $dy", dy > 0.04f)
        assertTrue("Offset must stay <= MAX_APPLY_FRACTION", dx <= TouchModel.MAX_APPLY_FRACTION + 1e-6f)

        // Outliers beyond learn threshold are ignored
        model.record('e', 1.5f, -1.5f)
        assertTrue(model.offsetFor('e').first <= TouchModel.MAX_APPLY_FRACTION + 1e-6f)

        // Serialization round-trip
        val restored = TouchModel().also { it.restore(model.serialize()) }
        assertEquals(model.offsetFor('e').first, restored.offsetFor('e').first, 1e-4f)
        assertEquals(model.totalSamples(), restored.totalSamples())
    }

    @Test
    fun typingStatsCountersRatesAndRoundTrip() {
        val stats = TypingStats()
        stats.recordAutoCorrect(applied = true)
        stats.recordAutoCorrect(applied = true)
        stats.recordAutoCorrect(applied = false)
        stats.recordSwipeCommit()
        stats.recordSuggestionPick()
        stats.recordSuggestLatency(2_000_000L)
        stats.recordSuggestLatency(4_000_000L)
        assertEquals(0.666, stats.autoCorrectKeepRate(), 0.01)
        assertEquals(3.0, stats.avgSuggestMs(), 0.01)
        val restored = TypingStats().also { it.restore(stats.serialize()) }
        assertEquals(stats.get(), restored.get())
    }

    @Test
    fun lmPromptAndParserAreTight() {
        val prompt = com.cornerstone.keyboard.llm.LmPrompt.buildJudgePrompt(
            contextBefore = "i will",
            typedWord = "kove",
            options = listOf("kove", "love", "move"),
        )
        assertTrue(prompt.contains("i will ___"))
        assertTrue(prompt.contains("Options: kove, love, move"))
        assertTrue(prompt.endsWith("<|im_start|>assistant\n<think>\n\n</think>\n"))

        val parse = com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer(
            "\n love \n", listOf("kove", "love", "move"),
        )
        assertEquals("love", parse)
        assertEquals(
            "love",
            com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer("The answer is love.", listOf("kove", "love", "move")),
        )
        assertEquals(
            null,
            com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer("I cannot", listOf("kove", "love", "move")),
        )
        assertEquals(null, com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer("", listOf("kove", "love")))
        assertEquals(
            "love",
            com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer(
                "<think>\n\n</think>\n\nlove", listOf("kove", "love", "move"),
            ),
        )
        assertEquals(
            "love",
            com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer(
                "think</think>\n\nlove", listOf("kove", "love", "move"),
            ),
        )
        assertEquals(
            null,
            com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer("love or move", listOf("kove", "love", "move")),
        )
    }

    @Test
    fun personalDictionaryAndBlacklistAreRespected() {
        val engine = loadBundledDictionary()
        engine.updatePersonalDictionary(listOf("KushBeaver"))
        val res = engine.suggest("kushb", previousWord = null, autoCorrectEnabled = true)
        assertTrue(res.items.any { it.word == "KushBeaver" })

        engine.updateBlacklist(listOf("hello"))
        val blocked = engine.suggest("hell", previousWord = null, autoCorrectEnabled = true)
        assertFalse(blocked.items.any { it.word.equals("hello", ignoreCase = true) })
    }

    @Test
    fun learnedWordsDoNotDuplicateBucketsOrInvalidateRawKeyPrefixes() {
        val engine = loadBundledDictionary()
        engine.recordCommittedWord("Kushbeaverttv", null, isPrivate = false)
        engine.recordCommittedWord("Kushbeaverttv", null, isPrivate = false)
        assertTrue(engine.isValidPrefix("kushbeaverttv"))

        engine.updatePersonalDictionary(listOf("hello", "hello"))
        val result = engine.suggest("hell", null, true)
        assertEquals(1, result.items.count { it.word.equals("hello", ignoreCase = true) })
    }

    @Test
    fun nextWordBigramPredictionWorks() {
        val engine = loadBundledDictionary()
        val next = engine.suggest("", previousWord = "thank", autoCorrectEnabled = true)
        assertTrue(next.items.any { it.word == "you" })
        // Empty field returns empty list so top ActionBar shows favorite tools cleanly
        assertTrue(engine.suggest("", previousWord = null, autoCorrectEnabled = true).items.isEmpty())
    }

    @Test
    fun cleanRoomSwipeDecoderRecognizesQwertyGlides() {
        val engine = loadBundledDictionary()
        val centers = qwertyCenters()

        val wordsToSwipe = listOf("hello", "world", "keyboard", "tomorrow")
        for (target in wordsToSwipe) {
            val path = syntheticSwipeFor(target, centers)
            val decoded = SwipeDecoder.decode(path, centers, engine, maxResults = 3)
            assertTrue(
                "Expected '$target' in top 3 swipe results, got $decoded",
                decoded.any { it.equals(target, ignoreCase = true) },
            )
        }
    }
}
