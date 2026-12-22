package com.cornerstone.keyboard

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SwipeDecoder
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class SwipeDecoderDeviceBenchmarkTest {

    private data class Case(val target: String, val points: List<SwipePoint>)
    private data class Metrics(
        val count: Int,
        val top1: Int,
        val top3: Int,
        val empty: Int,
        val latencies: List<Double>,
    ) {
        fun percent(value: Int) = 100.0 * value / count.coerceAtLeast(1)
        fun percentile(p: Double): Double {
            if (latencies.isEmpty()) return 0.0
            val sorted = latencies.sorted()
            return sorted[(p * (sorted.lastIndex)).toInt().coerceIn(0, sorted.lastIndex)]
        }
    }

    @Test
    fun measureProductionDecoderOnArt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = loadEngine(context)
        val words = loadWords(context)
        val centers = deviceCenters()
        val frequent = words.filter { it.length in 3..10 }.take(300)
        val lengthStratified = (3..12).flatMap { length -> words.filter { it.length == length }.take(25) }
        val longWords = words.filter { it.length in 9..14 }.take(120)
        val repeated = words.filter { it.length in 3..12 && it.zipWithNext().any { (a, b) -> a == b } }.take(120)

        repeat(8) {
            for (word in frequent.take(30)) SwipeDecoder.decode(traceFor(word, centers), centers, engine)
        }

        val report = StringBuilder()
        report.appendLine("Cornerstone on-device production SwipeDecoder benchmark (ART)")
        report.appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, API ${android.os.Build.VERSION.SDK_INT}")
        report.appendLine("Dictionary: ${words.size} lowercase alphabetic words; deterministic synthetic traces")
        report.appendLine("")

        fun run(label: String, cases: List<Case>): Metrics {
            val metrics = measure(cases, centers, engine)
            report.appendLine(
                "%-28s n=%3d top1=%5.1f%% top3=%5.1f%% empty=%5.1f%% p50=%7.2fms p95=%7.2fms p99=%7.2fms max=%7.2fms".format(
                    Locale.US, label, metrics.count, metrics.percent(metrics.top1), metrics.percent(metrics.top3),
                    metrics.percent(metrics.empty), metrics.percentile(0.50), metrics.percentile(0.95),
                    metrics.percentile(0.99), metrics.latencies.maxOrNull() ?: 0.0,
                ),
            )
            return metrics
        }

        val frequentIdeal = run("frequent ideal", frequent.map { Case(it, traceFor(it, centers)) })
        val stratifiedIdeal = run("length-stratified ideal", lengthStratified.map { Case(it, traceFor(it, centers)) })
        val longIdeal = run("long ideal", longWords.map { Case(it, traceFor(it, centers)) })
        run("adjacent repeats ideal", repeated.map { Case(it, traceFor(it, centers)) })
        val jitter20 = run(
            "frequent jitter20",
            frequent.mapIndexed { index, word -> Case(word, traceFor(word, centers, jitter = 0.20f, seed = 9_000 + index)) },
        )
        run(
            "frequent jitter30",
            frequent.mapIndexed { index, word -> Case(word, traceFor(word, centers, jitter = 0.30f, seed = 9_000 + index)) },
        )

        val worstCaseWords = listOf("settings", "success", "sources", "stainless", "assesses", "processes", "addresses")
        val worstCases = worstCaseWords.flatMap { word -> List(5) { Case(word, traceFor(word, centers)) } }
        run("large start/end buckets", worstCases)

        val random = Random(77_123)
        fun noisyPoint(): SwipePoint {
            val key = centers[random.nextInt(centers.size)]
            return SwipePoint(
                key.x + (random.nextFloat() * 2f - 1f) * 0.024f,
                key.y + (random.nextFloat() * 2f - 1f) * 0.048f,
            )
        }
        val noisyWalk = List(200) { index ->
            Case("random-$index", denseTrace(List(random.nextInt(2, 8)) { noisyPoint() }, density = 5))
        }
        val noisyStraight = List(200) { index ->
            Case("straight-$index", denseTrace(listOf(noisyPoint(), noisyPoint()), density = 8))
        }
        for ((label, cases) in listOf("noisy random walk" to noisyWalk, "noisy random straight" to noisyStraight)) {
            val metrics = measure(cases, centers, engine)
            report.appendLine(
                "%-28s n=%3d any-result=%5.1f%% p95=%7.2fms".format(
                    Locale.US, label, metrics.count, metrics.percent(metrics.count - metrics.empty), metrics.percentile(0.95),
                ),
            )
        }

        val text = report.toString()
        Log.i("CornerstoneSwipe", text)
        println(text)
        File(context.filesDir, "swipe-device-benchmark.txt").writeText(text)

        assertTrue("Frequent ideal top-1 regressed: ${frequentIdeal.percent(frequentIdeal.top1)}%", frequentIdeal.percent(frequentIdeal.top1) >= 90.0)
        assertTrue("Stratified ideal top-3 regressed", stratifiedIdeal.percent(stratifiedIdeal.top3) >= 95.0)
        assertTrue("Long ideal top-1 regressed", longIdeal.percent(longIdeal.top1) >= 95.0)
        assertTrue("Jitter20 top-3 regressed", jitter20.percent(jitter20.top3) >= 95.0)
    }

    private fun measure(cases: List<Case>, centers: List<NormalizedKeyCenter>, engine: PredictionEngine): Metrics {
        var top1 = 0
        var top3 = 0
        var empty = 0
        val latencies = ArrayList<Double>(cases.size)
        for (case in cases) {
            val started = System.nanoTime()
            val decoded = SwipeDecoder.decode(case.points, centers, engine)
            latencies.add((System.nanoTime() - started) / 1_000_000.0)
            if (decoded.isEmpty()) empty++
            if (decoded.firstOrNull()?.equals(case.target, ignoreCase = true) == true) top1++
            if (decoded.any { it.equals(case.target, ignoreCase = true) }) top3++
        }
        return Metrics(cases.size, top1, top3, empty, latencies)
    }

    private fun loadEngine(context: Context): PredictionEngine {
        val words = context.assets.open("dict/en_freq.tsv").bufferedReader(Charsets.UTF_8).use { it.readLines() }
        val bigrams = context.assets.open("dict/en_bigrams.tsv").bufferedReader(Charsets.UTF_8).use { it.readLines() }
        return PredictionEngine().also { it.loadFromLines(words, bigrams) }
    }

    private fun loadWords(context: Context): List<String> =
        context.assets.open("dict/en_freq.tsv").bufferedReader(Charsets.UTF_8).use { reader ->
            reader.readLines().mapNotNull { line ->
                val word = line.substringBefore('\t')
                word.takeIf { it.length in 3..14 && it.all { ch -> ch in 'a'..'z' } }
            }
        }

    private fun deviceCenters(): List<NormalizedKeyCenter> {
        val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val xOffsets = listOf(0.055f, 0.097f, 0.199f)
        val yCoords = listOf(0.27f, 0.47f, 0.68f)
        return buildList {
            rows.forEachIndexed { rowIndex, row ->
                row.forEachIndexed { column, char ->
                    add(NormalizedKeyCenter(char, xOffsets[rowIndex] + column * 0.097f, yCoords[rowIndex]))
                }
            }
        }
    }

    private fun traceFor(
        word: String,
        centers: List<NormalizedKeyCenter>,
        density: Int = 8,
        jitter: Float = 0f,
        seed: Int = 42,
    ): List<SwipePoint> {
        val random = Random(seed + word.hashCode())
        val byChar = centers.associateBy { it.char }
        val waypoints = ArrayList<SwipePoint>()
        var previous: Char? = null
        for (char in word.lowercase()) {
            if (char == previous) continue
            val key = byChar.getValue(char)
            val xJitter = if (jitter == 0f) 0f else (random.nextFloat() * 2f - 1f) * jitter * 0.097f
            val yJitter = if (jitter == 0f) 0f else (random.nextFloat() * 2f - 1f) * jitter * 0.20f
            waypoints.add(SwipePoint(key.x + xJitter, key.y + yJitter))
            previous = char
        }
        return denseTrace(waypoints, density)
    }

    private fun denseTrace(waypoints: List<SwipePoint>, density: Int): List<SwipePoint> {
        if (waypoints.size < 2) return waypoints
        val points = ArrayList<SwipePoint>()
        for (index in 0 until waypoints.lastIndex) {
            val a = waypoints[index]
            val b = waypoints[index + 1]
            for (step in 0 until density) {
                val t = step / density.toFloat()
                points.add(SwipePoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }
        points.add(waypoints.last())
        return points
    }
}
