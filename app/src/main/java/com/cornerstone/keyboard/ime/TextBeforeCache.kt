package com.cornerstone.keyboard.ime

/**
 * Remembers the text before the cursor for the length of ONE key press, so that auto-capitalize,
 * undo points, corrections and suggestions share a single blocking editor read instead of making
 * one each. Any write drops the cached text; nothing survives past the key press.
 */
class TextBeforeCache(private val fetch: (Int) -> String) {
    private var depth = 0
    private var text: String? = null
    private var fetchedChars = 0

    fun begin() {
        if (depth++ == 0) text = null
    }

    fun end() {
        if (--depth == 0) text = null
    }

    fun invalidate() {
        text = null
    }

    fun read(maxChars: Int): String {
        if (depth == 0) return fetch(maxChars)
        val cached = text
        if (cached != null && maxChars <= fetchedChars) return cached.takeLast(maxChars)
        val want = maxOf(maxChars, SHARED_READ_CHARS)
        val fresh = fetch(want)
        text = fresh
        fetchedChars = want
        return fresh.takeLast(maxChars)
    }

    companion object {
        /** Covers the largest routine read (undo points use 400). */
        const val SHARED_READ_CHARS = 400
    }
}
