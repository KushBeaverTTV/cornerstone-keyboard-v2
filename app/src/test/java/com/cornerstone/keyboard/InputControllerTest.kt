package com.cornerstone.keyboard

import com.cornerstone.keyboard.data.KeyboardSettings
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

private class FakeInputBridge(initialText: String = "") : InputBridge {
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
}
