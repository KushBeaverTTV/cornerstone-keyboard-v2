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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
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
import com.cornerstone.keyboard.agent.InlineAgentDetector
import com.cornerstone.keyboard.agent.InlineAgentMatch
import com.cornerstone.keyboard.data.DictationBackendType
import com.cornerstone.keyboard.data.KeyboardPrefsStore
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.data.PrefKeys
import com.cornerstone.keyboard.dictation.BannerAction
import com.cornerstone.keyboard.dictation.CornerstoneWisprBridgeService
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
import com.cornerstone.keyboard.predict.NeuralSwipeCore
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.predict.SuggestionItem
import com.cornerstone.keyboard.predict.SwipeDecoder
import com.cornerstone.keyboard.predict.TapPoint
import com.cornerstone.keyboard.predict.TouchModel
import com.cornerstone.keyboard.predict.TypingStats
import com.cornerstone.keyboard.llm.LmAutocorrect
import com.cornerstone.keyboard.llm.LmCorrectionOverlay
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
import com.cornerstone.keyboard.ui.FoldableLayoutProfile
import com.cornerstone.keyboard.ui.GifPickerPanel
import com.cornerstone.keyboard.ui.InlineAgentStreamUi
import com.cornerstone.keyboard.ui.InternalInputBanner
import com.cornerstone.keyboard.ui.InternalInputRequest
import com.cornerstone.keyboard.ui.KeyTapMeta
import com.cornerstone.keyboard.ui.KeyboardSurface
import com.cornerstone.keyboard.ui.LookBackFixUi
import com.cornerstone.keyboard.ui.MoreToolsPanel
import com.cornerstone.keyboard.ui.ResizeAndModePanel
import com.cornerstone.keyboard.ui.TextEditPanel
import com.cornerstone.keyboard.ui.TextExpansionsPanel
import com.cornerstone.keyboard.ui.PanelGlide
import com.cornerstone.keyboard.ui.ThemeQuickPickerPanel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ASYNC_EDITOR_CONTEXT_CHARS = 512

/**
 * Cornerstone Keyboard v2 — Clean-room Android InputMethodService.
 *
 * Full-featured daily-driver phone keyboard with live automatic phone theming,
 * Wispr Flow right-side dictation, auto-connected Agent Hub (Kaori, Jarvis,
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
    private var controllerMutationDepth: Int = 0
    private var selectionValidationPending: Boolean = false
    private lateinit var predictionEngine: PredictionEngine
    private lateinit var neuralSwipeEngine: NeuralSwipeEngine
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
    private var suggestionsAnchor: SuggestionAnchor? = null
    private var suggestionsExternalGeneration: Long = -1L
    private var suggestionsFieldGeneration: Long = -1L
    private var suggestionsPrivate: Boolean = true
    private var lastExternalGeneration: Long = 0L
    private var currentAutoCorrect by mutableStateOf<String?>(null)
    private var dictationState by mutableStateOf<DictationUiState>(DictationUiState.Idle)
    private var pendingAiFix by mutableStateOf<AiFixEngine.SentenceCapture?>(null)
    private var aiFixBusy by mutableStateOf(false)
    private var pendingLookBackFix by mutableStateOf<LookBackFixUi?>(null)
    private var inlineAgentMatch by mutableStateOf<InlineAgentMatch?>(null)
    private var inlineAgentStream by mutableStateOf<InlineAgentStreamUi?>(null)
    private var inlineAgentJob: Job? = null
    private var lookBackJob: Job? = null
    private var screenWidthDp by mutableIntStateOf(411)
    private var screenHeightDp by mutableIntStateOf(891)

    // IME-native panel input routing (keeps live keyboard usable inside panels!)
    private var internalInputRequest by mutableStateOf<InternalInputRequest?>(null)
    private var internalInputText by mutableStateOf("")
    private var internalReturnPanel by mutableStateOf(ActivePanel.KEYBOARD)
    private var emojiSearchQuery by mutableStateOf("")
    private var gifSearchQuery by mutableStateOf("")

    // PC link: live dot, and the last result of a copy/paste between phone and PC
    private var pcOnline by mutableStateOf(false)
    private var pcClipStatus by mutableStateOf<String?>(null)
    private var lastPcCheckMs = 0L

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
    private var learnedSaveJob: Job? = null

    // Non-blocking suggestion pipeline (off main thread, instant sync fallback on commit)
    private var suggestJob: Job? = null
    private var suggestGen: Long = 0L
    private var latestSuggestedWord: String? = null
    private var inputGeneration: Long = 0L
    private var swipeJob: Job? = null
    private var swipeOutcome: CompletableDeferred<SwipeTransactionResult>? = null
    private var swipeGeneration: Long = 0L
    private var swipePreviewWord by mutableStateOf<String?>(null)
    private var swipePreviewJob: Job? = null
    private var swipePreviewGen: Long = 0L

    // Optional on-device LM autocorrect judge (off by default — saves ~550 MB RAM)
    private var lmCorrectedWord by mutableStateOf<String?>(null)
    private var lmCorrectedFor: String? = null
    private var lmResultKey: String? = null
    private var lmGeneration: Long = 0L
    private var lmJob: Job? = null

    private data class SwipeContext(
        val previousWord: String?,
        val contextWords: List<String>,
        val settings: KeyboardSettings,
        val request: InternalInputRequest?,
        val state: SwipeCommitState,
        val captureVerified: Boolean,
    )

    /** One stable instance: a new lambda per letter used to rebuild the whole key grid. */
    private val smartKeyBoost: (Char) -> Boolean = { candidate ->
        val word = inputSnapshot.composingWord
        word.isEmpty() || internalInputRequest != null || predictionEngine.isValidPrefix(word + candidate)
    }

    /** Continuous Bayesian next-letter probability prior for seam hit-testing (zero per-tap allocs). */
    private val smartKeyScore: (Char) -> Float = { candidate ->
        if (internalInputRequest != null || inputSnapshot.isPrivateField || settings.incognitoMode) {
            0.5f
        } else {
            predictionEngine.nextLetterProbability(inputSnapshot.composingWord, candidate, lastPreviousWord)
        }
    }

    private fun isExternalWriteBlocked(): Boolean =
        ::dictationCoordinator.isInitialized && dictationCoordinator.isExternalActive()

    private inline fun <T> mutateController(block: () -> T): T {
        controllerMutationDepth++
        return try {
            block()
        } finally {
            controllerMutationDepth--
            if (controllerMutationDepth == 0 && selectionValidationPending) {
                selectionValidationPending = false
                // Own callbacks must not reverse fresh controller state, but they must still
                // trigger post-mutation ownership validation instead of being discarded.
                validateSuggestionsFreshness()
            }
        }
    }

    /** The service snapshot is authoritative; never let an older controller snapshot reverse it. */
    private fun syncControllerPrivacy() {
        val sensitive = inputSnapshot.isSensitiveField
        val private = sensitive || settings.incognitoMode
        inputController.syncPrivacy(private, sensitive)
        if (inputSnapshot.isPrivateField != private) {
            inputSnapshot = inputSnapshot.copy(isPrivateField = private)
        }
    }

    /** Main-thread only: capture every identity needed to reject a stale asynchronous swipe. */
    private fun currentSwipeState(
        request: InternalInputRequest?,
        editorSnapshot: EditorSnapshot? = if (request == null) inputBridge.captureEditorSnapshot() else null,
    ): SwipeCommitState = SwipeCommitState(
        fieldGeneration = inputGeneration,
        swipeGeneration = swipeGeneration,
        externalGeneration = dictationCoordinator.externalGeneration,
        editorSnapshot = editorSnapshot,
        requestToken = request,
        hasInternalRequest = request != null,
        composingWord = inputSnapshot.composingWord,
        internalText = internalInputText,
        isPrivate = inputSnapshot.isPrivateField,
        incognito = settings.incognitoMode,
        externalDictationActive = dictationCoordinator.isExternalActive(),
    )

    /** Capture the complete target identity for a delayed non-swipe editor write. */
    private fun currentEditorWriteOwner(): EditorWriteOwner {
        val editor = currentInputEditorInfo
        return EditorWriteOwner(
            fieldGeneration = inputGeneration,
            externalGeneration = dictationCoordinator.externalGeneration,
            connectionToken = currentInputConnection,
            editorPackage = editor?.packageName,
            editorFieldId = editor?.fieldId ?: -1,
            requestToken = internalInputRequest,
            isSensitiveField = inputSnapshot.isSensitiveField,
            isPrivate = inputSnapshot.isPrivateField,
            incognito = settings.incognitoMode,
            externalDictationActive = dictationCoordinator.isExternalActive(),
            editorSnapshot = if (internalInputRequest == null) {
                inputBridge.captureEditorSnapshot(ASYNC_EDITOR_CONTEXT_CHARS)
            } else {
                null
            },
        )
    }

    private fun canWriteAsync(expected: EditorWriteOwner): Boolean =
        EditorWriteOwnership.canWrite(expected, currentEditorWriteOwner())

    /** Main-thread capture for an ordered swipe. Fallback and decoded-word rules stay distinct. */
    private fun captureSwipeContext(
        arrival: SwipeCommitState,
        previousResult: SwipeTransactionResult?,
        queuedBehindPrevious: Boolean,
        allowFallback: Boolean,
    ): SwipeContext? {
        syncControllerPrivacy()
        val request = internalInputRequest
        val current = currentSwipeState(request)
        val expected = SwipeCommitPolicy.expectedCaptureState(arrival, previousResult, queuedBehindPrevious)
        val strictCapture = expected != null && SwipeCommitPolicy.canCapture(arrival, expected, current)
        val fallbackCapture = allowFallback && SwipeCommitPolicy.canCaptureFallback(arrival, current)
        if (!strictCapture && !fallbackCapture) return null
        val contextWords = if (current.isPrivate || current.incognito) {
            emptyList()
        } else {
            val rawBefore = if (request != null) internalInputText else inputBridge.getTextBeforeCursor(160)
            val parsed = NeuralSwipeCore.extractContextWords(rawBefore)
            if (parsed.isNotEmpty()) parsed else listOfNotNull(lastPreviousWord)
        }
        return SwipeContext(
            previousWord = lastPreviousWord,
            contextWords = contextWords,
            settings = settings,
            request = request,
            state = current,
            captureVerified = strictCapture,
        )
    }

    private fun rejectedSwipe(context: SwipeContext) = SwipeTransactionResult(
        wrote = false,
        arrival = context.state,
        state = null,
    )

    /** Execute a failed swipe's normal key without ever treating an unrelated edit as our write. */
    private fun commitSwipeFallback(
        context: SwipeContext,
        fallbackKey: KeySpec?,
    ): SwipeTransactionResult {
        val current = currentSwipeState(internalInputRequest)
        if (fallbackKey == null || !SwipeCommitPolicy.canCommitFallback(context.state, current)) {
            return rejectedSwipe(context)
        }
        val expectedText = fallbackKey.resolvedOutput(inputSnapshot.shiftState, inputSnapshot.page)
        val verifiableInsertion = fallbackKey.role == KeyRole.LETTER && expectedText.length == 1
        handleKeyboardKeyPress(fallbackKey, null, fromSwipeFallback = true)
        val postSnapshot = if (current.hasInternalRequest) null else inputBridge.captureEditorSnapshot()
        val post = currentSwipeState(internalInputRequest, postSnapshot)
        if (!SwipeCommitPolicy.canCommitFallback(context.state, post)) {
            return rejectedSwipe(context)
        }
        val wrote = if (current.hasInternalRequest) {
            post.internalText != current.internalText || post.composingWord != current.composingWord
        } else {
            verifiableInsertion && EditorWriteDelta.expectedInsertion(
                current.editorSnapshot,
                postSnapshot,
                expectedText,
            )
        }
        return SwipeTransactionResult(
            wrote = wrote,
            arrival = context.state,
            state = if (wrote) post else null,
        )
    }

    /** Commit only a verified decode; training and the next gesture use the verified post-write state. */
    private fun commitDecodedSwipe(
        context: SwipeContext,
        candidates: List<String>,
        best: String,
    ): SwipeTransactionResult {
        val current = currentSwipeState(internalInputRequest)
        if (!context.captureVerified || !SwipeCommitPolicy.canCommit(context.state, current)) {
            return rejectedSwipe(context)
        }
        haptics.onDoubleTick(context.settings)
        val request = context.request
        if (request != null) {
            val latest = currentSwipeState(internalInputRequest)
            if (!SwipeCommitPolicy.canCommit(context.state, latest)) return rejectedSwipe(context)
            val separator = if (internalInputText.isNotEmpty() && !internalInputText.endsWith(' ')) " " else ""
            val expectedText = internalInputText + separator + best
            internalInputText = expectedText
            request.liveUpdate?.invoke(expectedText)
            val post = currentSwipeState(internalInputRequest)
            val stable = SwipeCommitPolicy.canCommitFallback(context.state, post)
            val wrote = stable && post.internalText == expectedText
            if (wrote && !post.isPrivate && !post.incognito) {
                typingStats.recordSwipeCommit()
                scheduleStatsSave()
            }
            return SwipeTransactionResult(
                wrote = wrote,
                arrival = context.state,
                state = if (wrote) post else null,
            )
        }

        invalidateSuggestionWork()
        composingTapPoints.clear()
        pendingCleanTouchSamples.clear()
        val write = mutateController {
            inputController.onSwipeWordCommitted(
                word = best,
                bridge = inputBridge,
                settings = context.settings,
                onWordCommitted = { committed ->
                    onWordCommitted(
                        committed,
                        wasAutoCorrected = false,
                        userLocked = false,
                    )
                },
                beforeCommit = { latestSnapshot ->
                    val latest = currentSwipeState(internalInputRequest, latestSnapshot)
                    SwipeCommitPolicy.canCommit(context.state, latest)
                },
            )
        }
        if (!write.wrote) return rejectedSwipe(context)
        inputSnapshot = write.snapshot
        val post = currentSwipeState(internalInputRequest, write.postWriteSnapshot)
        val stable = SwipeCommitPolicy.canCommitFallback(context.state, post)
        if (stable) {
            suggestions = candidates.map { SuggestionItem(it) }
            suggestionsAnchor = SuggestionAnchor.afterSwipe(best)
            suggestionsExternalGeneration = post.externalGeneration
            suggestionsFieldGeneration = post.fieldGeneration
            suggestionsPrivate = post.isPrivate || post.incognito
            currentAutoCorrect = null
            if (!post.isPrivate && !post.incognito) {
                typingStats.recordSwipeCommit()
                scheduleStatsSave()
            }
        }
        return SwipeTransactionResult(
            wrote = true,
            arrival = context.state,
            state = if (stable) post else null,
        )
    }

    override fun onCreate() {
        super.onCreate()
        SwipeDiagLog.init(this)
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        prefsStore = KeyboardPrefsStore(this)
        haptics = HapticsController(this)
        inputBridge = AndroidInputBridge(
            serviceProvider = { this },
            connectionProvider = { currentInputConnection },
            writeBlocked = { isExternalWriteBlocked() },
        )
        inputController = InputController()
        predictionEngine = PredictionEngine()
        neuralSwipeEngine = NeuralSwipeEngine(this)
        threadStore = AgentThreadStore(this)
        clipboardStore = ClipboardStore(this) { inputSnapshot.isPrivateField }
        clipboardStore.start()

        dictationCoordinator = DictationCoordinator(
            context = this,
            scope = serviceScope,
            onStateChange = { state ->
                val externalGeneration = dictationCoordinator.externalGeneration
                if (externalGeneration != lastExternalGeneration) {
                    lastExternalGeneration = externalGeneration
                    invalidateSuggestionWork()
                }
                dictationState = state
                if (state is DictationUiState.StatusBanner) pendingVoiceAgentId = null
            },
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
            predictionEngine.restoreLearned(prefsStore.read(PrefKeys.LEARNED_MODEL_JSON) ?: "")
            neuralSwipeEngine.warmTrie(predictionEngine)
            val neuralReady = neuralSwipeEngine.initBlocking()
            SwipeDiagLog.record(
                "neural_init ready=$neuralReady dec=${neuralSwipeEngine.hasDecoder} lm=${neuralSwipeEngine.hasContextLm}" +
                    (neuralSwipeEngine.loadError?.let { " err=$it" } ?: ""),
            )
            withContext(Dispatchers.Main) {
                refreshSuggestions()
            }
        }

        // Collect settings live from DataStore
        serviceScope.launch {
            prefsStore.settingsFlow.collect { updated ->
                val previous = settings
                val themeChanged = updated.themeMode != previous.themeMode
                val privacyChanged = updated.incognitoMode != previous.incognitoMode
                val correctionChanged = updated.autoCorrect != previous.autoCorrect ||
                    updated.showSuggestions != previous.showSuggestions
                val dictionaryChanged = updated.personalDictionaryJson != previous.personalDictionaryJson ||
                    updated.wordBlacklistJson != previous.wordBlacklistJson
                val lmChanged = updated.onDeviceLmEnabled != previous.onDeviceLmEnabled
                settings = updated
                haptics.prepare(updated)
                if (privacyChanged) {
                    syncControllerPrivacy()
                }
                // Invalidate before the first suspension so an older suggestion cannot cross a
                // privacy/correction/dictionary generation while DataStore work is in flight.
                if (privacyChanged || correctionChanged || dictionaryChanged) {
                    invalidateInputWork()
                }
                expansionsCache = TextExpansionCodec.parse(updated.textExpansionsJson)
                if (dictionaryChanged) {
                    withContext(Dispatchers.Default) {
                        predictionEngine.updatePersonalDictionary(
                            PredictionEngine.parseWordListJson(updated.personalDictionaryJson)
                        )
                        predictionEngine.updateBlacklist(
                            PredictionEngine.parseWordListJson(updated.wordBlacklistJson)
                        )
                    }
                }
                if (lmChanged) {
                    lmGeneration++
                    lmJob?.cancel()
                    clearLmResult()
                    if (!updated.onDeviceLmEnabled) {
                        serviceScope.launch(Dispatchers.IO) { LmAutocorrect.unload() }
                    }
                }
                if (privacyChanged || correctionChanged || dictionaryChanged) {
                    refreshSuggestions()
                }
                if (themeChanged || !::themeWatcher.isInitialized) {
                    refreshTheme()
                }
            }
        }

        themeWatcher = SystemThemeWatcher(this) { refreshTheme() }
        themeWatcher.start()
        refreshScreenMetrics(resources.configuration)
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
                val config = LocalConfiguration.current
                val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
                val isCoverScreen = activeSettings.autoCoverScreenProfile && FoldableLayoutProfile.isCoverScreen(
                    screenWidthDp = config.screenWidthDp.takeIf { it > 0 } ?: screenWidthDp,
                    screenHeightDp = config.screenHeightDp.takeIf { it > 0 } ?: screenHeightDp,
                    isLandscape = isLandscape,
                )
                val effectiveShowNumberRow = activeSettings.showNumberRow && !isCoverScreen
                val wisprOverlayState by CornerstoneWisprBridgeService.overlayState.collectAsState()

                // Layout objects are stable for a given page/settings combo; rebuild only when inputs change
                val layout = remember(
                    activeSettings.layoutId,
                    activeSettings.activeLanguage,
                    activeSettings.enabledLanguages.size > 1,
                    snap.page,
                    effectiveShowNumberRow,
                    snap.fieldContext,
                    snap.imeAction,
                ) {
                    KeyboardLayouts.build(
                        layoutId = activeSettings.layoutId,
                        language = activeSettings.activeLanguage,
                        multiLanguageEnabled = activeSettings.enabledLanguages.size > 1,
                        page = snap.page,
                        showNumberRow = effectiveShowNumberRow,
                        fieldContext = snap.fieldContext,
                        imeAction = snap.imeAction,
                    )
                }

                val hasCompactNumberRow = layout.page == KeyboardPage.ALPHA &&
                    layout.rows.size >= 5 &&
                    layout.rows.firstOrNull()?.keys?.all { it.role == KeyRole.NUMBER } == true
                val effectiveBottomPad = if (isCoverScreen) activeSettings.bottomPaddingDp.coerceAtMost(2f) else activeSettings.bottomPaddingDp
                val lockedPanelHeightDp = remember(
                    layout.page,
                    layout.rows.size,
                    hasCompactNumberRow,
                    activeSettings.keyboardHeightScale,
                    isLandscape,
                    isCoverScreen,
                    effectiveBottomPad,
                ) {
                    (FoldableLayoutProfile.computeKeyGridHeightDp(
                        page = layout.page,
                        rowCount = layout.rows.size,
                        hasCompactNumberRow = hasCompactNumberRow,
                        heightScale = activeSettings.keyboardHeightScale,
                        isLandscape = isLandscape,
                        isCoverScreen = isCoverScreen,
                    ) + effectiveBottomPad).dp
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
                                swipePreviewWord = swipePreviewWord,
                                pcOnline = pcOnline,
                                pcPaired = pcPaired,
                                isCoverScreen = isCoverScreen,
                                wisprOverlayState = wisprOverlayState,
                                lookBackFix = pendingLookBackFix,
                                inlineAgentMatch = inlineAgentMatch,
                                inlineAgentStream = inlineAgentStream,
                                onTogglePanel = { target ->
                                    haptics.onKeyPress(activeSettings, strong = false)
                                    activePanel = target
                                },
                                onLongPressAgent = { cycleActiveAgent() },
                                onSuggestionClick = { item ->
                                    syncControllerPrivacy()
                                    if (dictationCoordinator.isExternalActive()) return@ActionBarStrip
                                    if (!suggestionsOwnerMatches(
                                            suggestionsAnchor,
                                            suggestionsExternalGeneration,
                                            suggestionsFieldGeneration,
                                            suggestionsPrivate,
                                            beforeWrite = true,
                                        )
                                    ) {
                                        invalidateSuggestionWork()
                                        refreshSuggestions()
                                        return@ActionBarStrip
                                    }
                                    haptics.onKeyPress(activeSettings, strong = false)
                                    pendingLookBackFix = null
                                    typingStats.recordSuggestionPick()
                                    scheduleStatsSave()
                                    invalidateInputWork()
                                    composingTapPoints.clear()
                                    pendingCleanTouchSamples.clear()
                                    inputSnapshot = mutateController {
                                        inputController.onSuggestionPicked(
                                            word = item.word,
                                            bridge = inputBridge,
                                            settings = activeSettings,
                                            onWordCommitted = { committed ->
                                                onWordCommitted(committed, wasAutoCorrected = true, userLocked = true)
                                            },
                                            onSwipeReplaced = { committed ->
                                                onSwipeAlternativeCommitted(committed)
                                            },
                                        )
                                    }
                                    refreshSuggestions()
                                },
                                onQuickPasteClick = { clip ->
                                    if (dictationCoordinator.isExternalActive()) return@ActionBarStrip
                                    haptics.onKeyPress(activeSettings, strong = false)
                                    inputBridge.commitText(clip.text, 1)
                                },
                                onUndoDeleteClick = {
                                    syncControllerPrivacy()
                                    if (isExternalWriteBlocked()) return@ActionBarStrip
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    mutateController { inputController.restoreLastDeleted(inputBridge) }
                                    inputSnapshot = inputController.snapshot
                                },
                                onAiFixClick = { capture -> runAiFix(capture) },
                                onDictationPress = {
                                    syncControllerPrivacy()
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    pendingVoiceAgentId = null
                                    dictationCoordinator.onDictationButtonPressed(
                                        activeSettings,
                                        inputSnapshot.isPrivateField,
                                    )
                                },
                                onDictationLongPress = {
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    activePanel = if (activePanel == ActivePanel.DICTATION_PICKER) {
                                        ActivePanel.KEYBOARD
                                    } else {
                                        ActivePanel.DICTATION_PICKER
                                    }
                                },
                                onDictationHoldStart = {
                                    syncControllerPrivacy()
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    pendingVoiceAgentId = null
                                    dictationCoordinator.onDictationHoldStart(
                                        activeSettings,
                                        inputSnapshot.isPrivateField,
                                    )
                                },
                                onDictationHoldEnd = {
                                    syncControllerPrivacy()
                                    haptics.onGestureTick(activeSettings)
                                    dictationCoordinator.onDictationHoldEnd(
                                        activeSettings,
                                        inputSnapshot.isPrivateField,
                                    )
                                },
                                onBannerAction = { handleBannerAction(it) },
                                onDismissBanner = { dictationCoordinator.clearBanner() },
                                onDismissKeyboard = {
                                    haptics.onGestureTick(activeSettings)
                                    requestHideSelf(0)
                                },
                                onLookBackFixClick = { fix -> applyLookBackFixChip(fix) },
                                onInlineAgentTriggerClick = { match ->
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    runInlineAgentStream(
                                        agentId = match.agentId,
                                        agentName = match.displayName,
                                        prompt = match.prompt,
                                        label = "Inline @${match.agentId}",
                                        replaceTrigger = match.fullTriggerText,
                                    )
                                },
                                onInlineStreamInsert = { answer ->
                                    if (!isExternalWriteBlocked() && !inputSnapshot.isPrivateField) {
                                        haptics.onKeyPress(activeSettings, strong = false)
                                        inputBridge.commitText(answer, 1)
                                    }
                                    dismissInlineStream()
                                },
                                onInlineStreamReplace = { trigger, answer ->
                                    if (!isExternalWriteBlocked() && !inputSnapshot.isPrivateField) {
                                        haptics.onDoubleTick(activeSettings)
                                        val ok = mutateController {
                                            inputController.applyInlineAgentReplace(trigger, answer, inputBridge)
                                        }
                                        if (!ok) {
                                            inputBridge.commitText(answer, 1)
                                        }
                                        inputSnapshot = inputController.snapshot
                                        inlineAgentMatch = null
                                    }
                                    dismissInlineStream()
                                },
                                onInlineStreamDismiss = { dismissInlineStream() },
                                onAmbientClipAction = { clip, actionId ->
                                    haptics.onKeyPress(activeSettings, strong = true)
                                    val (prefix, label) = if (actionId == "summarize") {
                                        "Summarize this briefly in 1-2 crisp sentences, returning only the summary:\n\n" to "Clip Summary"
                                    } else {
                                        "Draft a short, natural reply to this copied message in my direct voice. Return only the reply:\n\n" to "Clip Reply"
                                    }
                                    val targetAgent = activeSettings.selectedAgentId.ifBlank { AgentDefaults.DEFAULT_AGENT_ID }
                                    val all = AgentDefaults.builtInAgents + CustomAgentCodec.parse(activeSettings.customAgentsJson)
                                    val displayName = all.firstOrNull { it.id == targetAgent }?.name ?: targetAgent
                                    runInlineAgentStream(
                                        agentId = targetAgent,
                                        agentName = displayName,
                                        prompt = prefix + clip.text,
                                        label = label,
                                        replaceTrigger = null,
                                    )
                                },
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
                                    syncControllerPrivacy()
                                    if (internalInputRequest == null && isExternalWriteBlocked()) {
                                        return@KeyboardSurface
                                    }
                                    if (internalInputRequest != null) {
                                        internalInputText += text
                                        internalInputRequest?.liveUpdate?.invoke(internalInputText)
                                    } else {
                                        pendingAiFix = null
                                        composingTapPoints.clear()
                                        pendingCleanTouchSamples.clear()
                                        inputSnapshot = mutateController {
                                            inputController.onPopupTextSelected(
                                                text = text,
                                                bridge = inputBridge,
                                                settings = activeSettings,
                                                onSentenceBoundary = { before -> maybeOfferAiFix(before) },
                                            )
                                        }
                                        refreshSuggestions()
                                    }
                                },
                                onShiftLongPress = {
                                    syncControllerPrivacy()
                                    val nextSnap = inputController.onShiftLongPress()
                                    if (nextSnap.shiftState == ShiftState.CAPS_LOCK) {
                                        haptics.onDoubleTick(activeSettings)
                                    }
                                    inputSnapshot = nextSnap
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
                                        if (isExternalWriteBlocked()) return@KeyboardSurface
                                        syncControllerPrivacy()
                                        composingTapPoints.clear()
                                        pendingCleanTouchSamples.clear()
                                        mutateController { inputController.onSpacebarCursorMove(delta, inputBridge) }
                                        inputSnapshot = inputController.snapshot
                                    }
                                },
                                onBackspaceRepeat = {
                                    syncControllerPrivacy()
                                    if (internalInputRequest == null && isExternalWriteBlocked()) {
                                        return@KeyboardSurface
                                    }
                                    if (internalInputRequest != null) {
                                        if (internalInputText.isNotEmpty()) {
                                            internalInputText = internalInputText.dropLast(1)
                                            internalInputRequest?.liveUpdate?.invoke(internalInputText)
                                        }
                                    } else {
                                        trimLastTapMeta()
                                        inputSnapshot = mutateController {
                                            inputController.onKeyPressed(
                                                key = KeySpec("backspace", "⌫", "", role = KeyRole.BACKSPACE),
                                                bridge = inputBridge,
                                                settings = activeSettings,
                                            )
                                        }
                                        refreshSuggestions()
                                    }
                                },
                                onBackspaceSwipeWord = {
                                    syncControllerPrivacy()
                                    if (internalInputRequest == null && isExternalWriteBlocked()) {
                                        return@KeyboardSurface
                                    }
                                    if (internalInputRequest != null) {
                                        internalInputText = internalInputText.trimEnd().substringBeforeLast(' ', "")
                                        internalInputRequest?.liveUpdate?.invoke(internalInputText)
                                    } else {
                                        composingTapPoints.clear()
                                        pendingCleanTouchSamples.clear()
                                        mutateController { inputController.deleteWordBackward(inputBridge, activeSettings) }
                                        inputSnapshot = inputController.snapshot
                                        refreshSuggestions()
                                    }
                                },
                                onSwipeFinished = { points, centers, fallbackKey ->
                                    swipePreviewGen++
                                    swipePreviewJob?.cancel()
                                    swipePreviewWord = null
                                    syncControllerPrivacy()
                                    val pkg = currentInputEditorInfo?.packageName.orEmpty()
                                    val iType = currentInputEditorInfo?.inputType ?: 0
                                    if (!SwipeCommitPolicy.canSchedule(dictationCoordinator.isExternalActive())) {
                                        SwipeDiagLog.record("drop=external_dictation pkg=$pkg it=0x${iType.toString(16)}")
                                        return@KeyboardSurface
                                    }
                                    val arrival = currentSwipeState(internalInputRequest)
                                    val previousJob = swipeJob
                                    val previousOutcome = swipeOutcome
                                    val queuedBehindPrevious = previousJob?.isActive == true
                                    val outcome = CompletableDeferred<SwipeTransactionResult>()
                                    swipeOutcome = outcome
                                    swipeJob = serviceScope.launch(Dispatchers.Default) {
                                        var result = SwipeTransactionResult(
                                            wrote = false,
                                            arrival = arrival,
                                            state = null,
                                        )
                                        try {
                                            // Chain every gesture in lift-off order, including fallback after a
                                            // transient null snapshot. Only rebase gestures genuinely queued behind
                                            // an in-flight predecessor.
                                            previousJob?.join()
                                            val previousResult = previousOutcome?.await()
                                            val context = withContext(Dispatchers.Main) {
                                                captureSwipeContext(
                                                    arrival = arrival,
                                                    previousResult = previousResult,
                                                    queuedBehindPrevious = queuedBehindPrevious,
                                                    allowFallback = fallbackKey != null,
                                                )
                                            } ?: run {
                                                SwipeDiagLog.record(
                                                    "drop=capture_null pkg=$pkg it=0x${iType.toString(16)} pts=${points.size} queued=$queuedBehindPrevious prevWrote=${previousResult?.wrote} complete=${arrival.editorSnapshot?.isComplete} ctx=${arrival.editorSnapshot?.isContextVerified}",
                                                )
                                                return@launch
                                            }

                                            val t0 = System.nanoTime()
                                            val neuralCandidates = neuralSwipeEngine.decode(
                                                rawPoints = points,
                                                keyCenters = centers,
                                                dictionary = predictionEngine,
                                                contextWords = context.contextWords,
                                            )
                                            val usedNeural = !neuralCandidates.isNullOrEmpty()
                                            val candidates = neuralCandidates?.takeIf { it.isNotEmpty() } ?: SwipeDecoder.decode(
                                                rawPoints = points,
                                                keyCenters = centers,
                                                dictionary = predictionEngine,
                                                previousWord = context.previousWord,
                                            )
                                            val ms = (System.nanoTime() - t0) / 1_000_000L
                                            val eng = if (usedNeural) "neural" else "shark2"
                                            result = withContext(Dispatchers.Main) {
                                                val best = candidates.firstOrNull()
                                                if (best == null) {
                                                    SwipeDiagLog.record("decode_empty eng=$eng pkg=$pkg it=0x${iType.toString(16)} pts=${points.size} ms=$ms -> fallback")
                                                    commitSwipeFallback(context, fallbackKey)
                                                } else {
                                                    val res = commitDecodedSwipe(context, candidates, best)
                                                    SwipeDiagLog.record(
                                                        "commit eng=$eng pkg=$pkg it=0x${iType.toString(16)} wrote=${res.wrote} verified=${context.captureVerified} pts=${points.size} cands=${candidates.size} ms=$ms",
                                                    )
                                                    res
                                                }
                                            }
                                        } finally {
                                            outcome.complete(result)
                                        }
                                    }
                                },
                                onSwipePreview = { points, centers ->
                                    if (swipePreviewJob?.isActive == true) return@KeyboardSurface
                                    val pGen = ++swipePreviewGen
                                    val prev = if (inputSnapshot.isPrivateField || settings.incognitoMode) null else lastPreviousWord
                                    swipePreviewJob = serviceScope.launch(Dispatchers.Default) {
                                        val word = if (neuralSwipeEngine.isReady) {
                                            neuralSwipeEngine.preview(
                                                rawPoints = points,
                                                keyCenters = centers,
                                                dictionary = predictionEngine,
                                            )
                                        } else {
                                            SwipeDecoder.preview(
                                                rawPoints = points,
                                                keyCenters = centers,
                                                dictionary = predictionEngine,
                                                previousWord = prev,
                                            )
                                        }
                                        withContext(Dispatchers.Main.immediate) {
                                            if (pGen == swipePreviewGen) {
                                                swipePreviewWord = word
                                            }
                                        }
                                    }
                                },
                                onKeyGeometryChanged = { geom -> keyGeometry = geom },
                                smartKeyHitBoostCheck = smartKeyBoost,
                                smartKeyHitScore = smartKeyScore,
                                isCoverScreen = isCoverScreen,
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
                                onKeyTouchDownSound = { role -> haptics.onKeySound(activeSettings, role) },
                                onGestureTickHaptic = { haptics.onGestureTick(activeSettings) },
                            )
                        } else {
                            PanelGlide(activePanel, panelHeightDp = lockedPanelHeightDp) { when (activePanel) {
                                ActivePanel.MORE_TOOLS -> MoreToolsPanel(
                                    palette = activePalette,
                                    incognitoOn = activeSettings.incognitoMode,
                                    onSelectPanel = { activePanel = it },
                                    onToggleIncognito = {
                                        val updatedIncognito = !settings.incognitoMode
                                        // Atomic before the async DataStore write: no entry point can
                                        // observe the new snapshot with the old incognito setting.
                                        settings = settings.copy(incognitoMode = updatedIncognito)
                                        serviceScope.launch {
                                            prefsStore.set(PrefKeys.INCOGNITO_MODE, updatedIncognito)
                                        }
                                        syncControllerPrivacy()
                                        invalidateInputWork()
                                        refreshSuggestions()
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
                                        if (isExternalWriteBlocked()) return@AgentHubPanel
                                        inputBridge.commitText(ans, 1)
                                        activePanel = ActivePanel.KEYBOARD
                                    },
                                    onReplaceDraft = { delCodePoints, ans ->
                                        if (isExternalWriteBlocked()) return@AgentHubPanel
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
                                        syncControllerPrivacy()
                                        pendingVoiceAgentId = agentId
                                        val voiceSettings = activeSettings.copy(
                                            dictationBackend = if (activeSettings.pcDictationToken.isNotBlank()) {
                                                DictationBackendType.PC_BRIDGE
                                            } else {
                                                DictationBackendType.ANDROID_SPEECH
                                            }
                                        )
                                        dictationCoordinator.onDictationButtonPressed(
                                            voiceSettings,
                                            inputSnapshot.isPrivateField,
                                        )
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
                                            if (isExternalWriteBlocked()) return@EmojiPickerPanel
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
                                            if (isExternalWriteBlocked()) return@EmojiPickerPanel
                                            haptics.onKeyPress(activeSettings, strong = false)
                                            inputBridge.deleteSurroundingTextInCodePoints(1, 0)
                                        },
                                    )
                                }

                                ActivePanel.CLIPBOARD -> ClipboardPanel(
                                    palette = activePalette,
                                    store = clipboardStore,
                                    onPaste = { text ->
                                        if (isExternalWriteBlocked()) return@ClipboardPanel
                                        haptics.onKeyPress(activeSettings, strong = false)
                                        inputBridge.commitText(text, 1)
                                        activePanel = ActivePanel.KEYBOARD
                                    },
                                    pcStatus = pcClipStatus,
                                    onPasteFromPc = if (pcPaired && !snap.isSensitiveField) { { pasteFromPc() } } else null,
                                    onSendToPc = if (pcPaired) { { text -> sendToPc(text) } } else null,
                                )

                                ActivePanel.TEXT_EDIT -> TextEditPanel(
                                    palette = activePalette,
                                    onMoveCursor = { delta ->
                                        if (isExternalWriteBlocked()) return@TextEditPanel
                                        haptics.onGestureTick(activeSettings)
                                        inputBridge.moveCursorBy(delta)
                                    },
                                    onSelectAll = {
                                        if (!isExternalWriteBlocked()) inputBridge.selectAll()
                                    },
                                    onCut = {
                                        if (!isExternalWriteBlocked()) inputBridge.performCut()
                                    },
                                    onCopy = { inputBridge.performCopy() },
                                    onPaste = {
                                        if (!isExternalWriteBlocked()) inputBridge.performPaste()
                                    },
                                    onUndo = {
                                        if (!isExternalWriteBlocked()) {
                                            mutateController { inputController.performUndo(inputBridge) }
                                        }
                                    },
                                    onRedo = {
                                        if (!isExternalWriteBlocked()) {
                                            mutateController { inputController.performRedo(inputBridge) }
                                        }
                                    },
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
                                    onToggleCoverProfile = { auto ->
                                        serviceScope.launch { prefsStore.set(PrefKeys.AUTO_COVER_SCREEN_PROFILE, auto) }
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
                            } }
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

    private fun handleKeyboardKeyPress(
        key: KeySpec,
        tapMeta: KeyTapMeta? = null,
        fromSwipeFallback: Boolean = false,
    ) = inputBridge.keyPress { applyKeyPress(key, tapMeta, fromSwipeFallback) }

    private fun applyKeyPress(key: KeySpec, tapMeta: KeyTapMeta?, fromSwipeFallback: Boolean) {
        syncControllerPrivacy()
        // Real key input invalidates older swipes; a failed swipe's own fallback stays in the queue.
        if (!fromSwipeFallback) swipeGeneration++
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

        // Wispr is the sole writer until the user explicitly dismisses its ownership banner.
        if (dictationCoordinator.isExternalActive()) return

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
                val effectiveAutoCorrect = when {
                    isCommitKey && inputSnapshot.composingWord.isNotEmpty() &&
                        latestSuggestedWord != inputSnapshot.composingWord ->
                        computeSuggestionsSync(inputSnapshot.composingWord)
                    isCommitKey && inputSnapshot.composingWord.isEmpty() &&
                        key.role == KeyRole.SPACE &&
                        !inputSnapshot.isPrivateField && settings.autoCorrect -> {
                        // Fallback for editors (Facebook, Discord, React Native, WebViews) that strip
                        // composing spans mid-word: resolve the trailing word directly before Space!
                        val before = inputBridge.getTextBeforeCursor(40)
                        val tailWord = extractTrailingNonSpaceWord(before)
                        if (tailWord.isNotEmpty()) computeSuggestionsSync(tailWord) else null
                    }
                    else -> currentAutoCorrect
                }

                val applyKey = {
                    inputController.onKeyPressed(
                    key = key,
                    bridge = inputBridge,
                    settings = settings,
                    autoCorrectCandidate = effectiveAutoCorrect,
                    expansionLookup = { word ->
                        expansionsCache[word]
                            ?: expansionsCache[word.lowercase()]
                            ?: pcReplacementRules[word]
                            ?: pcReplacementRules[word.lowercase()]
                    },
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
                            if (!inputSnapshot.isPrivateField && !settings.incognitoMode && undo.originalText.isNotBlank()) {
                                predictionEngine.confirmUserWord(undo.originalText)
                                scheduleLearnedSave()
                            }
                        }
                        composingTapPoints.clear()
                        pendingCleanTouchSamples.clear()
                        scheduleStatsSave()
                    },
                    )
                }
                // Enter can hand focus to another field, so it must not hold a batch open.
                val prevShift = inputSnapshot.shiftState
                inputSnapshot = mutateController {
                    if (key.role == KeyRole.ENTER) applyKey() else inputBridge.batchEdit(applyKey)
                }
                if (key.role == KeyRole.SHIFT && prevShift != ShiftState.CAPS_LOCK &&
                    inputSnapshot.shiftState == ShiftState.CAPS_LOCK
                ) {
                    haptics.onDoubleTick(settings)
                }
                if (key.role == KeyRole.LETTER || key.role == KeyRole.BACKSPACE || key.role == KeyRole.ENTER) {
                    pendingLookBackFix = null
                }
                if (inputSnapshot.composingWord.isEmpty()) {
                    composingTapPoints.clear()
                    pendingCleanTouchSamples.clear()
                }
                refreshSuggestions(scheduleJudgeAfter = true)
                refreshInlineAgentDetector()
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

        invalidateInputWork()
        dictationCoordinator.onFieldChanged()
        lastCommittedVoiceText = null
        pendingVoiceAgentId = null
        refreshTheme()
        activePanel = ActivePanel.KEYBOARD
        internalInputRequest = null
        pendingAiFix = null
        pendingLookBackFix = null
        inlineAgentMatch = null
        dismissInlineStream()
        inlineAutofillViews.clear()
        refreshScreenMetrics(resources.configuration)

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
        pcClipStatus = null
        checkPcConnection()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        invalidateInputWork()
        dictationCoordinator.onFieldChanged()
        lastCommittedVoiceText = null
        pendingVoiceAgentId = null
        internalInputRequest = null
        // Keyboard hide = a natural flush point for learned touch data, vocabulary & stats
        serviceScope.launch {
            prefsStore.set(PrefKeys.TYPING_STATS_JSON, typingStats.serialize())
            prefsStore.set(PrefKeys.TOUCH_MODEL_JSON, touchModel.serialize())
            prefsStore.set(PrefKeys.LEARNED_MODEL_JSON, predictionEngine.serializeLearned())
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
        if (controllerMutationDepth > 0) {
            selectionValidationPending = true
            return
        }
        validateSuggestionsFreshness()
        // Fresh editor snapshots invalidate stale swipes at capture/commit. Selection callbacks must
        // not cancel next-word suggestions or queued gestures after Cornerstone's own typing commits.
        // However, if the user taps anywhere away from the end of an active composing span (e.g.
        // tapping mid-text and then tapping back to the end), Android keeps candidatesStart/End
        // alive until finishComposingText() is called — failing to finish it yanks the cursor back
        // to the old mid-text span on the very next keystroke!
        val cursorLeftComposingEnd = candidatesStart == -1 || candidatesEnd == -1 ||
            newSelStart != newSelEnd ||
            newSelStart != candidatesEnd ||
            newSelEnd != candidatesEnd
        if (inputSnapshot.composingWord.isNotEmpty() && cursorLeftComposingEnd) {
            invalidateSuggestionWork()
            syncControllerPrivacy()
            composingTapPoints.clear()
            pendingCleanTouchSamples.clear()
            inputSnapshot = mutateController {
                inputController.onCursorOrSelectionChanged(inputBridge, settings)
            }
            val before = inputBridge.getTextBeforeCursor(80)
            lastPreviousWord = extractPreviousWord(before)
            lastPrevPrevWord = extractSecondToLastWord(before)
            refreshSuggestions()
        } else if (candidatesStart >= 0 && candidatesEnd >= 0 &&
            (newSelStart != candidatesEnd || newSelEnd != candidatesEnd)
        ) {
            // Clear any orphaned composing span in the editor if the user moved the cursor off it.
            inputBridge.finishComposingText()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshScreenMetrics(newConfig)
        refreshTheme()
    }

    private fun refreshScreenMetrics(config: Configuration) {
        if (config.screenWidthDp > 0) screenWidthDp = config.screenWidthDp
        if (config.screenHeightDp > 0) screenHeightDp = config.screenHeightDp
    }

    override fun onDestroy() {
        if (::neuralSwipeEngine.isInitialized) neuralSwipeEngine.close()
        haptics.close()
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
        predictionEngine.recordCommittedWord(
            word,
            lastPreviousWord,
            inputSnapshot.isPrivateField || settings.incognitoMode,
        )
        if (!inputSnapshot.isPrivateField && !settings.incognitoMode) {
            scheduleLearnedSave()
        }
        lastPrevPrevWord = lastPreviousWord
        lastPreviousWord = word
        lastWordUserLocked = userLocked
        inputController.recordUndoPoint(inputBridge)
        if (!wasAutoCorrected && !userLocked && !inputSnapshot.isPrivateField && !settings.incognitoMode) {
            scheduleLookBackCheck(previousWord = lastPrevPrevWord, committedWord = word)
        } else {
            pendingLookBackFix = null
        }
    }

    private fun scheduleLookBackCheck(previousWord: String?, committedWord: String) {
        lookBackJob?.cancel()
        val fieldGen = inputGeneration
        lookBackJob = serviceScope.launch(Dispatchers.Default) {
            val suggestion = predictionEngine.findLookBackSuggestion(previousWord, committedWord)
            withContext(Dispatchers.Main.immediate) {
                if (fieldGen != inputGeneration || inputSnapshot.isPrivateField || inputSnapshot.composingWord.isNotEmpty()) {
                    return@withContext
                }
                pendingLookBackFix = if (!suggestion.isNullOrBlank()) {
                    LookBackFixUi(wrongWord = committedWord, suggestedWord = suggestion, trailingSep = " ")
                } else {
                    null
                }
            }
        }
    }

    private fun applyLookBackFixChip(fix: LookBackFixUi) {
        syncControllerPrivacy()
        if (isExternalWriteBlocked() || inputSnapshot.isPrivateField) {
            pendingLookBackFix = null
            return
        }
        haptics.onKeyPress(settings, strong = true)
        pendingLookBackFix = null
        val applied = mutateController {
            inputController.applyLookBackFix(
                wrongWord = fix.wrongWord,
                replacementWord = fix.suggestedWord,
                trailingSep = fix.trailingSep,
                bridge = inputBridge,
                settings = settings,
                onWordCommitted = { corrected ->
                    predictionEngine.recordCommittedWord(corrected, lastPrevPrevWord, isPrivate = false)
                    lastPreviousWord = corrected
                    lastWordUserLocked = true
                },
            )
        }
        if (applied) {
            inputSnapshot = inputController.snapshot
            typingStats.recordSuggestionPick()
            scheduleStatsSave()
            refreshSuggestions()
        }
    }

    private fun refreshInlineAgentDetector() {
        if (inputSnapshot.isPrivateField || settings.incognitoMode || !pcPaired || internalInputRequest != null) {
            inlineAgentMatch = null
            return
        }
        val before = inputBridge.getTextBeforeCursor(340)
        val customAgents = CustomAgentCodec.parse(settings.customAgentsJson)
        inlineAgentMatch = InlineAgentDetector.detect(
            beforeCursor = before,
            isPrivateField = inputSnapshot.isPrivateField || settings.incognitoMode,
            customAgents = customAgents,
        )
    }

    private fun dismissInlineStream() {
        inlineAgentJob?.cancel()
        inlineAgentJob = null
        inlineAgentStream = null
    }

    private fun runInlineAgentStream(
        agentId: String,
        agentName: String,
        prompt: String,
        label: String,
        replaceTrigger: String?,
    ) {
        syncControllerPrivacy()
        if (inputSnapshot.isPrivateField || settings.incognitoMode || prompt.isBlank()) return
        val current = settings
        val allAgents = AgentDefaults.builtInAgents + CustomAgentCodec.parse(current.customAgentsJson)
        val profile = allAgents.firstOrNull { it.id == agentId }
        val targetUrl = profile?.customEndpoint.orEmpty().ifBlank { current.agentHubEndpoint }
        if (targetUrl.isBlank() && current.agentHubHosts.isEmpty()) return

        inlineAgentJob?.cancel()
        inlineAgentMatch = null
        inlineAgentStream = InlineAgentStreamUi(
            agentId = agentId,
            agentName = agentName,
            streaming = true,
            text = "",
            replaceTrigger = replaceTrigger,
        )
        threadStore.append(agentId, AgentTurn(fromUser = true, text = prompt, label = label))

        val fieldGen = inputGeneration
        inlineAgentJob = serviceScope.launch {
            val composed = buildString {
                val sysPrompt = profile?.systemPrompt?.trim()
                if (!sysPrompt.isNullOrEmpty()) {
                    appendLine(sysPrompt)
                    appendLine()
                }
                append(prompt)
            }
            val result = withContext(Dispatchers.IO) {
                AgentHubClient.streamPrompt(
                    composedText = composed,
                    agentId = agentId,
                    targetEndpoint = targetUrl,
                    hubEndpoint = current.agentHubEndpoint,
                    hubBearerToken = current.agentHubToken,
                    knownHubEndpoints = current.agentHubHosts,
                    onDelta = { partial ->
                        serviceScope.launch(Dispatchers.Main.immediate) {
                            if (fieldGen == inputGeneration && inlineAgentStream != null) {
                                inlineAgentStream = inlineAgentStream?.copy(text = partial)
                            }
                        }
                    },
                )
            }
            if (fieldGen != inputGeneration) return@launch
            when (result) {
                is AgentCallResult.Success -> {
                    pcOnline = true
                    threadStore.append(agentId, AgentTurn(fromUser = false, text = result.answer, label = label))
                    inlineAgentStream = InlineAgentStreamUi(
                        agentId = agentId,
                        agentName = agentName,
                        streaming = false,
                        text = result.answer,
                        replaceTrigger = replaceTrigger,
                    )
                }
                else -> {
                    val err = AgentHubClient.humanErrorMessage(result, agentName)
                    threadStore.append(agentId, AgentTurn(fromUser = false, text = err, label = label, isError = true))
                    inlineAgentStream = InlineAgentStreamUi(
                        agentId = agentId,
                        agentName = agentName,
                        streaming = false,
                        text = err,
                        replaceTrigger = null,
                        isError = true,
                    )
                }
            }
        }
    }

    /** Learn a corrected swipe against the word before the original guess, never guess -> correction. */
    private fun onSwipeAlternativeCommitted(word: String) {
        if (!inputSnapshot.isPrivateField && !settings.incognitoMode) {
            predictionEngine.recordCommittedWord(word, lastPrevPrevWord, isPrivate = false)
        }
        lastPreviousWord = word
        lastWordUserLocked = true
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

    private fun scheduleLearnedSave() {
        if (learnedSaveJob?.isActive == true) return
        learnedSaveJob = serviceScope.launch {
            delay(10_000L)
            prefsStore.set(PrefKeys.LEARNED_MODEL_JSON, predictionEngine.serializeLearned())
        }
    }

    private fun currentLmKey(
        composing: String,
        previousWord: String? = lastPreviousWord,
    ): String = "$inputGeneration|${previousWord?.trim()?.lowercase().orEmpty()}|${composing.lowercase()}"

    private fun clearLmResult() {
        lmCorrectedWord = null
        lmCorrectedFor = null
        lmResultKey = null
    }

    /** Invalidate every asynchronous result when the field or privacy context changes. */
    private fun invalidateInputWork() {
        inputGeneration++
        swipeGeneration++
        swipePreviewGen++
        swipePreviewJob?.cancel()
        swipePreviewWord = null
        lookBackJob?.cancel()
        pendingLookBackFix = null
        inlineAgentMatch = null
        invalidateSuggestionWork()
    }

    private fun suggestionsOwnerMatches(
        expectedAnchor: SuggestionAnchor?,
        expectedGeneration: Long,
        expectedFieldGeneration: Long,
        expectedPrivate: Boolean,
        beforeWrite: Boolean = false,
    ): Boolean {
        if (expectedPrivate || inputSnapshot.isPrivateField || settings.incognitoMode ||
            expectedFieldGeneration != inputGeneration || isExternalWriteBlocked() ||
            expectedGeneration != dictationCoordinator.externalGeneration
        ) {
            return false
        }
        if (internalInputRequest != null) return true
        val anchor = expectedAnchor ?: return false
        if (currentInputConnection == null) return false
        val composing = inputSnapshot.composingWord
        return if (beforeWrite) {
            anchor.canApply(composing, !inputBridge.getSelectedText().isNullOrEmpty(), inputBridge::getTextBeforeCursor)
        } else {
            anchor.stillFresh(composing, inputBridge::getTextBeforeCursor)
        }
    }

    private fun validateSuggestionsFreshness() {
        if (suggestions.isEmpty() && currentAutoCorrect == null && suggestJob?.isActive != true) return
        if (!suggestionsOwnerMatches(
                suggestionsAnchor,
                suggestionsExternalGeneration,
                suggestionsFieldGeneration,
                suggestionsPrivate,
            )
        ) {
            invalidateSuggestionWork()
        }
    }

    /** Clear suggestion work without invalidating the next gesture in an ordered swipe chain. */
    private fun invalidateSuggestionWork() {
        suggestionsAnchor = null
        suggestionsExternalGeneration = -1L
        suggestionsFieldGeneration = -1L
        suggestionsPrivate = true
        suggestGen++
        suggestJob?.cancel()
        lmGeneration++
        lmJob?.cancel()
        clearLmResult()
        latestSuggestedWord = null
        currentAutoCorrect = null
        suggestions = emptyList()
    }

    /** Fast synchronous fallback used only when a commit key arrives ahead of async suggest. */
    private fun computeSuggestionsSync(composing: String): String? {
        if (!settings.showSuggestions || inputSnapshot.isPrivateField || composing.isEmpty()) {
            suggestionsAnchor = null
            suggestionsExternalGeneration = -1L
            suggestionsFieldGeneration = -1L
            suggestionsPrivate = true
            suggestGen++
            suggestJob?.cancel()
            latestSuggestedWord = null
            currentAutoCorrect = null
            suggestions = emptyList()
            return null
        }
        val gen = ++suggestGen
        val fieldGeneration = inputGeneration
        suggestJob?.cancel()
        val ownerAnchor = if (internalInputRequest == null) {
            SuggestionAnchor.capture(composing, inputBridge::getTextBeforeCursor)
        } else {
            null
        }
        val ownerGeneration = dictationCoordinator.externalGeneration
        val ownerPrivate = inputSnapshot.isPrivateField || settings.incognitoMode
        suggestionsAnchor = ownerAnchor
        suggestionsExternalGeneration = ownerGeneration
        suggestionsFieldGeneration = fieldGeneration
        suggestionsPrivate = ownerPrivate
        if (internalInputRequest == null &&
            (currentInputConnection == null || isExternalWriteBlocked())
        ) {
            suggestions = emptyList()
            currentAutoCorrect = null
            latestSuggestedWord = null
            return null
        }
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
        if (gen != suggestGen || fieldGeneration != inputGeneration) return null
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
        val result = LmCorrectionOverlay.apply(
            composing = composing,
            baseItems = baseItems,
            baseAutoCorrect = baseAutoCorrect,
            lmWord = lmCorrectedWord.takeIf { lmResultKey == currentLmKey(composing) },
            lmFor = lmCorrectedFor,
            autoCorrectEnabled = settings.autoCorrect,
        )
        return result.items to result.autoCorrectWord
    }

    /**
     * Non-blocking suggestion computation off the main thread (Dispatchers.Default) with a
     * generation counter so rapid typing never stalls the UI frame.
     */
    private fun refreshSuggestions(scheduleJudgeAfter: Boolean = false) {
        val gen = ++suggestGen
        suggestJob?.cancel()
        val composing = inputSnapshot.composingWord
        val prevWord = lastPreviousWord
        val requestKey = currentLmKey(composing, prevWord)
        if (lmResultKey != null && lmResultKey != requestKey) clearLmResult()

        if (!settings.showSuggestions || inputSnapshot.isPrivateField) {
            suggestionsAnchor = null
            suggestionsExternalGeneration = -1L
            suggestionsFieldGeneration = -1L
            suggestionsPrivate = true
            lmGeneration++
            lmJob?.cancel()
            clearLmResult()
            suggestions = emptyList()
            currentAutoCorrect = null
            latestSuggestedWord = null
            return
        }
        val fieldGeneration = inputGeneration
        val autoCorrectEnabled = settings.autoCorrect
        val tapSnapshot = if (composingTapPoints.size == composing.length) composingTapPoints.toList() else emptyList()
        val geomSnapshot = keyGeometry
        val ownerAnchor = if (internalInputRequest == null) {
            SuggestionAnchor.capture(composing, inputBridge::getTextBeforeCursor)
        } else {
            null
        }
        val ownerGeneration = dictationCoordinator.externalGeneration
        val ownerPrivate = inputSnapshot.isPrivateField || settings.incognitoMode
        suggestionsAnchor = ownerAnchor
        suggestionsExternalGeneration = ownerGeneration
        suggestionsFieldGeneration = fieldGeneration
        suggestionsPrivate = ownerPrivate
        if (internalInputRequest == null &&
            (currentInputConnection == null || isExternalWriteBlocked())
        ) {
            lmGeneration++
            lmJob?.cancel()
            clearLmResult()
            suggestions = emptyList()
            currentAutoCorrect = null
            latestSuggestedWord = null
            return
        }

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
                if (gen != suggestGen || fieldGeneration != inputGeneration ||
                    inputSnapshot.composingWord != composing || lastPreviousWord != prevWord ||
                    !suggestionsOwnerMatches(ownerAnchor, ownerGeneration, fieldGeneration, ownerPrivate)
                ) return@withContext
                val (items, autoCorrect) = applyLmOverlay(composing, result.items, result.autoCorrectWord)
                suggestions = items
                currentAutoCorrect = autoCorrect
                latestSuggestedWord = composing
                if (scheduleJudgeAfter) scheduleLmJudge()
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
        val generation = ++lmGeneration
        if (!settings.onDeviceLmEnabled) {
            clearLmResult()
            return
        }
        val composing = inputSnapshot.composingWord
        if (composing.length < 2 || inputSnapshot.isPrivateField || !settings.showSuggestions) {
            clearLmResult()
            return
        }
        val lower = composing.lowercase()
        val previousSnapshot = lastPreviousWord
        val fieldGeneration = inputGeneration
        val requestKey = currentLmKey(composing, previousSnapshot)
        // Already judged this exact word in this exact field/context.
        if (lmResultKey == requestKey && lmCorrectedWord != null) return
        // Common exact word with nothing to fix: no reason to burn battery.
        val topWord = suggestions.firstOrNull()?.word?.lowercase()
        if (currentAutoCorrect == null && topWord == lower) {
            clearLmResult()
            return
        }
        if (!LmAutocorrect.isModelAvailable(this)) {
            clearLmResult()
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
            if (generation != lmGeneration || fieldGeneration != inputGeneration) return@launch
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
            if (generation != lmGeneration || fieldGeneration != inputGeneration ||
                requestKey != currentLmKey(inputSnapshot.composingWord, lastPreviousWord) ||
                inputSnapshot.composingWord != wordSnapshot
            ) return@launch
            typingStats.recordLmRun(System.nanoTime() - started)
            scheduleStatsSave()
            if (picked == null) return@launch
            lmCorrectedWord = picked
            lmCorrectedFor = wordSnapshot.lowercase()
            lmResultKey = requestKey
            typingStats.recordLmVerdict(veto = picked == wordSnapshot.lowercase())
            scheduleStatsSave()
            refreshSuggestions()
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
        if (aiFixBusy || inputSnapshot.isPrivateField || dictationCoordinator.isExternalActive()) return
        val owner = currentEditorWriteOwner()
        if (!canWriteAsync(owner)) return
        aiFixBusy = true
        serviceScope.launch {
            try {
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

                if (!settings.aiFixEnabled || candidate.isNullOrBlank() || !canWriteAsync(owner)) {
                    return@launch
                }
                when (val verdict = AiFixEngine.validateFix(capture.sentence, candidate)) {
                    is AiFixEngine.GuardVerdict.Accepted -> {
                        val nowBefore = inputBridge.getTextBeforeCursor(
                            capture.sentence.length + capture.trailingWhitespace.length + 12
                        )
                        if (!AiFixEngine.isSafeToReplace(nowBefore, capture)) return@launch
                        val preDelete = currentEditorWriteOwner()
                        val beforeSnapshot = preDelete.editorSnapshot
                        val deletedCodeUnits = (capture.sentence + capture.trailingWhitespace).length
                        if (!EditorWriteOwnership.canWrite(owner, preDelete) || beforeSnapshot == null ||
                            deletedCodeUnits > beforeSnapshot.textBefore.length || !canWriteAsync(preDelete)
                        ) {
                            return@launch
                        }

                        inputBridge.deleteSurroundingTextInCodePoints(capture.deleteCodePoints, 0)
                        val postDelete = currentEditorWriteOwner()
                        if (!EditorWriteOwnership.sameContext(preDelete, postDelete) ||
                            !EditorWriteDelta.expectedDeletion(
                                beforeSnapshot,
                                postDelete.editorSnapshot,
                                deletedCodeUnits,
                            ) || !canWriteAsync(postDelete)
                        ) {
                            return@launch
                        }

                        val inserted = verdict.corrected + capture.trailingWhitespace
                        inputBridge.commitText(inserted, 1)
                        val postCommit = currentEditorWriteOwner()
                        if (!EditorWriteOwnership.sameContext(postDelete, postCommit) ||
                            !EditorWriteDelta.expectedInsertion(
                                postDelete.editorSnapshot,
                                postCommit.editorSnapshot,
                                inserted,
                            )
                        ) {
                            android.util.Log.w("CornerstoneAiFix", "Post-write delta could not be verified")
                        }
                    }
                    is AiFixEngine.GuardVerdict.Rejected -> {
                        // Silently keep user's exact text when guard rejects a paraphrase/negation/number drift.
                    }
                }
            } finally {
                aiFixBusy = false
                if (pendingAiFix == capture) pendingAiFix = null
            }
        }
    }

    private fun handleVoiceIntent(intent: VoiceIntent) {
        syncControllerPrivacy()
        if (inputSnapshot.isPrivateField || dictationCoordinator.isExternalActive()) return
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
        syncControllerPrivacy()
        if (inputSnapshot.isPrivateField || prompt.isBlank() || dictationCoordinator.isExternalActive()) return
        val owner = currentEditorWriteOwner()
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
                    val preWrite = currentEditorWriteOwner()
                    if (res.answer.isNotEmpty() &&
                        EditorWriteOwnership.canWrite(owner, preWrite) && canWriteAsync(preWrite)
                    ) {
                        inputBridge.commitText(res.answer, 1)
                        val postWrite = currentEditorWriteOwner()
                        if (!EditorWriteOwnership.sameContext(preWrite, postWrite) ||
                            !EditorWriteDelta.expectedInsertion(
                                preWrite.editorSnapshot,
                                postWrite.editorSnapshot,
                                res.answer,
                            )
                        ) {
                            android.util.Log.w("CornerstoneAgent", "Voice answer post-write delta could not be verified")
                        }
                    }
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
        syncControllerPrivacy()
        if (inputSnapshot.isSensitiveField || dictationCoordinator.isExternalActive()) return
        val editorInfo = currentInputEditorInfo ?: return
        val ic = currentInputConnection ?: return
        val owner = currentEditorWriteOwner()
        val mimes = EditorInfoCompat.getContentMimeTypes(editorInfo)
        val acceptsGif = mimes.any { it.equals("image/gif", ignoreCase = true) || it == "image/*" }
        serviceScope.launch {
            fun commitUrl() {
                val preWrite = currentEditorWriteOwner()
                if (!EditorWriteOwnership.canWrite(owner, preWrite) || !canWriteAsync(preWrite)) return
                inputBridge.commitText(gif.mediaUrl, 1)
                activePanel = ActivePanel.KEYBOARD
                val postWrite = currentEditorWriteOwner()
                if (!EditorWriteOwnership.sameContext(preWrite, postWrite) ||
                    !EditorWriteDelta.expectedInsertion(
                        preWrite.editorSnapshot,
                        postWrite.editorSnapshot,
                        gif.mediaUrl,
                    )
                ) {
                    android.util.Log.w("CornerstoneGif", "URL fallback post-write delta could not be verified")
                }
            }

            if (!acceptsGif) {
                commitUrl()
                return@launch
            }
            val file = withContext(Dispatchers.IO) { GifClient.downloadGifToCache(this@CornerstoneImeService, gif) }
            if (file == null) {
                commitUrl()
                return@launch
            }
            val uri = FileProvider.getUriForFile(this@CornerstoneImeService, "$packageName.fileprovider", file)
            val info = InputContentInfoCompat(uri, ClipDescription(gif.title.ifBlank { "GIF" }, arrayOf("image/gif")), null)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
            } else {
                0
            }
            val preWrite = currentEditorWriteOwner()
            if (!EditorWriteOwnership.canWrite(owner, preWrite) || !canWriteAsync(preWrite)) return@launch
            if (InputConnectionCompat.commitContent(ic, editorInfo, info, flags, null)) {
                activePanel = ActivePanel.KEYBOARD
            }
        }
    }

    private fun handleBannerAction(action: BannerAction) {
        syncControllerPrivacy()
        dictationCoordinator.clearBanner()
        when (action) {
            BannerAction.OPEN_ACCESSIBILITY_SETTINGS -> WisprFlowBridge.openAccessibilitySettings(this)
            BannerAction.OPEN_WISPR_APP -> WisprFlowBridge.openWisprApp(this)
            BannerAction.OPEN_DICTATION_SETTINGS -> openSettingsActivity()
            BannerAction.USE_ANDROID_VOICE -> dictationCoordinator.startFallback(
                DictationBackendType.ANDROID_SPEECH,
                settings,
                inputSnapshot.isPrivateField,
            )
            BannerAction.USE_PC_DICTATION -> dictationCoordinator.startFallback(
                DictationBackendType.PC_BRIDGE,
                settings,
                inputSnapshot.isPrivateField,
            )
            BannerAction.NONE -> Unit
        }
    }

    private val pcPaired: Boolean
        get() = settings.agentHubToken.isNotBlank() &&
            (settings.agentHubEndpoint.isNotBlank() || settings.agentHubHosts.isNotEmpty())

    /** Refresh the "PC connected" dot at most once a minute, when the keyboard opens. */
    private fun checkPcConnection() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!pcPaired || (lastPcCheckMs != 0L && now - lastPcCheckMs < 60_000L)) return
        lastPcCheckMs = now
        val current = settings
        serviceScope.launch {
            pcOnline = withContext(Dispatchers.IO) {
                AgentHubClient.isHubReachable(current.agentHubHosts, current.agentHubEndpoint)
            }
        }
    }

    private fun pasteFromPc() {
        syncControllerPrivacy()
        if (inputSnapshot.isSensitiveField) {
            pcClipStatus = "Blocked in password fields."
            return
        }
        if (isExternalWriteBlocked()) {
            pcClipStatus = "Tap Type on the Wispr banner first."
            return
        }
        val current = settings
        val owner = currentEditorWriteOwner()
        haptics.onKeyPress(current)
        pcClipStatus = "Getting it from your PC\u2026"
        serviceScope.launch {
            val res = withContext(Dispatchers.IO) {
                AgentHubClient.fetchPcClipboard(current.agentHubEndpoint, current.agentHubToken, current.agentHubHosts)
            }
            pcOnline = res is AgentCallResult.Success || res is AgentCallResult.HttpError
            pcClipStatus = when {
                res is AgentCallResult.HttpError && res.code == 404 -> "Nothing to paste: copy some text on the PC first."
                res !is AgentCallResult.Success -> "Couldn't reach your PC."
                !canWriteAsync(owner) -> "You moved to another field, so nothing was pasted."
                else -> {
                    inputBridge.commitText(res.answer, 1)
                    activePanel = ActivePanel.KEYBOARD
                    null
                }
            }
        }
    }

    private fun sendToPc(text: String) {
        val current = settings
        haptics.onKeyPress(current)
        pcClipStatus = "Sending\u2026"
        serviceScope.launch {
            val res = withContext(Dispatchers.IO) {
                AgentHubClient.sendToPcClipboard(text, current.agentHubEndpoint, current.agentHubToken, current.agentHubHosts)
            }
            pcOnline = res is AgentCallResult.Success || res is AgentCallResult.HttpError
            pcClipStatus = if (res is AgentCallResult.Success) "Sent. Paste it on your PC." else "Couldn't reach your PC."
        }
    }

    private fun openSettingsActivity() {
        val intent = Intent(this, SettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun extractTrailingNonSpaceWord(beforeCursor: String): String {
        if (beforeCursor.isEmpty()) return ""
        val last = beforeCursor.last()
        if (!last.isLetter() && last != '\'') return ""
        var i = beforeCursor.lastIndex
        while (i >= 0 && (beforeCursor[i].isLetter() || beforeCursor[i] == '\'')) i--
        return beforeCursor.substring(i + 1)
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
