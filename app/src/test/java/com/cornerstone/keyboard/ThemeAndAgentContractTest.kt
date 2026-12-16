package com.cornerstone.keyboard

import androidx.compose.ui.graphics.Color
import com.cornerstone.keyboard.agent.AgentHubClient
import com.cornerstone.keyboard.agent.AgentProfile
import com.cornerstone.keyboard.agent.AiFixEngine
import com.cornerstone.keyboard.agent.CustomAgentCodec
import com.cornerstone.keyboard.data.KeyboardSettings
import com.cornerstone.keyboard.data.LanguageId
import com.cornerstone.keyboard.data.LayoutId
import com.cornerstone.keyboard.data.SettingsBackupCodec
import com.cornerstone.keyboard.data.ThemeMode
import com.cornerstone.keyboard.dictation.DictationCoordinator
import com.cornerstone.keyboard.dictation.VoiceCommandParser
import com.cornerstone.keyboard.dictation.VoiceIntent
import com.cornerstone.keyboard.layout.FieldContext
import com.cornerstone.keyboard.layout.ImeActionKind
import com.cornerstone.keyboard.layout.KeyRole
import com.cornerstone.keyboard.layout.KeyboardLayouts
import com.cornerstone.keyboard.layout.KeyboardPage
import com.cornerstone.keyboard.theme.ThemeEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeAndAgentContractTest {

    @Test
    fun allDerivedPalettesMaintainReadableKeyContrast() {
        val palettes = listOf(
            ThemeEngine.deriveFromSeedColor(Color(0xFF3A7BD5), dark = true),
            ThemeEngine.deriveFromSeedColor(Color(0xFF3A7BD5), dark = false),
            ThemeEngine.deriveFromSeedColor(Color(0xFFD946EF), dark = true, amoled = true),
            ThemeEngine.cornerstoneNightPalette(),
            ThemeEngine.highContrastPalette(dark = true),
            ThemeEngine.highContrastPalette(dark = false),
        )
        for (p in palettes) {
            val keyContrast = ThemeEngine.contrastRatio(p.keyText, p.keySurface)
            assertTrue("Low key contrast ($keyContrast) for ${p.sourceLabel}", keyContrast >= 7.0)
            val actionContrast = ThemeEngine.contrastRatio(p.actionKeyText, p.actionKeySurface)
            assertTrue("Low action contrast ($actionContrast) for ${p.sourceLabel}", actionContrast >= 4.5)
        }
    }

    @Test
    fun hubBearerTokenIsNeverSentToCustomForeignAgentUrls() {
        val hubUrl = "http://100.66.151.50:8899/agentkey"
        val customUrl = "https://other.example.com/agent"
        val token = "secret-hub-token"

        val hubReq = AgentHubClient.buildAgentRequest(
            text = "hello",
            agentId = "kaori",
            targetEndpoint = hubUrl,
            hubEndpoint = hubUrl,
            hubBearerToken = token,
        )
        assertEquals("Bearer $token", hubReq.header("Authorization"))

        val customReq = AgentHubClient.buildAgentRequest(
            text = "hello",
            agentId = "my-custom",
            targetEndpoint = customUrl,
            hubEndpoint = hubUrl,
            hubBearerToken = token,
        )
        assertNull("Bearer token MUST NOT leak to foreign endpoints", customReq.header("Authorization"))
    }

    @Test
    fun autoConnectOrdersUsbLoopbackBeforeTailscale() {
        val ordered = AgentHubClient.orderCandidates(
            candidates = listOf("http://100.66.151.50:8899/agentkey", "http://127.0.0.1:8899/agentkey"),
            fallback = "https://example.com/agentkey",
        )
        assertEquals("http://127.0.0.1:8899/agentkey", ordered[0])
        assertEquals("http://100.66.151.50:8899/agentkey", ordered[1])
        assertEquals("https://example.com/agentkey", ordered[2])
    }

    @Test
    fun customAgentValidationAndSlugifyRejectCollisions() {
        assertEquals("my-helper", CustomAgentCodec.slugify("My Helper!"))
        val (kaoriSlug, kaoriErr) = CustomAgentCodec.validateNew("Kaori", emptyList())
        assertNull(kaoriSlug)
        assertNotNull(kaoriErr)

        val (jarvisSlug, jarvisErr) = CustomAgentCodec.validateNew("Jarvis", emptyList())
        assertNull(jarvisSlug)
        assertNotNull(jarvisErr)

        val existing = listOf(AgentProfile("writer", "Writer"))
        val (dupSlug, dupErr) = CustomAgentCodec.validateNew("Writer", existing)
        assertNull(dupSlug)
        assertNotNull(dupErr)

        val (okSlug, okErr) = CustomAgentCodec.validateNew("Code Reviewer", existing)
        assertEquals("code-reviewer", okSlug)
        assertNull(okErr)
    }

    @Test
    fun aiFixGuardrailsPreserveNegationProfanityDigitsAndGlossary() {
        // Negation flip must be rejected
        assertTrue(
            AiFixEngine.validateFix("I don't want that.", "I want that.") is AiFixEngine.GuardVerdict.Rejected
        )
        // Dropped profanity must be rejected
        assertTrue(
            AiFixEngine.validateFix("Fix the fucking bug.", "Fix the bug.") is AiFixEngine.GuardVerdict.Rejected
        )
        // Introduced profanity must be rejected
        assertTrue(
            AiFixEngine.validateFix("Fix the bug.", "Fix the fucking bug.") is AiFixEngine.GuardVerdict.Rejected
        )
        // Mutated digits must be rejected
        assertTrue(
            AiFixEngine.validateFix("Run at 144 fps.", "Run at 240 fps.") is AiFixEngine.GuardVerdict.Rejected
        )
        // Invented diacritic must be rejected
        assertTrue(
            AiFixEngine.validateFix("Meet at the cafe.", "Meet at the café.") is AiFixEngine.GuardVerdict.Rejected
        )
        // Clean fix preserving voice & profanity is accepted
        assertTrue(
            AiFixEngine.validateFix("im gonna fix the fucking bug tomorow.", "I'm gonna fix the fucking bug tomorrow.") is AiFixEngine.GuardVerdict.Accepted
        )
        // Offline polish fixes stutters, contractions, and product spellings
        val polished = AiFixEngine.offlineLocalPolish("im testing the the wispr flow on my razr.")
        assertEquals("I'm testing the Wispr Flow on my Razr.", polished)
    }

    @Test
    fun aiFixSentenceCapturePreservesAbbreviationsAndCountsEmojiCodePoints() {
        val cap = AiFixEngine.extractSentence("I met Mr. Smith yesterday. ")
        assertNotNull(cap)
        assertEquals("I met Mr. Smith yesterday.", cap!!.sentence)
        assertEquals(" ", cap.trailingWhitespace)
        assertTrue(AiFixEngine.isSafeToReplace("I met Mr. Smith yesterday. ", cap))
        assertFalse(AiFixEngine.isSafeToReplace("I met Mr. Smith yesterday. And", cap))

        val emojiCap = AiFixEngine.extractSentence("This keyboard rocks 🚀! ")
        assertNotNull(emojiCap)
        assertEquals(emojiCap!!.sentence.length, emojiCap.deleteCodePoints)
    }

    @Test
    fun voiceCommandParserRoutesCommandsAndAllLiveAgents() {
        assertEquals(VoiceIntent.NewLine, VoiceCommandParser.parse("New line."))
        assertEquals(VoiceIntent.DeleteLastVoiceCommit, VoiceCommandParser.parse("delete that"))
        assertEquals(VoiceIntent.SendAction, VoiceCommandParser.parse("Send it!"))

        val kaori = VoiceCommandParser.parse("Hey Kaori summarize my day")
        assertTrue(kaori is VoiceIntent.AskAgent)
        assertEquals("kaori", (kaori as VoiceIntent.AskAgent).agentAlias)

        val jarvis = VoiceCommandParser.parse("Hey Jarvis check my GPU temp")
        assertTrue(jarvis is VoiceIntent.AskAgent)
        assertEquals("jarvis", (jarvis as VoiceIntent.AskAgent).agentAlias)

        val claude = VoiceCommandParser.parse("Ok Claude rewrite this shorter")
        assertTrue(claude is VoiceIntent.AskAgent)
        assertEquals("claude", (claude as VoiceIntent.AskAgent).agentAlias)
    }

    @Test
    fun multiLanguageLayoutsIncludeExpectedScriptsAndGlobeKey() {
        val es = KeyboardLayouts.build(LayoutId.QWERTY, LanguageId.ES, multiLanguageEnabled = true, KeyboardPage.ALPHA, false, FieldContext.NORMAL, ImeActionKind.ENTER)
        assertTrue(es.rows.flatMap { it.keys }.any { it.label == "ñ" })
        assertTrue(es.rows.last().keys.any { it.role == KeyRole.LANGUAGE_SWITCH })

        val fr = KeyboardLayouts.build(LayoutId.QWERTY, LanguageId.FR, multiLanguageEnabled = true, KeyboardPage.ALPHA, false, FieldContext.NORMAL, ImeActionKind.ENTER)
        assertEquals(listOf("a", "z", "e", "r", "t", "y"), fr.rows.first().keys.take(6).map { it.label })

        val de = KeyboardLayouts.build(LayoutId.QWERTY, LanguageId.DE, multiLanguageEnabled = true, KeyboardPage.ALPHA, false, FieldContext.NORMAL, ImeActionKind.ENTER)
        assertTrue(de.rows.flatMap { it.keys }.any { it.label == "ß" })

        val ru = KeyboardLayouts.build(LayoutId.QWERTY, LanguageId.RU, multiLanguageEnabled = true, KeyboardPage.ALPHA, false, FieldContext.NORMAL, ImeActionKind.ENTER)
        assertEquals("й", ru.rows.first().keys.first().label)
    }

    @Test
    fun settingsBackupNeverExportsSecretsAndRoundTripsCleanly() {
        val secretSettings = KeyboardSettings(
            themeMode = ThemeMode.PHONE_AMOLED,
            enabledLanguages = listOf(LanguageId.EN_US, LanguageId.ES),
            agentHubToken = "ckh_SUPER_SECRET_TOKEN",
            pcDictationToken = "pc_SUPER_SECRET_TOKEN",
            giphyApiKey = "giphy_SECRET_KEY",
        )
        val exported = SettingsBackupCodec.export(secretSettings)
        assertFalse(exported.contains("SUPER_SECRET"))
        assertFalse(exported.contains("giphy_SECRET_KEY"))

        val decoded = SettingsBackupCodec.decode(exported)
        assertNotNull(decoded)
        assertEquals(ThemeMode.PHONE_AMOLED.key, decoded!!.themeMode)
        assertEquals(listOf("en_US", "es"), decoded.enabledLanguages)
    }

    @Test
    fun pcReplacementParserAndWavHeaderWorkCleanly() {
        val rules = AgentHubClient.parseReplacementLines("# comment\nwhisper flow -> Wispr Flow\nrazer => Razr\n")
        assertEquals("Wispr Flow", rules["whisper flow"])
        assertEquals("Razr", rules["razer"])

        val pcm = ByteArray(3200)
        val wav = DictationCoordinator.encodeWav16kMono(pcm)
        assertEquals(3244, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
    }
}
