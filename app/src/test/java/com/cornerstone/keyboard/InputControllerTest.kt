package com.cornerstone.keyboard

import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.ime.EditorSnapshot
import com.cornerstone.keyboard.ime.InputBridge
import com.cornerstone.keyboard.ime.InputController
import com.cornerstone.keyboard.layout.FieldContext
import com.cornerstone.keyboard.layout.ImeActionKind
import com.cornerstone.keyboard.layout.KeyRole
import com.cornerstone.keyboard.layout.KeySpec
import com.cornerstone.keyboard.layout.KeyboardPage
import com.cornerstone.keyboard.layout.ShiftState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private open class FakeInputBridge(initialText: String = "") : InputBridge {
    private val buf = StringBuilder(initialText)
    var cursor: Int = initialText.length
    private var composingStart: Int = -1
    private var composingEnd: Int = -1
    var lastAction: ImeActionKind? = null

    val fullText: String get() = buf.toString()

    override fun getTextBeforeCursor(maxChars: Int): String {
        val start = (cursor - maxChars).coerceAtLeast(0)
        return buf.substring(start, cursor)
    }

    override fun getTextAfterCursor(maxChars: Int): String {
        val end = (cursor + maxChars).coerceAtMost(buf.length)
        return buf.substring(cursor, end)
    }

    override fun getSelectedText(): String? = null

    override fun captureEditorSnapshot(): EditorSnapshot = EditorSnapshot.create(
        selectionStart = cursor,
        selectionEnd = cursor,
        textBefore = getTextBeforeCursor(80),
        textAfter = getTextAfterCursor(80),
        extractedText = fullText,
        extractedStartOffset = 0,
        extractedPartialStartOffset = -1,
        extractedPartialEndOffset = -1,
    )

    override fun commitText(text: String, newCursorPosition: Int) {
        if (composingStart >= 0) {
            buf.replace(composingStart, composingEnd, text)
            cursor = composingStart + text.length
            composingStart = -1
            composingEnd = -1
        } else {
            buf.insert(cursor, text)
            cursor += text.length
        }
    }

    override fun setComposingText(text: String, newCursorPosition: Int) {
        if (composingStart >= 0) {
            buf.replace(composingStart, composingEnd, text)
            composingEnd = composingStart + text.length
            cursor = composingEnd
        } else {
            composingStart = cursor
            buf.insert(cursor, text)
            composingEnd = composingStart + text.length
            cursor = composingEnd
        }
    }

    override fun finishComposingText() {
        composingStart = -1
        composingEnd = -1
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
        val delStart = (cursor - beforeLength).coerceAtLeast(0)
        val delEnd = (cursor + afterLength).coerceAtMost(buf.length)
        buf.delete(delStart, delEnd)
        cursor = delStart
        composingStart = -1
        composingEnd = -1
    }

    override fun deleteSurroundingTextInCodePoints(beforeCodePoints: Int, afterCodePoints: Int) {
        var remaining = beforeCodePoints
        while (remaining > 0 && cursor > 0) {
            val prev = buf.codePointBefore(cursor)
            val charCount = Character.charCount(prev)
            buf.delete(cursor - charCount, cursor)
            cursor -= charCount
            remaining--
        }
    }

    override fun sendBackspaceKeyEvent() = deleteSurroundingTextInCodePoints(1, 0)
    override fun sendEnterOrAction(imeAction: ImeActionKind) {
        lastAction = imeAction
        if (imeAction == ImeActionKind.ENTER) commitText("\n", 1)
    }
    override fun moveCursorBy(deltaChars: Int) {
        cursor = (cursor + deltaChars).coerceIn(0, buf.length)
    }
    override fun selectAll() {}
    override fun performCut() {}
    override fun performCopy() {}
    override fun performPaste() {}
}

class InputControllerTest {

    private fun key(ch: String) = KeySpec(id = "k_$ch", label = ch, output = ch, role = KeyRole.LETTER)
    private val spaceKey = KeySpec(id = "space", label = " ", output = " ", role = KeyRole.SPACE)
    private val bkspKey = KeySpec(id = "backspace", label = "⌫", output = "", role = KeyRole.BACKSPACE)
    private val shiftKey = KeySpec(id = "shift", label = "⇧", output = "", role = KeyRole.SHIFT)

    @Test
    fun autoCapitalizeAndReleaseAfterFirstLetter() {
        val bridge = FakeInputBridge()
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = true)

        val s0 = ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        assertEquals(ShiftState.ONCE, s0.shiftState)

        val s1 = ctrl.onKeyPressed(key("h"), bridge, settings)
        assertEquals("H", bridge.fullText)
        assertEquals(ShiftState.OFF, s1.shiftState)

        ctrl.onKeyPressed(key("i"), bridge, settings)
        assertEquals("Hi", bridge.fullText)
    }

    @Test
    fun autocorrectCommitAndOneTapBackspaceUndo() {
        val bridge = FakeInputBridge()
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCorrect = true, autoCapitalize = false)

        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.onKeyPressed(key("t"), bridge, settings)
        ctrl.onKeyPressed(key("e"), bridge, settings)
        ctrl.onKeyPressed(key("h"), bridge, settings)
        assertEquals("teh", ctrl.snapshot.composingWord)

        // Space commits autocorrect "the "
        ctrl.onKeyPressed(spaceKey, bridge, settings, autoCorrectCandidate = "the")
        assertEquals("the ", bridge.fullText)

        // Single backspace immediately reverts to original typed "teh"
        ctrl.onKeyPressed(bkspKey, bridge, settings)
        assertEquals("teh", bridge.fullText)
        assertEquals("teh", ctrl.snapshot.composingWord)
    }

    @Test
    fun doubleSpaceInsertsPeriodAndReCapitalizes() {
        var now = 1000L
        val bridge = FakeInputBridge()
        val ctrl = InputController(clockMs = { now })
        val settings = KeyboardSettings(doubleSpacePeriod = true, autoCapitalize = true)

        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.onKeyPressed(key("h"), bridge, settings)
        ctrl.onKeyPressed(key("i"), bridge, settings)
        ctrl.onKeyPressed(spaceKey, bridge, settings)
        now += 150L
        val afterDouble = ctrl.onKeyPressed(spaceKey, bridge, settings)

        assertEquals("Hi. ", bridge.fullText)
        assertEquals(ShiftState.ONCE, afterDouble.shiftState)
    }

    @Test
    fun textExpansionWorksInNormalFieldsButBlockedInPasswordFields() {
        val expansions = mapOf("omw" to "On my way!")
        val settings = KeyboardSettings(autoCapitalize = false)

        val normalBridge = FakeInputBridge()
        val normalCtrl = InputController()
        normalCtrl.onStartField(normalBridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        "omw".forEach { normalCtrl.onKeyPressed(key(it.toString()), normalBridge, settings) }
        normalCtrl.onKeyPressed(spaceKey, normalBridge, settings, expansionLookup = { expansions[it] })
        assertEquals("On my way! ", normalBridge.fullText)

        val pwBridge = FakeInputBridge()
        val pwCtrl = InputController()
        val pwSnap = pwCtrl.onStartField(pwBridge, FieldContext.PASSWORD, ImeActionKind.ENTER, false, settings)
        assertTrue(pwSnap.isPrivateField)
        "omw".forEach { pwCtrl.onKeyPressed(key(it.toString()), pwBridge, settings) }
        pwCtrl.onKeyPressed(spaceKey, pwBridge, settings, expansionLookup = { expansions[it] })
        assertEquals("omw ", pwBridge.fullText)
    }

    @Test
    fun backspaceSwipeDeletesWordAndRestoresCleanly() {
        val bridge = FakeInputBridge("hello world")
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = false)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)

        val deleted = ctrl.deleteWordBackward(bridge, settings)
        assertEquals("world", deleted)
        assertEquals("hello ", bridge.fullText)
        assertTrue(ctrl.snapshot.canUndoSwipeDelete)

        assertTrue(ctrl.restoreLastDeleted(bridge))
        assertEquals("hello world", bridge.fullText)
        assertFalse(ctrl.snapshot.canUndoSwipeDelete)
    }

    @Test
    fun doubleTapShiftEnablesCapsLockAndNumberFieldOpensNumpad() {
        var now = 2000L
        val bridge = FakeInputBridge()
        val ctrl = InputController(clockMs = { now })
        val settings = KeyboardSettings(autoCapitalize = false)

        val numSnap = ctrl.onStartField(bridge, FieldContext.NUMBER, ImeActionKind.DONE, false, settings)
        assertEquals(KeyboardPage.NUMPAD, numSnap.page)

        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.onKeyPressed(shiftKey, bridge, settings)
        assertEquals(ShiftState.ONCE, ctrl.snapshot.shiftState)
        now += 180L
        ctrl.onKeyPressed(shiftKey, bridge, settings)
        assertEquals(ShiftState.CAPS_LOCK, ctrl.snapshot.shiftState)
    }

    @Test
    fun autocorrectCommittedWithPunctuationOrEnterHasOneTapUndo() {
        val punctuationBridge = FakeInputBridge()
        val punctuationCtrl = InputController()
        val settings = KeyboardSettings(autoCorrect = true, autoCapitalize = false)
        punctuationCtrl.onStartField(punctuationBridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        "teh".forEach { punctuationCtrl.onKeyPressed(key(it.toString()), punctuationBridge, settings) }
        punctuationCtrl.onKeyPressed(
            KeySpec(id = "period", label = ".", output = ".", role = KeyRole.PUNCTUATION),
            punctuationBridge,
            settings,
            autoCorrectCandidate = "the",
        )
        assertEquals("the.", punctuationBridge.fullText)
        punctuationCtrl.onKeyPressed(bkspKey, punctuationBridge, settings)
        assertEquals("teh", punctuationBridge.fullText)
        assertEquals("teh", punctuationCtrl.snapshot.composingWord)

        val enterBridge = FakeInputBridge()
        val enterCtrl = InputController()
        enterCtrl.onStartField(enterBridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        "teh".forEach { enterCtrl.onKeyPressed(key(it.toString()), enterBridge, settings) }
        enterCtrl.onKeyPressed(
            KeySpec(id = "enter", label = "↵", output = "", role = KeyRole.ENTER),
            enterBridge,
            settings,
            autoCorrectCandidate = "the",
        )
        assertEquals("the\n", enterBridge.fullText)
        enterCtrl.onKeyPressed(bkspKey, enterBridge, settings)
        assertEquals("teh", enterBridge.fullText)
        assertEquals("teh", enterCtrl.snapshot.composingWord)
    }

    @Test
    fun punctuationTightensAfterSuggestionEvenFollowingAnEarlierSpace() {
        val bridge = FakeInputBridge("earlier ")
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCorrect = true, autoCapitalize = false)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        "hell".forEach { ctrl.onKeyPressed(key(it.toString()), bridge, settings) }
        ctrl.onSuggestionPicked("hello", bridge, settings)
        ctrl.onKeyPressed(
            KeySpec(id = "period", label = ".", output = ".", role = KeyRole.PUNCTUATION),
            bridge,
            settings,
        )
        assertEquals("earlier hello. ", bridge.fullText)
    }

    @Test
    fun startingAnotherFieldResetsDoubleSpaceAndShiftTiming() {
        var now = 1_000L
        val ctrl = InputController(clockMs = { now })
        val settings = KeyboardSettings(doubleSpacePeriod = true, autoCapitalize = false)
        val firstBridge = FakeInputBridge()
        ctrl.onStartField(firstBridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.onKeyPressed(spaceKey, firstBridge, settings)

        now += 100L
        val secondBridge = FakeInputBridge("word ")
        ctrl.onStartField(secondBridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.onKeyPressed(spaceKey, secondBridge, settings)
        assertEquals("word  ", secondBridge.fullText)
    }

    @Test
    fun retroactiveContextRepairFixesPreviousWordAndSupportsOneTapUndo() {
        val bridge = FakeInputBridge("What are you even taking ")
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCorrect = true, autoCapitalize = false)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)

        "about".forEach { ctrl.onKeyPressed(key(it.toString()), bridge, settings) }
        ctrl.onKeyPressed(
            spaceKey,
            bridge,
            settings,
            retroactiveLookup = { prev, cur ->
                if (prev.equals("taking", true) && cur.equals("about", true)) "talking" else null
            },
        )
        assertEquals("What are you even talking about ", bridge.fullText)

        // Single backspace reverts retroactive repair cleanly
        ctrl.onKeyPressed(bkspKey, bridge, settings)
        assertEquals("What are you even taking about ", bridge.fullText)
    }

    @Test
    fun swipeAlternativeReplacesCommittedWordAndSupportsOneTapUndo() {
        val bridge = FakeInputBridge("say ")
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = false)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.onSwipeWordCommitted("hello", bridge, settings)
        assertEquals("say hello", bridge.fullText)

        var replacement: String? = null
        ctrl.onSuggestionPicked(
            word = "world",
            bridge = bridge,
            settings = settings,
            onSwipeReplaced = { replacement = it },
        )
        assertEquals("say world ", bridge.fullText)
        assertEquals("world", replacement)

        ctrl.onKeyPressed(bkspKey, bridge, settings)
        assertEquals("say hello", bridge.fullText)
    }

    @Test
    fun swipeAlternativePreservesLeadingSpaceAndSentenceCasing() {
        val bridge = FakeInputBridge("say")
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = false)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.onSwipeWordCommitted("hello", bridge, settings)
        ctrl.onSuggestionPicked("world", bridge, settings)
        assertEquals("say world ", bridge.fullText)
        ctrl.onKeyPressed(bkspKey, bridge, settings)
        assertEquals("say hello", bridge.fullText)

        val sentenceBridge = FakeInputBridge()
        val sentenceCtrl = InputController()
        val sentenceSettings = KeyboardSettings(autoCapitalize = true)
        sentenceCtrl.onStartField(sentenceBridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, sentenceSettings)
        sentenceCtrl.onSwipeWordCommitted("hi", sentenceBridge, sentenceSettings)
        assertEquals("Hi", sentenceBridge.fullText)
        sentenceCtrl.onSuggestionPicked("hello", sentenceBridge, sentenceSettings)
        assertEquals("Hello ", sentenceBridge.fullText)
    }

    @Test
    fun swipeAlternativeDoesNotEmitLearningCallbackInPrivateFields() {
        val bridge = FakeInputBridge()
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = false)
        ctrl.onStartField(bridge, FieldContext.PASSWORD, ImeActionKind.DONE, false, settings)
        ctrl.onSwipeWordCommitted("secret", bridge, settings)
        var learningCalls = 0
        ctrl.onSuggestionPicked(
            word = "other",
            bridge = bridge,
            settings = settings,
            onSwipeReplaced = { learningCalls++ },
        )
        assertEquals("other ", bridge.fullText)
        assertEquals(0, learningCalls)
    }

    @Test
    fun midFieldPrivacyToggleGatesSwipeAlternativeAndLearningCallbacks() {
        val bridge = FakeInputBridge()
        val ctrl = InputController()
        val normalSettings = KeyboardSettings(autoCapitalize = false, incognitoMode = false)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, normalSettings)

        var initialLearningCalls = 0
        ctrl.onSwipeWordCommitted(
            word = "hello",
            bridge = bridge,
            settings = normalSettings,
            onWordCommitted = { initialLearningCalls++ },
        )
        assertEquals(1, initialLearningCalls)

        // Simulate the service's mid-field incognito toggle before any further controller work.
        val privateSettings = normalSettings.copy(incognitoMode = true)
        ctrl.syncPrivacy(isPrivateField = true, isSensitiveField = false)
        var privateSwipeLearningCalls = 0
        val privateResult = ctrl.onSwipeWordCommitted(
            word = "world",
            bridge = bridge,
            settings = privateSettings,
            onWordCommitted = { privateSwipeLearningCalls++ },
        )
        assertTrue(privateResult.wrote)
        assertTrue(privateResult.snapshot.isPrivateField)
        assertEquals(0, privateSwipeLearningCalls)

        var privateAlternativeLearningCalls = 0
        val afterAlternative = ctrl.onSuggestionPicked(
            word = "there",
            bridge = bridge,
            settings = privateSettings,
            onSwipeReplaced = { privateAlternativeLearningCalls++ },
        )
        assertTrue(afterAlternative.isPrivateField)
        assertEquals(0, privateAlternativeLearningCalls)
        assertEquals("hello there ", bridge.fullText)
    }

    @Test
    fun staleSwipeIsRejectedAtFinalPreWriteGuardWithoutLearning() {
        val bridge = FakeInputBridge("say ")
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = false)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        var guardCalls = 0
        var learningCalls = 0

        val result = ctrl.onSwipeWordCommitted(
            word = "hello",
            bridge = bridge,
            settings = settings,
            onWordCommitted = { learningCalls++ },
            beforeCommit = {
                guardCalls++
                guardCalls == 1
            },
        )

        assertEquals(2, guardCalls)
        assertFalse(result.wrote)
        assertEquals("say ", bridge.fullText)
        assertEquals(0, learningCalls)
    }

    @Test
    fun letterTapAfterSwipeAutoInsertsSpaceWhilePunctuationStaysTight() {
        val bridge = FakeInputBridge()
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = false)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.onSwipeWordCommitted("hello", bridge, settings)
        assertEquals("hello", bridge.fullText)
        ctrl.onKeyPressed(key("w"), bridge, settings)
        ctrl.onKeyPressed(key("o"), bridge, settings)
        assertEquals("hello wo", bridge.fullText)

        val pBridge = FakeInputBridge()
        val pCtrl = InputController()
        pCtrl.onStartField(pBridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        pCtrl.onSwipeWordCommitted("hello", pBridge, settings)
        pCtrl.onKeyPressed(KeySpec(id = "period", label = ".", output = ".", role = KeyRole.PUNCTUATION), pBridge, settings)
        assertEquals("hello.", pBridge.fullText)
    }

    @Test
    fun nonComposingTailWordAutocorrectsAndUndoPreventsRepeatLoop() {
        val bridge = FakeInputBridge("hello teh")
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = false, autoCorrect = true)
        ctrl.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        // Composing word is empty (simulating Facebook/React/WebView stripping composing span)
        assertEquals("", ctrl.snapshot.composingWord)

        ctrl.onKeyPressed(
            KeySpec(id = "space", label = " ", output = " ", role = KeyRole.SPACE),
            bridge,
            settings,
            autoCorrectCandidate = "the",
        )
        assertEquals("hello the ", bridge.fullText)

        // One-tap Backspace undoes back to "teh"
        ctrl.onKeyPressed(KeySpec(id = "bksp", label = "⌫", output = "", role = KeyRole.BACKSPACE), bridge, settings)
        assertEquals("hello teh", bridge.fullText)

        // Pressing Space again must NOT re-autocorrect the exact word the user just undid!
        ctrl.onKeyPressed(
            KeySpec(id = "space", label = " ", output = " ", role = KeyRole.SPACE),
            bridge,
            settings,
            autoCorrectCandidate = "the",
        )
        assertEquals("hello teh ", bridge.fullText)
    }

    @Test
    fun asyncContextFallbackEditorStillRecordsSwipeCommit() {
        val staleContext = com.cornerstone.keyboard.ime.EditorSnapshot.createContextFallback(
            textBefore = "hey ",
            textAfter = "",
            hasSelection = false,
        )
        val committed = mutableListOf<String>()
        val asyncBridge = object : FakeInputBridge("hey ") {
            override fun captureEditorSnapshot(): com.cornerstone.keyboard.ime.EditorSnapshot = staleContext
            override fun commitText(text: String, newCursorPosition: Int) {
                committed.add(text)
            }
        }
        val ctrl = InputController()
        val settings = KeyboardSettings(autoCapitalize = false)
        ctrl.onStartField(asyncBridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)

        val result = ctrl.onSwipeWordCommitted("hello", asyncBridge, settings)
        assertTrue(result.wrote)
        assertEquals(listOf("hello"), committed)
        assertEquals(null, result.postWriteSnapshot)
    }

    @Test
    fun textEditUndoWorksOnFirstTapAndNeverLeaksAcrossFieldsOrPrivateMode() {
        val settings = KeyboardSettings(autoCapitalize = false)
        val appA = FakeInputBridge()
        val ctrl = InputController()
        ctrl.onStartField(appA, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.recordUndoPoint(appA)
        appA.commitText("hello ", 1)
        ctrl.recordUndoPoint(appA)
        appA.commitText("world ", 1)
        ctrl.recordUndoPoint(appA)

        // First undo tap must immediately step back from "hello world " to "hello " (not a no-op).
        assertTrue(ctrl.performUndo(appA))
        assertEquals("hello ", appA.fullText)
        assertTrue(ctrl.performRedo(appA))
        assertEquals("hello world ", appA.fullText)

        // Switching to a different field clears undo/redo history so App A text can never overwrite App B.
        val appB = FakeInputBridge("keep me")
        ctrl.onStartField(appB, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        assertFalse(ctrl.performUndo(appB))
        assertFalse(ctrl.performRedo(appB))
        assertEquals("keep me", appB.fullText)

        // Password/private fields never record undo history, and toggling incognito wipes existing history.
        val secret = FakeInputBridge("s3cr3t")
        ctrl.onStartField(secret, FieldContext.PASSWORD, ImeActionKind.DONE, false, settings)
        ctrl.recordUndoPoint(secret)
        secret.commitText("!", 1)
        ctrl.recordUndoPoint(secret)
        assertFalse(ctrl.performUndo(secret))
        assertEquals("s3cr3t!", secret.fullText)

        val normal = FakeInputBridge()
        ctrl.onStartField(normal, FieldContext.NORMAL, ImeActionKind.ENTER, false, settings)
        ctrl.recordUndoPoint(normal)
        normal.commitText("draft ", 1)
        ctrl.recordUndoPoint(normal)
        ctrl.syncPrivacy(isPrivateField = true, isSensitiveField = false)
        assertFalse(ctrl.performUndo(normal))
        assertEquals("draft ", normal.fullText)
    }

}
