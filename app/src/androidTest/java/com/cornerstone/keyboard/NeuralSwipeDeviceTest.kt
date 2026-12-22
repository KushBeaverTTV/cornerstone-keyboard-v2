package com.cornerstone.keyboard

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cornerstone.keyboard.ime.NeuralSwipeEngine
import com.cornerstone.keyboard.predict.NeuralSwipeCore
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * Real on-device ARM64 ExecuTorch verification and held-out human-swipe benchmark on the phone.
 */
@RunWith(AndroidJUnit4::class)
class NeuralSwipeDeviceTest {

    private fun canonicalFutoCenters(): List<NormalizedKeyCenter> {
        val out = ArrayList<NormalizedKeyCenter>(26)
        "qwertyuiop".forEachIndexed { i, c -> out.add(NormalizedKeyCenter(c, (i + 0.5f) / 10f, 1f / 6f)) }
        "asdfghjkl".forEachIndexed { i, c -> out.add(NormalizedKeyCenter(c, (i + 1.0f) / 10f, 3f / 6f)) }
        "zxcvbnm".forEachIndexed { i, c -> out.add(NormalizedKeyCenter(c, (i + 2.0f) / 10f, 5f / 6f)) }
        return out
    }

    @Test
    fun neuralEngineInitializesAndDecodesRealComputerSwipe() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dict = PredictionEngine().also { it.loadFromAssets(ctx) }
        val engine = NeuralSwipeEngine(ctx)
        try {
            val ok = engine.initBlocking()
            assertTrue("NeuralSwipeEngine init failed: ${engine.loadError}", ok)
            assertNull("Unexpected loadError", engine.loadError)
            assertTrue("Expected magic_macaw decoder loaded", engine.hasDecoder)
            assertTrue("Expected chosen_planarian context LM loaded", engine.hasContextLm)
            engine.warmTrie(dict)

            // Real human swipe for "computer" from FUTO Swipe model card
            val px = floatArrayOf(
                0.4141f, 0.4478f, 0.5f, 0.5741f, 0.6599f, 0.7256f, 0.7744f, 0.8098f, 0.8485f, 0.867f,
                0.8737f, 0.8653f, 0.8418f, 0.8182f, 0.8098f, 0.7963f, 0.7946f, 0.8081f, 0.8418f, 0.8704f,
                0.9057f, 0.9259f, 0.9545f, 0.9697f, 0.968f, 0.9529f, 0.9141f, 0.8468f, 0.7811f, 0.7273f,
                0.6869f, 0.6616f, 0.6582f, 0.6431f, 0.6061f, 0.5572f, 0.5067f, 0.4663f, 0.4495f, 0.4461f,
                0.4411f, 0.4192f, 0.3872f, 0.362f, 0.3283f, 0.2795f, 0.2391f, 0.2323f, 0.2407f, 0.2593f,
                0.2879f, 0.3249f, 0.3468f, 0.3569f,
            )
            val py = floatArrayOf(
                0.8991f, 0.858f, 0.7876f, 0.6702f, 0.5352f, 0.4237f, 0.3357f, 0.2653f, 0.1655f, 0.142f,
                0.142f, 0.2183f, 0.3709f, 0.588f, 0.7347f, 0.8462f, 0.8697f, 0.811f, 0.6115f, 0.4707f,
                0.3122f, 0.2066f, 0.1303f, 0.1068f, 0.1068f, 0.1068f, 0.1185f, 0.1596f, 0.1772f, 0.1772f,
                0.1772f, 0.189f, 0.189f, 0.189f, 0.1831f, 0.189f, 0.189f, 0.189f, 0.189f, 0.189f,
                0.1831f, 0.1831f, 0.1831f, 0.1831f, 0.1831f, 0.1948f, 0.189f, 0.1948f, 0.189f, 0.189f,
                0.189f, 0.1831f, 0.1831f, 0.1831f,
            )
            val pt = longArrayOf(
                0, 100, 149, 197, 246, 297, 348, 399, 449, 498, 548, 598, 648, 698, 749, 799,
                849, 949, 999, 1047, 1100, 1152, 1197, 1248, 1314, 1364, 1414, 1465, 1515, 1565,
                1614, 1666, 1715, 1851, 1898, 1951, 1998, 2049, 2097, 2165, 2231, 2279, 2331,
                2382, 2431, 2481, 2532, 2584, 2649, 2700, 2751, 2798, 2848, 2899,
            )
            val pts = List(px.size) { i -> SwipePoint(px[i], py[i], pt[i]) }
            val centers = canonicalFutoCenters()

            val decoded = engine.decode(
                rawPoints = pts,
                keyCenters = centers,
                dictionary = dict,
                contextWords = listOf("on", "my"),
            )
            assertTrue("Expected non-empty decode", !decoded.isNullOrEmpty())
            assertEquals("computer", decoded!!.first().lowercase())

            val preview = engine.preview(pts, centers, dict)
            assertEquals("computer", preview?.lowercase())
        } finally {
            engine.close()
        }
    }

    /**
     * If `files/device_real_swipes.tsv` has been staged on-device by QA, benchmark the real
     * Android Kotlin + ExecuTorch ARM64 stack on held-out human swipes and write exact accuracy
     * and latency percentiles to `files/neural-device-benchmark.txt`.
     *
     * Format per line: `target\tctx_space_sep\tx0,y0,t0;x1,y1,t1;...` (in canonical [0,1] coords).
     */
    @Test
    fun benchmarkOnDeviceRealSwipesIfStaged() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val staged = File(ctx.filesDir, "device_real_swipes.tsv")
        if (!staged.isFile) return

        val dict = PredictionEngine().also { it.loadFromAssets(ctx) }
        val engine = NeuralSwipeEngine(ctx)
        try {
            assertTrue("Neural init failed: ${engine.loadError}", engine.initBlocking())
            engine.warmTrie(dict)
            // Map the corpus's canonical 3-row frame into Cornerstone's real 4-row keyboard frame
            // (key pitch 0.097 wide, rows at y=0.27/0.47/0.67) so the affine normalization in
            // NeuralSwipeCore.prepareInput is exercised exactly as it is on the live keyboard.
            fun ax(x: Float) = x * 0.97f + 0.0065f
            fun ay(y: Float) = y * 0.6f + 0.17f
            val centers = canonicalFutoCenters().map { NormalizedKeyCenter(it.char, ax(it.x), ay(it.y)) }

            // Stream the staged file one swipe at a time: the corpus is tens of MB and this test
            // runs inside the app process next to the live IME (256 MB heap), so materializing
            // every line and point list at once runs the process out of memory.
            data class Sample(val target: String, val ctxWords: List<String>, val pts: List<SwipePoint>)
            fun parse(line: String): Sample? {
                if (line.isBlank()) return null
                val parts = line.split('\t')
                if (parts.size < 3) return null
                val target = parts[0].trim().lowercase()
                val ctxWords = parts[1].trim().split(' ').filter { it.isNotEmpty() }
                val pts = parts[2].split(';').mapNotNull { tok ->
                    val c = tok.split(',')
                    if (c.size < 3) null else SwipePoint(ax(c[0].toFloat()), ay(c[1].toFloat()), c[2].toLong())
                }
                return if (pts.size < 2) null else Sample(target, ctxWords, pts)
            }

            // Warmup 20 runs
            staged.bufferedReader().useLines { seq ->
                seq.mapNotNull(::parse).take(20).forEach { s -> engine.decode(s.pts, centers, dict, s.ctxWords) }
            }

            var top1 = 0
            var top3 = 0
            var empty = 0
            var inDictN = 0
            var inTop1 = 0
            var inTop3 = 0
            var latencies = DoubleArray(65_536)
            var n = 0

            val vocab = dict.snapshotSwipeLexicon().map { it.first.lowercase() }.toHashSet()
            staged.bufferedReader().useLines { seq ->
                for (s in seq.mapNotNull(::parse)) {
                    val t0 = System.nanoTime()
                    val res = engine.decode(s.pts, centers, dict, s.ctxWords) ?: emptyList()
                    if (n == latencies.size) latencies = latencies.copyOf(n * 2)
                    latencies[n++] = (System.nanoTime() - t0) / 1e6

                    val low = res.map { it.lowercase() }
                    if (low.isEmpty()) empty++
                    val hit1 = low.firstOrNull() == s.target
                    val hit3 = s.target in low
                    if (hit1) top1++
                    if (hit3) top3++
                    if (s.target in vocab) {
                        inDictN++
                        if (hit1) inTop1++
                        if (hit3) inTop3++
                    }
                }
            }
            assertTrue("Staged corpus had no usable swipes", n > 0)
            latencies = latencies.copyOf(n)
            latencies.sort()
            val p50 = latencies[n / 2]
            val p95 = latencies[((n - 1) * 0.95).toInt()]
            val p99 = latencies[((n - 1) * 0.99).toInt()]
            val maxMs = latencies[n - 1]
            val report = buildString {
                appendLine(
                    String.format(
                        Locale.US,
                        "on_device_neural n=%d ALL top1=%.2f%% top3=%.2f%% empty=%.2f%% | IN-DICT(%d) top1=%.2f%% top3=%.2f%% | ms p50=%.2f p95=%.2f p99=%.2f max=%.2f",
                        n,
                        100.0 * top1 / n,
                        100.0 * top3 / n,
                        100.0 * empty / n,
                        inDictN,
                        100.0 * inTop1 / inDictN.coerceAtLeast(1),
                        100.0 * inTop3 / inDictN.coerceAtLeast(1),
                        p50, p95, p99, maxMs,
                    ),
                )
            }
            File(ctx.filesDir, "neural-device-benchmark.txt").writeText(report)
            assertTrue("Expected >88% in-dict top-1 on device, got $report", 100.0 * inTop1 / inDictN.coerceAtLeast(1) >= 88.0)
        } finally {
            engine.close()
        }
    }
}
