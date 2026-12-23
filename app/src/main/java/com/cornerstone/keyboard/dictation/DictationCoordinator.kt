package com.cornerstone.keyboard.dictation

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import com.cornerstone.keyboard.data.DictationBackendType
import com.cornerstone.keyboard.data.KeyboardSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit

sealed class DictationUiState {
    data object Idle : DictationUiState()
    data class Listening(val backendLabel: String, val partialText: String = "") : DictationUiState()
    data class Processing(val backendLabel: String) : DictationUiState()
    data class ExternalActive(val backendLabel: String, val message: String) : DictationUiState()
    data class StatusBanner(
        val message: String,
        val actionLabel: String? = null,
        val actionKind: BannerAction = BannerAction.NONE,
        val secondaryActionLabel: String? = null,
        val secondaryActionKind: BannerAction = BannerAction.NONE,
    ) : DictationUiState()
}

enum class BannerAction {
    NONE,
    OPEN_ACCESSIBILITY_SETTINGS,
    OPEN_WISPR_APP,
    OPEN_DICTATION_SETTINGS,
    USE_ANDROID_VOICE,
    USE_PC_DICTATION,
}

sealed class VoiceIntent {
    data class CommitText(val text: String) : VoiceIntent()
    data object NewLine : VoiceIntent()
    data object NewParagraph : VoiceIntent()
    data object DeleteLastVoiceCommit : VoiceIntent()
    data object SendAction : VoiceIntent()
    data class AskAgent(val agentAlias: String, val prompt: String) : VoiceIntent()
}

/**
 * Pure voice-command & voice-to-agent parser for internal dictation backends
 * (Android Speech / PC Dictation Bridge). Wispr Flow handles its own commands
 * and commits directly into the focused field.
 */
object VoiceCommandParser {

    private val AGENT_PREFIX = Regex(
        pattern = "^(?:hey|ok|yo)\\s+(kaori|jarvis|claude|codex|polish|kimi|aurora|prima|agent)[,:]?\\s+(.+)$",
        option = RegexOption.IGNORE_CASE,
    )

    fun parse(rawText: String, knownAgentAliases: Set<String> = emptySet()): VoiceIntent {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return VoiceIntent.CommitText("")

        return when (trimmed.lowercase(Locale.US).trimEnd('.', '!', '?')) {
            "new line", "newline" -> VoiceIntent.NewLine
            "new paragraph" -> VoiceIntent.NewParagraph
            "delete that", "scratch that", "undo that" -> VoiceIntent.DeleteLastVoiceCommit
            "send it", "send message" -> VoiceIntent.SendAction
            else -> {
                val builtIn = AGENT_PREFIX.matchEntire(trimmed)
                if (builtIn != null) {
                    return VoiceIntent.AskAgent(
                        agentAlias = builtIn.groupValues[1].lowercase(Locale.US),
                        prompt = builtIn.groupValues[2].trim(),
                    )
                }
                for (alias in knownAgentAliases) {
                    val cleanAlias = alias.trim().lowercase(Locale.US)
                    if (cleanAlias.isEmpty()) continue
                    val regex = Regex("^(?:hey|ok)\\s+${Regex.escape(cleanAlias)}[,:]?\\s+(.+)$", RegexOption.IGNORE_CASE)
                    val match = regex.matchEntire(trimmed)
                    if (match != null) {
                        return VoiceIntent.AskAgent(cleanAlias, match.groupValues[1].trim())
                    }
                }
                VoiceIntent.CommitText(trimmed)
            }
        }
    }
}

/**
 * Coordinates the pinned right-side dictation button across all backends:
 *  - [DictationBackendType.WISPR_FLOW] (DEFAULT): external Wispr ownership with explicit state.
 *  - [DictationBackendType.ANDROID_SPEECH]: built-in Android SpeechRecognizer fallback.
 *  - [DictationBackendType.SYSTEM_VOICE_IME]: switches to Android's system voice IME.
 *  - [DictationBackendType.PC_BRIDGE]: records 16 kHz mono WAV and posts to paired PC bridge.
 */
class DictationCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onStateChange: (DictationUiState) -> Unit,
    private val onVoiceIntent: (VoiceIntent) -> Unit,
    private val replacementsProvider: () -> Map<String, String> = { emptyMap() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val wisprTrigger: (Context, String, Boolean) -> WisprTriggerResult = { context, action, legacy ->
        WisprFlowBridge.triggerInstant(context, action, legacy)
    },
    private val hasAudioPermission: () -> Boolean = {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    },
    private val pcEndpointResolver: (List<String>, String, String) -> String = { hosts, fallback, token ->
        com.cornerstone.keyboard.agent.AgentHubClient.autoResolvePcDictationEndpoint(hosts, fallback, token)
    },
    private val pcAudioRecorder: (() -> ByteArray)? = null,
    private val pcTranscriptPoster: ((String, String, ByteArray) -> String?)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    private var speechRecognizer: SpeechRecognizer? = null
    private var pcRecordingJob: Job? = null
    private var activeInternalBackend: DictationBackendType? = null
    private val wisprSessions = WisprSessionController()
    private var holdStartedAtMs: Long = 0L
    @Volatile
    private var pcRecordingActive: Boolean = false
    private var currentState: DictationUiState = DictationUiState.Idle

    private val pcHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(55, TimeUnit.SECONDS)
        .build()

    fun isListeningOrBusy(): Boolean =
        currentState is DictationUiState.Listening ||
            currentState is DictationUiState.Processing ||
            wisprSessions.isActive

    fun isExternalActive(): Boolean = wisprSessions.isActive
    val externalGeneration: Long get() = wisprSessions.generation

    fun onDictationButtonPressed(settings: KeyboardSettings, isPrivateField: Boolean) {
        // No backend, including external Wispr, may record or inject into a private field.
        if (isPrivateField) {
            if (wisprSessions.isActive) {
                emitState(
                    DictationUiState.ExternalActive(
                        backendLabel = "Wispr Flow",
                        message = "Private field — stop Wispr, then tap this banner to type",
                    )
                )
            } else {
                cancelAll()
                emitState(DictationUiState.StatusBanner("Dictation disabled in private/password fields"))
            }
            return
        }

        if (currentState is DictationUiState.Processing) {
            cancelAll()
            return
        }
        if (currentState is DictationUiState.Listening) {
            stopActiveInternalDictation(settings)
            return
        }

        if (settings.dictationBackend == DictationBackendType.WISPR_FLOW) {
            when (wisprSessions.tryStart(clockMs())) {
                WisprStartDecision.START -> handleWisprTrigger(settings)
                WisprStartDecision.ALREADY_ACTIVE -> emitState(
                    DictationUiState.ExternalActive(
                        backendLabel = "Wispr Flow",
                        message = "Wispr Flow is already active — stop it in Wispr, then tap this banner to type",
                    )
                )
                WisprStartDecision.DEBOUNCED -> emitState(
                    DictationUiState.StatusBanner("Wispr Flow is starting…")
                )
            }
            return
        }

        // Changing to an internal backend explicitly ends Cornerstone's external session state.
        if (currentState is DictationUiState.ExternalActive) cancelAll()
        when (settings.dictationBackend) {
            DictationBackendType.WISPR_FLOW -> Unit // handled above
            DictationBackendType.ANDROID_SPEECH -> startAndroidSpeech()
            DictationBackendType.SYSTEM_VOICE_IME -> switchToSystemVoiceIme()
            DictationBackendType.PC_BRIDGE -> startPcBridgeRecording(settings)
        }
    }

    /** Optional Hold-to-Talk press-down handler on the right-side Flow pill. */
    fun onDictationHoldStart(settings: KeyboardSettings, isPrivateField: Boolean) {
        holdStartedAtMs = clockMs()
        if (currentState is DictationUiState.Listening || currentState is DictationUiState.Processing) return
        onDictationButtonPressed(settings, isPrivateField)
    }

    /** Optional Hold-to-Talk release handler: cleanly finishes recording when released. */
    fun onDictationHoldEnd(settings: KeyboardSettings, isPrivateField: Boolean) {
        val heldMs = (clockMs() - holdStartedAtMs).coerceAtLeast(0L)
        holdStartedAtMs = 0L
        if (isPrivateField) return
        if (currentState is DictationUiState.Listening) {
            stopActiveInternalDictation(settings)
            return
        }
        if (settings.dictationBackend == DictationBackendType.WISPR_FLOW &&
            wisprSessions.isActive &&
            settings.wisprLegacyBubbleTap &&
            heldMs >= HOLD_TO_TALK_MIN_STOP_MS
        ) {
            if (WisprFlowBridge.stopLegacyBubbleIfVisible()) {
                emitState(
                    DictationUiState.ExternalActive(
                        backendLabel = "Wispr Flow",
                        message = "Wispr finishing — tap Type when ready",
                    )
                )
            }
        }
    }

    /** Preserve external ownership across fields; stop only Cornerstone's internal engines. */
    fun onFieldChanged() {
        if (wisprSessions.isActive) {
            emitState(
                DictationUiState.ExternalActive(
                    backendLabel = "Wispr Flow",
                    message = "Wispr may still be active — stop it in Wispr, then tap this banner to type",
                )
            )
        } else {
            cancelAll()
        }
    }

    /** Start an explicit user-selected fallback without silently recording audio. */
    fun startFallback(
        backend: DictationBackendType,
        settings: KeyboardSettings,
        isPrivateField: Boolean,
    ) {
        cancelAll()
        onDictationButtonPressed(settings.copy(dictationBackend = backend), isPrivateField)
    }

    fun cancelAll() {
        // There is no verified public Wispr stop API. This clears Cornerstone's ownership state;
        // the external app remains responsible for stopping its own recording session.
        wisprSessions.cancel()
        activeInternalBackend = null
        pcRecordingActive = false
        pcRecordingJob?.cancel()
        pcRecordingJob = null
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Throwable) {
        }
        speechRecognizer = null
        emitState(DictationUiState.Idle)
    }

    fun clearBanner() {
        when (currentState) {
            is DictationUiState.StatusBanner -> emitState(DictationUiState.Idle)
            is DictationUiState.ExternalActive -> {
                // The user explicitly dismissed the ownership banner after stopping Wispr.
                wisprSessions.cancel()
                emitState(DictationUiState.Idle)
            }
            else -> Unit
        }
    }

    private fun handleWisprTrigger(settings: KeyboardSettings) {
        val result = wisprTrigger(
            context,
            settings.wisprCustomIntentAction,
            settings.wisprLegacyBubbleTap,
        )
        when (result) {
            is WisprTriggerResult.Triggered -> emitState(
                DictationUiState.ExternalActive(
                    backendLabel = "Wispr Flow",
                    message = when {
                        result.method == WisprFlowBridge.WISPR_BUBBLE_DEEP_LINK_METHOD ->
                            "Go back, then tap the Flow Bubble; tap this banner to type"
                        result.requiresUserCompletion ->
                            "Wispr intent sent — finish there, then tap this banner to type"
                        else -> "Wispr triggered — stop there, then tap this banner to type"
                    },
                )
            )
            WisprTriggerResult.AppLaunched -> emitState(
                DictationUiState.ExternalActive(
                    backendLabel = "Wispr Flow",
                    message = "Wispr opened — finish setup there, then tap this banner to type",
                )
            )
            WisprTriggerResult.NotInstalled -> wisprTriggerFailed("Wispr Flow not installed", settings)
            WisprTriggerResult.BridgeNotEnabled -> wisprTriggerFailed(
                "Legacy Wispr Link is disconnected; enable it in Settings or switch voice",
                settings,
            )
            WisprTriggerResult.BubbleNotVisible -> wisprTriggerFailed(
                "Wispr bubble isn't visible right now",
                settings,
            )
            is WisprTriggerResult.Failed -> wisprTriggerFailed(
                "Wispr Flow could not start: ${result.reason}",
                settings,
            )
        }
    }

    private fun hasPcBridgeConfig(settings: KeyboardSettings): Boolean {
        if (settings.pcDictationToken.isBlank()) return false
        return (settings.pcDictationHosts + settings.pcDictationEndpoint)
            .map { it.trim() }
            .any { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun wisprTriggerFailed(message: String, settings: KeyboardSettings) {
        wisprSessions.onTriggerFailed()
        val offerPc = hasPcBridgeConfig(settings)
        emitState(
            DictationUiState.StatusBanner(
                message = message,
                actionLabel = "Use Android Voice",
                actionKind = BannerAction.USE_ANDROID_VOICE,
                secondaryActionLabel = if (offerPc) "Use PC Voice" else null,
                secondaryActionKind = if (offerPc) BannerAction.USE_PC_DICTATION else BannerAction.NONE,
            )
        )
    }

    private fun switchToSystemVoiceIme() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (imm == null) {
            emitState(DictationUiState.StatusBanner("System voice switcher unavailable"))
            return
        }
        val hasVoiceIme = imm.enabledInputMethodList.any { info ->
            (0 until info.subtypeCount).any { idx -> info.getSubtypeAt(idx).mode == "voice" }
        }
        if (!hasVoiceIme) {
            emitState(DictationUiState.StatusBanner("No system voice keyboard enabled"))
            return
        }
        imm.showInputMethodPicker()
    }

    private fun startAndroidSpeech() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            emitState(
                DictationUiState.StatusBanner(
                    message = "Grant microphone permission in Settings",
                    actionLabel = "Open Settings",
                    actionKind = BannerAction.OPEN_DICTATION_SETTINGS,
                )
            )
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            emitState(DictationUiState.StatusBanner("No Android speech recognizer available"))
            return
        }

        cancelAll()
        activeInternalBackend = DictationBackendType.ANDROID_SPEECH
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                emitState(DictationUiState.Listening("Voice"))
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                emitState(DictationUiState.Processing("Voice"))
            }
            override fun onError(error: Int) {
                activeInternalBackend = null
                emitState(
                    DictationUiState.StatusBanner(
                        message = "Voice recognition stopped: ${speechErrorMessage(error)}",
                        actionLabel = "Settings",
                        actionKind = BannerAction.OPEN_DICTATION_SETTINGS,
                    )
                )
            }
            override fun onResults(results: Bundle?) {
                val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                activeInternalBackend = null
                emitState(DictationUiState.Idle)
                if (best.isNotBlank()) {
                    // Android Speech output is raw: spoken punctuation + synced replacements first
                    onVoiceIntent(VoiceCommandParser.parse(DictationTextCleaner.clean(best, replacementsProvider())))
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (partial.isNotBlank()) {
                    emitState(DictationUiState.Listening("Voice", partial))
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        emitState(DictationUiState.Listening("Voice"))
        recognizer.startListening(intent)
    }

    private fun startPcBridgeRecording(settings: KeyboardSettings) {
        if (!hasAudioPermission()) {
            emitState(
                DictationUiState.StatusBanner(
                    message = "Grant microphone permission for PC dictation",
                    actionLabel = "Settings",
                    actionKind = BannerAction.OPEN_DICTATION_SETTINGS,
                )
            )
            return
        }
        val hasEndpointConfig = (settings.pcDictationHosts + settings.pcDictationEndpoint)
            .map { it.trim() }
            .any { it.startsWith("http://") || it.startsWith("https://") }
        if (!hasEndpointConfig) {
            emitState(
                DictationUiState.StatusBanner(
                    message = "PC Dictation Bridge not configured — check Settings",
                    actionLabel = "Settings",
                    actionKind = BannerAction.OPEN_DICTATION_SETTINGS,
                )
            )
            return
        }

        cancelAll()
        activeInternalBackend = DictationBackendType.PC_BRIDGE
        pcRecordingActive = true
        emitState(DictationUiState.Listening("PC Quality (tap mic to finish)"))
        pcRecordingJob = scope.launch(ioDispatcher) {
            // Resolve USB/Tailscale off the main thread while audio records so tapping mic never
            // triggers NetworkOnMainThreadException or stalls on USB-first probing.
            val endpointDeferred = async(ioDispatcher) {
                pcEndpointResolver(
                    settings.pcDictationHosts,
                    settings.pcDictationEndpoint,
                    settings.pcDictationToken,
                ).trim().trimEnd('/')
            }
            val pcm = pcAudioRecorder?.invoke() ?: recordMono16kPcm()
            pcRecordingActive = false
            if (!isActive) {
                endpointDeferred.cancel()
                return@launch
            }
            if (pcm.isEmpty()) {
                endpointDeferred.cancel()
                withContext(mainDispatcher) {
                    activeInternalBackend = null
                    emitState(DictationUiState.StatusBanner("Could not capture audio"))
                }
                return@launch
            }
            withContext(mainDispatcher) {
                emitState(DictationUiState.Processing("PC Quality"))
            }
            val resolvedEndpoint = endpointDeferred.await()
            if (!isActive) return@launch
            if (!resolvedEndpoint.startsWith("http://") && !resolvedEndpoint.startsWith("https://")) {
                withContext(mainDispatcher) {
                    activeInternalBackend = null
                    emitState(
                        DictationUiState.StatusBanner(
                            message = "PC Dictation Bridge not reachable — check Tailscale/USB",
                            actionLabel = "Settings",
                            actionKind = BannerAction.OPEN_DICTATION_SETTINGS,
                        )
                    )
                }
                return@launch
            }
            val wav = encodeWav16kMono(pcm)
            val transcript = pcTranscriptPoster?.invoke(resolvedEndpoint, settings.pcDictationToken, wav)
                ?: postWavToPcBridge(resolvedEndpoint, settings.pcDictationToken, wav)
            if (!isActive) return@launch
            withContext(mainDispatcher) {
                activeInternalBackend = null
                emitState(DictationUiState.Idle)
                if (!transcript.isNullOrBlank()) {
                    onVoiceIntent(VoiceCommandParser.parse(transcript))
                } else {
                    emitState(DictationUiState.StatusBanner("PC dictation failed — check Tailscale/bridge"))
                }
            }
        }
    }

    private fun stopActiveInternalDictation(settings: KeyboardSettings) {
        when (activeInternalBackend ?: settings.dictationBackend) {
            DictationBackendType.ANDROID_SPEECH -> {
                try {
                    speechRecognizer?.stopListening()
                } catch (_: Throwable) {
                    activeInternalBackend = null
                    emitState(DictationUiState.Idle)
                }
            }
            DictationBackendType.PC_BRIDGE -> {
                pcRecordingActive = false
            }
            else -> cancelAll()
        }
    }

    @Suppress("MissingPermission")
    private fun recordMono16kPcm(): ByteArray {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2,
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return ByteArray(0)
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(minBuf)
        val maxBytes = sampleRate * 2 * 60 // 60s hard cap
        try {
            recorder.startRecording()
            while (pcRecordingActive && out.size() < maxBytes) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0) out.write(buf, 0, read)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "AudioRecord loop failed", e)
        } finally {
            try {
                recorder.stop()
            } catch (_: Throwable) {
            }
            recorder.release()
        }
        return out.toByteArray()
    }

    private fun postWavToPcBridge(baseUrl: String, token: String, wav: ByteArray): String? {
        return try {
            val url = when {
                baseUrl.endsWith("/v1/transcribe") -> baseUrl
                baseUrl.endsWith("/v1") -> "$baseUrl/transcribe"
                else -> "$baseUrl/v1/transcribe"
            }
            val body = wav.toRequestBody("audio/wav".toMediaType())
            val reqBuilder = Request.Builder().url(url).post(body)
            if (token.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer $token")
            }
            pcHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body?.string().orEmpty()
                val json = JSONObject(raw)
                json.optString("text").ifBlank { json.optString("transcript") }.trim()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "PC bridge request failed", e)
            null
        }
    }

    private fun emitState(state: DictationUiState) {
        currentState = state
        onStateChange(state)
    }

    companion object {
        private const val TAG = "DictationCoordinator"
        const val HOLD_TO_TALK_MIN_STOP_MS = 350L

        fun speechErrorMessage(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "audio error"
            SpeechRecognizer.ERROR_CLIENT -> "client error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "microphone permission denied"
            SpeechRecognizer.ERROR_NETWORK -> "network error"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout"
            SpeechRecognizer.ERROR_NO_MATCH -> "no speech matched"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer is busy"
            SpeechRecognizer.ERROR_SERVER -> "recognition service error"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech heard"
            else -> "error $error"
        }

        fun encodeWav16kMono(pcm16Le: ByteArray): ByteArray {
            val totalDataLen = pcm16Le.size + 36
            val byteRate = 16000 * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(totalDataLen)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM chunk size
                putShort(1) // PCM format
                putShort(1) // Mono
                putInt(16000) // Sample rate
                putInt(byteRate)
                putShort(2) // Block align
                putShort(16) // Bits per sample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(pcm16Le.size)
            }.array()
            return header + pcm16Le
        }
    }
}
