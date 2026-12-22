package com.cornerstone.keyboard

import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SwipeDecoder
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Realistic human-like swipe benchmark: curved rounded corners, fast 3-point flicks,
 * short 2-letter adjacent swipes, one-handed lazy shifted/shrunk glides, overshoot,
 * double-letter loops, Kush-like vertical thumb bias (+0.12 row height), and anagrams.
 */
class HumanSwipeBenchmarkTest {

    private data class Case(val target: String, val points: List<SwipePoint>, val prev: String? = null)

    @Test
    fun benchmarkHumanStyleSwipes() {
        val engine = loadEngine()
        val centers = deviceCenters()
        val byChar = centers.associateBy { it.char }

        val dailyWords = listOf(
            "the", "you", "that", "this", "with", "from", "have", "what", "when", "where",
            "just", "like", "know", "about", "going", "think", "right", "really", "should", "would",
            "could", "because", "people", "something", "everything", "nothing", "anything", "maybe",
            "probably", "definitely", "tomorrow", "yesterday", "morning", "tonight", "keyboard",
            "phone", "message", "typing", "swiping", "autocorrect", "broken", "garbage", "overhaul",
            "fucking", "shit", "damn", "sorry", "happy", "pretty", "better", "little", "matter",
            "hello", "world", "great", "good", "look", "need", "keep", "free", "feel", "will",
            "still", "well", "call", "tell", "cool", "soon", "week", "room", "door", "food",
            "coffee", "different", "getting", "running", "working", "talking", "taking", "actually",
            "completely", "immediately", "literally", "seriously", "cornerstone", "android", "discord",
        ).filter { it.all { ch -> ch in 'a'..'z' } }

        val twoLetter = listOf(
            "hi", "in", "it", "to", "on", "of", "is", "as", "at", "an",
            "he", "we", "me", "be", "do", "go", "up", "my", "by", "so",
            "no", "ok", "oh", "am", "us", "or", "if",
        )

        val anagramPairs = listOf(
            "from", "form", "was", "saw", "eat", "tea", "top", "pot",
            "on", "no", "spot", "stop", "flow", "wolf", "now", "won",
        )

        // 1. Curved rounded corners (human thumbs round corners instead of sharp polygonal spikes)
        val curved = dailyWords.mapIndexed { idx, w ->
            Case(w, curvedTrace(w, byChar, roundness = 0.42f, jitter = 0.16f, seed = 100 + idx))
        }
        // 2. Overshot start & end (+0.45 key widths past endpoints)
        val overshot = dailyWords.mapIndexed { idx, w ->
            Case(w, overshotTrace(w, byChar, overshoot = 0.45f, jitter = 0.18f, seed = 200 + idx))
        }
        // 3. Lazy shrunk (0.82x) + shifted (+0.32 key widths right, +0.12 row height low)
        val lazyThumb = dailyWords.mapIndexed { idx, w ->
            Case(w, transformedTrace(w, byChar, scale = 0.82f, shiftX = 0.30f, shiftY = 0.10f, jitter = 0.12f, seed = 300 + idx))
        }
        // 4. Kush's measured Razr thumb bias (+0.04 X, +0.12 Y key heights low)
        val lowThumb = dailyWords.mapIndexed { idx, w ->
            Case(w, transformedTrace(w, byChar, scale = 1.0f, shiftX = 0.04f, shiftY = 0.12f, jitter = 0.18f, seed = 400 + idx))
        }
        // 5. Fast 2-letter adjacent/short flicks (only 3 total touch points!)
        val fastTwo = twoLetter.mapIndexed { idx, w ->
            Case(w, fastFlick(w, byChar, points = 3, jitter = 0.10f, seed = 500 + idx))
        }
        // 6. Fast 3-letter words with only 3-4 points
        val fastShort = listOf("the", "and", "you", "for", "not", "but", "are", "was", "all", "can", "had", "her", "one", "our", "out", "day", "get", "has", "him", "his", "how", "now", "old", "see", "two", "way", "who", "got", "let", "put", "say", "she", "too", "use")
            .mapIndexed { idx, w -> Case(w, fastFlick(w, byChar, points = 4, jitter = 0.08f, seed = 600 + idx)) }
        // 7. Double-letter loop/wobble words
        val doubles = listOf("hello", "good", "look", "need", "keep", "free", "feel", "will", "still", "well", "call", "tell", "cool", "soon", "week", "room", "door", "food", "coffee", "better", "little", "sorry", "happy", "pretty", "really", "tomorrow", "different", "getting", "running")
            .mapIndexed { idx, w -> Case(w, loopedDoubleTrace(w, byChar, jitter = 0.15f, seed = 700 + idx)) }
        // 8. Anagrams must respect swipe direction/order
        val anagrams = anagramPairs.map { w -> Case(w, curvedTrace(w, byChar, roundness = 0.25f, jitter = 0.05f, seed = 800)) }
        // 9. Context-sensitive bigrams
        val contextCases = listOf(
            Case("you", curvedTrace("you", byChar, 0.35f, 0.15f, 901), prev = "thank"),
            Case("for", curvedTrace("for", byChar, 0.35f, 0.18f, 902), prev = "thanks"),
            Case("too", curvedTrace("too", byChar, 0.30f, 0.10f, 903), prev = "me"),
            Case("to", curvedTrace("to", byChar, 0.30f, 0.10f, 904), prev = "want"),
            Case("the", curvedTrace("the", byChar, 0.35f, 0.18f, 905), prev = "in"),
            Case("about", curvedTrace("about", byChar, 0.35f, 0.18f, 906), prev = "talking"),
        )

        val report = StringBuilder()
        report.appendLine("Cornerstone HUMAN-STYLE SwipeDecoder benchmark")
        val allResults = mutableMapOf<String, Triple<Double, Double, Double>>()
        for ((name, cases) in listOf(
            "curved rounded corners" to curved,
            "overshot endpoints" to overshot,
            "lazy shrunk+shifted thumb" to lazyThumb,
            "low thumb bias (Razr)" to lowThumb,
            "fast 2-letter flicks (3 pts)" to fastTwo,
            "fast 3-letter flicks (4 pts)" to fastShort,
            "double-letter loop/wobble" to doubles,
            "anagrams (order check)" to anagrams,
            "context bigrams" to contextCases,
        )) {
            var top1 = 0
            var top3 = 0
            var empty = 0
            val misses = mutableListOf<String>()
            val times = mutableListOf<Double>()
            for (c in cases) {
                val t0 = System.nanoTime()
                val res = SwipeDecoder.decode(c.points, centers, engine, maxResults = 3, previousWord = c.prev)
                times.add((System.nanoTime() - t0) / 1_000_000.0)
                if (res.isEmpty()) empty++
                if (res.firstOrNull()?.equals(c.target, true) == true) top1++
                if (res.any { it.equals(c.target, true) }) top3++
                else if (misses.size < 6) misses.add("${c.target}->${res}")
            }
            val p1 = 100.0 * top1 / cases.size
            val p3 = 100.0 * top3 / cases.size
            val pe = 100.0 * empty / cases.size
            val p50 = times.sorted()[times.size / 2]
            val p95 = times.sorted()[(0.95 * (times.size - 1)).toInt()]
            allResults[name] = Triple(p1, p3, pe)
            report.appendLine(
                "%-30s n=%2d top1=%5.1f%% top3=%5.1f%% empty=%4.1f%% p50=%5.2fms p95=%5.2fms".format(
                    Locale.US, name, cases.size, p1, p3, pe, p50, p95,
                ),
            )
            if (misses.isNotEmpty()) {
                report.appendLine("   top3 misses: ${misses.joinToString(", ")}")
            }
        }
        val text = report.toString()
        println(text)
        val out = if (File("src/main/assets/dict/en_freq.tsv").isFile) {
            File("build/reports/human-swipe-benchmark.txt")
        } else {
            File("app/build/reports/human-swipe-benchmark.txt")
        }
        out.parentFile?.mkdirs()
        out.writeText(text)

        assertTrue("Curved top3 should be >= 85%, got ${allResults["curved rounded corners"]}", allResults.getValue("curved rounded corners").second >= 85.0)
        assertTrue("Fast 2-letter top3 should be >= 85%, got ${allResults["fast 2-letter flicks (3 pts)"]}", allResults.getValue("fast 2-letter flicks (3 pts)").second >= 85.0)
        assertTrue("Low thumb bias top3 should be >= 85%, got ${allResults["low thumb bias (Razr)"]}", allResults.getValue("low thumb bias (Razr)").second >= 85.0)
        assertTrue("Anagrams top1 should be >= 80%, got ${allResults["anagrams (order check)"]}", allResults.getValue("anagrams (order check)").first >= 80.0)
    }

    private fun loadEngine(): PredictionEngine {
        val wordFile = listOf(File("src/main/assets/dict/en_freq.tsv"), File("app/src/main/assets/dict/en_freq.tsv")).first { it.isFile }
        val bigramFile = listOf(File("src/main/assets/dict/en_bigrams.tsv"), File("app/src/main/assets/dict/en_bigrams.tsv")).first { it.isFile }
        return PredictionEngine().also { it.loadFromLines(wordFile.readLines(), bigramFile.readLines()) }
    }

    private fun deviceCenters(): List<NormalizedKeyCenter> = buildList {
        val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val xOffsets = listOf(0.055f, 0.097f, 0.199f)
        val yCoords = listOf(0.27f, 0.47f, 0.68f)
        rows.forEachIndexed { r, row ->
            row.forEachIndexed { c, ch ->
                add(NormalizedKeyCenter(ch, xOffsets[r] + c * 0.097f, yCoords[r]))
            }
        }
    }

    private fun dedupWaypoints(word: String, byChar: Map<Char, NormalizedKeyCenter>): List<SwipePoint> {
        val out = ArrayList<SwipePoint>()
        var prev: Char? = null
        for (ch in word.lowercase()) {
            if (ch == prev) continue
            val kc = byChar[ch] ?: continue
            out.add(SwipePoint(kc.x, kc.y))
            prev = ch
        }
        return out
    }

    private fun curvedTrace(word: String, byChar: Map<Char, NormalizedKeyCenter>, roundness: Float, jitter: Float, seed: Int): List<SwipePoint> {
        val rng = Random(seed)
        val raw = dedupWaypoints(word, byChar).map {
            SwipePoint(
                it.x + (rng.nextFloat() * 2f - 1f) * jitter * 0.097f,
                it.y + (rng.nextFloat() * 2f - 1f) * jitter * 0.20f,
            )
        }
        if (raw.size <= 2) return lerpList(raw, 6)
        // Chaikin corner cutting rounds interior waypoints like a real human thumb glide
        var pts = raw
        val passes = if (roundness > 0.35f) 2 else 1
        repeat(passes) {
            val next = ArrayList<SwipePoint>()
            next.add(pts.first())
            val r = roundness * 0.5f
            for (i in 0 until pts.lastIndex) {
                val a = pts[i]
                val b = pts[i + 1]
                next.add(SwipePoint(a.x + (b.x - a.x) * r, a.y + (b.y - a.y) * r))
                next.add(SwipePoint(a.x + (b.x - a.x) * (1f - r), a.y + (b.y - a.y) * (1f - r)))
            }
            next.add(pts.last())
            pts = next
        }
        return lerpList(pts, 3)
    }

    private fun overshotTrace(word: String, byChar: Map<Char, NormalizedKeyCenter>, overshoot: Float, jitter: Float, seed: Int): List<SwipePoint> {
        val base = curvedTrace(word, byChar, roundness = 0.30f, jitter = jitter, seed = seed).toMutableList()
        if (base.size >= 2) {
            val a = base[0]
            val b = base[1]
            val dx0 = b.x - a.x
            val dy0 = b.y - a.y
            val len0 = kotlin.math.hypot(dx0, dy0).coerceAtLeast(1e-4f)
            base.add(0, SwipePoint(a.x - dx0 / len0 * overshoot * 0.097f, a.y - dy0 / len0 * overshoot * 0.14f))
            val c = base[base.lastIndex - 1]
            val d = base.last()
            val dx1 = d.x - c.x
            val dy1 = d.y - c.y
            val len1 = kotlin.math.hypot(dx1, dy1).coerceAtLeast(1e-4f)
            base.add(SwipePoint(d.x + dx1 / len1 * overshoot * 0.097f, d.y + dy1 / len1 * overshoot * 0.14f))
        }
        return base
    }

    private fun transformedTrace(
        word: String,
        byChar: Map<Char, NormalizedKeyCenter>,
        scale: Float,
        shiftX: Float,
        shiftY: Float,
        jitter: Float,
        seed: Int,
    ): List<SwipePoint> {
        val base = curvedTrace(word, byChar, roundness = 0.30f, jitter = jitter, seed = seed)
        val cx = base.map { it.x }.average().toFloat()
        val cy = base.map { it.y }.average().toFloat()
        return base.map {
            SwipePoint(
                cx + (it.x - cx) * scale + shiftX * 0.097f,
                cy + (it.y - cy) * scale + shiftY * 0.20f,
            )
        }
    }

    private fun fastFlick(word: String, byChar: Map<Char, NormalizedKeyCenter>, points: Int, jitter: Float, seed: Int): List<SwipePoint> {
        val rng = Random(seed)
        val raw = dedupWaypoints(word, byChar).map {
            SwipePoint(
                it.x + (rng.nextFloat() * 2f - 1f) * jitter * 0.097f,
                it.y + (rng.nextFloat() * 2f - 1f) * jitter * 0.20f,
            )
        }
        return SwipeDecoder.resamplePolyline(raw, points)
    }

    private fun loopedDoubleTrace(word: String, byChar: Map<Char, NormalizedKeyCenter>, jitter: Float, seed: Int): List<SwipePoint> {
        val rng = Random(seed)
        val pts = ArrayList<SwipePoint>()
        var prev: Char? = null
        for (ch in word.lowercase()) {
            val kc = byChar[ch] ?: continue
            val jx = (rng.nextFloat() * 2f - 1f) * jitter * 0.097f
            val jy = (rng.nextFloat() * 2f - 1f) * jitter * 0.20f
            if (ch == prev) {
                // Small loop around the double letter key
                for (step in 0..4) {
                    val ang = step * (2.0 * PI / 4.0)
                    pts.add(SwipePoint(kc.x + jx + (cos(ang) * 0.025).toFloat(), kc.y + jy + (sin(ang) * 0.045).toFloat()))
                }
            } else {
                pts.add(SwipePoint(kc.x + jx, kc.y + jy))
            }
            prev = ch
        }
        return lerpList(pts, 3)
    }

    private fun lerpList(pts: List<SwipePoint>, density: Int): List<SwipePoint> {
        if (pts.size < 2) return pts
        val out = ArrayList<SwipePoint>()
        for (i in 0 until pts.lastIndex) {
            val a = pts[i]
            val b = pts[i + 1]
            for (s in 0 until density) {
                val t = s / density.toFloat()
                out.add(SwipePoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }
        out.add(pts.last())
        return out
    }
}
