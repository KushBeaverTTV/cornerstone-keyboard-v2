package com.cornerstone.keyboard.ime

/** Immutable main-thread snapshot used to validate an asynchronous swipe before it writes. */
data class SwipeCommitState(
    val fieldGeneration: Long,
    val swipeGeneration: Long,
    val externalGeneration: Long,
    val editorSnapshot: EditorSnapshot?,
    val requestToken: Any?,
    val hasInternalRequest: Boolean,
    val composingWord: String,
    val internalText: String,
    val isPrivate: Boolean,
    val incognito: Boolean,
    val externalDictationActive: Boolean,
)

/** Arrival and post-write states used to rebase only gestures queued before that write. */
data class SwipeTransactionResult(
    val wrote: Boolean,
    val arrival: SwipeCommitState?,
    val state: SwipeCommitState?,
)

/** Shared scheduling/capture/commit rules; Wispr remains the sole writer while active. */
object SwipeCommitPolicy {
    fun canSchedule(externalDictationActive: Boolean): Boolean = !externalDictationActive

    /**
     * Rebase only a gesture that arrived while the previous gesture was still executing AND whose
     * arrival matches that predecessor's pre-write baseline. A gesture starting after the previous
     * one already finished always starts from its own fresh baseline (fixes silent drops after
     * send/clear/external delete returns a field to `""`).
     */
    fun expectedCaptureState(
        arrival: SwipeCommitState,
        previous: SwipeTransactionResult?,
        queuedBehindPrevious: Boolean = true,
    ): SwipeCommitState? {
        if (!queuedBehindPrevious || previous == null || !previous.wrote) return arrival
        val before = previous.arrival ?: return null
        val after = previous.state ?: return null
        return if (sameBaseline(arrival, before)) after else arrival
    }

    private fun sameBaseline(a: SwipeCommitState, b: SwipeCommitState): Boolean {
        if (a.fieldGeneration != b.fieldGeneration ||
            a.swipeGeneration != b.swipeGeneration ||
            a.externalGeneration != b.externalGeneration ||
            a.requestToken !== b.requestToken ||
            a.externalDictationActive != b.externalDictationActive
        ) return false
        return sameEditorContext(a, b)
    }

    fun canCapture(
        arrival: SwipeCommitState,
        expected: SwipeCommitState,
        current: SwipeCommitState,
    ): Boolean {
        if (arrival.externalDictationActive || expected.externalDictationActive ||
            current.externalDictationActive
        ) return false
        if (arrival.requestToken !== expected.requestToken ||
            current.requestToken !== expected.requestToken
        ) return false
        if (expected.fieldGeneration != arrival.fieldGeneration ||
            expected.swipeGeneration != arrival.swipeGeneration ||
            expected.externalGeneration != arrival.externalGeneration
        ) return false
        if (current.fieldGeneration != arrival.fieldGeneration ||
            current.swipeGeneration != arrival.swipeGeneration ||
            current.externalGeneration != arrival.externalGeneration
        ) return false
        return sameEditorContext(expected, current)
    }

    fun canCommit(context: SwipeCommitState, current: SwipeCommitState): Boolean {
        if (!sameGenerationContext(context, current)) return false
        return sameEditorContext(context, current)
    }

    /** A normal-key fallback may wait for a predecessor when extraction is temporarily unavailable. */
    fun canCaptureFallback(arrival: SwipeCommitState, current: SwipeCommitState): Boolean =
        sameGenerationContext(arrival, current)

    fun canCommitFallback(context: SwipeCommitState, current: SwipeCommitState): Boolean =
        sameGenerationContext(context, current)

    private fun sameGenerationContext(expected: SwipeCommitState, current: SwipeCommitState): Boolean {
        if (expected.externalDictationActive || current.externalDictationActive) return false
        if (expected.fieldGeneration != current.fieldGeneration ||
            expected.swipeGeneration != current.swipeGeneration ||
            expected.externalGeneration != current.externalGeneration
        ) return false
        return expected.requestToken === current.requestToken &&
            expected.hasInternalRequest == current.hasInternalRequest &&
            expected.isPrivate == current.isPrivate &&
            expected.incognito == current.incognito
    }

    private fun sameEditorContext(expected: SwipeCommitState, current: SwipeCommitState): Boolean {
        if (expected.hasInternalRequest != current.hasInternalRequest ||
            expected.composingWord != current.composingWord ||
            expected.internalText != current.internalText ||
            expected.isPrivate != current.isPrivate ||
            expected.incognito != current.incognito
        ) return false
        if (expected.hasInternalRequest) return true

        // External editors must provide a fresh synchronous snapshot (either full extracted text
        // OR verified surrounding-cursor context for Chrome/Discord/WebViews/long notes).
        val expectedEditor = expected.editorSnapshot ?: return false
        val currentEditor = current.editorSnapshot ?: return false
        if (!expectedEditor.isUsableForTyping || !currentEditor.isUsableForTyping) return false
        if (!expectedEditor.selectionCollapsed || !currentEditor.selectionCollapsed) return false
        if (expectedEditor.isComplete && currentEditor.isComplete) {
            return expectedEditor == currentEditor
        }
        if ((expectedEditor.isContextVerified || expectedEditor.isComplete) &&
            (currentEditor.isContextVerified || currentEditor.isComplete)
        ) {
            return expectedEditor.selectionStart == currentEditor.selectionStart &&
                expectedEditor.selectionEnd == currentEditor.selectionEnd &&
                expectedEditor.textBefore == currentEditor.textBefore &&
                expectedEditor.textAfter == currentEditor.textAfter
        }
        return false
    }
}
