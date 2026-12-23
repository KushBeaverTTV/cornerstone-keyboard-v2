package com.cornerstone.keyboard.agent

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.min

@Serializable
data class AgentProfile(
    val id: String,
    val name: String,
    val role: String = "",
    val systemPrompt: String = "",
    val customEndpoint: String = "",
    val isBuiltIn: Boolean = false,
)

data class AgentLiveStatus(
    val id: String,
    val name: String,
    val role: String,
    val online: Boolean,
)

data class HubActionOption(
    val id: String,
    val label: String,
    val promptPrefix: String,
)

@Serializable
data class AgentTurn(
    val fromUser: Boolean,
    val text: String,
    val label: String,
    val isError: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class AgentPromptRequest(
    val agentId: String,
    val label: String,
    val promptPrefix: String,
    val userText: String,
    val draftDeleteCodePoints: Int = 0,
    val wholeField: Boolean = false,
    val customEndpoint: String = "",
    val customSystemPrompt: String = "",
)

sealed class AgentCallResult {
    data class Success(val answer: String) : AgentCallResult()
    data object Timeout : AgentCallResult()
    data class HttpError(val code: Int) : AgentCallResult()
    data object ParseError : AgentCallResult()
    data object NetworkError : AgentCallResult()
    data object BadUrl : AgentCallResult()
    data object MissingConfig : AgentCallResult()
}

data class PcDictationProfileSync(
    val revision: Int,
    val vocabularyWords: List<String>,
    val replacements: Map<String, String>,
)

object AgentDefaults {
    const val DEFAULT_AGENT_ID = "kaori"

    val builtInAgents: List<AgentProfile> = listOf(
        AgentProfile("kaori", "Kaori", "Personal Hermes agent (persistent memory)", isBuiltIn = true),
        AgentProfile("jarvis", "Jarvis", "Cornerstone PC assistant (live PC vitals)", isBuiltIn = true),
        AgentProfile("claude", "Claude", "Sharp writing, rewrites, summaries", isBuiltIn = true),
        AgentProfile("codex", "Codex", "Code & technical assistant", isBuiltIn = true),
        AgentProfile("polish", "Quick Polish", "Local Qwen 4 / fast Haiku polish", isBuiltIn = true),
    )

    val draftOptions: List<HubActionOption> = listOf(
        HubActionOption("ask", "Ask about my draft", "Here is my draft. Answer any question in it, or respond to it:\n\n"),
        HubActionOption("improve", "Improve draft", "Improve this draft, keeping my voice and intent. Return only the improved text:\n\n"),
        HubActionOption("pro", "Rewrite — professional", "Rewrite this in a professional tone. Return only the rewritten text:\n\n"),
        HubActionOption("casual", "Rewrite — casual", "Rewrite this in a casual, friendly tone. Return only the rewritten text:\n\n"),
        HubActionOption("summarize", "Summarize", "Summarize this briefly:\n\n"),
        HubActionOption("reply", "Draft a reply", "Draft a reply to this message in my voice, returning only the reply:\n\n"),
        HubActionOption("continue", "Continue writing", "Continue this text seamlessly for 1–3 sentences, returning only the continuation:\n\n"),
    )

    fun translatePrefix(language: String): String =
        "Translate this to $language, returning only the translation:\n\n"
}

object CustomAgentCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(raw: String): List<AgentProfile> {
        if (raw.isBlank()) return emptyList()
        return try {
            json.decodeFromString<List<AgentProfile>>(raw)
                .filter { it.id.isNotBlank() && it.name.isNotBlank() }
                .map { it.copy(isBuiltIn = false) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun serialize(agents: List<AgentProfile>): String =
        json.encodeToString(agents.filterNot { it.isBuiltIn })

    fun slugify(name: String): String =
        name.trim()
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')

    fun validateNew(name: String, existing: List<AgentProfile>): Pair<String?, String?> {
        if (name.isBlank()) return null to "Name can't be blank"
        val slug = slugify(name)
        if (slug.isBlank()) return null to "Name needs at least one letter or digit"
        val taken = (AgentDefaults.builtInAgents + existing).map { it.id }.toSet()
        if (slug in taken) return null to "An agent named \"$slug\" already exists"
        return slug to null
    }
}

class AgentThreadStore(context: Context) {
    private val file = File(context.filesDir, "cornerstone-agent-threads.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val threads = mutableMapOf<String, MutableList<AgentTurn>>()
    private var loaded = false

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        try {
            val map = json.decodeFromString<Map<String, List<AgentTurn>>>(file.readText(Charsets.UTF_8))
            threads.clear()
            map.forEach { (k, v) -> threads[k] = v.takeLast(MAX_TURNS).toMutableList() }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to read persisted threads", e)
        }
    }

    @Synchronized
    fun turnsFor(agentId: String): List<AgentTurn> {
        ensureLoaded()
        return threads[agentId]?.toList().orEmpty()
    }

    @Synchronized
    fun append(agentId: String, turn: AgentTurn) {
        ensureLoaded()
        val list = threads.getOrPut(agentId) { mutableListOf() }
        list.add(turn)
        while (list.size > MAX_TURNS) list.removeAt(0)
        persistLocked()
    }

    @Synchronized
    fun replaceLastAgentTurn(agentId: String, replacement: AgentTurn) {
        ensureLoaded()
        val list = threads.getOrPut(agentId) { mutableListOf() }
        val idx = list.indexOfLast { !it.fromUser }
        if (idx >= 0) list[idx] = replacement else list.add(replacement)
        persistLocked()
    }

    @Synchronized
    fun clear(agentId: String) {
        ensureLoaded()
        threads.remove(agentId)
        persistLocked()
    }

    @Synchronized
    fun recentContextBlock(agentId: String, maxExchanges: Int = 6): String? {
        val turns = turnsFor(agentId).filterNot { it.isError }.takeLast(maxExchanges * 2)
        if (turns.isEmpty()) return null
        return buildString {
            appendLine("Recent conversation:")
            turns.forEach { t ->
                val speaker = if (t.fromUser) "User" else "Assistant"
                appendLine("$speaker: ${t.text.take(280)}")
            }
        }.trim()
    }

    private fun persistLocked() {
        try {
            val snapshot = threads.mapValues { it.value.toList() }
            file.writeText(json.encodeToString(snapshot), Charsets.UTF_8)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to persist threads", e)
        }
    }

    companion object {
        private const val TAG = "AgentThreadStore"
        private const val MAX_TURNS = 40
    }
}

/**
 * Clean-room HTTP client + multi-host AutoConnect for Cornerstone Keyboard Hub
 * and PC Dictation Bridge.
 *
 * Security invariant:
 * The hub Bearer token is ONLY attached to requests targeting one of the paired hub
 * endpoints — NEVER to custom/foreign agent URLs.
 */
object AgentHubClient {

    @Serializable
    private data class AgentWirePayload(val text: String, val agent: String)

    @Serializable
    private data class FixWirePayload(val text: String)

    private val wireJson = Json { ignoreUnknownKeys = true }

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .callTimeout(3000, TimeUnit.MILLISECONDS)
        .build()

    private val statusClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val promptClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(195, TimeUnit.SECONDS)
        .build()

    private val fixClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    @Volatile
    var resolvedHubEndpoint: String? = null
        private set

    @Volatile
    var resolvedPcDictationEndpoint: String? = null
        private set

    fun baseUrlFromEndpoint(endpoint: String): String =
        endpoint.trim().trimEnd('/').removeSuffix("/agentkey")

    fun statusEndpointFromHub(hubEndpoint: String): String =
        "${baseUrlFromEndpoint(hubEndpoint)}/agents"

    fun fixEndpointFromHub(hubEndpoint: String): String =
        "${baseUrlFromEndpoint(hubEndpoint)}/fix"

    fun healthEndpointFromHub(hubEndpoint: String): String =
        "${baseUrlFromEndpoint(hubEndpoint)}/health"

    fun streamEndpointFromHub(hubEndpoint: String): String =
        "${baseUrlFromEndpoint(hubEndpoint)}/agentkey/stream"

    /**
     * Auto-connect: probes candidate hub endpoints in priority order (USB loopback
     * `127.0.0.1` first, then Tailscale IP) and caches the live reachable endpoint.
     */
    fun autoResolveHubEndpoint(candidates: List<String>, fallback: String): String {
        val ordered = orderCandidates(candidates, fallback)
        if (ordered.isEmpty()) return ""
        for (candidate in ordered) {
            if (probeHealth(healthEndpointFromHub(candidate))) {
                resolvedHubEndpoint = candidate
                return candidate
            }
        }
        return resolvedHubEndpoint ?: ordered.first()
    }

    fun autoResolvePcDictationEndpoint(candidates: List<String>, fallback: String, token: String): String {
        val ordered = orderCandidates(candidates, fallback)
        if (ordered.isEmpty()) return ""
        for (candidate in ordered) {
            val url = "${candidate.trimEnd('/')}/v1/health"
            if (probeHealth(url, bearerToken = token)) {
                resolvedPcDictationEndpoint = candidate
                return candidate
            }
        }
        return resolvedPcDictationEndpoint ?: ordered.first()
    }

    fun orderCandidates(candidates: List<String>, fallback: String): List<String> {
        val all = buildList {
            candidates.forEach { if (it.isNotBlank()) add(it.trim().trimEnd('/')) }
            if (fallback.isNotBlank()) add(fallback.trim().trimEnd('/'))
        }.distinct()
        // USB adb reverse (127.0.0.1 / localhost) first for lowest latency, then Tailscale
        return all.sortedBy { url ->
            when {
                url.contains("127.0.0.1") || url.contains("localhost") -> 0
                url.contains("://100.") -> 1
                else -> 2
            }
        }
    }

    /** True when the PC hub answers right now. */
    fun isHubReachable(candidates: List<String>, fallback: String): Boolean =
        orderCandidates(candidates, fallback).any { candidate ->
            probeHealth(healthEndpointFromHub(candidate)).also { if (it) resolvedHubEndpoint = candidate }
        }

    fun clipEndpointFromHub(hubEndpoint: String): String = "${baseUrlFromEndpoint(hubEndpoint)}/clip"

    /** Text on the PC clipboard. Only ever called from a tap on "Paste from PC". */
    fun fetchPcClipboard(hubEndpoint: String, token: String, hosts: List<String>): AgentCallResult =
        clipCall(hubEndpoint, token, hosts) { get() }

    /** Put [text] on the PC clipboard. Only ever called from a tap on "to PC". */
    fun sendToPcClipboard(text: String, hubEndpoint: String, token: String, hosts: List<String>): AgentCallResult =
        clipCall(hubEndpoint, token, hosts) {
            post(wireJson.encodeToString(FixWirePayload(text)).toRequestBody("application/json; charset=utf-8".toMediaType()))
        }

    private fun clipCall(
        hubEndpoint: String,
        token: String,
        hosts: List<String>,
        method: Request.Builder.() -> Request.Builder,
    ): AgentCallResult {
        if (token.isBlank()) return AgentCallResult.MissingConfig
        val hub = autoResolveHubEndpoint(hosts, hubEndpoint)
        if (hub.isBlank()) return AgentCallResult.MissingConfig
        val req = Request.Builder().url(clipEndpointFromHub(hub)).method()
            .header("Authorization", "Bearer ${token.trim()}")
            .build()
        return executeAnswerCall(statusClient, req)
    }

    private fun probeHealth(url: String, bearerToken: String = ""): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        return try {
            val b = Request.Builder().url(url).get()
            if (bearerToken.isNotBlank()) b.header("Authorization", "Bearer ${bearerToken.trim()}")
            probeClient.newCall(b.build()).execute().use { it.isSuccessful }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Returns true when [targetEndpoint] differs from the paired hub endpoints.
     * Foreign endpoints NEVER receive the hub Bearer token.
     */
    fun isForeignEndpoint(
        targetEndpoint: String,
        hubEndpoint: String,
        knownHubEndpoints: List<String> = emptyList(),
    ): Boolean {
        val target = targetEndpoint.trim().trimEnd('/')
        if (target.isEmpty()) return false
        val trusted = (knownHubEndpoints + hubEndpoint)
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .toSet()
        if (trusted.isEmpty()) return true
        return target !in trusted
    }

    fun buildAgentRequest(
        text: String,
        agentId: String,
        targetEndpoint: String,
        hubEndpoint: String,
        hubBearerToken: String,
        knownHubEndpoints: List<String> = emptyList(),
    ): Request {
        val payload = wireJson.encodeToString(AgentWirePayload(text = text, agent = agentId))
            .toRequestBody("application/json; charset=utf-8".toMediaType())

        val builder = Request.Builder()
            .url(targetEndpoint.trim())
            .post(payload)

        if (!isForeignEndpoint(targetEndpoint, hubEndpoint, knownHubEndpoints) && hubBearerToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${hubBearerToken.trim()}")
        }
        return builder.build()
    }

    fun fetchStatuses(hubEndpoint: String, candidates: List<String> = emptyList()): Map<String, AgentLiveStatus>? {
        val resolved = autoResolveHubEndpoint(candidates, hubEndpoint)
        if (!resolved.startsWith("http://") && !resolved.startsWith("https://")) return null
        val url = statusEndpointFromHub(resolved)
        return try {
            val req = Request.Builder().url(url).get().build()
            statusClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                val agents = JSONObject(body).optJSONObject("agents") ?: return null
                buildMap {
                    val keys = agents.keys()
                    while (keys.hasNext()) {
                        val id = keys.next()
                        val obj = agents.optJSONObject(id) ?: continue
                        put(
                            id,
                            AgentLiveStatus(
                                id = id,
                                name = obj.optString("name").ifBlank { id.replaceFirstChar { it.uppercaseChar() } },
                                role = obj.optString("role"),
                                online = obj.optBoolean("online", false),
                            )
                        )
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun sendPrompt(
        composedText: String,
        agentId: String,
        targetEndpoint: String,
        hubEndpoint: String,
        hubBearerToken: String,
        knownHubEndpoints: List<String> = emptyList(),
        shortTimeout: Boolean = false,
    ): AgentCallResult {
        val isCustom = targetEndpoint.isNotBlank() && isForeignEndpoint(targetEndpoint, hubEndpoint, knownHubEndpoints)
        val url = if (isCustom) {
            targetEndpoint.trim()
        } else {
            autoResolveHubEndpoint(knownHubEndpoints, hubEndpoint)
        }
        if (url.isBlank()) return AgentCallResult.MissingConfig
        val req = try {
            buildAgentRequest(
                text = composedText,
                agentId = agentId,
                targetEndpoint = url,
                hubEndpoint = url,
                hubBearerToken = hubBearerToken,
                knownHubEndpoints = knownHubEndpoints + hubEndpoint + url,
            )
        } catch (_: IllegalArgumentException) {
            return AgentCallResult.BadUrl
        }
        // Re-verify foreign guard explicitly when targetEndpoint was custom
        val finalReq = if (isCustom) {
            req.newBuilder().removeHeader("Authorization").build()
        } else {
            req
        }

        val client = if (shortTimeout) fixClient else promptClient
        return executeAnswerCall(client, finalReq)
    }

    /**
     * Streams tokens live from the paired PC hub's `POST /agentkey/stream` SSE endpoint,
     * invoking [onDelta] with the growing answer on each chunk.
     * Falls back cleanly to standard [sendPrompt] for custom/foreign URLs or older hubs (HTTP 404).
     * Never sends the hub Bearer token to a foreign endpoint.
     */
    fun streamPrompt(
        composedText: String,
        agentId: String,
        targetEndpoint: String,
        hubEndpoint: String,
        hubBearerToken: String,
        knownHubEndpoints: List<String> = emptyList(),
        onDelta: (accumulatedText: String) -> Unit,
    ): AgentCallResult {
        val isCustom = targetEndpoint.isNotBlank() && isForeignEndpoint(targetEndpoint, hubEndpoint, knownHubEndpoints)
        if (isCustom) {
            val res = sendPrompt(
                composedText = composedText,
                agentId = agentId,
                targetEndpoint = targetEndpoint,
                hubEndpoint = hubEndpoint,
                hubBearerToken = hubBearerToken,
                knownHubEndpoints = knownHubEndpoints,
            )
            if (res is AgentCallResult.Success) onDelta(res.answer)
            return res
        }
        val resolvedHub = autoResolveHubEndpoint(knownHubEndpoints, hubEndpoint)
        if (resolvedHub.isBlank()) return AgentCallResult.MissingConfig
        val streamUrl = streamEndpointFromHub(resolvedHub)
        val payload = wireJson.encodeToString(AgentWirePayload(text = composedText, agent = agentId))
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = try {
            val b = Request.Builder()
                .url(streamUrl)
                .header("Accept", "text/event-stream")
                .post(payload)
            if (hubBearerToken.isNotBlank()) {
                b.header("Authorization", "Bearer ${hubBearerToken.trim()}")
            }
            b.build()
        } catch (_: IllegalArgumentException) {
            return AgentCallResult.BadUrl
        }

        return try {
            promptClient.newCall(req).execute().use { resp ->
                if (resp.code == 404 || resp.code == 405) {
                    val fallback = sendPrompt(
                        composedText = composedText,
                        agentId = agentId,
                        targetEndpoint = resolvedHub,
                        hubEndpoint = resolvedHub,
                        hubBearerToken = hubBearerToken,
                        knownHubEndpoints = knownHubEndpoints,
                    )
                    if (fallback is AgentCallResult.Success) onDelta(fallback.answer)
                    return fallback
                }
                if (!resp.isSuccessful) return AgentCallResult.HttpError(resp.code)
                val reader = resp.body?.charStream()?.buffered() ?: return AgentCallResult.ParseError
                val acc = StringBuilder()
                var finalAnswer: String? = null
                var streamError: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    when (val ev = AgentSseParser.parseLine(line)) {
                        is AgentSseEvent.Delta -> {
                            acc.append(ev.text)
                            onDelta(acc.toString())
                        }
                        is AgentSseEvent.Done -> {
                            finalAnswer = ev.answer
                            if (ev.answer.isNotBlank()) onDelta(ev.answer)
                        }
                        is AgentSseEvent.Error -> {
                            streamError = ev.message
                        }
                        null -> Unit
                    }
                }
                val answer = (finalAnswer ?: acc.toString()).trim()
                when {
                    answer.isNotBlank() -> AgentCallResult.Success(answer)
                    !streamError.isNullOrBlank() -> AgentCallResult.HttpError(502)
                    else -> AgentCallResult.ParseError
                }
            }
        } catch (_: SocketTimeoutException) {
            AgentCallResult.Timeout
        } catch (_: IOException) {
            AgentCallResult.NetworkError
        } catch (_: Throwable) {
            AgentCallResult.NetworkError
        }
    }

    /**
     * Calls the dedicated fast `/fix` endpoint on the paired PC hub.
     */
    fun sendSentenceFix(
        sentence: String,
        hubEndpoint: String,
        hubBearerToken: String,
        knownHubEndpoints: List<String> = emptyList(),
    ): AgentCallResult {
        val resolved = autoResolveHubEndpoint(knownHubEndpoints, hubEndpoint)
        if (resolved.isBlank()) return AgentCallResult.MissingConfig
        val fixUrl = fixEndpointFromHub(resolved)
        val body = wireJson.encodeToString(FixWirePayload(text = sentence))
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val builder = Request.Builder().url(fixUrl).post(body)
        if (hubBearerToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${hubBearerToken.trim()}")
        }
        return executeAnswerCall(fixClient, builder.build())
    }

    /**
     * Pulls canonical PC dictation vocabulary & replacement rules from `GET /v1/profile`
     * on `cornerstone-android-bridge` (:8787).
     */
    fun fetchPcDictationProfile(
        pcEndpoint: String,
        pcHosts: List<String>,
        pcToken: String,
    ): PcDictationProfileSync? {
        if (pcToken.isBlank()) return null
        val base = autoResolvePcDictationEndpoint(pcHosts, pcEndpoint, pcToken)
        if (base.isBlank()) return null
        val url = "${base.trimEnd('/')}/v1/profile"
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${pcToken.trim()}")
                .get()
                .build()
            statusClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())
                val rev = obj.optInt("revision", 0)
                val docs = obj.optJSONObject("documents") ?: return null
                val vocabText = docs.optJSONObject("vocabulary")?.optString("text").orEmpty()
                val replText = docs.optJSONObject("replacements")?.optString("text").orEmpty()
                val vocab = vocabText.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                val replacements = parseReplacementLines(replText)
                PcDictationProfileSync(revision = rev, vocabularyWords = vocab, replacements = replacements)
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun parseReplacementLines(raw: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for (line in raw.lines()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val sep = when {
                "->" in t -> "->"
                "=>" in t -> "=>"
                "=" in t -> "="
                else -> continue
            }
            val (left, right) = t.split(sep, limit = 2)
            val k = left.trim()
            val v = right.trim()
            if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun executeAnswerCall(client: OkHttpClient, req: Request): AgentCallResult {
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return AgentCallResult.HttpError(resp.code)
                val raw = resp.body?.string()?.trim().orEmpty()
                if (raw.isEmpty()) return AgentCallResult.ParseError
                val answer = try {
                    val obj = JSONObject(raw)
                    obj.optString("answer").ifBlank { obj.optString("text") }.trim()
                } catch (_: Throwable) {
                    return AgentCallResult.ParseError
                }
                if (answer.isBlank()) AgentCallResult.ParseError else AgentCallResult.Success(answer)
            }
        } catch (_: SocketTimeoutException) {
            AgentCallResult.Timeout
        } catch (_: IOException) {
            AgentCallResult.NetworkError
        } catch (_: Throwable) {
            AgentCallResult.NetworkError
        }
    }

    fun humanErrorMessage(result: AgentCallResult, agentName: String): String = when (result) {
        is AgentCallResult.Success -> result.answer
        AgentCallResult.MissingConfig -> "Agent Hub isn't paired yet — rebuild with install-to-phone.sh or set URL in Settings"
        AgentCallResult.BadUrl -> "$agentName's endpoint URL is invalid"
        AgentCallResult.Timeout -> "$agentName timed out — check if your PC hub is busy"
        is AgentCallResult.HttpError -> when (result.code) {
            401, 403 -> "$agentName rejected the token — re-sync in Settings → Agents"
            in 500..599 -> "$agentName hit a server error (${result.code})"
            else -> "$agentName rejected the request (HTTP ${result.code})"
        }
        AgentCallResult.ParseError -> "Couldn't read $agentName's reply"
        AgentCallResult.NetworkError -> "$agentName unreachable — check Tailscale or USB cable"
    }
}

/**
 * Full sentence capture + Cornerstone Correction Guardrails (ported from v1 CorrectionPolicy)
 * + instant offline rule-based polish fallback so AI Fix works safely both online and offline.
 */
object AiFixEngine {
    const val MIN_SENTENCE_CHARS = 8
    const val MAX_SENTENCE_CHARS = 300
    private val TERMINATORS = charArrayOf('.', '!', '?', '…')
    private val ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "st", "vs", "etc", "jr", "sr", "prof", "ltd",
        "inc", "corp", "no", "fig", "al", "gen", "col", "lt", "sgt", "capt",
        "rev", "hon", "pres", "gov", "sen", "rep", "vol", "pp", "approx", "dept",
        "est", "misc", "ave", "blvd", "rd", "mt", "ft",
    )

    private val NEGATION_RE = Regex(
        """\b(?:no|not|never|without|don['’]?t|doesn['’]?t|didn['’]?t|isn['’]?t|wasn['’]?t|won['’]?t|can['’]?t|cannot)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PROFANITY_RE = Regex(
        """\b(?:fuck(?:ing|ed|er|ers)?|shit(?:ty)?|bitch(?:es)?|asshole(?:s)?|dick(?:s)?|cunt(?:s)?|bastard(?:s)?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val DIGITS_RE = Regex("""\d+""")
    private val TOKEN_RE = Regex("""[\p{L}\p{N}']+""")

    private val PRODUCT_GLOSSARY: List<Pair<Regex, String>> = listOf(
        Regex("""\bwisper\s*flow\b|\bwispr\s*flow\b""", RegexOption.IGNORE_CASE) to "Wispr Flow",
        Regex("""\bcornerstone\s+keyboard\b""", RegexOption.IGNORE_CASE) to "Cornerstone Keyboard",
        Regex("""\bcornerstone\b""", RegexOption.IGNORE_CASE) to "Cornerstone",
        Regex("""\brazr\b""", RegexOption.IGNORE_CASE) to "Razr",
        Regex("""\bomarchy\b""", RegexOption.IGNORE_CASE) to "Omarchy",
        Regex("""\bhyprland\b""", RegexOption.IGNORE_CASE) to "Hyprland",
        Regex("""\bhermes\b""", RegexOption.IGNORE_CASE) to "Hermes",
        Regex("""\bkaori\b""", RegexOption.IGNORE_CASE) to "Kaori",
        Regex("""\bjarvis\b""", RegexOption.IGNORE_CASE) to "Jarvis",
        Regex("""\btailscale\b""", RegexOption.IGNORE_CASE) to "Tailscale",
        Regex("""\bnvidia\b""", RegexOption.IGNORE_CASE) to "NVIDIA",
        Regex("""\bqwen\b""", RegexOption.IGNORE_CASE) to "Qwen",
        Regex("""\bparakeet\b""", RegexOption.IGNORE_CASE) to "Parakeet",
        Regex("""\bgguf\b""", RegexOption.IGNORE_CASE) to "GGUF",
    )

    data class SentenceCapture(
        val sentence: String,
        val trailingWhitespace: String,
        val terminator: String,
        val deleteCodePoints: Int,
    )

    sealed class GuardVerdict {
        data class Accepted(val corrected: String) : GuardVerdict()
        data class Rejected(val reason: String) : GuardVerdict()
    }

    fun extractSentence(beforeCursor: String): SentenceCapture? {
        val core = beforeCursor.trimEnd { it.isWhitespace() }
        if (core.isEmpty() || core.last() !in TERMINATORS) return null
        val trailing = beforeCursor.substring(core.length)

        var termStart = core.length - 1
        while (termStart > 0 && core[termStart - 1] in TERMINATORS) termStart--
        val terminator = core.substring(termStart)

        var start = 0
        var i = termStart - 1
        while (i > 0) {
            val c = core[i]
            if (c == '\n') {
                start = i + 1
                break
            }
            if (c in TERMINATORS && core[i + 1].isWhitespace()) {
                if (c == '.' && isAbbreviationBeforeDot(core, i)) {
                    i--
                    continue
                }
                start = i + 1
                break
            }
            i--
        }

        val sentence = core.substring(start).trimStart()
        if (sentence.length < MIN_SENTENCE_CHARS || sentence.length > MAX_SENTENCE_CHARS) return null
        val fullSuffix = sentence + trailing
        return SentenceCapture(
            sentence = sentence,
            trailingWhitespace = trailing,
            terminator = terminator,
            deleteCodePoints = fullSuffix.codePointCount(0, fullSuffix.length),
        )
    }

    fun isSafeToReplace(beforeCursorNow: String, capture: SentenceCapture): Boolean =
        beforeCursorNow.endsWith(capture.sentence + capture.trailingWhitespace)

    /**
     * Full Cornerstone safety gate:
     *  - Rejects blank, unchanged, or >2x length blowups
     *  - Preserves exact negation count (never silently flips "don't" <-> "do")
     *  - Preserves user's profanity and rejects newly invented profanity
     *  - Preserves exact digit sequences when digits exist in input
     *  - Rejects invented diacritics not present in original
     */
    fun validateFix(original: String, candidate: String): GuardVerdict {
        val raw = original.trim()
        val pred = candidate.trim()
        if (pred.isBlank()) return GuardVerdict.Rejected("blank")
        if (pred == raw) return GuardVerdict.Rejected("unchanged")
        if (pred.length > raw.length * 2 + 24) return GuardVerdict.Rejected("length")

        if (NEGATION_RE.findAll(raw).count() != NEGATION_RE.findAll(pred).count()) {
            return GuardVerdict.Rejected("negation")
        }

        val rawLower = raw.lowercase(Locale.US)
        val predLower = pred.lowercase(Locale.US)
        val rawProf = PROFANITY_RE.findAll(rawLower).map { it.value }.toSet()
        val predProf = PROFANITY_RE.findAll(predLower).map { it.value }.toSet()
        if (rawProf.any { it !in predLower }) return GuardVerdict.Rejected("dropped_profanity")
        if (predProf.any { it !in rawLower }) return GuardVerdict.Rejected("introduced_profanity")

        val rawDigits = DIGITS_RE.findAll(raw).map { it.value }.toList()
        val predDigits = DIGITS_RE.findAll(pred).map { it.value }.toList()
        if (rawDigits.isNotEmpty() && rawDigits != predDigits) {
            return GuardVerdict.Rejected("numbers")
        }
        if (rawDigits.isEmpty() && predDigits.isNotEmpty()) {
            return GuardVerdict.Rejected("invented_numbers")
        }

        if (hasInventedDiacritic(raw, pred)) {
            return GuardVerdict.Rejected("invented_diacritic")
        }

        return GuardVerdict.Accepted(pred)
    }

    fun isValidFix(answer: String, original: String): Boolean =
        validateFix(original, answer) is GuardVerdict.Accepted

    /**
     * Instant zero-latency offline sentence polish (stutter collapse, standalone "i" -> "I",
     * contractions, capitalization, and Cornerstone product glossary). Used when the PC hub
     * is offline so AI Fix always delivers value.
     */
    fun offlineLocalPolish(sentence: String, customReplacements: Map<String, String> = emptyMap()): String {
        var text = sentence.trim()
        if (text.isEmpty()) return text
        // Collapse accidental repeated words ("the the" -> "the")
        text = text.replace(Regex("""\b(\w+)(\s+\1\b)+""", RegexOption.IGNORE_CASE), "$1")
        // Standalone lowercase "i" and common contractions
        text = text.replace(Regex("""\bi\b"""), "I")
            .replace(Regex("""\bi'm\b""", RegexOption.IGNORE_CASE), "I'm")
            .replace(Regex("""\bim\b""", RegexOption.IGNORE_CASE), "I'm")
            .replace(Regex("""\bdont\b""", RegexOption.IGNORE_CASE), "don't")
            .replace(Regex("""\bcant\b""", RegexOption.IGNORE_CASE), "can't")
            .replace(Regex("""\bwont\b""", RegexOption.IGNORE_CASE), "won't")
            .replace(Regex("""\bdidnt\b""", RegexOption.IGNORE_CASE), "didn't")
            .replace(Regex("""\bdoesnt\b""", RegexOption.IGNORE_CASE), "doesn't")
            .replace(Regex("""\bisnt\b""", RegexOption.IGNORE_CASE), "isn't")
            .replace(Regex("""\bthats\b""", RegexOption.IGNORE_CASE), "that's")
            .replace(Regex("""\byoure\b""", RegexOption.IGNORE_CASE), "you're")
        // Product glossary spellings
        for ((re, replacement) in PRODUCT_GLOSSARY) {
            text = re.replace(text, replacement)
        }
        // User synced PC replacement rules
        for ((from, to) in customReplacements) {
            if (from.length >= 2) {
                text = Regex("""\b${Regex.escape(from)}\b""", RegexOption.IGNORE_CASE).replace(text, to)
            }
        }
        // Capitalize first letter
        text = text.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
        return text
    }

    private fun hasInventedDiacritic(raw: String, pred: String): Boolean {
        val rawTokens = TOKEN_RE.findAll(raw.lowercase(Locale.US)).map { it.value }.toSet()
        val rawFolded = rawTokens.map(::stripDiacritics).toSet()
        return TOKEN_RE.findAll(pred.lowercase(Locale.US))
            .map { it.value }
            .any { tok -> stripDiacritics(tok) != tok && tok !in rawTokens && stripDiacritics(tok) in rawFolded }
    }

    private fun stripDiacritics(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    private fun isAbbreviationBeforeDot(text: String, dotIndex: Int): Boolean {
        var i = dotIndex - 1
        while (i >= 0 && text[i].isLetter()) i--
        val word = text.substring(i + 1, dotIndex)
        if (word.isEmpty()) return false
        if (word.length == 1) return true
        return word.lowercase(Locale.US) in ABBREVIATIONS
    }

    fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }
}

sealed class AgentSseEvent {
    data class Delta(val text: String) : AgentSseEvent()
    data class Done(val answer: String) : AgentSseEvent()
    data class Error(val message: String) : AgentSseEvent()
}

/** Pure, kotlinx.serialization-based SSE line parser (100% JVM unit-testable). */
object AgentSseParser {
    @Serializable
    private data class SseWireFrame(
        val delta: String? = null,
        val done: Boolean? = null,
        val answer: String? = null,
        val error: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun parseLine(line: String): AgentSseEvent? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return null
        val payload = trimmed.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return null
        val frame = try {
            json.decodeFromString<SseWireFrame>(payload)
        } catch (_: Throwable) {
            return null
        }
        return when {
            !frame.error.isNullOrBlank() -> AgentSseEvent.Error(frame.error)
            frame.done == true -> AgentSseEvent.Done(frame.answer.orEmpty().trim())
            !frame.delta.isNullOrEmpty() -> AgentSseEvent.Delta(frame.delta)
            else -> null
        }
    }
}

data class InlineAgentMatch(
    val agentId: String,
    val displayName: String,
    val prompt: String,
    /** Exact trailing slice in the text field (e.g. `@kaori draft a quick reply`) for safe replacement. */
    val fullTriggerText: String,
)

/**
 * Detects inline `@kaori ...` / `@jarvis ...` / `@claude ...` / `@codex ...` / `@polish ...`
 * (plus any custom agent slugs) typed directly inside any non-private text field.
 */
object InlineAgentDetector {
    private const val MIN_PROMPT_CHARS = 3
    private const val MAX_PROMPT_CHARS = 280
    private val BUILT_IN_NAMES = mapOf(
        "kaori" to "Kaori",
        "jarvis" to "Jarvis",
        "claude" to "Claude",
        "codex" to "Codex",
        "polish" to "Polish",
    )
    private val TRIGGER_RE = Regex("""(?:^|[\s\n])@([a-zA-Z0-9_-]{2,24})[ \t]+([^\n]{3,280})$""")

    fun detect(
        beforeCursor: String,
        isPrivateField: Boolean,
        customAgents: List<AgentProfile> = emptyList(),
    ): InlineAgentMatch? {
        if (isPrivateField || beforeCursor.length < 6) return null
        val tail = if (beforeCursor.length > 340) beforeCursor.takeLast(340) else beforeCursor
        val match = TRIGGER_RE.find(tail) ?: return null
        val rawHandle = match.groupValues[1].lowercase(Locale.US)
        val prompt = match.groupValues[2].trim()
        if (prompt.length < MIN_PROMPT_CHARS || prompt.length > MAX_PROMPT_CHARS) return null

        val builtInName = BUILT_IN_NAMES[rawHandle]
        val customMatch = customAgents.firstOrNull { it.id.equals(rawHandle, ignoreCase = true) }
        val displayName = builtInName ?: customMatch?.name ?: return null

        val atIdx = match.value.indexOf('@')
        if (atIdx < 0) return null
        val triggerText = match.value.substring(atIdx)
        return InlineAgentMatch(
            agentId = rawHandle,
            displayName = displayName,
            prompt = prompt,
            fullTriggerText = triggerText,
        )
    }
}

/** Ambient clipboard intelligence: quietly offers Reply / Summarize micro-chips for long copied messages. */
object AmbientAgentHelper {
    const val MIN_CLIP_CHARS = 36
    const val MAX_CLIP_CHARS = 4000

    fun shouldOfferClipboardActions(
        clipText: String?,
        isPrivateField: Boolean,
        pcPaired: Boolean,
    ): Boolean {
        if (isPrivateField || !pcPaired || clipText.isNullOrBlank()) return false
        val trimmed = clipText.trim()
        if (trimmed.length < MIN_CLIP_CHARS || trimmed.length > MAX_CLIP_CHARS) return false
        // Skip single-token secrets/codes/hashes that have no spaces and look like opaque tokens.
        if (!trimmed.contains(' ') && !trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return false
        }
        return true
    }
}
