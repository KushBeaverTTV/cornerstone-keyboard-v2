package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SwipeDecoder
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Deterministic accuracy/latency benchmark for the production swipe decoder.
 *
 * This is a measurement harness, not a claim about human typing. Ideal traces establish the
 * decoder ceiling; jittered traces and random non-word traces expose noise and false-positive
 * behavior. Run with:
 *   ./gradlew :app:testDebugUnitTest --tests com.cornerstone.keyboard.SwipeDecoderBenchmarkTest
 */
class SwipeDecoderBenchmarkTest {

    private data class BenchmarkCase(val target: String, val points: List<SwipePoint>, val previousWord: String? = null)
    private data class Metrics(
        val count: Int,
        val top1: Int,
        val top3: Int,
        val empty: Int,
        val latencyMs: List<Double>,
    ) {
        fun pct(value: Int) = 100.0 * value / count.coerceAtLeast(1)
        fun percentile(p: Double): Double {
            if (latencyMs.isEmpty()) return 0.0
            val sorted = latencyMs.sorted()
            return sorted[(p * (sorted.size - 1)).toInt().coerceIn(0, sorted.lastIndex)]
        }
    }

    @Test
    fun measureProductionDecoderAcrossRepresentativeTraceSets() {
        val engine = loadEngine()
        val centers = deviceCenters()
        val words = loadWords()
        val frequent = words.filter { it.length in 3..10 }.take(300)
        val lengthStratified = (3..12).flatMap { length -> words.filter { it.length == length }.take(25) }
        val repeated = words.filter { it.length in 3..12 && it.zipWithNext().any { (a, b) -> a == b } }.take(120)
        val longWords = words.filter { it.length in 9..14 }.take(120)
        val shortWords = words.filter { it.length in 3..4 }.take(120)
        val adjacent = words.filter { word ->
            word.length in 4..10 && word.zipWithNext().count { (a, b) -> keyDistance(a, b, centers) < 0.17f } >=
                (word.length - 1) / 2
        }.take(120)

        // Warm up dictionary buckets, decoder branches and JIT before recording latency.
        repeat(12) {
            for (word in frequent.take(30)) {
                SwipeDecoder.decode(traceFor(word, centers), centers, engine)
            }
        }

        val report = StringBuilder()
        report.appendLine("Cornerstone production SwipeDecoder benchmark")
        report.appendLine("Dictionary: ${words.size} lowercase alphabetic words; geometry: device-like normalized QWERTY")
        report.appendLine("Traces are synthetic and deterministic; latencies are host JVM measurements, not phone measurements.")
        report.appendLine("")

        fun run(label: String, cases: List<BenchmarkCase>, previousWord: String? = null) {
            val metrics = measure(cases, centers, engine, previousWord)
            report.appendLine(
                "%-34s n=%3d top1=%5.1f%% top3=%5.1f%% empty=%5.1f%% p50=%6.2fms p95=%7.2fms max=%7.2fms".format(
                    Locale.US, label, metrics.count, metrics.pct(metrics.top1), metrics.pct(metrics.top3),
                    metrics.pct(metrics.empty), metrics.percentile(0.50), metrics.percentile(0.95),
                    metrics.latencyMs.maxOrNull() ?: 0.0,
                ),
            )
        }

        run("frequent ideal", frequent.map { BenchmarkCase(it, traceFor(it, centers)) })
        run("length-stratified ideal", lengthStratified.map { BenchmarkCase(it, traceFor(it, centers)) })
        run("short (3-4) ideal", shortWords.map { BenchmarkCase(it, traceFor(it, centers)) })
        run("long (9-14) ideal", longWords.map { BenchmarkCase(it, traceFor(it, centers)) })
        run("adjacent repeats ideal", repeated.map { BenchmarkCase(it, traceFor(it, centers)) })
        run("adjacent-key heavy ideal", adjacent.map { BenchmarkCase(it, traceFor(it, centers)) })

        for (density in listOf(1, 2, 4, 8, 16)) {
            run(
                "sampling density=$density",
                lengthStratified.map { BenchmarkCase(it, traceFor(it, centers, density = density)) },
            )
        }

        for (jitter in listOf(0.10f, 0.20f, 0.30f, 0.40f)) {
            run(
                "frequent jitter=${jitter * 100}%",
                frequent.mapIndexed { index, word ->
                    BenchmarkCase(word, traceFor(word, centers, jitter = jitter, seed = 9_000 + index))
                },
            )
        }

        for (length in 3..12) {
            val subset = words.filter { it.length == length }.take(40)
            if (subset.isNotEmpty()) {
                run("length=$length ideal", subset.map { BenchmarkCase(it, traceFor(it, centers)) })
            }
        }

        val contextPairs = listOf(
            "thank" to "you", "good" to "morning", "how" to "are", "see" to "you",
            "i" to "love", "what" to "are", "can" to "you", "the" to "keyboard",
            "have" to "a", "in" to "the", "on" to "the", "for" to "the",
        )
        run("context without previous word", contextPairs.map { (_, target) -> BenchmarkCase(target, traceFor(target, centers)) })
        val contextualMetrics = measure(
            contextPairs.map { (previous, target) -> BenchmarkCase(target, traceFor(target, centers), previous) },
            centers,
            engine,
        )
        report.appendLine(
            "%-34s n=%3d top1=%5.1f%% top3=%5.1f%% empty=%5.1f%%".format(
                Locale.US, "context with previous word", contextualMetrics.count,
                contextualMetrics.pct(contextualMetrics.top1), contextualMetrics.pct(contextualMetrics.top3),
                contextualMetrics.pct(contextualMetrics.empty),
            ),
        )

        val random = Random(77_123)
        val randomTraces = List(300) { index ->
            val waypointCount = random.nextInt(2, 8)
            val waypoints = List(waypointCount) {
                val key = centers[random.nextInt(centers.size)]
                SwipePoint(key.x, key.y)
            }
            BenchmarkCase("random-$index", denseTrace(waypoints, density = 5))
        }
        val falseMetrics = measure(randomTraces, centers, engine)
        report.appendLine(
            "%-34s n=%3d any-result=%5.1f%% empty=%5.1f%% p95=%6.2fms".format(
                Locale.US, "random center walk (upper bound)", falseMetrics.count,
                falseMetrics.pct(falseMetrics.count - falseMetrics.empty), falseMetrics.pct(falseMetrics.empty),
                falseMetrics.percentile(0.95),
            ),
        )

        val straightRandom = List(300) { index ->
            val a = centers[random.nextInt(centers.size)]
            val b = centers[random.nextInt(centers.size)]
            BenchmarkCase("straight-$index", denseTrace(listOf(SwipePoint(a.x, a.y), SwipePoint(b.x, b.y)), density = 8))
        }
        val straightMetrics = measure(straightRandom, centers, engine)
        report.appendLine(
            "%-34s n=%3d any-result=%5.1f%% empty=%5.1f%% p95=%6.2fms".format(
                Locale.US, "random center straight (upper bound)", straightMetrics.count,
                straightMetrics.pct(straightMetrics.count - straightMetrics.empty), straightMetrics.pct(straightMetrics.empty),
                straightMetrics.percentile(0.95),
            ),
        )

        fun noisyPoint(): SwipePoint {
            val key = centers[random.nextInt(centers.size)]
            return SwipePoint(
                key.x + (random.nextFloat() * 2f - 1f) * 0.024f,
                key.y + (random.nextFloat() * 2f - 1f) * 0.048f,
            )
        }
        val noisyRandomTraces = List(300) { index ->
            val waypoints = List(random.nextInt(2, 8)) { noisyPoint() }
            BenchmarkCase("noisy-random-$index", denseTrace(waypoints, density = 5))
        }
        val noisyStraightRandom = List(300) { index ->
            BenchmarkCase(
                "noisy-straight-$index",
                denseTrace(listOf(noisyPoint(), noisyPoint()), density = 8),
            )
        }
        for ((label, cases) in listOf("noisy random walk" to noisyRandomTraces, "noisy random straight" to noisyStraightRandom)) {
            val metrics = measure(cases, centers, engine)
            report.appendLine(
                "%-34s n=%3d any-result=%5.1f%% empty=%5.1f%% p95=%6.2fms".format(
                    Locale.US, label, metrics.count, metrics.pct(metrics.count - metrics.empty),
                    metrics.pct(metrics.empty), metrics.percentile(0.95),
                ),
            )
        }

        report.appendLine("")
        report.appendLine("Confidence sweep (geometric cost in key-spacing units):")
        fun jittered(jitter: Float) = frequent.mapIndexed { index, word ->
            BenchmarkCase(word, traceFor(word, centers, jitter = jitter, seed = 9_000 + index))
        }
        val sweepDatasets = listOf(
            "ideal" to frequent.map { BenchmarkCase(it, traceFor(it, centers)) },
            "jitter20" to jittered(0.20f),
            "jitter30" to jittered(0.30f),
            "jitter40" to jittered(0.40f),
            "long-ideal" to longWords.map { BenchmarkCase(it, traceFor(it, centers)) },
            "noisy-walk" to noisyRandomTraces,
            "noisy-straight" to noisyStraightRandom,
        ).map { (label, cases) ->
            label to cases.map { case ->
                case.target to SwipeDecoder.decodeMatches(case.points, centers, engine, maxResults = Int.MAX_VALUE)
            }
        }
        report.appendLine("threshold | " + sweepDatasets.joinToString(" | ") { it.first })
        for (threshold in listOf(0.40, 0.60, 0.70, 0.80, 0.90)) {
            val cells = sweepDatasets.map { (label, cases) ->
                var top1 = 0
                var top3 = 0
                var any = 0
                for ((target, matches) in cases) {
                    val accepted = matches.filter { it.geometricCost <= threshold }.take(3)
                    if (accepted.isNotEmpty()) any++
                    if (accepted.firstOrNull()?.word?.equals(target, ignoreCase = true) == true) top1++
                    if (accepted.any { it.word.equals(target, ignoreCase = true) }) top3++
                }
                if (label.startsWith("noisy")) {
                    "any=${percent(any, cases.size)}"
                } else {
                    "top1=${percent(top1, cases.size)}/top3=${percent(top3, cases.size)}"
                }
            }
            report.appendLine("%.2f | %s".format(Locale.US, threshold, cells.joinToString(" | ")))
        }

        report.appendLine("")
        report.appendLine("Failure examples (frequent, 20% jitter):")
        frequent.take(80).forEachIndexed { index, word ->
            val points = traceFor(word, centers, jitter = 0.20f, seed = 9_000 + index)
            val decoded = SwipeDecoder.decode(points, centers, engine)
            if (decoded.firstOrNull() != word) {
                report.appendLine("  $word -> $decoded")
            }
        }

        report.appendLine("")
        report.appendLine("Long ideal failures (target -> decoded; unique key waypoints):")
        longWords.forEach { word ->
            val decoded = SwipeDecoder.decode(traceFor(word, centers), centers, engine)
            if (decoded.firstOrNull() != word) {
                val uniqueWaypoints = word.zipWithNext().count { (a, b) -> a != b } + 1
                report.appendLine("  $word -> $decoded; waypoints=$uniqueWaypoints")
            }
        }

        val reportText = report.toString()
        println(reportText)
        val reportFile = if (File("src/main/assets/dict/en_freq.tsv").isFile) {
            File("build/reports/swipe-decoder-benchmark.txt")
        } else {
            File("app/build/reports/swipe-decoder-benchmark.txt")
        }
        reportFile.parentFile?.mkdirs()
        reportFile.writeText(reportText)
        assertTrue("Benchmark must execute real decodes", falseMetrics.count == 300 && straightMetrics.count == 300)
    }

    private fun percent(value: Int, count: Int): String =
        "%.1f%%".format(Locale.US, 100.0 * value / count.coerceAtLeast(1))

    private fun measure(
        cases: List<BenchmarkCase>,
        centers: List<NormalizedKeyCenter>,
        engine: PredictionEngine,
        previousWord: String? = null,
    ): Metrics {
        var top1 = 0
        var top3 = 0
        var empty = 0
        val latencies = ArrayList<Double>(cases.size)
        for (case in cases) {
            val started = System.nanoTime()
            val decoded = SwipeDecoder.decode(case.points, centers, engine, previousWord = case.previousWord ?: previousWord)
            latencies.add((System.nanoTime() - started) / 1_000_000.0)
            if (decoded.isEmpty()) empty++
            if (decoded.firstOrNull()?.equals(case.target, ignoreCase = true) == true) top1++
            if (decoded.any { it.equals(case.target, ignoreCase = true) }) top3++
        }
        return Metrics(cases.size, top1, top3, empty, latencies)
    }

    private fun loadEngine(): PredictionEngine {
        val engine = PredictionEngine()
        val wordFile = listOf(File("src/main/assets/dict/en_freq.tsv"), File("app/src/main/assets/dict/en_freq.tsv")).first { it.isFile }
        val bigramFile = listOf(File("src/main/assets/dict/en_bigrams.tsv"), File("app/src/main/assets/dict/en_bigrams.tsv")).first { it.isFile }
        engine.loadFromLines(wordFile.readLines(), bigramFile.readLines())
        return engine
    }

    private fun loadWords(): List<String> {
        val wordFile = listOf(File("src/main/assets/dict/en_freq.tsv"), File("app/src/main/assets/dict/en_freq.tsv")).first { it.isFile }
        return wordFile.readLines().mapNotNull { line ->
            val word = line.substringBefore('\t')
            word.takeIf { it.length in 3..14 && it.all { ch -> ch in 'a'..'z' } }
        }
    }

    private fun deviceCenters(): List<NormalizedKeyCenter> {
        val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val xOffsets = listOf(0.055f, 0.097f, 0.199f)
        val yCoords = listOf(0.27f, 0.47f, 0.68f)
        val steps = listOf(0.097f, 0.097f, 0.097f)
        return buildList {
            rows.forEachIndexed { rowIndex, row ->
                row.forEachIndexed { column, char ->
                    add(NormalizedKeyCenter(char, xOffsets[rowIndex] + column * steps[rowIndex], yCoords[rowIndex]))
                }
            }
        }
    }

    private fun keyDistance(a: Char, b: Char, centers: List<NormalizedKeyCenter>): Float {
        val first = centers.first { it.char == a }
        val second = centers.first { it.char == b }
        return hypot((first.x - second.x).toDouble(), (first.y - second.y).toDouble()).toFloat()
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
            val key = byChar[char] ?: continue
            val xJitter = if (jitter == 0f) 0f else (random.nextFloat() * 2f - 1f) * jitter * 0.097f
            val yJitter = if (jitter == 0f) 0f else (random.nextFloat() * 2f - 1f) * jitter * 0.20f
            waypoints.add(SwipePoint((key.x + xJitter).coerceIn(0f, 1f), (key.y + yJitter).coerceIn(0f, 1f)))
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
