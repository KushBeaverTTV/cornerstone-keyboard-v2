package com.cornerstone.keyboard.ime

/** Identity captured when an asynchronous editor write is requested. */
data class EditorWriteOwner(
    val fieldGeneration: Long,
    val externalGeneration: Long,
    val connectionToken: Any?,
    val editorPackage: String?,
    val editorFieldId: Int,
    val requestToken: Any?,
    val isSensitiveField: Boolean,
    val isPrivate: Boolean,
    val incognito: Boolean,
    val externalDictationActive: Boolean,
    val editorSnapshot: EditorSnapshot?,
)

/** Main-thread ownership rules for delayed AI, voice-agent, and content writes. */
object EditorWriteOwnership {
    /** Context that must remain true across a multi-call replacement. */
    fun sameContext(expected: EditorWriteOwner, current: EditorWriteOwner): Boolean {
        if (expected.externalDictationActive || current.externalDictationActive ||
            expected.isSensitiveField || current.isSensitiveField
        ) return false
        return expected.fieldGeneration == current.fieldGeneration &&
            expected.externalGeneration == current.externalGeneration &&
            expected.connectionToken != null &&
            expected.connectionToken === current.connectionToken &&
            expected.editorPackage == current.editorPackage &&
            expected.editorFieldId == current.editorFieldId &&
            expected.requestToken === current.requestToken &&
            expected.isPrivate == current.isPrivate &&
            expected.incognito == current.incognito
    }

    /** A delayed write must target the same editor and an unchanged verified text snapshot. */
    fun canWrite(expected: EditorWriteOwner, current: EditorWriteOwner): Boolean {
        if (!sameContext(expected, current)) return false
        // Async work must never write into an IME-native search/draft field.
        if (expected.requestToken != null || current.requestToken != null) return false
        val before = expected.editorSnapshot ?: return false
        val now = current.editorSnapshot ?: return false
        if (!before.isUsableForTyping || !now.isUsableForTyping) return false
        if (before.isComplete && now.isComplete) return before == now
        return before.selectionStart == now.selectionStart &&
            before.selectionEnd == now.selectionEnd &&
            before.textBefore == now.textBefore &&
            before.textAfter == now.textAfter
    }
}

/** Verifies the observable delta of a write without retaining the editor's full text. */
object EditorWriteDelta {
    fun expectedInsertion(
        before: EditorSnapshot?,
        after: EditorSnapshot?,
        insertedText: String,
    ): Boolean {
        if (before == null || after == null || insertedText.isEmpty() ||
            before.contextChars != after.contextChars ||
            !before.selectionCollapsed || !after.selectionCollapsed
        ) return false
        if (before.isComplete && after.isComplete) {
            return after.extractedLength == before.extractedLength + insertedText.length &&
                after.selectionStart == before.selectionStart + insertedText.length &&
                after.selectionEnd == after.selectionStart &&
                after.textBefore == (before.textBefore + insertedText).takeLast(before.contextChars) &&
                after.textAfter == before.textAfter &&
                after.extractedFingerprint != before.extractedFingerprint
        }
        if ((before.isContextVerified || before.isComplete) && (after.isContextVerified || after.isComplete)) {
            return after.textBefore == (before.textBefore + insertedText).takeLast(before.contextChars) &&
                after.textAfter == before.textAfter
        }
        return false
    }

    fun expectedDeletion(
        before: EditorSnapshot?,
        after: EditorSnapshot?,
        deletedCodeUnits: Int,
    ): Boolean {
        if (before == null || after == null || deletedCodeUnits <= 0 ||
            before.contextChars != after.contextChars ||
            !before.selectionCollapsed || !after.selectionCollapsed ||
            deletedCodeUnits > before.textBefore.length
        ) return false
        if (before.isComplete && after.isComplete) {
            if (deletedCodeUnits > before.selectionStart) return false
            return after.extractedLength == before.extractedLength - deletedCodeUnits &&
                after.selectionStart == before.selectionStart - deletedCodeUnits &&
                after.selectionEnd == after.selectionStart &&
                after.textBefore == before.textBefore.dropLast(deletedCodeUnits) &&
                after.textAfter == before.textAfter &&
                after.extractedFingerprint != before.extractedFingerprint
        }
        if (before.isUsableForTyping && after.isUsableForTyping) {
            if (after.textAfter != before.textAfter) return false
            val kept = before.textBefore.dropLast(deletedCodeUnits)
            return if (before.textBefore.length < before.contextChars) {
                after.textBefore == kept
            } else {
                kept.isNotEmpty() && after.textBefore.endsWith(kept) &&
                    after.textBefore.length <= before.textBefore.length
            }
        }
        return false
    }
}
