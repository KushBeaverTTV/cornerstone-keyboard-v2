package com.cornerstone.keyboard.ime

/**
 * Lightweight identity of the text a suggestion list belongs to.
 *
 * Every InputConnection read is a blocking round trip to the app being typed in, so a full
 * [EditorSnapshot] per letter made typing wait on that app. While a word is being composed the
 * keyboard already knows the word, so the anchor needs no editor read at all; only finished words
 * (next-word predictions, swipe alternatives) keep a short tail of the surrounding text.
 */
data class SuggestionAnchor(
    val composing: String,
    val tail: String = "",
    val exactTail: Boolean = true,
) {
    /**
     * Passive check used when async results land and when the editor reports a cursor move.
     * [readBefore] is only invoked when no word is being composed.
     */
    fun stillFresh(currentComposing: String, readBefore: (Int) -> String): Boolean {
        if (composing.isNotEmpty() || currentComposing.isNotEmpty()) return currentComposing == composing
        return tailMatches(readBefore(TAIL_CHARS))
    }

    /** Full check before a tapped suggestion is allowed to write: always looks at the real text. */
    fun canApply(currentComposing: String, hasSelection: Boolean, readBefore: (Int) -> String): Boolean {
        if (hasSelection || currentComposing != composing) return false
        val before = readBefore(TAIL_CHARS)
        return if (composing.isNotEmpty()) before.endsWith(composing) else tailMatches(before)
    }

    private fun tailMatches(before: String): Boolean =
        if (exactTail) before == tail else before.trimEnd().endsWith(tail, ignoreCase = true)

    companion object {
        const val TAIL_CHARS = 80

        fun capture(composing: String, readBefore: (Int) -> String): SuggestionAnchor =
            if (composing.isNotEmpty()) SuggestionAnchor(composing) else SuggestionAnchor("", readBefore(TAIL_CHARS))

        /** Alternatives for a just-swiped word; tolerant of editors that echo the commit a frame later. */
        fun afterSwipe(word: String): SuggestionAnchor = SuggestionAnchor("", word, exactTail = false)
    }
}
