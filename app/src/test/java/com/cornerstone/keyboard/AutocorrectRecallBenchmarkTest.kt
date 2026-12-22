package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.PredictionEngine
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/** Measures fuzzy suggestion recall by dictionary frequency band using deterministic one-delete typos. */
class AutocorrectRecallBenchmarkTest {

    @Test
    fun measureRecallByFrequencyBand() {
        val wordFile = listOf(File("src/main/assets/dict/en_freq.tsv"), File("app/src/main/assets/dict/en_freq.tsv")).first { it.isFile }
        val bigramFile = listOf(File("src/main/assets/dict/en_bigrams.tsv"), File("app/src/main/assets/dict/en_bigrams.tsv")).first { it.isFile }
        val lines = wordFile.readLines()
        val engine = PredictionEngine().also { it.loadFromLines(lines, bigramFile.readLines()) }
        val dictionary = lines.mapTo(HashSet()) { it.substringBefore('\t') }
        val words = lines.mapIndexedNotNull { index, line ->
            val word = line.substringBefore('\t')
            if (word.length in 6..12 && word.all { it in 'a'..'z' }) index to word else null
        }
        val bands = listOf(
            "ranks 1-1k" to words.filter { it.first < 1_000 }.take(120),
            "ranks 1k-10k" to words.filter { it.first in 1_000..9_999 }.take(120),
            "ranks 10k-20k" to words.filter { it.first in 10_000..19_999 }.take(120),
            "ranks 20k-45k" to words.filter { it.first >= 20_000 }.take(120),
        )
        val report = StringBuilder()
        report.appendLine("Cornerstone autocorrect one-delete recall benchmark")
        report.appendLine("Deterministic middle-letter deletion; known real-word typo outputs are excluded.")
        report.appendLine("")
        var totalCases = 0
        for ((label, band) in bands) {
            var top3 = 0
            var top10 = 0
            var automatic = 0
            var count = 0
            val failures = ArrayList<String>()
            val latencies = ArrayList<Double>()
            for ((rank, target) in band) {
                val middle = target.length / 2
                val typed = target.removeRange(middle, middle + 1)
                if (typed in dictionary) continue
                val started = System.nanoTime()
                val result = engine.suggest(typed, previousWord = null, autoCorrectEnabled = true, maxSuggestions = 10)
                latencies.add((System.nanoTime() - started) / 1_000_000.0)
                count++
                if (result.items.take(3).any { it.word.equals(target, ignoreCase = true) }) top3++
                if (result.items.any { it.word.equals(target, ignoreCase = true) }) top10++
                if (result.autoCorrectWord.equals(target, ignoreCase = true)) automatic++
                if (result.items.none { it.word.equals(target, ignoreCase = true) } && failures.size < 12) {
                    failures.add("$target (rank ${rank + 1}) <- $typed -> ${result.items.map { it.word }}")
                }
            }
            totalCases += count
            val sortedLatency = latencies.sorted()
            val p95 = sortedLatency.getOrElse((0.95 * (sortedLatency.size - 1)).toInt()) { 0.0 }
            report.appendLine(
                "%-15s n=%3d top3=%5.1f%% top10=%5.1f%% auto=%5.1f%% p95=%6.2fms".format(
                    Locale.US, label, count, pct(top3, count), pct(top10, count), pct(automatic, count), p95,
                ),
            )
            if (label.startsWith("ranks 20k")) {
                report.appendLine("Rare-band failure examples:")
                failures.forEach { report.appendLine("  $it") }
            }
        }
        report.appendLine("")
        report.appendLine("Total cases: $totalCases")
        val text = report.toString()
        println(text)
        val output = if (File("src/main/assets/dict/en_freq.tsv").isFile) {
            File("build/reports/autocorrect-recall-benchmark.txt")
        } else {
            File("app/build/reports/autocorrect-recall-benchmark.txt")
        }
        output.parentFile?.mkdirs()
        output.writeText(text)
        assertTrue(totalCases > 300)
    }

    private fun pct(value: Int, count: Int): Double = 100.0 * value / count.coerceAtLeast(1)
}
