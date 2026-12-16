package com.cornerstone.keyboard.features

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.mutableStateListOf
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class ClipboardItem(
    val id: Long,
    val text: String,
    val pinned: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Live clipboard manager with pinned items, quick-paste suggestion chip,
 * and strict password/incognito exclusion.
 */
class ClipboardStore(
    private val context: Context,
    private val isPrivateContextProvider: () -> Boolean,
) {
    val items = mutableStateListOf<ClipboardItem>()
    private var nextId = 1L
    private val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    private var listening = false

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        captureCurrent()
    }

    fun start() {
        if (listening) return
        listening = true
        try {
            cm?.addPrimaryClipChangedListener(listener)
        } catch (_: Throwable) {
        }
        captureCurrent()
    }

    fun stop() {
        if (!listening) return
        listening = false
        try {
            cm?.removePrimaryClipChangedListener(listener)
        } catch (_: Throwable) {
        }
    }

    fun captureCurrent() {
        if (isPrivateContextProvider()) return
        val clip = try {
            cm?.primaryClip
        } catch (_: Throwable) {
            null
        } ?: return
        if (clip.itemCount <= 0) return

        // Respect Android 13+ EXTRA_IS_SENSITIVE flag (password managers, OTPs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sensitive = clip.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
            if (sensitive) return
        }

        val text = clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        if (text.isEmpty() || text.length > MAX_CLIP_CHARS) return
        addClip(text)
    }

    fun addClip(text: String) {
        val existingIdx = items.indexOfFirst { it.text == text }
        if (existingIdx >= 0) {
            val prev = items.removeAt(existingIdx)
            items.add(0, prev.copy(timestampMs = System.currentTimeMillis()))
            return
        }
        items.add(0, ClipboardItem(id = nextId++, text = text))
        trimToMax()
    }

    fun togglePin(id: Long) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx >= 0) {
            items[idx] = items[idx].copy(pinned = !items[idx].pinned)
        }
    }

    fun remove(id: Long) {
        items.removeAll { it.id == id }
    }

    fun clearUnpinned() {
        items.removeAll { !it.pinned }
    }

    fun latestQuickPaste(nowMs: Long = System.currentTimeMillis()): ClipboardItem? {
        val first = items.firstOrNull() ?: return null
        return if (nowMs - first.timestampMs <= QUICK_PASTE_TTL_MS) first else null
    }

    fun copyToSystemClipboard(text: String) {
        try {
            cm?.setPrimaryClip(ClipData.newPlainText("Cornerstone Keyboard", text))
        } catch (_: Throwable) {
        }
    }

    private fun trimToMax() {
        while (items.size > MAX_CLIPS) {
            val evictIdx = items.indexOfLast { !it.pinned }
            if (evictIdx < 0) break
            items.removeAt(evictIdx)
        }
    }

    companion object {
        private const val MAX_CLIPS = 30
        private const val MAX_CLIP_CHARS = 12_000
        private const val QUICK_PASTE_TTL_MS = 60_000L
    }
}

object TextExpansionCodec {
    private val json = Json { ignoreUnknownKeys = true }

    val defaultExpansions: Map<String, String> = linkedMapOf(
        "omw" to "On my way!",
        "brb" to "Be right back",
        "ty" to "Thank you!",
    )

    fun parse(raw: String): Map<String, String> {
        if (raw.isBlank()) return defaultExpansions
        return try {
            json.decodeFromString<Map<String, String>>(raw)
        } catch (_: Throwable) {
            defaultExpansions
        }
    }

    fun serialize(map: Map<String, String>): String = json.encodeToString(map)
}

/**
 * IME-legal device controls (volume, media transport, rear flashlight, brightness).
 */
object DeviceControls {

    private const val TAG = "DeviceControls"

    fun adjustVolume(context: Context, raise: Boolean) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audio.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI,
        )
    }

    fun toggleMute(context: Context) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val dir = if (audio.isStreamMute(AudioManager.STREAM_MUSIC)) {
            AudioManager.ADJUST_UNMUTE
        } else {
            AudioManager.ADJUST_MUTE
        }
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
    }

    fun sendMediaKey(context: Context, keyCode: Int) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    fun setFlashlight(context: Context, on: Boolean): Boolean {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        return try {
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(id, on)
            true
        } catch (e: Throwable) {
            Log.w(TAG, "setFlashlight failed", e)
            false
        }
    }

    sealed class BrightnessResult {
        data class Updated(val percent: Int) : BrightnessResult()
        data object NeedsGrant : BrightnessResult()
        data object Failed : BrightnessResult()
    }

    fun stepBrightness(context: Context, delta: Int): BrightnessResult {
        return try {
            if (!Settings.System.canWrite(context)) {
                val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                BrightnessResult.NeedsGrant
            } else {
                val cur = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                    .coerceIn(1, 255)
                val next = (cur + delta).coerceIn(1, 255)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, next)
                BrightnessResult.Updated((next * 100) / 255)
            }
        } catch (_: Throwable) {
            BrightnessResult.Failed
        }
    }
}

data class EmojiEntry(val emoji: String, val keywords: String)

data class EmojiCategory(val id: String, val icon: String, val title: String, val items: List<EmojiEntry>)

object EmojiCatalog {
    val categories: List<EmojiCategory> = listOf(
        EmojiCategory(
            id = "smileys", icon = "😀", title = "Smileys",
            items = listOf(
                EmojiEntry("😀", "grin smile happy"), EmojiEntry("😁", "grin teeth happy"),
                EmojiEntry("😂", "laugh cry lol"), EmojiEntry("🤣", "rofl laugh floor"),
                EmojiEntry("😊", "blush smile warm"), EmojiEntry("😇", "angel halo"),
                EmojiEntry("🙂", "slight smile ok"), EmojiEntry("😉", "wink"),
                EmojiEntry("😍", "love heart eyes"), EmojiEntry("🥰", "love hearts"),
                EmojiEntry("😘", "kiss"), EmojiEntry("😎", "cool sunglasses"),
                EmojiEntry("🤩", "star struck wow"), EmojiEntry("🥳", "party celebrate"),
                EmojiEntry("😏", "smirk"), EmojiEntry("😒", "unamused"),
                EmojiEntry("🙄", "eyeroll"), EmojiEntry("😬", "grimace awkward"),
                EmojiEntry("😮‍💨", "exhale sigh"), EmojiEntry("😌", "relieved calm"),
                EmojiEntry("😴", "sleep tired"), EmojiEntry("🤔", "think hmm"),
                EmojiEntry("🫡", "salute respect"), EmojiEntry("🤗", "hug"),
                EmojiEntry("🤭", "oops giggle"), EmojiEntry("🤫", "shh quiet"),
                EmojiEntry("🤯", "mind blown"), EmojiEntry("😱", "scream shock"),
                EmojiEntry("😭", "cry sob"), EmojiEntry("😢", "sad tear"),
                EmojiEntry("😤", "steam mad"), EmojiEntry("😡", "angry"),
                EmojiEntry("🤬", "swear rage"), EmojiEntry("🤒", "sick"),
                EmojiEntry("🤡", "clown"), EmojiEntry("💀", "skull dead"),
                EmojiEntry("👻", "ghost"), EmojiEntry("🤖", "robot ai"),
            ),
        ),
        EmojiCategory(
            id = "gestures", icon = "👍", title = "Hands",
            items = listOf(
                EmojiEntry("👍", "thumbs up yes ok"), EmojiEntry("👎", "thumbs down no"),
                EmojiEntry("👏", "clap applause"), EmojiEntry("🙌", "hands celebrate"),
                EmojiEntry("🤝", "handshake deal"), EmojiEntry("🙏", "pray please thanks"),
                EmojiEntry("✌️", "peace victory"), EmojiEntry("🤞", "fingers crossed luck"),
                EmojiEntry("🤟", "love you rock"), EmojiEntry("🤘", "rock on"),
                EmojiEntry("👌", "ok nice"), EmojiEntry("🤌", "chef kiss"),
                EmojiEntry("💪", "strong flex gym"), EmojiEntry("🫶", "heart hands"),
                EmojiEntry("👋", "wave hi bye"), EmojiEntry("🫵", "point you"),
                EmojiEntry("☝️", "point up"), EmojiEntry("👀", "eyes look"),
                EmojiEntry("🧠", "brain smart"), EmojiEntry("💯", "100 hundred perfect"),
            ),
        ),
        EmojiCategory(
            id = "hearts", icon = "❤️", title = "Hearts & Vibes",
            items = listOf(
                EmojiEntry("❤️", "red heart love"), EmojiEntry("🧡", "orange heart"),
                EmojiEntry("💛", "yellow heart cornerstone"), EmojiEntry("💚", "green heart"),
                EmojiEntry("💙", "blue heart"), EmojiEntry("💜", "purple heart"),
                EmojiEntry("🖤", "black heart"), EmojiEntry("🤍", "white heart"),
                EmojiEntry("💔", "broken heart"), EmojiEntry("❤️‍🔥", "fire heart passion"),
                EmojiEntry("🔥", "fire lit hot"), EmojiEntry("⚡", "lightning bolt fast"),
                EmojiEntry("✨", "sparkles magic ai"), EmojiEntry("⭐", "star"),
                EmojiEntry("🌟", "glowing star"), EmojiEntry("💥", "boom"),
                EmojiEntry("🎉", "party confetti"), EmojiEntry("🏆", "trophy win"),
                EmojiEntry("👑", "crown king queen"), EmojiEntry("💎", "gem diamond"),
            ),
        ),
        EmojiCategory(
            id = "objects", icon = "📱", title = "Tech & Work",
            items = listOf(
                EmojiEntry("📱", "phone mobile"), EmojiEntry("💻", "laptop computer code"),
                EmojiEntry("⌨️", "keyboard"), EmojiEntry("🖥️", "desktop pc"),
                EmojiEntry("🎮", "game controller"), EmojiEntry("🎧", "headphones music"),
                EmojiEntry("🎙️", "mic microphone voice"), EmojiEntry("📸", "camera photo"),
                EmojiEntry("🎬", "video film"), EmojiEntry("🎵", "music note"),
                EmojiEntry("🚀", "rocket launch ship"), EmojiEntry("🛠️", "tools build fix"),
                EmojiEntry("⚙️", "gear settings"), EmojiEntry("🔒", "lock secure"),
                EmojiEntry("🔑", "key"), EmojiEntry("📌", "pin"),
                EmojiEntry("📝", "memo note"), EmojiEntry("✅", "check done yes"),
                EmojiEntry("❌", "cross no cancel"), EmojiEntry("⚠️", "warning alert"),
            ),
        ),
        EmojiCategory(
            id = "food", icon = "🍕", title = "Food & Life",
            items = listOf(
                EmojiEntry("☕", "coffee morning"), EmojiEntry("🍕", "pizza"),
                EmojiEntry("🍔", "burger"), EmojiEntry("🌮", "taco"),
                EmojiEntry("🍣", "sushi"), EmojiEntry("🍜", "ramen noodles"),
                EmojiEntry("🍗", "chicken"), EmojiEntry("🥗", "salad"),
                EmojiEntry("🍩", "donut"), EmojiEntry("🍪", "cookie"),
                EmojiEntry("🎂", "cake birthday"), EmojiEntry("🍉", "watermelon"),
                EmojiEntry("🏀", "basketball 2k"), EmojiEntry("🏈", "football"),
                EmojiEntry("⚽", "soccer"), EmojiEntry("🚗", "car drive"),
                EmojiEntry("✈️", "plane travel"), EmojiEntry("🏠", "home house"),
                EmojiEntry("☀️", "sun day"), EmojiEntry("🌙", "moon night"),
            ),
        ),
    )

    val skinToneModifiers: List<Pair<String, String>> = listOf(
        "" to "Default",
        "\uD83C\uDFFB" to "Light",
        "\uD83C\uDFFC" to "Med-Light",
        "\uD83C\uDFFD" to "Medium",
        "\uD83C\uDFFE" to "Med-Dark",
        "\uD83C\uDFFF" to "Dark",
    )

    private val toneSupportedBase: Set<String> = setOf(
        "👍", "👎", "👏", "🙌", "🙏", "✌️", "🤞", "🤟", "🤘", "👌", "🤌", "💪", "🫶", "👋", "🫵", "☝️",
    )

    fun applySkinTone(emoji: String, toneModifier: String): String {
        if (toneModifier.isEmpty() || emoji !in toneSupportedBase) return emoji
        return emoji.replace("\uFE0F", "") + toneModifier
    }

    val kaomoji: List<String> = listOf(
        "¯\\_(ツ)_/¯", "(╯°□°)╯︵ ┻━┻", "┬─┬ノ( º _ ºノ)", "(づ｡◕‿‿◕｡)づ",
        "( ͡° ͜ʖ ͡°)", "ಠ_ಠ", "(ノಠ益ಠ)ノ", "ʕ•ᴥ•ʔ", "(ᵔᴥᵔ)", "(☞ﾟヮﾟ)☞",
        "☜(ﾟヮﾟ☜)", "(•_•) ( •_•)>⌐■-■ (⌐■_■)", "ヾ(⌐■_■)ノ♪", "(ง •̀_•́)ง",
        "♪┏(・o･)┛♪", "(｡◕‿◕｡)", "(っ˘̩╭╮˘̩)っ", "(*^▽^*)", "＼(ﾟｰﾟ＼)", "(¬‿¬)",
    )

    val specialSymbols: List<String> = listOf(
        "→", "←", "↑", "↓", "↔", "⇒", "⇐", "★", "☆", "✦", "✧", "♥", "♦", "♠", "♣",
        "♪", "♫", "•", "◦", "▪", "▫", "✓", "✗", "✕", "∞", "≈", "≠", "≤", "≥", "±",
        "×", "÷", "√", "π", "Δ", "Ω", "μ", "°", "™", "®", "©", "§", "¶", "€", "£", "¥", "₿", "—",
    )

    fun search(query: String): List<EmojiEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return categories.flatMap { it.items }.filter { it.keywords.contains(q) }
    }
}

data class GifItem(
    val id: String,
    val title: String,
    val previewUrl: String,
    val mediaUrl: String,
)

/**
 * Clean GIF search client supporting GIPHY & Klipy (keys optional, zero hardcoding).
 */
object GifClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun fetchGifs(query: String, giphyKey: String, klipyKey: String): List<GifItem> {
        if (giphyKey.isNotBlank()) {
            val res = fetchGiphy(query, giphyKey.trim())
            if (res.isNotEmpty()) return res
        }
        if (klipyKey.isNotBlank()) {
            val res = fetchKlipy(query, klipyKey.trim())
            if (res.isNotEmpty()) return res
        }
        return emptyList()
    }

    private fun fetchGiphy(query: String, apiKey: String): List<GifItem> {
        val url = if (query.isBlank()) {
            "https://api.giphy.com/v1/gifs/trending?api_key=$apiKey&limit=18&rating=pg-13"
        } else {
            val enc = URLEncoder.encode(query.trim(), "UTF-8")
            "https://api.giphy.com/v1/gifs/search?api_key=$apiKey&q=$enc&limit=18&rating=pg-13"
        }
        return try {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data") ?: return emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val imgs = obj.optJSONObject("images") ?: continue
                        val preview = imgs.optJSONObject("fixed_width_small")?.optString("url").orEmpty()
                        val full = imgs.optJSONObject("fixed_width")?.optString("url").orEmpty().ifBlank { preview }
                        if (full.isNotBlank()) {
                            add(GifItem(obj.optString("id"), obj.optString("title"), preview, full))
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchKlipy(query: String, apiKey: String): List<GifItem> {
        val url = if (query.isBlank()) {
            "https://api.klipy.com/api/v1/$apiKey/gifs/trending?per_page=18"
        } else {
            val enc = URLEncoder.encode(query.trim(), "UTF-8")
            "https://api.klipy.com/api/v1/$apiKey/gifs/search?q=$enc&per_page=18"
        }
        return try {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                    ?.optJSONArray("data") ?: return emptyList()
                buildList {
                    for (i in 0 until data.length()) {
                        val obj = data.optJSONObject(i) ?: continue
                        val fileObj = obj.optJSONObject("file")?.optJSONObject("sm")
                            ?: obj.optJSONObject("file")?.optJSONObject("md")
                        val gifUrl = fileObj?.optJSONObject("gif")?.optString("url").orEmpty()
                        if (gifUrl.isNotBlank()) {
                            add(GifItem(obj.optString("id"), obj.optString("title"), gifUrl, gifUrl))
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun downloadGifToCache(context: Context, item: GifItem): File? {
        return try {
            val dir = File(context.cacheDir, "gifs").apply { mkdirs() }
            val out = File(dir, "gif_${item.id.hashCode()}.gif")
            http.newCall(Request.Builder().url(item.mediaUrl).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                out.writeBytes(bytes)
                out
            }
        } catch (_: Throwable) {
            null
        }
    }
}
