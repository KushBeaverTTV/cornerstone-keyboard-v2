package com.cornerstone.keyboard.ime

import android.content.Context
import android.util.Log
import com.cornerstone.keyboard.predict.NeuralSwipeCore
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.ui.NormalizedKeyCenter
import com.cornerstone.keyboard.ui.SwipePoint
import org.pytorch.executorch.DType
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor
import java.io.Closeable
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock

/**
 * On-device ExecuTorch 1.5.1 neural swipe engine (powered by FUTO Swipe model weights).
 *
 * Pipeline:
 *  1. `honorable_sturgeon.pte` (INT8 XNNPACK, 1.0 MB) — layout-agnostic spectral TCN encoder
 *  2. `magic_macaw.pte` (FP32, 1.2 MB) — English QWERTY residual DFSMN refinement decoder
 *  3. `chosen_planarian.pte` (6.0 MB) — causal DFSMN context language model over preceding sentence
 *  4. Clean-room Kotlin trie-constrained CTC prefix beam search over Cornerstone's lexicon
 *
 * Thread-safe via [ReentrantLock]. Live [preview] uses `tryLock()` + encoder-only narrow beam so
 * preview work never delays a real commit. Falls back cleanly (`null`) while loading or on error.
 */
class NeuralSwipeEngine(private val context: Context) : Closeable {

    companion object {
        private const val TAG = "NeuralSwipeEngine"
        private const val MODEL_DIR = "swipe-models"
        private const val ASSET_PREFIX = "swipe"
        private const val ENCODER_FILE = "honorable_sturgeon.pte"
        private const val DECODER_FILE = "magic_macaw.pte"
        private const val CONTEXT_LM_FILE = "chosen_planarian.pte"
        private const val CONTEXT_VOCAB_FILE = "chosen_planarian_vocab.txt"

        private val SHAPE_FEATURES = longArrayOf(1L, 2L, NeuralSwipeCore.INPUT_STEPS.toLong())
        private val SHAPE_LAYOUT_KEYS = longArrayOf(1L, NeuralSwipeCore.MAX_LAYOUT_KEYS.toLong(), 2L)
        private val SHAPE_LAYOUT_MASK = longArrayOf(1L, NeuralSwipeCore.MAX_LAYOUT_KEYS.toLong())
        private val SHAPE_DECODER_IN = longArrayOf(
            1L,
            NeuralSwipeCore.OUTPUT_STEPS.toLong(),
            NeuralSwipeCore.DECODER_INPUT_DIM.toLong(),
        )
        private val SHAPE_LM_IDS = longArrayOf(1L, NeuralSwipeCore.LM_MAX_CONTEXT.toLong())
        private val SHAPE_LM_HASHES = longArrayOf(
            1L,
            NeuralSwipeCore.LM_MAX_CONTEXT.toLong(),
            NeuralSwipeCore.LM_NUM_HASHES.toLong(),
        )
    }

    private val lock = ReentrantLock()
    private val beamScratch = NeuralSwipeCore.BeamScratch(maxBeam = 128)
    private val decoderInputBuf = FloatArray(NeuralSwipeCore.OUTPUT_STEPS * NeuralSwipeCore.DECODER_INPUT_DIM)
    private val encLogProbs27Buf = FloatArray(NeuralSwipeCore.OUTPUT_STEPS * (NeuralSwipeCore.NUM_ENGLISH_LETTERS + 1))
    private val lmIdsBuf = LongArray(NeuralSwipeCore.LM_MAX_CONTEXT)
    private val lmHashesBuf = LongArray(NeuralSwipeCore.LM_MAX_CONTEXT * NeuralSwipeCore.LM_NUM_HASHES)
    private val lmHiddenBuf = FloatArray(16)
    private val maskByteBuf: ByteBuffer = ByteBuffer.allocateDirect(NeuralSwipeCore.MAX_LAYOUT_KEYS)
        .order(ByteOrder.nativeOrder())

    private var encoder: Module? = null
    private var decoder: Module? = null
    private var contextLm: Module? = null
    private var lmTable: NeuralSwipeCore.ContextLmTable? = null

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var hasDecoder: Boolean = false
        private set

    @Volatile
    var hasContextLm: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    @Volatile
    private var cachedTrie: NeuralSwipeCore.SwipeLexiconTrie? = null

    @Volatile
    private var cachedTrieVersion: Long = -1L

    /** Extract `.pte` assets once into `noBackupFilesDir`, mmap models, and load LM embeddings. */
    fun initBlocking(): Boolean {
        if (isReady) return true
        lock.lock()
        try {
            if (isReady) return true
            val modelDir = File(context.noBackupFilesDir, MODEL_DIR).apply { mkdirs() }
            val encPath = ensureAssetExtracted(ENCODER_FILE, modelDir)
            val decPath = ensureAssetExtracted(DECODER_FILE, modelDir)
            val lmPath = ensureAssetExtracted(CONTEXT_LM_FILE, modelDir)

            val encMod = Module.load(encPath, Module.LOAD_MODE_MMAP)
            encMod.loadMethod("forward")
            encoder = encMod

            val decMod = runCatching {
                Module.load(decPath, Module.LOAD_MODE_MMAP).also { it.loadMethod("forward") }
            }.onFailure {
                Log.w(TAG, "Optional decoder load failed; falling back to encoder-only", it)
            }.getOrNull()
            decoder = decMod
            hasDecoder = decMod != null

            val vocabLines = runCatching {
                context.assets.open("$ASSET_PREFIX/$CONTEXT_VOCAB_FILE")
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readLines() }
            }.getOrNull()

            if (vocabLines != null && vocabLines.isNotEmpty()) {
                runCatching {
                    val lmMod = Module.load(lmPath, Module.LOAD_MODE_MMAP)
                    lmMod.loadMethod("forward")
                    val embOuts = lmMod.execute("get_embeddings")
                    if (embOuts.size >= 4) {
                        val exactE = embOuts[0].toTensor()
                        val exactB = embOuts[1].toTensor()
                        val hashE = embOuts[2].toTensor()
                        val hashB = embOuts[3].toTensor()
                        val embedDim = exactE.shape()[1].toInt()
                        lmTable = NeuralSwipeCore.ContextLmTable(
                            vocabLines = vocabLines,
                            exactEmbed = exactE.dataAsFloatArray,
                            exactBias = exactB.dataAsFloatArray,
                            hashEmbed = hashE.dataAsFloatArray,
                            hashBias = hashB.dataAsFloatArray,
                            embedDim = embedDim,
                        )
                        contextLm = lmMod
                        hasContextLm = true
                    } else {
                        lmMod.destroy()
                    }
                }.onFailure {
                    Log.w(TAG, "Optional context LM load failed; decoding without context LM", it)
                }
            }

            isReady = true
            loadError = null
            Log.i(TAG, "Initialized neural swipe engine (decoder=$hasDecoder, contextLm=$hasContextLm)")
            return true
        } catch (t: Throwable) {
            loadError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "Failed to initialize neural swipe engine", t)
            closeInternal()
            return false
        } finally {
            lock.unlock()
        }
    }

    /** Ensure the compact lexicon trie is built and synced with [dictionary] (call off main thread). */
    fun warmTrie(dictionary: PredictionEngine) {
        if (!dictionary.isLoaded) return
        ensureTrieLockedOrBuild(dictionary)
    }

    /**
     * Full 3-stage neural decode (Encoder + QWERTY Decoder + Context LM + Trie CTC Beam Search).
     * Returns `null` if the neural engine is not ready or encounters an error (caller falls back to SHARK2).
     */
    fun decode(
        rawPoints: List<SwipePoint>,
        keyCenters: List<NormalizedKeyCenter>,
        dictionary: PredictionEngine,
        contextWords: List<String> = emptyList(),
        maxResults: Int = 3,
        beamWidth: Int = 100,
    ): List<String>? {
        if (!isReady || !dictionary.isLoaded) return null
        val prepared = NeuralSwipeCore.prepareInput(rawPoints, keyCenters) ?: return null
        if (NeuralSwipeCore.offKeyboardFraction(prepared) > 0.25f) return null
        val trie = ensureTrieLockedOrBuild(dictionary) ?: return null

        lock.lock()
        try {
            val enc = encoder ?: return null
            val (emit65, coef64, lam1) = runEncoderLocked(enc, prepared) ?: return null

            // Slice 26 letters (0..25) + blank (64) into [32 * 27]
            sliceEncoderEmissions(emit65, encLogProbs27Buf)

            val dec = if (prepared.isEnglishQwerty) decoder else null
            val activeLogProbs27: FloatArray = if (dec != null) {
                packDecoderInput(encLogProbs27Buf, coef64, lam1, decoderInputBuf)
                val decOuts = dec.forward(EValue.from(Tensor.fromBlob(decoderInputBuf, SHAPE_DECODER_IN)))
                if (decOuts.isNotEmpty() && decOuts[0].isTensor) {
                    decOuts[0].toTensor().dataAsFloatArray
                } else {
                    encLogProbs27Buf
                }
            } else {
                encLogProbs27Buf
            }
            val usedDecoder = dec != null && activeLogProbs27 !== encLogProbs27Buf

            val lm = contextLm
            val tbl = lmTable
            val useContextLm = lm != null && tbl != null && contextWords.isNotEmpty()
            val lmScoreFn: ((String) -> Float)? = if (useContextLm) {
                val nCtx = tbl!!.fillContextTensors(contextWords, lmIdsBuf, lmHashesBuf)
                val lmOuts = lm!!.forward(
                    EValue.from(Tensor.fromBlob(lmIdsBuf, SHAPE_LM_IDS)),
                    EValue.from(Tensor.fromBlob(lmHashesBuf, SHAPE_LM_HASHES)),
                )
                if (lmOuts.isNotEmpty() && lmOuts[0].isTensor) {
                    val flat = lmOuts[0].toTensor().dataAsFloatArray
                    val dim = tbl.embedDim
                    val pos = (nCtx - 1).coerceAtLeast(0)
                    val off = pos * dim
                    if (off + dim <= flat.size && dim <= lmHiddenBuf.size) {
                        System.arraycopy(flat, off, lmHiddenBuf, 0, dim)
                        val scorer: (String) -> Float = { word -> tbl.scoreWord(lmHiddenBuf, word) }
                        scorer
                    } else {
                        null
                    }
                } else {
                    null
                }
            } else {
                null
            }

            val scoring = when {
                usedDecoder && lmScoreFn != null -> NeuralSwipeCore.SCORING_ENCODER_DECODER_LM
                usedDecoder -> NeuralSwipeCore.SCORING_ENCODER_DECODER
                lmScoreFn != null -> NeuralSwipeCore.SCORING_ENCODER_LM
                else -> NeuralSwipeCore.SCORING_ENCODER_ONLY
            }

            return NeuralSwipeCore.ctcTrieBeamSearch(
                logProbs27 = activeLogProbs27,
                trie = trie,
                scoring = scoring,
                beamWidth = beamWidth,
                maxResults = maxResults,
                scratch = beamScratch,
                lmScoreFn = lmScoreFn,
                learnedBoostFn = { lower -> dictionary.learnedWordBoostFor(lower) },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Neural decode failed; caller will fall back to geometric decoder", t)
            return null
        } finally {
            lock.unlock()
        }
    }

    /**
     * Ultra-fast non-blocking top-1 preview while the thumb is still gliding.
     * Uses `tryLock()` and encoder-only narrow beam (36) so a live preview never delays commit.
     */
    fun preview(
        rawPoints: List<SwipePoint>,
        keyCenters: List<NormalizedKeyCenter>,
        dictionary: PredictionEngine,
    ): String? {
        if (!isReady || !dictionary.isLoaded) return null
        val trie = cachedTrie ?: return null
        val prepared = NeuralSwipeCore.prepareInput(rawPoints, keyCenters) ?: return null
        if (NeuralSwipeCore.offKeyboardFraction(prepared) > 0.25f) return null
        if (!lock.tryLock()) return null
        try {
            val enc = encoder ?: return null
            val (emit65, _, _) = runEncoderLocked(enc, prepared) ?: return null
            sliceEncoderEmissions(emit65, encLogProbs27Buf)
            return NeuralSwipeCore.ctcTrieBeamSearch(
                logProbs27 = encLogProbs27Buf,
                trie = trie,
                scoring = NeuralSwipeCore.SCORING_ENCODER_ONLY,
                beamWidth = 36,
                maxResults = 1,
                scratch = beamScratch,
            ).firstOrNull()
        } catch (_: Throwable) {
            return null
        } finally {
            lock.unlock()
        }
    }

    override fun close() {
        lock.lock()
        try {
            closeInternal()
        } finally {
            lock.unlock()
        }
    }

    private fun closeInternal() {
        isReady = false
        hasDecoder = false
        hasContextLm = false
        runCatching { encoder?.destroy() }
        runCatching { decoder?.destroy() }
        runCatching { contextLm?.destroy() }
        encoder = null
        decoder = null
        contextLm = null
        lmTable = null
    }

    private fun runEncoderLocked(
        enc: Module,
        prepared: NeuralSwipeCore.PreparedInput,
    ): Triple<FloatArray, FloatArray, FloatArray>? {
        maskByteBuf.clear()
        maskByteBuf.put(prepared.layoutMask)
        maskByteBuf.rewind()

        val outs = enc.forward(
            EValue.from(Tensor.fromBlob(prepared.features, SHAPE_FEATURES)),
            EValue.from(Tensor.fromBlob(prepared.layoutKeys, SHAPE_LAYOUT_KEYS)),
            EValue.from(BoolTensor(maskByteBuf, SHAPE_LAYOUT_MASK)),
        )
        if (outs.size < 3 || !outs[0].isTensor || !outs[1].isTensor || !outs[2].isTensor) {
            return null
        }
        return Triple(
            outs[0].toTensor().dataAsFloatArray,
            outs[1].toTensor().dataAsFloatArray,
            outs[2].toTensor().dataAsFloatArray,
        )
    }

    private fun sliceEncoderEmissions(emit65: FloatArray, out27: FloatArray) {
        val strideIn = NeuralSwipeCore.MAX_LAYOUT_KEYS + 1 // 65
        val strideOut = NeuralSwipeCore.NUM_ENGLISH_LETTERS + 1 // 27
        for (t in 0 until NeuralSwipeCore.OUTPUT_STEPS) {
            val inBase = t * strideIn
            val outBase = t * strideOut
            System.arraycopy(emit65, inBase, out27, outBase, NeuralSwipeCore.NUM_ENGLISH_LETTERS)
            out27[outBase + NeuralSwipeCore.BLANK_INDEX] = emit65[inBase + NeuralSwipeCore.ENCODER_BLANK_INDEX]
        }
    }

    private fun packDecoderInput(
        emit27: FloatArray,
        coef64: FloatArray,
        lam1: FloatArray,
        out92: FloatArray,
    ) {
        for (t in 0 until NeuralSwipeCore.OUTPUT_STEPS) {
            val dst = t * NeuralSwipeCore.DECODER_INPUT_DIM
            System.arraycopy(emit27, t * 27, out92, dst, 27)
            System.arraycopy(coef64, t * 64, out92, dst + 27, 64)
            out92[dst + 91] = lam1[t]
        }
    }

    private fun ensureTrieLockedOrBuild(dictionary: PredictionEngine): NeuralSwipeCore.SwipeLexiconTrie? {
        val ver = dictionary.vocabularyVersion
        val existing = cachedTrie
        if (existing != null && cachedTrieVersion == ver) return existing
        val rebuilt = NeuralSwipeCore.SwipeLexiconTrie.build(dictionary.snapshotSwipeLexicon())
        cachedTrie = rebuilt
        cachedTrieVersion = ver
        return rebuilt
    }

    private fun ensureAssetExtracted(fileName: String, destDir: File): String {
        val assetPath = "$ASSET_PREFIX/$fileName"
        val outFile = File(destDir, fileName)
        val expectedSize = runCatching {
            context.assets.openFd(assetPath).use { it.length }
        }.getOrDefault(-1L)
        if (outFile.isFile && expectedSize > 0L && outFile.length() == expectedSize) {
            return outFile.absolutePath
        }
        val tmpFile = File(destDir, "$fileName.tmp")
        context.assets.open(assetPath).use { input ->
            tmpFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        if (outFile.exists()) outFile.delete()
        if (!tmpFile.renameTo(outFile)) {
            tmpFile.copyTo(outFile, overwrite = true)
            tmpFile.delete()
        }
        return outFile.absolutePath
    }
}
