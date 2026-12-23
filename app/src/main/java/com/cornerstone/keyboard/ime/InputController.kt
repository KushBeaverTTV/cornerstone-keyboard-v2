package com.cornerstone.keyboard.ime

import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.layout.FieldContext
import com.cornerstone.keyboard.layout.ImeActionKind
import com.cornerstone.keyboard.layout.KeyRole
import com.cornerstone.keyboard.layout.KeySpec
import com.cornerstone.keyboard.layout.KeyboardPage
import com.cornerstone.keyboard.layout.ShiftState

/**
 * Clean abstraction over Android's [android.view.inputmethod.InputConnection] so every
 * typing rule, autocorrect undo, swipe commit, text expansion, cursor scrub, and
 * incognito/password guard is 100% unit-testable off-device.
 */
interface InputBridge {
    fun getTextBeforeCursor(maxChars: Int): String
    fun getTextAfterCursor(maxChars: Int): String
    fun getSelectedText(): String?
    /** Fresh synchronous editor identity; null means the editor cannot support safe swipe commits. */
    fun captureEditorSnapshot(): EditorSnapshot?
    fun commitText(text: String, newCursorPosition: Int = 1)
    fun setComposingText(text: String, newCursorPosition: Int = 1)
    fun finishComposingText()
    fun deleteSurroundingText(beforeLength: Int, afterLength: Int)
    fun deleteSurroundingTextInCodePoints(beforeCodePoints: Int, afterCodePoints: Int)
    fun sendBackspaceKeyEvent()
    fun sendEnterOrAction(imeAction: ImeActionKind)
    fun moveCursorBy(deltaChars: Int)
    fun selectAll()
    fun performCut()
    fun performCopy()
    fun performPaste()
}

data class PendingUndoReplacement(
    val committedText: String,
    val originalText: String,
    val restoreComposing: Boolean,
    val kind: UndoKind = UndoKind.GENERIC,
)

enum class UndoKind {
    GENERIC,
    AUTO_CORRECT,
    EXPANSION,
    DOUBLE_SPACE,
    SWIPE_COMMIT,
    SUGGESTION_PICK,
    LOOK_BACK_FIX,
    INLINE_AGENT,
}

data class InputSnapshot(
    val page: KeyboardPage = KeyboardPage.ALPHA,
    val shiftState: ShiftState = ShiftState.OFF,
    val composingWord: String = "",
    val fieldContext: FieldContext = FieldContext.NORMAL,
    val imeAction: ImeActionKind = ImeActionKind.ENTER,
    val isPrivateField: Boolean = false,
    /** Intrinsic field sensitivity, independent of the user's incognito toggle. */
    val isSensitiveField: Boolean = false,
    val canUndoSwipeDelete: Boolean = false,
    val lastDeletedText: String? = null,
)

data class SwipeControllerWriteResult(
    val snapshot: InputSnapshot,
    val wrote: Boolean,
    val preWriteSnapshot: EditorSnapshot?,
    val postWriteSnapshot: EditorSnapshot?,
)

/**
 * Core input state machine for Cornerstone Keyboard v2.
 *
 * Handles:
 *  - Auto-capitalization (start of field, after . ! ?, after newline)
 *  - 3-state Shift (OFF / ONCE / CAPS_LOCK via double-tap or long-press)
 *  - Composing word management for suggestions and autocorrect
 *  - Double-space to period (suppressed in URL/email/password fields)
 *  - Text expansion on separator with 1-tap Backspace undo
 *  - Autocorrect / swipe commit with 1-tap Backspace undo
 *  - Spacebar swipe cursor control
 *  - Backspace swipe left word deletion + restore chip
 */
class InputController(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    var snapshot: InputSnapshot = InputSnapshot()
        private set

    private var lastShiftTapMs: Long = 0L
    private var lastSpaceTapMs: Long = 0L
    private var pendingUndo: PendingUndoReplacement? = null
    private var lastUndoneOriginalWord: String? = null
    private var undoBuffer: ArrayDeque<String> = ArrayDeque()
    private var redoBuffer: ArrayDeque<String> = ArrayDeque()
    private var lastCommittedSentenceText: String? = null

    fun onStartField(
        bridge: InputBridge?,
        fieldContext: FieldContext,
        imeAction: ImeActionKind,
        noPersonalizedLearning: Boolean,
        settings: KeyboardSettings,
    ): InputSnapshot {
        pendingUndo = null
        lastUndoneOriginalWord = null
        lastShiftTapMs = 0L
        lastSpaceTapMs = 0L
        undoBuffer.clear()
        redoBuffer.clear()
        val isSensitive = noPersonalizedLearning || fieldContext == FieldContext.PASSWORD
        val isPrivate = settings.incognitoMode || isSensitive

        val initialPage = when (fieldContext) {
            FieldContext.NUMBER -> KeyboardPage.NUMPAD
            FieldContext.PHONE -> KeyboardPage.PHONE
            else -> KeyboardPage.ALPHA
        }

        val initialShift = computeAutoShift(
            bridge = bridge,
            fieldContext = fieldContext,
            autoCapitalize = settings.autoCapitalize,
            currentShift = ShiftState.OFF,
        )

        snapshot = InputSnapshot(
            page = initialPage,
            shiftState = initialShift,
            composingWord = "",
            fieldContext = fieldContext,
            imeAction = imeAction,
            isPrivateField = isPrivate,
            isSensitiveField = isSensitive,
        )
        return snapshot
    }

    /** Merge the service's latest privacy state before any controller work or callback. */
    fun syncPrivacy(isPrivateField: Boolean, isSensitiveField: Boolean): InputSnapshot {
        if (isPrivateField) {
            undoBuffer.clear()
            redoBuffer.clear()
        }
        val next = snapshot.copy(
            isPrivateField = isPrivateField,
            isSensitiveField = isSensitiveField,
        )
        if (next != snapshot) snapshot = next
        return snapshot
    }

    fun onCursorOrSelectionChanged(
        bridge: InputBridge?,
        settings: KeyboardSettings,
    ): InputSnapshot {
        // External cursor jump ends any active composition cleanly.
        if (snapshot.composingWord.isNotEmpty()) {
            bridge?.finishComposingText()
        }
        pendingUndo = null
        val nextShift = if (snapshot.shiftState == ShiftState.CAPS_LOCK) {
            ShiftState.CAPS_LOCK
        } else {
            computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, ShiftState.OFF)
        }
        snapshot = snapshot.copy(composingWord = "", shiftState = nextShift)
        return snapshot
    }

    fun onKeyPressed(
        key: KeySpec,
        bridge: InputBridge,
        settings: KeyboardSettings,
        autoCorrectCandidate: String? = null,
        expansionLookup: (String) -> String? = { null },
        retroactiveLookup: (previousWord: String, currentWord: String) -> String? = { _, _ -> null },
        onWordCommitted: (word: String, wasAutoCorrected: Boolean) -> Unit = { _, _ -> },
        onSentenceBoundary: (beforeCursor: String) -> Unit = {},
        onAutoCorrectApplied: (word: String) -> Unit = {},
        onUndoReverted: (undo: PendingUndoReplacement) -> Unit = {},
    ): InputSnapshot {
        when (key.role) {
            KeyRole.SHIFT -> handleShiftTap()
            KeyRole.SYMBOLS -> {
                finishComposition(bridge)
                snapshot = snapshot.copy(page = KeyboardPage.SYMBOLS_1)
            }
            KeyRole.SYMBOLS_MORE -> {
                finishComposition(bridge)
                snapshot = snapshot.copy(page = KeyboardPage.SYMBOLS_2)
            }
            KeyRole.ALPHA -> {
                finishComposition(bridge)
                val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
                snapshot = snapshot.copy(page = KeyboardPage.ALPHA, shiftState = nextShift)
            }
            KeyRole.BACKSPACE -> handleBackspace(bridge, settings, onUndoReverted)
            KeyRole.SPACE -> handleSpace(
                bridge = bridge,
                settings = settings,
                autoCorrectCandidate = autoCorrectCandidate,
                expansionLookup = expansionLookup,
                retroactiveLookup = retroactiveLookup,
                onWordCommitted = onWordCommitted,
                onSentenceBoundary = onSentenceBoundary,
                onAutoCorrectApplied = onAutoCorrectApplied,
            )
            KeyRole.ENTER -> {
                commitComposingWithOptionalCorrection(
                    bridge = bridge,
                    settings = settings,
                    autoCorrectCandidate = autoCorrectCandidate,
                    expansionLookup = expansionLookup,
                    onWordCommitted = onWordCommitted,
                    onAutoCorrectApplied = onAutoCorrectApplied,
                )
                bridge.sendEnterOrAction(snapshot.imeAction)
                if (snapshot.imeAction == ImeActionKind.ENTER) {
                    pendingUndo?.let { undo ->
                        pendingUndo = undo.copy(committedText = undo.committedText + "\n")
                    }
                }
                val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
                snapshot = snapshot.copy(shiftState = nextShift, composingWord = "")
            }
            KeyRole.LETTER -> handleLetter(key, bridge, settings)
            KeyRole.NUMBER, KeyRole.PUNCTUATION -> handleSymbolOrPunctuation(
                text = key.resolvedOutput(snapshot.shiftState, snapshot.page),
                bridge = bridge,
                settings = settings,
                autoCorrectCandidate = autoCorrectCandidate,
                expansionLookup = expansionLookup,
                retroactiveLookup = retroactiveLookup,
                onWordCommitted = onWordCommitted,
                onSentenceBoundary = onSentenceBoundary,
                onAutoCorrectApplied = onAutoCorrectApplied,
            )
            KeyRole.EMOJI, KeyRole.LANGUAGE_SWITCH -> {
                // Handled by IME UI layer.
            }
        }
        return snapshot
    }

    fun onPopupTextSelected(
        text: String,
        bridge: InputBridge,
        settings: KeyboardSettings,
        onSentenceBoundary: (beforeCursor: String) -> Unit = {},
    ): InputSnapshot {
        if (text.isEmpty()) return snapshot
        val out = if (snapshot.page == KeyboardPage.ALPHA && snapshot.shiftState != ShiftState.OFF && text.length == 1 && text[0].isLetter()) {
            text.uppercase()
        } else {
            text
        }
        if (out.length == 1 && (out[0].isLetter() || out[0] == '\'')) {
            appendComposingChar(out, bridge, settings)
        } else {
            finishComposition(bridge)
            pendingUndo = null
            bridge.commitText(out, 1)
            if (out.lastOrNull()?.let { it in SENTENCE_TERMINATORS } == true && settings.aiFixEnabled) {
                onSentenceBoundary(bridge.getTextBeforeCursor(320))
            }
            val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
            snapshot = snapshot.copy(shiftState = nextShift)
        }
        return snapshot
    }

    fun onShiftLongPress(): InputSnapshot {
        snapshot = snapshot.copy(
            shiftState = if (snapshot.shiftState == ShiftState.CAPS_LOCK) ShiftState.OFF else ShiftState.CAPS_LOCK
        )
        return snapshot
    }

    fun onSuggestionPicked(
        word: String,
        bridge: InputBridge,
        settings: KeyboardSettings,
        addTrailingSpace: Boolean = true,
        onWordCommitted: (String) -> Unit = {},
        onSwipeReplaced: (String) -> Unit = {},
    ): InputSnapshot {
        val original = snapshot.composingWord
        val suffix = if (addTrailingSpace) " " else ""
        val swipeUndo = pendingUndo?.takeIf {
            original.isEmpty() && it.kind == UndoKind.SWIPE_COMMIT
        }

        // The suggestion strip still shows alternatives after a swipe committed its top choice.
        // Replace that exact committed chunk instead of treating the alternative as next-word text.
        if (swipeUndo != null) {
            val before = bridge.getTextBeforeCursor(swipeUndo.committedText.length + 2)
            if (before.endsWith(swipeUndo.committedText)) {
                val previousWord = swipeUndo.committedText.trim()
                val cased = applyCasingFromOriginal(word, previousWord, snapshot.shiftState)
                val leadingSpace = swipeUndo.committedText.takeWhile { it == ' ' }
                val replacement = leadingSpace + cased + suffix
                bridge.deleteSurroundingText(swipeUndo.committedText.length, 0)
                bridge.commitText(replacement, 1)
                pendingUndo = PendingUndoReplacement(
                    committedText = replacement,
                    originalText = swipeUndo.committedText,
                    restoreComposing = false,
                    kind = UndoKind.SWIPE_COMMIT,
                )
                if (!snapshot.isPrivateField) onSwipeReplaced(cased)
                val nextShift = if (snapshot.shiftState == ShiftState.CAPS_LOCK) {
                    ShiftState.CAPS_LOCK
                } else {
                    computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, ShiftState.OFF)
                }
                snapshot = snapshot.copy(composingWord = "", shiftState = nextShift)
                return snapshot
            }
        }

        val cased = applyCasingFromOriginal(word, original, snapshot.shiftState)
        if (original.isNotEmpty()) {
            bridge.commitText(cased + suffix, 1)
            pendingUndo = PendingUndoReplacement(
                committedText = cased + suffix,
                originalText = original,
                restoreComposing = true,
                kind = UndoKind.SUGGESTION_PICK,
            )
        } else {
            // Next-word prediction (no active composing word): insert smart space if needed.
            val before = bridge.getTextBeforeCursor(2)
            val needsLeadingSpace = before.isNotEmpty() && !before.last().isWhitespace() && before.last() != '(' && before.last() != '"'
            val toCommit = (if (needsLeadingSpace) " " else "") + cased + suffix
            bridge.commitText(toCommit, 1)
            pendingUndo = PendingUndoReplacement(
                committedText = toCommit,
                originalText = "",
                restoreComposing = false,
            )
        }
        if (!snapshot.isPrivateField) {
            onWordCommitted(cased)
        }
        val nextShift = if (snapshot.shiftState == ShiftState.CAPS_LOCK) {
            ShiftState.CAPS_LOCK
        } else {
            computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, ShiftState.OFF)
        }
        snapshot = snapshot.copy(composingWord = "", shiftState = nextShift)
        return snapshot
    }

    fun onSwipeWordCommitted(
        word: String,
        bridge: InputBridge,
        settings: KeyboardSettings,
        onWordCommitted: (String) -> Unit = {},
        beforeCommit: (EditorSnapshot?) -> Boolean = { true },
    ): SwipeControllerWriteResult {
        if (word.isBlank()) return SwipeControllerWriteResult(snapshot, false, null, null)
        // Reject stale work before finishing a composition, then revalidate after every read and
        // immediately before the actual insert. The post-write delta must match this exact commit.
        if (!beforeCommit(bridge.captureEditorSnapshot())) {
            return SwipeControllerWriteResult(snapshot, false, null, null)
        }
        finishComposition(bridge)
        val cased = when (snapshot.shiftState) {
            ShiftState.CAPS_LOCK -> word.uppercase()
            ShiftState.ONCE -> word.replaceFirstChar { it.uppercaseChar() }
            ShiftState.OFF -> word
        }
        val before = bridge.getTextBeforeCursor(2)
        val needsLeadingSpace = before.isNotEmpty() && !before.last().isWhitespace() && before.last() !in "(\"'/"
        val commit = (if (needsLeadingSpace) " " else "") + cased
        val preWrite = bridge.captureEditorSnapshot()
        if (!beforeCommit(preWrite)) {
            return SwipeControllerWriteResult(snapshot, false, preWrite, null)
        }
        bridge.commitText(commit, 1)
        val postWrite = bridge.captureEditorSnapshot()
        val verifiedSync = EditorWriteDelta.expectedInsertion(preWrite, postWrite, commit)
        // Async custom editors (Flutter, React Native, WebViews, Hermes Mobile) often echo
        // commitText on the next UI frame, so reading 0.05ms later still returns preWrite unchanged.
        // Accept an unchanged context-fallback snapshot as a valid async write while passing null
        // postWriteSnapshot so queued gestures re-read fresh state.
        val acceptedAsync = !verifiedSync &&
            preWrite != null && !preWrite.isComplete && preWrite.isContextVerified &&
            (postWrite == null || postWrite == preWrite)
        if (!verifiedSync && !acceptedAsync) {
            return SwipeControllerWriteResult(snapshot, false, preWrite, postWrite)
        }
        pendingUndo = PendingUndoReplacement(
            committedText = commit,
            originalText = "",
            restoreComposing = false,
            kind = UndoKind.SWIPE_COMMIT,
        )
        if (!snapshot.isPrivateField) {
            onWordCommitted(cased)
        }
        val nextShift = if (snapshot.shiftState == ShiftState.CAPS_LOCK) {
            ShiftState.CAPS_LOCK
        } else {
            ShiftState.OFF
        }
        snapshot = snapshot.copy(composingWord = "", shiftState = nextShift)
        return SwipeControllerWriteResult(
            snapshot = snapshot,
            wrote = true,
            preWriteSnapshot = preWrite,
            postWriteSnapshot = if (verifiedSync) postWrite else null,
        )
    }

    fun onSpacebarCursorMove(deltaChars: Int, bridge: InputBridge) {
        if (deltaChars == 0) return
        finishComposition(bridge)
        pendingUndo = null
        bridge.moveCursorBy(deltaChars)
    }

    /**
     * Deletes one word backward (used by Backspace long-hold acceleration & Backspace swipe-left).
     * Remembers the deleted chunk so the suggestion strip can offer an instant "Undo delete" chip.
     */
    fun deleteWordBackward(bridge: InputBridge, settings: KeyboardSettings): String? {
        finishComposition(bridge)
        pendingUndo = null
        val selected = bridge.getSelectedText()
        if (!selected.isNullOrEmpty()) {
            bridge.commitText("", 1)
            rememberDeleted(selected)
            return selected
        }
        val before = bridge.getTextBeforeCursor(120)
        if (before.isEmpty()) return null

        var i = before.length
        // Skip trailing spaces first
        while (i > 0 && before[i - 1].isWhitespace() && before[i - 1] != '\n') i--
        // Then delete one contiguous word or punctuation run
        if (i > 0 && before[i - 1] == '\n') {
            i--
        } else {
            val wordChar = i > 0 && (before[i - 1].isLetterOrDigit() || before[i - 1] == '\'')
            while (i > 0) {
                val c = before[i - 1]
                if (c.isWhitespace()) break
                val isWord = c.isLetterOrDigit() || c == '\''
                if (isWord != wordChar) break
                i--
            }
        }
        val deleteCount = before.length - i
        if (deleteCount <= 0) return null
        val deleted = before.substring(i)
        bridge.deleteSurroundingText(deleteCount, 0)
        rememberDeleted(deleted)
        val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
        snapshot = snapshot.copy(shiftState = nextShift, composingWord = "")
        return deleted
    }

    fun restoreLastDeleted(bridge: InputBridge): Boolean {
        val text = snapshot.lastDeletedText ?: return false
        bridge.commitText(text, 1)
        snapshot = snapshot.copy(canUndoSwipeDelete = false, lastDeletedText = null)
        return true
    }

    /**
     * One-tap look-back error recovery: safely replaces [wrongWord] + [trailingSep] directly
     * before the cursor with [replacementWord] (preserving original casing) and arms 1-tap Backspace undo.
     */
    fun applyLookBackFix(
        wrongWord: String,
        replacementWord: String,
        trailingSep: String,
        bridge: InputBridge,
        settings: KeyboardSettings,
        onWordCommitted: (String) -> Unit = {},
    ): Boolean {
        if (snapshot.isPrivateField || snapshot.composingWord.isNotEmpty()) return false
        if (wrongWord.isBlank() || replacementWord.isBlank()) return false
        val target = wrongWord + trailingSep
        val before = bridge.getTextBeforeCursor(target.length + 4)
        if (!before.endsWith(target)) return false
        val cased = applyCasingFromOriginal(replacementWord, wrongWord, ShiftState.OFF)
        val committed = cased + trailingSep
        bridge.deleteSurroundingText(target.length, 0)
        bridge.commitText(committed, 1)
        pendingUndo = PendingUndoReplacement(
            committedText = committed,
            originalText = target,
            restoreComposing = false,
            kind = UndoKind.LOOK_BACK_FIX,
        )
        onWordCommitted(cased)
        val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
        snapshot = snapshot.copy(composingWord = "", shiftState = nextShift)
        return true
    }

    /**
     * Inline `@agent prompt` replacement: verifies the exact trigger text right before the cursor,
     * swaps it cleanly in code points, and arms 1-tap Backspace undo back to the original `@agent ...` text.
     */
    fun applyInlineAgentReplace(
        triggerSuffix: String,
        answer: String,
        bridge: InputBridge,
    ): Boolean {
        if (snapshot.isPrivateField || triggerSuffix.isBlank() || answer.isBlank()) return false
        finishComposition(bridge)
        val before = bridge.getTextBeforeCursor(triggerSuffix.length + 8)
        if (!before.endsWith(triggerSuffix)) return false
        val codePoints = triggerSuffix.codePointCount(0, triggerSuffix.length)
        bridge.deleteSurroundingTextInCodePoints(codePoints, 0)
        bridge.commitText(answer, 1)
        pendingUndo = PendingUndoReplacement(
            committedText = answer,
            originalText = triggerSuffix,
            restoreComposing = false,
            kind = UndoKind.INLINE_AGENT,
        )
        snapshot = snapshot.copy(composingWord = "")
        return true
    }

    fun dismissDeleteUndo() {
        if (snapshot.canUndoSwipeDelete) {
            snapshot = snapshot.copy(canUndoSwipeDelete = false, lastDeletedText = null)
        }
    }

    fun recordUndoPoint(bridge: InputBridge) {
        if (snapshot.isPrivateField) return
        val before = bridge.getTextBeforeCursor(400)
        if (undoBuffer.lastOrNull() != before) {
            undoBuffer.addLast(before)
            if (undoBuffer.size > 30) undoBuffer.removeFirst()
            redoBuffer.clear()
        }
    }

    fun performUndo(bridge: InputBridge): Boolean {
        if (snapshot.isPrivateField) return false
        val current = bridge.getTextBeforeCursor(400)
        while (undoBuffer.lastOrNull() == current) {
            undoBuffer.removeLast()
        }
        val previous = undoBuffer.removeLastOrNull() ?: return false
        finishComposition(bridge)
        redoBuffer.addLast(current)
        bridge.deleteSurroundingText(current.length, 0)
        bridge.commitText(previous, 1)
        snapshot = snapshot.copy(composingWord = "")
        return true
    }

    fun performRedo(bridge: InputBridge): Boolean {
        if (snapshot.isPrivateField) return false
        val current = bridge.getTextBeforeCursor(400)
        while (redoBuffer.lastOrNull() == current) {
            redoBuffer.removeLast()
        }
        val next = redoBuffer.removeLastOrNull() ?: return false
        finishComposition(bridge)
        undoBuffer.addLast(current)
        bridge.deleteSurroundingText(current.length, 0)
        bridge.commitText(next, 1)
        snapshot = snapshot.copy(composingWord = "")
        return true
    }

    private fun handleShiftTap() {
        val now = clockMs()
        val next = when (snapshot.shiftState) {
            ShiftState.OFF -> ShiftState.ONCE
            ShiftState.ONCE -> {
                if (now - lastShiftTapMs <= DOUBLE_TAP_WINDOW_MS) {
                    ShiftState.CAPS_LOCK
                } else {
                    ShiftState.OFF
                }
            }
            ShiftState.CAPS_LOCK -> ShiftState.OFF
        }
        lastShiftTapMs = now
        snapshot = snapshot.copy(shiftState = next)
    }

    private fun handleLetter(key: KeySpec, bridge: InputBridge, settings: KeyboardSettings) {
        val out = key.resolvedOutput(snapshot.shiftState, snapshot.page)
        appendComposingChar(out, bridge, settings)
    }

    private fun appendComposingChar(out: String, bridge: InputBridge, settings: KeyboardSettings) {
        val afterSwipeCommit = pendingUndo?.kind == UndoKind.SWIPE_COMMIT && snapshot.composingWord.isEmpty()
        pendingUndo = null
        dismissDeleteUndo()
        // Auto-space when tapping a letter right after a swipe commit ("hello" + tap "w" -> "hello w"),
        // while keeping punctuation tight ("hello" + "." -> "hello.").
        if (afterSwipeCommit && out.length == 1 && out[0].isLetter() && snapshot.fieldContext == FieldContext.NORMAL) {
            val before = bridge.getTextBeforeCursor(2)
            if (before.isNotEmpty() && !before.last().isWhitespace() && before.last() !in "(\"'/") {
                bridge.commitText(" ", 1)
            }
        }
        val useComposing = settings.showSuggestions &&
            snapshot.fieldContext == FieldContext.NORMAL &&
            !snapshot.isPrivateField

        if (useComposing) {
            val nextWord = snapshot.composingWord + out
            bridge.setComposingText(nextWord, 1)
            val nextShift = if (snapshot.shiftState == ShiftState.ONCE) ShiftState.OFF else snapshot.shiftState
            snapshot = snapshot.copy(composingWord = nextWord, shiftState = nextShift)
        } else {
            bridge.commitText(out, 1)
            val nextShift = if (snapshot.shiftState == ShiftState.ONCE) ShiftState.OFF else snapshot.shiftState
            snapshot = snapshot.copy(composingWord = "", shiftState = nextShift)
        }
    }

    private fun handleSpace(
        bridge: InputBridge,
        settings: KeyboardSettings,
        autoCorrectCandidate: String?,
        expansionLookup: (String) -> String?,
        retroactiveLookup: (String, String) -> String?,
        onWordCommitted: (String, Boolean) -> Unit,
        onSentenceBoundary: (String) -> Unit,
        onAutoCorrectApplied: (String) -> Unit,
    ) {
        val now = clockMs()
        dismissDeleteUndo()

        // 1. Check active composing word (text expansion -> autocorrect -> plain commit)
        val hadComposing = snapshot.composingWord.isNotEmpty()
        if (hadComposing) {
            val original = snapshot.composingWord
            val expanded = if (!snapshot.isPrivateField) expansionLookup(original) else null
            when {
                expanded != null -> {
                    val commit = "$expanded "
                    bridge.commitText(commit, 1)
                    pendingUndo = PendingUndoReplacement(commit, original, restoreComposing = true, kind = UndoKind.EXPANSION)
                    snapshot = snapshot.copy(composingWord = "")
                }
                settings.autoCorrect && !snapshot.isPrivateField && !autoCorrectCandidate.isNullOrBlank() &&
                    !autoCorrectCandidate.equals(original, ignoreCase = false) &&
                    original.lowercase() != lastUndoneOriginalWord -> {
                    val cased = applyCasingFromOriginal(autoCorrectCandidate, original, ShiftState.OFF)
                    val commit = "$cased "
                    bridge.commitText(commit, 1)
                    pendingUndo = PendingUndoReplacement(commit, original, restoreComposing = true, kind = UndoKind.AUTO_CORRECT)
                    lastUndoneOriginalWord = null
                    if (!snapshot.isPrivateField) onWordCommitted(cased, true)
                    onAutoCorrectApplied(cased)
                    snapshot = snapshot.copy(composingWord = "")
                }
                else -> {
                    bridge.commitText("$original ", 1)
                    pendingUndo = null
                    lastUndoneOriginalWord = null
                    val retroApplied = if (settings.autoCorrect && !snapshot.isPrivateField) {
                        tryRetroactiveRepair(
                            committedWord = original,
                            trailingSep = " ",
                            bridge = bridge,
                            retroactiveLookup = retroactiveLookup,
                            onAutoCorrectApplied = onAutoCorrectApplied,
                        )
                    } else {
                        false
                    }
                    if (!snapshot.isPrivateField) onWordCommitted(original, retroApplied)
                    snapshot = snapshot.copy(composingWord = "")
                }
            }
            lastSpaceTapMs = now
            val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
            snapshot = snapshot.copy(shiftState = nextShift)
            return
        }

        // 2. Double-space to period (e.g. "hello  " -> "hello. ")
        if (settings.doubleSpacePeriod &&
            snapshot.fieldContext == FieldContext.NORMAL &&
            now - lastSpaceTapMs <= DOUBLE_SPACE_WINDOW_MS
        ) {
            val before = bridge.getTextBeforeCursor(4)
            if (before.length >= 2 && before.last() == ' ' && before[before.length - 2].isLetterOrDigit()) {
                bridge.deleteSurroundingText(1, 0)
                bridge.commitText(". ", 1)
                pendingUndo = PendingUndoReplacement(". ", "  ", restoreComposing = false, kind = UndoKind.DOUBLE_SPACE)
                lastSpaceTapMs = 0L
                val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
                snapshot = snapshot.copy(shiftState = nextShift)
                if (settings.aiFixEnabled) {
                    onSentenceBoundary(bridge.getTextBeforeCursor(320))
                }
                return
            }
        }

        // 3. Plain space (also check non-composing text expansion & autocorrect fallback for
        // editors like Facebook/Discord/WebViews that strip active composing spans mid-word!)
        if (!snapshot.isPrivateField) {
            val tailWord = extractTrailingWord(bridge.getTextBeforeCursor(40))
            val expanded = if (tailWord.isNotEmpty()) expansionLookup(tailWord) else null
            if (expanded != null) {
                bridge.deleteSurroundingText(tailWord.length, 0)
                val commit = "$expanded "
                bridge.commitText(commit, 1)
                pendingUndo = PendingUndoReplacement(commit, tailWord, restoreComposing = false, kind = UndoKind.EXPANSION)
                lastUndoneOriginalWord = null
                lastSpaceTapMs = now
                val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
                snapshot = snapshot.copy(shiftState = nextShift)
                return
            }
            if (tailWord.isNotEmpty() && settings.autoCorrect &&
                !autoCorrectCandidate.isNullOrBlank() &&
                !autoCorrectCandidate.equals(tailWord, ignoreCase = false) &&
                tailWord.lowercase() != lastUndoneOriginalWord
            ) {
                val cased = applyCasingFromOriginal(autoCorrectCandidate, tailWord, ShiftState.OFF)
                bridge.deleteSurroundingText(tailWord.length, 0)
                val commit = "$cased "
                bridge.commitText(commit, 1)
                pendingUndo = PendingUndoReplacement(commit, tailWord, restoreComposing = false, kind = UndoKind.AUTO_CORRECT)
                lastUndoneOriginalWord = null
                onWordCommitted(cased, true)
                onAutoCorrectApplied(cased)
                lastSpaceTapMs = now
                val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
                snapshot = snapshot.copy(shiftState = nextShift)
                return
            }
        }

        pendingUndo = null
        lastUndoneOriginalWord = null
        bridge.commitText(" ", 1)
        lastSpaceTapMs = now
        if (settings.aiFixEnabled) {
            val before = bridge.getTextBeforeCursor(320)
            if (before.trimEnd().lastOrNull()?.let { it in SENTENCE_TERMINATORS } == true) {
                onSentenceBoundary(before)
            }
        }
        val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
        snapshot = snapshot.copy(shiftState = nextShift)
    }

    private fun handleSymbolOrPunctuation(
        text: String,
        bridge: InputBridge,
        settings: KeyboardSettings,
        autoCorrectCandidate: String?,
        expansionLookup: (String) -> String?,
        retroactiveLookup: (String, String) -> String?,
        onWordCommitted: (String, Boolean) -> Unit,
        onSentenceBoundary: (String) -> Unit,
        onAutoCorrectApplied: (String) -> Unit,
    ) {
        dismissDeleteUndo()
        // Apostrophe inside a word stays part of composing word (e.g. "don't", "I'm").
        if (text == "'" && snapshot.composingWord.isNotEmpty() && snapshot.composingWord.last().isLetter()) {
            appendComposingChar(text, bridge, settings)
            return
        }

        val composingBefore = snapshot.composingWord
        val committed = commitComposingWithOptionalCorrection(
            bridge = bridge,
            settings = settings,
            autoCorrectCandidate = autoCorrectCandidate,
            expansionLookup = expansionLookup,
            onWordCommitted = onWordCommitted,
            onAutoCorrectApplied = onAutoCorrectApplied,
        )

        // Smart punctuation spacing: if a trailing space came from a suggestion/swipe right before
        // closing punctuation (., ! ? : ;), pull the punctuation tight against the word.
        if (text.length == 1 && text[0] in SMART_TIGHT_PUNCTUATION && snapshot.fieldContext == FieldContext.NORMAL) {
            val before = bridge.getTextBeforeCursor(3)
            if (before.length >= 2 && before.last() == ' ' && before[before.length - 2].isLetterOrDigit()) {
                bridge.deleteSurroundingText(1, 0)
                bridge.commitText("$text ", 1)
                pendingUndo?.let { undo ->
                    pendingUndo = undo.copy(committedText = undo.committedText + text + " ")
                }
                if (text[0] in SENTENCE_TERMINATORS && settings.aiFixEnabled) {
                    onSentenceBoundary(bridge.getTextBeforeCursor(320))
                }
                val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
                snapshot = snapshot.copy(shiftState = nextShift)
                return
            }
        }

        bridge.commitText(text, 1)
        pendingUndo?.let { undo ->
            pendingUndo = undo.copy(committedText = undo.committedText + text)
        }
        if (composingBefore.isNotEmpty() && committed == composingBefore && settings.autoCorrect && !snapshot.isPrivateField) {
            tryRetroactiveRepair(
                committedWord = committed,
                trailingSep = text,
                bridge = bridge,
                retroactiveLookup = retroactiveLookup,
                onAutoCorrectApplied = onAutoCorrectApplied,
            )
        }
        if (text.lastOrNull()?.let { it in SENTENCE_TERMINATORS } == true && settings.aiFixEnabled) {
            val before = bridge.getTextBeforeCursor(320)
            lastCommittedSentenceText = before
            onSentenceBoundary(before)
        }
        val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
        snapshot = snapshot.copy(shiftState = nextShift)
    }

    private fun handleBackspace(
        bridge: InputBridge,
        settings: KeyboardSettings,
        onUndoReverted: (PendingUndoReplacement) -> Unit = {},
    ) {
        // 1. One-tap undo of last autocorrect, expansion, double-space period, or swipe commit!
        val undo = pendingUndo
        if (undo != null) {
            val before = bridge.getTextBeforeCursor(undo.committedText.length + 2)
            if (before.endsWith(undo.committedText)) {
                pendingUndo = null
                bridge.deleteSurroundingText(undo.committedText.length, 0)
                if (undo.originalText.isNotEmpty()) {
                    if (undo.restoreComposing) {
                        bridge.setComposingText(undo.originalText, 1)
                        snapshot = snapshot.copy(composingWord = undo.originalText)
                    } else {
                        bridge.commitText(undo.originalText, 1)
                    }
                }
                if (undo.kind == UndoKind.AUTO_CORRECT && undo.originalText.isNotEmpty()) {
                    lastUndoneOriginalWord = undo.originalText.lowercase()
                }
                onUndoReverted(undo)
                val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
                snapshot = snapshot.copy(shiftState = nextShift)
                return
            } else {
                pendingUndo = null
            }
        }

        // 2. If composing a word, trim one character from composition
        if (snapshot.composingWord.isNotEmpty()) {
            val trimmed = snapshot.composingWord.dropLast(1)
            if (trimmed.isEmpty()) {
                bridge.commitText("", 1)
            } else {
                bridge.setComposingText(trimmed, 1)
            }
            val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
            snapshot = snapshot.copy(composingWord = trimmed, shiftState = nextShift)
            return
        }

        // 3. Normal single-codepoint / selection delete
        val selected = bridge.getSelectedText()
        if (!selected.isNullOrEmpty()) {
            bridge.commitText("", 1)
        } else {
            bridge.deleteSurroundingTextInCodePoints(1, 0)
        }
        val nextShift = computeAutoShift(bridge, snapshot.fieldContext, settings.autoCapitalize, snapshot.shiftState)
        snapshot = snapshot.copy(shiftState = nextShift)
    }

    private fun commitComposingWithOptionalCorrection(
        bridge: InputBridge,
        settings: KeyboardSettings,
        autoCorrectCandidate: String?,
        expansionLookup: (String) -> String?,
        onWordCommitted: (String, Boolean) -> Unit,
        onAutoCorrectApplied: (String) -> Unit = {},
    ): String {
        val original = snapshot.composingWord
        if (original.isEmpty()) {
            pendingUndo = null
            return ""
        }
        val expanded = if (!snapshot.isPrivateField) expansionLookup(original) else null
        val finalWord = when {
            expanded != null -> expanded
            settings.autoCorrect && !snapshot.isPrivateField && !autoCorrectCandidate.isNullOrBlank() &&
                !autoCorrectCandidate.equals(original, ignoreCase = false) ->
                applyCasingFromOriginal(autoCorrectCandidate, original, ShiftState.OFF)
            else -> original
        }
        val wasAutoCorrected = finalWord != original && expanded == null && !snapshot.isPrivateField
        pendingUndo = if (wasAutoCorrected) {
            PendingUndoReplacement(
                committedText = finalWord,
                originalText = original,
                restoreComposing = true,
                kind = UndoKind.AUTO_CORRECT,
            )
        } else {
            null
        }
        bridge.commitText(finalWord, 1)
        if (!snapshot.isPrivateField) onWordCommitted(finalWord, wasAutoCorrected)
        if (wasAutoCorrected) onAutoCorrectApplied(finalWord)
        snapshot = snapshot.copy(composingWord = "")
        return finalWord
    }

    /**
     * Retroactively repairs the previous word once the following word disambiguates it
     * (e.g., "taking about " -> "talking about "), with full 1-tap Backspace undo.
     */
    private fun tryRetroactiveRepair(
        committedWord: String,
        trailingSep: String,
        bridge: InputBridge,
        retroactiveLookup: (String, String) -> String?,
        onAutoCorrectApplied: (String) -> Unit,
    ): Boolean {
        val suffix = committedWord + trailingSep
        val before = bridge.getTextBeforeCursor(suffix.length + 40)
        if (!before.endsWith(suffix)) return false
        val beforeCur = before.dropLast(suffix.length)
        // Previous word must be separated by a single space (same clause, not after punctuation/newline)
        if (!beforeCur.endsWith(" ")) return false
        val withoutSpace = beforeCur.dropLast(1)
        val prevWord = extractTrailingWord(withoutSpace)
        if (prevWord.length < 3 || !prevWord.all { it.isLetter() || it == '\'' }) return false
        val startIdx = withoutSpace.length - prevWord.length
        if (startIdx > 0 && withoutSpace[startIdx - 1] !in charArrayOf(' ', '\n', '\t', '(', '"')) return false

        val replacement = retroactiveLookup(prevWord, committedWord) ?: return false
        if (replacement.equals(prevWord, ignoreCase = true)) return false
        val cased = applyCasingFromOriginal(replacement, prevWord, ShiftState.OFF)
        val oldChunk = "$prevWord $suffix"
        val newChunk = "$cased $suffix"
        if (!before.endsWith(oldChunk)) return false

        bridge.deleteSurroundingText(oldChunk.length, 0)
        bridge.commitText(newChunk, 1)
        pendingUndo = PendingUndoReplacement(
            committedText = newChunk,
            originalText = oldChunk,
            restoreComposing = false,
            kind = UndoKind.AUTO_CORRECT,
        )
        onAutoCorrectApplied(cased)
        return true
    }

    private fun finishComposition(bridge: InputBridge) {
        if (snapshot.composingWord.isNotEmpty()) {
            bridge.finishComposingText()
            snapshot = snapshot.copy(composingWord = "")
        }
    }

    private fun rememberDeleted(deleted: String) {
        if (deleted.isBlank()) return
        val combined = (deleted + (snapshot.lastDeletedText ?: "")).take(240)
        snapshot = snapshot.copy(canUndoSwipeDelete = true, lastDeletedText = combined)
    }

    private fun computeAutoShift(
        bridge: InputBridge?,
        fieldContext: FieldContext,
        autoCapitalize: Boolean,
        currentShift: ShiftState,
    ): ShiftState {
        if (currentShift == ShiftState.CAPS_LOCK) return ShiftState.CAPS_LOCK
        if (!autoCapitalize) return ShiftState.OFF
        if (fieldContext != FieldContext.NORMAL) return ShiftState.OFF
        val before = bridge?.getTextBeforeCursor(8) ?: ""
        return if (shouldAutoCapitalize(before)) ShiftState.ONCE else ShiftState.OFF
    }

    companion object {
        private const val DOUBLE_TAP_WINDOW_MS = 380L
        private const val DOUBLE_SPACE_WINDOW_MS = 450L
        private val SENTENCE_TERMINATORS = charArrayOf('.', '!', '?', '…')
        private val SMART_TIGHT_PUNCTUATION = charArrayOf('.', ',', '!', '?', ':', ';')

        fun shouldAutoCapitalize(beforeCursor: String): Boolean {
            if (beforeCursor.isEmpty()) return true
            if (beforeCursor.last() == '\n') return true
            if (beforeCursor.last().isWhitespace()) {
                val trimmed = beforeCursor.trimEnd { it == ' ' || it == '\t' }
                if (trimmed.isEmpty() || trimmed.last() == '\n') return true
                if (trimmed.last() in SENTENCE_TERMINATORS) return true
            }
            return false
        }

        fun applyCasingFromOriginal(
            candidate: String,
            original: String,
            shiftState: ShiftState,
        ): String {
            if (candidate.isEmpty()) return candidate
            if (shiftState == ShiftState.CAPS_LOCK) return candidate.uppercase()
            if (original.length > 1 && original.all { !it.isLetter() || it.isUpperCase() }) {
                return candidate.uppercase()
            }
            if (original.firstOrNull()?.isUpperCase() == true || shiftState == ShiftState.ONCE) {
                return candidate.replaceFirstChar { it.uppercaseChar() }
            }
            return candidate
        }

        private fun extractTrailingWord(beforeCursor: String): String {
            var i = beforeCursor.length
            while (i > 0 && (beforeCursor[i - 1].isLetterOrDigit() || beforeCursor[i - 1] == '\'')) {
                i--
            }
            return beforeCursor.substring(i)
        }
    }
}
