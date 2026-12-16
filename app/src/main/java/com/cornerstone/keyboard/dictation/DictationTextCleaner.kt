package com.cornerstone.keyboard.dictation

/**
 * Post-cleanup for machine transcripts from the on-device Android speech backend.
 *
 * The PC Quality bridge already runs the desktop polish pipeline; Android Speech
 * output arrives raw. This pass brings it much closer to Gboard behavior:
 *  - Spoken punctuation ("period", "question mark"…) becomes real symbols.
 *  - Synced PC replacement rules are applied (idempotent, word-boundary safe).
 *  - Spaces before punctuation are pulled tight; sentence starts are capitalized.
 *
 * Pure Kotlin, no Android deps: 100% unit-testable.
 */
object DictationTextCleaner {

    // Longest phrases first so "question mark" wins before a bare "question" could ever match.
    private val SPOKEN_PUNCTUATION: List<Pair<Regex, String>> = listOf(
        Regex("\\bexclamation (?:mark|point)\\b", RegexOption.IGNORE_CASE) to "!",
        Regex("\\bquestion mark\\b", RegexOption.IGNORE_CASE) to "?",
        Regex("\\bfull stop\\b", RegexOption.IGNORE_CASE) to ".",
        Regex("\\bperiod\\b", RegexOption.IGNORE_CASE) to ".",
        Regex("\\bcomma\\b", RegexOption.IGNORE_CASE) to ",",
        Regex("\\bsemicolon\\b", RegexOption.IGNORE_CASE) to ";",
        Regex("\\bcolon\\b", RegexOption.IGNORE_CASE) to ":",
        Regex("\\bellipsis\\b", RegexOption.IGNORE_CASE) to "…",
        Regex("\\bpercent sign\\b", RegexOption.IGNORE_CASE) to "%",
        Regex("\\b(?:hyphen|dash)\\b", RegexOption.IGNORE_CASE) to "-",
        Regex("\\bopen quote\\b", RegexOption.IGNORE_CASE) to "\"",
        Regex("\\bclose quote\\b", RegexOption.IGNORE_CASE) to "\"",
    )

    private val SPACE_BEFORE_PUNCT = Regex("\\s+([.,!?;:%…-])")
    private val SPACED_QUOTES = Regex("\" ([^\"]+) \"")
    private val MULTI_SPACE = Regex("\\s+")

    fun clean(raw: String, replacements: Map<String, String> = emptyMap()): String {
        var text = raw.trim()
        if (text.isEmpty()) return text

        for ((from, to) in replacements) {
            if (from.isBlank() || from == to) continue
            text = Regex("\\b${Regex.escape(from)}\\b", RegexOption.IGNORE_CASE).replace(text, to)
        }

        for ((regex, symbol) in SPOKEN_PUNCTUATION) {
            text = regex.replace(text, symbol)
        }

        text = SPACE_BEFORE_PUNCT.replace(text, "$1")
            .let { SPACED_QUOTES.replace(it, "\"$1\"") }
            .let { MULTI_SPACE.replace(it, " ") }
            .trim()

        // Capitalize the first letter of the text and after sentence terminators.
        val sb = StringBuilder(text.length)
        var capitalizeNext = true
        for (c in text) {
            if (capitalizeNext && c.isLetter()) {
                sb.append(c.uppercaseChar())
                capitalizeNext = false
            } else {
                sb.append(c)
                if (c == '.' || c == '!' || c == '?' || c == '…') capitalizeNext = true
                if (c.isLetterOrDigit()) capitalizeNext = false
            }
        }
        return sb.toString()
    }
}
