package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SwipeDecoder
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SwipeDecoderRegressionTest {

    companion object {
        private val engine: PredictionEngine by lazy {
            val wordFile = listOf(File("src/main/assets/dict/en_freq.tsv"), File("app/src/main/assets/dict/en_freq.tsv")).first { it.isFile }
            val bigramFile = listOf(File("src/main/assets/dict/en_bigrams.tsv"), File("app/src/main/assets/dict/en_bigrams.tsv")).first { it.isFile }
            PredictionEngine().also { it.loadFromLines(wordFile.readLines(), bigramFile.readLines()) }
        }

        private val centers = buildList {
            val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val xOffsets = listOf(0.055f, 0.097f, 0.199f)
            val yCoords = listOf(0.27f, 0.47f, 0.68f)
            rows.forEachIndexed { rowIndex, row ->
                row.forEachIndexed { column, char ->
                    add(NormalizedKeyCenter(char, xOffsets[rowIndex] + column * 0.097f, yCoords[rowIndex]))
                }
            }
        }
    }

    @Test
    fun longWordsAreTop1InsteadOfBeingStarvedByFixedSampleWindows() {
        for (word in listOf("different", "cornerstone", "information", "international", "professional", "subsequently")) {
            val decoded = SwipeDecoder.decode(traceFor(word, centers), centers, engine)
            assertEquals("Expected ideal $word to be top 1, got $decoded", word, decoded.firstOrNull())
        }
    }

    @Test
    fun decodingIsInvariantToIndependentAxisScaling() {
        val scaledCenters = centers.map { NormalizedKeyCenter(it.char, it.x * 1.8f, it.y * 0.65f) }
        for (word in listOf("hello", "keyboard", "tomorrow", "information", "were")) {
            val expected = SwipeDecoder.decode(traceFor(word, centers), centers, engine)
            val actual = SwipeDecoder.decode(traceFor(word, scaledCenters), scaledCenters, engine)
            assertEquals("Axis scaling changed the decode for $word", expected, actual)
        }
    }

    @Test
    fun shortAdjacentKeyWordsRemainDecodable() {
        for (word in listOf("hi", "do", "be", "we")) {
            val decoded = SwipeDecoder.decode(traceFor(word, centers), centers, engine)
            assertEquals("Expected adjacent-key swipe $word to be top 1, got $decoded", word, decoded.firstOrNull())
        }
    }

    @Test
    fun plainWordsOutrankContractionsWhenSwipeCannotExpressPunctuation() {
        for (word in listOf("were", "well", "will")) {
            val decoded = SwipeDecoder.decode(traceFor(word, centers), centers, engine)
            assertEquals("Expected $word ahead of its contraction homograph, got $decoded", word, decoded.firstOrNull())
        }
    }

    @Test
    fun farEndpointOvershootIsRejectedWithoutCoordinateClamping() {
        val path = traceFor("hello", centers).toMutableList()
        path[path.lastIndex] = SwipePoint(1.8f, 1.6f)
        assertTrue(SwipeDecoder.decode(path, centers, engine).isEmpty())
    }

    @Test
    fun resamplingHandlesDuplicatePointsAndPadding() {
        val points = listOf(
            SwipePoint(0f, 0f),
            SwipePoint(0f, 0f),
            SwipePoint(1f, 0f),
            SwipePoint(1f, 0f),
            SwipePoint(1f, 1f),
        )
        assertEquals(2f, SwipeDecoder.polylineLength(points), 0.0001f)
        val resampled = SwipeDecoder.resamplePolyline(points, 17)
        assertEquals(17, resampled.size)
        assertEquals(points.first(), resampled.first())
        assertEquals(points.last(), resampled.last())
        assertTrue(resampled.all { it.x.isFinite() && it.y.isFinite() })
    }

    private fun traceFor(word: String, keyCenters: List<NormalizedKeyCenter>): List<SwipePoint> {
        val byChar = keyCenters.associateBy { it.char }
        val waypoints = ArrayList<SwipePoint>()
        var previous: Char? = null
        for (char in word.lowercase()) {
            if (char == previous) continue
            val key = byChar.getValue(char)
            waypoints.add(SwipePoint(key.x, key.y))
            previous = char
        }
        val points = ArrayList<SwipePoint>()
        for (index in 0 until waypoints.lastIndex) {
            val a = waypoints[index]
            val b = waypoints[index + 1]
            for (step in 0 until 8) {
                val t = step / 8f
                points.add(SwipePoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }
        points.add(waypoints.last())
        return points
    }
}
