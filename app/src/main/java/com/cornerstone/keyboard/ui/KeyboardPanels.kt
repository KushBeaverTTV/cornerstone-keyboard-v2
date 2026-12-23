package com.cornerstone.keyboard.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.cornerstone.keyboard.agent.AgentCallResult
import com.cornerstone.keyboard.agent.AgentDefaults
import com.cornerstone.keyboard.agent.AgentHubClient
import com.cornerstone.keyboard.agent.AgentLiveStatus
import com.cornerstone.keyboard.agent.AgentProfile
import com.cornerstone.keyboard.agent.AgentPromptRequest
import com.cornerstone.keyboard.agent.AgentThreadStore
import com.cornerstone.keyboard.agent.AgentTurn
import com.cornerstone.keyboard.agent.AiFixEngine
import com.cornerstone.keyboard.agent.AmbientAgentHelper
import com.cornerstone.keyboard.agent.CustomAgentCodec
import com.cornerstone.keyboard.agent.InlineAgentMatch
import com.cornerstone.keyboard.data.DictationBackendType
import com.cornerstone.keyboard.data.KeyboardMode
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.data.ThemeMode
import com.cornerstone.keyboard.dictation.BannerAction
import com.cornerstone.keyboard.dictation.DictationUiState
import com.cornerstone.keyboard.dictation.WisprOverlayState
import com.cornerstone.keyboard.features.ClipboardItem
import com.cornerstone.keyboard.features.ClipboardStore
import com.cornerstone.keyboard.features.DeviceControls
import com.cornerstone.keyboard.features.EmojiCatalog
import com.cornerstone.keyboard.features.GifClient
import com.cornerstone.keyboard.features.GifItem
import com.cornerstone.keyboard.predict.SuggestionItem
import com.cornerstone.keyboard.theme.KeyboardPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ActivePanel {
    KEYBOARD,
    MORE_TOOLS,
    AGENT_HUB,
    EMOJI,
    CLIPBOARD,
    TEXT_EDIT,
    DEVICE,
    RESIZE,
    THEMES,
    GIF,
    EXPANSIONS,
    DICTATION_PICKER,
}

/** Transient 1-tap error recovery chip shown after Space for an unfixed slip in the previous word. */
data class LookBackFixUi(
    val wrongWord: String,
    val suggestedWord: String,
    val trailingSep: String = " ",
)

/** Live token-by-token inline agent response rendered right inside the top ActionBarStrip. */
data class InlineAgentStreamUi(
    val agentId: String,
    val agentName: String,
    val streaming: Boolean,
    val text: String,
    val replaceTrigger: String? = null,
    val isError: Boolean = false,
)

/**
 * Active IME-native input target so panels (Emoji search, GIF search, Agent follow-up,
 * Translate, Add Agent, Snippets) accept real typing from Cornerstone Keyboard itself
 * without ever fighting Android's FLAG_NOT_FOCUSABLE IME window restriction.
 */
data class InternalInputRequest(
    val title: String,
    val placeholder: String,
    val submitLabel: String,
    val initialText: String = "",
    val liveUpdate: ((String) -> Unit)? = null,
    val onSubmit: (String) -> Unit,
)

@Composable
fun InternalInputBanner(
    request: InternalInputRequest,
    text: String,
    palette: KeyboardPalette,
    onClear: () -> Unit,
    onSubmit: () -> Unit,
    onCancel: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.actionBarBackground)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(
            color = palette.chipSurface,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.size(34.dp).clickable(onClick = onCancel),
        ) {
            Box(contentAlignment = Alignment.Center) {
                CloseVectorIcon(tint = palette.chipText, modifier = Modifier.size(13.dp))
            }
        }
        Surface(
            color = palette.keySurface,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .weight(1f)
                .border(1.dp, palette.actionKeySurface, RoundedCornerShape(10.dp)),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (text.isEmpty()) request.placeholder else "$text▎",
                    color = if (text.isEmpty()) palette.keyHintText else palette.keyText,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (text.isNotEmpty()) {
                    Box(
                        modifier = Modifier.clickable(onClick = onClear).padding(start = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BackspaceMiniVectorIcon(tint = palette.keyHintText, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
        Surface(
            color = palette.actionKeySurface,
            shape = RoundedCornerShape(9.dp),
            modifier = Modifier.clickable(onClick = onSubmit),
        ) {
            Text(
                text = request.submitLabel,
                color = palette.actionKeyText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
    }
}

/**
 * Top action bar with:
 *  - Left: More Tools button + Agent Sparkle key (tap = Agent Hub, long-press = quick switch)
 *  - Center: Inline Autofill (API 30+) / Dictation banner / Undo Delete / AI Fix / Quick Paste / Suggestions / Custom Tools
 *  - Right: Pinned Dictation button (tap = Wispr Flow; long-press = switch dictation engine!)
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ActionBarStrip(
    activePanel: ActivePanel,
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    suggestions: List<SuggestionItem>,
    inlineAutofillViews: List<View>,
    quickPaste: ClipboardItem?,
    canUndoDelete: Boolean,
    pendingAiFix: AiFixEngine.SentenceCapture?,
    aiFixBusy: Boolean,
    dictationState: DictationUiState,
    isPrivateField: Boolean,
    swipePreviewWord: String? = null,
    pcOnline: Boolean = false,
    pcPaired: Boolean = false,
    isCoverScreen: Boolean = false,
    wisprOverlayState: WisprOverlayState = WisprOverlayState.HIDDEN,
    lookBackFix: LookBackFixUi? = null,
    inlineAgentMatch: InlineAgentMatch? = null,
    inlineAgentStream: InlineAgentStreamUi? = null,
    onTogglePanel: (ActivePanel) -> Unit,
    onLongPressAgent: () -> Unit,
    onSuggestionClick: (SuggestionItem) -> Unit,
    onQuickPasteClick: (ClipboardItem) -> Unit,
    onUndoDeleteClick: () -> Unit,
    onAiFixClick: (AiFixEngine.SentenceCapture) -> Unit,
    onDictationPress: () -> Unit,
    onDictationLongPress: () -> Unit,
    onDictationHoldStart: (() -> Unit)? = null,
    onDictationHoldEnd: (() -> Unit)? = null,
    onBannerAction: (BannerAction) -> Unit,
    onDismissBanner: () -> Unit,
    onDismissKeyboard: () -> Unit = {},
    onLookBackFixClick: (LookBackFixUi) -> Unit = {},
    onInlineAgentTriggerClick: (InlineAgentMatch) -> Unit = {},
    onInlineStreamInsert: (String) -> Unit = {},
    onInlineStreamReplace: (trigger: String, answer: String) -> Unit = { _, _ -> },
    onInlineStreamDismiss: () -> Unit = {},
    onAmbientClipAction: (clip: ClipboardItem, actionId: String) -> Unit = { _, _ -> },
) {
    val barHeight = if (isCoverScreen) 38.dp else 44.dp
    val density = androidx.compose.ui.platform.LocalDensity.current
    val dismissThresholdPx = with(density) { 32.dp.toPx() }
    var holdPressed by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(barHeight)
            .background(palette.actionBarBackground)
            .pointerInput(dismissThresholdPx) {
                var accumDown = 0f
                var dismissedThisDrag = false
                detectVerticalDragGestures(
                    onDragStart = {
                        accumDown = 0f
                        dismissedThisDrag = false
                    },
                    onVerticalDrag = { _, dragAmount ->
                        if (dragAmount > 0f) {
                            accumDown += dragAmount
                            if (!dismissedThisDrag && accumDown >= dismissThresholdPx) {
                                dismissedThisDrag = true
                                onDismissKeyboard()
                            }
                        }
                    },
                )
            }
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Left: More Tools (drawn 4-square grid / keyboard icon — clean, borderless)
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (activePanel == ActivePanel.MORE_TOOLS) palette.accentSurface else Color.Transparent)
                .clickable {
                    onTogglePanel(
                        if (activePanel == ActivePanel.KEYBOARD) ActivePanel.MORE_TOOLS else ActivePanel.KEYBOARD
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            val tint = if (activePanel == ActivePanel.MORE_TOOLS) palette.onAccent else palette.keyText.copy(alpha = 0.78f)
            if (activePanel == ActivePanel.KEYBOARD) {
                ToolsGridIcon(tint = tint, modifier = Modifier.size(18.dp))
            } else {
                KeyboardReturnIcon(tint = tint, modifier = Modifier.size(20.dp))
            }
        }

        // Left-2: Agent Hub Sparkle (crisp drawn 4-point star vector)
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (activePanel == ActivePanel.AGENT_HUB) palette.accentSurface else Color.Transparent)
                .combinedClickable(
                    onClick = {
                        onTogglePanel(
                            if (activePanel == ActivePanel.AGENT_HUB) ActivePanel.KEYBOARD else ActivePanel.AGENT_HUB
                        )
                    },
                    onLongClick = onLongPressAgent,
                ),
            contentAlignment = Alignment.Center,
        ) {
            val starTint = if (activePanel == ActivePanel.AGENT_HUB) palette.onAccent else palette.actionKeySurface
            SparkleVectorIcon(tint = starTint, modifier = Modifier.size(18.dp))
            // Small live dot: the PC hub answered, so agents and PC copy/paste will work.
            if (pcOnline) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .size(6.dp)
                        .background(starTint, CircleShape)
                        .semantics { contentDescription = "PC connected" },
                )
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            if (!swipePreviewWord.isNullOrBlank()) {
                Surface(
                    color = palette.popupSurface,
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(6.dp).background(palette.swipeTrail, CircleShape))
                        Text(
                            text = swipePreviewWord,
                            color = palette.popupText,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else if (inlineAgentStream != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.keySurface)
                        .border(0.8.dp, palette.actionKeySurface.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    SparkleVectorIcon(tint = palette.actionKeySurface, modifier = Modifier.size(13.dp))
                    val previewText = when {
                        inlineAgentStream.streaming && inlineAgentStream.text.isBlank() -> "${inlineAgentStream.agentName}…"
                        inlineAgentStream.streaming -> "${inlineAgentStream.text.replace('\n', ' ')}▍"
                        else -> inlineAgentStream.text.replace('\n', ' ')
                    }
                    Text(
                        text = previewText,
                        color = if (inlineAgentStream.isError) Color(0xFFFF6B6B) else palette.keyText,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .clickable(enabled = !inlineAgentStream.streaming && !inlineAgentStream.isError && inlineAgentStream.text.isNotBlank()) {
                                val trig = inlineAgentStream.replaceTrigger
                                if (trig != null) {
                                    onInlineStreamReplace(trig, inlineAgentStream.text)
                                } else {
                                    onInlineStreamInsert(inlineAgentStream.text)
                                }
                            },
                    )
                    if (!inlineAgentStream.streaming && !inlineAgentStream.isError && inlineAgentStream.text.isNotBlank()) {
                        val trig = inlineAgentStream.replaceTrigger
                        Surface(
                            color = palette.actionKeySurface,
                            shape = RoundedCornerShape(7.dp),
                            modifier = Modifier.clickable {
                                if (trig != null) {
                                    onInlineStreamReplace(trig, inlineAgentStream.text)
                                } else {
                                    onInlineStreamInsert(inlineAgentStream.text)
                                }
                            },
                        ) {
                            Text(
                                text = if (trig != null) "Replace" else "Insert",
                                color = palette.actionKeyText,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onInlineStreamDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        CloseVectorIcon(tint = palette.keyHintText, modifier = Modifier.size(10.dp))
                    }
                }
            } else when (dictationState) {
                is DictationUiState.Listening -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.accentSurface)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(8.dp).background(Color(0xFFFF4D4F), CircleShape))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = dictationState.partialText.ifBlank { "Listening (${dictationState.backendLabel})…" },
                            color = palette.onAccent,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                is DictationUiState.Processing -> {
                    Text(
                        text = "Processing (${dictationState.backendLabel})…",
                        color = palette.keyHintText,
                        fontSize = 13.sp,
                        maxLines = 1,
                    )
                }
                is DictationUiState.ExternalActive -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.chipSurface)
                            .clickable(onClick = onDismissBanner)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .background(palette.actionKeySurface, CircleShape),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = dictationState.message,
                            color = palette.chipText,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(6.dp))
                        Surface(
                            color = palette.actionKeySurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable(onClick = onDismissBanner),
                        ) {
                            Text(
                                text = "Type",
                                color = palette.actionKeyText,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
                is DictationUiState.StatusBanner -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.chipSurface)
                            .clickable(onClick = onDismissBanner)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = dictationState.message,
                            color = palette.chipText,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (dictationState.secondaryActionLabel != null && dictationState.secondaryActionKind != BannerAction.NONE) {
                            Spacer(Modifier.width(5.dp))
                            Surface(
                                color = palette.actionKeySurface,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.clickable { onBannerAction(dictationState.secondaryActionKind) },
                            ) {
                                Text(
                                    text = dictationState.secondaryActionLabel,
                                    color = palette.actionKeyText,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                        if (dictationState.actionLabel != null && dictationState.actionKind != BannerAction.NONE) {
                            Spacer(Modifier.width(5.dp))
                            val secondaryPresent = dictationState.secondaryActionLabel != null &&
                                dictationState.secondaryActionKind != BannerAction.NONE
                            Surface(
                                color = if (secondaryPresent) palette.functionalKeySurface else palette.actionKeySurface,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.clickable { onBannerAction(dictationState.actionKind) },
                            ) {
                                Text(
                                    text = if (secondaryPresent && dictationState.actionKind == BannerAction.USE_ANDROID_VOICE) {
                                        "Phone Mic"
                                    } else {
                                        dictationState.actionLabel
                                    },
                                    color = if (secondaryPresent) palette.functionalKeyText else palette.actionKeyText,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
                DictationUiState.Idle -> {
                    when {
                        inlineAutofillViews.isNotEmpty() -> {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                inlineAutofillViews.forEach { autofillView ->
                                    AndroidView(
                                        factory = {
                                            (autofillView.parent as? android.view.ViewGroup)?.removeView(autofillView)
                                            autofillView
                                        },
                                        modifier = Modifier.height(36.dp),
                                    )
                                }
                            }
                        }
                        canUndoDelete -> {
                            Surface(
                                color = palette.accentSurface,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.clickable(onClick = onUndoDeleteClick),
                            ) {
                                Text(
                                    text = "↺ Undo delete",
                                    color = palette.onAccent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                        inlineAgentMatch != null && !isPrivateField && pcPaired -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = palette.actionKeySurface,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.clickable { onInlineAgentTriggerClick(inlineAgentMatch) },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        SparkleVectorIcon(tint = palette.actionKeyText, modifier = Modifier.size(12.dp))
                                        Text(
                                            text = "Ask ${inlineAgentMatch.displayName}",
                                            color = palette.actionKeyText,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                suggestions.take(2).forEach { item ->
                                    SuggestionChip(item, palette, Modifier.weight(1f)) { onSuggestionClick(item) }
                                }
                            }
                        }
                        pendingAiFix != null && !isPrivateField -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = palette.accentSurface,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.clickable(enabled = !aiFixBusy) { onAiFixClick(pendingAiFix) },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        SparkleVectorIcon(tint = palette.onAccent, modifier = Modifier.size(12.dp))
                                        Text(
                                            text = if (aiFixBusy) "Fixing…" else "Fix",
                                            color = palette.onAccent,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                                suggestions.take(2).forEach { item ->
                                    SuggestionChip(item, palette, Modifier.weight(1f)) { onSuggestionClick(item) }
                                }
                            }
                        }
                        lookBackFix != null && !isPrivateField -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = palette.accentSurface,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.clickable { onLookBackFixClick(lookBackFix) },
                                ) {
                                    Text(
                                        text = "↺ ${lookBackFix.suggestedWord}",
                                        color = palette.onAccent,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    )
                                }
                                suggestions.take(2).forEach { item ->
                                    SuggestionChip(item, palette, Modifier.weight(1f)) { onSuggestionClick(item) }
                                }
                            }
                        }
                        quickPaste != null && suggestions.all { !it.isExactTyped && !it.isAutoCorrect } && !isPrivateField -> {
                            val showAmbient = AmbientAgentHelper.shouldOfferClipboardActions(
                                clipText = quickPaste.text,
                                isPrivateField = isPrivateField,
                                pcPaired = pcPaired,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(32.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(palette.keySurface)
                                        .border(0.6.dp, palette.divider, RoundedCornerShape(10.dp))
                                        .clickable { onQuickPasteClick(quickPaste) }
                                        .padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    ClipboardVectorIcon(
                                        tint = palette.actionKeySurface,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = quickPaste.text.replace('\n', ' '),
                                        color = palette.keyText,
                                        fontSize = 12.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (showAmbient) {
                                    Surface(
                                        color = palette.accentSurface,
                                        shape = RoundedCornerShape(9.dp),
                                        modifier = Modifier
                                            .height(30.dp)
                                            .clickable { onAmbientClipAction(quickPaste, "reply") },
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            SparkleVectorIcon(tint = palette.onAccent, modifier = Modifier.size(10.dp))
                                            Text("Reply", color = palette.onAccent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                    Surface(
                                        color = palette.chipSurface,
                                        shape = RoundedCornerShape(9.dp),
                                        modifier = Modifier
                                            .height(30.dp)
                                            .clickable { onAmbientClipAction(quickPaste, "summarize") },
                                    ) {
                                        Box(
                                            modifier = Modifier.padding(horizontal = 7.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text("Sum", color = palette.chipText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                        isPrivateField -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                LockVectorIcon(tint = palette.keyHintText, locked = true, modifier = Modifier.size(13.dp))
                                Text("Private mode", color = palette.keyHintText, fontSize = 12.sp)
                            }
                        }
                        settings.showSuggestions && suggestions.isNotEmpty() -> {
                            // Gboard / iOS-style 3-slot borderless suggestion strip:
                            // Primary/autocorrect sits in the CENTER, exact-typed on the LEFT, runner-up on the RIGHT.
                            val ordered = orderSuggestionsCenterPrimary(suggestions)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ordered.forEachIndexed { idx, item ->
                                    if (idx > 0) {
                                        Box(
                                            modifier = Modifier
                                                .width(1.dp)
                                                .height(18.dp)
                                                .background(palette.divider.copy(alpha = 0.55f)),
                                        )
                                    }
                                    SuggestionChip(item, palette, Modifier.weight(1f)) { onSuggestionClick(item) }
                                }
                            }
                        }
                        else -> {
                            val favs = settings.favoriteToolsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                favs.take(5).forEach { toolId ->
                                    val panel = favoriteToolPanel(toolId)
                                    QuickStripTool(toolId, palette) { onTogglePanel(panel) }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Right: Pinned Dictation Pill — tonal capsule with live-synced animated waveform & optional Hold-to-Talk
        val isListening = dictationState is DictationUiState.Listening
        val isWispr = settings.dictationBackend == DictationBackendType.WISPR_FLOW
        val isWisprListening = isWispr && (dictationState is DictationUiState.ExternalActive || wisprOverlayState == WisprOverlayState.LISTENING)
        val animateWave = isListening || isWisprListening || holdPressed
        val holdStart = onDictationHoldStart
        val holdEnd = onDictationHoldEnd
        val pillModifier = Modifier
            .height(if (isCoverScreen) 30.dp else 34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(
                when {
                    isListening || holdPressed -> Color(0xFFD93025)
                    isWisprListening -> palette.actionKeySurface
                    isWispr -> palette.flowPillSurface
                    else -> palette.accentSurface
                }
            )
            .let { base ->
                if (settings.flowHoldToTalk && holdStart != null && holdEnd != null) {
                    base.pointerInput(settings.flowHoldToTalk, settings.dictationBackend) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            holdPressed = true
                            holdStart()
                            waitForUpOrCancellation()
                            holdPressed = false
                            holdEnd()
                        }
                    }
                } else {
                    base.combinedClickable(
                        onClick = onDictationPress,
                        onLongClick = onDictationLongPress,
                    )
                }
            }
            .padding(horizontal = if (isCoverScreen || (isWispr && wisprOverlayState == WisprOverlayState.READY)) 9.dp else 11.dp)

        Box(
            modifier = pillModifier,
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                val iconTint = when {
                    isListening || holdPressed -> Color.White
                    isWisprListening -> palette.actionKeyText
                    isWispr -> palette.flowPillText
                    else -> palette.onAccent
                }
                FlowWaveformIcon(
                    tint = iconTint,
                    animated = animateWave,
                    modifier = Modifier.size(width = 14.dp, height = 13.dp),
                )
                if (!isListening && !holdPressed) {
                    Text(
                        text = when (settings.dictationBackend) {
                            DictationBackendType.WISPR_FLOW -> "Flow"
                            DictationBackendType.PC_BRIDGE -> "PC"
                            DictationBackendType.ANDROID_SPEECH -> "Mic"
                            DictationBackendType.SYSTEM_VOICE_IME -> "Sys"
                        },
                        color = iconTint,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (isWispr && wisprOverlayState == WisprOverlayState.READY && !isWisprListening && !isListening) {
                    Box(Modifier.size(5.dp).background(Color(0xFF31D393), CircleShape))
                }
            }
        }
    }
}

/**
 * Zero-bounce panel transition locked to the active keyboard's exact height so the chat app
 * behind the IME never jumps vertically when switching between Keys, Emoji, Clipboard, or Agent Hub.
 */
@Composable
fun PanelGlide(
    panel: ActivePanel,
    panelHeightDp: Dp = 265.dp,
    content: @Composable () -> Unit,
) {
    val shown = remember(panel) { Animatable(0f) }
    LaunchedEffect(panel) {
        shown.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow,
            ),
        )
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(panelHeightDp)
            .background(androidx.compose.material3.MaterialTheme.colorScheme.background)
            .graphicsLayer {
                alpha = shown.value.coerceIn(0f, 1f)
                translationY = (1f - shown.value) * 10.dp.toPx()
            },
    ) { content() }
}

/** Places primary/autocorrect suggestion in the center slot (Gboard/iOS muscle memory). */
private fun orderSuggestionsCenterPrimary(items: List<SuggestionItem>): List<SuggestionItem> =
    when (items.size) {
        3 -> listOf(items[1], items[0], items[2])
        2 -> listOf(items[1], items[0])
        else -> items
    }

@Composable
private fun ToolsGridIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val gap = size.width * 0.16f
        val cell = (size.width - gap) / 2f
        val r = CornerRadius(cell * 0.28f, cell * 0.28f)
        for (row in 0..1) {
            for (col in 0..1) {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(col * (cell + gap), row * (cell + gap)),
                    size = Size(cell, cell),
                    cornerRadius = r,
                )
            }
        }
    }
}

@Composable
private fun KeyboardReturnIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.8.dp.toPx())
        val padY = size.height * 0.16f
        drawRoundRect(
            color = tint,
            topLeft = Offset(0f, padY),
            size = Size(size.width, size.height - padY * 2f),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            style = stroke,
        )
        val dotR = 1.2.dp.toPx()
        val y1 = size.height * 0.38f
        for (i in 0..2) {
            val x = size.width * (0.28f + i * 0.22f)
            drawCircle(color = tint, radius = dotR, center = Offset(x, y1))
        }
        drawLine(
            color = tint,
            start = Offset(size.width * 0.28f, size.height * 0.62f),
            end = Offset(size.width * 0.72f, size.height * 0.62f),
            strokeWidth = 1.8.dp.toPx(),
            cap = androidx.compose.ui.graphics.StrokeCap.Round,
        )
    }
}

@Composable
private fun SparkleVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val outer = size.minDimension * 0.48f
        val inner = outer * 0.28f
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(cx, cy - outer)
            quadraticTo(cx + inner * 0.4f, cy - inner * 0.4f, cx + outer, cy)
            quadraticTo(cx + inner * 0.4f, cy + inner * 0.4f, cx, cy + outer)
            quadraticTo(cx - inner * 0.4f, cy + inner * 0.4f, cx - outer, cy)
            quadraticTo(cx - inner * 0.4f, cy - inner * 0.4f, cx, cy - outer)
            close()
        }
        drawPath(path = path, color = tint)
    }
}

@Composable
private fun ClipboardVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.5.dp.toPx()
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = sw)
        // Board outline
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.14f, size.height * 0.16f),
            size = Size(size.width * 0.72f, size.height * 0.78f),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            style = stroke,
        )
        // Top clip tab
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.34f, size.height * 0.04f),
            size = Size(size.width * 0.32f, size.height * 0.20f),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
        )
    }
}

@Composable
private fun FlowWaveformIcon(
    tint: Color,
    animated: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    val phase = if (animated && animEnabled) {
        val transition = rememberInfiniteTransition(label = "flow_wave")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (Math.PI * 2.0).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 720, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "flow_phase",
        ).value
    } else {
        0f
    }

    Canvas(modifier = modifier) {
        val baseHeights = floatArrayOf(0.42f, 0.85f, 1.0f, 0.72f, 0.38f)
        val count = baseHeights.size
        val barW = size.width / (count * 1.8f)
        val gap = (size.width - barW * count) / (count - 1).coerceAtLeast(1)
        val radius = CornerRadius(barW / 2f, barW / 2f)
        baseHeights.forEachIndexed { idx, baseFrac ->
            val frac = if (animated && animEnabled) {
                val wave = kotlin.math.sin(phase + idx * 1.15f)
                (0.32f + 0.68f * ((wave + 1f) * 0.5f)).coerceIn(0.24f, 1.0f)
            } else {
                baseFrac
            }
            val h = size.height * frac
            val top = (size.height - h) / 2f
            val left = idx * (barW + gap)
            drawRoundRect(
                color = tint,
                topLeft = Offset(left, top),
                size = Size(barW, h),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
private fun LockVectorIcon(tint: Color, locked: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.55.dp.toPx()
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        val bodyTop = size.height * 0.46f
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.16f, bodyTop),
            size = Size(size.width * 0.68f, size.height * 0.48f),
            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
            style = stroke,
        )
        val archW = size.width * 0.42f
        val archLeft = (size.width - archW) / 2f
        drawArc(
            color = tint,
            startAngle = 180f,
            sweepAngle = if (locked) 180f else 135f,
            useCenter = false,
            topLeft = Offset(archLeft, size.height * 0.12f),
            size = Size(archW, size.height * 0.52f),
            style = stroke,
        )
    }
}

@Composable
private fun GearVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.55.dp.toPx()
        val cx = size.width / 2f
        val cy = size.height / 2f
        val rInner = size.minDimension * 0.18f
        val rOuter = size.minDimension * 0.34f
        drawCircle(tint, radius = rInner, center = Offset(cx, cy), style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
        drawCircle(tint, radius = rOuter, center = Offset(cx, cy), style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
        for (i in 0 until 6) {
            val angle = i * (Math.PI / 3.0)
            val cos = kotlin.math.cos(angle).toFloat()
            val sin = kotlin.math.sin(angle).toFloat()
            drawLine(
                tint,
                Offset(cx + cos * rOuter, cy + sin * rOuter),
                Offset(cx + cos * (size.minDimension * 0.46f), cy + sin * (size.minDimension * 0.46f)),
                strokeWidth = sw * 1.15f,
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun CloseVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.7.dp.toPx()
        val pad = size.minDimension * 0.18f
        drawLine(tint, Offset(pad, pad), Offset(size.width - pad, size.height - pad), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(size.width - pad, pad), Offset(pad, size.height - pad), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

@Composable
private fun SearchVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.65.dp.toPx()
        val r = size.minDimension * 0.32f
        val c = Offset(size.width * 0.42f, size.height * 0.42f)
        drawCircle(tint, radius = r, center = c, style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
        drawLine(
            tint,
            Offset(c.x + r * 0.72f, c.y + r * 0.72f),
            Offset(size.width * 0.88f, size.height * 0.88f),
            sw * 1.1f,
            cap = androidx.compose.ui.graphics.StrokeCap.Round,
        )
    }
}

@Composable
private fun BackspaceMiniVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.55.dp.toPx()
        val p = androidx.compose.ui.graphics.Path().apply {
            moveTo(size.width * 0.08f, size.height * 0.50f)
            lineTo(size.width * 0.34f, size.height * 0.16f)
            lineTo(size.width * 0.92f, size.height * 0.16f)
            lineTo(size.width * 0.92f, size.height * 0.84f)
            lineTo(size.width * 0.34f, size.height * 0.84f)
            close()
        }
        drawPath(p, color = tint, style = androidx.compose.ui.graphics.drawscope.Stroke(sw, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        val cx = size.width * 0.62f
        val cy = size.height * 0.50f
        val r = size.height * 0.16f
        drawLine(tint, Offset(cx - r, cy - r), Offset(cx + r, cy + r), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(cx + r, cy - r), Offset(cx - r, cy + r), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

@Composable
private fun MicMiniVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.6.dp.toPx()
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        val capW = size.width * 0.34f
        drawRoundRect(
            color = tint,
            topLeft = Offset((size.width - capW) / 2f, size.height * 0.10f),
            size = Size(capW, size.height * 0.48f),
            cornerRadius = CornerRadius(capW / 2f, capW / 2f),
            style = stroke,
        )
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(size.width * 0.20f, size.height * 0.24f),
            size = Size(size.width * 0.60f, size.height * 0.50f),
            style = stroke,
        )
        drawLine(tint, Offset(size.width / 2f, size.height * 0.74f), Offset(size.width / 2f, size.height * 0.92f), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

@Composable
private fun ChatMiniVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.55.dp.toPx()
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.10f, size.height * 0.14f),
            size = Size(size.width * 0.80f, size.height * 0.58f),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            style = androidx.compose.ui.graphics.drawscope.Stroke(sw),
        )
        drawLine(tint, Offset(size.width * 0.28f, size.height * 0.72f), Offset(size.width * 0.20f, size.height * 0.88f), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(size.width * 0.44f, size.height * 0.72f), Offset(size.width * 0.20f, size.height * 0.88f), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

@Composable
private fun TrashMiniVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.5.dp.toPx()
        drawLine(tint, Offset(size.width * 0.16f, size.height * 0.26f), Offset(size.width * 0.84f, size.height * 0.26f), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(size.width * 0.38f, size.height * 0.14f), Offset(size.width * 0.62f, size.height * 0.14f), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.24f, size.height * 0.26f),
            size = Size(size.width * 0.52f, size.height * 0.62f),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
            style = androidx.compose.ui.graphics.drawscope.Stroke(sw),
        )
    }
}

@Composable
private fun GifFrameVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.6.dp.toPx()
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(sw)
        drawRoundRect(
            color = tint,
            topLeft = Offset(size.width * 0.08f, size.height * 0.18f),
            size = Size(size.width * 0.84f, size.height * 0.64f),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            style = stroke,
        )
        // Centered crisp play triangle inside the rounded film frame
        val tri = androidx.compose.ui.graphics.Path().apply {
            moveTo(size.width * 0.42f, size.height * 0.35f)
            lineTo(size.width * 0.66f, size.height * 0.50f)
            lineTo(size.width * 0.42f, size.height * 0.65f)
            close()
        }
        drawPath(tri, color = tint)
    }
}

private fun favoriteToolPanel(id: String): ActivePanel = when (id) {
    "emoji" -> ActivePanel.EMOJI
    "clipboard" -> ActivePanel.CLIPBOARD
    "text_edit" -> ActivePanel.TEXT_EDIT
    "themes" -> ActivePanel.THEMES
    "resize" -> ActivePanel.RESIZE
    "device" -> ActivePanel.DEVICE
    "expansions" -> ActivePanel.EXPANSIONS
    "gif" -> ActivePanel.GIF
    else -> ActivePanel.CLIPBOARD
}

@Composable
private fun SuggestionChip(
    item: SuggestionItem,
    palette: KeyboardPalette,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    // Borderless Gboard/iOS look: only the active autocorrect target gets a subtle tonal highlight;
    // no bulky bricks and no debug-looking literal quotes around the typed word.
    Box(
        modifier = modifier
            .height(32.dp)
            .padding(horizontal = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (item.isAutoCorrect) palette.accentSurface else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = item.word,
            color = when {
                item.isAutoCorrect -> palette.onAccent
                item.isExactTyped -> palette.keyText.copy(alpha = 0.72f)
                else -> palette.keyText
            },
            fontSize = 14.5.sp,
            fontWeight = if (item.isAutoCorrect) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun QuickStripTool(toolId: String, palette: KeyboardPalette, onClick: () -> Unit) {
    val tint = palette.keyText.copy(alpha = 0.76f)
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        when (toolId) {
            "clipboard" -> ClipboardVectorIcon(tint = tint, modifier = Modifier.size(18.dp))
            "text_edit" -> TextEditVectorIcon(tint = tint, modifier = Modifier.size(19.dp))
            "themes" -> ThemePaletteVectorIcon(tint = tint, modifier = Modifier.size(18.dp))
            "resize" -> ResizeVectorIcon(tint = tint, modifier = Modifier.size(18.dp))
            "device" -> SlidersVectorIcon(tint = tint, modifier = Modifier.size(18.dp))
            "expansions" -> BoltVectorIcon(tint = tint, modifier = Modifier.size(18.dp))
            "gif" -> Text("GIF", color = tint, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            "emoji" -> EmojiMiniVectorIcon(tint = tint, modifier = Modifier.size(18.dp))
            else -> ClipboardVectorIcon(tint = tint, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun TextEditVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.65.dp.toPx()
        val cy = size.height / 2f
        val pad = size.width * 0.12f
        val head = size.width * 0.20f
        // Center I-beam cursor
        drawLine(tint, Offset(size.width / 2f, size.height * 0.16f), Offset(size.width / 2f, size.height * 0.84f), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        // Left & right arrows
        drawLine(tint, Offset(pad, cy), Offset(size.width * 0.36f, cy), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(pad + head, cy - head), Offset(pad, cy), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(pad + head, cy + head), Offset(pad, cy), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(size.width * 0.64f, cy), Offset(size.width - pad, cy), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(size.width - pad - head, cy - head), Offset(size.width - pad, cy), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(size.width - pad - head, cy + head), Offset(size.width - pad, cy), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

@Composable
private fun ThemePaletteVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.6.dp.toPx()
        val r = size.minDimension * 0.44f
        drawCircle(tint, radius = r, center = Offset(size.width / 2f, size.height / 2f), style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
        val dotR = 1.45.dp.toPx()
        drawCircle(tint, dotR, Offset(size.width * 0.34f, size.height * 0.44f))
        drawCircle(tint, dotR, Offset(size.width * 0.50f, size.height * 0.30f))
        drawCircle(tint, dotR, Offset(size.width * 0.66f, size.height * 0.44f))
        drawCircle(tint, dotR, Offset(size.width * 0.56f, size.height * 0.66f))
    }
}

@Composable
private fun ResizeVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.65.dp.toPx()
        val p = size.width * 0.16f
        val e = size.width - p
        val arm = size.width * 0.24f
        // Diagonal line + two corner arrowheads
        drawLine(tint, Offset(p, e), Offset(e, p), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(e - arm, p), Offset(e, p), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(e, p), Offset(e, p + arm), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(p, e - arm), Offset(p, e), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(tint, Offset(p, e), Offset(p + arm, e), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

@Composable
private fun SlidersVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.6.dp.toPx()
        val r = 2.2.dp.toPx()
        val ys = floatArrayOf(size.height * 0.24f, size.height * 0.50f, size.height * 0.76f)
        val ks = floatArrayOf(size.width * 0.34f, size.width * 0.68f, size.width * 0.44f)
        for (i in 0..2) {
            drawLine(tint, Offset(size.width * 0.12f, ys[i]), Offset(size.width * 0.88f, ys[i]), sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            drawCircle(tint, r, Offset(ks[i], ys[i]))
        }
    }
}

@Composable
private fun BoltVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val p = androidx.compose.ui.graphics.Path().apply {
            moveTo(size.width * 0.56f, size.height * 0.08f)
            lineTo(size.width * 0.22f, size.height * 0.54f)
            lineTo(size.width * 0.48f, size.height * 0.54f)
            lineTo(size.width * 0.42f, size.height * 0.92f)
            lineTo(size.width * 0.78f, size.height * 0.44f)
            lineTo(size.width * 0.52f, size.height * 0.44f)
            close()
        }
        drawPath(p, color = tint)
    }
}

@Composable
private fun EmojiMiniVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.6.dp.toPx()
        val r = size.minDimension * 0.44f
        val cx = size.width / 2f
        val cy = size.height / 2f
        drawCircle(tint, r, Offset(cx, cy), style = androidx.compose.ui.graphics.drawscope.Stroke(sw))
        drawCircle(tint, 1.15.dp.toPx(), Offset(cx - r * 0.34f, cy - r * 0.16f))
        drawCircle(tint, 1.15.dp.toPx(), Offset(cx + r * 0.34f, cy - r * 0.16f))
        drawArc(tint, 24f, 132f, false, Offset(cx - r * 0.46f, cy - r * 0.20f), Size(r * 0.92f, r * 0.72f), style = androidx.compose.ui.graphics.drawscope.Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round))
    }
}

@Composable
private fun ActionIconPill(
    label: String,
    active: Boolean,
    palette: KeyboardPalette,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) palette.accentSurface else palette.chipSurface)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) palette.onAccent else palette.chipText,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

// ============================================================================
// QUICK DICTATION ENGINE SWITCHER (Long-press right-side Flow button)
// ============================================================================

@Composable
fun DictationQuickPickerPanel(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    onSelectBackend: (DictationBackendType) -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("DICTATION ENGINE (RIGHT BUTTON)", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            TextButton(onClick = onOpenSettings) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    GearVectorIcon(tint = palette.keyHintText, modifier = Modifier.size(13.dp))
                    Text("Setup", color = palette.keyHintText, fontSize = 12.sp)
                }
            }
        }
        DictationBackendType.entries.forEach { backend ->
            val selected = settings.dictationBackend == backend
            Surface(
                color = if (selected) palette.accentSurface else palette.keySurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(0.75.dp, if (selected) palette.actionKeySurface else palette.keyBorder, RoundedCornerShape(10.dp))
                    .clickable { onSelectBackend(backend) },
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(backend.label, color = if (selected) palette.onAccent else palette.keyText, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    if (selected) Text("✓", color = palette.onAccent, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

// ============================================================================
// MORE TOOLS PANEL
// ============================================================================

@Composable
fun MoreToolsPanel(
    palette: KeyboardPalette,
    incognitoOn: Boolean,
    onSelectPanel: (ActivePanel) -> Unit,
    onToggleIncognito: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val tools = listOf(
        Triple("agent", "Agent Hub", ActivePanel.AGENT_HUB),
        Triple("emoji", "Emoji", ActivePanel.EMOJI),
        Triple("clipboard", "Clipboard", ActivePanel.CLIPBOARD),
        Triple("text_edit", "Text Edit", ActivePanel.TEXT_EDIT),
        Triple("themes", "Themes", ActivePanel.THEMES),
        Triple("resize", "Size & Mode", ActivePanel.RESIZE),
        Triple("expansions", "Snippets", ActivePanel.EXPANSIONS),
        Triple("device", "Device", ActivePanel.DEVICE),
        Triple("gif", "GIFs", ActivePanel.GIF),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(10.dp),
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            items(tools) { (iconId, title, panel) ->
                Surface(
                    color = palette.keySurface,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .height(58.dp)
                        .border(0.75.dp, palette.keyBorder, RoundedCornerShape(12.dp))
                        .clickable { onSelectPanel(panel) },
                ) {
                    Column(
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val tint = if (iconId == "agent") palette.actionKeySurface else palette.keyText
                        when (iconId) {
                            "agent" -> SparkleVectorIcon(tint = tint, modifier = Modifier.size(19.dp))
                            "emoji" -> EmojiMiniVectorIcon(tint = tint, modifier = Modifier.size(19.dp))
                            "clipboard" -> ClipboardVectorIcon(tint = tint, modifier = Modifier.size(19.dp))
                            "text_edit" -> TextEditVectorIcon(tint = tint, modifier = Modifier.size(20.dp))
                            "themes" -> ThemePaletteVectorIcon(tint = tint, modifier = Modifier.size(19.dp))
                            "resize" -> ResizeVectorIcon(tint = tint, modifier = Modifier.size(19.dp))
                            "expansions" -> BoltVectorIcon(tint = tint, modifier = Modifier.size(19.dp))
                            "device" -> SlidersVectorIcon(tint = tint, modifier = Modifier.size(19.dp))
                            else -> GifFrameVectorIcon(tint = tint, modifier = Modifier.size(20.dp))
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(title, fontSize = 12.sp, color = palette.keyText, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(
                color = if (incognitoOn) palette.accentSurface else palette.functionalKeySurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f).height(40.dp).clickable(onClick = onToggleIncognito),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val fg = if (incognitoOn) palette.onAccent else palette.functionalKeyText
                    LockVectorIcon(tint = fg, locked = incognitoOn, modifier = Modifier.size(14.dp))
                    Text(
                        if (incognitoOn) "Incognito ON" else "Incognito OFF",
                        color = fg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Surface(
                color = palette.functionalKeySurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f).height(40.dp).clickable(onClick = onOpenSettings),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GearVectorIcon(tint = palette.functionalKeyText, modifier = Modifier.size(15.dp))
                    Text("All Settings", color = palette.functionalKeyText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

// ============================================================================
// AGENT HUB PANEL — Live connected to Kaori, Jarvis, Claude, Codex, Quick Polish!
// Uses IME-native internal input (never loses focus on Android!)
// ============================================================================

@Composable
fun AgentHubPanel(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    isPrivateField: Boolean,
    threadStore: AgentThreadStore,
    captureDraft: (wholeField: Boolean) -> String,
    onInsertAnswer: (String) -> Unit,
    onReplaceDraft: (deleteCodePoints: Int, answer: String) -> Unit,
    onCopyAnswer: (String) -> Unit,
    onSelectAgent: (String) -> Unit,
    onToggleWholeField: (Boolean) -> Unit,
    onSaveCustomAgents: (List<AgentProfile>) -> Unit,
    onRequestInternalInput: (InternalInputRequest) -> Unit,
    onAskAgentByVoice: (agentId: String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var customAgents by remember(settings.customAgentsJson) {
        mutableStateOf(CustomAgentCodec.parse(settings.customAgentsJson))
    }
    val allAgents = remember(customAgents) { AgentDefaults.builtInAgents + customAgents }

    var statuses by remember { mutableStateOf<Map<String, AgentLiveStatus>?>(null) }
    var activeAgentId by remember { mutableStateOf<String?>(null) }
    var showThread by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var streamingText by remember { mutableStateOf("") }
    var hintMsg by remember { mutableStateOf<String?>(null) }
    var lastRequest by remember { mutableStateOf<AgentPromptRequest?>(null) }
    var threadTick by remember { mutableIntStateOf(0) }

    // Add Custom Agent wizard state (IME-native multi-step!)
    var addDraftName by remember { mutableStateOf("") }
    var addDraftRole by remember { mutableStateOf("") }
    var addDraftUrl by remember { mutableStateOf("") }
    var addDraftPrompt by remember { mutableStateOf("") }
    var showAddForm by remember { mutableStateOf(false) }
    var addError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(activeAgentId, settings.agentHubEndpoint, settings.agentHubHosts) {
        if (activeAgentId == null && (settings.agentHubEndpoint.isNotBlank() || settings.agentHubHosts.isNotEmpty())) {
            statuses = withContext(Dispatchers.IO) {
                AgentHubClient.fetchStatuses(settings.agentHubEndpoint, settings.agentHubHosts)
            }
        }
    }

    fun executePrompt(req: AgentPromptRequest, recordUserTurn: Boolean = true) {
        if (isPrivateField) {
            hintMsg = "Agent Hub is disabled in password and private fields."
            return
        }
        val agent = allAgents.firstOrNull { it.id == req.agentId }
        val agentName = statuses?.get(req.agentId)?.name ?: agent?.name ?: req.agentId
        val targetUrl = req.customEndpoint.ifBlank { settings.agentHubEndpoint }
        if (targetUrl.isBlank() && settings.agentHubHosts.isEmpty()) {
            hintMsg = "No Agent Hub configured. Rebuild with install-to-phone.sh or set URL in Settings."
            return
        }

        hintMsg = null
        lastRequest = req
        showThread = true
        if (recordUserTurn) {
            threadStore.append(req.agentId, AgentTurn(fromUser = true, text = req.userText, label = req.label))
            threadTick++
        }
        busy = true
        streamingText = ""

        scope.launch {
            val contextBlock = threadStore.recentContextBlock(req.agentId)
            val composed = buildString {
                if (req.customSystemPrompt.isNotBlank()) {
                    appendLine(req.customSystemPrompt.trim())
                    appendLine()
                }
                if (!contextBlock.isNullOrBlank()) {
                    appendLine(contextBlock)
                    appendLine()
                }
                append(req.promptPrefix)
                append(req.userText)
            }
            val result = withContext(Dispatchers.IO) {
                AgentHubClient.streamPrompt(
                    composedText = composed,
                    agentId = req.agentId,
                    targetEndpoint = targetUrl,
                    hubEndpoint = settings.agentHubEndpoint,
                    hubBearerToken = settings.agentHubToken,
                    knownHubEndpoints = settings.agentHubHosts,
                    onDelta = { partial ->
                        scope.launch(Dispatchers.Main.immediate) {
                            streamingText = partial
                        }
                    },
                )
            }
            val turn = when (result) {
                is AgentCallResult.Success -> AgentTurn(fromUser = false, text = result.answer, label = req.label)
                else -> AgentTurn(
                    fromUser = false,
                    text = AgentHubClient.humanErrorMessage(result, agentName),
                    label = req.label,
                    isError = true,
                )
            }
            if (recordUserTurn) threadStore.append(req.agentId, turn)
            else threadStore.replaceLastAgentTurn(req.agentId, turn)
            streamingText = ""
            threadTick++
            busy = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(10.dp),
    ) {
        when {
            showAddForm -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showAddForm = false; addError = null }) { Text("← Back", color = palette.actionKeySurface) }
                    Text("Add Custom Agent", color = palette.keyText, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ImeEditableFieldRow("Name", addDraftName, "Tap to type agent name…", palette) {
                        onRequestInternalInput(InternalInputRequest("Agent Name", "e.g. Editor", "Set", addDraftName) { addDraftName = it })
                    }
                    ImeEditableFieldRow("Role", addDraftRole, "Optional role description…", palette) {
                        onRequestInternalInput(InternalInputRequest("Agent Role", "e.g. Short punchy replies", "Set", addDraftRole) { addDraftRole = it })
                    }
                    ImeEditableFieldRow("Custom URL", addDraftUrl, "Optional (hub token is NEVER sent)", palette) {
                        onRequestInternalInput(InternalInputRequest("Custom URL", "https://...", "Set", addDraftUrl) { addDraftUrl = it })
                    }
                    ImeEditableFieldRow("Prompt", addDraftPrompt, "Optional system instructions…", palette) {
                        onRequestInternalInput(InternalInputRequest("System Prompt", "Reply concisely…", "Set", addDraftPrompt) { addDraftPrompt = it })
                    }
                    addError?.let { Text(it, color = Color(0xFFFF5370), fontSize = 12.sp) }
                }
                Button(
                    onClick = {
                        val (slug, err) = CustomAgentCodec.validateNew(addDraftName, customAgents)
                        if (err != null || slug == null) {
                            addError = err
                        } else {
                            val updated = customAgents + AgentProfile(slug, addDraftName.trim(), addDraftRole.trim(), addDraftPrompt.trim(), addDraftUrl.trim(), false)
                            customAgents = updated
                            onSaveCustomAgents(updated)
                            addDraftName = ""; addDraftRole = ""; addDraftUrl = ""; addDraftPrompt = ""; addError = null
                            showAddForm = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.actionKeySurface, contentColor = palette.actionKeyText),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Save Agent") }
            }

            activeAgentId == null -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val connTag = if (statuses != null) "LIVE" else "OFFLINE"
                    Text("AGENT HUB • $connTag", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 12.sp, letterSpacing = 1.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { showAddForm = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("+ Custom", color = palette.keyText, fontSize = 12.sp)
                        }
                        TextButton(onClick = onOpenSettings, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                GearVectorIcon(tint = palette.keyHintText, modifier = Modifier.size(13.dp))
                                Text("Setup", color = palette.keyHintText, fontSize = 12.sp)
                            }
                        }
                    }
                }
                if (isPrivateField) {
                    Text("Disabled in password/private fields for privacy.", color = palette.keyHintText, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.weight(1f)) {
                        items(allAgents) { agent ->
                            val live = statuses?.get(agent.id)
                            val dotColor = when {
                                live?.online == true -> Color(0xFF31D393)
                                live?.online == false -> Color(0xFFFF5370)
                                else -> palette.keyHintText
                            }
                            Surface(
                                color = palette.keySurface,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(0.75.dp, if (agent.id == settings.selectedAgentId) palette.actionKeySurface else palette.keyBorder, RoundedCornerShape(12.dp))
                                    .clickable {
                                        onSelectAgent(agent.id)
                                        activeAgentId = agent.id
                                        showThread = threadStore.turnsFor(agent.id).isNotEmpty()
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                                            Text(live?.name ?: agent.name, color = palette.keyText, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                        }
                                        val role = live?.role?.ifBlank { agent.role } ?: agent.role
                                        if (role.isNotBlank()) {
                                            Text(role, color = palette.keyHintText, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    if (!agent.isBuiltIn) {
                                        Box(
                                            modifier = Modifier
                                                .clickable {
                                                    val updated = customAgents.filterNot { it.id == agent.id }
                                                    customAgents = updated
                                                    onSaveCustomAgents(updated)
                                                }
                                                .padding(horizontal = 8.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            TrashMiniVectorIcon(tint = palette.keyHintText, modifier = Modifier.size(15.dp))
                                        }
                                    }
                                    Text("›", color = palette.keyHintText, fontSize = 20.sp)
                                }
                            }
                        }
                    }
                }
            }

            else -> {
                val id = activeAgentId!!
                val agent = allAgents.firstOrNull { it.id == id }
                val turns = remember(id, threadTick) { threadStore.turnsFor(id) }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { activeAgentId = null; hintMsg = null }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                            Text("←", color = palette.actionKeySurface, fontSize = 18.sp)
                        }
                        Text(agent?.name ?: id, color = palette.keyText, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Surface(
                            color = if (!showThread) palette.accentSurface else palette.chipSurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable { showThread = false },
                        ) {
                            Text("Actions", color = if (!showThread) palette.onAccent else palette.chipText, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                        }
                        Surface(
                            color = if (showThread) palette.accentSurface else palette.chipSurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable { showThread = true },
                        ) {
                            Text("Thread (${turns.size})", color = if (showThread) palette.onAccent else palette.chipText, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                        }
                    }
                }

                hintMsg?.let {
                    Text(it, color = Color(0xFFFFB74D), fontSize = 12.sp, modifier = Modifier.padding(vertical = 3.dp))
                }

                if (!showThread) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Read whole text field", color = palette.keyHintText, fontSize = 12.sp)
                        Switch(checked = settings.agentWholeField, onCheckedChange = onToggleWholeField)
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                Surface(
                                    color = palette.accentSurface,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).clickable {
                                        onRequestInternalInput(
                                            InternalInputRequest("Ask ${agent?.name ?: id}", "Type your question…", "Ask") { q ->
                                                if (q.isNotBlank()) {
                                                    executePrompt(
                                                        AgentPromptRequest(
                                                            agentId = id,
                                                            label = "Direct Ask",
                                                            promptPrefix = "",
                                                            userText = q.trim(),
                                                            customEndpoint = agent?.customEndpoint.orEmpty(),
                                                            customSystemPrompt = agent?.systemPrompt.orEmpty(),
                                                        )
                                                    )
                                                }
                                            }
                                        )
                                    },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        ChatMiniVectorIcon(tint = palette.onAccent, modifier = Modifier.size(14.dp))
                                        Text("Ask directly", color = palette.onAccent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                Surface(
                                    color = palette.actionKeySurface,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f).clickable { onAskAgentByVoice(id) },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        MicMiniVectorIcon(tint = palette.actionKeyText, modifier = Modifier.size(14.dp))
                                        Text("Ask by voice", color = palette.actionKeyText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                        items(AgentDefaults.draftOptions) { option ->
                            Surface(
                                color = palette.keySurface,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val draft = captureDraft(settings.agentWholeField)
                                        if (draft.isBlank()) {
                                            hintMsg = "Type something in the text field first."
                                        } else {
                                            executePrompt(
                                                AgentPromptRequest(
                                                    agentId = id,
                                                    label = option.label,
                                                    promptPrefix = option.promptPrefix,
                                                    userText = draft,
                                                    draftDeleteCodePoints = if (settings.agentWholeField) 0 else draft.codePointCount(0, draft.length),
                                                    wholeField = settings.agentWholeField,
                                                    customEndpoint = agent?.customEndpoint.orEmpty(),
                                                    customSystemPrompt = agent?.systemPrompt.orEmpty(),
                                                )
                                            )
                                        }
                                    },
                            ) {
                                Text(option.label, color = palette.keyText, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp))
                            }
                        }
                        item {
                            Surface(
                                color = palette.keySurface,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    val draft = captureDraft(settings.agentWholeField)
                                    if (draft.isBlank()) {
                                        hintMsg = "Type something in the text field first."
                                    } else {
                                        onRequestInternalInput(
                                            InternalInputRequest("Translate to", "e.g. Spanish, Japanese…", "Go") { lang ->
                                                if (lang.isNotBlank()) {
                                                    executePrompt(
                                                        AgentPromptRequest(
                                                            agentId = id,
                                                            label = "Translate ($lang)",
                                                            promptPrefix = AgentDefaults.translatePrefix(lang.trim()),
                                                            userText = draft,
                                                            draftDeleteCodePoints = if (settings.agentWholeField) 0 else draft.codePointCount(0, draft.length),
                                                            wholeField = settings.agentWholeField,
                                                            customEndpoint = agent?.customEndpoint.orEmpty(),
                                                            customSystemPrompt = agent?.systemPrompt.orEmpty(),
                                                        )
                                                    )
                                                }
                                            }
                                        )
                                    }
                                },
                            ) {
                                Text("Translate…", color = palette.keyText, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp))
                            }
                        }
                    }
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                        items(turns) { turn ->
                            Surface(
                                color = if (turn.fromUser) palette.functionalKeySurface else palette.keySurface,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(
                                        text = if (turn.fromUser) "You • ${turn.label}" else "${agent?.name ?: id} • ${turn.label}",
                                        color = palette.keyHintText,
                                        fontSize = 10.sp,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = turn.text,
                                        color = if (turn.isError) Color(0xFFFF6B6B) else palette.keyText,
                                        fontSize = 13.sp,
                                    )
                                    if (!turn.fromUser && !turn.isError) {
                                        Spacer(Modifier.height(6.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            MiniChip("Insert", palette) { onInsertAnswer(turn.text) }
                                            val delCount = lastRequest?.takeIf { it.agentId == id }?.draftDeleteCodePoints ?: 0
                                            if (delCount > 0) {
                                                MiniChip("Replace", palette) { onReplaceDraft(delCount, turn.text) }
                                            }
                                            MiniChip("Copy", palette) { onCopyAnswer(turn.text) }
                                            lastRequest?.takeIf { it.agentId == id }?.let { req ->
                                                MiniChip("↻", palette) { executePrompt(req, recordUserTurn = false) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (busy) {
                            item {
                                if (streamingText.isNotEmpty()) {
                                    Surface(
                                        color = palette.keySurface,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .border(0.75.dp, palette.actionKeySurface.copy(alpha = 0.65f), RoundedCornerShape(10.dp)),
                                    ) {
                                        Column(modifier = Modifier.padding(10.dp)) {
                                            Text(
                                                text = "${agent?.name ?: id} • Streaming…",
                                                color = palette.actionKeySurface,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Spacer(Modifier.height(2.dp))
                                            Text(
                                                text = "$streamingText▍",
                                                color = palette.keyText,
                                                fontSize = 13.sp,
                                            )
                                        }
                                    }
                                } else {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(6.dp)) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.actionKeySurface)
                                        Text("Thinking…", color = palette.keyHintText, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            color = palette.keySurface,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .border(0.75.dp, palette.keyBorder, RoundedCornerShape(10.dp))
                                .clickable(enabled = !busy) {
                                    onRequestInternalInput(
                                        InternalInputRequest("Follow-up", "Type follow-up for ${agent?.name ?: id}…", "Send") { q ->
                                            if (q.isNotBlank()) {
                                                executePrompt(
                                                    AgentPromptRequest(
                                                        agentId = id,
                                                        label = "Follow-up",
                                                        promptPrefix = "",
                                                        userText = q.trim(),
                                                        customEndpoint = agent?.customEndpoint.orEmpty(),
                                                        customSystemPrompt = agent?.systemPrompt.orEmpty(),
                                                    )
                                                )
                                            }
                                        }
                                    )
                                },
                        ) {
                            Text("Tap to type follow-up…", color = palette.keyHintText, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                        }
                        Surface(
                            color = palette.actionKeySurface,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.size(40.dp).clickable(enabled = !busy) { onAskAgentByVoice(id) },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                MicMiniVectorIcon(tint = palette.actionKeyText, modifier = Modifier.size(18.dp))
                            }
                        }
                        Surface(
                            color = palette.chipSurface,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(40.dp).clickable {
                                threadStore.clear(id)
                                threadTick++
                            },
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                                Text("Clear", color = palette.chipText, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImeEditableFieldRow(
    label: String,
    value: String,
    placeholder: String,
    palette: KeyboardPalette,
    onTap: () -> Unit,
) {
    Surface(
        color = palette.keySurface,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(0.75.dp, palette.keyBorder, RoundedCornerShape(10.dp))
            .clickable(onClick = onTap),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
            Text(label, color = palette.actionKeySurface, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Text(
                text = value.ifBlank { placeholder },
                color = if (value.isBlank()) palette.keyHintText else palette.keyText,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MiniChip(label: String, palette: KeyboardPalette, onClick: () -> Unit) {
    Surface(
        color = palette.chipSurface,
        shape = RoundedCornerShape(7.dp),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(label, color = palette.chipText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
    }
}

// ============================================================================
// EMOJI + KAOMOJI + SYMBOLS + SKIN TONE PICKER (IME-native Search!)
// ============================================================================

@Composable
fun EmojiPickerPanel(
    palette: KeyboardPalette,
    recentEmojis: List<String>,
    selectedSkinTone: String,
    searchQuery: String,
    onSearchTap: () -> Unit,
    onClearSearch: () -> Unit,
    onSelectSkinTone: (String) -> Unit,
    onPickText: (String) -> Unit,
    onBackspace: () -> Unit,
) {
    // 0 = Emoji, 1 = Kaomoji, 2 = Symbols
    var modeTab by remember { mutableIntStateOf(0) }
    var selectedCategoryIdx by remember { mutableIntStateOf(0) }

    val displayedEmojis = remember(selectedCategoryIdx, searchQuery, recentEmojis, selectedSkinTone) {
        val raw = when {
            searchQuery.isNotBlank() -> EmojiCatalog.search(searchQuery).map { it.emoji }
            selectedCategoryIdx == -1 -> recentEmojis
            else -> EmojiCatalog.categories[selectedCategoryIdx].items.map { it.emoji }
        }
        raw.map { EmojiCatalog.applySkinTone(it, selectedSkinTone) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Surface(
                color = palette.keySurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp)
                    .border(0.75.dp, palette.keyBorder, RoundedCornerShape(10.dp))
                    .clickable(onClick = onSearchTap),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SearchVectorIcon(tint = palette.keyHintText, modifier = Modifier.size(14.dp))
                    Text(
                        text = if (searchQuery.isBlank()) "Tap to search emoji…" else searchQuery,
                        color = if (searchQuery.isBlank()) palette.keyHintText else palette.keyText,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (searchQuery.isNotBlank()) {
                        Box(modifier = Modifier.clickable(onClick = onClearSearch).padding(4.dp)) {
                            CloseVectorIcon(tint = palette.keyHintText, modifier = Modifier.size(11.dp))
                        }
                    }
                }
            }
            listOf("☺", "(ツ)", "★").forEachIndexed { idx, tab ->
                Surface(
                    color = if (modeTab == idx) palette.actionKeySurface else palette.chipSurface,
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier.height(38.dp).clickable { modeTab = idx },
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 9.dp)) {
                        Text(tab, color = if (modeTab == idx) palette.actionKeyText else palette.chipText, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Surface(
                color = palette.functionalKeySurface,
                shape = RoundedCornerShape(9.dp),
                modifier = Modifier.size(38.dp).clickable(onClick = onBackspace),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    BackspaceMiniVectorIcon(tint = palette.functionalKeyText, modifier = Modifier.size(19.dp))
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        when (modeTab) {
            0 -> {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (recentEmojis.isNotEmpty()) {
                        val active = searchQuery.isBlank() && selectedCategoryIdx == -1
                        Surface(
                            color = if (active) palette.accentSurface else palette.chipSurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable { onClearSearch(); selectedCategoryIdx = -1 },
                        ) { Text("🕒", fontSize = 16.sp, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)) }
                    }
                    EmojiCatalog.categories.forEachIndexed { idx, cat ->
                        val active = searchQuery.isBlank() && selectedCategoryIdx == idx
                        Surface(
                            color = if (active) palette.accentSurface else palette.chipSurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable { onClearSearch(); selectedCategoryIdx = idx },
                        ) { Text(cat.icon, fontSize = 16.sp, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)) }
                    }
                    Spacer(Modifier.width(6.dp))
                    EmojiCatalog.skinToneModifiers.forEach { (mod, _) ->
                        val active = selectedSkinTone == mod
                        Surface(
                            color = if (active) palette.accentSurface else palette.keySurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable { onSelectSkinTone(mod) },
                        ) {
                            Text(EmojiCatalog.applySkinTone("👍", mod), fontSize = 15.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp))
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                LazyVerticalGrid(
                    columns = GridCells.Fixed(8),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    items(displayedEmojis) { emoji ->
                        Box(
                            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).clickable { onPickText(emoji) },
                            contentAlignment = Alignment.Center,
                        ) { Text(emoji, fontSize = 24.sp) }
                    }
                }
            }
            1 -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    items(EmojiCatalog.kaomoji) { kao ->
                        Surface(
                            color = palette.keySurface,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(44.dp).clickable { onPickText(kao) },
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
                                Text(kao, color = palette.keyText, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(8),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    items(EmojiCatalog.specialSymbols) { sym ->
                        Surface(
                            color = palette.keySurface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.size(40.dp).clickable { onPickText(sym) },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(sym, color = palette.keyText, fontSize = 20.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// CLIPBOARD PANEL
// ============================================================================

@Composable
fun ClipboardPanel(
    palette: KeyboardPalette,
    store: ClipboardStore,
    onPaste: (String) -> Unit,
    pcStatus: String? = null,
    onPasteFromPc: (() -> Unit)? = null,
    onSendToPc: ((String) -> Unit)? = null,
) {
    val clips = store.items
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("CLIPBOARD", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.sp)
            TextButton(onClick = { store.clearUnpinned() }) {
                Text("Clear unpinned", color = palette.keyHintText, fontSize = 12.sp)
            }
        }
        if (onPasteFromPc != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    color = palette.actionKeySurface,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.clickable(onClick = onPasteFromPc),
                ) {
                    Text(
                        "Paste from PC",
                        color = palette.actionKeyText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    )
                }
                Text(
                    pcStatus ?: "Tap \u201cto PC\u201d on a clip to send it over.",
                    color = palette.keyHintText,
                    fontSize = 12.sp,
                    maxLines = 2,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (clips.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("Copied items appear here. Passwords are never saved.", color = palette.keyHintText, fontSize = 13.sp, textAlign = TextAlign.Center)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                items(clips, key = { it.id }) { clip ->
                    Surface(
                        color = palette.keySurface,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(0.75.dp, if (clip.pinned) palette.actionKeySurface else palette.keyBorder, RoundedCornerShape(10.dp))
                            .clickable { onPaste(clip.text) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = clip.text,
                                color = palette.keyText,
                                fontSize = 13.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (onSendToPc != null) {
                                Text(
                                    text = "to PC",
                                    color = palette.actionKeySurface,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.clickable { onSendToPc(clip.text) }.padding(horizontal = 8.dp, vertical = 6.dp),
                                )
                            }
                            Text(
                                text = if (clip.pinned) "📌" else "📍",
                                fontSize = 16.sp,
                                modifier = Modifier.clickable { store.togglePin(clip.id) }.padding(horizontal = 6.dp),
                            )
                            Text(
                                text = "✕",
                                color = palette.keyHintText,
                                fontSize = 14.sp,
                                modifier = Modifier.clickable { store.remove(clip.id) }.padding(horizontal = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// TEXT EDIT PANEL
// ============================================================================

@Composable
fun TextEditPanel(
    palette: KeyboardPalette,
    onMoveCursor: (Int) -> Unit,
    onSelectAll: () -> Unit,
    onCut: () -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("TEXT EDITING", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditButton("← Left", palette, Modifier.weight(1f)) { onMoveCursor(-1) }
            EditButton("Right →", palette, Modifier.weight(1f)) { onMoveCursor(1) }
            EditButton("↶ Undo", palette, Modifier.weight(1f), onUndo)
            EditButton("↷ Redo", palette, Modifier.weight(1f), onRedo)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditButton("Select All", palette, Modifier.weight(1f), onSelectAll)
            EditButton("Cut", palette, Modifier.weight(1f), onCut)
            EditButton("Copy", palette, Modifier.weight(1f), onCopy)
            EditButton("Paste", palette, Modifier.weight(1f), onPaste)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditButton("⟪ Skip -5", palette, Modifier.weight(1f)) { onMoveCursor(-5) }
            EditButton("Skip +5 ⟫", palette, Modifier.weight(1f)) { onMoveCursor(5) }
        }
    }
}

@Composable
private fun EditButton(label: String, palette: KeyboardPalette, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        color = palette.keySurface,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
            .height(48.dp)
            .border(0.75.dp, palette.keyBorder, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, color = palette.keyText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}

// ============================================================================
// DEVICE CONTROLS PANEL
// ============================================================================

@Composable
fun DeviceControlPanel(palette: KeyboardPalette) {
    val context = LocalContext.current
    var torchOn by remember { mutableStateOf(false) }
    var statusNote by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("DEVICE CONTROLS", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditButton("Vol -", palette, Modifier.weight(1f)) { DeviceControls.adjustVolume(context, false) }
            EditButton("Mute", palette, Modifier.weight(1f)) { DeviceControls.toggleMute(context) }
            EditButton("Vol +", palette, Modifier.weight(1f)) { DeviceControls.adjustVolume(context, true) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditButton("⏮ Prev", palette, Modifier.weight(1f)) { DeviceControls.sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS) }
            EditButton("⏯ Play", palette, Modifier.weight(1f)) { DeviceControls.sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }
            EditButton("⏭ Next", palette, Modifier.weight(1f)) { DeviceControls.sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditButton(if (torchOn) "🔦 Light ON" else "🔦 Flashlight", palette, Modifier.weight(1.2f)) {
                val ok = DeviceControls.setFlashlight(context, !torchOn)
                if (ok) torchOn = !torchOn else statusNote = "Flashlight unavailable"
            }
            EditButton("☀ -", palette, Modifier.weight(0.9f)) {
                val r = DeviceControls.stepBrightness(context, -30)
                statusNote = if (r is DeviceControls.BrightnessResult.NeedsGrant) "Allow Modify System Settings once" else null
            }
            EditButton("☀ +", palette, Modifier.weight(0.9f)) {
                val r = DeviceControls.stepBrightness(context, +30)
                statusNote = if (r is DeviceControls.BrightnessResult.NeedsGrant) "Allow Modify System Settings once" else null
            }
        }
        statusNote?.let { Text(it, color = palette.keyHintText, fontSize = 12.sp) }
    }
}

// ============================================================================
// RESIZE & KEYBOARD MODES PANEL (Full / Left / Right / Split / Floating)
// ============================================================================

@Composable
fun ResizeAndModePanel(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    onModeChange: (KeyboardMode) -> Unit,
    onHeightScaleChange: (Float) -> Unit,
    onBottomPaddingChange: (Float) -> Unit,
    onToggleNumberRow: (Boolean) -> Unit,
    onToggleCoverProfile: (Boolean) -> Unit = {},
    onReset: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("SIZE & LAYOUT MODE", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.sp)
            TextButton(onClick = onReset) { Text("Reset", color = palette.keyHintText, fontSize = 12.sp) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            KeyboardMode.entries.forEach { mode ->
                val active = settings.keyboardMode == mode
                Surface(
                    color = if (active) palette.actionKeySurface else palette.keySurface,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).height(38.dp).clickable { onModeChange(mode) },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = when (mode) {
                                KeyboardMode.STANDARD -> "Full"
                                KeyboardMode.ONE_HANDED_LEFT -> "Left"
                                KeyboardMode.ONE_HANDED_RIGHT -> "Right"
                                KeyboardMode.SPLIT -> "Split"
                                KeyboardMode.FLOATING -> "Float"
                            },
                            color = if (active) palette.actionKeyText else palette.keyText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
        Text("Key Height: ${(settings.keyboardHeightScale * 100).toInt()}%", color = palette.keyText, fontSize = 12.sp)
        Slider(value = settings.keyboardHeightScale, onValueChange = onHeightScaleChange, valueRange = 0.8f..1.35f)
        Text("Bottom Cushion: ${settings.bottomPaddingDp.toInt()} dp", color = palette.keyText, fontSize = 12.sp)
        Slider(value = settings.bottomPaddingDp, onValueChange = onBottomPaddingChange, valueRange = 0f..36f)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Dedicated Number Row", color = palette.keyText, fontSize = 13.sp)
            Switch(checked = settings.showNumberRow, onCheckedChange = onToggleNumberRow)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Auto-compact on cover screen", color = palette.keyText, fontSize = 13.sp)
            Switch(checked = settings.autoCoverScreenProfile, onCheckedChange = onToggleCoverProfile)
        }
    }
}

// ============================================================================
// QUICK THEME PICKER PANEL
// ============================================================================

@Composable
fun ThemeQuickPickerPanel(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    onSelectTheme: (ThemeMode) -> Unit,
    onToggleBorders: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("THEME • ${palette.sourceLabel}", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        ThemeMode.entries.forEach { mode ->
            val selected = settings.themeMode == mode
            Surface(
                color = if (selected) palette.accentSurface else palette.keySurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(0.75.dp, if (selected) palette.actionKeySurface else palette.keyBorder, RoundedCornerShape(10.dp))
                    .clickable { onSelectTheme(mode) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(mode.label, color = if (selected) palette.onAccent else palette.keyText, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    if (selected) Text("✓", color = palette.onAccent, fontWeight = FontWeight.Bold)
                }
            }
        }
        HorizontalDivider(color = palette.divider)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Key Borders", color = palette.keyText, fontSize = 13.sp)
            Switch(checked = settings.showKeyBorders, onCheckedChange = onToggleBorders)
        }
    }
}

// ============================================================================
// TEXT EXPANSIONS PANEL (IME-native input!)
// ============================================================================

@Composable
fun TextExpansionsPanel(
    palette: KeyboardPalette,
    expansions: Map<String, String>,
    onSaveExpansions: (Map<String, String>) -> Unit,
    onRequestInternalInput: (InternalInputRequest) -> Unit,
) {
    var draftKey by remember { mutableStateOf("") }
    var draftPhrase by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("TEXT EXPANSION (shortcut + space)", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(0.35f)) {
                ImeEditableFieldRow("Key", draftKey, "omw", palette) {
                    onRequestInternalInput(InternalInputRequest("Shortcut", "e.g. omw", "Set", draftKey) { draftKey = it.trim() })
                }
            }
            Box(Modifier.weight(0.65f)) {
                ImeEditableFieldRow("Phrase", draftPhrase, "On my way!", palette) {
                    onRequestInternalInput(InternalInputRequest("Expanded Phrase", "On my way!", "Set", draftPhrase) { draftPhrase = it.trim() })
                }
            }
            Button(
                onClick = {
                    if (draftKey.isNotBlank() && draftPhrase.isNotBlank()) {
                        onSaveExpansions(expansions + (draftKey.trim() to draftPhrase.trim()))
                        draftKey = ""; draftPhrase = ""
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.actionKeySurface, contentColor = palette.actionKeyText),
                contentPadding = PaddingValues(horizontal = 12.dp),
            ) { Text("+") }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
            items(expansions.entries.toList()) { (k, v) ->
                Surface(color = palette.keySurface, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("$k  →  $v", color = palette.keyText, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text("✕", color = palette.keyHintText, modifier = Modifier.clickable { onSaveExpansions(expansions - k) }.padding(4.dp))
                    }
                }
            }
        }
    }
}

// ============================================================================
// GIF PICKER PANEL (IME-native Search!)
// ============================================================================

@Composable
fun GifPickerPanel(
    palette: KeyboardPalette,
    giphyKey: String,
    klipyKey: String,
    searchQuery: String,
    onSearchTap: () -> Unit,
    onPickGif: (GifItem) -> Unit,
) {
    var items by remember { mutableStateOf<List<GifItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }

    val hasKey = giphyKey.isNotBlank() || klipyKey.isNotBlank()

    LaunchedEffect(searchQuery, giphyKey, klipyKey) {
        if (!hasKey) return@LaunchedEffect
        loading = true
        items = withContext(Dispatchers.IO) { GifClient.fetchGifs(searchQuery, giphyKey, klipyKey) }
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .padding(10.dp),
    ) {
        Text("GIF PICKER", color = palette.actionKeySurface, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        if (!hasKey) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("Add a GIPHY or Klipy API key in Settings → Agents to browse GIFs.", color = palette.keyHintText, fontSize = 13.sp, textAlign = TextAlign.Center)
            }
        } else {
            Surface(
                color = palette.keySurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .border(0.75.dp, palette.keyBorder, RoundedCornerShape(10.dp))
                    .clickable(onClick = onSearchTap),
            ) {
                Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.padding(horizontal = 10.dp)) {
                    Text(
                        text = if (searchQuery.isBlank()) "🔍 Tap to search GIFs…" else "🔍 $searchQuery",
                        color = if (searchQuery.isBlank()) palette.keyHintText else palette.keyText,
                        fontSize = 13.sp,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            if (loading) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.actionKeySurface)
                }
            } else {
                LazyVerticalGrid(columns = GridCells.Fixed(2), verticalArrangement = Arrangement.spacedBy(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                    items(items) { gif ->
                        Surface(
                            color = palette.keySurface,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(54.dp).clickable { onPickGif(gif) },
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(6.dp)) {
                                Text(gif.title.ifBlank { "GIF #${gif.id}" }, color = palette.keyText, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}
