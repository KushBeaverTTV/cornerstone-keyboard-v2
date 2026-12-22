package com.cornerstone.keyboard.ime

import java.security.MessageDigest

/**
 * Fresh synchronous editor identity used at swipe boundaries. The full extracted text is
 * represented by a SHA-256-derived fingerprint rather than retained in memory.
 */
data class EditorSnapshot(
    val selectionStart: Int,
    val selectionEnd: Int,
    val textBefore: String,
    val textAfter: String,
    val extractedTextPresent: Boolean,
    val isComplete: Boolean,
    val extractedLength: Int,
    val extractedStartOffset: Int,
    val extractedPartialStartOffset: Int,
    val extractedPartialEndOffset: Int,
    val extractedFingerprint: Long,
    val contextChars: Int = CONTEXT_CHARS,
    val isContextVerified: Boolean = false,
) {
    val selectionCollapsed: Boolean
        get() = selectionStart >= 0 && selectionEnd >= 0 && selectionStart == selectionEnd

    /** True when either full extracted text OR synchronous surrounding-cursor context is usable. */
    val isUsableForTyping: Boolean
        get() = isComplete || isContextVerified

    companion object {
        const val CONTEXT_CHARS: Int = 80

        fun create(
            selectionStart: Int,
            selectionEnd: Int,
            textBefore: String,
            textAfter: String,
            extractedText: String?,
            extractedStartOffset: Int,
            extractedPartialStartOffset: Int,
            extractedPartialEndOffset: Int,
            contextChars: Int = CONTEXT_CHARS,
            isContextVerified: Boolean = false,
        ): EditorSnapshot {
            val extracted = extractedText.orEmpty()
            return EditorSnapshot(
                selectionStart = selectionStart,
                selectionEnd = selectionEnd,
                textBefore = textBefore,
                textAfter = textAfter,
                extractedTextPresent = extractedText != null,
                isComplete = extractedText != null && extractedStartOffset == 0 &&
                    extractedPartialStartOffset < 0 && extractedPartialEndOffset < 0,
                extractedLength = extracted.length,
                extractedStartOffset = extractedStartOffset,
                extractedPartialStartOffset = extractedPartialStartOffset,
                extractedPartialEndOffset = extractedPartialEndOffset,
                extractedFingerprint = fingerprint(extracted),
                contextChars = contextChars,
                isContextVerified = isContextVerified,
            )
        }

        /**
         * Context-guarded snapshot for real-world editors (Chrome, Discord, Slack, WebViews,
         * Compose fields, long notes) where InputConnection.getExtractedText() returns null or partial.
         */
        fun createContextFallback(
            textBefore: String,
            textAfter: String,
            hasSelection: Boolean,
            selectionStart: Int = 0,
            selectionEnd: Int = if (hasSelection) 1 else selectionStart,
            contextChars: Int = CONTEXT_CHARS,
        ): EditorSnapshot = EditorSnapshot(
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
            textBefore = textBefore,
            textAfter = textAfter,
            extractedTextPresent = false,
            isComplete = false,
            extractedLength = -1,
            extractedStartOffset = 0,
            extractedPartialStartOffset = -1,
            extractedPartialEndOffset = -1,
            extractedFingerprint = 0L,
            contextChars = contextChars,
            isContextVerified = true,
        )

        fun fingerprint(text: String): Long {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
            var result = 0L
            for (index in 0 until 8) {
                result = (result shl 8) or (digest[index].toLong() and 0xFFL)
            }
            return result
        }
    }
}
