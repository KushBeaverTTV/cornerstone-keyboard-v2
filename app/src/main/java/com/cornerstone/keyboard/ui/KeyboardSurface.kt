package com.cornerstone.keyboard.ui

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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cornerstone.keyboard.data.KeyboardMode
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.layout.KeyRole
import com.cornerstone.keyboard.layout.KeySpec
import com.cornerstone.keyboard.layout.KeyboardLayout
import com.cornerstone.keyboard.layout.KeyboardPage
import com.cornerstone.keyboard.layout.ShiftState
import com.cornerstone.keyboard.theme.KeyboardPalette
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Normalized point in keyboard area [0..1, 0..1] for clean-room swipe decoding. */
data class SwipePoint(val x: Float, val y: Float)

/** Key center in normalized keyboard coordinates [0..1, 0..1] for swipe matching. */
data class NormalizedKeyCenter(val char: Char, val x: Float, val y: Float)

private data class PositionedKey(
    val spec: KeySpec,
    val rect: Rect,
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
    val downPos: Offset,
    var currentPos: Offset,
    var mode: PointerMode = PointerMode.TAP,
    var cursorAccumPx: Float = 0f,
    var backspaceDragAccumPx: Float = 0f,
    var selectedPopupIndex: Int = 0,
    var timerJob: Job? = null,
)

/**
 * High-responsiveness, phone-first multi-touch keyboard surface.
 *
 * Uses a unified raw pointer loop so fast two-thumb rolling never drops keypresses,
 * while supporting key-press preview bubbles, long-press alt-character popups,
 * Spacebar cursor scrubbing, Backspace hold-repeat + swipe-left word deletion,
 * live Glide/Swipe trail rendering, and One-Handed / Split keyboard modes.
 */
@Composable
fun KeyboardSurface(
    layout: KeyboardLayout,
    shiftState: ShiftState,
    settings: KeyboardSettings,
    palette: KeyboardPalette,
    onKeyPress: (KeySpec) -> Unit,
    onPopupPick: (String) -> Unit,
    onShiftLongPress: () -> Unit,
    onSpacebarCursorDelta: (Int) -> Unit,
    onBackspaceRepeat: () -> Unit,
    onBackspaceSwipeWord: () -> Unit,
    onSwipeFinished: (points: List<SwipePoint>, keyCenters: List<NormalizedKeyCenter>) -> Unit,
    onSpacebarLongPress: () -> Unit = {},
    smartKeyHitBoostCheck: ((candidateChar: Char) -> Boolean)? = null,
    touchModel: Map<Char, Pair<Float, Float>> = emptyMap(),
    onTouchSample: (Char, Float, Float) -> Unit = { _, _, _ -> },
    onFloatingDrag: (deltaXFraction: Float, deltaLiftDp: Float) -> Unit = { _, _ -> },
    onModeChange: (KeyboardMode) -> Unit,
    onKeyTouchDownHaptic: (strong: Boolean) -> Unit,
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
                    .border(1.dp, palette.keyBorder, RoundedCornerShape(16.dp)),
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
                            "Dock ⤢",
                            color = palette.actionKeySurface,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { onModeChange(KeyboardMode.STANDARD) },
                        )
                    }
                    KeyGridSurface(
                        layout = layout,
                        shiftState = shiftState,
                        settings = settings,
                        palette = palette,
                        splitMode = false,
                        onKeyPress = onKeyPress,
                        onPopupPick = onPopupPick,
                        onShiftLongPress = onShiftLongPress,
                        onSpacebarLongPress = onSpacebarLongPress,
                        onSpacebarCursorDelta = onSpacebarCursorDelta,
                        onBackspaceRepeat = onBackspaceRepeat,
                        onBackspaceSwipeWord = onBackspaceSwipeWord,
                        onSwipeFinished = onSwipeFinished,
                        smartKeyHitBoostCheck = smartKeyHitBoostCheck,
                        touchModel = touchModel,
                        onTouchSample = onTouchSample,
                        onKeyTouchDownHaptic = onKeyTouchDownHaptic,
                        onGestureTickHaptic = onGestureTickHaptic,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        return
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.keyboardBackground)
            .padding(bottom = settings.bottomPaddingDp.dp),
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
            settings = settings,
            palette = palette,
            splitMode = keyboardMode == KeyboardMode.SPLIT,
            onKeyPress = onKeyPress,
            onPopupPick = onPopupPick,
            onShiftLongPress = onShiftLongPress,
            onSpacebarLongPress = onSpacebarLongPress,
            onSpacebarCursorDelta = onSpacebarCursorDelta,
            onBackspaceRepeat = onBackspaceRepeat,
            onBackspaceSwipeWord = onBackspaceSwipeWord,
            onSwipeFinished = onSwipeFinished,
            smartKeyHitBoostCheck = smartKeyHitBoostCheck,
            touchModel = touchModel,
            onTouchSample = onTouchSample,
            onKeyTouchDownHaptic = onKeyTouchDownHaptic,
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
                Text("⤢", color = palette.functionalKeyText, fontSize = 18.sp)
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
                Text(
                    if (isOnLeftGutter) "←" else "→",
                    color = palette.functionalKeyText,
                    fontSize = 18.sp,
                )
            }
        }
    }
}

@Composable
private fun KeyGridSurface(
    layout: KeyboardLayout,
    shiftState: ShiftState,
    settings: KeyboardSettings,
    palette: KeyboardPalette,
    splitMode: Boolean,
    onKeyPress: (KeySpec) -> Unit,
    onPopupPick: (String) -> Unit,
    onShiftLongPress: () -> Unit,
    onSpacebarLongPress: () -> Unit,
    onSpacebarCursorDelta: (Int) -> Unit,
    onBackspaceRepeat: () -> Unit,
    onBackspaceSwipeWord: () -> Unit,
    onSwipeFinished: (List<SwipePoint>, List<NormalizedKeyCenter>) -> Unit,
    smartKeyHitBoostCheck: ((Char) -> Boolean)?,
    touchModel: Map<Char, Pair<Float, Float>>,
    onTouchSample: (Char, Float, Float) -> Unit,
    onKeyTouchDownHaptic: (Boolean) -> Unit,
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
    val currentSmartBoost by rememberUpdatedState(smartKeyHitBoostCheck)
    val currentTouchModel by rememberUpdatedState(touchModel)
    val currentOnTouchSample by rememberUpdatedState(onTouchSample)
    val currentOnDownHaptic by rememberUpdatedState(onKeyTouchDownHaptic)
    val currentOnTickHaptic by rememberUpdatedState(onGestureTickHaptic)

    val rowCount = layout.rows.size
    val baseRowHeightDp = when {
        layout.page == KeyboardPage.NUMPAD || layout.page == KeyboardPage.PHONE -> 56f
        rowCount >= 5 -> 49f // With dedicated number row: crisp & tall enough for phone clarity
        else -> 56f          // 4-row layout: generous phone tap height
    }
    val rowHeightDp = (baseRowHeightDp * settings.keyboardHeightScale).dp
    val totalHeightDp = (baseRowHeightDp * settings.keyboardHeightScale * rowCount + 8f).dp

    val pressedKeyIds = remember { mutableStateListOf<String>() }
    val swipeTrailPx = remember { mutableStateListOf<Offset>() }
    var previewKey by remember { mutableStateOf<PositionedKey?>(null) }
    var activePopupKey by remember { mutableStateOf<PositionedKey?>(null) }
    var activePopupIndex by remember { mutableStateOf(0) }

    // Reset transient overlays whenever the page changes.
    LaunchedEffect(layout.page) {
        pressedKeyIds.clear()
        swipeTrailPx.clear()
        previewKey = null
        activePopupKey = null
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeightDp)
            .padding(horizontal = 3.dp, vertical = 4.dp),
    ) {
        val boardWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val boardHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val keyGapX = with(density) { 4.dp.toPx() }
        val keyGapY = with(density) { 6.dp.toPx() }
        val splitGapPx = if (splitMode) with(density) { 44.dp.toPx() } else 0f

        val positionedKeys = remember(layout, boardWidthPx, boardHeightPx, splitMode) {
            computePositionedKeys(
                layout = layout,
                widthPx = boardWidthPx,
                heightPx = boardHeightPx,
                gapX = keyGapX,
                gapY = keyGapY,
                splitGapPx = splitGapPx,
            )
        }
        val currentPositioned by rememberUpdatedState(positionedKeys)

        val normalizedKeyCenters = remember(positionedKeys, boardWidthPx, boardHeightPx) {
            positionedKeys.mapNotNull { pk ->
                val out = pk.spec.output
                if (pk.spec.role == KeyRole.LETTER && out.length == 1 && out[0].isLetter()) {
                    NormalizedKeyCenter(
                        char = out[0].lowercaseChar(),
                        x = pk.rect.center.x / boardWidthPx,
                        y = pk.rect.center.y / boardHeightPx,
                    )
                } else {
                    null
                }
            }
        }
        val currentCenters by rememberUpdatedState(normalizedKeyCenters)

        val swipeThresholdPx = with(density) { 28.dp.toPx() }
        val spaceStepPx = with(density) { 12.dp.toPx() }
        val spaceEngagePx = with(density) { 14.dp.toPx() }
        val bkspStepPx = with(density) { 28.dp.toPx() }
        val bkspEngagePx = with(density) { 24.dp.toPx() }
        val popupCellPx = with(density) { 42.dp.toPx() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(boardWidthPx, boardHeightPx) {
                    val pointers = mutableMapOf<PointerId, ActivePointer>()

                    fun syncPressedVisuals() {
                        pressedKeyIds.clear()
                        pointers.values.forEach { pressedKeyIds.add(it.key.spec.id) }
                        val latestTap = pointers.values.lastOrNull {
                            it.mode == PointerMode.TAP &&
                                (it.key.spec.role == KeyRole.LETTER || it.key.spec.role == KeyRole.NUMBER || it.key.spec.role == KeyRole.PUNCTUATION)
                        }
                        previewKey = if (currentSettings.showKeyPreview) latestTap?.key else null
                    }

                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            for (change in event.changes) {
                                val id = change.id
                                val pos = change.position

                                if (change.changedToDownIgnoreConsumed()) {
                                    change.consume()
                                    val hit = findNearestKey(currentPositioned, pos, currentTouchModel) ?: continue

                                    // Fast thumb rolling: if another finger is already resting on a tap key,
                                    // commit that earlier finger immediately so fast typing feels instantaneous!
                                    val earlierTaps = pointers.values.filter {
                                        it.mode == PointerMode.TAP &&
                                            it.key.spec.role != KeyRole.SHIFT &&
                                            it.key.spec.role != KeyRole.BACKSPACE
                                    }.toList()
                                    for (earlier in earlierTaps) {
                                        earlier.timerJob?.cancel()
                                        currentOnKeyPress(earlier.key.spec)
                                        pointers.remove(earlier.id)
                                    }

                                    val track = ActivePointer(id = id, key = hit, downPos = pos, currentPos = pos)
                                    pointers[id] = track

                                    val isFunctional = hit.spec.role != KeyRole.LETTER && hit.spec.role != KeyRole.NUMBER
                                    currentOnDownHaptic(isFunctional)

                                    // Schedule long-press behaviors (Backspace repeat, Shift caps-lock, Alt popups)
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
                                                delay(320L)
                                                if (pointers[id] == track && track.mode == PointerMode.TAP) {
                                                    track.mode = PointerMode.POPUP
                                                    track.selectedPopupIndex = 0
                                                    activePopupKey = hit
                                                    activePopupIndex = 0
                                                    previewKey = null
                                                    currentOnTickHaptic()
                                                }
                                            }
                                        }
                                    }
                                    syncPressedVisuals()
                                } else if (change.changedToUpIgnoreConsumed()) {
                                    change.consume()
                                    val track = pointers.remove(id)
                                    if (track != null) {
                                        track.timerJob?.cancel()
                                        when (track.mode) {
                                            PointerMode.TAP -> {
                                                // Smart Key-Hit Boosting: if a tap lands near the border
                                                // between two letter keys, prefer the letter that extends
                                                // a valid dictionary prefix.
                                                val releaseKey = if (track.key.spec.role == KeyRole.LETTER) {
                                                    findSmartKey(
                                                        keys = currentPositioned,
                                                        pos = pos,
                                                        boostCheck = if (currentSettings.smartKeyHitBoost) currentSmartBoost else null,
                                                        touchModel = currentTouchModel,
                                                    ) ?: track.key
                                                } else {
                                                    track.key
                                                }
                                                // Adaptive touch calibration: learn where this tap actually landed
                                                val committedOut = releaseKey.spec.output
                                                if (releaseKey.spec.role == KeyRole.LETTER && committedOut.length == 1) {
                                                    val anchor = track.key.rect
                                                    currentOnTouchSample(
                                                        committedOut[0].lowercaseChar(),
                                                        (track.downPos.x - anchor.center.x) / anchor.width.coerceAtLeast(1f),
                                                        (track.downPos.y - anchor.center.y) / anchor.height.coerceAtLeast(1f),
                                                    )
                                                }
                                                currentOnKeyPress(releaseKey.spec)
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
                                                if (swipeTrailPx.size >= 4) {
                                                    val pts = swipeTrailPx.map {
                                                        SwipePoint(
                                                            x = (it.x / boardWidthPx).coerceIn(0f, 1f),
                                                            y = (it.y / boardHeightPx).coerceIn(0f, 1f),
                                                        )
                                                    }
                                                    currentOnSwipeFinished(pts, currentCenters)
                                                }
                                                swipeTrailPx.clear()
                                            }
                                            PointerMode.SPACE_CURSOR,
                                            PointerMode.BACKSPACE_REPEAT,
                                            PointerMode.BACKSPACE_SWIPE -> {
                                                // Already applied incrementally while dragging/holding.
                                            }
                                        }
                                    }
                                    syncPressedVisuals()
                                } else if (change.pressed) {
                                    val track = pointers[id] ?: continue
                                    val dxTotal = pos.x - track.downPos.x
                                    val dyTotal = pos.y - track.downPos.y
                                    val deltaX = pos.x - track.currentPos.x
                                    val distTotal = hypot(dxTotal, dyTotal)
                                    track.currentPos = pos

                                    when (track.mode) {
                                        PointerMode.TAP -> {
                                            when {
                                                // Spacebar swipe cursor control
                                                track.key.spec.role == KeyRole.SPACE &&
                                                    currentSettings.spacebarCursorControl &&
                                                    abs(dxTotal) >= spaceEngagePx -> {
                                                    track.timerJob?.cancel()
                                                    track.mode = PointerMode.SPACE_CURSOR
                                                    track.cursorAccumPx = dxTotal
                                                    previewKey = null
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
                                                // Swipe / Glide typing on Alpha page
                                                track.key.spec.role == KeyRole.LETTER &&
                                                    currentLayout.page == KeyboardPage.ALPHA &&
                                                    currentSettings.swipeTyping &&
                                                    pointers.size == 1 &&
                                                    distTotal >= swipeThresholdPx -> {
                                                    track.timerJob?.cancel()
                                                    track.mode = PointerMode.SWIPE
                                                    previewKey = null
                                                    swipeTrailPx.clear()
                                                    swipeTrailPx.add(track.downPos)
                                                    swipeTrailPx.add(pos)
                                                }
                                                // Finger slid cleanly inside tap threshold -> update highlight
                                                distTotal > 6f -> {
                                                    val movedKey = findNearestKey(currentPositioned, pos, currentTouchModel)
                                                    if (movedKey != null && movedKey.spec.id != track.key.spec.id && track.key.spec.role == KeyRole.LETTER) {
                                                        track.timerJob?.cancel()
                                                        track.key = movedKey
                                                        syncPressedVisuals()
                                                    }
                                                }
                                            }
                                        }
                                        PointerMode.POPUP -> {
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
                                        PointerMode.SWIPE -> {
                                            val last = swipeTrailPx.lastOrNull()
                                            if (last == null || hypot(pos.x - last.x, pos.y - last.y) >= 8f) {
                                                swipeTrailPx.add(pos)
                                                if (swipeTrailPx.size > 180) {
                                                    swipeTrailPx.removeAt(1)
                                                }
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
                                }
                            }
                        }
                    }
                },
        ) {
            // Render keycaps cleanly using exact computed rects
            val cornerShape = RoundedCornerShape(settings.keyCornerRadiusDp.dp)
            positionedKeys.forEach { pk ->
                val isPressed = pressedKeyIds.contains(pk.spec.id)
                val xDp = with(density) { pk.rect.left.toDp() }
                val yDp = with(density) { pk.rect.top.toDp() }
                val wDp = with(density) { pk.rect.width.toDp() }
                val hDp = with(density) { pk.rect.height.toDp() }

                KeyCap(
                    spec = pk.spec,
                    shiftState = shiftState,
                    page = layout.page,
                    isPressed = isPressed,
                    showBorders = settings.showKeyBorders,
                    showHints = settings.showKeyHints,
                    shape = cornerShape,
                    palette = palette,
                    modifier = Modifier
                        .offset(x = xDp, y = yDp)
                        .size(width = wDp, height = hDp),
                )
            }

            // Live swipe/glide trail overlay
            if (swipeTrailPx.size >= 2) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val path = Path().apply {
                        moveTo(swipeTrailPx.first().x, swipeTrailPx.first().y)
                        for (i in 1 until swipeTrailPx.size) {
                            lineTo(swipeTrailPx[i].x, swipeTrailPx[i].y)
                        }
                    }
                    drawPath(
                        path = path,
                        color = palette.swipeTrail.copy(alpha = 0.78f),
                        style = Stroke(
                            width = 7.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                }
            }

            // Keypress preview pill above pressed key
            val pKey = previewKey
            if (pKey != null && activePopupKey == null) {
                val pillW = with(density) { 48.dp.toPx() }
                val pillH = with(density) { 54.dp.toPx() }
                val left = (pKey.rect.center.x - pillW / 2f).coerceIn(4f, (boardWidthPx - pillW - 4f).coerceAtLeast(4f))
                val top = (pKey.rect.top - pillH - 6f).coerceAtLeast(-pillH * 0.45f)
                Surface(
                    color = palette.popupSurface,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
                        .size(48.dp, 54.dp)
                        .shadow(6.dp, RoundedCornerShape(12.dp)),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = pKey.spec.displayLabel(shiftState, layout.page),
                            color = palette.popupText,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.SemiBold,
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
                    modifier = Modifier
                        .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
                        .shadow(8.dp, RoundedCornerShape(14.dp)),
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
                                    .background(if (selected) palette.actionKeySurface else palette.popupSurface),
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

@Composable
private fun KeyCap(
    spec: KeySpec,
    shiftState: ShiftState,
    page: KeyboardPage,
    isPressed: Boolean,
    showBorders: Boolean,
    showHints: Boolean,
    shape: RoundedCornerShape,
    palette: KeyboardPalette,
    modifier: Modifier = Modifier,
) {
    val isShiftActive = spec.role == KeyRole.SHIFT && shiftState != ShiftState.OFF
    val bgColor = when {
        spec.role == KeyRole.ENTER -> if (isPressed) palette.actionKeySurface.copy(alpha = 0.80f) else palette.actionKeySurface
        isShiftActive -> palette.accentSurface
        spec.role == KeyRole.LETTER || spec.role == KeyRole.NUMBER || spec.role == KeyRole.SPACE ->
            if (isPressed) palette.keyPressedSurface else palette.keySurface
        else -> if (isPressed) palette.functionalKeyPressedSurface else palette.functionalKeySurface
    }
    val fgColor = when {
        spec.role == KeyRole.ENTER -> palette.actionKeyText
        isShiftActive -> palette.onAccent
        spec.role == KeyRole.LETTER || spec.role == KeyRole.NUMBER || spec.role == KeyRole.SPACE -> palette.keyText
        else -> palette.functionalKeyText
    }

    val label = when {
        spec.role == KeyRole.SHIFT && shiftState == ShiftState.CAPS_LOCK -> "⇪"
        spec.role == KeyRole.SHIFT && shiftState == ShiftState.ONCE -> "⬆"
        else -> spec.displayLabel(shiftState, page)
    }

    val fontSize = when (spec.role) {
        KeyRole.LETTER, KeyRole.NUMBER -> 22.sp
        KeyRole.PUNCTUATION -> if (label.length > 2) 14.sp else 20.sp
        KeyRole.SPACE -> 13.sp
        KeyRole.ENTER -> if (label.length > 2) 15.sp else 22.sp
        KeyRole.SHIFT, KeyRole.BACKSPACE, KeyRole.EMOJI -> 20.sp
        else -> 14.sp
    }

    val borderMod = if (showBorders && spec.role != KeyRole.ENTER) {
        Modifier.border(width = 0.75.dp, color = palette.keyBorder, shape = shape)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(bgColor)
            .then(borderMod),
    ) {
        if (showHints && !spec.hint.isNullOrEmpty()) {
            Text(
                text = spec.hint,
                color = palette.keyHintText,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 2.dp, end = 4.dp),
            )
        }
        if (spec.role == KeyRole.EMOJI) {
            Canvas(modifier = Modifier.align(Alignment.Center).size(20.dp)) {
                val stroke = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(color = fgColor, radius = size.minDimension * 0.44f, style = stroke)
                drawCircle(color = fgColor, radius = 1.4.dp.toPx(), center = Offset(size.width * 0.36f, size.height * 0.40f))
                drawCircle(color = fgColor, radius = 1.4.dp.toPx(), center = Offset(size.width * 0.64f, size.height * 0.40f))
                drawArc(
                    color = fgColor,
                    startAngle = 20f,
                    sweepAngle = 140f,
                    useCenter = false,
                    topLeft = Offset(size.width * 0.28f, size.height * 0.34f),
                    size = androidx.compose.ui.geometry.Size(size.width * 0.44f, size.height * 0.38f),
                    style = stroke,
                )
            }
        } else {
            Text(
                text = label,
                color = if (spec.role == KeyRole.SPACE) fgColor.copy(alpha = 0.65f) else fgColor,
                fontSize = fontSize,
                fontWeight = when (spec.role) {
                    KeyRole.ENTER, KeyRole.SHIFT -> FontWeight.SemiBold
                    KeyRole.LETTER, KeyRole.NUMBER -> FontWeight.Normal
                    else -> FontWeight.Medium
                },
                maxLines = 1,
                overflow = TextOverflow.Clip,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center),
            )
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
): List<PositionedKey> {
    val rows = layout.rows
    if (rows.isEmpty()) return emptyList()
    val totalGapY = gapY * (rows.size - 1)
    val rowHeight = ((heightPx - totalGapY) / rows.size).coerceAtLeast(1f)
    val result = mutableListOf<PositionedKey>()

    rows.forEachIndexed { rowIndex, row ->
        val top = rowIndex * (rowHeight + gapY)
        val bottom = top + rowHeight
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
            result.add(PositionedKey(spec = spec, rect = Rect(cursorX, top, cursorX + w, bottom)))
            cursorX += w + gapX
        }
    }
    return result
}

private fun findSmartKey(
    keys: List<PositionedKey>,
    pos: Offset,
    boostCheck: ((Char) -> Boolean)?,
    touchModel: Map<Char, Pair<Float, Float>>,
): PositionedKey? {
    val raw = findNearestKey(keys, pos, touchModel) ?: return null
    if (boostCheck == null || raw.spec.role != KeyRole.LETTER || raw.spec.output.length != 1) return raw
    val rawChar = raw.spec.output[0].lowercaseChar()
    if (boostCheck(rawChar)) return raw

    // Only consider boosting when the touch is near the edge of the calibrated hotspot
    val rawCenter = learnedCenterOf(raw, touchModel)
    val distToRawCenter = hypot(pos.x - rawCenter.x, pos.y - rawCenter.y)
    if (distToRawCenter <= raw.rect.width * 0.33f) return raw

    // Nearest neighboring letter measured against calibrated per-key hotspots
    val dxFrac = abs(pos.x - rawCenter.x) / (raw.rect.width / 2f).coerceAtLeast(1f)
    if (dxFrac < 0.55f) return raw

    val neighbor = keys
        .filter { it.spec.id != raw.spec.id && it.spec.role == KeyRole.LETTER && it.spec.output.length == 1 }
        .minByOrNull { pk ->
            val nc = learnedCenterOf(pk, touchModel)
            hypot(pos.x - nc.x, pos.y - nc.y)
        } ?: return raw

    val neighborCenter = learnedCenterOf(neighbor, touchModel)
    val distToNeighbor = hypot(pos.x - neighborCenter.x, pos.y - neighborCenter.y)
    if (distToNeighbor < distToRawCenter && boostCheck(neighbor.spec.output[0].lowercaseChar())) {
        return neighbor
    }
    return raw
}

private fun learnedCenterOf(pk: PositionedKey, touchModel: Map<Char, Pair<Float, Float>>): Offset {
    if (pk.spec.role != KeyRole.LETTER || pk.spec.output.length != 1) return pk.rect.center
    val o = touchModel[pk.spec.output[0].lowercaseChar()] ?: return pk.rect.center
    return Offset(
        pk.rect.center.x + o.first * pk.rect.width,
        pk.rect.center.y + o.second * pk.rect.height,
    )
}

private fun findNearestKey(
    keys: List<PositionedKey>,
    pos: Offset,
    touchModel: Map<Char, Pair<Float, Float>> = emptyMap(),
): PositionedKey? {
    // 1. Direct rect hit first
    keys.firstOrNull { it.rect.contains(pos) }?.let { return it }
    // 2. Nearest calibrated key hotspot (for borderline taps & the 4dp gap between keycaps)
    return keys.minByOrNull { pk ->
        val c = learnedCenterOf(pk, touchModel)
        hypot(pos.x - c.x, pos.y - c.y)
    }
}
