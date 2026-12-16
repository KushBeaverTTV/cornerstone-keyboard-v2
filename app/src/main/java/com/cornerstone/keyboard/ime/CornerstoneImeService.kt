package com.cornerstone.keyboard.ime

import android.content.ClipDescription
import android.content.Intent
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.Toast
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.cornerstone.keyboard.agent.AgentCallResult
import com.cornerstone.keyboard.agent.AgentDefaults
import com.cornerstone.keyboard.agent.AgentHubClient
import com.cornerstone.keyboard.agent.AgentThreadStore
import com.cornerstone.keyboard.agent.AgentTurn
import com.cornerstone.keyboard.agent.AiFixEngine
import com.cornerstone.keyboard.agent.CustomAgentCodec
import com.cornerstone.keyboard.data.DictationBackendType
import com.cornerstone.keyboard.data.KeyboardPrefsStore
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.data.PrefKeys
import com.cornerstone.keyboard.dictation.BannerAction
import com.cornerstone.keyboard.dictation.DictationCoordinator
import com.cornerstone.keyboard.dictation.DictationUiState
import com.cornerstone.keyboard.dictation.VoiceIntent
import com.cornerstone.keyboard.dictation.WisprFlowBridge
import com.cornerstone.keyboard.features.ClipboardStore
import com.cornerstone.keyboard.features.GifClient
import com.cornerstone.keyboard.features.GifItem
import com.cornerstone.keyboard.features.TextExpansionCodec
import com.cornerstone.keyboard.layout.KeyRole
import com.cornerstone.keyboard.layout.KeySpec
import com.cornerstone.keyboard.layout.KeyboardLayouts
import com.cornerstone.keyboard.layout.KeyboardPage
import com.cornerstone.keyboard.layout.ShiftState
import com.cornerstone.keyboard.predict.KeyGeometry
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SuggestionItem
import com.cornerstone.keyboard.predict.SwipeDecoder
import com.cornerstone.keyboard.predict.TapPoint
import com.cornerstone.keyboard.predict.TouchModel
import com.cornerstone.keyboard.predict.TypingStats
import com.cornerstone.keyboard.llm.LmAutocorrect
import com.cornerstone.keyboard.settings.SettingsActivity
import com.cornerstone.keyboard.theme.SystemThemeWatcher
import com.cornerstone.keyboard.theme.ThemeEngine
import com.cornerstone.keyboard.ui.ActionBarStrip
import com.cornerstone.keyboard.ui.ActivePanel
import com.cornerstone.keyboard.ui.AgentHubPanel
import com.cornerstone.keyboard.ui.ClipboardPanel
import com.cornerstone.keyboard.ui.DeviceControlPanel
import com.cornerstone.keyboard.ui.DictationQuickPickerPanel
import com.cornerstone.keyboard.ui.EmojiPickerPanel
import com.cornerstone.keyboard.ui.GifPickerPanel
import com.cornerstone.keyboard.ui.InternalInputBanner
import com.cornerstone.keyboard.ui.InternalInputRequest
import com.cornerstone.keyboard.ui.KeyTapMeta
import com.cornerstone.keyboard.ui.KeyboardSurface
import com.cornerstone.keyboard.ui.MoreToolsPanel
import com.cornerstone.keyboard.ui.ResizeAndModePanel
import com.cornerstone.keyboard.ui.TextEditPanel
import com.cornerstone.keyboard.ui.TextExpansionsPanel
import com.cornerstone.keyboard.ui.ThemeQuickPickerPanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Cornerstone Keyboard v2 — Clean-room Android InputMethodService.
 *
 * Full-featured daily-driver phone keyboard with live automatic phone theming,
 * instant Wispr Flow right-side dictation, auto-connected Agent Hub (Kaori, Jarvis,
 * Claude, Codex, Quick Polish), IME-native panel typing, API 30+ inline Autofill,
 * multi-language layouts, smart key-hit boosting, glide typing, and all 5 layout modes.
 */
class CornerstoneImeService :
    InputMethodService(),
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val savedStateController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefsStore: KeyboardPrefsStore
    private lateinit var haptics: HapticsController
    private lateinit var inputBridge: AndroidInputBridge
    private lateinit var inputController: InputController
    private lateinit var predictionEngine: PredictionEngine
    private lateinit var clipboardStore: ClipboardStore
    private lateinit var threadStore: AgentThreadStore
    private lateinit var dictationCoordinator: DictationCoordinator
    private lateinit var themeWatcher: SystemThemeWatcher

    // Observable Compose UI states
    private var settings by mutableStateOf(KeyboardSettings())
    private var palette by mutableStateOf(ThemeEngine.cornerstoneNightPalette())
    private var inputSnapshot by mutableStateOf(InputSnapshot())
    private var activePanel by mutableStateOf(ActivePanel.KEYBOARD)
    private var suggestions by mutableStateOf<List<SuggestionItem>>(emptyList())
    private var currentAutoCorrect by mutableStateOf<String?>(null)
    private var dictationState by mutableStateOf<DictationUiState>(DictationUiState.Idle)
    private var pendingAiFix by mutableStateOf<AiFixEngine.SentenceCapture?>(null)
    private var aiFixBusy by mutableStateOf(false)

    // IME-native panel input routing (keeps live keyboard usable inside panels!)
    private var internalInputRequest by mutableStateOf<InternalInputRequest?>(null)
    private var internalInputText by mutableStateOf("")
    private var internalReturnPanel by mutableStateOf(ActivePanel.KEYBOARD)
    private var emojiSearchQuery by mutableStateOf("")
    private var gifSearchQuery by mutableStateOf("")

    // Voice-to-Agent target when "Ask by voice" is tapped inside Agent Hub
    private var pendingVoiceAgentId: String? = null

    // API 30+ Inline Autofill suggestion views (password managers & OTPs)
    private val inlineAutofillViews = mutableStateListOf<View>()

    private var expansionsCache: Map<String, String> = TextExpansionCodec.defaultExpansions
    private var pcReplacementRules: Map<String, String> = emptyMap()
    private var lastCommittedVoiceText: String? = null
    private var lastPreviousWord: String? = null
    private var lastPrevPrevWord: String? = null
    private var lastWordUserLocked: Boolean = false
    private var aiFixExpiryJob: Job? = null

    // Adaptive touch calibration (confirmed-word only) + live tap-trace for probabilistic autocorrect
    private val touchModel = TouchModel()
    private val typingStats = TypingStats()
    private val composingTapPoints = ArrayList<TapPoint>(24)
    private val pendingCleanTouchSamples = ArrayList<Triple<Char, Float, Float>>(24)
    private var keyGeometry: KeyGeometry? = null
    private var statsSaveJob: Job? = null
    private var touchSaveJob: Job? = null

    // Non-blocking suggestion pipeline (off main thread, instant sync fallback on commit)
    private var suggestJob: Job? = null
    private var suggestGen: Long = 0L
    private var latestSuggestedWord: String? = null

    // Optional on-device LM autocorrect judge (off by default — saves ~550 MB RAM)
    private var lmCorrectedWord by mutableStateOf<String?>(null)
    private var lmCorrectedFor: String? = null
    private var lmJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        prefsStore = KeyboardPrefsStore(this)
        haptics = HapticsController(this)
        inputBridge = AndroidInputBridge(
            serviceProvider = { this },
            connectionProvider = { currentInputConnection },
        )
        inputController = InputController()
        predictionEngine = PredictionEngine()
        threadStore = AgentThreadStore(this)
        clipboardStore = ClipboardStore(this) { inputSnapshot.isPrivateField }
        clipboardStore.start()

        dictationCoordinator = DictationCoordinator(
            context = this,
            scope = serviceScope,
            onStateChange = { dictationState = it },
            onVoiceIntent = { handleVoiceIntent(it) },
            replacementsProvider = { pcReplacementRules },
        )

        // Load clean 45k English dictionary + 55k real bigrams + PC dictation profile in background
        serviceScope.launch(Dispatchers.IO) {
            predictionEngine.loadFromAssets(this@CornerstoneImeService)
            predictionEngine.updatePersonalDictionary(
                PredictionEngine.parseWordListJson(settings.personalDictionaryJson)
            )
            predictionEngine.updateBlacklist(
                PredictionEngine.parseWordListJson(settings.wordBlacklistJson)
            )
            syncPcDictationProfileBackground()
            touchModel.restore(prefsStore.read(PrefKeys.TOUCH_MODEL_JSON) ?: "")
            typingStats.restore(prefsStore.read(PrefKeys.TYPING_STATS_JSON) ?: "")
            withContext(Dispatchers.Main) {
                refreshSuggestions()
            }
        }

        // Collect settings live from DataStore
        serviceScope.launch {
            prefsStore.settingsFlow.collect { updated ->
                val themeChanged = updated.themeMode != settings.themeMode
                val lmDisabled = settings.onDeviceLmEnabled && !updated.onDeviceLmEnabled
                settings = updated
                expansionsCache = TextExpansionCodec.parse(updated.textExpansionsJson)
                predictionEngine.updatePersonalDictionary(
                    PredictionEngine.parseWordListJson(updated.personalDictionaryJson)
                )
                predictionEngine.updateBlacklist(
                    PredictionEngine.parseWordListJson(updated.wordBlacklistJson)
                )
                if (lmDisabled) {
                    lmJob?.cancel()
                    serviceScope.launch(Dispatchers.IO) { LmAutocorrect.unload() }
                }
                if (themeChanged || !::themeWatcher.isInitialized) {
                    refreshTheme()
                }
            }
        }

        themeWatcher = SystemThemeWatcher(this) { refreshTheme() }
        themeWatcher.start()
        refreshTheme()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest {
        val density = resources.displayMetrics.density
        val minW = (64 * density).toInt()
        val maxW = (240 * density).toInt()
        val height = (36 * density).toInt()
        val spec = InlinePresentationSpec.Builder(Size(minW, height), Size(maxW, height)).build()
        return InlineSuggestionsRequest.Builder(listOf(spec))
            .setMaxSuggestionCount(4)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        inlineAutofillViews.clear()
        val suggestionsList = response.inlineSuggestions
        if (suggestionsList.isEmpty()) return true
        val executor = mainExecutor
        for (item in suggestionsList.take(4)) {
            item.inflate(this, Size(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT), executor) { view ->
                if (view != null) {
                    inlineAutofillViews.add(view)
                }
            }
        }
        return true
    }

    override fun onCreateInputView(): View {
        val decor = window?.window?.decorView
        if (decor != null) {
            decor.setViewTreeLifecycleOwner(this)
            decor.setViewTreeViewModelStoreOwner(this)
            decor.setViewTreeSavedStateRegistryOwner(this)
        }
        ThemeEngine.syncNavigationBar(window?.window, palette)

        return ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setViewTreeLifecycleOwner(this@CornerstoneImeService)
            setViewTreeViewModelStoreOwner(this@CornerstoneImeService)
            setViewTreeSavedStateRegistryOwner(this@CornerstoneImeService)
            setContent {
                val activePalette = palette
                val activeSettings = settings
                val snap = inputSnapshot
                val activeInternal = internalInputRequest
                // Layout objects are stable for a given page/settings combo; rebuild only when inputs change
                val layout = remember(
                    activeSettings.layoutId,
                    activeSettings.activeLanguage,
                    activeSettings.enabledLanguages.size > 1,
                    snap.page,
                    activeSettings.showNumberRow,
                    snap.fieldContext,
                    snap.imeAction,
                ) {
                    KeyboardLayouts.build(
                        layoutId = activeSettings.layoutId,
                        language = activeSettings.activeLanguage,
                        multiLanguageEnabled = activeSettings.enabledLanguages.size > 1,
                        page = snap.page,
                        showNumberRow = activeSettings.showNumberRow,
                        fieldContext = snap.fieldContext,
                        imeAction = snap.imeAction,
                    )
                }

                MaterialTheme(colorScheme = activePalette.materialColorScheme) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(activePalette.keyboardBackground)
                            .navigationBarsPadding(),
                    ) {
                        // Crisp top boundary separating the keyboard surface from the app canvas above
                        HorizontalDivider(color = activePalette.divider)
                        if (activeInternal != null) {
                            InternalInputBanner(
                                request = activeInternal,
                                text = internalInputText,
                                palette = activePalette,
                                onClear = {
                                    internalInputText = ""
                                    activeInternal.liveUpdate?.invoke("")
                                },
                                onSubmit = { commitInternalInput() },
                                onCancel = { cancelInternalInput() },
                            )
                        } else {
                            ActionBarStrip(
                                activePanel = activePanel,
                                palette = activePalette,
                                settings = activeSettings,
                                suggestions = suggestions,
                                inlineAutofillViews = inlineAutofillViews,
                                quickPaste = clipboardStore.latestQuickPaste(),
                                canUndoDelete = snap.canUndoSwipeDelete,
                                pendingAiFix = pendingAiFix,
                                aiFixBusy = aiFixBusy,
                                dictationState = dictationState,
                                isPrivateField = snap.isPrivateField,
                                onTogglePanel = { target ->
                                    haptics.onKeyPress(activeSettings, strong = false)
                                    activePanel = target
                                },
                                onLongPressAgent = { cycleActiveAgent() },
                                onSuggestionClick = { item ->
                                    haptics.onKeyPress(activeSettings, strong = false)
                                    typingStats.recordSuggestionPick()
                                    scheduleStatsSave()
                                    composingTapPoints.clear()
                                    pendingCleanTouchSamples.clear()
                                    inputSnapshot = inputController.onSuggestionPicked(
                                        word = item.word,
                                        bridge = inputBridge,
                                        settings = activeSettings,
                                        onWordCommitted = { committed ->
                                            onWordCommitted(committed, wasAutoCorrected = true, userLocked = true)
                                        },
                                    )
                                    refreshSuggestions()
                                },
                                onQuickPasteClick = { clip ->
                                    haptics.onKeyPress(activeSettings, strong = false)
                                    inputBridge.commitText(clip.text, 1)
                                },
                                onUndoDeleteClick = {
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    inputController.restoreLastDeleted(inputBridge)
                                    inputSnapshot = inputController.snapshot
                                },
                                onAiFixClick = { capture -> runAiFix(capture) },
                                onDictationPress = {
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    pendingVoiceAgentId = null
                                    dictationCoordinator.onDictationButtonPressed(activeSettings, snap.isPrivateField)
                                },
                                onDictationLongPress = {
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    activePanel = if (activePanel == ActivePanel.DICTATION_PICKER) {
                                        ActivePanel.KEYBOARD
                                    } else {
                                        ActivePanel.DICTATION_PICKER
                                    }
                                },
                                onBannerAction = { handleBannerAction(it) },
                                onDismissBanner = { dictationCoordinator.clearBanner() },
                            )
                        }

                        HorizontalDivider(color = activePalette.divider)

                        val showKeyboardNow = activeInternal != null || activePanel == ActivePanel.KEYBOARD
                        if (showKeyboardNow) {
                            KeyboardSurface(
                                layout = layout,
                                shiftState = snap.shiftState,
                                imeAction = snap.imeAction,
                                settings = activeSettings,
                                palette = activePalette,
                                touchModel = touchModel,
                                onKeyPress = { key, meta -> handleKeyboardKeyPress(key, meta) },
                                onPopupPick = { text ->
                                    if (internalInputRequest != null) {
                                        internalInputText += text
                                        internalInputRequest?.liveUpdate?.invoke(internalInputText)
                                    } else {
                                        pendingAiFix = null
                                        composingTapPoints.clear()
                                        pendingCleanTouchSamples.clear()
                                        inputSnapshot = inputController.onPopupTextSelected(
                                            text = text,
                                            bridge = inputBridge,
                                            settings = activeSettings,
                                            onSentenceBoundary = { before -> maybeOfferAiFix(before) },
                                        )
                                        refreshSuggestions()
                                    }
                                },
                                onShiftLongPress = {
                                    inputSnapshot = inputController.onShiftLongPress()
                                },
                                onSpacebarLongPress = {
                                    if (activeSettings.enabledLanguages.size > 1) {
                                        cycleActiveLanguage()
                                    } else {
                                        val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                                        imm?.showInputMethodPicker()
                                    }
                                },
                                onSpacebarCursorDelta = { delta ->
                                    if (internalInputRequest == null) {
                                        composingTapPoints.clear()
                                        pendingCleanTouchSamples.clear()
                                        inputController.onSpacebarCursorMove(delta, inputBridge)
                                        inputSnapshot = inputController.snapshot
                                    }
                                },
                                onBackspaceRepeat = {
                                    if (internalInputRequest != null) {
                                        if (internalInputText.isNotEmpty()) {
                                            internalInputText = internalInputText.dropLast(1)
                                            internalInputRequest?.liveUpdate?.invoke(internalInputText)
                                        }
                                    } else {
                                        trimLastTapMeta()
                                        inputSnapshot = inputController.onKeyPressed(
                                            key = KeySpec("backspace", "⌫", "", role = KeyRole.BACKSPACE),
                                            bridge = inputBridge,
                                            settings = activeSettings,
                                        )
                                        refreshSuggestions()
                                    }
                                },
                                onBackspaceSwipeWord = {
                                    if (internalInputRequest != null) {
                                        internalInputText = internalInputText.trimEnd().substringBeforeLast(' ', "")
                                        internalInputRequest?.liveUpdate?.invoke(internalInputText)
                                    } else {
                                        composingTapPoints.clear()
                                        pendingCleanTouchSamples.clear()
                                        inputController.deleteWordBackward(inputBridge, activeSettings)
                                        inputSnapshot = inputController.snapshot
                                        refreshSuggestions()
                                    }
                                },
                                onSwipeFinished = { points, centers, fallbackKey ->
                                    val prevWord = lastPreviousWord
                                    val swipeSettings = activeSettings
                                    val useInternalInput = internalInputRequest != null
                                    serviceScope.launch(Dispatchers.Default) {
                                        val candidates = SwipeDecoder.decode(
                                            rawPoints = points,
                                            keyCenters = centers,
                                            dictionary = predictionEngine,
                                            previousWord = prevWord,
                                        )
                                        val best = candidates.firstOrNull()
                                        if (best == null) {
                                            // Never swallow a gesture that failed to decode as a word
                                            if (fallbackKey != null) {
                                                withContext(Dispatchers.Main) {
                                                    handleKeyboardKeyPress(fallbackKey, null)
                                                }
                                            }
                                            return@launch
                                        }
                                        typingStats.recordSwipeCommit()
                                        withContext(Dispatchers.Main) {
                                            scheduleStatsSave()
                                            haptics.onKeyPress(swipeSettings, strong = false)
                                            if (useInternalInput) {
                                                val sep = if (internalInputText.isNotEmpty() && !internalInputText.endsWith(' ')) " " else ""
                                                internalInputText += sep + best
                                                internalInputRequest?.liveUpdate?.invoke(internalInputText)
                                            } else {
                                                composingTapPoints.clear()
                                                pendingCleanTouchSamples.clear()
                                                inputSnapshot = inputController.onSwipeWordCommitted(
                                                    word = best,
                                                    bridge = inputBridge,
                                                    settings = swipeSettings,
                                                    onWordCommitted = { committed ->
                                                        onWordCommitted(committed, wasAutoCorrected = false, userLocked = false)
                                                    },
                                                )
                                                suggestions = candidates.map { SuggestionItem(it) }
                                                currentAutoCorrect = null
                                            }
                                        }
                                    }
                                },
                                onKeyGeometryChanged = { geom -> keyGeometry = geom },
                                smartKeyHitBoostCheck = if (snap.composingWord.isNotEmpty() && activeInternal == null) {
                                    { candidateChar ->
                                        predictionEngine.isValidPrefix(snap.composingWord + candidateChar)
                                    }
                                } else {
                                    null
                                },
                                onFloatingDrag = { dxFrac, dLiftDp ->
                                    val nextX = (activeSettings.floatingOffsetXFraction + dxFrac).coerceIn(0f, 1f)
                                    val nextY = (activeSettings.floatingBottomLiftDp + dLiftDp).coerceIn(0f, 180f)
                                    settings = activeSettings.copy(
                                        floatingOffsetXFraction = nextX,
                                        floatingBottomLiftDp = nextY,
                                    )
                                    serviceScope.launch {
                                        prefsStore.set(PrefKeys.FLOATING_OFFSET_X, nextX)
                                        prefsStore.set(PrefKeys.FLOATING_BOTTOM_LIFT, nextY)
                                    }
                                },
                                onModeChange = { newMode ->
                                    serviceScope.launch { prefsStore.set(PrefKeys.KEYBOARD_MODE, newMode.key) }
                                },
                                onKeyTouchDownHaptic = { strong -> haptics.onKeyPress(activeSettings, strong) },
                                onGestureTickHaptic = { haptics.onGestureTick(activeSettings) },
                            )
                        } else {
                            when (activePanel) {
                                ActivePanel.MORE_TOOLS -> MoreToolsPanel(
                                    palette = activePalette,
                                    incognitoOn = activeSettings.incognitoMode,
                                    onSelectPanel = { activePanel = it },
                                    onToggleIncognito = {
                                        serviceScope.launch {
                                            prefsStore.set(PrefKeys.INCOGNITO_MODE, !activeSettings.incognitoMode)
                                        }
                                        inputSnapshot = inputSnapshot.copy(isPrivateField = !activeSettings.incognitoMode)
                                    },
                                    onOpenSettings = { openSettingsActivity() },
                                )

                                ActivePanel.DICTATION_PICKER -> DictationQuickPickerPanel(
                                    palette = activePalette,
                                    settings = activeSettings,
                                    onSelectBackend = { backend ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.DICTATION_BACKEND, backend.key) }
                                        activePanel = ActivePanel.KEYBOARD
                                    },
                                    onOpenSettings = { openSettingsActivity() },
                                )

                                ActivePanel.AGENT_HUB -> AgentHubPanel(
                                    palette = activePalette,
                                    settings = activeSettings,
                                    isPrivateField = snap.isPrivateField,
                                    threadStore = threadStore,
                                    captureDraft = { wholeField -> captureDraftFromField(wholeField) },
                                    onInsertAnswer = { ans ->
                                        inputBridge.commitText(ans, 1)
                                        activePanel = ActivePanel.KEYBOARD
                                    },
                                    onReplaceDraft = { delCodePoints, ans ->
                                        if (delCodePoints > 0) {
                                            inputBridge.deleteSurroundingTextInCodePoints(delCodePoints, 0)
                                        }
                                        inputBridge.commitText(ans, 1)
                                        activePanel = ActivePanel.KEYBOARD
                                    },
                                    onCopyAnswer = { ans ->
                                        clipboardStore.copyToSystemClipboard(ans)
                                        Toast.makeText(this@CornerstoneImeService, "Copied answer", Toast.LENGTH_SHORT).show()
                                    },
                                    onSelectAgent = { id ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.SELECTED_AGENT_ID, id) }
                                    },
                                    onToggleWholeField = { whole ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.AGENT_WHOLE_FIELD, whole) }
                                    },
                                    onSaveCustomAgents = { list ->
                                        serviceScope.launch {
                                            prefsStore.set(PrefKeys.CUSTOM_AGENTS_JSON, CustomAgentCodec.serialize(list))
                                        }
                                    },
                                    onRequestInternalInput = { req -> startInternalInput(req, ActivePanel.AGENT_HUB) },
                                    onAskAgentByVoice = { agentId ->
                                        pendingVoiceAgentId = agentId
                                        val voiceSettings = activeSettings.copy(
                                            dictationBackend = if (activeSettings.pcDictationToken.isNotBlank()) {
                                                DictationBackendType.PC_BRIDGE
                                            } else {
                                                DictationBackendType.ANDROID_SPEECH
                                            }
                                        )
                                        dictationCoordinator.onDictationButtonPressed(voiceSettings, snap.isPrivateField)
                                    },
                                    onOpenSettings = { openSettingsActivity() },
                                )

                                ActivePanel.EMOJI -> {
                                    val recents = activeSettings.recentEmojisCsv
                                        .split(',')
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }
                                    EmojiPickerPanel(
                                        palette = activePalette,
                                        recentEmojis = recents,
                                        selectedSkinTone = activeSettings.emojiSkinTone,
                                        searchQuery = emojiSearchQuery,
                                        onSearchTap = {
                                            startInternalInput(
                                                InternalInputRequest(
                                                    title = "Emoji Search",
                                                    placeholder = "Type keyword (fire, laugh, heart…)",
                                                    submitLabel = "Done",
                                                    initialText = emojiSearchQuery,
                                                    liveUpdate = { emojiSearchQuery = it },
                                                    onSubmit = { emojiSearchQuery = it },
                                                ),
                                                returnPanel = ActivePanel.EMOJI,
                                            )
                                        },
                                        onClearSearch = { emojiSearchQuery = "" },
                                        onSelectSkinTone = { tone ->
                                            serviceScope.launch { prefsStore.set(PrefKeys.EMOJI_SKIN_TONE, tone) }
                                        },
                                        onPickText = { txt ->
                                            haptics.onKeyPress(activeSettings, strong = false)
                                            inputBridge.commitText(txt, 1)
                                            if (!snap.isPrivateField && txt.length <= 6) {
                                                val updated = (listOf(txt) + recents.filterNot { it == txt }).take(24)
                                                serviceScope.launch {
                                                    prefsStore.set(PrefKeys.RECENT_EMOJIS_CSV, updated.joinToString(","))
                                                }
                                            }
                                        },
                                        onBackspace = {
                                            haptics.onKeyPress(activeSettings, strong = false)
                                            inputBridge.deleteSurroundingTextInCodePoints(1, 0)
                                        },
                                    )
                                }

                                ActivePanel.CLIPBOARD -> ClipboardPanel(
                                    palette = activePalette,
                                    store = clipboardStore,
                                    onPaste = { text ->
                                        haptics.onKeyPress(activeSettings, strong = false)
                                        inputBridge.commitText(text, 1)
                                        activePanel = ActivePanel.KEYBOARD
                                    },
                                )

                                ActivePanel.TEXT_EDIT -> TextEditPanel(
                                    palette = activePalette,
                                    onMoveCursor = { delta ->
                                        haptics.onGestureTick(activeSettings)
                                        inputBridge.moveCursorBy(delta)
                                    },
                                    onSelectAll = { inputBridge.selectAll() },
                                    onCut = { inputBridge.performCut() },
                                    onCopy = { inputBridge.performCopy() },
                                    onPaste = { inputBridge.performPaste() },
                                    onUndo = { inputController.performUndo(inputBridge) },
                                    onRedo = { inputController.performRedo(inputBridge) },
                                )

                                ActivePanel.DEVICE -> DeviceControlPanel(palette = activePalette)

                                ActivePanel.RESIZE -> ResizeAndModePanel(
                                    palette = activePalette,
                                    settings = activeSettings,
                                    onModeChange = { mode ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.KEYBOARD_MODE, mode.key) }
                                    },
                                    onHeightScaleChange = { scale ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.KEYBOARD_HEIGHT_SCALE, scale) }
                                    },
                                    onBottomPaddingChange = { pad ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.BOTTOM_PADDING_DP, pad) }
                                    },
                                    onToggleNumberRow = { show ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.SHOW_NUMBER_ROW, show) }
                                    },
                                    onReset = {
                                        serviceScope.launch { prefsStore.resetSizing() }
                                    },
                                )

                                ActivePanel.THEMES -> ThemeQuickPickerPanel(
                                    palette = activePalette,
                                    settings = activeSettings,
                                    onSelectTheme = { mode ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.THEME_MODE, mode.key) }
                                    },
                                    onToggleBorders = { show ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.SHOW_KEY_BORDERS, show) }
                                    },
                                )

                                ActivePanel.EXPANSIONS -> TextExpansionsPanel(
                                    palette = activePalette,
                                    expansions = expansionsCache,
                                    onSaveExpansions = { updated ->
                                        expansionsCache = updated
                                        serviceScope.launch {
                                            prefsStore.set(PrefKeys.TEXT_EXPANSIONS_JSON, TextExpansionCodec.serialize(updated))
                                        }
                                    },
                                    onRequestInternalInput = { req -> startInternalInput(req, ActivePanel.EXPANSIONS) },
                                )

                                ActivePanel.GIF -> GifPickerPanel(
                                    palette = activePalette,
                                    giphyKey = activeSettings.giphyApiKey,
                                    klipyKey = activeSettings.klipyApiKey,
                                    searchQuery = gifSearchQuery,
                                    onSearchTap = {
                                        startInternalInput(
                                            InternalInputRequest(
                                                title = "Search GIFs",
                                                placeholder = "Search trending GIFs…",
                                                submitLabel = "Search",
                                                initialText = gifSearchQuery,
                                                onSubmit = { gifSearchQuery = it },
                                            ),
                                            returnPanel = ActivePanel.GIF,
                                        )
                                    },
                                    onPickGif = { gif -> commitGifToEditor(gif) },
                                )

                                ActivePanel.KEYBOARD -> Unit
                            }
                        }
                    }
                }
            }
        }
    }

    private fun startInternalInput(request: InternalInputRequest, returnPanel: ActivePanel) {
        internalReturnPanel = returnPanel
        internalInputText = request.initialText
        internalInputRequest = request
    }

    private fun commitInternalInput() {
        val req = internalInputRequest ?: return
        val value = internalInputText
        internalInputRequest = null
        internalInputText = ""
        activePanel = internalReturnPanel
        req.onSubmit(value)
    }

    private fun cancelInternalInput() {
        internalInputRequest = null
        internalInputText = ""
        activePanel = internalReturnPanel
    }

    private fun trimLastTapMeta() {
        if (composingTapPoints.isNotEmpty()) composingTapPoints.removeAt(composingTapPoints.lastIndex)
        if (pendingCleanTouchSamples.isNotEmpty()) pendingCleanTouchSamples.removeAt(pendingCleanTouchSamples.lastIndex)
    }

    private fun handleKeyboardKeyPress(key: KeySpec, tapMeta: KeyTapMeta? = null) {
        val activeInternal = internalInputRequest
        if (activeInternal != null) {
            when (key.role) {
                KeyRole.SHIFT -> inputSnapshot = inputController.onKeyPressed(key, inputBridge, settings)
                KeyRole.SYMBOLS -> inputSnapshot = inputSnapshot.copy(page = KeyboardPage.SYMBOLS_1)
                KeyRole.SYMBOLS_MORE -> inputSnapshot = inputSnapshot.copy(page = KeyboardPage.SYMBOLS_2)
                KeyRole.ALPHA -> inputSnapshot = inputSnapshot.copy(page = KeyboardPage.ALPHA)
                KeyRole.BACKSPACE -> {
                    if (internalInputText.isNotEmpty()) {
                        internalInputText = internalInputText.dropLast(1)
                        activeInternal.liveUpdate?.invoke(internalInputText)
                    }
                }
                KeyRole.ENTER -> commitInternalInput()
                KeyRole.SPACE -> {
                    internalInputText += " "
                    activeInternal.liveUpdate?.invoke(internalInputText)
                }
                KeyRole.LETTER, KeyRole.NUMBER, KeyRole.PUNCTUATION -> {
                    internalInputText += key.resolvedOutput(inputSnapshot.shiftState, inputSnapshot.page)
                    if (inputSnapshot.shiftState == ShiftState.ONCE) {
                        inputSnapshot = inputSnapshot.copy(shiftState = ShiftState.OFF)
                    }
                    activeInternal.liveUpdate?.invoke(internalInputText)
                }
                KeyRole.LANGUAGE_SWITCH -> cycleActiveLanguage()
                KeyRole.EMOJI -> cancelInternalInput()
            }
            return
        }

        when (key.role) {
            KeyRole.EMOJI -> activePanel = ActivePanel.EMOJI
            KeyRole.LANGUAGE_SWITCH -> cycleActiveLanguage()
            else -> {
                pendingAiFix = null

                // Maintain tap-trace & pending clean touch samples in lockstep with composingWord
                if (key.role == KeyRole.LETTER) {
                    if (!inputSnapshot.isPrivateField && !settings.incognitoMode) {
                        typingStats.recordTap()
                        scheduleStatsSave()
                    }
                    if (tapMeta != null && key.output.length == 1) {
                        composingTapPoints.add(tapMeta.tapPoint)
                        pendingCleanTouchSamples.add(
                            Triple(key.output[0].lowercaseChar(), tapMeta.relDx, tapMeta.relDy)
                        )
                    } else {
                        // Missing meta (e.g. swipe fallback) -> clear tap-trace for this word so lengths stay aligned
                        composingTapPoints.clear()
                    }
                } else if (key.role == KeyRole.BACKSPACE && inputSnapshot.composingWord.isNotEmpty()) {
                    trimLastTapMeta()
                }

                // If committing a composing word via Space/Enter/Punctuation and the async suggest
                // for the latest character hasn't landed yet, resolve synchronously (< 0.4 ms) so
                // fast typists NEVER miss an autocorrect on commit!
                val isCommitKey = key.role == KeyRole.SPACE || key.role == KeyRole.ENTER ||
                    key.role == KeyRole.PUNCTUATION || key.role == KeyRole.NUMBER
                val effectiveAutoCorrect = if (isCommitKey &&
                    inputSnapshot.composingWord.isNotEmpty() &&
                    latestSuggestedWord != inputSnapshot.composingWord
                ) {
                    computeSuggestionsSync(inputSnapshot.composingWord)
                } else {
                    currentAutoCorrect
                }

                inputSnapshot = inputController.onKeyPressed(
                    key = key,
                    bridge = inputBridge,
                    settings = settings,
                    autoCorrectCandidate = effectiveAutoCorrect,
                    expansionLookup = { word -> expansionsCache[word] ?: pcReplacementRules[word] },
                    retroactiveLookup = { prev, cur ->
                        if (lastWordUserLocked) {
                            null
                        } else {
                            predictionEngine.findRetroactiveCorrection(lastPrevPrevWord, prev, cur)
                        }
                    },
                    onWordCommitted = { committed, wasAutoCorrected ->
                        onWordCommitted(committed, wasAutoCorrected = wasAutoCorrected, userLocked = false)
                    },
                    onSentenceBoundary = { before -> maybeOfferAiFix(before) },
                    onAutoCorrectApplied = { typingStats.recordAutoCorrect(applied = true); scheduleStatsSave() },
                    onUndoReverted = { undo ->
                        if (undo.kind == UndoKind.AUTO_CORRECT) {
                            typingStats.recordAutoCorrect(applied = false)
                            lastWordUserLocked = true
                        }
                        composingTapPoints.clear()
                        pendingCleanTouchSamples.clear()
                        scheduleStatsSave()
                    },
                )
                if (inputSnapshot.composingWord.isEmpty()) {
                    composingTapPoints.clear()
                    pendingCleanTouchSamples.clear()
                }
                refreshSuggestions()
                scheduleLmJudge()
            }
        }
    }

    override fun onStartInputView(editorInfo: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(editorInfo, restarting)
        if (lifecycleRegistry.currentState < Lifecycle.State.STARTED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        }
        if (lifecycleRegistry.currentState < Lifecycle.State.RESUMED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        refreshTheme()
        activePanel = ActivePanel.KEYBOARD
        internalInputRequest = null
        pendingAiFix = null
        inlineAutofillViews.clear()
        dictationCoordinator.clearBanner()

        val fieldCtx = AndroidInputBridge.classifyFieldContext(editorInfo)
        val imeAction = AndroidInputBridge.classifyImeAction(editorInfo)
        val noLearn = AndroidInputBridge.isNoPersonalizedLearning(editorInfo)

        inputSnapshot = inputController.onStartField(
            bridge = inputBridge,
            fieldContext = fieldCtx,
            imeAction = imeAction,
            noPersonalizedLearning = noLearn,
            settings = settings,
        )
        inputController.recordUndoPoint(inputBridge)
        composingTapPoints.clear()
        pendingCleanTouchSamples.clear()
        val beforeStart = inputBridge.getTextBeforeCursor(80)
        lastPreviousWord = extractPreviousWord(beforeStart)
        lastPrevPrevWord = extractSecondToLastWord(beforeStart)
        lastWordUserLocked = false
        refreshSuggestions()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        dictationCoordinator.cancelAll()
        internalInputRequest = null
        // Keyboard hide = a natural flush point for learned touch data & stats
        serviceScope.launch {
            prefsStore.set(PrefKeys.TYPING_STATS_JSON, typingStats.serialize())
            prefsStore.set(PrefKeys.TOUCH_MODEL_JSON, touchModel.serialize())
        }
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (candidatesStart == -1 && candidatesEnd == -1 && inputSnapshot.composingWord.isNotEmpty()) {
            composingTapPoints.clear()
            pendingCleanTouchSamples.clear()
            inputSnapshot = inputController.onCursorOrSelectionChanged(inputBridge, settings)
            refreshSuggestions()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshTheme()
    }

    override fun onDestroy() {
        themeWatcher.stop()
        clipboardStore.stop()
        dictationCoordinator.cancelAll()
        serviceScope.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        super.onDestroy()
    }

    private fun refreshTheme() {
        val next = ThemeEngine.resolve(this, settings.themeMode)
        palette = next
        ThemeEngine.syncNavigationBar(window?.window, next)
    }

    private fun syncPcDictationProfileBackground() {
        val sync = AgentHubClient.fetchPcDictationProfile(
            pcEndpoint = settings.pcDictationEndpoint,
            pcHosts = settings.pcDictationHosts,
            pcToken = settings.pcDictationToken,
        ) ?: return
        if (sync.vocabularyWords.isNotEmpty()) {
            val merged = (PredictionEngine.parseWordListJson(settings.personalDictionaryJson) + sync.vocabularyWords).distinct()
            predictionEngine.updatePersonalDictionary(merged)
        }
        if (sync.replacements.isNotEmpty()) {
            pcReplacementRules = sync.replacements
        }
    }

    private fun onWordCommitted(word: String, wasAutoCorrected: Boolean = false, userLocked: Boolean = false) {
        // Only train TouchModel on clean, un-autocorrected words so typos NEVER poison key hotspots!
        if (!wasAutoCorrected && !inputSnapshot.isPrivateField && !settings.incognitoMode && pendingCleanTouchSamples.isNotEmpty()) {
            touchModel.recordBatch(pendingCleanTouchSamples.toList())
            scheduleTouchModelSave()
        }
        composingTapPoints.clear()
        pendingCleanTouchSamples.clear()
        predictionEngine.recordCommittedWord(word, lastPreviousWord, inputSnapshot.isPrivateField)
        lastPrevPrevWord = lastPreviousWord
        lastPreviousWord = word
        lastWordUserLocked = userLocked
        inputController.recordUndoPoint(inputBridge)
    }

    private fun scheduleStatsSave() {
        if (statsSaveJob?.isActive == true) return // one in-flight save coalesces bursts
        statsSaveJob = serviceScope.launch {
            delay(5_000L)
            prefsStore.set(PrefKeys.TYPING_STATS_JSON, typingStats.serialize())
        }
    }

    private fun scheduleTouchModelSave() {
        if (touchSaveJob?.isActive == true) return
        touchSaveJob = serviceScope.launch {
            delay(10_000L)
            prefsStore.set(PrefKeys.TOUCH_MODEL_JSON, touchModel.serialize())
        }
    }

    /** Fast (< 0.4 ms) synchronous fallback used only when a commit key arrives ahead of async suggest. */
    private fun computeSuggestionsSync(composing: String): String? {
        if (!settings.showSuggestions || inputSnapshot.isPrivateField || composing.isEmpty()) return null
        val started = System.nanoTime()
        val result = predictionEngine.suggest(
            composingWord = composing,
            previousWord = lastPreviousWord,
            autoCorrectEnabled = settings.autoCorrect,
            maxSuggestions = 3,
            tapPoints = composingTapPoints.toList(),
            keyGeometry = keyGeometry,
        )
        typingStats.recordSuggestLatency(System.nanoTime() - started)
        val (items, autoCorrect) = applyLmOverlay(composing, result.items, result.autoCorrectWord)
        suggestions = items
        currentAutoCorrect = autoCorrect
        latestSuggestedWord = composing
        return autoCorrect
    }

    private fun applyLmOverlay(
        composing: String,
        baseItems: List<SuggestionItem>,
        baseAutoCorrect: String?,
    ): Pair<List<SuggestionItem>, String?> {
        var items = baseItems
        var autoCorrect = baseAutoCorrect
        val lm = lmCorrectedWord
        if (lm != null && composing.isNotEmpty() && lmCorrectedFor == composing.lowercase()) {
            if (lm == composing.lowercase()) {
                autoCorrect = null
            } else if (settings.autoCorrect) {
                autoCorrect = lm
            }
            if (lm != composing.lowercase()) {
                val merged = ArrayList<SuggestionItem>(items.size + 1)
                merged.add(SuggestionItem(lm, isAutoCorrect = settings.autoCorrect))
                for (item in items) {
                    if (merged.size >= 3) break
                    if (item.word.lowercase() != lm) merged.add(item.copy(isAutoCorrect = false))
                }
                items = merged
            }
        }
        return items to autoCorrect
    }

    /**
     * Non-blocking suggestion computation off the main thread (Dispatchers.Default) with a
     * generation counter so rapid typing never stalls the UI frame.
     */
    private fun refreshSuggestions() {
        suggestJob?.cancel()
        if (!settings.showSuggestions || inputSnapshot.isPrivateField) {
            suggestions = emptyList()
            currentAutoCorrect = null
            latestSuggestedWord = null
            return
        }
        val composing = inputSnapshot.composingWord
        val prevWord = lastPreviousWord
        val autoCorrectEnabled = settings.autoCorrect
        val tapSnapshot = if (composingTapPoints.size == composing.length) composingTapPoints.toList() else emptyList()
        val geomSnapshot = keyGeometry
        val gen = ++suggestGen

        suggestJob = serviceScope.launch(Dispatchers.Default) {
            val started = System.nanoTime()
            val result = predictionEngine.suggest(
                composingWord = composing,
                previousWord = prevWord,
                autoCorrectEnabled = autoCorrectEnabled,
                maxSuggestions = 3,
                tapPoints = tapSnapshot,
                keyGeometry = geomSnapshot,
            )
            val elapsed = System.nanoTime() - started
            typingStats.recordSuggestLatency(elapsed)
            withContext(Dispatchers.Main.immediate) {
                if (gen != suggestGen) return@withContext
                val (items, autoCorrect) = applyLmOverlay(composing, result.items, result.autoCorrectWord)
                suggestions = items
                currentAutoCorrect = autoCorrect
                latestSuggestedWord = composing
            }
        }
    }

    /**
     * Optional on-device LM judge (disabled by default to keep IME RAM ~75 MB instead of 780 MB
     * and prevent multi-second CPU spikes during typing). When explicitly enabled in Settings,
     * runs debounced off the main thread.
     */
    private fun scheduleLmJudge() {
        lmJob?.cancel()
        if (!settings.onDeviceLmEnabled) {
            lmCorrectedWord = null
            lmCorrectedFor = null
            return
        }
        val composing = inputSnapshot.composingWord
        if (composing.length < 2 || inputSnapshot.isPrivateField || !settings.showSuggestions) {
            lmCorrectedWord = null
            lmCorrectedFor = null
            return
        }
        val lower = composing.lowercase()
        // Already judged this exact word?
        if (lmCorrectedFor == lower && lmCorrectedWord != null) return
        // Common exact word with nothing to fix: no reason to burn battery
        val topWord = suggestions.firstOrNull()?.word?.lowercase()
        if (currentAutoCorrect == null && topWord == lower) {
            lmCorrectedWord = null
            lmCorrectedFor = null
            return
        }
        if (!LmAutocorrect.isModelAvailable(this)) {
            android.util.Log.i("LmAutocorrect", "skip '$composing': model not found at ${getExternalFilesDir(null)?.absolutePath}/models")
            return
        }

        val options = buildList {
            add(lower)
            currentAutoCorrect?.let { add(it.lowercase()) }
            addAll(suggestions.map { it.word.lowercase() })
        }.filter { it.isNotEmpty() && !it.contains(' ') && it.length <= 24 }.distinct().take(4)
        if (options.size < 2) return
        android.util.Log.i("LmAutocorrect", "scheduling for '$composing' options=$options")

        lmJob = serviceScope.launch {
            delay(140L)
            val before = inputBridge.getTextBeforeCursor(160)
            val contextBefore = if (before.endsWith(composing, ignoreCase = true)) {
                before.dropLast(composing.length)
            } else {
                before
            }
            val wordSnapshot = composing
            val started = System.nanoTime()
            val picked = withContext(Dispatchers.IO) {
                LmAutocorrect.judge(
                    context = this@CornerstoneImeService,
                    contextBefore = contextBefore,
                    typedWord = wordSnapshot,
                    candidates = options,
                )
            }
            typingStats.recordLmRun(System.nanoTime() - started)
            scheduleStatsSave()
            if (picked == null) return@launch
            // Only trust the verdict if the word being typed is still the same one
            if (inputSnapshot.composingWord.equals(wordSnapshot, ignoreCase = false)) {
                lmCorrectedWord = picked
                lmCorrectedFor = wordSnapshot.lowercase()
                typingStats.recordLmVerdict(veto = picked == wordSnapshot.lowercase())
                scheduleStatsSave()
                refreshSuggestions()
            }
        }
    }

    private fun captureDraftFromField(wholeField: Boolean): String {
        val before = inputBridge.getTextBeforeCursor(8000)
        if (!wholeField) return before
        return before + inputBridge.getTextAfterCursor(8000)
    }

    private fun maybeOfferAiFix(beforeCursor: String) {
        if (!settings.aiFixEnabled || inputSnapshot.isPrivateField) return
        val capture = AiFixEngine.extractSentence(beforeCursor) ?: return
        pendingAiFix = capture
        aiFixExpiryJob?.cancel()
        aiFixExpiryJob = serviceScope.launch {
            delay(7_000L)
            if (pendingAiFix == capture) pendingAiFix = null
        }
    }

    private fun runAiFix(capture: AiFixEngine.SentenceCapture) {
        if (aiFixBusy || inputSnapshot.isPrivateField) return
        aiFixBusy = true
        serviceScope.launch {
            val candidate: String? = if (settings.aiFixOnlineEnabled && (settings.agentHubEndpoint.isNotBlank() || settings.agentHubHosts.isNotEmpty())) {
                val res = withContext(Dispatchers.IO) {
                    AgentHubClient.sendSentenceFix(
                        sentence = capture.sentence,
                        hubEndpoint = settings.agentHubEndpoint,
                        hubBearerToken = settings.agentHubToken,
                        knownHubEndpoints = settings.agentHubHosts,
                    )
                }
                when (res) {
                    is AgentCallResult.Success -> res.answer
                    else -> AiFixEngine.offlineLocalPolish(capture.sentence, pcReplacementRules)
                }
            } else {
                AiFixEngine.offlineLocalPolish(capture.sentence, pcReplacementRules)
            }

            aiFixBusy = false
            pendingAiFix = null
            if (!candidate.isNullOrBlank()) {
                when (val verdict = AiFixEngine.validateFix(capture.sentence, candidate)) {
                    is AiFixEngine.GuardVerdict.Accepted -> {
                        val nowBefore = inputBridge.getTextBeforeCursor(
                            capture.sentence.length + capture.trailingWhitespace.length + 12
                        )
                        if (AiFixEngine.isSafeToReplace(nowBefore, capture)) {
                            inputBridge.deleteSurroundingTextInCodePoints(capture.deleteCodePoints, 0)
                            inputBridge.commitText(verdict.corrected + capture.trailingWhitespace, 1)
                        }
                    }
                    is AiFixEngine.GuardVerdict.Rejected -> {
                        // Silently keep user's exact text when guard rejects a paraphrase/negation/number drift.
                    }
                }
            }
        }
    }

    private fun handleVoiceIntent(intent: VoiceIntent) {
        val voiceTargetAgent = pendingVoiceAgentId
        pendingVoiceAgentId = null

        if (voiceTargetAgent != null && intent is VoiceIntent.CommitText && intent.text.isNotBlank()) {
            sendSpokenPromptToAgent(voiceTargetAgent, intent.text)
            return
        }

        when (intent) {
            is VoiceIntent.CommitText -> {
                if (intent.text.isNotBlank()) {
                    val before = inputBridge.getTextBeforeCursor(2)
                    val prefix = if (before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
                    val out = prefix + intent.text
                    inputBridge.commitText(out, 1)
                    lastCommittedVoiceText = out
                }
            }
            VoiceIntent.NewLine -> inputBridge.commitText("\n", 1)
            VoiceIntent.NewParagraph -> inputBridge.commitText("\n\n", 1)
            VoiceIntent.DeleteLastVoiceCommit -> {
                val last = lastCommittedVoiceText ?: return
                val before = inputBridge.getTextBeforeCursor(last.length + 4)
                if (before.endsWith(last)) {
                    inputBridge.deleteSurroundingTextInCodePoints(last.codePointCount(0, last.length), 0)
                    lastCommittedVoiceText = null
                }
            }
            VoiceIntent.SendAction -> inputBridge.sendEnterOrAction(inputSnapshot.imeAction)
            is VoiceIntent.AskAgent -> {
                val agentId = intent.agentAlias.ifBlank { settings.selectedAgentId }
                sendSpokenPromptToAgent(agentId, intent.prompt)
            }
        }
    }

    private fun sendSpokenPromptToAgent(agentId: String, prompt: String) {
        if (inputSnapshot.isPrivateField || prompt.isBlank()) return
        activePanel = ActivePanel.AGENT_HUB
        threadStore.append(agentId, AgentTurn(fromUser = true, text = prompt, label = "Voice"))
        serviceScope.launch {
            val res = withContext(Dispatchers.IO) {
                AgentHubClient.sendPrompt(
                    composedText = prompt,
                    agentId = agentId,
                    targetEndpoint = settings.agentHubEndpoint,
                    hubEndpoint = settings.agentHubEndpoint,
                    hubBearerToken = settings.agentHubToken,
                    knownHubEndpoints = settings.agentHubHosts,
                )
            }
            when (res) {
                is AgentCallResult.Success -> {
                    threadStore.append(agentId, AgentTurn(fromUser = false, text = res.answer, label = "Voice"))
                    inputBridge.commitText(res.answer, 1)
                }
                else -> {
                    val msg = AgentHubClient.humanErrorMessage(res, agentId)
                    threadStore.append(agentId, AgentTurn(fromUser = false, text = msg, label = "Voice", isError = true))
                }
            }
        }
    }

    private fun cycleActiveAgent() {
        val all = AgentDefaults.builtInAgents + CustomAgentCodec.parse(settings.customAgentsJson)
        val idx = all.indexOfFirst { it.id == settings.selectedAgentId }.coerceAtLeast(0)
        val next = all[(idx + 1) % all.size]
        serviceScope.launch { prefsStore.set(PrefKeys.SELECTED_AGENT_ID, next.id) }
        Toast.makeText(this, "Agent: ${next.name}", Toast.LENGTH_SHORT).show()
    }

    private fun cycleActiveLanguage() {
        val enabled = settings.enabledLanguages
        if (enabled.size <= 1) return
        val idx = enabled.indexOf(settings.activeLanguage).coerceAtLeast(0)
        val next = enabled[(idx + 1) % enabled.size]
        serviceScope.launch { prefsStore.set(PrefKeys.ACTIVE_LANGUAGE, next.code) }
        Toast.makeText(this, next.displayName, Toast.LENGTH_SHORT).show()
    }

    private fun commitGifToEditor(gif: GifItem) {
        val editorInfo = currentInputEditorInfo ?: return
        val ic = currentInputConnection ?: return
        val mimes = EditorInfoCompat.getContentMimeTypes(editorInfo)
        val acceptsGif = mimes.any { it.equals("image/gif", ignoreCase = true) || it == "image/*" }
        serviceScope.launch {
            if (!acceptsGif) {
                inputBridge.commitText(gif.mediaUrl, 1)
                activePanel = ActivePanel.KEYBOARD
                return@launch
            }
            val file = withContext(Dispatchers.IO) { GifClient.downloadGifToCache(this@CornerstoneImeService, gif) }
            if (file == null) {
                inputBridge.commitText(gif.mediaUrl, 1)
                activePanel = ActivePanel.KEYBOARD
                return@launch
            }
            val uri = FileProvider.getUriForFile(this@CornerstoneImeService, "$packageName.fileprovider", file)
            val info = InputContentInfoCompat(uri, ClipDescription(gif.title.ifBlank { "GIF" }, arrayOf("image/gif")), null)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
            } else {
                0
            }
            InputConnectionCompat.commitContent(ic, editorInfo, info, flags, null)
            activePanel = ActivePanel.KEYBOARD
        }
    }

    private fun handleBannerAction(action: BannerAction) {
        dictationCoordinator.clearBanner()
        when (action) {
            BannerAction.OPEN_ACCESSIBILITY_SETTINGS -> WisprFlowBridge.openAccessibilitySettings(this)
            BannerAction.OPEN_WISPR_APP -> WisprFlowBridge.openWisprApp(this)
            BannerAction.OPEN_DICTATION_SETTINGS -> openSettingsActivity()
            BannerAction.NONE -> Unit
        }
    }

    private fun openSettingsActivity() {
        val intent = Intent(this, SettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun extractPreviousWord(beforeCursor: String): String? {
        val trimmed = beforeCursor.trimEnd()
        if (trimmed.isEmpty()) return null
        val lastSpace = trimmed.lastIndexOfAny(charArrayOf(' ', '\n', '\t'))
        val token = trimmed.substring(lastSpace + 1).trim { !it.isLetter() && it != '\'' }
        return token.takeIf { it.isNotEmpty() }
    }

    private fun extractSecondToLastWord(beforeCursor: String): String? {
        val trimmed = beforeCursor.trimEnd()
        if (trimmed.isEmpty()) return null
        val lastSpace = trimmed.lastIndexOfAny(charArrayOf(' ', '\n', '\t'))
        if (lastSpace <= 0) return null
        return extractPreviousWord(trimmed.substring(0, lastSpace))
    }
}
