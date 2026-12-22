package com.cornerstone.keyboard.ime

import android.inputmethodservice.InputMethodService
import android.os.Build
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.cornerstone.keyboard.layout.FieldContext
import com.cornerstone.keyboard.layout.ImeActionKind

/**
 * Production [InputBridge] backed by Android's [InputConnection].
 */
class AndroidInputBridge(
    private val serviceProvider: () -> InputMethodService,
    private val connectionProvider: () -> InputConnection?,
    private val writeBlocked: () -> Boolean = { false },
) : InputBridge {

    private val ic: InputConnection?
        get() = connectionProvider()

    private val beforeCache = TextBeforeCache { chars ->
        ic?.getTextBeforeCursor(chars, 0)?.toString().orEmpty()
    }

    /** Every write goes through here, so a write can never leave stale text in the cache. */
    private fun canWrite(): Boolean {
        beforeCache.invalidate()
        return !writeBlocked()
    }

    /** Share editor reads for one key press; see [TextBeforeCache]. */
    fun <T> keyPress(block: () -> T): T {
        beforeCache.begin()
        return try {
            block()
        } finally {
            beforeCache.end()
        }
    }

    /** Group edits so the app redraws once, instead of flashing between a delete and its insert. */
    fun <T> batchEdit(block: () -> T): T {
        val conn = ic
        conn?.beginBatchEdit()
        return try {
            block()
        } finally {
            conn?.endBatchEdit()
        }
    }

    override fun getTextBeforeCursor(maxChars: Int): String = beforeCache.read(maxChars)

    override fun getTextAfterCursor(maxChars: Int): String =
        ic?.getTextAfterCursor(maxChars, 0)?.toString().orEmpty()

    override fun getSelectedText(): String? =
        ic?.getSelectedText(0)?.toString()

    override fun captureEditorSnapshot(): EditorSnapshot? =
        captureEditorSnapshot(EditorSnapshot.CONTEXT_CHARS)

    fun captureEditorSnapshot(contextChars: Int): EditorSnapshot? {
        val conn = ic ?: return null
        val context = contextChars.coerceAtLeast(0)
        return try {
            val extracted = try {
                conn.getExtractedText(ExtractedTextRequest(), 0)
            } catch (_: Throwable) {
                null
            }
            val beforeSeq = conn.getTextBeforeCursor(context, 0)
            val afterSeq = conn.getTextAfterCursor(context, 0)
            if (extracted != null) {
                val validSel = extracted.selectionStart >= 0 && extracted.selectionEnd >= 0
                val selStart = if (validSel) extracted.startOffset + extracted.selectionStart else 0
                val selEnd = if (validSel) extracted.startOffset + extracted.selectionEnd else 0
                val isComplete = validSel && extracted.text != null && extracted.startOffset == 0 &&
                    extracted.partialStartOffset < 0 && extracted.partialEndOffset < 0
                if (isComplete) {
                    return EditorSnapshot.create(
                        selectionStart = selStart,
                        selectionEnd = selEnd,
                        textBefore = beforeSeq?.toString().orEmpty(),
                        textAfter = afterSeq?.toString().orEmpty(),
                        extractedText = extracted.text?.toString(),
                        extractedStartOffset = extracted.startOffset,
                        extractedPartialStartOffset = extracted.partialStartOffset,
                        extractedPartialEndOffset = extracted.partialEndOffset,
                        contextChars = context,
                    )
                }
                // Partial extracted text or negative selection indices (e.g. Flutter, React Native,
                // Discord, Messages, long notes): stay safely usable via surrounding-cursor context.
                val hasSelection = (validSel && selStart != selEnd) || !conn.getSelectedText(0).isNullOrEmpty()
                return EditorSnapshot.createContextFallback(
                    textBefore = beforeSeq?.toString().orEmpty(),
                    textAfter = afterSeq?.toString().orEmpty(),
                    hasSelection = hasSelection,
                    selectionStart = selStart.coerceAtLeast(0),
                    selectionEnd = if (hasSelection) selEnd.coerceAtLeast(selStart.coerceAtLeast(0) + 1) else selStart.coerceAtLeast(0),
                    contextChars = context,
                )
            }
            // Editors that return null from getExtractedText() (Chrome, WebViews, Compose, custom apps)
            // still allow safe context-verified writes using surrounding text / selection state.
            val hasSelection = !conn.getSelectedText(0).isNullOrEmpty()
            EditorSnapshot.createContextFallback(
                textBefore = beforeSeq?.toString().orEmpty(),
                textAfter = afterSeq?.toString().orEmpty(),
                hasSelection = hasSelection,
                contextChars = context,
            )
        } catch (_: Throwable) {
            null
        }
    }

    override fun commitText(text: String, newCursorPosition: Int) {
        if (!canWrite()) return
        ic?.commitText(text, newCursorPosition)
    }

    override fun setComposingText(text: String, newCursorPosition: Int) {
        if (!canWrite()) return
        ic?.setComposingText(text, newCursorPosition)
    }

    override fun finishComposingText() {
        if (!canWrite()) return
        ic?.finishComposingText()
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
        if (!canWrite() || (beforeLength <= 0 && afterLength <= 0)) return
        ic?.deleteSurroundingText(beforeLength, afterLength)
    }

    override fun deleteSurroundingTextInCodePoints(beforeCodePoints: Int, afterCodePoints: Int) {
        if (!canWrite() || (beforeCodePoints <= 0 && afterCodePoints <= 0)) return
        val conn = ic ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val ok = conn.deleteSurroundingTextInCodePoints(beforeCodePoints, afterCodePoints)
            if (!ok) {
                sendBackspaceKeyEvent()
            }
        } else {
            conn.deleteSurroundingText(beforeCodePoints, afterCodePoints)
        }
    }

    override fun sendBackspaceKeyEvent() {
        if (!canWrite()) return
        val conn = ic ?: return
        conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
    }

    override fun sendEnterOrAction(imeAction: ImeActionKind) {
        if (!canWrite()) return
        val conn = ic ?: return
        val editorAction = when (imeAction) {
            ImeActionKind.GO -> EditorInfo.IME_ACTION_GO
            ImeActionKind.SEARCH -> EditorInfo.IME_ACTION_SEARCH
            ImeActionKind.SEND -> EditorInfo.IME_ACTION_SEND
            ImeActionKind.NEXT -> EditorInfo.IME_ACTION_NEXT
            ImeActionKind.DONE -> EditorInfo.IME_ACTION_DONE
            ImeActionKind.ENTER -> null
        }
        if (editorAction != null) {
            val handled = conn.performEditorAction(editorAction)
            if (!handled) {
                serviceProvider().sendDefaultEditorAction(true)
            }
        } else {
            conn.commitText("\n", 1)
        }
    }

    override fun moveCursorBy(deltaChars: Int) {
        if (!canWrite()) return
        val conn = ic ?: return
        if (deltaChars == 0) return
        val keyCode = if (deltaChars > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        val steps = kotlin.math.abs(deltaChars).coerceAtMost(24)
        repeat(steps) {
            conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    override fun selectAll() {
        if (!canWrite()) return
        ic?.performContextMenuAction(android.R.id.selectAll)
    }

    override fun performCut() {
        if (!canWrite()) return
        ic?.performContextMenuAction(android.R.id.cut)
    }

    override fun performCopy() {
        beforeCache.invalidate()
        ic?.performContextMenuAction(android.R.id.copy)
    }

    override fun performPaste() {
        if (!canWrite()) return
        ic?.performContextMenuAction(android.R.id.paste)
    }

    companion object {
        fun classifyFieldContext(editorInfo: EditorInfo?): FieldContext {
            if (editorInfo == null) return FieldContext.NORMAL
            val inputType = editorInfo.inputType
            val inputClass = inputType and android.text.InputType.TYPE_MASK_CLASS
            val variation = inputType and android.text.InputType.TYPE_MASK_VARIATION

            return when (inputClass) {
                android.text.InputType.TYPE_CLASS_NUMBER -> {
                    if (variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
                        FieldContext.PASSWORD
                    } else {
                        FieldContext.NUMBER
                    }
                }
                android.text.InputType.TYPE_CLASS_PHONE -> FieldContext.PHONE
                android.text.InputType.TYPE_CLASS_TEXT -> when (variation) {
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                    android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD -> FieldContext.PASSWORD
                    android.text.InputType.TYPE_TEXT_VARIATION_URI -> FieldContext.URL
                    android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                    android.text.InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> FieldContext.EMAIL
                    else -> FieldContext.NORMAL
                }
                else -> FieldContext.NORMAL
            }
        }

        fun classifyImeAction(editorInfo: EditorInfo?): ImeActionKind {
            if (editorInfo == null) return ImeActionKind.ENTER
            if ((editorInfo.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) {
                return ImeActionKind.ENTER
            }
            return when (editorInfo.imeOptions and EditorInfo.IME_MASK_ACTION) {
                EditorInfo.IME_ACTION_GO -> ImeActionKind.GO
                EditorInfo.IME_ACTION_SEARCH -> ImeActionKind.SEARCH
                EditorInfo.IME_ACTION_SEND -> ImeActionKind.SEND
                EditorInfo.IME_ACTION_NEXT -> ImeActionKind.NEXT
                EditorInfo.IME_ACTION_DONE -> ImeActionKind.DONE
                else -> ImeActionKind.ENTER
            }
        }

        fun isNoPersonalizedLearning(editorInfo: EditorInfo?): Boolean {
            if (editorInfo == null) return false
            return (editorInfo.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        }
    }
}
