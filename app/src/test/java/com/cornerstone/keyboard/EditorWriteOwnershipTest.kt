package com.cornerstone.keyboard

import com.cornerstone.keyboard.ime.EditorSnapshot
import com.cornerstone.keyboard.ime.EditorWriteDelta
import com.cornerstone.keyboard.ime.EditorWriteOwner
import com.cornerstone.keyboard.ime.EditorWriteOwnership
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorWriteOwnershipTest {
    private fun snapshot(
        text: String,
        cursor: Int = text.length,
        contextChars: Int = 80,
    ) = EditorSnapshot.create(
        selectionStart = cursor,
        selectionEnd = cursor,
        textBefore = text.substring(0, cursor).takeLast(contextChars),
        textAfter = text.substring(cursor).take(contextChars),
        extractedText = text,
        extractedStartOffset = 0,
        extractedPartialStartOffset = -1,
        extractedPartialEndOffset = -1,
        contextChars = contextChars,
    )

    private fun owner(
        fieldGeneration: Long = 1,
        externalGeneration: Long = 2,
        connectionToken: Any = connection,
        editorPackage: String? = "example.editor",
        editorFieldId: Int = 7,
        requestToken: Any? = null,
        isSensitiveField: Boolean = false,
        isPrivate: Boolean = false,
        incognito: Boolean = false,
        externalDictationActive: Boolean = false,
        editorSnapshot: EditorSnapshot? = snapshot("hello"),
    ) = EditorWriteOwner(
        fieldGeneration = fieldGeneration,
        externalGeneration = externalGeneration,
        connectionToken = connectionToken,
        editorPackage = editorPackage,
        editorFieldId = editorFieldId,
        requestToken = requestToken,
        isSensitiveField = isSensitiveField,
        isPrivate = isPrivate,
        incognito = incognito,
        externalDictationActive = externalDictationActive,
        editorSnapshot = editorSnapshot,
    )

    @Test
    fun delayedWriteRequiresSameFieldEditorPrivacyAndDictationGeneration() {
        val original = owner()
        assertTrue(EditorWriteOwnership.canWrite(original, owner()))

        val rejected = listOf(
            owner(fieldGeneration = 2),
            owner(connectionToken = Any()),
            owner(editorFieldId = 8),
            owner(requestToken = Any()),
            owner(isSensitiveField = true),
            owner(isPrivate = true),
            owner(incognito = true),
            owner(externalGeneration = 3),
            owner(externalDictationActive = true),
            owner(editorSnapshot = snapshot("hello!")),
            owner(editorSnapshot = null),
        )
        rejected.forEach { assertFalse(EditorWriteOwnership.canWrite(original, it)) }
    }

    @Test
    fun activateThenDismissDoesNotReviveDelayedWrite() {
        val original = owner(externalGeneration = 4)
        val afterDismiss = owner(externalGeneration = 5, externalDictationActive = false)
        assertFalse(EditorWriteOwnership.canWrite(original, afterDismiss))
    }

    @Test
    fun insertionMustMatchExactDeltaNotJustAnyPostWriteSnapshot() {
        val before = snapshot("say ", contextChars = 80)
        val expected = snapshot("say hello", contextChars = 80)
        val externalEdit = snapshot("say helloXY", cursor = 9, contextChars = 80)

        assertTrue(EditorWriteDelta.expectedInsertion(before, expected, "hello"))
        assertFalse(EditorWriteDelta.expectedInsertion(before, externalEdit, "hello"))
        assertFalse(EditorWriteDelta.expectedInsertion(before, snapshot("say world"), "hello"))
    }

    @Test
    fun deletionMustMatchExactDelta() {
        val before = snapshot("hello world", cursor = 11)
        val expected = snapshot("hello ", cursor = 6)
        assertTrue(EditorWriteDelta.expectedDeletion(before, expected, 5))
        assertFalse(EditorWriteDelta.expectedDeletion(before, snapshot("hello", cursor = 5), 5))
        assertFalse(EditorWriteDelta.expectedDeletion(before, expected, 6))
    }

    private companion object {
        val connection = Any()
    }
}
