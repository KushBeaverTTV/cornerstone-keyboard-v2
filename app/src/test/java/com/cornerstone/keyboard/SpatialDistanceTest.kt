package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.KeyGeometry
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.TapPoint
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SpatialDistanceTest {

    private fun loadEngine(): PredictionEngine {
        val wordFile = listOf(File("src/main/assets/dict/en_freq.tsv"), File("app/src/main/assets/dict/en_freq.tsv")).first { it.isFile }
        val bigramFile = listOf(File("src/main/assets/dict/en_bigrams.tsv"), File("app/src/main/assets/dict/en_bigrams.tsv")).first { it.isFile }
        return PredictionEngine().also { it.loadFromLines(wordFile.readLines(), bigramFile.readLines()) }
    }

    @Test
    fun productionDistanceDoesNotAbandonValidLeadingDeletionsOrTranspositions() {
        val engine = loadEngine()
        assertEquals(0.92, engine.spatialDamerauLevenshtein("xabc", "abc", cutoff = 1.00), 1e-9)
        assertEquals(0.92, engine.spatialDamerauLevenshtein("athe", "the", cutoff = 1.05), 1e-9)
        assertEquals(0.50, engine.spatialDamerauLevenshtein("hte", "the", cutoff = 0.85), 1e-9)
        assertEquals(0.50, engine.spatialDamerauLevenshtein("teh", "the", cutoff = 0.85), 1e-9)
        assertEquals(0.92, engine.spatialDamerauLevenshtein("ou", "you", cutoff = 1.55), 1e-9)
    }

    @Test
    fun touchDistanceUsesTheSameSafeAlignmentRules() {
        val engine = loadEngine()
        val geometry = qwertyGeometry()
        val leadingTaps = tapsFor("xabc", geometry)
        assertEquals(
            0.92,
            engine.touchSpatialDamerauLevenshtein("xabc", "abc", leadingTaps, geometry, cutoff = 1.00),
            1e-9,
        )
        val transpositionTaps = tapsFor("hte", geometry)
        assertEquals(
            0.48,
            engine.touchSpatialDamerauLevenshtein("hte", "the", transpositionTaps, geometry, cutoff = 0.85),
            1e-9,
        )
    }

    @Test
    fun retroactiveRepairAcceptsLeadingStrayLetterWhenContextIsOverwhelming() {
        val engine = loadEngine()
        assertEquals("the", engine.findRetroactiveCorrection("am", "athe", "time"))
    }

    private fun qwertyGeometry(): KeyGeometry {
        val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val yCoords = listOf(0.20f, 0.45f, 0.70f)
        val xOffsets = listOf(0.05f, 0.095f, 0.19f)
        val centers = buildMap {
            rows.forEachIndexed { rowIndex, row ->
                row.forEachIndexed { column, char ->
                    put(char, (xOffsets[rowIndex] + column * 0.098f) to yCoords[rowIndex])
                }
            }
        }
        return KeyGeometry(centers = centers, keyWidthNorm = 0.098f, keyHeightNorm = 0.22f)
    }

    private fun tapsFor(word: String, geometry: KeyGeometry): List<TapPoint> = word.map { char ->
        val center = geometry.centers.getValue(char)
        TapPoint(center.first, center.second)
    }
}
