package com.cornerstone.keyboard.ime

import android.inputmethodservice.InputMethodService
import android.os.Build
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.cornerstone.keyboard.layout.FieldContext
import com.cornerstone.keyboard.layout.ImeActionKind

/**
 * Production [InputBridge] backed by Android's [InputConnection].
 */
class AndroidInputBridge(
    private val serviceProvider: () -> InputMethodService,
    private val connectionProvider: () -> InputConnection?,
) : InputBridge {

    private val ic: InputConnection?
        get() = connectionProvider()

    override fun getTextBeforeCursor(maxChars: Int): String =
        ic?.getTextBeforeCursor(maxChars, 0)?.toString().orEmpty()

    override fun getTextAfterCursor(maxChars: Int): String =
        ic?.getTextAfterCursor(maxChars, 0)?.toString().orEmpty()

    override fun getSelectedText(): String? =
        ic?.getSelectedText(0)?.toString()

    override fun commitText(text: String, newCursorPosition: Int) {
        ic?.commitText(text, newCursorPosition)
    }

    override fun setComposingText(text: String, newCursorPosition: Int) {
        ic?.setComposingText(text, newCursorPosition)
    }

    override fun finishComposingText() {
        ic?.finishComposingText()
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
        if (beforeLength <= 0 && afterLength <= 0) return
        ic?.deleteSurroundingText(beforeLength, afterLength)
    }

    override fun deleteSurroundingTextInCodePoints(beforeCodePoints: Int, afterCodePoints: Int) {
        if (beforeCodePoints <= 0 && afterCodePoints <= 0) return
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
        val conn = ic ?: return
        conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
    }

    override fun sendEnterOrAction(imeAction: ImeActionKind) {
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
        ic?.performContextMenuAction(android.R.id.selectAll)
    }

    override fun performCut() {
        ic?.performContextMenuAction(android.R.id.cut)
    }

    override fun performCopy() {
        ic?.performContextMenuAction(android.R.id.copy)
    }

    override fun performPaste() {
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
