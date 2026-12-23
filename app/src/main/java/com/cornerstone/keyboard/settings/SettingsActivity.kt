package com.cornerstone.keyboard.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.cornerstone.keyboard.agent.AgentHubClient
import com.cornerstone.keyboard.agent.AgentLiveStatus
import com.cornerstone.keyboard.data.DictationBackendType
import com.cornerstone.keyboard.data.HapticFeel
import com.cornerstone.keyboard.data.KeySound
import com.cornerstone.keyboard.data.KeyboardMode
import com.cornerstone.keyboard.data.KeyboardPrefsStore
import com.cornerstone.keyboard.predict.TouchModel
import com.cornerstone.keyboard.predict.TypingStats
import com.cornerstone.keyboard.llm.LmAutocorrect
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.data.LanguageId
import com.cornerstone.keyboard.data.LayoutId
import com.cornerstone.keyboard.data.PrefKeys
import com.cornerstone.keyboard.data.SettingsBackupCodec
import com.cornerstone.keyboard.data.ThemeMode
import com.cornerstone.keyboard.dictation.WisprDiagnostics
import com.cornerstone.keyboard.dictation.WisprFlowBridge
import com.cornerstone.keyboard.features.TextExpansionCodec
import com.cornerstone.keyboard.predict.PredictionEngine
import com.cornerstone.keyboard.theme.KeyboardPalette
import com.cornerstone.keyboard.theme.ThemeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : ComponentActivity() {

    private lateinit var prefsStore: KeyboardPrefsStore
    private var permissionRefreshTick by mutableIntStateOf(0)

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            permissionRefreshTick++
        }

    private val exportBackupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch {
                try {
                    val current = prefsStore.settingsFlow.first()
                    val json = SettingsBackupCodec.export(current)
                    withContext(Dispatchers.IO) {
                        contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    }
                    Toast.makeText(this@SettingsActivity, "Backup exported (no secrets included)", Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) {
                    Toast.makeText(this@SettingsActivity, "Export failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

    private val importBackupLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch {
                try {
                    val raw = withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    }
                    val payload = SettingsBackupCodec.decode(raw)
                    if (payload == null) {
                        Toast.makeText(this@SettingsActivity, "Invalid Cornerstone backup file", Toast.LENGTH_SHORT).show()
                    } else {
                        prefsStore.applyBackup(payload)
                        Toast.makeText(this@SettingsActivity, "Settings restored!", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Throwable) {
                    Toast.makeText(this@SettingsActivity, "Import failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefsStore = KeyboardPrefsStore(this)

        setContent {
            val settings by prefsStore.settingsFlow.collectAsState(initial = KeyboardSettings())
            val palette = ThemeEngine.resolve(this, settings.themeMode)
            ThemeEngine.syncNavigationBar(window, palette, syncStatusBar = true)

            MaterialTheme(colorScheme = palette.materialColorScheme) {
                CornerstoneSettingsRoot(
                    settings = settings,
                    palette = palette,
                    prefsStore = prefsStore,
                    permissionRefreshTick = permissionRefreshTick,
                    onRequestMicPermission = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onExportBackup = { exportBackupLauncher.launch("cornerstone-keyboard-backup.json") },
                    onImportBackup = { importBackupLauncher.launch(arrayOf("application/json", "*/*")) },
                )
            }
        }
    }
}

private data class ImeActivationStatus(val enabled: Boolean, val selected: Boolean)

private fun readImeStatus(context: Context): ImeActivationStatus {
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    val enabled = imm.enabledInputMethodList.any { it.packageName == context.packageName }
    val defaultIme = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.DEFAULT_INPUT_METHOD,
    ).orEmpty()
    return ImeActivationStatus(enabled = enabled, selected = defaultIme.startsWith(context.packageName))
}

@Composable
private fun CornerstoneSettingsRoot(
    settings: KeyboardSettings,
    palette: KeyboardPalette,
    prefsStore: KeyboardPrefsStore,
    permissionRefreshTick: Int,
    onRequestMicPermission: () -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var selectedTab by remember { mutableIntStateOf(0) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var liveRoster by remember { mutableStateOf<Map<String, AgentLiveStatus>?>(null) }
    val scrollState = rememberScrollState()

    LaunchedEffect(selectedTab) {
        scrollState.scrollTo(0)
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(refreshTick, settings.agentHubEndpoint, settings.agentHubHosts) {
        liveRoster = withContext(Dispatchers.IO) {
            AgentHubClient.fetchStatuses(settings.agentHubEndpoint, settings.agentHubHosts)
        }
    }

    val imeStatus = remember(refreshTick, selectedTab) { readImeStatus(context) }
    val wisprDiag = remember(refreshTick, selectedTab) { WisprFlowBridge.inspect(context) }
    val hasMicPerm = remember(refreshTick, selectedTab, permissionRefreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    val tabs = listOf("Setup", "Theme", "Typing", "Voice", "Agents")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.keyboardBackground)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                text = "CORNERSTONE KEYBOARD",
                color = palette.actionKeySurface,
                fontSize = 18.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.sp,
            )
            Text(
                text = "v2 Clean-Room • ${palette.sourceLabel}",
                color = palette.keyHintText,
                fontSize = 12.sp,
            )
        }

        PrimaryTabRow(
            selectedTabIndex = selectedTab,
            containerColor = palette.actionBarBackground,
            contentColor = palette.actionKeySurface,
        ) {
            tabs.forEachIndexed { idx, label ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    text = { Text(label, fontSize = 12.sp, maxLines = 1) },
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (selectedTab) {
                0 -> SetupTab(
                    palette = palette,
                    settings = settings,
                    imeStatus = imeStatus,
                    wisprDiag = wisprDiag,
                    liveRoster = liveRoster,
                    onRefresh = { refreshTick++ },
                )
                1 -> ThemeTab(palette = palette, settings = settings, prefsStore = prefsStore)
                2 -> TypingTab(
                    palette = palette,
                    settings = settings,
                    prefsStore = prefsStore,
                    onExportBackup = onExportBackup,
                    onImportBackup = onImportBackup,
                )
                3 -> DictationTab(
                    palette = palette,
                    settings = settings,
                    prefsStore = prefsStore,
                    wisprDiag = wisprDiag,
                    hasMicPerm = hasMicPerm,
                    onRequestMicPermission = onRequestMicPermission,
                    onRefresh = { refreshTick++ },
                )
                4 -> AgentsTab(
                    palette = palette,
                    settings = settings,
                    prefsStore = prefsStore,
                    liveRoster = liveRoster,
                    onRefresh = { refreshTick++ },
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SetupTab(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    imeStatus: ImeActivationStatus,
    wisprDiag: WisprDiagnostics,
    liveRoster: Map<String, AgentLiveStatus>?,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    var testText by remember { mutableStateOf("") }
    var showDiagnostics by remember { mutableStateOf(false) }

    SectionCard("1. ENABLE ON YOUR PHONE", palette) {
        StatusRow("Keyboard enabled in Android", imeStatus.enabled, palette)
        StatusRow("Selected as active keyboard", imeStatus.selected, palette)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.actionKeySurface, contentColor = palette.actionKeyText),
                modifier = Modifier.weight(1f),
            ) { Text("Enable Keyboard") }

            OutlinedButton(
                onClick = {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showInputMethodPicker()
                },
                modifier = Modifier.weight(1f),
            ) { Text("Switch Keyboard") }
        }
    }

    SectionCard("2. CONNECT WISPR FLOW (RIGHT BUTTON)", palette) {
        StatusRow("Wispr Flow app installed", wisprDiag.installed, palette)
        StatusRow("Wispr accessibility enabled", wisprDiag.wisprAccessibilityEnabled, palette)
        if (settings.wisprLegacyBubbleTap) {
            StatusRow("Legacy Wispr Link enabled", wisprDiag.bridgeEnabled, palette)
            StatusRow("Legacy Link connected right now", wisprDiag.bridgeConnected, palette)
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { WisprFlowBridge.openAccessibilitySettings(context) },
                colors = ButtonDefaults.buttonColors(containerColor = palette.actionKeySurface, contentColor = palette.actionKeyText),
                modifier = Modifier.weight(1f),
            ) { Text("Accessibility") }
            OutlinedButton(
                onClick = { onRefresh(); showDiagnostics = !showDiagnostics },
                modifier = Modifier.weight(1f),
            ) { Text(if (showDiagnostics) "Hide Details" else "Inspect Wispr") }
        }
        if (showDiagnostics) {
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = palette.divider)
            Spacer(Modifier.height(6.dp))
            Text("Version: ${wisprDiag.versionName ?: "not installed"}", color = palette.keyText, fontSize = 12.sp)
            Text("Bubble visible now: ${wisprDiag.bubbleVisibleNow} (${wisprDiag.bubbleBoundsSummary})", color = palette.keyText, fontSize = 12.sp)
            Text("Exported activities: ${wisprDiag.exportedActivities.joinToString().ifBlank { "none" }}", color = palette.keyHintText, fontSize = 11.sp)
            Text("Exported services: ${wisprDiag.exportedServices.joinToString().ifBlank { "none" }}", color = palette.keyHintText, fontSize = 11.sp)
            Text("RecognitionServices: ${wisprDiag.recognitionServices.joinToString().ifBlank { "none" }}", color = palette.keyHintText, fontSize = 11.sp)
        }
    }

    SectionCard("3. LIVE PC AGENT HUB (AUTO-CONNECTED)", palette) {
        val onlineNames = liveRoster?.values?.filter { it.online }?.map { it.name }.orEmpty()
        StatusRow("PC Hub paired (baked at build)", settings.agentHubToken.isNotBlank(), palette)
        StatusRow("Live agents reachable", onlineNames.isNotEmpty(), palette)
        if (onlineNames.isNotEmpty()) {
            Text("Online: ${onlineNames.joinToString(", ")}", color = Color(0xFF31D393), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        } else {
            Text("Turn on Tailscale or plug in USB to reach your PC agents.", color = palette.keyHintText, fontSize = 12.sp)
        }
    }

    SectionCard("4. LIVE TEST FIELD", palette) {
        OutlinedTextField(
            value = testText,
            onValueChange = { testText = it },
            placeholder = { Text("Type, swipe, tap ✦ Agent Hub, or press Flow on the right…") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
        )
    }

    SectionCard("5. TYPING HEALTH (LOCAL ONLY)", palette) {
        val prefs = remember { KeyboardPrefsStore(context) }
        val scope = rememberCoroutineScope()
        var statsJson by remember { mutableStateOf<String?>(null) }
        var touchesJson by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            statsJson = prefs.read(PrefKeys.TYPING_STATS_JSON)
            touchesJson = prefs.read(PrefKeys.TOUCH_MODEL_JSON)
        }
        val stats = remember(statsJson) { TypingStats().also { it.restore(statsJson ?: "") } }
        val touch = remember(touchesJson) { TouchModel().also { it.restore(touchesJson ?: "") } }
        val s = stats.get()
        Spacer(Modifier.height(2.dp))
        Text(
            "Autocorrect kept ${s.autoCorrectApplied} · undone ${s.autoCorrectReverted} (${(stats.autoCorrectKeepRate() * 100).toInt()}% hold rate)",
            color = palette.keyText, fontSize = 12.sp,
        )
        Text(
            "Swipe words ${s.swipeWordsCommitted} · suggestions tapped ${s.suggestionsPicked} · taps learned ${s.tapsRecorded}",
            color = palette.keyText, fontSize = 12.sp,
        )
        Text(
            "Suggestion compute ${"%.2f".format(stats.avgSuggestMs())} ms avg · ${s.suggestMaxNanos / 1_000_000} ms worst · ${touch.calibratedKeyCount()} keys calibrated",
            color = palette.keyText, fontSize = 12.sp,
        )
        val lmModelPresent = remember { LmAutocorrect.isModelAvailable(context) }
        Text(
            if (settings.onDeviceLmEnabled) {
                "LM judge (Qwen3.5-0.8B): ${if (lmModelPresent) "enabled" else "model missing"} · ${s.lmVerdicts} verdicts (${s.lmVetoes} vetoes) · ${"%.0f".format(stats.avgLmMs())} ms avg"
            } else {
                "Engine: 45k clean dict + 55k bigrams + touch-trace (LM judge off — saves ~550 MB RAM)"
            },
            color = palette.keyText, fontSize = 12.sp,
        )
        Text(
            "Numbers never leave the phone; incognito fields are ignored.",
            color = palette.keyHintText, fontSize = 11.sp,
        )
        Spacer(Modifier.height(4.dp))
        OutlinedButton(
            onClick = {
                scope.launch {
                    prefs.set(PrefKeys.TYPING_STATS_JSON, "")
                    statsJson = ""
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Reset stats") }
        Text(
            "Adaptive touch calibration learns your grip the longer you type — give it a day before judging.",
            color = palette.keyHintText, fontSize = 11.sp,
        )
    }
}

@Composable
private fun ThemeTab(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    prefsStore: KeyboardPrefsStore,
) {
    val scope = rememberCoroutineScope()
    val allFavTools = listOf(
        "clipboard" to "Clipboard",
        "text_edit" to "Text Edit",
        "themes" to "Themes",
        "resize" to "Size & Mode",
        "device" to "Device",
        "emoji" to "Emoji",
        "expansions" to "Snippets",
        "gif" to "GIFs",
    )
    val enabledFavs = remember(settings.favoriteToolsCsv) {
        settings.favoriteToolsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    SectionCard("AUTOMATIC PHONE THEME", palette) {
        Text(
            text = "Auto (Phone Theme) is on by default—tracks your phone's Material You / wallpaper colors and light/dark mode live.",
            color = palette.keyHintText,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(6.dp))
        ThemeMode.entries.forEach { mode ->
            val active = settings.themeMode == mode
            Surface(
                color = if (active) palette.accentSurface else palette.functionalKeySurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
                    .clickable { scope.launch { prefsStore.set(PrefKeys.THEME_MODE, mode.key) } },
            ) {
                Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(mode.label, color = if (active) palette.onAccent else palette.keyText, fontSize = 14.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
                    if (active) Text("✓", color = palette.onAccent, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    SectionCard("KEY FEEL", palette) {
        ToggleRow("Keys glow, brighter as you find your rhythm", settings.keyGlow, palette) { scope.launch { prefsStore.set(PrefKeys.KEY_GLOW, it) } }
        ToggleRow("Vibrate on each key", settings.hapticFeedback, palette) { scope.launch { prefsStore.set(PrefKeys.HAPTIC_FEEDBACK, it) } }
        if (settings.hapticFeedback) {
            ChoiceRow(HapticFeel.entries.map { it.label }, settings.hapticFeel.ordinal, palette) {
                scope.launch { prefsStore.set(PrefKeys.HAPTIC_FEEL, HapticFeel.entries[it].key) }
            }
        }
        ToggleRow("Key sounds (silent when your phone is)", settings.soundOnKeypress, palette) { scope.launch { prefsStore.set(PrefKeys.SOUND_ON_KEYPRESS, it) } }
        if (settings.soundOnKeypress) {
            ChoiceRow(KeySound.entries.map { it.label }, settings.keySound.ordinal, palette) {
                scope.launch { prefsStore.set(PrefKeys.KEY_SOUND, KeySound.entries[it].key) }
            }
        }
    }

    SectionCard("KEYCAP CLARITY", palette) {
        ToggleRow("Key borders (crisp phone readability)", settings.showKeyBorders, palette) { scope.launch { prefsStore.set(PrefKeys.SHOW_KEY_BORDERS, it) } }
        ToggleRow("Long-press symbol hints on keys", settings.showKeyHints, palette) { scope.launch { prefsStore.set(PrefKeys.SHOW_KEY_HINTS, it) } }
        ToggleRow("Keypress popup preview bubble", settings.showKeyPreview, palette) { scope.launch { prefsStore.set(PrefKeys.SHOW_KEY_PREVIEW, it) } }
        Text("Key Corner Roundness: ${settings.keyCornerRadiusDp.toInt()} dp", color = palette.keyText, fontSize = 13.sp)
        Slider(value = settings.keyCornerRadiusDp, onValueChange = { v -> scope.launch { prefsStore.set(PrefKeys.KEY_CORNER_RADIUS_DP, v) } }, valueRange = 2f..14f)
    }

    SectionCard("CUSTOMIZE ACTION BAR SHORTCUTS", palette) {
        Text("Shown on the top strip when suggestions are idle:", color = palette.keyHintText, fontSize = 12.sp)
        allFavTools.forEach { (id, label) ->
            val checked = id in enabledFavs
            ToggleRow(label, checked, palette) { next ->
                val updated = if (next) enabledFavs + id else (enabledFavs - id).ifEmpty { setOf("clipboard") }
                scope.launch { prefsStore.set(PrefKeys.FAVORITE_TOOLS_CSV, updated.joinToString(",")) }
            }
        }
    }
}

@Composable
private fun TypingTab(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    prefsStore: KeyboardPrefsStore,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var newWord by remember { mutableStateOf("") }
    var newBlacklist by remember { mutableStateOf("") }
    val personalWords = remember(settings.personalDictionaryJson) { PredictionEngine.parseWordListJson(settings.personalDictionaryJson) }
    val blacklisted = remember(settings.wordBlacklistJson) { PredictionEngine.parseWordListJson(settings.wordBlacklistJson) }

    SectionCard("LANGUAGES (GLOBE KEY & SPACEBAR HOLD)", palette) {
        LanguageId.entries.forEach { lang ->
            val checked = lang in settings.enabledLanguages
            ToggleRow(lang.displayName, checked, palette) { on ->
                val updated = if (on) {
                    (settings.enabledLanguages + lang).distinct()
                } else {
                    (settings.enabledLanguages - lang).ifEmpty { listOf(LanguageId.EN_US) }
                }
                scope.launch {
                    prefsStore.set(PrefKeys.ENABLED_LANGUAGES, updated.joinToString(",") { it.code })
                    if (settings.activeLanguage !in updated) {
                        prefsStore.set(PrefKeys.ACTIVE_LANGUAGE, updated.first().code)
                    }
                }
            }
        }
    }

    SectionCard("LAYOUT & ERGONOMICS", palette) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            LayoutId.entries.forEach { layout ->
                val active = settings.layoutId == layout
                Surface(
                    color = if (active) palette.actionKeySurface else palette.functionalKeySurface,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).clickable { scope.launch { prefsStore.set(PrefKeys.LAYOUT_ID, layout.key) } },
                ) {
                    Text(layout.label, color = if (active) palette.actionKeyText else palette.keyText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 10.dp), textAlign = TextAlign.Center)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        ToggleRow("Dedicated top number row", settings.showNumberRow, palette) { scope.launch { prefsStore.set(PrefKeys.SHOW_NUMBER_ROW, it) } }
        ToggleRow("Auto-compact on Razr cover screen", settings.autoCoverScreenProfile, palette) { scope.launch { prefsStore.set(PrefKeys.AUTO_COVER_SCREEN_PROFILE, it) } }
        Text("Keyboard Height: ${(settings.keyboardHeightScale * 100).toInt()}%", color = palette.keyText, fontSize = 13.sp)
        Slider(value = settings.keyboardHeightScale, onValueChange = { scope.launch { prefsStore.set(PrefKeys.KEYBOARD_HEIGHT_SCALE, it) } }, valueRange = 0.8f..1.35f)
        Text("Bottom Cushion: ${settings.bottomPaddingDp.toInt()} dp", color = palette.keyText, fontSize = 13.sp)
        Slider(value = settings.bottomPaddingDp, onValueChange = { scope.launch { prefsStore.set(PrefKeys.BOTTOM_PADDING_DP, it) } }, valueRange = 0f..36f)
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
            KeyboardMode.entries.forEach { mode ->
                val active = settings.keyboardMode == mode
                Surface(
                    color = if (active) palette.accentSurface else palette.functionalKeySurface,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.weight(1f).clickable { scope.launch { prefsStore.set(PrefKeys.KEYBOARD_MODE, mode.key) } },
                ) {
                    Text(
                        when (mode) {
                            KeyboardMode.STANDARD -> "Full"
                            KeyboardMode.ONE_HANDED_LEFT -> "Left"
                            KeyboardMode.ONE_HANDED_RIGHT -> "Right"
                            KeyboardMode.SPLIT -> "Split"
                            KeyboardMode.FLOATING -> "Float"
                        },
                        color = if (active) palette.onAccent else palette.keyText,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(vertical = 8.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }

    SectionCard("SMART TYPING & GESTURES", palette) {
        ToggleRow("Auto-capitalize sentences", settings.autoCapitalize, palette) { scope.launch { prefsStore.set(PrefKeys.AUTO_CAPITALIZE, it) } }
        ToggleRow("Double-space inserts period", settings.doubleSpacePeriod, palette) { scope.launch { prefsStore.set(PrefKeys.DOUBLE_SPACE_PERIOD, it) } }
        ToggleRow("Show word suggestions", settings.showSuggestions, palette) { scope.launch { prefsStore.set(PrefKeys.SHOW_SUGGESTIONS, it) } }
        ToggleRow("Spatial autocorrect", settings.autoCorrect, palette) { scope.launch { prefsStore.set(PrefKeys.AUTO_CORRECT, it) } }
        ToggleRow("Smart key-hit boosting (dictionary-aware edges)", settings.smartKeyHitBoost, palette) { scope.launch { prefsStore.set(PrefKeys.SMART_KEY_HIT_BOOST, it) } }
        ToggleRow("Swipe / glide typing", settings.swipeTyping, palette) { scope.launch { prefsStore.set(PrefKeys.SWIPE_TYPING, it) } }
        Text(
            "On-device neural swipe decoding powered by FUTO Swipe (100% offline, never leaves your phone).",
            color = palette.keyHintText,
            fontSize = 11.sp,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        ToggleRow("Spacebar swipe cursor control", settings.spacebarCursorControl, palette) { scope.launch { prefsStore.set(PrefKeys.SPACEBAR_CURSOR, it) } }
        ToggleRow("Backspace swipe word delete", settings.backspaceSwipeDelete, palette) { scope.launch { prefsStore.set(PrefKeys.BACKSPACE_SWIPE_DELETE, it) } }
        ToggleRow("On-device Qwen LM judge (experimental, ~550 MB RAM)", settings.onDeviceLmEnabled, palette) { scope.launch { prefsStore.set(PrefKeys.ON_DEVICE_LM_ENABLED, it) } }
    }

    SectionCard("PERSONAL DICTIONARY & BLACKLIST", palette) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = newWord, onValueChange = { newWord = it }, label = { Text("Add custom word") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = {
                val w = newWord.trim()
                if (w.isNotEmpty()) {
                    scope.launch { prefsStore.set(PrefKeys.PERSONAL_DICT_JSON, PredictionEngine.serializeWordListJson(personalWords + w)) }
                    newWord = ""
                }
            }) { Text("Add") }
        }
        if (personalWords.isNotEmpty()) Text("Saved: ${personalWords.joinToString(", ")}", color = palette.keyHintText, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = newBlacklist, onValueChange = { newBlacklist = it }, label = { Text("Never suggest word") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = {
                val w = newBlacklist.trim()
                if (w.isNotEmpty()) {
                    scope.launch { prefsStore.set(PrefKeys.WORD_BLACKLIST_JSON, PredictionEngine.serializeWordListJson(blacklisted + w)) }
                    newBlacklist = ""
                }
            }) { Text("Block") }
        }
        if (blacklisted.isNotEmpty()) Text("Blocked: ${blacklisted.joinToString(", ")}", color = palette.keyHintText, fontSize = 12.sp)
    }

    SectionCard("BACKUP & RESTORE", palette) {
        Text("Exports theme, layout, languages, dictionary, snippets, and custom agents. Never exports tokens or API keys.", color = palette.keyHintText, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = onExportBackup, colors = ButtonDefaults.buttonColors(containerColor = palette.actionKeySurface, contentColor = palette.actionKeyText), modifier = Modifier.weight(1f)) { Text("Export JSON") }
            OutlinedButton(onClick = onImportBackup, modifier = Modifier.weight(1f)) { Text("Import JSON") }
        }
    }
}

@Composable
private fun DictationTab(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    prefsStore: KeyboardPrefsStore,
    wisprDiag: WisprDiagnostics,
    hasMicPerm: Boolean,
    onRequestMicPermission: () -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var customAction by remember(settings.wisprCustomIntentAction) { mutableStateOf(settings.wisprCustomIntentAction) }
    var pcUrl by remember(settings.pcDictationEndpoint) { mutableStateOf(settings.pcDictationEndpoint) }
    var pcToken by remember(settings.pcDictationToken) { mutableStateOf(settings.pcDictationToken) }
    var syncStatus by remember { mutableStateOf<String?>(null) }

    SectionCard("RIGHT-SIDE DICTATION ENGINE", palette) {
        Text("Tap the right-side button to dictate; long-press it anytime to switch engines on the fly.", color = palette.keyHintText, fontSize = 12.sp)
        Spacer(Modifier.height(4.dp))
        DictationBackendType.entries.forEach { backend ->
            val selected = settings.dictationBackend == backend
            Surface(
                color = if (selected) palette.accentSurface else palette.functionalKeySurface,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable { scope.launch { prefsStore.set(PrefKeys.DICTATION_BACKEND, backend.key) } },
            ) {
                Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(backend.label, color = if (selected) palette.onAccent else palette.keyText, fontSize = 14.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    if (selected) Text("✓", color = palette.onAccent, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    SectionCard("WISPR FLOW", palette) {
        StatusRow("Wispr Flow installed", wisprDiag.installed, palette)
        StatusRow("Wispr accessibility enabled", wisprDiag.wisprAccessibilityEnabled, palette)
        if (settings.wisprLegacyBubbleTap) {
            StatusRow("Legacy link connected", wisprDiag.bridgeConnected, palette)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "Wispr accessibility is required. When enabled, Flow uses Wispr's exported bubble link (verified on Wispr 2.9.1) or your custom intent; otherwise Cornerstone opens Wispr setup. Wispr may show its home screen first: go back to your text field, then tap the Flow Bubble. Cornerstone never claims dictation is listening without confirmation.",
            color = palette.keyHintText,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
        ToggleRow(
            label = "Hold-to-talk on Flow button (press & release)",
            checked = settings.flowHoldToTalk,
            palette = palette,
        ) { enabled ->
            scope.launch { prefsStore.set(PrefKeys.FLOW_HOLD_TO_TALK, enabled) }
        }
        ToggleRow(
            label = "Legacy floating-bubble tap (Accessibility)",
            checked = settings.wisprLegacyBubbleTap,
            palette = palette,
        ) { enabled ->
            scope.launch { prefsStore.set(PrefKeys.WISPR_LEGACY_BUBBLE_TAP, enabled) }
        }
        if (settings.wisprLegacyBubbleTap) {
            Text(
                "Optional and unverified: Android Accessibility may expose window metadata. Only enable this if you accept that trade-off; Cornerstone targets only a live compact Wispr overlay.",
                color = palette.keyHintText,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { WisprFlowBridge.openAccessibilitySettings(context); onRefresh() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Open Accessibility Settings") }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = customAction,
            onValueChange = { customAction = it; scope.launch { prefsStore.set(PrefKeys.WISPR_CUSTOM_ACTION, it) } },
            label = { Text("Verified direct Wispr intent action (optional)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        OutlinedButton(
            onClick = { WisprFlowBridge.openWisprApp(context) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Open Wispr Flow") }
    }

    SectionCard("PC QUALITY DICTATION BRIDGE (AUTO-PAIRED)", palette) {
        StatusRow("Microphone permission", hasMicPerm, palette)
        if (!hasMicPerm) {
            OutlinedButton(onClick = onRequestMicPermission, modifier = Modifier.fillMaxWidth()) { Text("Grant Microphone Permission") }
        }
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = pcUrl,
            onValueChange = { pcUrl = it; scope.launch { prefsStore.set(PrefKeys.PC_DICTATION_ENDPOINT, it) } },
            label = { Text("PC Dictation Bridge URL (auto-paired)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        SecretTextField(
            value = pcToken,
            onValueChange = { pcToken = it; scope.launch { prefsStore.set(PrefKeys.PC_DICTATION_TOKEN, it) } },
            label = "PC Bridge Token (auto-paired)",
            palette = palette,
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                syncStatus = "Syncing PC vocabulary & replacements…"
                scope.launch {
                    val synced = withContext(Dispatchers.IO) {
                        AgentHubClient.fetchPcDictationProfile(pcUrl, settings.pcDictationHosts, pcToken)
                    }
                    if (synced == null) {
                        syncStatus = "Could not reach PC Dictation Bridge — check Tailscale or USB"
                    } else {
                        val mergedWords = (PredictionEngine.parseWordListJson(settings.personalDictionaryJson) + synced.vocabularyWords).distinct()
                        prefsStore.set(PrefKeys.PERSONAL_DICT_JSON, PredictionEngine.serializeWordListJson(mergedWords))
                        val mergedExp = TextExpansionCodec.parse(settings.textExpansionsJson) + synced.replacements
                        prefsStore.set(PrefKeys.TEXT_EXPANSIONS_JSON, TextExpansionCodec.serialize(mergedExp))
                        syncStatus = "Synced rev ${synced.revision}: ${synced.vocabularyWords.size} vocab words, ${synced.replacements.size} replacements!"
                    }
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = palette.actionKeySurface, contentColor = palette.actionKeyText),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Sync PC Vocabulary & Replacements") }
        syncStatus?.let { Text(it, color = palette.keyText, fontSize = 12.sp) }
    }
}

@Composable
private fun AgentsTab(
    palette: KeyboardPalette,
    settings: KeyboardSettings,
    prefsStore: KeyboardPrefsStore,
    liveRoster: Map<String, AgentLiveStatus>?,
    onRefresh: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var endpoint by remember(settings.agentHubEndpoint) { mutableStateOf(settings.agentHubEndpoint) }
    var token by remember(settings.agentHubToken) { mutableStateOf(settings.agentHubToken) }
    var giphy by remember(settings.giphyApiKey) { mutableStateOf(settings.giphyApiKey) }
    var klipy by remember(settings.klipyApiKey) { mutableStateOf(settings.klipyApiKey) }
    var testStatus by remember { mutableStateOf<String?>(null) }

    SectionCard("AGENT HUB CONNECTION (AUTO-PAIRED)", palette) {
        Text(
            text = "Auto-probes USB (127.0.0.1:8899) and Tailscale (${settings.agentHubEndpoint.ifBlank { "100.66.151.50:8899" }}) automatically. Custom agent URLs never receive your hub token.",
            color = palette.keyHintText,
            fontSize = 12.sp,
        )
        if (!liveRoster.isNullOrEmpty()) {
            Spacer(Modifier.height(4.dp))
            liveRoster.values.forEach { st ->
                StatusRow("${st.name} — ${st.role}", st.online, palette)
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = endpoint,
            onValueChange = { endpoint = it; scope.launch { prefsStore.set(PrefKeys.AGENT_HUB_ENDPOINT, it) } },
            label = { Text("Agent Hub URL (auto-paired)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        SecretTextField(
            value = token,
            onValueChange = { token = it; scope.launch { prefsStore.set(PrefKeys.AGENT_HUB_TOKEN, it) } },
            label = "Hub Bearer Token (auto-paired)",
            palette = palette,
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                testStatus = "Checking live agents…"
                onRefresh()
                scope.launch {
                    val roster = withContext(Dispatchers.IO) { AgentHubClient.fetchStatuses(endpoint, settings.agentHubHosts) }
                    testStatus = if (roster == null) {
                        "Could not reach hub — check Tailscale or USB adb reverse"
                    } else {
                        "Connected (${AgentHubClient.resolvedHubEndpoint}): " +
                            roster.values.joinToString { "${it.name} (${if (it.online) "online" else "offline"})" }
                    }
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = palette.actionKeySurface, contentColor = palette.actionKeyText),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Test Live Roster") }
        testStatus?.let { Spacer(Modifier.height(6.dp)); Text(it, color = palette.keyText, fontSize = 12.sp) }
    }

    SectionCard("AI FIX & GIF PROVIDERS", palette) {
        ToggleRow("Offer ✦ Fix chip at sentence end", settings.aiFixEnabled, palette) { scope.launch { prefsStore.set(PrefKeys.AI_FIX_ENABLED, it) } }
        ToggleRow("Use live PC Hub /fix (falls back offline automatically)", settings.aiFixOnlineEnabled, palette) { scope.launch { prefsStore.set(PrefKeys.AI_FIX_ONLINE_ENABLED, it) } }
        Spacer(Modifier.height(6.dp))
        SecretTextField(
            value = giphy,
            onValueChange = { giphy = it; scope.launch { prefsStore.set(PrefKeys.GIPHY_API_KEY, it) } },
            label = "GIPHY API Key (optional)",
            palette = palette,
        )
        Spacer(Modifier.height(6.dp))
        SecretTextField(
            value = klipy,
            onValueChange = { klipy = it; scope.launch { prefsStore.set(PrefKeys.KLIPY_API_KEY, it) } },
            label = "Klipy API Key (optional)",
            palette = palette,
        )
    }
}

@Composable
private fun SectionCard(title: String, palette: KeyboardPalette, content: @Composable () -> Unit) {
    Surface(
        color = palette.keySurface,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().border(0.75.dp, palette.keyBorder, RoundedCornerShape(14.dp)),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = title, color = palette.actionKeySurface, fontSize = 12.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean, palette: KeyboardPalette) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.size(9.dp).background(if (ok) Color(0xFF31D393) else Color(0xFFFFB74D), CircleShape))
        Spacer(Modifier.width(10.dp))
        Text(label, color = palette.keyText, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(if (ok) "Ready" else "Needed", color = if (ok) Color(0xFF31D393) else Color(0xFFFFB74D), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, palette: KeyboardPalette, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = palette.keyText, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(end = 8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun SecretTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    palette: KeyboardPalette,
) {
    var revealed by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            if (value.isNotEmpty()) {
                Text(
                    text = if (revealed) "Hide" else "Show",
                    color = palette.actionKeySurface,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable { revealed = !revealed }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ChoiceRow(labels: List<String>, selected: Int, palette: KeyboardPalette, onPick: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        labels.forEachIndexed { i, label ->
            val active = i == selected
            Surface(
                color = if (active) palette.accentSurface else palette.functionalKeySurface,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.weight(1f).clickable { onPick(i) },
            ) {
                Text(
                    label,
                    color = if (active) palette.onAccent else palette.keyText,
                    fontSize = 13.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(vertical = 10.dp),
                )
            }
        }
    }
}
