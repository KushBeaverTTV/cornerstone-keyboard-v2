package com.cornerstone.keyboard

import android.app.Instrumentation
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.cornerstone.keyboard.data.KeyboardPrefsStore
import com.cornerstone.keyboard.data.PrefKeys
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class SwipeTypingDeviceTest {

    private lateinit var instrumentation: Instrumentation
    private lateinit var device: UiDevice
    private val results = mutableListOf<String>()
    private val failures = mutableListOf<String>()

    @Before
    fun openSearchField() {
        instrumentation = InstrumentationRegistry.getInstrumentation()
        device = UiDevice.getInstance(instrumentation)
        device.setOrientationNatural()
        device.freezeRotation()
        device.pressHome()
        setIncognito(false)
        // Reinstall leaves the package stopped; launch it once before asking IMMS to bind the IME.
        device.executeShellCommand("am start -n com.cornerstone.keyboard/.settings.SettingsActivity")
        device.waitForIdle()
        SystemClock.sleep(1_500)
        device.executeShellCommand("ime enable com.cornerstone.keyboard/.ime.CornerstoneImeService")
        device.executeShellCommand("ime set com.cornerstone.keyboard/.ime.CornerstoneImeService")
        val selected = device.executeShellCommand("settings get secure default_input_method")
        assertTrue("Cornerstone is not the active IME: $selected", selected.contains("com.cornerstone.keyboard"))

        device.executeShellCommand("am start -n com.android.settings.intelligence/.search.SearchActivity")
        device.waitForIdle()
        SystemClock.sleep(1_500)
        val field = device.wait(Until.findObject(By.res("android:id/search_src_text")), 5_000)
        assertTrue("Settings search field did not appear", field != null)
        field.click()
        field.setText("")
        device.waitForIdle()
        // Allow the production dictionary, bigrams and IME binding to finish before the first gesture.
        SystemClock.sleep(4_000)
    }

    @After
    fun releaseRotation() {
        if (::device.isInitialized) {
            try {
                setIncognito(false)
            } finally {
                device.unfreezeRotation()
                device.pressHome()
            }
        }
    }

    @Test
    fun realTouchTracesAlternativesAndAutocorrect() {
        val cases = listOf(
            TraceCase("hi"),
            TraceCase("hello"),
            TraceCase("world"),
            TraceCase("keyboard"),
            TraceCase("tomorrow"),
            TraceCase("information"),
            TraceCase("were"),
            TraceCase("international", density = 32),
            TraceCase("keyboard", jitterPixels = 12f),
            // Real overshoot runs past the last key along the direction of travel. Same 54 px
            // magnitude as the old fixed (50, 20) shift, which pointed sideways toward P.
            TraceCase("hello", overshootPx = 54f),
        )
        for (case in cases) {
            clearField()
            val actual = injectAndWait(pathFor(case.word, case.density, case.jitterPixels, case.endOffset, case.overshootPx))
            val passed = actual.trim().equals(case.word, ignoreCase = true)
            record("swipe ${case.word} density=${case.density} jitter=${case.jitterPixels} overshoot=${case.overshootPx}px", actual, passed)
        }

        // The second suggestion must replace the committed swipe, not append a second word.
        clearField()
        val beforeAlternative = injectAndWait(pathFor("were"))
        injectTap(525f, 1740f)
        val afterAlternative = waitForChange(beforeAlternative)
        val wordCount = afterAlternative.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size
        record(
            "swipe alternative replacement",
            "$beforeAlternative -> $afterAlternative",
            beforeAlternative.isNotEmpty() && afterAlternative != beforeAlternative && wordCount == 1,
        )
        injectTap(980f, 2278f)
        val undoneAlternative = waitForChange(afterAlternative)
        record(
            "swipe alternative one-tap undo",
            "$afterAlternative -> $undoneAlternative",
            undoneAlternative.trim().equals(beforeAlternative.trim(), ignoreCase = true),
        )

        clearField()
        typeWord("teh")
        val beforeSpace = fieldText()
        injectTap(585f, 2423f)
        val corrected = waitForChange(beforeSpace)
        record("autocorrect teh", corrected, corrected.trim().equals("the", ignoreCase = true))
        injectTap(980f, 2278f)
        val undoneCorrection = waitForChange(corrected)
        record(
            "autocorrect one-tap undo",
            "$corrected -> $undoneCorrection",
            undoneCorrection.trim().equals("teh", ignoreCase = true),
        )

        clearField()
        typeWord("teh")
        val beforePeriod = fieldText()
        injectTap(845f, 2423f)
        val correctedPeriod = waitForChange(beforePeriod)
        record(
            "autocorrect punctuation",
            correctedPeriod,
            correctedPeriod.trim().equals("the.", ignoreCase = true),
        )
        injectTap(980f, 2278f)
        val undonePeriod = waitForChange(correctedPeriod)
        record(
            "autocorrect punctuation one-tap undo",
            "$correctedPeriod -> $undonePeriod",
            undonePeriod.trim().equals("teh", ignoreCase = true),
        )

        clearField()
        typeWord("accumlates")
        val beforeRareSpace = fieldText()
        injectTap(585f, 2423f)
        val rareCorrected = waitForChange(beforeRareSpace)
        record("autocorrect rare accumlates", rareCorrected, rareCorrected.trim().equals("accumulates", ignoreCase = true))

        val report = buildString {
            appendLine("Cornerstone real-touch device results")
            results.forEach { appendLine(it) }
            appendLine("Failures: ${failures.size}")
        }
        android.util.Log.i("CornerstoneTouch", report)
        println(report)
        File(instrumentation.targetContext.filesDir, "touch-device-results.txt").writeText(report)
        assertTrue(report, failures.isEmpty())
    }

    @Test
    fun incognitoToggleBlocksImmediateDictationBeforeDataStoreEmission() {
        clearField()
        injectTap(60f, 1740f)
        SystemClock.sleep(250)
        assertTrue("Incognito control not found", clickCornerstoneText("Incognito OFF"))

        // Deliberately no DataStore wait: the next entry point must already see private state.
        injectTap(960f, 1740f)
        SystemClock.sleep(1_000)
        val resumed = device.executeShellCommand(
            "dumpsys activity activities | grep topResumedActivity"
        )
        val topResumed = resumed.lineSequence()
            .filter { it.contains("topResumedActivity") }
            .joinToString("\n")
        assertTrue("Could not read resumed activity", topResumed.isNotBlank())
        assertFalse("Wispr launched after incognito was enabled: $topResumed", topResumed.contains("com.wispr.flowapp", ignoreCase = true))
        assertTrue(
            "Incognito toggle did not remain on: ${cornerstoneTextNodes()}",
            cornerstoneTextNodes().any { it.contains("Incognito ON", ignoreCase = true) },
        )
    }

    @Test
    fun nextWordSuggestionSurvivesTypingCommit() {
        clearField()
        typeWord("thank")
        injectTap(585f, 2423f)

        var texts = emptyList<String>()
        for (attempt in 0 until 20) {
            SystemClock.sleep(100)
            texts = cornerstoneTextNodes()
            if (texts.any { it.equals("you", ignoreCase = true) }) break
        }
        assertTrue("Unexpected committed text: ${fieldText()}", fieldText().trim().equals("thank", ignoreCase = true))
        assertTrue("Missing next-word suggestion 'you'. IME nodes: $texts", texts.any { it.equals("you", ignoreCase = true) })

        searchField().setText("")
        SystemClock.sleep(500)
        val afterExternalClear = cornerstoneTextNodes()
        assertFalse(
            "Stale next-word suggestion survived an external clear: $afterExternalClear",
            afterExternalClear.any { it.equals("you", ignoreCase = true) },
        )
    }

    @Test
    fun failedSwipeFallbackPreservesNextQueuedSwipeInPrivateField() {
        setIncognito(true)
        SystemClock.sleep(750)
        clearField()
        val forcedFailure = listOf(
            PointF(60f, 1989f),
            PointF(60f, 1700f),
            PointF(60f, 1200f),
            PointF(500f, 1200f),
            PointF(1000f, 1200f),
        )
        injectGesture(forcedFailure)
        injectGesture(pathFor("hello"))
        SystemClock.sleep(2_500)
        val actual = fieldText()
        assertTrue(
            "Failed-swipe fallback dropped or reordered the next swipe: $actual",
            actual.trim().equals("Q hello", ignoreCase = true),
        )
    }

    @Test
    fun externalWisprOwnershipBlocksTypingUntilDismissed() {
        clearField()
        typeWord("abc")
        val before = fieldText()
        injectTap(960f, 1740f)
        SystemClock.sleep(2_500)

        val resumed = device.executeShellCommand(
            "dumpsys activity activities | grep topResumedActivity"
        )
        assertTrue("Wispr did not open: $resumed", resumed.contains("com.wispr.flowapp", ignoreCase = true))
        device.pressBack()
        device.waitForIdle()
        assertTrue(
            "Settings search field did not return",
            device.wait(Until.hasObject(By.res("android:id/search_src_text")), 5_000),
        )
        SystemClock.sleep(750)
        assertEquals(before, fieldText())

        injectTap(keyCenters.getValue('x').x, keyCenters.getValue('x').y)
        SystemClock.sleep(500)
        assertEquals("Cornerstone typed while Wispr owned the field", before, fieldText())
        assertTrue(
            "Wispr ownership banner was not visible: ${cornerstoneTextNodes()}",
            clickCornerstoneText("tap this banner"),
        )
        SystemClock.sleep(500)

        injectTap(980f, 2278f)
        SystemClock.sleep(500)
        assertEquals("Typing did not recover after dismissing Wispr ownership", before.dropLast(1), fieldText())
    }

    @Test
    fun cursorMoveDuringDecodeRejectsStaleSwipe() {
        val original = "a".repeat(120)
        searchField().setText(original)
        device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END)
        device.waitForIdle()
        SystemClock.sleep(250)

        // A valid large-bucket word gives the decoder real work. Send the cursor key from this
        // same process immediately after lift-off, with no ADB round-trip that could let it win.
        injectGesture(pathFor("stainless", density = 16))
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
        SystemClock.sleep(1_000)
        assertEquals("Stale swipe committed after an external cursor move", original, fieldText())

        // Prove the cursor key actually moved one position left from the end.
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_X)
        SystemClock.sleep(500)
        val afterX = fieldText()
        assertEquals("Cursor did not move before the stale-commit check", 119, afterX.indexOf('x', ignoreCase = true))
    }

    @Test
    fun rapidSequentialSwipes() {
        clearField()
        injectGesture(pathFor("international", density = 8, jitterPixels = 12f))
        injectGesture(pathFor("world", density = 4))
        injectGesture(pathFor("today", density = 4))
        SystemClock.sleep(3_000)
        val actual = fieldText()
        val report = "rapid sequential swipes => $actual"
        android.util.Log.i("CornerstoneTouch", report)
        println(report)
        assertTrue(report, actual.trim().equals("International world today", ignoreCase = true))
    }

    private data class TraceCase(
        val word: String,
        val density: Int = 8,
        val jitterPixels: Float = 0f,
        val endOffset: PointF = PointF(0f, 0f),
        val overshootPx: Float = 0f,
    )

    private fun record(label: String, actual: String, passed: Boolean) {
        val line = "${if (passed) "PASS" else "FAIL"} $label => ${actual.replace("\n", "\\n")}"
        results.add(line)
        if (!passed) failures.add(line)
    }

    private fun searchField() = device.findObject(By.res("android:id/search_src_text"))

    private fun fieldText(): String {
        val text = searchField().text
        return if (text == "Search…") "" else text
    }

    private fun clearField() {
        searchField().setText("")
        device.waitForIdle()
        SystemClock.sleep(250)
        assertTrue("Could not clear search field: ${fieldText()}", fieldText().isEmpty())
    }

    private fun injectAndWait(points: List<PointF>): String {
        injectGesture(points)
        return waitForChange("")
    }

    private fun waitForChange(before: String): String {
        var current = fieldText()
        repeat(35) {
            if (current != before) return current
            SystemClock.sleep(100)
            current = fieldText()
        }
        return current
    }

    private fun injectTap(x: Float, y: Float) {
        injectGesture(listOf(PointF(x, y), PointF(x, y)))
    }

    private fun injectGesture(points: List<PointF>, delayMs: Long = 8) {
        val downTime = SystemClock.uptimeMillis()
        points.forEachIndexed { index, point ->
            val action = when (index) {
                0 -> MotionEvent.ACTION_DOWN
                points.lastIndex -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val event = MotionEvent.obtain(
                downTime,
                SystemClock.uptimeMillis(),
                action,
                point.x,
                point.y,
                0,
            )
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(
                "Touch input injection was rejected",
                instrumentation.uiAutomation.injectInputEvent(event, true),
            )
            event.recycle()
            if (index < points.lastIndex && delayMs > 0) SystemClock.sleep(delayMs)
        }
    }

    private fun typeWord(word: String) {
        for (char in word) {
            val point = keyCenters.getValue(char)
            injectTap(point.x, point.y)
            SystemClock.sleep(45)
        }
    }

    private fun setIncognito(enabled: Boolean) {
        runBlocking {
            KeyboardPrefsStore(instrumentation.targetContext).set(PrefKeys.INCOGNITO_MODE, enabled)
        }
    }

    private fun cornerstoneNodes(): List<AccessibilityNodeInfo> {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        for (window in instrumentation.uiAutomation.windows) {
            val root = window.root ?: continue
            if (root.packageName?.toString() != "com.cornerstone.keyboard") continue
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 1_000) {
                val node = stack.removeLast()
                visited++
                if (node.isVisibleToUser) nodes.add(node)
                for (index in 0 until node.childCount) {
                    node.getChild(index)?.let(stack::addLast)
                }
            }
        }
        return nodes
    }

    private fun cornerstoneTextNodes(): List<String> = buildList {
        for (node in cornerstoneNodes()) {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let(::add)
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(::add)
        }
    }

    private fun clickCornerstoneText(text: String): Boolean {
        val node = cornerstoneNodes().firstOrNull {
            it.text?.toString()?.contains(text, ignoreCase = true) == true ||
                it.contentDescription?.toString()?.contains(text, ignoreCase = true) == true
        } ?: return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.isEmpty) return false
        injectTap(bounds.exactCenterX(), bounds.exactCenterY())
        return true
    }

    private fun pathFor(
        word: String,
        density: Int = 8,
        jitterPixels: Float = 0f,
        endOffset: PointF = PointF(0f, 0f),
        overshootPx: Float = 0f,
    ): List<PointF> {
        val random = Random(9_000 + word.hashCode())
        val waypoints = ArrayList<PointF>()
        var previous: Char? = null
        for (char in word.lowercase()) {
            if (char == previous) continue
            val key = keyCenters.getValue(char)
            val xJitter = if (jitterPixels == 0f) 0f else (random.nextFloat() * 2f - 1f) * jitterPixels
            val yJitter = if (jitterPixels == 0f) 0f else (random.nextFloat() * 2f - 1f) * jitterPixels * 1.5f
            waypoints.add(PointF(key.x + xJitter, key.y + yJitter))
            previous = char
        }
        waypoints[waypoints.lastIndex] = PointF(
            waypoints.last().x + endOffset.x,
            waypoints.last().y + endOffset.y,
        )
        if (overshootPx > 0f && waypoints.size >= 2) {
            val a = waypoints[waypoints.lastIndex - 1]
            val b = waypoints.last()
            val len = kotlin.math.hypot(b.x - a.x, b.y - a.y).coerceAtLeast(1f)
            waypoints[waypoints.lastIndex] = PointF(
                b.x + (b.x - a.x) / len * overshootPx,
                b.y + (b.y - a.y) / len * overshootPx,
            )
        }
        val points = ArrayList<PointF>()
        // Human-like kinematics: thumbs decelerate into each key and pause briefly where the
        // path turns (and on double letters). Constant-speed center-to-center lines are not
        // something a person produces, and a double letter drawn as nothing at all is
        // indistinguishable from a different word ("hello" drawn h-e-l-o vs "help").
        val repeatAt = HashSet<Int>()
        run {
            var prev: Char? = null
            var wp = -1
            for (char in word.lowercase()) {
                if (char == prev) repeatAt.add(wp) else wp++
                prev = char
            }
        }
        for (index in 0 until waypoints.lastIndex) {
            val a = waypoints[index]
            val b = waypoints[index + 1]
            if (index > 0) {
                val dwell = if (index in repeatAt) 5 else 2
                repeat(dwell) { points.add(PointF(a.x, a.y)) }
            }
            for (step in 0 until density) {
                val t = 0.5f - 0.5f * kotlin.math.cos(Math.PI.toFloat() * step / density.toFloat())
                points.add(PointF(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }
        if (waypoints.lastIndex in repeatAt) repeat(5) { points.add(waypoints.last()) }
        points.add(waypoints.last())
        return points
    }

    companion object {
        private val keyCenters: Map<Char, PointF> = buildMap {
            val top = "qwertyuiop"
            val topX = listOf(60f, 166f, 273f, 380f, 486f, 593f, 700f, 806f, 913f, 1020f)
            top.forEachIndexed { index, char -> put(char, PointF(topX[index], 1989f)) }
            val middle = "asdfghjkl"
            val middleX = listOf(107f, 216f, 324f, 432f, 540f, 648f, 756f, 864f, 972f)
            middle.forEachIndexed { index, char -> put(char, PointF(middleX[index], 2134f)) }
            val bottom = "zxcvbnm"
            val bottomX = listOf(215f, 323f, 431f, 540f, 648f, 757f, 865f)
            bottom.forEachIndexed { index, char -> put(char, PointF(bottomX[index], 2278f)) }
        }
    }
}
