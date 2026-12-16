package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SwipeDecoder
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
