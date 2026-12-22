package com.cornerstone.keyboard

import com.cornerstone.keyboard.dictation.WisprSessionController
import com.cornerstone.keyboard.dictation.WisprStartDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WisprSessionControllerTest {
    @Test
    fun repeatTapCannotStartASecondExternalSession() {
        val controller = WisprSessionController(debounceMs = 750L)
        assertEquals(WisprStartDecision.START, controller.tryStart(1_000L))
        assertEquals(WisprStartDecision.ALREADY_ACTIVE, controller.tryStart(1_100L))
        assertTrue(controller.isActive)
    }

    @Test
    fun failedTriggerCanRetryAfterDebounce() {
        val controller = WisprSessionController(debounceMs = 750L)
        assertEquals(WisprStartDecision.START, controller.tryStart(1_000L))
        controller.onTriggerFailed()
        assertFalse(controller.isActive)
        assertEquals(WisprStartDecision.DEBOUNCED, controller.tryStart(1_100L))
        assertEquals(WisprStartDecision.START, controller.tryStart(1_800L))
    }

    @Test
    fun generationLatchesEveryOwnershipTransition() {
        val controller = WisprSessionController(debounceMs = 750L)
        assertEquals(0L, controller.generation)
        controller.tryStart(1_000L)
        assertEquals(1L, controller.generation)
        controller.tryStart(1_100L)
        assertEquals(1L, controller.generation)
        controller.cancel()
        assertEquals(2L, controller.generation)
        controller.cancel()
        assertEquals(2L, controller.generation)

        controller.tryStart(2_000L)
        assertEquals(3L, controller.generation)
        controller.onTriggerFailed()
        assertEquals(4L, controller.generation)
        controller.onTriggerFailed()
        assertEquals(4L, controller.generation)
    }

    @Test
    fun fieldCancellationClearsSessionAndDebounce() {
        val controller = WisprSessionController(debounceMs = 750L)
        controller.tryStart(1_000L)
        controller.cancel()
        assertFalse(controller.isActive)
        assertEquals(WisprStartDecision.START, controller.tryStart(1_001L))
    }
}
