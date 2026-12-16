package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SwipeDecoder
import com.cornerstone.keyboard.dictation.DictationTextCleaner
import com.cornerstone.keyboard.predict.TouchModel
import com.cornerstone.keyboard.predict.TypingStats
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PredictionAndSwipeTest {

    private fun loadBundledDictionary(): PredictionEngine {
        val engine = PredictionEngine()
        val candidates = listOf(
            File("src/main/assets/dict/en_freq.tsv"),
            File("app/src/main/assets/dict/en_freq.tsv"),
        )
        val file = candidates.first { it.isFile }
        engine.loadFromLines(file.readLines(Charsets.UTF_8))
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

        // Contractions
        val dontRes = engine.suggest("dont", previousWord = null, autoCorrectEnabled = true)
        assertEquals("don't", dontRes.autoCorrectWord)

        val imRes = engine.suggest("im", previousWord = null, autoCorrectEnabled = true)
        assertEquals("I'm", imRes.autoCorrectWord)

        // Transposition typo: "teh" -> "the"
        val tehRes = engine.suggest("teh", previousWord = null, autoCorrectEnabled = true)
        assertEquals("the", tehRes.autoCorrectWord)

        // Adjacent-key typo: "helo" -> "help" (o next to p on QWERTY)
        val heloRes = engine.suggest("helo", previousWord = null, autoCorrectEnabled = true)
        assertEquals("help", heloRes.autoCorrectWord)

        // Dropped double-letter typo: "tomorow" -> "tomorrow"
        val tomorowRes = engine.suggest("tomorow", previousWord = null, autoCorrectEnabled = true)
        assertEquals("tomorrow", tomorowRes.autoCorrectWord)
    }

    @Test
    fun runTogetherWordsSplitIntoTwoRealWords() {
        val engine = loadBundledDictionary()
        // "inthe" -> "in the" (both halves extremely frequent: auto-applies)
        val res = engine.suggest("inthe", previousWord = null, autoCorrectEnabled = true)
        assertEquals("in the", res.autoCorrectWord)
    }

    @Test
    fun bigramContextBoostsCorrectionsAndCompletions() {
        val engine = loadBundledDictionary()
        // Built-in bigram: "thank" -> "you"
        assertTrue(engine.contextBoostFor("you", "thank") > 0.0)
        assertEquals(0.0, engine.contextBoostFor("xylophone", "thank"), 0.0)
        // Learned bigram overrides nothing-absent behavior
        engine.recordCommittedWord("Cornerstone", "love", isPrivate = false)
        assertTrue(engine.contextBoostFor("cornerstone", "love") >= 2.5)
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

        val untouched = DictationTextCleaner.clean("")
        assertEquals("", untouched)
    }

    @Test
    fun swipeDecoderUsesPreviousWordContext() {
        val engine = loadBundledDictionary()
        val centers = qwertyCenters()
        val path = syntheticSwipeFor("you", centers)
        val decoded = SwipeDecoder.decode(path, centers, engine, maxResults = 3, previousWord = "thank")
        assertTrue("Expected 'you' in top 3 with bigram context, got $decoded", decoded.any { it == "you" })
    }

    @Test
    fun touchModelLearnsClampsAndRoundTrips() {
        val model = TouchModel()
        repeat(10) { model.record('e', 0.28f, 0.10f) }
        val (dx, dy) = model.offsetFor('e')
        assertTrue(dx > 0.2f)
        assertTrue(dy > 0.05f)
        // Outlier beyond learn threshold is ignored
        model.record('e', 1.5f, -1.5f)
        assertTrue(model.offsetFor('e').first < 0.35f)
        // Outliers at the clamp boundary get clamped, never beyond
        repeat(64) { model.record('z', 0.55f, 0.55f) }
        assertTrue(model.offsetFor('z').first <= 0.35f + 1e-6)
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
        assertTrue(prompt.endsWith("<|im_start|>assistant\n\n\n\n"))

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
        // Model wrapped its reasoning in its own think block: answer is after it
        assertEquals(
            "love",
            com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer(
                "\u003cthink\u003e\n\n\u003c/think\u003e\n\nlove", listOf("kove", "love", "move"),
            ),
        )
        assertEquals(
            "love",
            com.cornerstone.keyboard.llm.LmPrompt.parseJudgeAnswer(
                "think\u003c/think\u003e\n\nlove", listOf("kove", "love", "move"),
            ),
        )
        // Ambiguous answer mentioning two options is rejected (falls back to statistics)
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
    fun nextWordBigramPredictionWorks() {
        val engine = loadBundledDictionary()
        val next = engine.suggest("", previousWord = "thank", autoCorrectEnabled = true)
        assertTrue(next.items.any { it.word == "you" })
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
