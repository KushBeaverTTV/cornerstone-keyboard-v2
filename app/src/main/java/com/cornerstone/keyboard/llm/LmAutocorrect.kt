package com.cornerstone.keyboard.llm

import android.content.Context
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.futo.inputmethod.latin.xlm.correction.CorrectionNative
import java.io.File

/**
 * On-device Qwen3.5-0.8B (Q4_K_M, llama.cpp via the prebuilt JNI) as the final
 * word on autocorrect: given what the user typed and the context before it,
 * the tiny LM picks the intended word from the candidate list — and can VETO
 * a wrong statistical correction ("typed word is right").
 *
 * Runs fully off the main thread, cancellable (nativeCancel), and never throws
 * into the IME: any failure (no model, timeout, garbage output) returns null
 * and the statistical engine stands.
 */
object LmAutocorrect {

    private const val TAG = "LmAutocorrect"
    const val MODEL_FILENAME = "Qwen3.5-0.8B-Q4_K_M.gguf"
    const val MODEL_BYTES = 532_517_120L
    private const val N_PREDICT = 16
    private const val TIMEOUT_MS = 1_800L
    private const val TIMEOUT_SENTINEL = "__CORNERSTONE_TIMEOUT__"

    private val mutex = Mutex()
    @Volatile private var loadedPath: String? = null

    fun modelFile(context: Context): File? {
        val candidates = listOfNotNull(
            context.getExternalFilesDir(null)?.let { File(it, "models/$MODEL_FILENAME") },
            File(context.filesDir, "models/$MODEL_FILENAME"),
        )
        return candidates.firstOrNull { it.isFile && it.length() == MODEL_BYTES }
    }

    fun isModelAvailable(context: Context): Boolean = modelFile(context) != null

    private fun ensureLoaded(context: Context): Boolean {
        val file = modelFile(context) ?: return false
        val path = file.absolutePath
        if (loadedPath == path && CorrectionNative.available) return true
        if (!CorrectionNative.ensureLoaded()) return false
        val ok = try {
            CorrectionNative.nativeLoad(path)
        } catch (_: Throwable) {
            false
        }
        if (ok) loadedPath = path
        return ok
    }

    /**
     * Ask the LM which option belongs in the blank. [candidates] must include
     * the typed word itself. Returns the chosen lowercase word — equal to the
     * typed word means "typed is already correct" (a veto) — or null when the
     * LM is unavailable, busy, timed out, or answered off-list.
     */
    suspend fun judge(
        context: Context,
        contextBefore: String,
        typedWord: String,
        candidates: List<String>,
    ): String? {
        val typed = typedWord.trim().lowercase()
        val options = (listOf(typed) + candidates.map { it.trim().lowercase() })
            .filter { it.isNotEmpty() && it.length <= 24 && it.all { c -> c.isLetter() || c == '\'' } }
            .distinct()
            .take(4)
        if (mutex.isLocked) {
            // A stale decode from the previous keystroke is still running: ask it
            // to abort (nativeCancel) — it exits within ms — then wait, don't skip.
            try { CorrectionNative.nativeCancel() } catch (_: Throwable) {}
        }
        return mutex.withLock {
            try {
                if (!ensureLoaded(context)) {
                    Log.w(TAG, "ensureLoaded failed (model=${modelFile(context)?.absolutePath ?: "missing"}, nativeAvailable=${CorrectionNative.available})")
                    return@withLock null
                }
                // Prompt-format ladder: the tiny model gets more than one shot at
                // answering sensibly (chat template first, then plainer forms).
                val variants = listOf(
                    LmPrompt.buildJudgePromptNoThink(contextBefore, typed, options),
                    LmPrompt.buildPlainPrompt(contextBefore, typed, options),
                )
                for ((index, prompt) in variants.withIndex()) {
                    val started = System.nanoTime()
                    val raw = CorrectionNative.nativeGenerate(prompt, N_PREDICT, TIMEOUT_MS)
                    val ms = (System.nanoTime() - started) / 1_000_000
                    if (raw == TIMEOUT_SENTINEL) {
                        Log.i(TAG, "v$index timeout after ${ms}ms for '$typed'")
                        break
                    }
                    val picked = LmPrompt.parseJudgeAnswer(raw, options)
                    Log.i(TAG, "v$index '$typed' ctx='${contextBefore.takeLast(40)}' options=$options -> $picked (${ms}ms) rawLen=${raw.length} raw=${raw.take(120).replace("\n", "\\n")}")
                    if (picked != null) return@withLock picked
                }
                null
            } catch (e: Throwable) {
                Log.w(TAG, "judge failed", e)
                null
            }
        }
    }

    fun unload() {
        try {
            if (CorrectionNative.available) CorrectionNative.nativeUnload()
        } catch (_: Throwable) {}
        loadedPath = null
    }
}

/** Pure prompt/parse helpers: unit-testable on the host JVM. */
object LmPrompt {

    /**
     * Qwen chat template, non-thinking mode (empty think block so the answer
     * starts immediately). Kept short: prompt tokens cost decode milliseconds.
     * [contextBefore] is the text before the word being autocorrected.
     * [options] always contains the typed word first.
     */
    fun buildJudgePrompt(contextBefore: String, typedWord: String, options: List<String>): String {
        val ctx = contextBefore.trim().takeLast(120)
        val textWithBlank = if (ctx.isEmpty()) "___" else "$ctx ___"
        val body = "Fill the blank with the intended word. " +
            "Reply with one option only, no punctuation.\n" +
            "Text: \"$textWithBlank\"\n" +
            "Options: ${options.joinToString(", ")}\n" +
            "Answer:"
        // Empty think block so Qwen3 starts the answer immediately with zero reasoning tokens
        return "<|im_start|>user\n$body<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n"
    }

    /** Chat template, plain assistant header — the model emits its own think block. */
    fun buildJudgePromptNoThink(contextBefore: String, typedWord: String, options: List<String>): String {
        val ctx = contextBefore.trim().takeLast(120)
        val textWithBlank = if (ctx.isEmpty()) "___" else "$ctx ___"
        // Minimal wording: prompt tokens are prefill milliseconds on a phone.
        val body = "\"$textWithBlank\"\n" +
            "Options: ${options.joinToString(", ")}\n" +
            "Which option fills the blank? Reply with one word:"
        return "<|im_start|>user\n$body<|im_end|>\n<|im_start|>assistant\n"
    }

    /** Plain completion form (no chat template) — last resort for small models. */
    fun buildPlainPrompt(contextBefore: String, typedWord: String, options: List<String>): String {
        val ctx = contextBefore.trim().takeLast(120)
        val textWithBlank = if (ctx.isEmpty()) "___" else "$ctx ___"
        return "Text: \"$textWithBlank\"\nOptions: ${options.joinToString(", ")}\nAnswer: "
    }

    /** Pull the single option the model chose out of its raw output, or null. */
    fun parseJudgeAnswer(rawOutput: String, options: List<String>): String? {
        if (rawOutput.isBlank()) return null
        // The tiny model may wrap reasoning in a think block; the answer comes after it.
        // Cut after the last 'greater-than' (closing tag), or after a bracketless "think...end" prefix.
        var answerText = rawOutput
        val lastGt = answerText.lastIndexOf('>')
        if (lastGt >= 0) answerText = answerText.substring(lastGt + 1)
        val endIdx = answerText.indexOf("end", ignoreCase = true)
        if (endIdx >= 0 && answerText.substring(0, endIdx).contains("think", ignoreCase = true)) {
            answerText = answerText.substring(endIdx + 3)
        }
        answerText = answerText.trim()
        if (answerText.isEmpty()) return null
        // First non-empty line only; strip quotes, markdown and trailing punctuation.
        val line = answerText.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() } ?: return null
        val cleaned = line
            .removePrefix("```").removeSuffix("```")
            .trim('"', '\'', '`', '*', ' ', '.', ',', '!', '?', ':', ';', '-')
            .lowercase()
        if (cleaned in options) return cleaned
        // Model wrote a bit more ("The answer is love.") — pick the option present.
        val words = Regex("[a-z']+").findAll(cleaned).map { it.value }.toList()
        if (words.size == 1) return words.first().takeIf { it in options }
        val mentioned = options.filter { opt ->
            Regex("(^|[^a-z'])" + Regex.escape(opt) + "($|[^a-z'])").containsMatchIn(cleaned)
        }
        return if (mentioned.size == 1) mentioned.first() else null
    }
}
