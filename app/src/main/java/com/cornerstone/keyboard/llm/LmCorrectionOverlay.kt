package com.cornerstone.keyboard.llm

import com.cornerstone.keyboard.predict.SuggestionItem

data class LmOverlayResult(
    val items: List<SuggestionItem>,
    val autoCorrectWord: String?,
)

/**
 * Pure policy for the optional on-device LM judge.
 *
 * The statistical engine remains the source of truth for whether a correction is warranted.
 * The LM may veto that correction or choose another candidate already shown to the user; it
 * cannot introduce an off-list word or turn an untouched valid word into an automatic rewrite.
 */
object LmCorrectionOverlay {
    fun apply(
        composing: String,
        baseItems: List<SuggestionItem>,
        baseAutoCorrect: String?,
        lmWord: String?,
        lmFor: String?,
        autoCorrectEnabled: Boolean,
        maxSuggestions: Int = 3,
    ): LmOverlayResult {
        val base = LmOverlayResult(
            items = baseItems.take(maxSuggestions),
            autoCorrectWord = baseAutoCorrect.takeIf { autoCorrectEnabled },
        )
        val typed = composing.trim().lowercase()
        val lm = lmWord?.trim()?.lowercase().orEmpty()
        if (typed.isEmpty() || lm.isEmpty() || lmFor != typed || baseAutoCorrect == null || !autoCorrectEnabled) {
            return base
        }
        val displayLm = lmWord?.trim() ?: return base

        // A veto restores the typed-word escape hatch and removes only the automatic commit.
        if (lm == typed) {
            val hasTyped = baseItems.any { it.isExactTyped && it.word.equals(composing, ignoreCase = true) }
            val items = if (hasTyped) {
                baseItems
            } else {
                listOf(SuggestionItem(composing, isExactTyped = true)) + baseItems
            }.map { it.copy(isAutoCorrect = false) }
            return LmOverlayResult(items.take(maxSuggestions), autoCorrectWord = null)
        }

        // Never trust an off-list hallucination, even if the model returned plausible text.
        val allowed = baseAutoCorrect.lowercase() == lm || baseItems.any { it.word.lowercase() == lm }
        if (!allowed) return base

        val merged = ArrayList<SuggestionItem>(baseItems.size + 1)
        merged.add(SuggestionItem(displayLm, isAutoCorrect = true))
        for (item in baseItems) {
            if (merged.size >= maxSuggestions) break
            if (!item.word.equals(displayLm, ignoreCase = true)) {
                merged.add(item.copy(isAutoCorrect = false))
            }
        }
        return LmOverlayResult(merged.take(maxSuggestions), autoCorrectWord = displayLm)
    }
}
