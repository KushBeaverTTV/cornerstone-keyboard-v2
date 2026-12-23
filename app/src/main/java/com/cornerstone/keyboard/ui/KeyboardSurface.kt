package com.cornerstone.keyboard.ui

import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cornerstone.keyboard.data.KeyboardMode
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.layout.ImeActionKind
import com.cornerstone.keyboard.layout.KeyRole
import com.cornerstone.keyboard.layout.KeySpec
import com.cornerstone.keyboard.layout.KeyboardLayout
import com.cornerstone.keyboard.layout.KeyboardPage
import com.cornerstone.keyboard.layout.ShiftState
import com.cornerstone.keyboard.predict.KeyGeometry
import com.cornerstone.keyboard.predict.TapPoint
import com.cornerstone.keyboard.predict.TouchModel
import com.cornerstone.keyboard.theme.KeyboardPalette
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Normalized keyboard point; overshoot may extend beyond [0..1] and is intentionally preserved. */
data class SwipePoint(val x: Float, val y: Float, val tMs: Long = 0L)

/** Key center in normalized keyboard coordinates [0..1, 0..1] for swipe matching. */
data class NormalizedKeyCenter(val char: Char, val x: Float, val y: Float)

/** Captured tap metadata passed alongside a letter press for spatial autocorrect & calibration. */
data class KeyTapMeta(
    val tapPoint: TapPoint,
    val relDx: Float,
    val relDy: Float,
)

private data class PositionedKey(
    val spec: KeySpec,
    val rect: Rect,
    val isNumberRow: Boolean = false,
)

private enum class PointerMode {
    TAP,
    POPUP,
    SWIPE,
    SPACE_CURSOR,
    BACKSPACE_REPEAT,
    BACKSPACE_SWIPE,
}

private data class ActivePointer(
    val id: PointerId,
    var key: PositionedKey,
    val downKey: PositionedKey,
    val downPos: Offset,
    var currentPos: Offset,
    val tracker: SwipeGestureTracker,
    var mode: PointerMode = PointerMode.TAP,
    var cursorAccumPx: Float = 0f,
    var backspaceDragAccumPx: Float = 0f,
    var selectedPopupIndex: Int = 0,
    var lastPreviewSentMs: Long = 0L,
    var timerJob: Job? = null,
)

/** Foldable / cover-screen detection (e.g., Motorola Razr Plus 2025 outer display). */
object FoldableLayoutProfile {
    /**
     * Detects compact outer cover screens (such as the Razr+ 2025 ~360-411dp square cover display)
     * without misclassifying normal portrait phones (~800-980dp tall) or landscape mode.
     */
    fun isCoverScreen(screenWidthDp: Int, screenHeightDp: Int, isLandscape: Boolean): Boolean {
        if (isLandscape) return false
        if (screenWidthDp <= 0 || screenHeightDp <= 0) return false
        return screenHeightDp <= 540 && screenWidthDp in 260..520
    }

    /** Exact height in dp of the key grid surface so overlay panels lock to this height (zero bounce). */
    fun computeKeyGridHeightDp(
        page: KeyboardPage,
        rowCount: Int,
        hasCompactNumberRow: Boolean,
        heightScale: Float,
        isLandscape: Boolean,
        isCoverScreen: Boolean,
    ): Float {
        val factor = when {
            isLandscape -> 0.76f
            isCoverScreen -> 0.84f
            else -> 1.0f
        }
        val baseHeight = when {
            page == KeyboardPage.NUMPAD || page == KeyboardPage.PHONE -> 56f * rowCount + 14f
            hasCompactNumberRow -> (38f + 53f * (rowCount - 1)) + 16f
            else -> (56f * rowCount) + 14f
        }
        return baseHeight * factor * heightScale
    }
}

/**
 * High-responsiveness, 120fps single-Canvas multi-touch keyboard surface.
 *
 * All keycaps, tactile 1dp depth shadows, unified custom vector icons, optical baseline-aligned
 * typography, and muted secondary hints draw in one hardware-accelerated Canvas pass with ZERO
 * Compose recompositions per keypress.
 */
@Composable
fun KeyboardSurface(
    layout: KeyboardLayout,
    shiftState: ShiftState,
    imeAction: ImeActionKind,
    settings: KeyboardSettings,
    palette: KeyboardPalette,
    touchModel: TouchModel,
    onKeyPress: (KeySpec, KeyTapMeta?) -> Unit,
    onPopupPick: (String) -> Unit,
    onShiftLongPress: () -> Unit,
    onSpacebarCursorDelta: (Int) -> Unit,
    onBackspaceRepeat: () -> Unit,
    onBackspaceSwipeWord: () -> Unit,
    onSwipeFinished: (points: List<SwipePoint>, keyCenters: List<NormalizedKeyCenter>, fallbackKey: KeySpec?) -> Unit,
    onSwipePreview: (points: List<SwipePoint>, keyCenters: List<NormalizedKeyCenter>) -> Unit = { _, _ -> },
    onKeyGeometryChanged: (KeyGeometry) -> Unit = {},
    onSpacebarLongPress: () -> Unit = {},
    smartKeyHitBoostCheck: ((candidateChar: Char) -> Boolean)? = null,
    smartKeyHitScore: ((candidateChar: Char) -> Float)? = null,
    isCoverScreen: Boolean = false,
    onFloatingDrag: (deltaXFraction: Float, deltaLiftDp: Float) -> Unit = { _, _ -> },
    onModeChange: (KeyboardMode) -> Unit,
    onKeyTouchDownHaptic: (strong: Boolean) -> Unit,
    onKeyTouchDownSound: (KeyRole) -> Unit = {},
    onGestureTickHaptic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val keyboardMode = settings.keyboardMode
    if (keyboardMode == KeyboardMode.FLOATING) {
        val density = LocalDensity.current
        BoxWithConstraints(
            modifier = modifier
                .fillMaxWidth()
                .padding(bottom = settings.floatingBottomLiftDp.dp, start = 6.dp, end = 6.dp),
        ) {
            val totalW = maxWidth
            val floatW = (totalW * 0.86f).coerceAtMost(380.dp)
            val slack = (totalW - floatW).coerceAtLeast(0.dp)
            val startOffset = slack * settings.floatingOffsetXFraction
            val totalWPx = with(density) { totalW.toPx() }.coerceAtLeast(1f)
            Surface(
                color = palette.keyboardBackground,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .offset(x = startOffset)
                    .width(floatW)
                    .shadow(12.dp, RoundedCornerShape(16.dp))
                    .border(0.75.dp, palette.keyBorder, RoundedCornerShape(16.dp)),
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(26.dp)
                            .background(palette.actionBarBackground)
                            .pointerInput(totalWPx) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    val dxFrac = dragAmount.x / totalWPx
                                    val dLiftDp = with(density) { -dragAmount.y.toDp().value }
                                    onFloatingDrag(dxFrac, dLiftDp)
                                }
                            }
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("⠿ Drag", color = palette.keyHintText, fontSize = 11.sp)
                        Text(
                            "Dock",
                            color = palette.actionKeySurface,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { onModeChange(KeyboardMode.STANDARD) },
                        )
                    }
                    KeyGridSurface(
                        layout = layout,
                        shiftState = shiftState,
                        imeAction = imeAction,
                        settings = settings,
                        palette = palette,
                        touchModel = touchModel,
                        splitMode = false,
                        onKeyPress = onKeyPress,
                        onPopupPick = onPopupPick,
                        onShiftLongPress = onShiftLongPress,
                        onSpacebarLongPress = onSpacebarLongPress,
                        onSpacebarCursorDelta = onSpacebarCursorDelta,
                        onBackspaceRepeat = onBackspaceRepeat,
                        onBackspaceSwipeWord = onBackspaceSwipeWord,
                        onSwipeFinished = onSwipeFinished,
                        onSwipePreview = onSwipePreview,
                        onKeyGeometryChanged = onKeyGeometryChanged,
                        smartKeyHitBoostCheck = smartKeyHitBoostCheck,
                        smartKeyHitScore = smartKeyHitScore,
                        isCoverScreen = isCoverScreen,
                        onKeyTouchDownHaptic = onKeyTouchDownHaptic,
                        onKeyTouchDownSound = onKeyTouchDownSound,
                        onGestureTickHaptic = onGestureTickHaptic,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        return
    }

    val effectiveBottomPad = if (isCoverScreen) settings.bottomPaddingDp.coerceAtMost(2f) else settings.bottomPaddingDp
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.keyboardBackground)
            .padding(bottom = effectiveBottomPad.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (keyboardMode == KeyboardMode.ONE_HANDED_RIGHT) {
            OneHandedGutter(
                palette = palette,
                isOnLeftGutter = true,
                onSwapSide = { onModeChange(KeyboardMode.ONE_HANDED_LEFT) },
                onExpand = { onModeChange(KeyboardMode.STANDARD) },
            )
        }

        val boardWeight = when (keyboardMode) {
            KeyboardMode.ONE_HANDED_LEFT, KeyboardMode.ONE_HANDED_RIGHT -> 0.84f
            else -> 1f
        }

        KeyGridSurface(
            layout = layout,
            shiftState = shiftState,
            imeAction = imeAction,
            settings = settings,
            palette = palette,
            touchModel = touchModel,
            splitMode = keyboardMode == KeyboardMode.SPLIT,
            onKeyPress = onKeyPress,
            onPopupPick = onPopupPick,
            onShiftLongPress = onShiftLongPress,
            onSpacebarLongPress = onSpacebarLongPress,
            onSpacebarCursorDelta = onSpacebarCursorDelta,
            onBackspaceRepeat = onBackspaceRepeat,
            onBackspaceSwipeWord = onBackspaceSwipeWord,
            onSwipeFinished = onSwipeFinished,
            onSwipePreview = onSwipePreview,
            onKeyGeometryChanged = onKeyGeometryChanged,
            smartKeyHitBoostCheck = smartKeyHitBoostCheck,
            smartKeyHitScore = smartKeyHitScore,
            isCoverScreen = isCoverScreen,
            onKeyTouchDownHaptic = onKeyTouchDownHaptic,
            onKeyTouchDownSound = onKeyTouchDownSound,
            onGestureTickHaptic = onGestureTickHaptic,
            modifier = Modifier.weight(boardWeight),
        )

        if (keyboardMode == KeyboardMode.ONE_HANDED_LEFT) {
            OneHandedGutter(
                palette = palette,
                isOnLeftGutter = false,
                onSwapSide = { onModeChange(KeyboardMode.ONE_HANDED_RIGHT) },
                onExpand = { onModeChange(KeyboardMode.STANDARD) },
            )
        }
    }
}

@Composable
private fun OneHandedGutter(
    palette: KeyboardPalette,
    isOnLeftGutter: Boolean,
    onSwapSide: () -> Unit,
    onExpand: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(46.dp)
            .padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            color = palette.functionalKeySurface,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .size(38.dp)
                .clickable(onClick = onExpand),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.size(18.dp)) {
                    val sw = 1.7.dp.toPx()
                    val p = size.width * 0.16f
                    val e = size.width - p
                    val arm = size.width * 0.28f
                    drawLine(palette.functionalKeyText, Offset(p, e), Offset(e, p), sw, cap = StrokeCap.Round)
                    drawLine(palette.functionalKeyText, Offset(e - arm, p), Offset(e, p), sw, cap = StrokeCap.Round)
                    drawLine(palette.functionalKeyText, Offset(e, p), Offset(e, p + arm), sw, cap = StrokeCap.Round)
                    drawLine(palette.functionalKeyText, Offset(p, e - arm), Offset(p, e), sw, cap = StrokeCap.Round)
                    drawLine(palette.functionalKeyText, Offset(p, e), Offset(p + arm, e), sw, cap = StrokeCap.Round)
                }
            }
        }
        Surface(
            color = palette.functionalKeySurface,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .size(38.dp)
                .clickable(onClick = onSwapSide),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.size(18.dp)) {
                    val sw = 1.8.dp.toPx()
                    val cy = size.height / 2f
                    val left = size.width * 0.18f
                    val right = size.width * 0.82f
                    val head = size.width * 0.24f
                    drawLine(palette.functionalKeyText, Offset(left, cy), Offset(right, cy), sw, cap = StrokeCap.Round)
                    if (isOnLeftGutter) {
                        drawLine(palette.functionalKeyText, Offset(left + head, cy - head), Offset(left, cy), sw, cap = StrokeCap.Round)
                        drawLine(palette.functionalKeyText, Offset(left + head, cy + head), Offset(left, cy), sw, cap = StrokeCap.Round)
                    } else {
                        drawLine(palette.functionalKeyText, Offset(right - head, cy - head), Offset(right, cy), sw, cap = StrokeCap.Round)
                        drawLine(palette.functionalKeyText, Offset(right - head, cy + head), Offset(right, cy), sw, cap = StrokeCap.Round)
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyGridSurface(
    layout: KeyboardLayout,
    shiftState: ShiftState,
    imeAction: ImeActionKind,
    settings: KeyboardSettings,
    palette: KeyboardPalette,
    touchModel: TouchModel,
    splitMode: Boolean,
    onKeyPress: (KeySpec, KeyTapMeta?) -> Unit,
    onPopupPick: (String) -> Unit,
    onShiftLongPress: () -> Unit,
    onSpacebarLongPress: () -> Unit,
    onSpacebarCursorDelta: (Int) -> Unit,
    onBackspaceRepeat: () -> Unit,
    onBackspaceSwipeWord: () -> Unit,
    onSwipeFinished: (List<SwipePoint>, List<NormalizedKeyCenter>, KeySpec?) -> Unit,
    onSwipePreview: (List<SwipePoint>, List<NormalizedKeyCenter>) -> Unit,
    onKeyGeometryChanged: (KeyGeometry) -> Unit,
    smartKeyHitBoostCheck: ((Char) -> Boolean)?,
    smartKeyHitScore: ((Char) -> Float)?,
    isCoverScreen: Boolean,
    onKeyTouchDownHaptic: (Boolean) -> Unit,
    onKeyTouchDownSound: (KeyRole) -> Unit,
    onGestureTickHaptic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val currentLayout by rememberUpdatedState(layout)
    val currentSettings by rememberUpdatedState(settings)
    val currentOnKeyPress by rememberUpdatedState(onKeyPress)
    val currentOnPopupPick by rememberUpdatedState(onPopupPick)
    val currentOnShiftLongPress by rememberUpdatedState(onShiftLongPress)
    val currentOnSpaceLongPress by rememberUpdatedState(onSpacebarLongPress)
    val currentOnSpaceCursor by rememberUpdatedState(onSpacebarCursorDelta)
    val currentOnBkspRepeat by rememberUpdatedState(onBackspaceRepeat)
    val currentOnBkspSwipe by rememberUpdatedState(onBackspaceSwipeWord)
    val currentOnSwipeFinished by rememberUpdatedState(onSwipeFinished)
    val currentOnSwipePreview by rememberUpdatedState(onSwipePreview)
    val currentSmartBoost by rememberUpdatedState(smartKeyHitBoostCheck)
    val currentSmartScore by rememberUpdatedState(smartKeyHitScore)
    val currentOnDownHaptic by rememberUpdatedState(onKeyTouchDownHaptic)
    val currentOnDownSound by rememberUpdatedState(onKeyTouchDownSound)
    val currentOnTickHaptic by rememberUpdatedState(onGestureTickHaptic)

    val hasCompactNumberRow = layout.page == KeyboardPage.ALPHA &&
        layout.rows.size >= 5 &&
        layout.rows.firstOrNull()?.keys?.all { it.role == KeyRole.NUMBER } == true

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    // Proportional row heights: number row is ~72% height (Gboard proportion), letter rows stay tall & comfy,
    // cover screens compact cleanly for 1-thumb typing, and landscape leaves text field headroom.
    val totalHeightDp = remember(layout.page, layout.rows.size, hasCompactNumberRow, settings.keyboardHeightScale, isLandscape, isCoverScreen) {
        FoldableLayoutProfile.computeKeyGridHeightDp(
            page = layout.page,
            rowCount = layout.rows.size,
            hasCompactNumberRow = hasCompactNumberRow,
            heightScale = settings.keyboardHeightScale,
            isLandscape = isLandscape,
            isCoverScreen = isCoverScreen,
        ).dp
    }

    // Everything that moves lives in plain objects and is read only while drawing, so a key press
    // never recomposes anything. `frame` is the single signal that asks for a redraw.
    val motion = remember { KeyMotion() }
    val momentum = remember { TypingMomentum() }
    val ribbon = remember { SwipeRibbon() }
    val pressedNow = remember { HashSet<String>(8) }
    var frame by remember { mutableIntStateOf(0) }
    val wake = remember { Channel<Unit>(Channel.CONFLATED) }
    var activePopupKey by remember { mutableStateOf<PositionedKey?>(null) }
    var activePopupIndex by remember { mutableIntStateOf(0) }
    val density0 = density.density
    // Honour the phone's "remove animations" accessibility setting.
    val glowAllowed = remember { ValueAnimator.areAnimatorsEnabled() }

    // Runs only while something is moving, then sleeps until the next touch.
    LaunchedEffect(Unit) {
        for (signal in wake) {
            do {
                val moving = withFrameNanos { now ->
                    val keysMoving = motion.step(now)
                    val trailMoving = ribbon.build(now / 1_000_000L, TRAIL_WIDTH_DP * density0)
                    frame++
                    keysMoving || trailMoving
                }
            } while (moving)
        }
    }

    LaunchedEffect(layout.page) {
        pressedNow.clear()
        motion.clear()
        ribbon.clear()
        activePopupKey = null
        frame++
    }

    // Reusable native Paint instances — zero per-frame allocations!
    val letterPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
    }
    val mediumPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }
    val hintPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeightDp)
            .padding(start = 5.dp, end = 5.dp, top = 7.dp, bottom = 5.dp),
    ) {
        val boardWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val boardHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val keyGapX = with(density) { 5.dp.toPx() }
        val keyGapY = with(density) { 8.dp.toPx() }
        val splitGapPx = if (splitMode) with(density) { 44.dp.toPx() } else 0f

        val positionedKeys = remember(layout, boardWidthPx, boardHeightPx, splitMode, hasCompactNumberRow) {
            computePositionedKeys(
                layout = layout,
                widthPx = boardWidthPx,
                heightPx = boardHeightPx,
                gapX = keyGapX,
                gapY = keyGapY,
                splitGapPx = splitGapPx,
                compactFirstRow = hasCompactNumberRow,
            )
        }
        val currentPositioned by rememberUpdatedState(positionedKeys)

        val normalizedKeyCenters = remember(positionedKeys, boardWidthPx, boardHeightPx, touchModel) {
            positionedKeys.mapNotNull { pk ->
                val out = pk.spec.output
                if (pk.spec.role == KeyRole.LETTER && out.length == 1 && out[0].isLetter()) {
                    val ch = out[0].lowercaseChar()
                    // Blend 60% of the user's calibrated per-key thumb landing bias so swipe
                    // endpoints align with their real physical grip on this device.
                    val (tdx, tdy) = touchModel.offsetFor(ch)
                    val cx = pk.rect.center.x + tdx * pk.rect.width * 0.60f
                    val cy = pk.rect.center.y + tdy * pk.rect.height * 0.60f
                    NormalizedKeyCenter(
                        char = ch,
                        x = cx / boardWidthPx,
                        y = cy / boardHeightPx,
                    )
                } else {
                    null
                }
            }
        }
        val currentCenters by rememberUpdatedState(normalizedKeyCenters)

        // Publish live key geometry so PredictionEngine can score actual thumb coordinates
        LaunchedEffect(positionedKeys, boardWidthPx, boardHeightPx) {
            val letterKeys = positionedKeys.filter { it.spec.role == KeyRole.LETTER && it.spec.output.length == 1 }
            if (letterKeys.isNotEmpty()) {
                val centers = HashMap<Char, Pair<Float, Float>>(letterKeys.size)
                var sumW = 0f
                var sumH = 0f
                for (pk in letterKeys) {
                    centers[pk.spec.output[0].lowercaseChar()] =
                        (pk.rect.center.x / boardWidthPx) to (pk.rect.center.y / boardHeightPx)
                    sumW += pk.rect.width
                    sumH += pk.rect.height
                }
                val avgW = (sumW / letterKeys.size) / boardWidthPx
                val avgH = (sumH / letterKeys.size) / boardHeightPx
                onKeyGeometryChanged(KeyGeometry(centers, avgW, avgH))
            }
        }

        // Responsive, human-calibrated touch thresholds (shared with SwipeGestureTracker & unit tests)
        val swipeEngagePx = with(density) { SwipeGestureTracker.SWIPE_ENGAGE_DP.dp.toPx() }
        val minSwipeCommitPx = with(density) { SwipeGestureTracker.MIN_SWIPE_COMMIT_DP.dp.toPx() }
        val popupCancelMovePx = with(density) { SwipeGestureTracker.POPUP_CANCEL_MOVE_DP.dp.toPx() }
        val stationaryRollSlopPx = with(density) { SwipeGestureTracker.STATIONARY_ROLL_SLOP_DP.dp.toPx() }
        val dragLogPx = with(density) { 14.dp.toPx() }
        val dragSwitchSlopPx = with(density) { 8.dp.toPx() }
        val spaceStepPx = with(density) { 12.dp.toPx() }
        val spaceEngagePx = with(density) { 14.dp.toPx() }
        val bkspStepPx = with(density) { 28.dp.toPx() }
        val bkspEngagePx = with(density) { 24.dp.toPx() }
        val popupCellPx = with(density) { 42.dp.toPx() }

        val cornerRadiusPx = with(density) { settings.keyCornerRadiusDp.dp.toPx() }
        val shadowOffsetPx = with(density) { 1.35.dp.toPx() }
        val borderWidthPx = with(density) { 0.55.dp.toPx() }
        val letterTextSizePx = with(density) { 22.5.sp.toPx() }
        val numberRowTextSizePx = with(density) { 16.sp.toPx() }
        val punctTextSizePx = with(density) { 22.sp.toPx() }
        val smallLabelSizePx = with(density) { 13.5.sp.toPx() }
        val spaceLabelSizePx = with(density) { 12.sp.toPx() }
        val hintTextSizePx = with(density) { 10.5.sp.toPx() }
        val hintPadEndPx = with(density) { 5.5.dp.toPx() }
        val hintPadTopPx = with(density) { 3.5.dp.toPx() }
        val hintLetterShiftPx = with(density) { 0.8.dp.toPx() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(boardWidthPx, boardHeightPx) {
                    val pointers = mutableMapOf<PointerId, ActivePointer>()

                    // Touch time and frame time share one clock, so animations start from the touch itself.
                    fun syncPressedVisuals(uptimeMs: Long) {
                        val now = uptimeMs * 1_000_000L
                        val held = pointers.values
                            .filter { it.mode != PointerMode.SWIPE }
                            .mapTo(HashSet(4)) { it.key.spec.id }
                        for (id in pressedNow) if (id !in held) motion.release(id, now)
                        for (track in pointers.values) {
                            if (track.mode == PointerMode.SWIPE) continue
                            val spec = track.key.spec
                            if (spec.id in pressedNow) continue
                            val bubble = currentSettings.showKeyPreview && track.mode == PointerMode.TAP &&
                                (spec.role == KeyRole.LETTER || spec.role == KeyRole.NUMBER || spec.role == KeyRole.PUNCTUATION)
                            val heat = when (spec.role) {
                                KeyRole.BACKSPACE -> { momentum.onMistake(now); 0f }
                                KeyRole.SHIFT -> momentum.value(now)
                                else -> momentum.onTap(now)
                            }
                            motion.press(spec.id, now, bubble, if (glowAllowed && currentSettings.keyGlow) GLOW_BASE + GLOW_HEAT * heat else 0f)
                        }
                        pressedNow.clear()
                        pressedNow.addAll(held)
                        frame++
                        wake.trySend(Unit)
                    }

                    fun trail(x: Float, y: Float, tMs: Long) {
                        ribbon.add(x, y, tMs)
                        wake.trySend(Unit)
                    }

                    /** Start the visible trail from the samples already collected since touch-down. */
                    fun startTrail(track: ActivePointer, uptimeMs: Long) {
                        ribbon.clear()
                        track.tracker.forEachSample { x, y, t -> ribbon.add(x, y, t) }
                        motion.hideBubble(track.key.spec.id)
                        syncPressedVisuals(uptimeMs)
                        wake.trySend(Unit)
                    }

                    /**
                     * Shared tap commit path for both single-finger release AND fast two-thumb rolling.
                     * Hit-tests from touch-DOWN weighted position (85% down, 15% current) instead of
                     * lift-off drift, applies dictionary smart-hit boost, and computes clean TouchModel
                     * offsets relative to the ACTUAL committed key rect.
                     */
                    fun commitTapPointer(track: ActivePointer, releasePos: Offset) {
                        val hitPos = Offset(
                            track.downPos.x * 0.85f + releasePos.x * 0.15f,
                            track.downPos.y * 0.85f + releasePos.y * 0.15f,
                        )
                        val releaseKey = if (track.key.spec.role == KeyRole.LETTER) {
                            findSmartKey(
                                keys = currentPositioned,
                                pos = hitPos,
                                fallbackKey = track.key,
                                boostCheck = if (currentSettings.smartKeyHitBoost) currentSmartBoost else null,
                                probScore = if (currentSettings.smartKeyHitBoost) currentSmartScore else null,
                                touchModel = touchModel,
                            )
                        } else {
                            track.key
                        }
                        val meta = if (releaseKey.spec.role == KeyRole.LETTER && releaseKey.spec.output.length == 1) {
                            val anchor = releaseKey.rect
                            KeyTapMeta(
                                tapPoint = TapPoint(
                                    normX = (hitPos.x / boardWidthPx).coerceIn(0f, 1f),
                                    normY = (hitPos.y / boardHeightPx).coerceIn(0f, 1f),
                                ),
                                relDx = (hitPos.x - anchor.center.x) / anchor.width.coerceAtLeast(1f),
                                relDy = (hitPos.y - anchor.center.y) / anchor.height.coerceAtLeast(1f),
                            )
                        } else {
                            null
                        }
                        currentOnKeyPress(releaseKey.spec, meta)
                    }

                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            // Clear orphaned pointers ONLY on genuine Android ACTION_CANCEL (every
                            // change is neither pressed nor a normal UP/DOWN). NEVER clear on
                            // PointerEventType.Exit while a finger is still pressed — gliding near
                            // the Q/A/Z/P/L/M edge emits Exit mid-swipe!
                            if (event.changes.isNotEmpty() &&
                                event.changes.all { !it.pressed && !it.changedToUpIgnoreConsumed() && !it.changedToDownIgnoreConsumed() }
                            ) {
                                if (pointers.isNotEmpty()) {
                                    com.cornerstone.keyboard.ime.SwipeDiagLog.record("cancel_clear count=${pointers.size}")
                                    pointers.values.forEach { it.timerJob?.cancel() }
                                    pointers.clear()
                                    ribbon.clear()
                                    activePopupKey = null
                                    syncPressedVisuals(event.changes.first().uptimeMillis)
                                }
                                continue
                            }
                            for (change in event.changes) {
                                val id = change.id
                                val pos = change.position

                                if (change.changedToDownIgnoreConsumed()) {
                                    change.consume()
                                    // A second finger must not type into or corrupt an active glide trail.
                                    if (pointers.values.any { it.mode == PointerMode.SWIPE }) continue
                                    val hit = findNearestKey(currentPositioned, pos, touchModel) ?: continue

                                    // Fast two-thumb rolling: only auto-commit an earlier pointer that
                                    // is genuinely stationary (< 5dp moved). Never steal a thumb that
                                    // already started gliding into a swipe if palm/edge touches down!
                                    val earlierTaps = pointers.values.filter {
                                        it.mode == PointerMode.TAP &&
                                            it.key.spec.role != KeyRole.SHIFT &&
                                            it.key.spec.role != KeyRole.BACKSPACE &&
                                            it.tracker.maxDisplacementPx < stationaryRollSlopPx
                                    }.toList()
                                    for (earlier in earlierTaps) {
                                        earlier.timerJob?.cancel()
                                        commitTapPointer(earlier, earlier.currentPos)
                                        pointers.remove(earlier.id)
                                    }

                                    val track = ActivePointer(
                                        id = id,
                                        key = hit,
                                        downKey = hit,
                                        downPos = pos,
                                        currentPos = pos,
                                        tracker = SwipeGestureTracker(pos.x, pos.y, downTimeMs = change.uptimeMillis),
                                    )
                                    pointers[id] = track

                                    val isFunctional = hit.spec.role != KeyRole.LETTER && hit.spec.role != KeyRole.NUMBER
                                    currentOnDownHaptic(isFunctional)
                                    currentOnDownSound(hit.spec.role)

                                    when {
                                        hit.spec.role == KeyRole.BACKSPACE -> {
                                            track.timerJob = scope.launch {
                                                delay(340L)
                                                if (pointers[id] == track && track.mode == PointerMode.TAP) {
                                                    track.mode = PointerMode.BACKSPACE_REPEAT
                                                    var repeats = 0
                                                    while (isActive && pointers[id] == track && track.mode == PointerMode.BACKSPACE_REPEAT) {
                                                        if (repeats >= 14) {
                                                            currentOnBkspSwipe()
                                                        } else {
                                                            currentOnBkspRepeat()
                                                        }
                                                        currentOnTickHaptic()
                                                        repeats++
                                                        delay(if (repeats > 8) 42L else 62L)
                                                    }
                                                }
                                            }
                                        }
                                        hit.spec.role == KeyRole.SHIFT -> {
                                            track.timerJob = scope.launch {
                                                delay(360L)
                                                if (pointers[id] == track && track.mode == PointerMode.TAP) {
                                                    track.mode = PointerMode.POPUP
                                                    currentOnDownHaptic(true)
                                                    currentOnShiftLongPress()
                                                }
                                            }
                                        }
                                        hit.spec.role == KeyRole.SPACE -> {
                                            track.timerJob = scope.launch {
                                                delay(420L)
                                                if (pointers[id] == track && track.mode == PointerMode.TAP) {
                                                    track.mode = PointerMode.POPUP
                                                    currentOnDownHaptic(true)
                                                    currentOnSpaceLongPress()
                                                }
                                            }
                                        }
                                        hit.spec.popups.isNotEmpty() -> {
                                            track.timerJob = scope.launch {
                                                // Give swipe typists slightly more breathing room (380ms) so
                                                // slow-starting glides don't trigger accented-char popups.
                                                val popupDelay = if (currentSettings.swipeTyping && hit.spec.role == KeyRole.LETTER) 380L else 310L
                                                delay(popupDelay)
                                                if (pointers[id] == track && track.mode == PointerMode.TAP) {
                                                    track.mode = PointerMode.POPUP
                                                    track.selectedPopupIndex = 0
                                                    activePopupKey = hit
                                                    activePopupIndex = 0
                                                    motion.hideBubble(hit.spec.id)
                                                    frame++
                                                    currentOnTickHaptic()
                                                }
                                            }
                                        }
                                    }
                                    syncPressedVisuals(change.uptimeMillis)
                                } else if (change.changedToUpIgnoreConsumed()) {
                                    change.consume()
                                    val track = pointers.remove(id)
                                    if (track != null) {
                                        track.timerJob?.cancel()
                                        when (track.mode) {
                                            PointerMode.TAP -> {
                                                // Fast flicks at 120Hz/165Hz can coalesce MOVE straight into UP
                                                // (or jump from <22dp to >=26dp on lift-off). Check full trail
                                                // before falling back to a single-letter tap!
                                                val canPromoteToSwipe = track.downKey.spec.role == KeyRole.LETTER &&
                                                    currentLayout.page == KeyboardPage.ALPHA &&
                                                    currentSettings.swipeTyping &&
                                                    pointers.values.none {
                                                        it.mode == PointerMode.SWIPE ||
                                                            it.mode == PointerMode.POPUP ||
                                                            it.mode == PointerMode.SPACE_CURSOR
                                                    }
                                                if (canPromoteToSwipe) {
                                                    for (h in change.historical) {
                                                        track.tracker.addSample(h.position.x, h.position.y, tMs = h.uptimeMillis)
                                                    }
                                                    track.tracker.addSample(pos.x, pos.y, tMs = change.uptimeMillis, force = true)
                                                }
                                                if (canPromoteToSwipe && track.tracker.shouldCommitAsSwipe(minSwipeCommitPx)) {
                                                    startTrail(track, change.uptimeMillis)
                                                    val pts = track.tracker.toNormalizedSwipePoints(boardWidthPx, boardHeightPx)
                                                    currentOnSwipeFinished(pts, currentCenters, track.downKey.spec)
                                                } else {
                                                    if (track.downKey.spec.role == KeyRole.LETTER && track.tracker.maxDisplacementPx >= dragLogPx) {
                                                        val dispDp = (track.tracker.maxDisplacementPx / density.density).roundToInt()
                                                        val pathDp = (track.tracker.totalPathPx / density.density).roundToInt()
                                                        com.cornerstone.keyboard.ime.SwipeDiagLog.record(
                                                            "tap_after_drag dispDp=$dispDp pathDp=$pathDp pts=${track.tracker.pointCount} swipeOn=${currentSettings.swipeTyping}",
                                                        )
                                                    }
                                                    commitTapPointer(track, pos)
                                                }
                                            }
                                            PointerMode.POPUP -> {
                                                val popups = track.key.spec.popups
                                                if (popups.isNotEmpty()) {
                                                    val pick = popups.getOrNull(track.selectedPopupIndex) ?: popups.first()
                                                    currentOnPopupPick(pick)
                                                }
                                                activePopupKey = null
                                            }
                                            PointerMode.SWIPE -> {
                                                // Capture any batched hardware samples right before lift-off!
                                                for (h in change.historical) {
                                                    if (track.tracker.addSample(h.position.x, h.position.y, tMs = h.uptimeMillis)) {
                                                        trail(h.position.x, h.position.y, h.uptimeMillis)
                                                    }
                                                }
                                                // Preserve exact lift-off point even on fast 2-event flicks.
                                                if (track.tracker.addSample(pos.x, pos.y, tMs = change.uptimeMillis, force = true)) {
                                                    trail(pos.x, pos.y, change.uptimeMillis)
                                                }
                                                if (track.tracker.shouldCommitAsSwipe(minSwipeCommitPx)) {
                                                    val pts = track.tracker.toNormalizedSwipePoints(boardWidthPx, boardHeightPx)
                                                    val fallbackSpec = if (track.downKey.spec.role == KeyRole.LETTER) {
                                                        track.downKey.spec
                                                    } else {
                                                        currentPositioned
                                                            .filter { it.spec.role == KeyRole.LETTER }
                                                            .minByOrNull { hypot(track.downPos.x - it.rect.center.x, track.downPos.y - it.rect.center.y) }
                                                            ?.spec ?: track.downKey.spec
                                                    }
                                                    currentOnSwipeFinished(pts, currentCenters, fallbackSpec)
                                                } else {
                                                    val dispDp = (track.tracker.maxDisplacementPx / density.density).roundToInt()
                                                    val pathDp = (track.tracker.totalPathPx / density.density).roundToInt()
                                                    com.cornerstone.keyboard.ime.SwipeDiagLog.record(
                                                        "swipe_too_short dispDp=$dispDp pathDp=$pathDp pts=${track.tracker.pointCount}",
                                                    )
                                                    commitTapPointer(track, track.downPos)
                                                }
                                            }
                                            PointerMode.SPACE_CURSOR,
                                            PointerMode.BACKSPACE_REPEAT,
                                            PointerMode.BACKSPACE_SWIPE -> {
                                                // Already applied incrementally while dragging/holding.
                                            }
                                        }
                                    }
                                    syncPressedVisuals(change.uptimeMillis)
                                } else if (change.pressed) {
                                    val track = pointers[id] ?: continue
                                    val dxTotal = pos.x - track.downPos.x
                                    val dyTotal = pos.y - track.downPos.y
                                    val deltaX = pos.x - track.currentPos.x
                                    track.currentPos = pos

                                    // Feed all batched 120Hz/165Hz hardware samples into the gesture tracker
                                    // for letters AND border keys (number row, space, punctuation) so swipes
                                    // whose thumb landed 3px into a border key still keep their full curve!
                                    val trackSamplesForSwipe = track.downKey.spec.role == KeyRole.LETTER ||
                                        (currentLayout.page == KeyboardPage.ALPHA && currentSettings.swipeTyping &&
                                            (track.downKey.spec.role == KeyRole.NUMBER ||
                                                track.downKey.spec.role == KeyRole.SPACE ||
                                                track.downKey.spec.role == KeyRole.PUNCTUATION))
                                    if (trackSamplesForSwipe) {
                                        for (h in change.historical) {
                                            if (track.tracker.addSample(h.position.x, h.position.y, tMs = h.uptimeMillis) && track.mode == PointerMode.SWIPE) {
                                                trail(h.position.x, h.position.y, h.uptimeMillis)
                                            }
                                        }
                                        if (track.tracker.addSample(pos.x, pos.y, tMs = change.uptimeMillis) && track.mode == PointerMode.SWIPE) {
                                            trail(pos.x, pos.y, change.uptimeMillis)
                                        }
                                    }

                                    when (track.mode) {
                                        PointerMode.TAP -> {
                                            val noOtherGesture = pointers.values.none {
                                                it.id != id && (it.mode == PointerMode.SWIPE || it.mode == PointerMode.POPUP || it.mode == PointerMode.SPACE_CURSOR)
                                            }
                                            val swipeEnabledOnAlpha = currentLayout.page == KeyboardPage.ALPHA &&
                                                currentSettings.swipeTyping &&
                                                noOtherGesture
                                            val swipeEligible = track.downKey.spec.role == KeyRole.LETTER && swipeEnabledOnAlpha
                                            // Rescue swipes where thumb touched down slightly into compact number row,
                                            // top border of spacebar (gliding UP into letters), or comma/period!
                                            val currentOverKey = if (!swipeEligible && swipeEnabledOnAlpha && track.tracker.shouldEngageSwipe(swipeEngagePx)) {
                                                findNearestKey(currentPositioned, pos, touchModel)
                                            } else {
                                                null
                                            }
                                            val borderSwipeRescue = swipeEnabledOnAlpha && !swipeEligible &&
                                                currentOverKey?.spec?.role == KeyRole.LETTER &&
                                                when (track.downKey.spec.role) {
                                                    KeyRole.NUMBER, KeyRole.PUNCTUATION -> true
                                                    KeyRole.SPACE -> dyTotal <= -swipeEngagePx * 0.85f && abs(dyTotal) > abs(dxTotal) * 0.75f
                                                    else -> false
                                                }

                                            // Cancel popup timer as soon as the thumb starts gliding so a slow start
                                            // NEVER hijacks a swipe into an accented-character popup!
                                            if ((swipeEligible || borderSwipeRescue) && track.tracker.shouldCancelPopup(popupCancelMovePx)) {
                                                track.timerJob?.cancel()
                                            }

                                            when {
                                                // Responsive Swipe / Glide typing (engages at 18dp, keeps full start curve,
                                                // and rescues border starts from number row / space top edge / punctuation!)
                                                (swipeEligible && track.tracker.shouldEngageSwipe(swipeEngagePx)) || borderSwipeRescue -> {
                                                    if (borderSwipeRescue) {
                                                        com.cornerstone.keyboard.ime.SwipeDiagLog.record("border_swipe_promote from=${track.downKey.spec.role}")
                                                    }
                                                    track.timerJob?.cancel()
                                                    track.mode = PointerMode.SWIPE
                                                    startTrail(track, change.uptimeMillis)
                                                    currentOnTickHaptic()
                                                    val nowMs = System.currentTimeMillis()
                                                    track.lastPreviewSentMs = nowMs
                                                    currentOnSwipePreview(
                                                        track.tracker.toNormalizedSwipePoints(boardWidthPx, boardHeightPx),
                                                        currentCenters,
                                                    )
                                                }
                                                // Spacebar swipe cursor control (horizontal only — upward glide rescues to swipe above)
                                                track.key.spec.role == KeyRole.SPACE &&
                                                    currentSettings.spacebarCursorControl &&
                                                    abs(dxTotal) >= spaceEngagePx &&
                                                    abs(dxTotal) >= abs(dyTotal) -> {
                                                    track.timerJob?.cancel()
                                                    track.mode = PointerMode.SPACE_CURSOR
                                                    track.cursorAccumPx = dxTotal
                                                }
                                                // Backspace swipe left word deletion
                                                track.key.spec.role == KeyRole.BACKSPACE &&
                                                    currentSettings.backspaceSwipeDelete &&
                                                    dxTotal <= -bkspEngagePx -> {
                                                    track.timerJob?.cancel()
                                                    track.mode = PointerMode.BACKSPACE_SWIPE
                                                    track.backspaceDragAccumPx = 0f
                                                    currentOnBkspSwipe()
                                                    currentOnTickHaptic()
                                                }
                                                // Only allow drag-switching keys when swipe typing is disabled;
                                                // when swipe is on, sliding across keys must preserve downKey!
                                                !currentSettings.swipeTyping &&
                                                    track.key.spec.role == KeyRole.LETTER &&
                                                    !track.key.rect.inflate(dragSwitchSlopPx).contains(pos) -> {
                                                    val movedKey = findNearestKey(currentPositioned, pos, touchModel)
                                                    if (movedKey != null &&
                                                        movedKey.spec.id != track.key.spec.id &&
                                                        movedKey.spec.role == KeyRole.LETTER
                                                    ) {
                                                        track.timerJob?.cancel()
                                                        track.key = movedKey
                                                        syncPressedVisuals(change.uptimeMillis)
                                                    }
                                                }
                                            }
                                        }
                                        PointerMode.POPUP -> {
                                            // If the user paused 380ms on a letter and then started gliding vertically
                                            // across rows to swipe a word, escape POPUP straight into SWIPE!
                                            if (track.downKey.spec.role == KeyRole.LETTER &&
                                                currentLayout.page == KeyboardPage.ALPHA &&
                                                currentSettings.swipeTyping &&
                                                abs(dyTotal) >= swipeEngagePx * 1.35f
                                            ) {
                                                activePopupKey = null
                                                track.mode = PointerMode.SWIPE
                                                startTrail(track, change.uptimeMillis)
                                                currentOnTickHaptic()
                                            } else {
                                                val popups = track.key.spec.popups
                                                if (popups.isNotEmpty()) {
                                                    val offsetIdx = (dxTotal / popupCellPx).roundToInt()
                                                    val clamped = offsetIdx.coerceIn(0, popups.lastIndex)
                                                    if (clamped != track.selectedPopupIndex) {
                                                        track.selectedPopupIndex = clamped
                                                        activePopupIndex = clamped
                                                        currentOnTickHaptic()
                                                    }
                                                }
                                            }
                                        }
                                        PointerMode.SWIPE -> {
                                            val nowMs = System.currentTimeMillis()
                                            if (nowMs - track.lastPreviewSentMs >= 72L) {
                                                track.lastPreviewSentMs = nowMs
                                                currentOnSwipePreview(
                                                    track.tracker.toNormalizedSwipePoints(boardWidthPx, boardHeightPx),
                                                    currentCenters,
                                                )
                                            }
                                        }
                                        PointerMode.SPACE_CURSOR -> {
                                            track.cursorAccumPx += deltaX
                                            val steps = (track.cursorAccumPx / spaceStepPx).toInt()
                                            if (steps != 0) {
                                                track.cursorAccumPx -= steps * spaceStepPx
                                                currentOnSpaceCursor(steps)
                                                currentOnTickHaptic()
                                            }
                                        }
                                        PointerMode.BACKSPACE_SWIPE -> {
                                            if (deltaX < 0f) {
                                                track.backspaceDragAccumPx += -deltaX
                                                while (track.backspaceDragAccumPx >= bkspStepPx) {
                                                    track.backspaceDragAccumPx -= bkspStepPx
                                                    currentOnBkspSwipe()
                                                    currentOnTickHaptic()
                                                }
                                            }
                                        }
                                        PointerMode.BACKSPACE_REPEAT -> {
                                            // Keep repeating until lifted.
                                        }
                                    }
                                    change.consume()
                                } else if (!change.pressed && !change.changedToUpIgnoreConsumed() && !change.changedToDownIgnoreConsumed()) {
                                    // Per-pointer cancel cleanup: never leak a canceled pointer into `pointers`
                                    val canceled = pointers.remove(id)
                                    if (canceled != null) {
                                        canceled.timerJob?.cancel()
                                        if (canceled.mode == PointerMode.SWIPE) {
                                            ribbon.clear()
                                        }
                                        if (canceled.mode == PointerMode.POPUP) {
                                            activePopupKey = null
                                        }
                                        syncPressedVisuals(change.uptimeMillis)
                                    }
                                }
                            }
                        }
                    }
                },
        ) {
            val ribbonPath = remember { Path() }
            val bubbleOverflowPx = with(density) { (if (settings.keyboardMode == KeyboardMode.FLOATING) 24.dp else 48.dp).toPx() }
            val drawKey: DrawScope.(PositionedKey, Float) -> Unit = { pk, level ->
                val spec = pk.spec
                val rect = pk.rect
                val page = layout.page
                val showHints = settings.showKeyHints
                val showBorders = settings.showKeyBorders
                val down = level.coerceIn(0f, 1f)
                val isShiftActive = spec.role == KeyRole.SHIFT && shiftState != ShiftState.OFF
                val cr = CornerRadius(cornerRadiusPx, cornerRadiusPx)
                val bgColor = when {
                    spec.role == KeyRole.ENTER ->
                        lerp(palette.actionKeySurface, palette.keyboardBackground, 0.18f * down)
                    isShiftActive -> palette.accentSurface
                    spec.role == KeyRole.LETTER || spec.role == KeyRole.NUMBER || spec.role == KeyRole.SPACE ->
                        lerp(palette.keySurface, palette.keyPressedSurface, down)
                    else ->
                        lerp(palette.functionalKeySurface, palette.functionalKeyPressedSurface, down)
                }
                val fgColor = when {
                    spec.role == KeyRole.ENTER -> palette.actionKeyText
                    isShiftActive -> palette.onAccent
                    spec.role == KeyRole.LETTER || spec.role == KeyRole.NUMBER || spec.role == KeyRole.SPACE -> palette.keyText
                    else -> palette.functionalKeyText
                }

                // 1. Subtle 1.35dp bottom physical keycap shadow (flattened slightly when pressed)
                // The cap travels down onto its shadow and, on the bounce, a touch above rest.
                val pressShiftY = shadowOffsetPx * level
                if (down < 0.98f) {
                    drawRoundRect(
                        color = palette.keyShadow,
                        topLeft = Offset(rect.left, rect.top + shadowOffsetPx),
                        size = Size(rect.width, rect.height),
                        cornerRadius = cr,
                    )
                }

                // 2. Keycap surface
                val topLeft = Offset(rect.left, rect.top + pressShiftY)
                val keySize = Size(rect.width, rect.height)
                drawRoundRect(
                    color = bgColor,
                    topLeft = topLeft,
                    size = keySize,
                    cornerRadius = cr,
                )

                // 3. Optional subtle hairline border (off by default for sleek Gboard/iOS look)
                if (showBorders && spec.role != KeyRole.ENTER) {
                    drawRoundRect(
                        color = palette.keyBorder,
                        topLeft = topLeft,
                        size = keySize,
                        cornerRadius = cr,
                        style = Stroke(width = borderWidthPx),
                    )
                }

                val cx = rect.center.x
                val cy = rect.center.y + pressShiftY

                // 4. Muted secondary corner hint (top-right, low contrast, never collides with main letter)
                val hintText = if (showHints) spec.hint else null
                val hasVisibleHint = !hintText.isNullOrEmpty()
                if (hasVisibleHint) {
                    drawIntoCanvas { canvas ->
                        hintPaint.color = palette.keyHintText.toArgb()
                        hintPaint.textSize = hintTextSizePx
                        val fm = hintPaint.fontMetrics
                        canvas.nativeCanvas.drawText(
                            hintText,
                            rect.right - hintPadEndPx,
                            rect.top + pressShiftY + hintPadTopPx - fm.ascent,
                            hintPaint,
                        )
                    }
                }

                // 5. Custom unified vector icons for special keys, optical baseline text for glyphs
                when (spec.role) {
                    KeyRole.SHIFT -> drawShiftIcon(cx, cy, fgColor, shiftState)
                    KeyRole.BACKSPACE -> drawBackspaceIcon(cx, cy, fgColor)
                    KeyRole.EMOJI -> drawEmojiIcon(cx, cy, fgColor)
                    KeyRole.LANGUAGE_SWITCH -> drawGlobeIcon(cx, cy, fgColor)
                    KeyRole.ENTER -> drawEnterActionIcon(cx, cy, fgColor, imeAction, mediumPaint, smallLabelSizePx)
                    else -> {
                        val label = spec.displayLabel(shiftState, page)
                        val paint = when (spec.role) {
                            KeyRole.LETTER -> letterPaint
                            KeyRole.NUMBER -> if (pk.isNumberRow) mediumPaint else letterPaint
                            else -> mediumPaint
                        }
                        paint.textSize = when {
                            pk.isNumberRow -> numberRowTextSizePx
                            spec.role == KeyRole.LETTER || spec.role == KeyRole.NUMBER -> letterTextSizePx
                            spec.role == KeyRole.PUNCTUATION -> if (label.length > 2) smallLabelSizePx else punctTextSizePx
                            spec.role == KeyRole.SPACE -> spaceLabelSizePx
                            else -> smallLabelSizePx
                        }
                        paint.color = if (spec.role == KeyRole.SPACE) {
                            fgColor.copy(alpha = 0.64f).toArgb()
                        } else {
                            fgColor.toArgb()
                        }
                        // Uniform row baseline: every letter in a row aligns cleanly on one baseline!
                        val fm = paint.fontMetrics
                        val baselineY = cy - (fm.ascent + fm.descent) * 0.5f +
                            (if (hasVisibleHint) hintLetterShiftPx else 0f)
                        drawIntoCanvas { canvas ->
                            canvas.nativeCanvas.drawText(label, cx, baselineY, paint)
                        }
                    }
                }
            }

            // Layer 1: keys at rest. Its own render layer, so it is recorded once and then reused by
            // the GPU until the layout, shift state or theme changes.
            Canvas(modifier = Modifier.fillMaxSize().graphicsLayer {}) {
                for (pk in positionedKeys) drawKey(pk, 0f)
            }

            // Layer 2: only what is moving - pressed keys, their bubbles and the swipe trail.
            Canvas(modifier = Modifier.fillMaxSize()) {
                @Suppress("UNUSED_VARIABLE")
                val tick = frame // subscribe strictly inside DrawScope (0 recompositions)

                for (pk in positionedKeys) {
                    val id = pk.spec.id
                    if (!motion.isAnimating(id)) continue
                    val rect = pk.rect
                    val glow = motion.glow(id)
                    if (glow > 0.01f) {
                        for (ring in 5 downTo 1) {
                            val grow = ring * 1.5.dp.toPx()
                            drawRoundRect(
                                color = palette.swipeTrail.copy(alpha = glow * (0.10f + 0.09f * (5 - ring))),
                                topLeft = Offset(rect.left - grow, rect.top - grow),
                                size = Size(rect.width + grow * 2f, rect.height + grow * 2f),
                                cornerRadius = CornerRadius(cornerRadiusPx + grow, cornerRadiusPx + grow),
                            )
                        }
                    }
                    // Hide the resting key underneath before drawing it in its new position.
                    drawRoundRect(
                        color = palette.keyboardBackground,
                        topLeft = Offset(rect.left, rect.top),
                        size = Size(rect.width, rect.height + shadowOffsetPx),
                        cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
                    )
                    drawKey(pk, motion.level(id))
                }

                if (ribbon.outlineSize >= 8) {
                    drawSwipeRibbon(ribbon, ribbonPath, palette.swipeTrail)
                }

                if (activePopupKey == null) {
                    for (pk in positionedKeys) {
                        val id = pk.spec.id
                        if (!motion.hasBubble(id)) continue
                        val shown = motion.level(id).coerceIn(0f, 1f)
                        if (shown < 0.02f) continue
                        drawKeyBubble(
                            rect = pk.rect,
                            label = pk.spec.displayLabel(shiftState, layout.page),
                            shown = shown,
                            boardWidth = size.width,
                            minTop = -bubbleOverflowPx,
                            palette = palette,
                            paint = mediumPaint,
                        )
                    }
                }
            }

            // Long-press alternate-character popup strip
            val popKey = activePopupKey
            if (popKey != null && popKey.spec.popups.isNotEmpty()) {
                val items = popKey.spec.popups
                val cellWidthDp = 42.dp
                val stripWidthPx = with(density) { (cellWidthDp * items.size + 12.dp).toPx() }
                val stripHeightPx = with(density) { 48.dp.toPx() }
                val left = (popKey.rect.center.x - stripWidthPx / 2f)
                    .coerceIn(4f, (boardWidthPx - stripWidthPx - 4f).coerceAtLeast(4f))
                val top = (popKey.rect.top - stripHeightPx - 8f).coerceAtLeast(0f)

                Surface(
                    color = palette.popupSurface,
                    shape = RoundedCornerShape(14.dp),
                    shadowElevation = 8.dp,
                    modifier = Modifier.offset { IntOffset(left.roundToInt(), top.roundToInt()) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        items.forEachIndexed { idx, ch ->
                            val selected = idx == activePopupIndex
                            val display = if (layout.page == KeyboardPage.ALPHA && shiftState != ShiftState.OFF && ch.length == 1 && ch[0].isLetter()) {
                                ch.uppercase()
                            } else {
                                ch
                            }
                            Box(
                                modifier = Modifier
                                    .size(width = 40.dp, height = 40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) palette.actionKeySurface else Color.Transparent),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = display,
                                    color = if (selected) palette.actionKeyText else palette.popupText,
                                    fontSize = 20.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// UNIFIED CUSTOM VECTOR ICON SET (consistent 1.9dp rounded strokes across all keys)
// ============================================================================

private const val TRAIL_WIDTH_DP = 11f
private const val GLOW_BASE = 0.30f
private const val GLOW_HEAT = 0.70f
private val RIBBON_HALO = floatArrayOf(3.4f, 2.8f, 2.3f, 1.8f, 1.4f)

/** Outline widened around its own centre line by [k], so the halo tapers exactly like the ribbon. */
private fun ribbonPath(ribbon: SwipeRibbon, path: Path, k: Float) {
    val pts = ribbon.outline
    val total = ribbon.outlineSize
    path.rewind()
    var i = 0
    while (i < total) {
        val opposite = total - 2 - i
        val cx = (pts[i] + pts[opposite]) * 0.5f
        val cy = (pts[i + 1] + pts[opposite + 1]) * 0.5f
        val x = cx + (pts[i] - cx) * k
        val y = cy + (pts[i + 1] - cy) * k
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        i += 2
    }
    path.close()
}

/** One filled ribbon plus a soft halo and a bright fingertip. */
private fun DrawScope.drawSwipeRibbon(ribbon: SwipeRibbon, path: Path, color: Color) {
    for (k in RIBBON_HALO) {
        ribbonPath(ribbon, path, k)
        drawPath(path, color.copy(alpha = 0.09f))
    }
    ribbonPath(ribbon, path, 1f)
    drawPath(path, color.copy(alpha = 0.9f))
    val strength = ribbon.strength
    val tip = Offset(ribbon.headX, ribbon.headY)
    val r = TRAIL_WIDTH_DP.dp.toPx() * 0.5f * strength
    for (k in RIBBON_HALO) drawCircle(color.copy(alpha = 0.09f), radius = r * k, center = tip)
    drawCircle(color, radius = r * 1.15f, center = tip)
    drawCircle(Color.White.copy(alpha = 0.75f * strength), radius = r * 0.5f, center = tip)
}

/** Letter bubble above the finger: there at once, shrinking away softly on release. */
private fun DrawScope.drawKeyBubble(
    rect: Rect,
    label: String,
    shown: Float,
    boardWidth: Float,
    minTop: Float,
    palette: KeyboardPalette,
    paint: Paint,
) {
    val scale = 0.82f + 0.18f * shown
    val w = maxOf(46.dp.toPx(), rect.width * 1.12f) * scale
    val h = 52.dp.toPx() * scale
    val left = (rect.center.x - w / 2f).coerceIn(0f, (boardWidth - w).coerceAtLeast(0f))
    val restTop = (rect.top - 52.dp.toPx() - 5.dp.toPx()).coerceAtLeast(minTop)
    val top = restTop + (52.dp.toPx() - h)
    val radius = CornerRadius(13.dp.toPx() * scale, 13.dp.toPx() * scale)
    drawRoundRect(Color.Black.copy(alpha = 0.22f * shown), Offset(left, top + 2.dp.toPx()), Size(w, h), radius)
    drawRoundRect(palette.popupSurface.copy(alpha = shown), Offset(left, top), Size(w, h), radius)
    drawRoundRect(palette.swipeTrail.copy(alpha = 0.55f * shown), Offset(left, top), Size(w, h), radius, style = Stroke(1.dp.toPx()))
    paint.textSize = 27.sp.toPx() * scale
    paint.color = palette.popupText.copy(alpha = shown).toArgb()
    val fm = paint.fontMetrics
    drawIntoCanvas {
        it.nativeCanvas.drawText(label, left + w / 2f, top + h / 2f - (fm.ascent + fm.descent) / 2f, paint)
    }
}

private fun DrawScope.drawShiftIcon(cx: Float, cy: Float, color: Color, shiftState: ShiftState) {
    val s = 9.5.dp.toPx()
    val strokeW = 1.9.dp.toPx()
    val shiftY = if (shiftState == ShiftState.CAPS_LOCK) -1.5.dp.toPx() else 0f
    val y = cy + shiftY
    val arrow = Path().apply {
        moveTo(cx, y - s)
        lineTo(cx + s, y + s * 0.12f)
        lineTo(cx + s * 0.44f, y + s * 0.12f)
        lineTo(cx + s * 0.44f, y + s * 0.85f)
        lineTo(cx - s * 0.44f, y + s * 0.85f)
        lineTo(cx - s * 0.44f, y + s * 0.12f)
        lineTo(cx - s, y + s * 0.12f)
        close()
    }
    if (shiftState == ShiftState.OFF) {
        drawPath(
            path = arrow,
            color = color,
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    } else {
        drawPath(path = arrow, color = color, style = Fill)
        if (shiftState == ShiftState.CAPS_LOCK) {
            val barY = y + s * 1.22f
            drawLine(
                color = color,
                start = Offset(cx - s * 0.56f, barY),
                end = Offset(cx + s * 0.56f, barY),
                strokeWidth = strokeW * 1.1f,
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun DrawScope.drawBackspaceIcon(cx: Float, cy: Float, color: Color) {
    val halfW = 10.dp.toPx()
    val halfH = 7.0.dp.toPx()
    val strokeW = 1.65.dp.toPx()
    val body = Path().apply {
        moveTo(cx - halfW, cy)
        lineTo(cx - halfW * 0.36f, cy - halfH)
        lineTo(cx + halfW, cy - halfH)
        lineTo(cx + halfW, cy + halfH)
        lineTo(cx - halfW * 0.36f, cy + halfH)
        close()
    }
    drawPath(
        path = body,
        color = color,
        style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    // Crisp centered '×' inside the right box
    val xCenter = cx + halfW * 0.28f
    val xR = 3.0.dp.toPx()
    drawLine(color, Offset(xCenter - xR, cy - xR), Offset(xCenter + xR, cy + xR), strokeWidth = strokeW, cap = StrokeCap.Round)
    drawLine(color, Offset(xCenter + xR, cy - xR), Offset(xCenter - xR, cy + xR), strokeWidth = strokeW, cap = StrokeCap.Round)
}

private fun DrawScope.drawEmojiIcon(cx: Float, cy: Float, color: Color) {
    val r = 8.8.dp.toPx()
    val strokeW = 1.65.dp.toPx()
    drawCircle(color = color, radius = r, center = Offset(cx, cy), style = Stroke(width = strokeW))
    val eyeR = 1.25.dp.toPx()
    drawCircle(color = color, radius = eyeR, center = Offset(cx - r * 0.34f, cy - r * 0.18f))
    drawCircle(color = color, radius = eyeR, center = Offset(cx + r * 0.34f, cy - r * 0.18f))
    drawArc(
        color = color,
        startAngle = 24f,
        sweepAngle = 132f,
        useCenter = false,
        topLeft = Offset(cx - r * 0.48f, cy - r * 0.22f),
        size = Size(r * 0.96f, r * 0.76f),
        style = Stroke(width = strokeW, cap = StrokeCap.Round),
    )
}

private fun DrawScope.drawGlobeIcon(cx: Float, cy: Float, color: Color) {
    val r = 9.2.dp.toPx()
    val strokeW = 1.75.dp.toPx()
    drawCircle(color = color, radius = r, center = Offset(cx, cy), style = Stroke(width = strokeW))
    drawOval(
        color = color,
        topLeft = Offset(cx - r * 0.48f, cy - r),
        size = Size(r * 0.96f, r * 2f),
        style = Stroke(width = strokeW * 0.85f),
    )
    drawLine(color, Offset(cx - r * 0.92f, cy - r * 0.32f), Offset(cx + r * 0.92f, cy - r * 0.32f), strokeWidth = strokeW * 0.85f)
    drawLine(color, Offset(cx - r * 0.92f, cy + r * 0.32f), Offset(cx + r * 0.92f, cy + r * 0.32f), strokeWidth = strokeW * 0.85f)
}

private fun DrawScope.drawEnterActionIcon(
    cx: Float,
    cy: Float,
    color: Color,
    action: ImeActionKind,
    paint: Paint,
    textSizePx: Float,
) {
    val strokeW = 2.05.dp.toPx()
    when (action) {
        ImeActionKind.ENTER -> {
            // Crisp bent return arrow (Gboard/iOS proportions)
            val w = 8.5.dp.toPx()
            val h = 5.5.dp.toPx()
            val head = 4.2.dp.toPx()
            val p = Path().apply {
                moveTo(cx + w * 0.85f, cy - h)
                lineTo(cx + w * 0.85f, cy + h * 0.35f)
                lineTo(cx - w * 0.78f, cy + h * 0.35f)
            }
            drawPath(p, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round))
            val tip = Path().apply {
                moveTo(cx - w * 0.78f + head, cy + h * 0.35f - head)
                lineTo(cx - w * 0.78f, cy + h * 0.35f)
                lineTo(cx - w * 0.78f + head, cy + h * 0.35f + head)
            }
            drawPath(tip, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        ImeActionKind.SEARCH -> {
            val r = 6.2.dp.toPx()
            val off = -1.6.dp.toPx()
            drawCircle(color = color, radius = r, center = Offset(cx + off, cy + off), style = Stroke(width = strokeW))
            drawLine(
                color = color,
                start = Offset(cx + off + r * 0.72f, cy + off + r * 0.72f),
                end = Offset(cx + 8.5.dp.toPx(), cy + 8.5.dp.toPx()),
                strokeWidth = strokeW * 1.1f,
                cap = StrokeCap.Round,
            )
        }
        ImeActionKind.DONE -> {
            val p = Path().apply {
                moveTo(cx - 7.5.dp.toPx(), cy + 0.5.dp.toPx())
                lineTo(cx - 2.0.dp.toPx(), cy + 6.0.dp.toPx())
                lineTo(cx + 8.0.dp.toPx(), cy - 5.5.dp.toPx())
            }
            drawPath(p, color = color, style = Stroke(width = strokeW * 1.15f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        ImeActionKind.SEND -> {
            // Crisp modern filled paper-plane icon
            val s = 9.2.dp.toPx()
            val plane = Path().apply {
                moveTo(cx - s * 0.85f, cy - s * 0.78f)
                lineTo(cx + s, cy)
                lineTo(cx - s * 0.85f, cy + s * 0.78f)
                lineTo(cx - s * 0.45f, cy + s * 0.14f)
                lineTo(cx + s * 0.20f, cy)
                lineTo(cx - s * 0.45f, cy - s * 0.14f)
                close()
            }
            drawPath(plane, color = color, style = Fill)
        }
        ImeActionKind.GO, ImeActionKind.NEXT -> {
            val w = 7.5.dp.toPx()
            val head = 5.0.dp.toPx()
            drawLine(color, Offset(cx - w, cy), Offset(cx + w * 0.8f, cy), strokeWidth = strokeW, cap = StrokeCap.Round)
            val tip = Path().apply {
                moveTo(cx + w * 0.8f - head, cy - head)
                lineTo(cx + w * 0.8f, cy)
                lineTo(cx + w * 0.8f - head, cy + head)
            }
            drawPath(tip, color = color, style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

private fun computePositionedKeys(
    layout: KeyboardLayout,
    widthPx: Float,
    heightPx: Float,
    gapX: Float,
    gapY: Float,
    splitGapPx: Float,
    compactFirstRow: Boolean,
): List<PositionedKey> {
    val rows = layout.rows
    if (rows.isEmpty()) return emptyList()
    val totalGapY = gapY * (rows.size - 1)
    val availH = (heightPx - totalGapY).coerceAtLeast(1f)
    val rowWeights = FloatArray(rows.size) { idx ->
        if (compactFirstRow && idx == 0) 0.72f else 1.0f
    }
    val weightSum = rowWeights.sum().coerceAtLeast(1f)
    val result = ArrayList<PositionedKey>(48)

    var cursorY = 0f
    rows.forEachIndexed { rowIndex, row ->
        val rowH = availH * (rowWeights[rowIndex] / weightSum)
        val top = cursorY
        val bottom = top + rowH
        cursorY = bottom + gapY

        val inset = widthPx * row.horizontalInsetFraction
        val usableWidth = (widthPx - inset * 2f - splitGapPx).coerceAtLeast(1f)
        val totalWeight = row.keys.sumOf { it.weight.toDouble() }.toFloat().coerceAtLeast(1f)
        val totalGapX = gapX * (row.keys.size - 1).coerceAtLeast(0)
        val keyAreaWidth = (usableWidth - totalGapX).coerceAtLeast(1f)
        val splitIndex = if (splitGapPx > 0f && row.keys.size >= 4) row.keys.size / 2 else -1

        var cursorX = inset
        row.keys.forEachIndexed { keyIdx, spec ->
            if (keyIdx == splitIndex) {
                cursorX += splitGapPx
            }
            val w = keyAreaWidth * (spec.weight / totalWeight)
            result.add(
                PositionedKey(
                    spec = spec,
                    rect = Rect(cursorX, top, cursorX + w, bottom),
                    isNumberRow = compactFirstRow && rowIndex == 0,
                )
            )
            cursorX += w + gapX
        }
    }
    return result
}

/**
 * Pure Bayesian decision rule for borderline letter taps straddling two adjacent keys.
 * Deep center taps always trust the raw key; seam taps smoothly shift to the neighbor
 * when language probability overwhelmingly favors it (or when raw forms an impossible prefix).
 */
internal fun shouldPreferBayesianNeighbor(
    distToRawCenter: Float,
    rawKeyWidth: Float,
    dxFrac: Float,
    distToNeighbor: Float,
    rawScore: Float,
    neighborScore: Float,
): Boolean {
    if (distToRawCenter <= rawKeyWidth * 0.36f) return false
    if (dxFrac < 0.54f) return false
    val distRatio = distToNeighbor / distToRawCenter.coerceAtLeast(1f)
    if (distRatio > 1.15f) return false
    // 1. Raw character forms an invalid prefix while adjacent neighbor is valid.
    if (rawScore <= 0.001f && neighborScore > 0.05f && distRatio <= 1.12f) return true
    // 2. Continuous Bayesian expansion right on the seam: neighbor is massively more probable.
    return dxFrac >= 0.66f &&
        distRatio <= 1.06f &&
        neighborScore >= 0.55f &&
        (neighborScore - rawScore) >= 0.28f
}

private fun findSmartKey(
    keys: List<PositionedKey>,
    pos: Offset,
    fallbackKey: PositionedKey,
    boostCheck: ((Char) -> Boolean)?,
    probScore: ((Char) -> Float)? = null,
    touchModel: TouchModel,
): PositionedKey {
    val raw = findNearestKey(keys, pos, touchModel) ?: return fallbackKey
    if (raw.spec.role != KeyRole.LETTER) return fallbackKey
    if ((boostCheck == null && probScore == null) || raw.spec.output.length != 1) return raw
    val rawChar = raw.spec.output[0].lowercaseChar()

    val rawCenter = learnedCenterOf(raw, touchModel)
    val distToRawCenter = hypot(pos.x - rawCenter.x, pos.y - rawCenter.y)
    if (distToRawCenter <= raw.rect.width * 0.36f) return raw

    val dxFrac = abs(pos.x - rawCenter.x) / (raw.rect.width / 2f).coerceAtLeast(1f)
    if (dxFrac < 0.54f) return raw

    val rawScore = probScore?.invoke(rawChar) ?: if (boostCheck?.invoke(rawChar) != false) 0.5f else 0f
    // If only binary boostCheck is active and raw is valid, short-circuit immediately.
    if (probScore == null && rawScore > 0.001f) return raw

    val neighbor = keys
        .filter { it.spec.id != raw.spec.id && it.spec.role == KeyRole.LETTER && it.spec.output.length == 1 }
        .minByOrNull { pk ->
            val nc = learnedCenterOf(pk, touchModel)
            hypot(pos.x - nc.x, pos.y - nc.y)
        } ?: return raw

    val neighborCenter = learnedCenterOf(neighbor, touchModel)
    val distToNeighbor = hypot(pos.x - neighborCenter.x, pos.y - neighborCenter.y)
    val neighborChar = neighbor.spec.output[0].lowercaseChar()
    val neighborScore = probScore?.invoke(neighborChar) ?: if (boostCheck?.invoke(neighborChar) == true) 0.6f else 0f

    if (shouldPreferBayesianNeighbor(
            distToRawCenter = distToRawCenter,
            rawKeyWidth = raw.rect.width,
            dxFrac = dxFrac,
            distToNeighbor = distToNeighbor,
            rawScore = rawScore,
            neighborScore = neighborScore,
        )
    ) {
        return neighbor
    }
    return raw
}

private fun learnedCenterOf(pk: PositionedKey, touchModel: TouchModel): Offset {
    if (pk.spec.role != KeyRole.LETTER || pk.spec.output.length != 1) return pk.rect.center
    val (dx, dy) = touchModel.offsetFor(pk.spec.output[0].lowercaseChar())
    if (dx == 0f && dy == 0f) return pk.rect.center
    return Offset(
        pk.rect.center.x + dx * pk.rect.width,
        pk.rect.center.y + dy * pk.rect.height,
    )
}

private fun findNearestKey(
    keys: List<PositionedKey>,
    pos: Offset,
    touchModel: TouchModel,
): PositionedKey? {
    // 1. Direct rect hit first
    keys.firstOrNull { it.rect.contains(pos) }?.let { return it }
    // 2. Nearest calibrated hotspot (for taps in the 5dp/8dp key gutters)
    return keys.minByOrNull { pk ->
        val c = learnedCenterOf(pk, touchModel)
        hypot(pos.x - c.x, pos.y - c.y)
    }
}
