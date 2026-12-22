package com.cornerstone.keyboard

import com.cornerstone.keyboard.ime.EditorSnapshot
import com.cornerstone.keyboard.ime.SwipeCommitPolicy
import com.cornerstone.keyboard.ime.SwipeCommitState
import com.cornerstone.keyboard.ime.SwipeTransactionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeCommitPolicyTest {
    private fun snapshot(
        text: String = "a".repeat(120),
        selectionStart: Int = text.length,
        selectionEnd: Int = selectionStart,
    ): EditorSnapshot = EditorSnapshot.create(
        selectionStart = selectionStart,
        selectionEnd = selectionEnd,
        textBefore = text.substring(0, selectionEnd.coerceIn(0, text.length)).takeLast(80),
        textAfter = text.substring(selectionEnd.coerceIn(0, text.length)).take(80),
        extractedText = text,
        extractedStartOffset = 0,
        extractedPartialStartOffset = -1,
        extractedPartialEndOffset = -1,
    )

    private fun state(
        fieldGeneration: Long = 1L,
        swipeGeneration: Long = 2L,
        externalGeneration: Long = 3L,
        editorSnapshot: EditorSnapshot? = snapshot(),
        requestToken: Any? = null,
        hasInternalRequest: Boolean = false,
        composingWord: String = "",
        internalText: String = "",
        isPrivate: Boolean = false,
        incognito: Boolean = false,
        externalDictationActive: Boolean = false,
    ) = SwipeCommitState(
        fieldGeneration = fieldGeneration,
        swipeGeneration = swipeGeneration,
        externalGeneration = externalGeneration,
        editorSnapshot = editorSnapshot,
        requestToken = requestToken,
        hasInternalRequest = hasInternalRequest,
        composingWord = composingWord,
        internalText = internalText,
        isPrivate = isPrivate,
        incognito = incognito,
        externalDictationActive = externalDictationActive,
    )

    @Test
    fun externalDictationBlocksSchedulingCaptureAndCommit() {
        val arrival = state()
        assertFalse(SwipeCommitPolicy.canSchedule(externalDictationActive = true))
        assertTrue(SwipeCommitPolicy.canSchedule(externalDictationActive = false))
        assertFalse(
            SwipeCommitPolicy.canCapture(
                arrival = arrival,
                expected = arrival,
                current = state(externalDictationActive = true),
            )
        )
        assertFalse(
            SwipeCommitPolicy.canCommit(
                context = arrival,
                current = state(externalDictationActive = true),
            )
        )
    }

    @Test
    fun activateThenDismissDuringDecodeStillInvalidatesByGeneration() {
        val context = state(externalGeneration = 4L)
        val afterDismiss = state(externalGeneration = 5L, externalDictationActive = false)
        assertFalse(SwipeCommitPolicy.canCommit(context, afterDismiss))
        assertFalse(SwipeCommitPolicy.canCapture(context, context, afterDismiss))
    }

    @Test
    fun freshSelectionRejectsCursorMoveWithIdenticalLongText() {
        val text = "a".repeat(120)
        val arrival = state(editorSnapshot = snapshot(text, selectionStart = 100))
        val moved = state(editorSnapshot = snapshot(text, selectionStart = 99))
        assertFalse(SwipeCommitPolicy.canCapture(arrival, arrival, moved))
        assertFalse(SwipeCommitPolicy.canCommit(arrival, moved))
    }

    @Test
    fun externalComposingOrReplacementBeforeCaptureCannotRebaseArrival() {
        val arrival = state(editorSnapshot = snapshot("a".repeat(120), selectionStart = 100))
        // Same selection and same bounded preceding characters, but new editor content.
        val externallyChanged = state(
            editorSnapshot = snapshot("a".repeat(100) + "XY" + "a".repeat(18), selectionStart = 100)
        )
        assertFalse(SwipeCommitPolicy.canCapture(arrival, arrival, externallyChanged))
        assertFalse(SwipeCommitPolicy.canCommit(arrival, externallyChanged))
    }

    @Test
    fun verifiedPostWriteStateRebasesNextQueuedSwipe() {
        val arrival = state()
        val postWrite = state(editorSnapshot = snapshot("a".repeat(120) + "hello"))
        val previous = SwipeTransactionResult(wrote = true, arrival = arrival, state = postWrite)
        val expected = SwipeCommitPolicy.expectedCaptureState(arrival, previous)
        assertEquals(postWrite, expected)
        assertTrue(SwipeCommitPolicy.canCapture(arrival, expected!!, postWrite))
        assertFalse(SwipeCommitPolicy.canCapture(arrival, expected, arrival))
    }

    @Test
    fun gestureArrivingAfterWriteOrExternalEditUsesItsOwnFreshBaseline() {
        val firstArrival = state()
        val postWrite = state(editorSnapshot = snapshot("hello"))
        val previous = SwipeTransactionResult(
            wrote = true,
            arrival = firstArrival,
            state = postWrite,
        )

        val afterWrite = SwipeCommitPolicy.expectedCaptureState(postWrite, previous)
        assertEquals(postWrite, afterWrite)
        assertTrue(SwipeCommitPolicy.canCapture(postWrite, afterWrite!!, postWrite))

        val afterExternalClear = state(editorSnapshot = snapshot(""))
        val afterClear = SwipeCommitPolicy.expectedCaptureState(afterExternalClear, previous)
        assertEquals(afterExternalClear, afterClear)
        assertTrue(
            SwipeCommitPolicy.canCapture(
                afterExternalClear,
                afterClear!!,
                afterExternalClear,
            )
        )
    }

    @Test
    fun staggeredThirdSwipeUsesActualSecondCaptureBaseline() {
        val s0 = state(editorSnapshot = snapshot(""))
        val s1 = state(editorSnapshot = snapshot("one"))
        val s2 = state(editorSnapshot = snapshot("one two"))
        val secondContext = s1
        val secondResult = SwipeTransactionResult(
            wrote = true,
            arrival = secondContext,
            state = s2,
        )
        val thirdArrival = s1
        val expected = SwipeCommitPolicy.expectedCaptureState(thirdArrival, secondResult)
        assertEquals(s2, expected)
        assertTrue(SwipeCommitPolicy.canCapture(thirdArrival, expected!!, s2))
    }

    @Test
    fun failedSwipeDirectCommitFallbackAlsoRebasesNextQueuedSwipe() {
        val arrival = state(isPrivate = true, incognito = true)
        val fallbackPostState = state(
            editorSnapshot = snapshot("x"),
            isPrivate = true,
            incognito = true,
        )
        val previous = SwipeTransactionResult(wrote = true, arrival = arrival, state = fallbackPostState)
        val expected = SwipeCommitPolicy.expectedCaptureState(arrival, previous)
        assertTrue(SwipeCommitPolicy.canCapture(arrival, expected!!, fallbackPostState))
    }

    @Test
    fun noWritePreviousResultDoesNotAcceptExternalEditorChange() {
        val arrival = state()
        val previous = SwipeTransactionResult(wrote = false, arrival = arrival, state = null)
        val expected = SwipeCommitPolicy.expectedCaptureState(arrival, previous)
        assertEquals(arrival, expected)
        assertFalse(
            SwipeCommitPolicy.canCapture(
                arrival = arrival,
                expected = expected!!,
                current = state(editorSnapshot = snapshot("changed")),
            )
        )
    }

    @Test
    fun missingPostWriteSnapshotFailsClosed() {
        val arrival = state()
        val previous = SwipeTransactionResult(wrote = true, arrival = arrival, state = null)
        assertNull(SwipeCommitPolicy.expectedCaptureState(arrival, previous))
    }

    @Test
    fun nullOrPartialExtractedTextFailsClosed() {
        val complete = snapshot()
        val nullText = EditorSnapshot.create(
            selectionStart = complete.selectionStart,
            selectionEnd = complete.selectionEnd,
            textBefore = complete.textBefore,
            textAfter = complete.textAfter,
            extractedText = null,
            extractedStartOffset = 0,
            extractedPartialStartOffset = -1,
            extractedPartialEndOffset = -1,
        )
        val partial = EditorSnapshot.create(
            selectionStart = complete.selectionStart,
            selectionEnd = complete.selectionEnd,
            textBefore = complete.textBefore,
            textAfter = complete.textAfter,
            extractedText = "partial",
            extractedStartOffset = 40,
            extractedPartialStartOffset = 40,
            extractedPartialEndOffset = 47,
        )
        assertFalse(nullText.isComplete)
        assertFalse(partial.isComplete)
        assertFalse(SwipeCommitPolicy.canCommit(state(), state(editorSnapshot = nullText)))
        assertFalse(SwipeCommitPolicy.canCommit(state(), state(editorSnapshot = partial)))
    }

    @Test
    fun unsupportedExternalEditorFailsClosedButInternalPanelInputWorks() {
        val external = state(editorSnapshot = null)
        assertFalse(SwipeCommitPolicy.canCommit(external, external))

        val request = Any()
        val internal = state(
            editorSnapshot = null,
            requestToken = request,
            hasInternalRequest = true,
            internalText = "draft",
        )
        assertTrue(SwipeCommitPolicy.canCommit(internal, internal))
    }

    @Test
    fun midDecodePrivacyToggleInvalidates() {
        assertFalse(
            SwipeCommitPolicy.canCommit(
                context = state(),
                current = state(isPrivate = true, incognito = true),
            )
        )
    }

    @Test
    fun nullSnapshotCanQueueNormalKeyFallbackButNeverDecodedWord() {
        val arrival = state(editorSnapshot = null)
        val afterPredecessor = state(editorSnapshot = null)

        assertTrue(SwipeCommitPolicy.canCaptureFallback(arrival, afterPredecessor))
        assertTrue(SwipeCommitPolicy.canCommitFallback(arrival, afterPredecessor))
        assertFalse(SwipeCommitPolicy.canCommit(arrival, afterPredecessor))
        assertFalse(
            SwipeCommitPolicy.canCommitFallback(
                arrival,
                afterPredecessor.copy(fieldGeneration = arrival.fieldGeneration + 1),
            )
        )
    }

    @Test
    fun nonCollapsedSelectionFailsClosedBeforeSwipeWrite() {
        val selected = snapshot("hello", selectionStart = 1, selectionEnd = 4)
        val current = state(editorSnapshot = selected)
        assertFalse(SwipeCommitPolicy.canCommit(current, current))
    }

    @Test
    fun contextVerifiedFallbackAllowsSwipesInRealAppsWhileBlockingStaleEdits() {
        val before = EditorSnapshot.createContextFallback(
            textBefore = "hey ",
            textAfter = "",
            hasSelection = false,
        )
        val same = EditorSnapshot.createContextFallback(
            textBefore = "hey ",
            textAfter = "",
            hasSelection = false,
        )
        val edited = EditorSnapshot.createContextFallback(
            textBefore = "hey there ",
            textAfter = "",
            hasSelection = false,
        )
        val selected = EditorSnapshot.createContextFallback(
            textBefore = "hey ",
            textAfter = "",
            hasSelection = true,
        )
        assertTrue(SwipeCommitPolicy.canCommit(state(editorSnapshot = before), state(editorSnapshot = same)))
        assertFalse(SwipeCommitPolicy.canCommit(state(editorSnapshot = before), state(editorSnapshot = edited)))
        assertFalse(SwipeCommitPolicy.canCommit(state(editorSnapshot = selected), state(editorSnapshot = selected)))
    }

    @Test
    fun completedPreviousSwipeDoesNotRebaseNewSwipeAfterFieldIsCleared() {
        val empty = state(editorSnapshot = snapshot(""))
        val afterFirst = state(editorSnapshot = snapshot("in"))
        val previous = SwipeTransactionResult(wrote = true, arrival = empty, state = afterFirst)

        // New swipe starts after predecessor already finished AND field was externally cleared back to "".
        val expected = SwipeCommitPolicy.expectedCaptureState(
            arrival = empty,
            previous = previous,
            queuedBehindPrevious = false,
        )
        assertEquals(empty, expected)
        assertTrue(SwipeCommitPolicy.canCapture(empty, expected!!, empty))
    }

    @Test
    fun completeAndContextVerifiedSnapshotsMatchWhenCursorContextMatches() {
        val complete = snapshot("hey ")
        val fallback = EditorSnapshot.createContextFallback(
            textBefore = "hey ",
            textAfter = "",
            hasSelection = false,
            selectionStart = 4,
            selectionEnd = 4,
        )
        assertTrue(SwipeCommitPolicy.canCommit(state(editorSnapshot = complete), state(editorSnapshot = fallback)))
    }
}
