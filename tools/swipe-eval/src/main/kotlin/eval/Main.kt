package eval

import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** One decoder version under test. Implemented by the generated ev.<name>.Adapter classes. */
interface Dec {
    val name: String
    val vocab: Set<String>
    fun decode(pts: List<SwipePoint>, centers: List<NormalizedKeyCenter>, prev: String?): List<String>
}

@Serializable
private data class Pt(val x: Float = 0f, val y: Float = 0f)

@Serializable
private data class Rec(
    val word: String = "",
    val sentence: String = "",
    @SerialName("word_idx") val wordIdx: Int = -1,
    val data: List<Pt> = emptyList(),
    @SerialName("potentially_invalid_sentence") val invalid: Boolean = false,
)

@Serializable
private data class Key(val letter: String, val cx: Float, val cy: Float)

@Serializable
private data class Layout(val keys: List<Key>)

class Case(val target: String, val prev: String?, val points: List<SwipePoint>)

// The corpus is normalised to its own keyboard canvas (key pitch 0.1 wide, 1/3 tall). The app
// hands the decoder coordinates normalised to the whole Cornerstone keyboard (key pitch 0.097
// wide, 0.20 tall, top letter row at y = 0.27). Map both keys and touch points into the app's
// frame so a decoder that does not rescale by key pitch sees the proportions it sees on the phone.
private const val AX = 0.97f
private const val BX = 0.055f - 0.05f * AX
private const val AY = 0.60f
private const val BY = 0.27f - (1f / 6f) * AY

private val LEN_BUCKETS = listOf("1-2" to 1..2, "3" to 3..3, "4-5" to 4..5, "6-8" to 6..8, "9+" to 9..99)

private class Tally {
    var n = 0
    var top1 = 0
    var top3 = 0
    var empty = 0
    fun add(target: String, res: List<String>) {
        n++
        if (res.isEmpty()) empty++
        if (res.firstOrNull()?.lowercase() == target) top1++
        if (res.any { it.lowercase() == target }) top3++
    }
    fun pct(v: Int) = if (n == 0) 0.0 else 100.0 * v / n
}

fun main(args: Array<String>) {
    val opt = HashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val k = args[i]
        require(k.startsWith("--") && i + 1 < args.size) { "expected --key value, got $k" }
        opt[k.removePrefix("--")] = args[i + 1]
        i += 2
    }
    val file = File(opt["file"] ?: error("--file <corpus.jsonl> is required"))
    val layoutFile = File(opt["layout"] ?: error("--layout <qwerty.json> is required"))
    val versions = (opt["versions"] ?: "head,pre,cur").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val limit = opt["limit"]?.toInt() ?: Int.MAX_VALUE
    val threads = opt["threads"]?.toInt() ?: 12
    val useContext = (opt["context"] ?: "on") != "off"
    val timeN = opt["time"]?.toInt() ?: 1500
    val part = opt["part"] // "a" = even records, "b" = odd records, null = all
    // One-letter words are taps on the phone and never reach the swipe decoder.
    val minLen = opt["minlen"]?.toInt() ?: 2

    val json = Json { ignoreUnknownKeys = true; isLenient = true }
    val layout = json.decodeFromString(Layout.serializer(), layoutFile.readText())
    val centers = layout.keys.map { NormalizedKeyCenter(it.letter[0], it.cx * AX + BX, it.cy * AY + BY) }

    val alpha = Regex("[A-Za-z]+")
    val edge = Regex("^[^A-Za-z0-9']+|[^A-Za-z0-9']+$")
    var read = 0
    var bad = 0
    var skippedNonAlpha = 0
    var skippedInvalid = 0
    var skippedShort = 0
    var skippedOneLetter = 0
    val all = ArrayList<Case>()
    file.bufferedReader().useLines { lines ->
        for (line in lines) {
            if (line.isBlank()) continue
            read++
            val r = try {
                json.decodeFromString(Rec.serializer(), line)
            } catch (_: Exception) {
                bad++
                continue
            }
            if (part == "a" && read % 2 != 0) continue
            if (part == "b" && read % 2 != 1) continue
            if (r.invalid) { skippedInvalid++; continue }
            if (!alpha.matches(r.word)) { skippedNonAlpha++; continue }
            if (r.word.length < minLen) { skippedOneLetter++; continue }
            if (r.data.size < 2) { skippedShort++; continue }
            val prev = if (useContext && r.wordIdx > 0) {
                r.sentence.split(' ', '\t').filter { it.isNotEmpty() }.getOrNull(r.wordIdx - 1)
                    ?.replace(edge, "")?.lowercase()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            all.add(Case(r.word.lowercase(), prev, r.data.map { SwipePoint(it.x * AX + BX, it.y * AY + BY) }))
        }
    }
    val cases: List<Case> = if (all.size > limit) {
        val step = all.size.toDouble() / limit
        List(limit) { all[(it * step).toInt()] }
    } else {
        all
    }

    val decs = versions.map { Class.forName("ev.$it.Adapter").getDeclaredConstructor().newInstance() as Dec }
    val commonVocab = decs.map { it.vocab }.reduce { a, b -> a intersect b }
    val inCommon = BooleanArray(cases.size) { cases[it].target in commonVocab }

    val out = StringBuilder()
    out.appendLine("corpus=${file.name}${if (part != null) " part=$part" else ""} context=${if (useContext) "previous word" else "off"}")
    out.appendLine(
        "records=$read unparsable=$bad dropped: non-letter target=$skippedNonAlpha, flagged invalid=$skippedInvalid, " +
            "shorter than $minLen letters=$skippedOneLetter, under 2 points=$skippedShort -> graded=${cases.size}",
    )
    out.appendLine(
        "target in every version's dictionary: ${inCommon.count { it }} of ${cases.size} " +
            "(%.1f%%)".format(Locale.US, 100.0 * inCommon.count { it } / cases.size.coerceAtLeast(1)),
    )
    out.appendLine()
    out.appendLine(
        "%-6s | %-23s | %-31s | %s".format(
            Locale.US, "", "ALL graded swipes", "target IN dictionary", "in-dictionary first-pick by word length",
        ),
    )
    out.appendLine(
        "%-6s | %6s %6s %6s   | %6s %6s %6s %7s | %s | %s".format(
            Locale.US, "ver", "top1", "top3", "empty", "top1", "top3", "empty", "n",
            LEN_BUCKETS.joinToString(" ") { "%6s".format(it.first) }, "desktop ms p50/p95",
        ),
    )

    val results = HashMap<String, Array<List<String>>>()
    val summary = StringBuilder("{\"corpus\":\"${file.name}\",\"graded\":${cases.size},\"inDict\":${inCommon.count { it }},\"versions\":{")
    for ((vi, dec) in decs.withIndex()) {
        val res = arrayOfNulls<List<String>>(cases.size)
        val pool = Executors.newFixedThreadPool(threads)
        val chunk = 256
        val jobs = (cases.indices step chunk).map { s ->
            Callable {
                for (j in s until minOf(s + chunk, cases.size)) {
                    val c = cases[j]
                    res[j] = try {
                        dec.decode(c.points, centers, c.prev)
                    } catch (e: Throwable) {
                        listOf("<<CRASH ${e.javaClass.simpleName}>>")
                    }
                }
            }
        }
        pool.invokeAll(jobs).forEach { it.get() }
        pool.shutdown()
        @Suppress("UNCHECKED_CAST")
        val done = res as Array<List<String>>
        results[dec.name] = done

        val tAll = Tally()
        val tIn = Tally()
        val byLen = LEN_BUCKETS.map { Tally() }
        var crashes = 0
        for (j in cases.indices) {
            val c = cases[j]
            if (done[j].firstOrNull()?.startsWith("<<CRASH") == true) crashes++
            tAll.add(c.target, done[j])
            if (inCommon[j]) {
                tIn.add(c.target, done[j])
                val b = LEN_BUCKETS.indexOfFirst { c.target.length in it.second }
                if (b >= 0) byLen[b].add(c.target, done[j])
            }
        }

        // Latency: one thread, after warm-up, on an evenly spread sample.
        val sampleN = minOf(timeN, cases.size)
        val step = cases.size.toDouble() / sampleN.coerceAtLeast(1)
        val sample = List(sampleN) { cases[(it * step).toInt()] }
        repeat(2) { for (c in sample) dec.decode(c.points, centers, c.prev) }
        val times = DoubleArray(sampleN)
        for ((k, c) in sample.withIndex()) {
            val t0 = System.nanoTime()
            dec.decode(c.points, centers, c.prev)
            times[k] = (System.nanoTime() - t0) / 1e6
        }
        times.sort()
        val p50 = if (sampleN > 0) times[sampleN / 2] else 0.0
        val p95 = if (sampleN > 0) times[(0.95 * (sampleN - 1)).toInt()] else 0.0

        out.appendLine(
            "%-6s | %5.1f%% %5.1f%% %5.1f%%   | %5.1f%% %5.1f%% %5.1f%% %7d | %s | %.2f / %.2f%s".format(
                Locale.US, dec.name,
                tAll.pct(tAll.top1), tAll.pct(tAll.top3), tAll.pct(tAll.empty),
                tIn.pct(tIn.top1), tIn.pct(tIn.top3), tIn.pct(tIn.empty), tIn.n,
                byLen.joinToString(" ") { "%5.1f%%".format(Locale.US, it.pct(it.top1)) },
                p50, p95, if (crashes > 0) "  CRASHES=$crashes" else "",
            ),
        )
        if (vi > 0) summary.append(',')
        summary.append(
            "\"${dec.name}\":{\"allTop1\":%.3f,\"allTop3\":%.3f,\"allEmpty\":%.3f,\"inTop1\":%.3f,\"inTop3\":%.3f,\"inEmpty\":%.3f,\"p50ms\":%.3f,\"p95ms\":%.3f,\"crashes\":%d}".format(
                Locale.US, tAll.pct(tAll.top1), tAll.pct(tAll.top3), tAll.pct(tAll.empty),
                tIn.pct(tIn.top1), tIn.pct(tIn.top3), tIn.pct(tIn.empty), p50, p95, crashes,
            ),
        )
    }
    summary.append("}}")
    out.appendLine()
    out.appendLine("word-length n (in dictionary): " + LEN_BUCKETS.joinToString("  ") { b ->
        "${b.first}=${cases.indices.count { inCommon[it] && cases[it].target.length in b.second }}"
    })

    val text = out.toString()
    println(text)
    opt["out"]?.let { p ->
        File(p).apply { parentFile?.mkdirs() }.writeText(text)
        File("$p.json").writeText(summary.toString())
    }
    opt["dump"]?.let { p ->
        File(p).apply { parentFile?.mkdirs() }.bufferedWriter().use { w ->
            w.write("idx\ttarget\tprev\tinDict\tpoints\t" + decs.joinToString("\t") { it.name } + "\n")
            for (j in cases.indices) {
                val c = cases[j]
                w.write("$j\t${c.target}\t${c.prev ?: ""}\t${if (inCommon[j]) 1 else 0}\t${c.points.size}\t")
                w.write(decs.joinToString("\t") { d -> results.getValue(d.name)[j].joinToString("|") })
                w.write("\n")
            }
        }
    }
}
