package com.cornerstone.keyboard

import android.content.Context
import android.content.ContextWrapper
import com.cornerstone.keyboard.agent.AgentProfile
import com.cornerstone.keyboard.agent.AgentSseEvent
import com.cornerstone.keyboard.agent.AgentSseParser
import com.cornerstone.keyboard.agent.AmbientAgentHelper
import com.cornerstone.keyboard.agent.InlineAgentDetector
import com.cornerstone.keyboard.data.DictationBackendType
import com.cornerstone.keyboard.data.HapticFeel
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.dictation.BannerAction
import com.cornerstone.keyboard.dictation.CornerstoneWisprBridgeService
import com.cornerstone.keyboard.dictation.DictationCoordinator
import com.cornerstone.keyboard.dictation.DictationUiState
import com.cornerstone.keyboard.dictation.WisprOverlayState
import com.cornerstone.keyboard.dictation.WisprTriggerResult
import com.cornerstone.keyboard.ime.EditorSnapshot
import com.cornerstone.keyboard.ime.HapticsController
import com.cornerstone.keyboard.ime.InputBridge
import com.cornerstone.keyboard.ime.InputController
import com.cornerstone.keyboard.layout.FieldContext
import com.cornerstone.keyboard.layout.ImeActionKind
import com.cornerstone.keyboard.layout.KeyRole
import com.cornerstone.keyboard.layout.KeySpec
import com.cornerstone.keyboard.layout.KeyboardPage
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.ui.FoldableLayoutProfile
import com.cornerstone.keyboard.ui.shouldPreferBayesianNeighbor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FivePillarsUpgradeTest {

    // ---- Pillar 1: Bayesian next-letter hitboxes & double-tick haptics ----

    @Test
    fun bayesianNeighborOnlyPullsSeamTapsNeverDeepCenterTaps() {
        // Deep center tap stays on raw key even if neighbor has higher probability
        assertFalse(
            shouldPreferBayesianNeighbor(
                distToRawCenter = 20f,
                rawKeyWidth = 100f,
                dxFrac = 0.25f,
                distToNeighbor = 80f,
                rawScore = 0.0f,
                neighborScore = 0.95f,
            )
        )
        // Seam tap where raw prefix is impossible and neighbor is valid -> pulls to neighbor
        assertTrue(
            shouldPreferBayesianNeighbor(
                distToRawCenter = 48f,
                rawKeyWidth = 100f,
                dxFrac = 0.72f,
                distToNeighbor = 51f,
                rawScore = 0.0f,
                neighborScore = 0.65f,
            )
        )
        // Seam tap where BOTH are valid prefixes, but neighbor is overwhelmingly more probable
        assertTrue(
            shouldPreferBayesianNeighbor(
                distToRawCenter = 49f,
                rawKeyWidth = 100f,
                dxFrac = 0.74f,
                distToNeighbor = 50f,
                rawScore = 0.22f,
                neighborScore = 0.88f,
            )
        )
        // Seam tap where probabilities are close -> respects raw touch
        assertFalse(
            shouldPreferBayesianNeighbor(
                distToRawCenter = 49f,
                rawKeyWidth = 100f,
                dxFrac = 0.74f,
                distToNeighbor = 50f,
                rawScore = 0.62f,
                neighborScore = 0.75f,
            )
        )
    }

    @Test
    fun nextLetterProbabilityRanksHighFrequencyContinuationHigher() {
        val engine = PredictionEngine()
        engine.loadFromLines(
            listOf(
                "the\t500000000",
                "there\t120000000",
                "three\t25000000",
                "thrum\t400",
            )
        )
        val eProb = engine.nextLetterProbability("th", 'e')
        val rProb = engine.nextLetterProbability("th", 'r')
        val qProb = engine.nextLetterProbability("th", 'q')
        assertTrue("Expected 'e' ($eProb) > 'r' ($rProb) > 'q' ($qProb)", eProb > rProb && rProb > qProb)
        assertEquals(0f, qProb, 0.001f)
    }

    @Test
    fun doubleTickWaveformProducesTwoDistinctPulsesAcrossAllFeels() {
        for (feel in HapticFeel.entries) {
            val (timings, amps) = HapticsController.doubleTickWaveform(feel, 6)
            assertEquals(4, timings.size)
            assertEquals(4, amps.size)
            assertEquals(0L, timings[0])
            assertTrue(timings[1] in 3L..20L)
            assertEquals(26L, timings[2])
            assertTrue(timings[3] in 4L..28L)
            assertEquals(0, amps[0])
            assertEquals(0, amps[2])
            assertTrue(amps[3] > amps[1])
        }
    }

    // ---- Pillar 2: Razr Cover-Screen Auto-Profile & Locked Panel Height ----

    @Test
    fun foldableCoverProfileDetectsRazrCoverScreenNotInnerPortraitOrLandscape() {
        // Motorola Razr+ 2025 outer cover display (~411x405dp)
        assertTrue(FoldableLayoutProfile.isCoverScreen(411, 405, isLandscape = false))
        assertTrue(FoldableLayoutProfile.isCoverScreen(360, 460, isLandscape = false))
        // Unfolded inner display (~411x980dp)
        assertFalse(FoldableLayoutProfile.isCoverScreen(411, 980, isLandscape = false))
        // Normal landscape phone must not be misclassified as cover screen
        assertFalse(FoldableLayoutProfile.isCoverScreen(891, 411, isLandscape = true))
        // Cover screen height is genuinely more compact than full inner display
        val innerH = FoldableLayoutProfile.computeKeyGridHeightDp(
            KeyboardPage.ALPHA, rowCount = 5, hasCompactNumberRow = true,
            heightScale = 1f, isLandscape = false, isCoverScreen = false,
        )
        val coverH = FoldableLayoutProfile.computeKeyGridHeightDp(
            KeyboardPage.ALPHA, rowCount = 4, hasCompactNumberRow = false,
            heightScale = 1f, isLandscape = false, isCoverScreen = true,
        )
        assertTrue("Cover height ($coverH) should be smaller than inner ($innerH)", coverH < innerH)
    }

    // ---- Pillar 3: Look-Back Error Recovery & 1-Tap Backspace Undo ----

    @Test
    fun lookBackSuggestionCatchesMissedTypoAndReplacesWithBackspaceUndo() {
        val engine = PredictionEngine()
        engine.loadFromLines(
            listOf(
                "store\t4000000",
                "from\t90000000",
                "form\t1500000",
                "came\t20000000",
            ),
            bigramLines = listOf("came\tfrom\t18000000"),
        )
        assertEquals("store", engine.findLookBackSuggestion("the", "stoer"))
        assertEquals("from", engine.findLookBackSuggestion("came", "form"))

        val bridge = SimpleTestBridge("going to stoer ")
        val controller = InputController()
        controller.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.ENTER, false, KeyboardSettings())
        val applied = controller.applyLookBackFix(
            wrongWord = "stoer",
            replacementWord = "store",
            trailingSep = " ",
            bridge = bridge,
            settings = KeyboardSettings(),
        )
        assertTrue(applied)
        assertEquals("going to store ", bridge.text)

        // One Backspace immediately restores "stoer "
        controller.onKeyPressed(KeySpec("bksp", "⌫", "", role = KeyRole.BACKSPACE), bridge, KeyboardSettings())
        assertEquals("going to stoer ", bridge.text)
    }

    // ---- Pillar 4: Wispr Overlay State Sync, Hold-to-Talk & PC Voice Secondary Fallback ----

    @Test
    fun wisprOverlayStateClassifiesHiddenReadyAndListening() {
        assertEquals(
            WisprOverlayState.HIDDEN,
            CornerstoneWisprBridgeService.classifyWisprOverlayState(false, false, false),
        )
        assertEquals(
            WisprOverlayState.READY,
            CornerstoneWisprBridgeService.classifyWisprOverlayState(true, false, false),
        )
        assertEquals(
            WisprOverlayState.LISTENING,
            CornerstoneWisprBridgeService.classifyWisprOverlayState(true, true, false),
        )
        assertEquals(
            WisprOverlayState.LISTENING,
            CornerstoneWisprBridgeService.classifyWisprOverlayState(false, false, true),
        )
    }

    @Test
    fun wisprFailureOffersPcVoiceSecondaryFallbackWhenPaired() {
        val states = mutableListOf<DictationUiState>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val coordinator = DictationCoordinator(
            context = ContextWrapper(null),
            scope = scope,
            onStateChange = { states.add(it) },
            onVoiceIntent = {},
            wisprTrigger = { _: Context, _: String, _: Boolean -> WisprTriggerResult.BubbleNotVisible },
        )
        try {
            coordinator.onDictationButtonPressed(
                KeyboardSettings(
                    dictationBackend = DictationBackendType.WISPR_FLOW,
                    pcDictationEndpoint = "http://127.0.0.1:8787",
                    pcDictationToken = "tok-live",
                ),
                isPrivateField = false,
            )
            val banner = states.last() as DictationUiState.StatusBanner
            assertEquals(BannerAction.USE_ANDROID_VOICE, banner.actionKind)
            assertEquals(BannerAction.USE_PC_DICTATION, banner.secondaryActionKind)
            assertEquals("Use PC Voice", banner.secondaryActionLabel)
        } finally {
            scope.cancel()
        }
    }

    // ---- Pillar 5: SSE Parser, Inline @agent Trigger, Ambient Clip Helper & Undo ----

    @Test
    fun sseParserDecodesDeltaDoneAndErrorFrames() {
        assertEquals(AgentSseEvent.Delta("Hello "), AgentSseParser.parseLine("""data: {"delta":"Hello "}"""))
        assertEquals(
            AgentSseEvent.Done("Hello world"),
            AgentSseParser.parseLine("""data: {"done":true,"answer":"Hello world","agent":"kaori"}"""),
        )
        assertEquals(
            AgentSseEvent.Error("timed out"),
            AgentSseParser.parseLine("""data: {"error":"timed out"}"""),
        )
        assertNull(AgentSseParser.parseLine(": keepalive"))
        assertNull(AgentSseParser.parseLine("data: [DONE]"))
    }

    @Test
    fun inlineAgentDetectorRecognizesBuiltInAndCustomAgentsAndBlocksPrivateFields() {
        val m = InlineAgentDetector.detect("Hey man @kaori draft a quick excuse", isPrivateField = false)
        assertNotNull(m)
        assertEquals("kaori", m!!.agentId)
        assertEquals("Kaori", m.displayName)
        assertEquals("draft a quick excuse", m.prompt)
        assertEquals("@kaori draft a quick excuse", m.fullTriggerText)

        // Custom agent slug works too
        val custom = listOf(AgentProfile("editor", "Sharp Editor", isBuiltIn = false))
        val mCustom = InlineAgentDetector.detect("@editor tighten this line", isPrivateField = false, customAgents = custom)
        assertEquals("Sharp Editor", mCustom?.displayName)

        // Private fields strictly block inline triggers
        assertNull(InlineAgentDetector.detect("@kaori tell me a secret", isPrivateField = true))
        // Unknown handle ignored (won't fire on normal Twitter/Discord @mentions!)
        assertNull(InlineAgentDetector.detect("@randomfriend see you at 8", isPrivateField = false))
        // Too-short prompt ignored
        assertNull(InlineAgentDetector.detect("@kaori hi", isPrivateField = false))
    }

    @Test
    fun inlineAgentReplaceSwapsExactSuffixAndSupportsOneTapBackspaceUndo() {
        val bridge = SimpleTestBridge("Yo @kaori say I'm running 5 min late")
        val controller = InputController()
        controller.onStartField(bridge, FieldContext.NORMAL, ImeActionKind.SEND, false, KeyboardSettings())
        val ok = controller.applyInlineAgentReplace(
            triggerSuffix = "@kaori say I'm running 5 min late",
            answer = "Running 5 mins behind, be right there!",
            bridge = bridge,
        )
        assertTrue(ok)
        assertEquals("Yo Running 5 mins behind, be right there!", bridge.text)

        controller.onKeyPressed(KeySpec("bksp", "⌫", "", role = KeyRole.BACKSPACE), bridge, KeyboardSettings())
        assertEquals("Yo @kaori say I'm running 5 min late", bridge.text)
    }

    @Test
    fun ambientClipboardHelperFiltersShortSecretAndPrivateClips() {
        assertTrue(
            AmbientAgentHelper.shouldOfferClipboardActions(
                "Hey are we still meeting up around 7 tonight or did plans shift?",
                isPrivateField = false,
                pcPaired = true,
            )
        )
        assertFalse(AmbientAgentHelper.shouldOfferClipboardActions("short text", isPrivateField = false, pcPaired = true))
        assertFalse(
            AmbientAgentHelper.shouldOfferClipboardActions(
                "ckh_superSecretLongTokenWithoutAnySpaces1234567890",
                isPrivateField = false,
                pcPaired = true,
            )
        )
        assertFalse(
            AmbientAgentHelper.shouldOfferClipboardActions(
                "Hey are we still meeting up around 7 tonight?",
                isPrivateField = true,
                pcPaired = true,
            )
        )
    }

    private class SimpleTestBridge(initial: String) : InputBridge {
        var text: String = initial
        override fun getTextBeforeCursor(maxChars: Int): String = text.takeLast(maxChars)
        override fun getTextAfterCursor(maxChars: Int): String = ""
        override fun getSelectedText(): String? = null
        override fun captureEditorSnapshot(): EditorSnapshot? = null
        override fun commitText(text: String, newCursorPosition: Int) { this.text += text }
        override fun setComposingText(text: String, newCursorPosition: Int) { this.text += text }
        override fun finishComposingText() {}
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) {
            this.text = this.text.dropLast(beforeLength.coerceAtMost(this.text.length))
        }
        override fun deleteSurroundingTextInCodePoints(beforeCodePoints: Int, afterCodePoints: Int) {
            var remaining = beforeCodePoints
            var end = this.text.length
            while (remaining > 0 && end > 0) {
                val cp = Character.codePointBefore(this.text, end)
                end -= Character.charCount(cp)
                remaining--
            }
            this.text = this.text.substring(0, end)
        }
        override fun sendBackspaceKeyEvent() { deleteSurroundingText(1, 0) }
        override fun sendEnterOrAction(imeAction: ImeActionKind) { this.text += "\n" }
        override fun moveCursorBy(deltaChars: Int) {}
        override fun selectAll() {}
        override fun performCut() {}
        override fun performCopy() {}
        override fun performPaste() {}
    }
}
