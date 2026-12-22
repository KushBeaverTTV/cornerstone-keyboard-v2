package com.cornerstone.keyboard

import com.cornerstone.keyboard.data.HapticFeel
import com.cornerstone.keyboard.ime.HapticsController
import com.cornerstone.keyboard.ime.SuggestionAnchor
import com.cornerstone.keyboard.ime.TextBeforeCache
import com.cornerstone.keyboard.ui.KeyMotion
import com.cornerstone.keyboard.ui.SwipeRibbon
import com.cornerstone.keyboard.ui.TypingMomentum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs

class TypingFeelTest {
    private val ms = 1_000_000L

    // ---- editor reads ----

    @Test
    fun composingALetterNeverReadsTheEditor() {
        val noRead: (Int) -> String = { fail("blocking editor read while composing"); "" }
        val anchor = SuggestionAnchor.capture("hel", noRead)
        assertTrue(anchor.stillFresh("hel", noRead))
        assertFalse(anchor.stillFresh("hell", noRead))
        assertFalse(anchor.stillFresh("", noRead))
    }

    @Test
    fun suggestionsAreDroppedWhenTheTextChangedUnderneath() {
        val anchor = SuggestionAnchor.capture("") { "see you " }
        assertTrue(anchor.stillFresh("") { "see you " })
        assertFalse(anchor.stillFresh("") { "see " })
        assertFalse(anchor.stillFresh("t") { "see you t" })
    }

    @Test
    fun tappedSuggestionIsCheckedAgainstTheRealText() {
        val anchor = SuggestionAnchor("teh")
        assertTrue(anchor.canApply("teh", false) { "i saw teh" })
        assertFalse(anchor.canApply("teh", false) { "other field" })
        assertFalse(anchor.canApply("teh", true) { "i saw teh" })
        assertFalse(anchor.canApply("tehn", false) { "i saw tehn" })
    }

    @Test
    fun swipeAlternativesSurviveCasingAndTrailingSpace() {
        val anchor = SuggestionAnchor.afterSwipe("were")
        assertTrue(anchor.canApply("", false) { "Were" })
        assertTrue(anchor.canApply("", false) { "we were " })
        assertFalse(anchor.canApply("", false) { "we went" })
    }

    @Test
    fun oneKeyPressSharesOneReadAndWritesDropIt() {
        var text = "hello world "
        var reads = 0
        val cache = TextBeforeCache { reads++; text.takeLast(it) }
        cache.begin()
        assertEquals("ld ", cache.read(3))
        assertEquals("hello world ", cache.read(400))
        assertEquals("rld ", cache.read(4))
        assertEquals(1, reads)
        text += "x"
        cache.invalidate()
        assertEquals("d x", cache.read(3))
        assertEquals(2, reads)
        cache.end()
        text = "elsewhere"
        assertEquals("elsewhere", cache.read(80))
        assertEquals("nothing is remembered between key presses", 3, reads)
    }

    @Test
    fun cacheRefetchesWhenMoreTextIsNeeded() {
        val long = "a".repeat(2000)
        val cache = TextBeforeCache { long.takeLast(it) }
        cache.begin()
        assertEquals(8, cache.read(8).length)
        assertEquals(1500, cache.read(1500).length)
        cache.end()
    }

    // ---- motion ----

    @Test
    fun aTapShorterThanAFrameIsStillSeen() {
        val m = KeyMotion()
        m.press("a", 0L, bubble = true, glow = 1f)
        m.release("a", 1 * ms)
        assertTrue(m.step(8 * ms))
        assertEquals(1f, m.level("a"), 0f)
        assertTrue(m.step(30 * ms))
        assertEquals(1f, m.level("a"), 0f)
        assertTrue(m.step(120 * ms))
        assertTrue(m.level("a") in 0f..0.9f)
        assertFalse(m.step(400 * ms))
        assertFalse(m.isAnimating("a"))
    }

    @Test
    fun aHeldKeyStaysDownWithoutKeepingTheScreenBusy() {
        val m = KeyMotion()
        m.press("a", 0L, bubble = false, glow = 0f)
        assertFalse(m.step(5_000 * ms))
        assertEquals(1f, m.level("a"), 0f)
    }

    @Test
    fun repressMidReleaseGoesStraightBackDown() {
        val m = KeyMotion()
        m.press("a", 0L, false, 0f)
        m.release("a", 50 * ms)
        m.step(130 * ms)
        m.press("a", 131 * ms, false, 0f)
        m.step(139 * ms)
        assertEquals(1f, m.level("a"), 0f)
    }

    @Test
    fun releaseCurveIsContinuousAndEndsAtRest() {
        var prev = KeyMotion.releaseCurve(0f)
        assertEquals(1f, prev, 0f)
        for (i in 1..200) {
            val v = KeyMotion.releaseCurve(i / 200f)
            assertTrue("jump at $i", abs(v - prev) < 0.03f)
            assertTrue(v >= -KeyMotion.BOUNCE - 1e-3f)
            prev = v
        }
        assertEquals(0f, prev, 1e-3f)
    }

    @Test
    fun momentumBuildsWithRhythmDropsOnMistakesAndCools() {
        val m = TypingMomentum()
        var t = 1_000 * ms
        var last = 0f
        repeat(40) { t += 150 * ms; last = m.onTap(t) }
        assertTrue("built up: $last", last > 0.9f)
        m.onMistake(t)
        assertEquals(0.5f, m.value(t), 0.06f)
        assertTrue(m.value(t + 6_000 * ms) < 0.05f)
        assertEquals(0f, m.onTap(t + 10_000 * ms), 0f)
    }

    // ---- trail ----

    @Test
    fun ribbonFollowsTheFingerThenRunsOut() {
        val r = SwipeRibbon()
        for (i in 0..20) r.add(i * 10f, 50f, i * 8L)
        assertTrue(r.build(160L, 20f))
        assertTrue(r.outlineSize > 0 && r.outlineSize <= r.outline.size)
        assertEquals(200f, r.headX, 0f)
        for (i in 0 until r.outlineSize / 2) {
            assertTrue(r.outline[i * 2] in -1f..201f)
            assertTrue("wider than asked", abs(r.outline[i * 2 + 1] - 50f) <= 10.01f)
        }
        val before = r.outlineSize
        r.build(400L, 20f)
        assertTrue("tail shortens", r.outlineSize < before)
        assertFalse(r.build(2_000L, 20f))
        assertTrue(r.isEmpty)
    }

    @Test
    fun ribbonNeverOverflowsOnAVeryLongSwipe() {
        val r = SwipeRibbon()
        for (i in 0..5_000) {
            r.add((i % 300).toFloat(), (i % 170).toFloat(), 1_000L + i / 50)
            if (i % 40 == 0) assertTrue(r.build(1_100L, 20f))
        }
        for (i in 0 until r.outlineSize) assertTrue(r.outline[i].isFinite())
    }

    // ---- feel ----

    @Test
    fun everyHapticFeelIsDistinctAndInRange() {
        val letters = HapticFeel.entries.map { HapticsController.pulseShape(0, it, 6) }
        assertEquals(3, letters.toSet().size)
        for (feel in HapticFeel.entries) for (pulse in 0..2) for (base in listOf(1, 6, 50)) {
            val (len, amp) = HapticsController.pulseShape(pulse, feel, base)
            assertTrue(len in 3L..60L && amp in 1..255)
        }
    }
}
