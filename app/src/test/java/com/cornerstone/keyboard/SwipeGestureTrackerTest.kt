package com.cornerstone.keyboard

import com.cornerstone.keyboard.ui.SwipeGestureTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeGestureTrackerTest {

    // Motorola Razr Plus 2025 main display density = 2.625 px/dp (420 dpi)
    private val density = 2.625f
    private val engagePx = SwipeGestureTracker.SWIPE_ENGAGE_DP * density
    private val commitPx = SwipeGestureTracker.MIN_SWIPE_COMMIT_DP * density
    private val popupCancelPx = SwipeGestureTracker.POPUP_CANCEL_MOVE_DP * density

    @Test
    fun fastThreeEventFlickRegistersAsSwipeNotSingleLetter() {
        // Adjacent keys 'a' -> 's' (~106 px center-to-center) in a single fast move + lift
        val tracker = SwipeGestureTracker(107f, 2134f)
        tracker.addSample(165f, 2134f)
        assertTrue(tracker.shouldEngageSwipe(engagePx))
        tracker.addSample(216f, 2134f, force = true)
        assertTrue(tracker.shouldCommitAsSwipe(commitPx))
    }

    @Test
    fun twoEventFastFlickStillCommitsAsSwipe() {
        val tracker = SwipeGestureTracker(540f, 2134f)
        tracker.addSample(648f, 2134f, force = true)
        assertEquals(2, tracker.pointCount)
        assertTrue(tracker.shouldEngageSwipe(engagePx))
        assertTrue(tracker.shouldCommitAsSwipe(commitPx))
    }

    @Test
    fun messyThumbTapStaysTap() {
        val tracker = SwipeGestureTracker(540f, 2134f)
        tracker.addSample(552f, 2144f)
        tracker.addSample(560f, 2148f) // ~24px (~9dp) thumb wobble
        assertFalse(tracker.shouldEngageSwipe(engagePx))
        assertFalse(tracker.shouldCommitAsSwipe(commitPx))
    }

    @Test
    fun slowStartCancelsPopupBeforeSwipeEngagesAndKeepsOpeningCurve() {
        val tracker = SwipeGestureTracker(100f, 200f)
        tracker.addSample(118f, 205f)
        tracker.addSample(136f, 216f) // ~39px (~15dp): past popup cancel (12dp), below engage (22dp)
        assertTrue(tracker.shouldCancelPopup(popupCancelPx))
        assertFalse(tracker.shouldEngageSwipe(engagePx))
        tracker.addSample(165f, 222f)
        assertTrue(tracker.shouldEngageSwipe(engagePx))
        assertTrue("Opening curve samples must be preserved", tracker.pointCount >= 4)
    }

    @Test
    fun compactionRetainsEndpointsAndCorners() {
        val tracker = SwipeGestureTracker(0f, 0f, minPointStepPx = 1f, maxPoints = 40)
        for (i in 1..60) tracker.addSample(i * 4f, 0f)
        tracker.addSample(240f, 100f) // sharp 90-degree corner
        for (i in 1..60) tracker.addSample(240f, 100f + i * 4f)
        val pts = tracker.toRawOffsets()
        assertEquals(0f to 0f, pts.first())
        assertEquals(240f to 340f, pts.last())
        assertTrue("Corner sample near (240,100) must survive compaction", pts.any { (x, y) -> x == 240f && y == 100f })
    }

    @Test
    fun movingGlideExceedsStationaryRollSlopBeforePalmOrSecondTouchCanStealIt() {
        val stationarySlopPx = SwipeGestureTracker.STATIONARY_ROLL_SLOP_DP * density
        val tracker = SwipeGestureTracker(540f, 2134f)
        // Only 8dp of initial glide — well below swipe engage (18dp), yet clearly NOT stationary (< 5dp)
        tracker.addSample(562f, 2134f)
        assertTrue(tracker.maxDisplacementPx >= stationarySlopPx)
        assertFalse(tracker.shouldEngageSwipe(engagePx))
    }
}
