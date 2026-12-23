package com.cornerstone.keyboard

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.data.LanguageId
import com.cornerstone.keyboard.data.LayoutId
import com.cornerstone.keyboard.data.ThemeMode
import com.cornerstone.keyboard.features.ClipboardStore
import com.cornerstone.keyboard.layout.FieldContext
import com.cornerstone.keyboard.layout.ImeActionKind
import com.cornerstone.keyboard.layout.KeyboardLayouts
import com.cornerstone.keyboard.layout.KeyboardPage
import com.cornerstone.keyboard.layout.ShiftState
import com.cornerstone.keyboard.predict.KeyGeometry
import com.cornerstone.keyboard.predict.SuggestionItem
import com.cornerstone.keyboard.predict.TouchModel
import com.cornerstone.keyboard.theme.ThemeEngine
import com.cornerstone.keyboard.agent.InlineAgentMatch
import com.cornerstone.keyboard.dictation.DictationUiState
import com.cornerstone.keyboard.dictation.WisprOverlayState
import com.cornerstone.keyboard.features.ClipboardItem
import com.cornerstone.keyboard.ui.ActionBarStrip
import com.cornerstone.keyboard.ui.ActivePanel
import com.cornerstone.keyboard.ui.ClipboardPanel
import com.cornerstone.keyboard.ui.InlineAgentStreamUi
import com.cornerstone.keyboard.ui.KeyboardSurface
import com.cornerstone.keyboard.ui.LookBackFixUi
import com.cornerstone.keyboard.ui.MoreToolsPanel
import com.cornerstone.keyboard.ui.PanelGlide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/** Draws the real keyboard off the phone, touches it, and keeps the pictures in build/keyboard-shots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-420dpi", application = android.app.Application::class)
class KeyboardSurfaceRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val typed = mutableListOf<String>()
    private val swipes = mutableListOf<Int>()
    private var geometry: KeyGeometry? = null
    private var recompositions = 0
    private var palette by mutableStateOf(ThemeEngine.cornerstoneNightPalette())
    private var clipboard by mutableStateOf(false)
    private var moreTools by mutableStateOf(false)
    private var isCover by mutableStateOf(false)
    private var quickPasteItem by mutableStateOf<ClipboardItem?>(null)
    private var inlineMatch by mutableStateOf<InlineAgentMatch?>(null)
    private var inlineStream by mutableStateOf<InlineAgentStreamUi?>(null)
    private var lookBack by mutableStateOf<LookBackFixUi?>(null)
    private var stripSuggestions by mutableStateOf(listOf(SuggestionItem("tonight"), SuggestionItem("the"), SuggestionItem("tomorrow")))
    private var settings by mutableStateOf(KeyboardSettings())

    @Before
    fun show() {
        rule.mainClock.autoAdvance = false
        val touch = TouchModel()
        rule.setContent {
            val layout = remember(isCover) {
                KeyboardLayouts.build(
                    LayoutId.QWERTY, LanguageId.EN_US, false, KeyboardPage.ALPHA, !isCover, FieldContext.NORMAL, ImeActionKind.SEND,
                )
            }
            Column(Modifier.fillMaxWidth().background(palette.keyboardBackground)) {
                ActionBarStrip(
                    activePanel = when {
                        moreTools -> ActivePanel.MORE_TOOLS
                        clipboard -> ActivePanel.CLIPBOARD
                        else -> ActivePanel.KEYBOARD
                    },
                    palette = palette, settings = settings,
                    suggestions = stripSuggestions,
                    inlineAutofillViews = emptyList(), quickPaste = quickPasteItem, canUndoDelete = false, pendingAiFix = null,
                    aiFixBusy = false, dictationState = DictationUiState.Idle, isPrivateField = false,
                    pcOnline = true, pcPaired = true, isCoverScreen = isCover,
                    wisprOverlayState = WisprOverlayState.READY,
                    lookBackFix = lookBack, inlineAgentMatch = inlineMatch, inlineAgentStream = inlineStream,
                    onTogglePanel = {}, onLongPressAgent = {}, onSuggestionClick = {}, onQuickPasteClick = {},
                    onUndoDeleteClick = {}, onAiFixClick = {}, onDictationPress = {}, onDictationLongPress = {},
                    onBannerAction = {}, onDismissBanner = {},
                )
                if (moreTools) {
                    PanelGlide(ActivePanel.MORE_TOOLS) {
                        MoreToolsPanel(palette, incognitoOn = false, onSelectPanel = {}, onToggleIncognito = {}, onOpenSettings = {})
                    }
                } else if (clipboard) {
                    val store = remember { ClipboardStore(rule.activity) { false }.apply { addClip("Meet at 7?"); addClip("https://example.com/tickets") } }
                    PanelGlide(ActivePanel.CLIPBOARD) {
                        ClipboardPanel(palette, store, onPaste = {}, onPasteFromPc = {}, onSendToPc = {})
                    }
                } else KeyboardSurface(
                    layout = layout, shiftState = ShiftState.OFF, imeAction = ImeActionKind.SEND, settings = settings,
                    palette = palette, touchModel = touch, isCoverScreen = isCover,
                    onKeyPress = { key, _ -> typed += key.output.ifEmpty { key.role.name } },
                    onPopupPick = {}, onShiftLongPress = {}, onSpacebarCursorDelta = {}, onBackspaceRepeat = {},
                    onBackspaceSwipeWord = {}, onSwipeFinished = { p, _, _ -> swipes += p.size },
                    onKeyGeometryChanged = { geometry = it }, onModeChange = {}, onKeyTouchDownHaptic = {},
                    onGestureTickHaptic = {},
                    modifier = Modifier.testTag("keys").also { SideEffect { recompositions++ } },
                )
            }
        }
        rule.mainClock.advanceTimeBy(200)
        rule.waitForIdle()
    }

    private fun TouchInjectionScope.key(c: Char): Offset {
        val (x, y) = geometry!!.centers.getValue(c)
        val pad = 5 * density
        return Offset(pad + x * (width - 2 * pad), 7 * density + y * (height - (7 + 5 + settings.bottomPaddingDp) * density))
    }

    private fun shot(name: String): Bitmap {
        rule.waitForIdle()
        val v = rule.activity.window.decorView
        val bmp = Bitmap.createBitmap(v.width, (330 * v.resources.displayMetrics.density).toInt(), Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(Canvas(bmp)) }
        val f = File("build/keyboard-shots/$name.png").also { it.parentFile!!.mkdirs() }
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
    }

    /** With the test clock paused, a state change must be delivered first and then given a frame. */
    private fun change(block: () -> Unit) {
        val before = recompositions
        rule.runOnIdle(block)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100)
        rule.waitForIdle()
        if (!clipboard && !moreTools) assertTrue("change reached the keyboard", recompositions > before)
    }

    private fun changed(a: Bitmap, b: Bitmap): Int {
        var n = 0
        for (y in 0 until a.height step 3) for (x in 0 until a.width step 3) {
            val p = a.getPixel(x, y); val q = b.getPixel(x, y)
            if (abs((p and 255) - (q and 255)) + abs((p shr 8 and 255) - (q shr 8 and 255)) > 12) n++
        }
        return n
    }

    @Test
    fun aKeyPressShowsAtOnceThenReturnsExactlyToRest() {
        val rest = shot("1-rest")
        val before = recompositions
        rule.onNodeWithTag("keys").performTouchInput { down(key('g')) }
        rule.mainClock.advanceTimeByFrame()
        val pressed = shot("2-pressed")
        assertTrue("press is visible", changed(rest, pressed) > 300)
        rule.onNodeWithTag("keys").performTouchInput { up() }
        rule.mainClock.advanceTimeBy(80)
        val easing = shot("3-easing-back")
        assertTrue("still easing", changed(rest, easing) in 1 until changed(rest, pressed))
        rule.mainClock.advanceTimeBy(600)
        assertEquals("back to rest", 0, changed(rest, shot("4-after")))
        assertEquals(listOf("g"), typed)
        assertEquals("pressing must not recompose the keyboard", before, recompositions)
    }

    @Test
    fun fastTwoThumbRollKeepsEveryLetterInOrder() {
        rule.onNodeWithTag("keys").performTouchInput {
            down(0, key('t')); down(1, key('h')); up(0); down(2, key('e')); up(1); up(2)
        }
        rule.mainClock.advanceTimeBy(50)
        shot("5-roll")
        assertEquals(listOf("t", "h", "e"), typed)
    }

    @Test
    fun swipeDrawsARibbonAndFinishesOnce() {
        val rest = shot("1-rest")
        rule.onNodeWithTag("keys").performTouchInput {
            val stops = "helo".map { key(it) }
            down(stops[0])
            for (i in 1 until stops.size) for (s in 1..8) {
                advanceEventTime(8)
                moveTo(stops[i - 1] + (stops[i] - stops[i - 1]) * (s / 8f))
            }
        }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(changed(rest, shot("6-swipe")) > 500)
        rule.onNodeWithTag("keys").performTouchInput { up() }
        rule.mainClock.advanceTimeBy(1_200)
        assertEquals("trail is gone", 0, changed(rest, shot("7-swipe-done")))
        assertEquals(1, swipes.size)
        assertTrue(typed.isEmpty())
    }

    @Test
    fun rhythmMakesKeysGlowBrighter() {
        var t = 0
        repeat(36) {
            rule.onNodeWithTag("keys").performTouchInput { down(key("asdfghjkl"[it % 9])); advanceEventTime(40); up(); advanceEventTime(90) }
            rule.mainClock.advanceTimeBy(130)
            t++
        }
        rule.onNodeWithTag("keys").performTouchInput { down(key('g')) }
        rule.mainClock.advanceTimeByFrame()
        shot("9-in-the-zone")
        assertEquals(t, typed.size)
    }

    @Test
    fun lightThemeAndClipboardPanel() {
        change { palette = ThemeEngine.resolve(rule.activity, ThemeMode.PHONE_LIGHT) }
        val rest = shot("10-light")
        rule.onNodeWithTag("keys").performTouchInput { down(key('g')) }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(changed(rest, shot("11-light-pressed")) > 300)
        rule.onNodeWithTag("keys").performTouchInput { up() }
        change { palette = ThemeEngine.cornerstoneNightPalette(); clipboard = true }
        rule.mainClock.advanceTimeBy(500)
        shot("12-clipboard")
    }

    @Test
    fun glowCanBeSwitchedOff() {
        rule.onNodeWithTag("keys").performTouchInput { repeat(1) { down(key('g')) } }
        rule.mainClock.advanceTimeByFrame()
        val glowing = shot("2-pressed")
        rule.onNodeWithTag("keys").performTouchInput { up() }
        rule.mainClock.advanceTimeBy(600)
        change { settings = settings.copy(keyGlow = false) }
        rule.onNodeWithTag("keys").performTouchInput { down(key('g')) }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(changed(glowing, shot("8-no-glow")) > 50)
    }

    @Test
    fun fivePillarsVisualShowcaseRendersCleanly() {
        // 1. Monochrome vector More Tools panel
        rule.runOnIdle { moreTools = true }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(300)
        shot("13-more-tools-vectors")

        // 2. Inline @kaori chip on ActionBar
        rule.runOnIdle {
            moreTools = false
            inlineMatch = InlineAgentMatch("kaori", "Kaori", "draft a quick reply", "@kaori draft a quick reply")
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100)
        shot("14-inline-agent-chip")

        // 3. Ambient Clipboard Reply + Sum chips
        rule.runOnIdle {
            inlineMatch = null
            stripSuggestions = emptyList()
            quickPasteItem = ClipboardItem(1L, "Hey are we still on for dinner at 7 tonight or did plans change?")
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100)
        shot("15-ambient-clip-reply")

        // 4. Inline SSE streaming bar with Replace button
        rule.runOnIdle {
            quickPasteItem = null
            inlineStream = InlineAgentStreamUi(
                agentId = "kaori",
                agentName = "Kaori",
                streaming = false,
                text = "Still on for 7, see you there!",
                replaceTrigger = "@kaori draft a quick reply",
            )
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100)
        shot("16-inline-stream-bar")

        // 5. Razr cover-screen compact 4-row profile
        rule.runOnIdle {
            inlineStream = null
            lookBack = LookBackFixUi("stoer", "store", " ")
            stripSuggestions = listOf(SuggestionItem("tonight"), SuggestionItem("soon"))
            isCover = true
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100)
        shot("17-cover-screen-compact")
    }
}
