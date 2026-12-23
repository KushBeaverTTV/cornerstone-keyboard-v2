package com.cornerstone.keyboard

import android.content.Context
import android.content.ContextWrapper
import com.cornerstone.keyboard.data.DictationBackendType
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.dictation.BannerAction
import com.cornerstone.keyboard.dictation.DictationCoordinator
import com.cornerstone.keyboard.dictation.DictationUiState
import com.cornerstone.keyboard.dictation.WisprFlowBridge
import com.cornerstone.keyboard.dictation.WisprTriggerResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationCoordinatorTest {
    private fun fixture(
        states: MutableList<DictationUiState>,
        clock: () -> Long,
        trigger: (Context, String, Boolean) -> WisprTriggerResult,
    ): Pair<DictationCoordinator, CoroutineScope> {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val coordinator = DictationCoordinator(
            context = ContextWrapper(null),
            scope = scope,
            onStateChange = { states.add(it) },
            onVoiceIntent = {},
            clockMs = clock,
            wisprTrigger = trigger,
        )
        return coordinator to scope
    }

    @Test
    fun privateFieldsBlockEveryBackendWithoutTriggeringWispr() {
        val states = mutableListOf<DictationUiState>()
        var triggerCalls = 0
        val (coordinator, scope) = fixture(
            states = states,
            clock = { 1_000L },
            trigger = { _, _, _ ->
                triggerCalls++
                WisprTriggerResult.AppLaunched
            },
        )
        try {
            for (backend in DictationBackendType.entries) {
                coordinator.onDictationButtonPressed(
                    KeyboardSettings(dictationBackend = backend),
                    isPrivateField = true,
                )
                val last = states.last()
                assertTrue("Expected a private-field banner for $backend", last is DictationUiState.StatusBanner)
                assertTrue((last as DictationUiState.StatusBanner).message.contains("private"))
            }
            assertEquals(0, triggerCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun externalSessionDebouncesRepeatTapsAndCancelsCleanly() {
        val states = mutableListOf<DictationUiState>()
        var now = 1_000L
        var triggerCalls = 0
        val (coordinator, scope) = fixture(
            states = states,
            clock = { now },
            trigger = { _, _, _ ->
                triggerCalls++
                WisprTriggerResult.AppLaunched
            },
        )
        try {
            val settings = KeyboardSettings()
            coordinator.onDictationButtonPressed(settings, isPrivateField = false)
            assertEquals(1, triggerCalls)
            assertTrue(states.last() is DictationUiState.ExternalActive)
            assertTrue(coordinator.isExternalActive())

            now += 100L
            coordinator.onDictationButtonPressed(settings, isPrivateField = false)
            assertEquals(1, triggerCalls)
            assertTrue(states.last() is DictationUiState.ExternalActive)

            coordinator.onDictationButtonPressed(settings, isPrivateField = true)
            assertTrue(coordinator.isExternalActive())
            assertTrue(states.last() is DictationUiState.ExternalActive)

            coordinator.onFieldChanged()
            assertTrue(coordinator.isExternalActive())
            assertTrue(states.last() is DictationUiState.ExternalActive)

            coordinator.clearBanner()
            assertFalse(coordinator.isExternalActive())
            now += 1_000L
            coordinator.onDictationButtonPressed(settings, isPrivateField = false)
            assertEquals(2, triggerCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bubbleDeepLinkExplainsTheRemainingUserStep() {
        val states = mutableListOf<DictationUiState>()
        val (coordinator, scope) = fixture(
            states = states,
            clock = { 1_000L },
            trigger = { _, _, _ ->
                WisprTriggerResult.Triggered(
                    method = WisprFlowBridge.WISPR_BUBBLE_DEEP_LINK_METHOD,
                    requiresUserCompletion = true,
                )
            },
        )
        try {
            coordinator.onDictationButtonPressed(KeyboardSettings(), isPrivateField = false)
            val last = states.last() as DictationUiState.ExternalActive
            assertTrue(last.message.contains("Go back"))
            assertTrue(last.message.contains("Flow Bubble"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun incognitoToggleToPrivateFieldBlocksDictationWithoutTrigger() {
        val states = mutableListOf<DictationUiState>()
        var triggerCalls = 0
        val (coordinator, scope) = fixture(
            states = states,
            clock = { 1_000L },
            trigger = { _, _, _ ->
                triggerCalls++
                WisprTriggerResult.AppLaunched
            },
        )
        try {
            val toggledSettings = KeyboardSettings(incognitoMode = true)
            coordinator.onDictationButtonPressed(toggledSettings, isPrivateField = true)
            assertEquals(0, triggerCalls)
            assertTrue(states.last() is DictationUiState.StatusBanner)
            assertFalse(coordinator.isExternalActive())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun wisprFailureOffersExplicitAndroidFallback() {
        val states = mutableListOf<DictationUiState>()
        val (coordinator, scope) = fixture(
            states = states,
            clock = { 1_000L },
            trigger = { _, _, _ -> WisprTriggerResult.NotInstalled },
        )
        try {
            coordinator.onDictationButtonPressed(KeyboardSettings(), isPrivateField = false)
            val last = states.last() as DictationUiState.StatusBanner
            assertEquals(BannerAction.USE_ANDROID_VOICE, last.actionKind)
            assertFalse(coordinator.isExternalActive())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pcDictationResolvesEndpointOffCallerThreadAndPostsTranscript() {
        val callerThread = Thread.currentThread()
        var resolverThread: Thread? = null
        var postedUrl: String? = null
        val intents = mutableListOf<com.cornerstone.keyboard.dictation.VoiceIntent>()
        val states = mutableListOf<DictationUiState>()
        val done = java.util.concurrent.CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Default)
        val coordinator = DictationCoordinator(
            context = ContextWrapper(null),
            scope = scope,
            onStateChange = { states.add(it) },
            onVoiceIntent = {
                intents.add(it)
                done.countDown()
            },
            hasAudioPermission = { true },
            pcEndpointResolver = { _, _, _ ->
                resolverThread = Thread.currentThread()
                "http://100.66.151.50:8787"
            },
            pcAudioRecorder = { ByteArray(640) { 1 } },
            pcTranscriptPoster = { url, _, _ ->
                postedUrl = url
                "hello from pc"
            },
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Unconfined,
        )
        try {
            coordinator.onDictationButtonPressed(
                KeyboardSettings(
                    dictationBackend = DictationBackendType.PC_BRIDGE,
                    pcDictationEndpoint = "http://100.66.151.50:8787",
                    pcDictationHosts = listOf("http://127.0.0.1:8787", "http://100.66.151.50:8787"),
                ),
                isPrivateField = false,
            )
            assertTrue("PC dictation job did not finish", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Endpoint resolver must not run on caller/main thread", resolverThread != null && resolverThread !== callerThread)
            assertEquals("http://100.66.151.50:8787", postedUrl)
            assertEquals(
                listOf(com.cornerstone.keyboard.dictation.VoiceIntent.CommitText("hello from pc")),
                intents,
            )
        } finally {
            scope.cancel()
        }
    }
}
