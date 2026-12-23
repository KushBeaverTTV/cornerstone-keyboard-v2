package com.cornerstone.keyboard.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.cornerstone.keyboard.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.cornerstoneDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "cornerstone_keyboard_v2"
)

enum class ThemeMode(val key: String, val label: String) {
    AUTO_PHONE("auto_phone", "Auto (Phone Theme)"),
    PHONE_DARK("phone_dark", "Phone Theme (Dark)"),
    PHONE_LIGHT("phone_light", "Phone Theme (Light)"),
    PHONE_AMOLED("phone_amoled", "Phone Accent (AMOLED Black)"),
    CORNERSTONE_NIGHT("cornerstone_night", "Cornerstone Night"),
    HIGH_CONTRAST("high_contrast", "High Contrast");

    companion object {
        fun fromKey(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: AUTO_PHONE
    }
}

enum class LayoutId(val key: String, val label: String) {
    QWERTY("qwerty", "QWERTY"),
    DVORAK("dvorak", "Dvorak"),
    COLEMAK("colemak", "Colemak");

    companion object {
        fun fromKey(key: String?): LayoutId = entries.firstOrNull { it.key == key } ?: QWERTY
    }
}

enum class LanguageId(val code: String, val displayName: String, val spaceLabel: String) {
    EN_US("en_US", "English (US)", "English"),
    ES("es", "Español", "Español"),
    FR("fr", "Français (AZERTY)", "Français"),
    DE("de", "Deutsch (QWERTZ)", "Deutsch"),
    PT("pt", "Português", "Português"),
    IT("it", "Italiano", "Italiano"),
    RU("ru", "Русский (ЙЦУКЕН)", "Русский");

    companion object {
        fun fromCode(code: String?): LanguageId = entries.firstOrNull { it.code == code } ?: EN_US
    }
}

enum class KeyboardMode(val key: String, val label: String) {
    STANDARD("standard", "Standard"),
    ONE_HANDED_LEFT("one_handed_left", "One-Handed (Left)"),
    ONE_HANDED_RIGHT("one_handed_right", "One-Handed (Right)"),
    SPLIT("split", "Split"),
    FLOATING("floating", "Floating");

    companion object {
        fun fromKey(key: String?): KeyboardMode = entries.firstOrNull { it.key == key } ?: STANDARD
    }
}

enum class DictationBackendType(val key: String, val label: String) {
    WISPR_FLOW("wispr_flow", "Wispr Flow (Instant)"),
    PC_BRIDGE("pc_bridge", "PC Quality Dictation (Qwen + Whisper)"),
    ANDROID_SPEECH("android_speech", "Android Voice Recognition"),
    SYSTEM_VOICE_IME("system_voice_ime", "System Voice Keyboard");

    companion object {
        fun fromKey(key: String?): DictationBackendType =
            entries.firstOrNull { it.key == key } ?: WISPR_FLOW
    }
}

enum class HapticFeel(val key: String, val label: String) {
    CRISP("crisp", "Crisp"),
    SOFT("soft", "Soft"),
    DEEP("deep", "Deep");

    companion object {
        fun fromKey(key: String?): HapticFeel = entries.firstOrNull { it.key == key } ?: CRISP
    }
}

enum class KeySound(val key: String, val label: String) {
    CREAMY("creamy", "Creamy thock"),
    CLICK("click", "Phone click");

    companion object {
        fun fromKey(key: String?): KeySound = entries.firstOrNull { it.key == key } ?: CREAMY
    }
}

data class KeyboardSettings(
    val themeMode: ThemeMode = ThemeMode.AUTO_PHONE,
    val showKeyBorders: Boolean = false,
    val keyCornerRadiusDp: Float = 7f,
    val layoutId: LayoutId = LayoutId.QWERTY,
    val activeLanguage: LanguageId = LanguageId.EN_US,
    val enabledLanguages: List<LanguageId> = listOf(LanguageId.EN_US),
    val showNumberRow: Boolean = true,
    val autoCoverScreenProfile: Boolean = true,
    val showKeyHints: Boolean = true,
    val showKeyPreview: Boolean = true,
    val keyboardHeightScale: Float = 1.0f,
    val bottomPaddingDp: Float = 6f,
    val keyboardMode: KeyboardMode = KeyboardMode.STANDARD,
    val floatingOffsetXFraction: Float = 0.5f,
    val floatingBottomLiftDp: Float = 42f,
    val hapticFeedback: Boolean = true,
    val hapticDurationMs: Int = 6,
    val hapticFeel: HapticFeel = HapticFeel.CRISP,
    val soundOnKeypress: Boolean = false,
    val keySound: KeySound = KeySound.CREAMY,
    val keyGlow: Boolean = true,
    val autoCapitalize: Boolean = true,
    val doubleSpacePeriod: Boolean = true,
    val autoCorrect: Boolean = true,
    val smartKeyHitBoost: Boolean = true,
    val showSuggestions: Boolean = true,
    val swipeTyping: Boolean = true,
    val spacebarCursorControl: Boolean = true,
    val backspaceSwipeDelete: Boolean = true,
    val onDeviceLmEnabled: Boolean = false,
    val incognitoMode: Boolean = false,
    val dictationBackend: DictationBackendType = DictationBackendType.WISPR_FLOW,
    val wisprCustomIntentAction: String = "",
    /** Optional, explicitly enabled legacy overlay gesture; not a verified Wispr API. */
    val wisprLegacyBubbleTap: Boolean = false,
    /** Hold-to-talk mode on the right-side Flow button (press to talk, release to finish). */
    val flowHoldToTalk: Boolean = false,
    val pcDictationEndpoint: String = BuildConfig.PC_DICTATION_ENDPOINT,
    val pcDictationHosts: List<String> = parseCsv(BuildConfig.PC_DICTATION_HOSTS),
    val pcDictationToken: String = BuildConfig.PC_DICTATION_TOKEN,
    val agentHubEndpoint: String = BuildConfig.AGENT_KEY_ENDPOINT,
    val agentHubHosts: List<String> = parseCsv(BuildConfig.AGENT_KEY_HOSTS),
    val agentHubToken: String = BuildConfig.AGENT_KEY_TOKEN,
    val selectedAgentId: String = BuildConfig.AGENT_KEY_AGENT.ifBlank { "kaori" },
    val agentWholeField: Boolean = false,
    val aiFixEnabled: Boolean = true,
    val aiFixOnlineEnabled: Boolean = true,
    val customAgentsJson: String = "",
    val textExpansionsJson: String = "",
    val personalDictionaryJson: String = "",
    val wordBlacklistJson: String = "",
    val giphyApiKey: String = BuildConfig.GIPHY_API_KEY,
    val klipyApiKey: String = BuildConfig.KLIPY_API_KEY,
    val recentEmojisCsv: String = "",
    val favoriteToolsCsv: String = DEFAULT_FAVORITE_TOOLS,
    val emojiSkinTone: String = "",
) {
    companion object {
        const val DEFAULT_FAVORITE_TOOLS = "clipboard,text_edit,themes,resize,device"

        fun parseCsv(raw: String): List<String> =
            raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }
}

/**
 * Secret-free backup snapshot for Settings Export / Import.
 * Never exports Bearer tokens or API keys.
 */
@Serializable
data class SettingsBackupPayload(
    val schemaVersion: Int = 2,
    val themeMode: String = ThemeMode.AUTO_PHONE.key,
    val showKeyBorders: Boolean = true,
    val keyCornerRadiusDp: Float = 8f,
    val layoutId: String = LayoutId.QWERTY.key,
    val activeLanguage: String = LanguageId.EN_US.code,
    val enabledLanguages: List<String> = listOf(LanguageId.EN_US.code),
    val showNumberRow: Boolean = true,
    val autoCoverScreenProfile: Boolean = true,
    val showKeyHints: Boolean = true,
    val showKeyPreview: Boolean = true,
    val keyboardHeightScale: Float = 1.0f,
    val bottomPaddingDp: Float = 6f,
    val keyboardMode: String = KeyboardMode.STANDARD.key,
    val hapticFeedback: Boolean = true,
    val hapticDurationMs: Int = 12,
    val hapticFeel: String = HapticFeel.CRISP.key,
    val soundOnKeypress: Boolean = false,
    val keySound: String = KeySound.CREAMY.key,
    val keyGlow: Boolean = true,
    val autoCapitalize: Boolean = true,
    val doubleSpacePeriod: Boolean = true,
    val autoCorrect: Boolean = true,
    val smartKeyHitBoost: Boolean = true,
    val showSuggestions: Boolean = true,
    val swipeTyping: Boolean = true,
    val spacebarCursorControl: Boolean = true,
    val backspaceSwipeDelete: Boolean = true,
    val dictationBackend: String = DictationBackendType.WISPR_FLOW.key,
    val wisprLegacyBubbleTap: Boolean = false,
    val flowHoldToTalk: Boolean = false,
    val selectedAgentId: String = "kaori",
    val agentWholeField: Boolean = false,
    val aiFixEnabled: Boolean = true,
    val aiFixOnlineEnabled: Boolean = true,
    val customAgentsJson: String = "",
    val textExpansionsJson: String = "",
    val personalDictionaryJson: String = "",
    val wordBlacklistJson: String = "",
    val favoriteToolsCsv: String = KeyboardSettings.DEFAULT_FAVORITE_TOOLS,
    val emojiSkinTone: String = "",
)

object SettingsBackupCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun export(settings: KeyboardSettings): String = json.encodeToString(
        SettingsBackupPayload(
            themeMode = settings.themeMode.key,
            showKeyBorders = settings.showKeyBorders,
            keyCornerRadiusDp = settings.keyCornerRadiusDp,
            layoutId = settings.layoutId.key,
            activeLanguage = settings.activeLanguage.code,
            enabledLanguages = settings.enabledLanguages.map { it.code },
            showNumberRow = settings.showNumberRow,
            autoCoverScreenProfile = settings.autoCoverScreenProfile,
            showKeyHints = settings.showKeyHints,
            showKeyPreview = settings.showKeyPreview,
            keyboardHeightScale = settings.keyboardHeightScale,
            bottomPaddingDp = settings.bottomPaddingDp,
            keyboardMode = settings.keyboardMode.key,
            hapticFeedback = settings.hapticFeedback,
            hapticDurationMs = settings.hapticDurationMs,
            hapticFeel = settings.hapticFeel.key,
            soundOnKeypress = settings.soundOnKeypress,
            keySound = settings.keySound.key,
            keyGlow = settings.keyGlow,
            autoCapitalize = settings.autoCapitalize,
            doubleSpacePeriod = settings.doubleSpacePeriod,
            autoCorrect = settings.autoCorrect,
            smartKeyHitBoost = settings.smartKeyHitBoost,
            showSuggestions = settings.showSuggestions,
            swipeTyping = settings.swipeTyping,
            spacebarCursorControl = settings.spacebarCursorControl,
            backspaceSwipeDelete = settings.backspaceSwipeDelete,
            dictationBackend = settings.dictationBackend.key,
            wisprLegacyBubbleTap = settings.wisprLegacyBubbleTap,
            flowHoldToTalk = settings.flowHoldToTalk,
            selectedAgentId = settings.selectedAgentId,
            agentWholeField = settings.agentWholeField,
            aiFixEnabled = settings.aiFixEnabled,
            aiFixOnlineEnabled = settings.aiFixOnlineEnabled,
            customAgentsJson = settings.customAgentsJson,
            textExpansionsJson = settings.textExpansionsJson,
            personalDictionaryJson = settings.personalDictionaryJson,
            wordBlacklistJson = settings.wordBlacklistJson,
            favoriteToolsCsv = settings.favoriteToolsCsv,
            emojiSkinTone = settings.emojiSkinTone,
        )
    )

    fun decode(rawJson: String): SettingsBackupPayload? = try {
        json.decodeFromString<SettingsBackupPayload>(rawJson)
    } catch (_: Throwable) {
        null
    }
}

object PrefKeys {
    val THEME_MODE = stringPreferencesKey("theme_mode")
    val SHOW_KEY_BORDERS = booleanPreferencesKey("show_key_borders")
    val KEY_CORNER_RADIUS_DP = floatPreferencesKey("key_corner_radius_dp")
    val LAYOUT_ID = stringPreferencesKey("layout_id")
    val ACTIVE_LANGUAGE = stringPreferencesKey("active_language")
    val ENABLED_LANGUAGES = stringPreferencesKey("enabled_languages")
    val SHOW_NUMBER_ROW = booleanPreferencesKey("show_number_row")
    val AUTO_COVER_SCREEN_PROFILE = booleanPreferencesKey("auto_cover_screen_profile")
    val SHOW_KEY_HINTS = booleanPreferencesKey("show_key_hints")
    val SHOW_KEY_PREVIEW = booleanPreferencesKey("show_key_preview")
    val KEYBOARD_HEIGHT_SCALE = floatPreferencesKey("keyboard_height_scale")
    val BOTTOM_PADDING_DP = floatPreferencesKey("bottom_padding_dp")
    val KEYBOARD_MODE = stringPreferencesKey("keyboard_mode")
    val FLOATING_OFFSET_X = floatPreferencesKey("floating_offset_x")
    val FLOATING_BOTTOM_LIFT = floatPreferencesKey("floating_bottom_lift")
    val HAPTIC_FEEDBACK = booleanPreferencesKey("haptic_feedback")
    val HAPTIC_DURATION_MS = intPreferencesKey("haptic_duration_ms")
    val SOUND_ON_KEYPRESS = booleanPreferencesKey("sound_on_keypress")
    val HAPTIC_FEEL = stringPreferencesKey("haptic_feel")
    val KEY_SOUND = stringPreferencesKey("key_sound")
    val KEY_GLOW = booleanPreferencesKey("key_glow")
    val AUTO_CAPITALIZE = booleanPreferencesKey("auto_capitalize")
    val DOUBLE_SPACE_PERIOD = booleanPreferencesKey("double_space_period")
    val AUTO_CORRECT = booleanPreferencesKey("auto_correct")
    val SMART_KEY_HIT_BOOST = booleanPreferencesKey("smart_key_hit_boost")
    val SHOW_SUGGESTIONS = booleanPreferencesKey("show_suggestions")
    val SWIPE_TYPING = booleanPreferencesKey("swipe_typing")
    val SPACEBAR_CURSOR = booleanPreferencesKey("spacebar_cursor")
    val BACKSPACE_SWIPE_DELETE = booleanPreferencesKey("backspace_swipe_delete")
    val ON_DEVICE_LM_ENABLED = booleanPreferencesKey("on_device_lm_enabled")
    val INCOGNITO_MODE = booleanPreferencesKey("incognito_mode")
    val DICTATION_BACKEND = stringPreferencesKey("dictation_backend")
    val WISPR_CUSTOM_ACTION = stringPreferencesKey("wispr_custom_action")
    val WISPR_LEGACY_BUBBLE_TAP = booleanPreferencesKey("wispr_legacy_bubble_tap")
    val FLOW_HOLD_TO_TALK = booleanPreferencesKey("flow_hold_to_talk")
    val PC_DICTATION_ENDPOINT = stringPreferencesKey("pc_dictation_endpoint")
    val PC_DICTATION_TOKEN = stringPreferencesKey("pc_dictation_token")
    val AGENT_HUB_ENDPOINT = stringPreferencesKey("agent_hub_endpoint")
    val AGENT_HUB_TOKEN = stringPreferencesKey("agent_hub_token")
    val SELECTED_AGENT_ID = stringPreferencesKey("selected_agent_id")
    val AGENT_WHOLE_FIELD = booleanPreferencesKey("agent_whole_field")
    val AI_FIX_ENABLED = booleanPreferencesKey("ai_fix_enabled")
    val AI_FIX_ONLINE_ENABLED = booleanPreferencesKey("ai_fix_online_enabled")
    val CUSTOM_AGENTS_JSON = stringPreferencesKey("custom_agents_json")
    val TEXT_EXPANSIONS_JSON = stringPreferencesKey("text_expansions_json")
    val PERSONAL_DICT_JSON = stringPreferencesKey("personal_dict_json")
    val WORD_BLACKLIST_JSON = stringPreferencesKey("word_blacklist_json")
    val GIPHY_API_KEY = stringPreferencesKey("giphy_api_key")
    val KLIPY_API_KEY = stringPreferencesKey("klipy_api_key")
    val RECENT_EMOJIS_CSV = stringPreferencesKey("recent_emojis_csv")
    val FAVORITE_TOOLS_CSV = stringPreferencesKey("favorite_tools_csv")
    val EMOJI_SKIN_TONE = stringPreferencesKey("emoji_skin_tone")
    val TOUCH_MODEL_JSON = stringPreferencesKey("touch_model_v2_json")
    val TYPING_STATS_JSON = stringPreferencesKey("typing_stats_v2_json")
    val LEARNED_MODEL_JSON = stringPreferencesKey("learned_model_v2_json")
}

class KeyboardPrefsStore(private val context: Context) {

    val settingsFlow: Flow<KeyboardSettings> = context.cornerstoneDataStore.data.map { p ->
        val enabledLangs = p[PrefKeys.ENABLED_LANGUAGES]
            ?.split(',')
            ?.mapNotNull { code -> LanguageId.entries.firstOrNull { it.code == code.trim() } }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(LanguageId.EN_US)

        val activeLang = LanguageId.fromCode(p[PrefKeys.ACTIVE_LANGUAGE]).let {
            if (it in enabledLangs) it else enabledLangs.first()
        }

        val hubEndpoint = p[PrefKeys.AGENT_HUB_ENDPOINT]?.ifBlank { BuildConfig.AGENT_KEY_ENDPOINT }
            ?: BuildConfig.AGENT_KEY_ENDPOINT
        val hubHosts = buildList {
            if (hubEndpoint.isNotBlank()) add(hubEndpoint)
            addAll(KeyboardSettings.parseCsv(BuildConfig.AGENT_KEY_HOSTS))
        }.distinct()

        val pcEndpoint = p[PrefKeys.PC_DICTATION_ENDPOINT]?.ifBlank { BuildConfig.PC_DICTATION_ENDPOINT }
            ?: BuildConfig.PC_DICTATION_ENDPOINT
        val pcHosts = buildList {
            if (pcEndpoint.isNotBlank()) add(pcEndpoint)
            addAll(KeyboardSettings.parseCsv(BuildConfig.PC_DICTATION_HOSTS))
        }.distinct()

        KeyboardSettings(
            themeMode = ThemeMode.fromKey(p[PrefKeys.THEME_MODE]),
            showKeyBorders = p[PrefKeys.SHOW_KEY_BORDERS] ?: false,
            keyCornerRadiusDp = (p[PrefKeys.KEY_CORNER_RADIUS_DP] ?: 7f).coerceIn(2f, 16f),
            layoutId = LayoutId.fromKey(p[PrefKeys.LAYOUT_ID]),
            activeLanguage = activeLang,
            enabledLanguages = enabledLangs,
            showNumberRow = p[PrefKeys.SHOW_NUMBER_ROW] ?: true,
            autoCoverScreenProfile = p[PrefKeys.AUTO_COVER_SCREEN_PROFILE] ?: true,
            showKeyHints = p[PrefKeys.SHOW_KEY_HINTS] ?: true,
            showKeyPreview = p[PrefKeys.SHOW_KEY_PREVIEW] ?: true,
            keyboardHeightScale = (p[PrefKeys.KEYBOARD_HEIGHT_SCALE] ?: 1.0f).coerceIn(0.8f, 1.35f),
            bottomPaddingDp = (p[PrefKeys.BOTTOM_PADDING_DP] ?: 6f).coerceIn(0f, 36f),
            keyboardMode = KeyboardMode.fromKey(p[PrefKeys.KEYBOARD_MODE]),
            floatingOffsetXFraction = (p[PrefKeys.FLOATING_OFFSET_X] ?: 0.5f).coerceIn(0f, 1f),
            floatingBottomLiftDp = (p[PrefKeys.FLOATING_BOTTOM_LIFT] ?: 42f).coerceIn(0f, 180f),
            hapticFeedback = p[PrefKeys.HAPTIC_FEEDBACK] ?: true,
            hapticDurationMs = (p[PrefKeys.HAPTIC_DURATION_MS] ?: 6).coerceIn(1, 50),
            hapticFeel = HapticFeel.fromKey(p[PrefKeys.HAPTIC_FEEL]),
            soundOnKeypress = p[PrefKeys.SOUND_ON_KEYPRESS] ?: false,
            keySound = KeySound.fromKey(p[PrefKeys.KEY_SOUND]),
            keyGlow = p[PrefKeys.KEY_GLOW] ?: true,
            autoCapitalize = p[PrefKeys.AUTO_CAPITALIZE] ?: true,
            doubleSpacePeriod = p[PrefKeys.DOUBLE_SPACE_PERIOD] ?: true,
            autoCorrect = p[PrefKeys.AUTO_CORRECT] ?: true,
            smartKeyHitBoost = p[PrefKeys.SMART_KEY_HIT_BOOST] ?: true,
            showSuggestions = p[PrefKeys.SHOW_SUGGESTIONS] ?: true,
            swipeTyping = p[PrefKeys.SWIPE_TYPING] ?: true,
            spacebarCursorControl = p[PrefKeys.SPACEBAR_CURSOR] ?: true,
            backspaceSwipeDelete = p[PrefKeys.BACKSPACE_SWIPE_DELETE] ?: true,
            onDeviceLmEnabled = p[PrefKeys.ON_DEVICE_LM_ENABLED] ?: false,
            incognitoMode = p[PrefKeys.INCOGNITO_MODE] ?: false,
            dictationBackend = DictationBackendType.fromKey(p[PrefKeys.DICTATION_BACKEND]),
            wisprCustomIntentAction = p[PrefKeys.WISPR_CUSTOM_ACTION].orEmpty(),
            wisprLegacyBubbleTap = p[PrefKeys.WISPR_LEGACY_BUBBLE_TAP] ?: false,
            flowHoldToTalk = p[PrefKeys.FLOW_HOLD_TO_TALK] ?: false,
            pcDictationEndpoint = pcEndpoint,
            pcDictationHosts = pcHosts,
            pcDictationToken = p[PrefKeys.PC_DICTATION_TOKEN]?.ifBlank { BuildConfig.PC_DICTATION_TOKEN }
                ?: BuildConfig.PC_DICTATION_TOKEN,
            agentHubEndpoint = hubEndpoint,
            agentHubHosts = hubHosts,
            agentHubToken = p[PrefKeys.AGENT_HUB_TOKEN]?.ifBlank { BuildConfig.AGENT_KEY_TOKEN }
                ?: BuildConfig.AGENT_KEY_TOKEN,
            selectedAgentId = p[PrefKeys.SELECTED_AGENT_ID]?.ifBlank {
                BuildConfig.AGENT_KEY_AGENT.ifBlank { "kaori" }
            } ?: BuildConfig.AGENT_KEY_AGENT.ifBlank { "kaori" },
            agentWholeField = p[PrefKeys.AGENT_WHOLE_FIELD] ?: false,
            aiFixEnabled = p[PrefKeys.AI_FIX_ENABLED] ?: true,
            aiFixOnlineEnabled = p[PrefKeys.AI_FIX_ONLINE_ENABLED] ?: true,
            customAgentsJson = p[PrefKeys.CUSTOM_AGENTS_JSON].orEmpty(),
            textExpansionsJson = p[PrefKeys.TEXT_EXPANSIONS_JSON].orEmpty(),
            personalDictionaryJson = p[PrefKeys.PERSONAL_DICT_JSON].orEmpty(),
            wordBlacklistJson = p[PrefKeys.WORD_BLACKLIST_JSON].orEmpty(),
            giphyApiKey = p[PrefKeys.GIPHY_API_KEY]?.ifBlank { BuildConfig.GIPHY_API_KEY }
                ?: BuildConfig.GIPHY_API_KEY,
            klipyApiKey = p[PrefKeys.KLIPY_API_KEY]?.ifBlank { BuildConfig.KLIPY_API_KEY }
                ?: BuildConfig.KLIPY_API_KEY,
            recentEmojisCsv = p[PrefKeys.RECENT_EMOJIS_CSV].orEmpty(),
            favoriteToolsCsv = p[PrefKeys.FAVORITE_TOOLS_CSV]?.ifBlank { KeyboardSettings.DEFAULT_FAVORITE_TOOLS }
                ?: KeyboardSettings.DEFAULT_FAVORITE_TOOLS,
            emojiSkinTone = p[PrefKeys.EMOJI_SKIN_TONE].orEmpty(),
        )
    }

    suspend fun <T> set(key: Preferences.Key<T>, value: T) {
        context.cornerstoneDataStore.edit { prefs ->
            prefs[key] = value
        }
    }

    suspend fun <T> read(key: Preferences.Key<T>): T? =
        context.cornerstoneDataStore.data.first()[key]

    suspend fun applyBackup(payload: SettingsBackupPayload) {
        context.cornerstoneDataStore.edit { p ->
            p[PrefKeys.THEME_MODE] = payload.themeMode
            p[PrefKeys.SHOW_KEY_BORDERS] = payload.showKeyBorders
            p[PrefKeys.KEY_CORNER_RADIUS_DP] = payload.keyCornerRadiusDp.coerceIn(2f, 16f)
            p[PrefKeys.LAYOUT_ID] = payload.layoutId
            p[PrefKeys.ACTIVE_LANGUAGE] = payload.activeLanguage
            p[PrefKeys.ENABLED_LANGUAGES] = payload.enabledLanguages.joinToString(",")
            p[PrefKeys.SHOW_NUMBER_ROW] = payload.showNumberRow
            p[PrefKeys.AUTO_COVER_SCREEN_PROFILE] = payload.autoCoverScreenProfile
            p[PrefKeys.SHOW_KEY_HINTS] = payload.showKeyHints
            p[PrefKeys.SHOW_KEY_PREVIEW] = payload.showKeyPreview
            p[PrefKeys.KEYBOARD_HEIGHT_SCALE] = payload.keyboardHeightScale.coerceIn(0.8f, 1.35f)
            p[PrefKeys.BOTTOM_PADDING_DP] = payload.bottomPaddingDp.coerceIn(0f, 36f)
            p[PrefKeys.KEYBOARD_MODE] = payload.keyboardMode
            p[PrefKeys.HAPTIC_FEEDBACK] = payload.hapticFeedback
            p[PrefKeys.HAPTIC_DURATION_MS] = payload.hapticDurationMs.coerceIn(1, 50)
            p[PrefKeys.HAPTIC_FEEL] = payload.hapticFeel
            p[PrefKeys.SOUND_ON_KEYPRESS] = payload.soundOnKeypress
            p[PrefKeys.KEY_SOUND] = payload.keySound
            p[PrefKeys.KEY_GLOW] = payload.keyGlow
            p[PrefKeys.AUTO_CAPITALIZE] = payload.autoCapitalize
            p[PrefKeys.DOUBLE_SPACE_PERIOD] = payload.doubleSpacePeriod
            p[PrefKeys.AUTO_CORRECT] = payload.autoCorrect
            p[PrefKeys.SMART_KEY_HIT_BOOST] = payload.smartKeyHitBoost
            p[PrefKeys.SHOW_SUGGESTIONS] = payload.showSuggestions
            p[PrefKeys.SWIPE_TYPING] = payload.swipeTyping
            p[PrefKeys.SPACEBAR_CURSOR] = payload.spacebarCursorControl
            p[PrefKeys.BACKSPACE_SWIPE_DELETE] = payload.backspaceSwipeDelete
            p[PrefKeys.DICTATION_BACKEND] = payload.dictationBackend
            p[PrefKeys.WISPR_LEGACY_BUBBLE_TAP] = payload.wisprLegacyBubbleTap
            p[PrefKeys.FLOW_HOLD_TO_TALK] = payload.flowHoldToTalk
            p[PrefKeys.SELECTED_AGENT_ID] = payload.selectedAgentId
            p[PrefKeys.AGENT_WHOLE_FIELD] = payload.agentWholeField
            p[PrefKeys.AI_FIX_ENABLED] = payload.aiFixEnabled
            p[PrefKeys.AI_FIX_ONLINE_ENABLED] = payload.aiFixOnlineEnabled
            p[PrefKeys.CUSTOM_AGENTS_JSON] = payload.customAgentsJson
            p[PrefKeys.TEXT_EXPANSIONS_JSON] = payload.textExpansionsJson
            p[PrefKeys.PERSONAL_DICT_JSON] = payload.personalDictionaryJson
            p[PrefKeys.WORD_BLACKLIST_JSON] = payload.wordBlacklistJson
            p[PrefKeys.FAVORITE_TOOLS_CSV] = payload.favoriteToolsCsv
            p[PrefKeys.EMOJI_SKIN_TONE] = payload.emojiSkinTone
        }
    }

    suspend fun resetSizing() {
        context.cornerstoneDataStore.edit { prefs ->
            prefs[PrefKeys.KEYBOARD_HEIGHT_SCALE] = 1.0f
            prefs[PrefKeys.BOTTOM_PADDING_DP] = 6f
            prefs[PrefKeys.KEYBOARD_MODE] = KeyboardMode.STANDARD.key
            prefs[PrefKeys.FLOATING_OFFSET_X] = 0.5f
            prefs[PrefKeys.FLOATING_BOTTOM_LIFT] = 42f
        }
    }
}
