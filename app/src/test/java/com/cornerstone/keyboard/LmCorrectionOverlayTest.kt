package com.cornerstone.keyboard

import com.cornerstone.keyboard.llm.LmCorrectionOverlay
import com.cornerstone.keyboard.predict.SuggestionItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LmCorrectionOverlayTest {
    private val items = listOf(
        SuggestionItem("love", isAutoCorrect = true),
        SuggestionItem("kove", isExactTyped = true),
        SuggestionItem("move"),
    )

    @Test
    fun lmCanVetoAnExistingCorrectionAndRestoreTypedWord() {
        val result = LmCorrectionOverlay.apply(
            composing = "kove",
            baseItems = items,
            baseAutoCorrect = "love",
            lmWord = "kove",
            lmFor = "kove",
            autoCorrectEnabled = true,
        )
        assertNull(result.autoCorrectWord)
        assertTrue(result.items.any { it.isExactTyped && it.word == "kove" })
        assertTrue(result.items.none { it.isAutoCorrect })
    }

    @Test
    fun lmCannotIntroduceCorrectionWhenStatisticalEngineDeclined() {
        val result = LmCorrectionOverlay.apply(
            composing = "kove",
            baseItems = items,
            baseAutoCorrect = null,
            lmWord = "love",
            lmFor = "kove",
            autoCorrectEnabled = true,
        )
        assertNull(result.autoCorrectWord)
        assertEquals(items, result.items)
    }

    @Test
    fun lmRejectsOffListAndStaleVerdicts() {
        val offList = LmCorrectionOverlay.apply(
            composing = "kove",
            baseItems = items,
            baseAutoCorrect = "love",
            lmWord = "hate",
            lmFor = "kove",
            autoCorrectEnabled = true,
        )
        assertEquals("love", offList.autoCorrectWord)

        val stale = LmCorrectionOverlay.apply(
            composing = "kove",
            baseItems = items,
            baseAutoCorrect = "love",
            lmWord = "move",
            lmFor = "another",
            autoCorrectEnabled = true,
        )
        assertEquals("love", stale.autoCorrectWord)
    }

    @Test
    fun lmCanChooseAnotherVisibleCandidate() {
        val result = LmCorrectionOverlay.apply(
            composing = "kove",
            baseItems = items,
            baseAutoCorrect = "love",
            lmWord = "move",
            lmFor = "kove",
            autoCorrectEnabled = true,
        )
        assertEquals("move", result.autoCorrectWord)
        assertTrue(result.items.any { it.isExactTyped && it.word == "kove" })
    }
}
