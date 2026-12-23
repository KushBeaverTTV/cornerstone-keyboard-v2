package com.cornerstone.keyboard.predict

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min

data class WordEntry(
    var word: String,
    val lower: String,
    var frequency: Long,
    var logFreq: Double,
)

data class SuggestionItem(
    val word: String,
    val isAutoCorrect: Boolean = false,
    val isExactTyped: Boolean = false,
)

data class SuggestionResult(
    val items: List<SuggestionItem>,
    val autoCorrectWord: String? = null,
)

/** Normalized touch-down point [0..1, 0..1] recorded for each typed character of the composing word. */
data class TapPoint(val normX: Float, val normY: Float)

/** Normalized key geometry for continuous touch-coordinate autocorrect scoring. */
data class KeyGeometry(
    val centers: Map<Char, Pair<Float, Float>>,
    val keyWidthNorm: Float,
    val keyHeightNorm: Float,
)

data class BigramTarget(val word: String, val lower: String, val count: Long, val logBoost: Double)

/**
 * High-speed, clean-room probabilistic predictive text & autocorrect engine:
 *  - Clean 45k AOSP + conversational unigram vocabulary (zero OCR/fragment junk)
 *  - 55k real English bigrams for contextual autocorrect, next-word prediction, and retroactive repair
 *  - SymSpell 1-delete inverted index + zero-allocation rolling DP (< 0.5 ms per keystroke)
 *  - Continuous touch-coordinate spatial scoring (uses actual thumb (x, y) coordinates when available)
 *  - Contractions (unconditional + context-sensitive), common typos, run-together splits, personal dict, blacklist
 */
class PredictionEngine {

    private val entriesByLower = HashMap<String, WordEntry>(65536)
    private val prefixBuckets = HashMap<String, MutableList<WordEntry>>(1024)
    private val lengthBuckets = HashMap<Int, MutableList<WordEntry>>(32)
    private val startEndBuckets = HashMap<Int, MutableList<WordEntry>>(1024)
    private val deleteIndex = HashMap<String, MutableList<WordEntry>>(131072)

    // Real English bigram language model: prevLower -> (nextLower -> count), plus sorted top followers
    private val bigramsMap = HashMap<String, HashMap<String, Long>>(8192)
    private val bigramTopFollowers = HashMap<String, List<BigramTarget>>(8192)

    private val personalWords = LinkedHashSet<String>()
    private val personalWordsLower = HashSet<String>()
    private val blacklist = HashSet<String>()
    private val learnedUnigrams = HashMap<String, Int>()
    private val learnedBigrams = HashMap<String, MutableMap<String, Int>>()

    private var bucketsDirty = false
    private val dirtyPrefixBuckets = HashSet<String>()
    private val dirtyLengthBuckets = HashSet<Int>()
    private val dirtyStartEndBuckets = HashSet<Int>()

    // Thread-local reusable DP scratch rows — zero heap allocations inside hot scoring loops.
    private val dpScratch = ThreadLocal.withInitial {
        Array(3) { DoubleArray(40) }
    }

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var vocabularyVersion: Long = 0L
        private set

    fun loadFromAssets(
        context: Context,
        assetPath: String = "dict/en_freq.tsv",
        bigramsAssetPath: String = "dict/en_bigrams.tsv",
    ) {
        if (isLoaded) return
        val wordLines = try {
            context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        } catch (_: Throwable) {
            emptyList()
        }
        val bigramLines = try {
            context.assets.open(bigramsAssetPath).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        } catch (_: Throwable) {
            emptyList()
        }
        loadFromLines(wordLines, bigramLines)
    }

    fun loadFromLines(lines: List<String>, bigramLines: List<String> = emptyList()) {
        synchronized(this) {
            entriesByLower.clear()
            prefixBuckets.clear()
            lengthBuckets.clear()
            startEndBuckets.clear()
            deleteIndex.clear()
            bigramsMap.clear()
            bigramTopFollowers.clear()
            dirtyPrefixBuckets.clear()
            dirtyLengthBuckets.clear()
            dirtyStartEndBuckets.clear()
            bucketsDirty = false

            for (raw in lines) {
                val tab = raw.indexOf('\t')
                if (tab <= 0) continue
                val word = raw.substring(0, tab).trim()
                val freq = raw.substring(tab + 1).trim().toLongOrNull() ?: continue
                if (word.isEmpty()) continue
                // Index the full vocabulary: truncating by frequency rank made every rare-word
                // one-delete typo invisible to fuzzy recall, regardless of the typed evidence.
                addDictionaryWordInternal(word, freq, indexDeletes = true)
            }
            sortDirtyBucketsLocked()
            loadBigramsLocked(bigramLines)
            isLoaded = true
            vocabularyVersion++
        }
    }

    private fun loadBigramsLocked(bigramLines: List<String>) {
        if (bigramLines.isEmpty()) return
        for (raw in bigramLines) {
            val t1 = raw.indexOf('\t')
            if (t1 <= 0) continue
            val t2 = raw.indexOf('\t', t1 + 1)
            if (t2 <= t1 + 1) continue
            val w1 = raw.substring(0, t1).trim().lowercase()
            val w2 = raw.substring(t1 + 1, t2).trim().lowercase()
            val cnt = raw.substring(t2 + 1).trim().toLongOrNull() ?: continue
            if (w1.isEmpty() || w2.isEmpty() || cnt <= 0L) continue
            val inner = bigramsMap.getOrPut(w1) { HashMap(16) }
            val prev = inner[w2]
            if (prev == null || cnt > prev) {
                inner[w2] = cnt
            }
        }
        for ((w1, followers) in bigramsMap) {
            val sorted = followers.entries
                .sortedByDescending { it.value }
                .take(12)
                .map { (w2, cnt) ->
                    val display = entriesByLower[w2]?.word ?: w2
                    BigramTarget(
                        word = display,
                        lower = w2,
                        count = cnt,
                        logBoost = bigramCountToBoost(cnt),
                    )
                }
            bigramTopFollowers[w1] = sorted
        }
    }

    private fun sortDirtyBucketsLocked() {
        for (key in dirtyLengthBuckets) {
            lengthBuckets[key]?.sortByDescending { it.frequency }
        }
        for (key in dirtyPrefixBuckets) {
            prefixBuckets[key]?.sortByDescending { it.frequency }
        }
        for (key in dirtyStartEndBuckets) {
            startEndBuckets[key]?.sortByDescending { it.frequency }
        }
        dirtyLengthBuckets.clear()
        dirtyPrefixBuckets.clear()
        dirtyStartEndBuckets.clear()
        // deleteIndex is only a candidate source; fuzzy results are score-sorted later.
        bucketsDirty = false
    }

    private fun markBucketsDirtyLocked(lower: String) {
        bucketsDirty = true
        dirtyPrefixBuckets.add(lower.substring(0, 1))
        if (lower.length >= 2) dirtyPrefixBuckets.add(lower.substring(0, 2))
        dirtyLengthBuckets.add(lower.length)
        val alphaOnly = lower.filter { it in 'a'..'z' }
        if (alphaOnly.length >= 2) {
            dirtyStartEndBuckets.add(startEndKey(alphaOnly.first(), alphaOnly.last()))
        }
    }

    private fun addDictionaryWordInternal(word: String, freq: Long, indexDeletes: Boolean = true) {
        val lower = word.lowercase()
        val existing = entriesByLower[lower]
        if (existing != null) {
            if (existing.frequency >= freq) return
            // All buckets hold this same object. Update it in place instead of appending a
            // duplicate every time a personal word or learned word is promoted.
            existing.word = word
            existing.frequency = freq
            existing.logFreq = ln(freq.coerceAtLeast(1L).toDouble() + 1.0)
            markBucketsDirtyLocked(lower)
            return
        }
        val entry = WordEntry(
            word = word,
            lower = lower,
            frequency = freq,
            logFreq = ln(freq.coerceAtLeast(1L).toDouble() + 1.0),
        )
        entriesByLower[lower] = entry

        val p1 = lower.substring(0, 1)
        prefixBuckets.getOrPut(p1) { mutableListOf() }.add(entry)
        if (lower.length >= 2) {
            val p2 = lower.substring(0, 2)
            prefixBuckets.getOrPut(p2) { mutableListOf() }.add(entry)
        }
        lengthBuckets.getOrPut(lower.length) { mutableListOf() }.add(entry)
        markBucketsDirtyLocked(lower)

        val alphaOnly = lower.filter { it in 'a'..'z' }
        if (alphaOnly.length >= 2) {
            val key = startEndKey(alphaOnly.first(), alphaOnly.last())
            startEndBuckets.getOrPut(key) { mutableListOf() }.add(entry)
        }

        if (indexDeletes && lower.length in 2..16) {
            indexSingleDeletesLocked(entry)
        }
    }

    private fun indexSingleDeletesLocked(entry: WordEntry) {
        val w = entry.lower
        val len = w.length
        for (i in 0 until len) {
            // Skip duplicate delete keys for adjacent identical letters ("llama" -> "lama" once)
            if (i > 0 && w[i] == w[i - 1]) continue
            val del = if (i == 0) {
                w.substring(1)
            } else if (i == len - 1) {
                w.substring(0, len - 1)
            } else {
                w.substring(0, i) + w.substring(i + 1)
            }
            val bucket = deleteIndex.getOrPut(del) { ArrayList(4) }
            if (bucket.size < DELETE_BUCKET_CAP) {
                bucket.add(entry)
            }
        }
    }

    fun updatePersonalDictionary(words: Collection<String>) {
        synchronized(this) {
            personalWords.clear()
            personalWordsLower.clear()
            words.forEach { w ->
                val clean = w.trim()
                if (clean.isNotEmpty()) {
                    personalWords.add(clean)
                    personalWordsLower.add(clean.lowercase())
                    addDictionaryWordInternal(clean, PERSONAL_WORD_FREQ, indexDeletes = true)
                }
            }
            if (bucketsDirty) sortDirtyBucketsLocked()
            vocabularyVersion++
        }
    }

    fun updateBlacklist(words: Collection<String>) {
        synchronized(this) {
            blacklist.clear()
            words.forEach { w ->
                val clean = w.trim().lowercase()
                if (clean.isNotEmpty()) blacklist.add(clean)
            }
            vocabularyVersion++
        }
    }

    /** Snapshot active non-blacklisted words (>= 2 letters) for building the neural swipe trie. */
    fun snapshotSwipeLexicon(): List<Pair<String, Long>> = synchronized(this) {
        val out = ArrayList<Pair<String, Long>>(entriesByLower.size)
        for (entry in entriesByLower.values) {
            if (entry.lower !in blacklist && entry.lower.length >= 2) {
                out.add(entry.word to entry.frequency)
            }
        }
        out
    }

    @Serializable
    private data class LearnedModelSnapshot(
        val unigrams: Map<String, Int> = emptyMap(),
        val bigrams: Map<String, Map<String, Int>> = emptyMap(),
    )

    private fun isPersonalWord(lowerWord: String): Boolean = synchronized(this) {
        lowerWord in personalWordsLower
    }

    private fun isLearnedWord(lowerWord: String): Boolean = synchronized(this) {
        (learnedUnigrams[lowerWord] ?: 0) > 0
    }

    /**
     * Immediately learn a word the user explicitly confirmed (e.g. by undoing an autocorrect)
     * so the keyboard stops fighting them on slang, names, and tech terms.
     */
    fun confirmUserWord(word: String, isPrivate: Boolean = false) {
        if (isPrivate) return
        val clean = word.trim()
        if (clean.length < 2 || clean.length > 32 || !clean.all { it.isLetter() || it == '\'' }) return
        val lower = clean.lowercase()
        if (lower in blacklist) return
        synchronized(this) {
            val prev = learnedUnigrams[lower] ?: 0
            learnedUnigrams[lower] = maxOf(prev + 1, 2)
            if (lower !in entriesByLower) {
                addDictionaryWordInternal(clean, LEARNED_WORD_FREQ, indexDeletes = true)
            }
            vocabularyVersion++
        }
    }

    fun serializeLearned(): String = synchronized(this) {
        val topUni = learnedUnigrams.entries
            .sortedByDescending { it.value }
            .take(MAX_PERSISTED_UNIGRAMS)
            .associate { it.key to it.value }
        val topBi = learnedBigrams.entries
            .mapNotNull { (prev, map) ->
                val kept = map.entries
                    .sortedByDescending { it.value }
                    .take(8)
                    .associate { it.key to it.value }
                if (kept.isEmpty()) null else prev to kept
            }
            .sortedByDescending { (_, m) -> m.values.sum() }
            .take(MAX_PERSISTED_BIGRAM_HEADS)
            .toMap()
        json.encodeToString(LearnedModelSnapshot(unigrams = topUni, bigrams = topBi))
    }

    fun restoreLearned(raw: String) {
        if (raw.isBlank()) return
        val decoded = try {
            json.decodeFromString<LearnedModelSnapshot>(raw)
        } catch (_: Throwable) {
            return
        }
        synchronized(this) {
            var changed = false
            for ((word, count) in decoded.unigrams) {
                val lower = word.trim().lowercase()
                if (lower.length < 2 || count <= 0 || lower in blacklist) continue
                val merged = maxOf(learnedUnigrams[lower] ?: 0, count)
                learnedUnigrams[lower] = merged
                if (merged >= 2 && lower !in entriesByLower) {
                    addDictionaryWordInternal(lower, LEARNED_WORD_FREQ, indexDeletes = true)
                    changed = true
                }
            }
            for ((prev, followers) in decoded.bigrams) {
                val p = prev.trim().lowercase()
                if (p.isEmpty()) continue
                val dest = learnedBigrams.getOrPut(p) { mutableMapOf() }
                for ((next, count) in followers) {
                    val n = next.trim()
                    if (n.isEmpty() || count <= 0 || n.lowercase() in blacklist) continue
                    dest[n] = maxOf(dest[n] ?: 0, count)
                }
            }
            if (changed) {
                if (bucketsDirty) sortDirtyBucketsLocked()
                vocabularyVersion++
            }
        }
    }

    fun recordCommittedWord(word: String, previousWord: String?, isPrivate: Boolean) {
        if (isPrivate) return
        val clean = word.trim()
        if (clean.length < 2 || !clean.any { it.isLetter() }) return
        val lower = clean.lowercase()
        if (lower in blacklist) return

        synchronized(this) {
            learnedUnigrams[lower] = (learnedUnigrams[lower] ?: 0) + 1
            if (learnedUnigrams[lower] == 2 && lower !in entriesByLower) {
                addDictionaryWordInternal(clean, LEARNED_WORD_FREQ, indexDeletes = true)
                vocabularyVersion++
            }
            val prev = previousWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (prev != null) {
                val map = learnedBigrams.getOrPut(prev) { mutableMapOf() }
                map[clean] = (map[clean] ?: 0) + 1
            }
        }
    }

    fun isValidPrefix(prefix: String): Boolean {
        val lower = prefix.lowercase()
        if (lower.isEmpty()) return true
        val bucketKey = if (lower.length >= 2) lower.substring(0, 2) else lower.substring(0, 1)
        return synchronized(this) {
            // Never let a dirty or bounded lookup talk the key-hit model out of the key the
            // user actually touched. This is deliberately fail-open for uncertain prefixes.
            if (bucketsDirty) return@synchronized true
            val exact = entriesByLower[lower]
            if (exact != null) return@synchronized exact.lower !in blacklist
            val bucket = prefixBuckets[bucketKey] ?: return@synchronized true
            val scanLimit = min(bucket.size, 600)
            for (i in 0 until scanLimit) {
                val e = bucket[i]
                if (e.lower.startsWith(lower) && e.lower !in blacklist) return@synchronized true
            }
            // The remainder is unknown, not proven invalid. Preserve the raw key rather than
            // substituting a more common neighbor for a rare or newly learned word.
            bucket.size > scanLimit
        }
    }

    /**
     * Continuous Bayesian next-letter probability prior in [0f, 1f] for dynamic key hitbox expansion.
     * Combines prefix-bucket frequency mass with bigram context when starting a new word.
     * Returns 0f only when a non-empty prefix + candidate is definitively unattested in the bucket.
     */
    fun nextLetterProbability(prefix: String, candidate: Char, previousWord: String? = null): Float {
        val c = candidate.lowercaseChar()
        if (c !in 'a'..'z') return 0.5f
        val prevLower = previousWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val lowerPrefix = prefix.lowercase()
        if (lowerPrefix.isEmpty()) {
            if (prevLower == null) return 0.5f
            val followers = topBigramFollowerEntries(prevLower)
            if (followers.isEmpty()) return 0.5f
            val best = followers.firstOrNull { it.lower.startsWith(c) } ?: return 0.22f
            val rankBonus = (1.0 - (followers.indexOf(best) * 0.06)).coerceIn(0.45, 1.0)
            return (0.45 + 0.55 * rankBonus).toFloat().coerceIn(0.22f, 1.0f)
        }
        val extended = lowerPrefix + c
        val bucketKey = if (extended.length >= 2) extended.substring(0, 2) else extended.substring(0, 1)
        return synchronized(this) {
            if (bucketsDirty) return@synchronized 0.5f
            val exact = entriesByLower[extended]
            var bestLog = if (exact != null && exact.lower !in blacklist) {
                exact.logFreq + 2.5 + contextBoostFor(exact.lower, prevLower) * 1.4
            } else {
                -1.0
            }
            val bucket = prefixBuckets[bucketKey]
            if (bucket != null) {
                val scanLimit = min(bucket.size, 320)
                var found = 0
                for (i in 0 until scanLimit) {
                    val e = bucket[i]
                    if (e.lower.startsWith(extended) && e.lower !in blacklist) {
                        val score = e.logFreq + contextBoostFor(e.lower, prevLower) * 1.2
                        if (score > bestLog) bestLog = score
                        if (++found >= 6) break
                    }
                }
                if (bestLog < 0.0 && bucket.size > scanLimit) {
                    // Fail-open slightly for deep buckets so rare words are never blocked.
                    return@synchronized 0.12f
                }
            } else if (bestLog < 0.0) {
                return@synchronized 0f
            }
            if (bestLog < 0.0) 0f else (bestLog / 23.0).toFloat().coerceIn(0.08f, 1.0f)
        }
    }

    /**
     * Look-back error recovery: right after a non-autocorrected word commits on Space,
     * returns a single high-confidence 1-tap repair suggestion if the committed word looks
     * like an unfixed typo or a glaring bigram slip (e.g., "stoer" -> "store", "came form" -> "from").
     */
    fun findLookBackSuggestion(previousWord: String?, committedWord: String): String? {
        val clean = committedWord.trim()
        if (clean.length < 2 || clean.length > 24) return null
        if (!clean.all { it.isLetter() || it == '\'' }) return null
        if (shouldPreserveTypedForm(clean)) return null
        val lower = clean.lowercase()
        if (lower in blacklist || lower in PROTECTED_AMBIGUOUS_WORDS) return null
        if (isPersonalWord(lower) || isLearnedWord(lower)) return null

        val prevLower = previousWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val exactEntry = synchronized(this) {
            if (bucketsDirty) sortDirtyBucketsLocked()
            entriesByLower[lower]
        }
        val isKnownExact = exactEntry != null && lower !in blacklist

        if (!isKnownExact) {
            resolveDirectShortcut(lower, prevLower)?.let { shortcut ->
                if (!shortcut.equals(clean, ignoreCase = true) && shortcut.lowercase() !in blacklist) {
                    return shortcut
                }
            }
            val fuzzy = findFuzzyMatches(
                lowerInput = lower,
                maxEditDist = if (lower.length <= 3) 1.15 else 1.45,
                limit = 1,
                prev = prevLower,
                symSpellOnly = true,
            ).firstOrNull()
            if (fuzzy != null && fuzzy.entry.frequency >= 15_000L && !fuzzy.entry.lower.equals(lower, ignoreCase = true)) {
                return fuzzy.entry.word
            }
            val split = if (lower.length >= 4) findSplitCorrection(lower) else null
            if (split != null && split.strong) {
                return "${split.first} ${split.second}"
            }
            return null
        }

        // Known exact word: only offer a look-back chip if it has zero bigram support after previousWord
        // AND a tight 1-edit neighbor has massive frequency or strong bigram support.
        val exactFreq = exactEntry.frequency
        val exactBigram = if (prevLower != null) bigramCountFor(prevLower, lower) else 0L
        if (exactBigram > 0L) return null

        val fuzzy = findFuzzyMatches(
            lowerInput = lower,
            maxEditDist = 0.72,
            limit = 2,
            prev = prevLower,
            symSpellOnly = true,
        ).firstOrNull() ?: return null

        if (fuzzy.entry.lower == lower) return null
        val isRareOverride = exactFreq < RARE_WORD_THRESHOLD &&
            fuzzy.entry.lower.length == lower.length &&
            fuzzy.distance <= 0.62 &&
            fuzzy.entry.frequency >= (exactFreq * 40L).coerceAtLeast(60_000L)
        val isBigramOverride = prevLower != null &&
            fuzzy.distance <= 0.68 &&
            bigramCountFor(prevLower, fuzzy.entry.lower) >= 10_000_000L &&
            fuzzy.entry.frequency >= exactFreq / 2
        return if (isRareOverride || isBigramOverride) fuzzy.entry.word else null
    }

    fun learnedWordBoostFor(lower: String): Double = synchronized(this) {
        val count = learnedUnigrams[lower] ?: 0
        if (count <= 0) 0.0 else (ln(1.0 + count.toDouble()) * 0.032).coerceAtMost(0.10)
    }

    fun topBigramFollowerEntries(previousWord: String?): List<WordEntry> {
        val prev = previousWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return synchronized(this) {
            val out = ArrayList<WordEntry>(16)
            val seen = HashSet<String>(24)
            learnedBigrams[prev]?.entries
                ?.sortedByDescending { it.value }
                ?.take(6)
                ?.forEach { (w, _) ->
                    val entry = entriesByLower[w.lowercase()]
                    if (entry != null && entry.lower !in blacklist && seen.add(entry.lower)) {
                        out.add(entry)
                    }
                }
            bigramTopFollowers[prev]?.forEach { target ->
                val entry = entriesByLower[target.lower]
                if (entry != null && entry.lower !in blacklist && seen.add(entry.lower)) {
                    out.add(entry)
                }
            }
            out
        }
    }

    fun candidatesForStartEnd(
        startChars: Set<Char>,
        endChars: Set<Char>,
        perBucketLimit: Int = Int.MAX_VALUE,
    ): List<WordEntry> {
        synchronized(this) {
            if (bucketsDirty) sortDirtyBucketsLocked()
            val out = ArrayList<WordEntry>(256)
            for (s in startChars) {
                for (e in endChars) {
                    val bucket = startEndBuckets[startEndKey(s, e)] ?: continue
                    var taken = 0
                    for (entry in bucket) {
                        if (entry.lower !in blacklist) {
                            out.add(entry)
                            if (++taken >= perBucketLimit) break
                        }
                    }
                }
            }
            return out
        }
    }

    fun suggest(
        composingWord: String,
        previousWord: String?,
        autoCorrectEnabled: Boolean,
        maxSuggestions: Int = 3,
        tapPoints: List<TapPoint> = emptyList(),
        keyGeometry: KeyGeometry? = null,
    ): SuggestionResult {
        if (composingWord.isEmpty()) {
            val nextWords = predictNextWords(previousWord, maxSuggestions)
            return SuggestionResult(items = nextWords.map { SuggestionItem(it) }, autoCorrectWord = null)
        }

        val lower = composingWord.lowercase()
        val prevLower = previousWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val activeTaps = if (tapPoints.size == lower.length && keyGeometry != null) tapPoints else null

        // 1. Resolve exact/personal state before applying any shortcut. A shortcut must never
        // beat a word the user explicitly added, and a valid dictionary word must not be
        // rewritten merely because it resembles a contraction.
        val exactEntry = synchronized(this) {
            if (bucketsDirty) sortDirtyBucketsLocked()
            entriesByLower[lower]
        }
        val isBlacklisted = synchronized(this) { lower in blacklist }
        val isKnownExact = exactEntry != null && !isBlacklisted
        val isPersonal = isPersonalWord(lower)
        val isLearned = isLearnedWord(lower)
        val exactFreq = exactEntry?.frequency ?: 0L
        val exactBigramCount = if (prevLower != null) bigramCountFor(prevLower, lower) else 0L
        val exactContextBoost = contextBoostFor(lower, prevLower)
        val preserveTypedForm = shouldPreserveTypedForm(composingWord)
        val preserveAmbiguousWord = lower in PROTECTED_AMBIGUOUS_WORDS

        // 2. Direct contraction & clear typo shortcut ("dont" -> "don't", "cant" -> "can't",
        // "im" -> "I'm", "teh" -> "the"). Ambiguous words ("ill", "id", "lets") skip autocorrect
        // only when preceded by noun/adjective/subject context that makes the plain word intended.
        val shortcutNeedsContext = lower == "ill" || lower == "id" || lower == "lets"
        val shortcutContextAllowed = !shortcutNeedsContext || isContextualShortcut(lower, prevLower)
        val directShortcut = resolveDirectShortcut(lower, prevLower)?.takeIf { shortcut ->
            !isPersonal && !isLearned && !isBlacklisted && !preserveTypedForm && !preserveAmbiguousWord &&
                shortcut.lowercase() !in blacklist && shortcutContextAllowed &&
                (!isKnownExact || shortcutNeedsContext)
        }
        if (directShortcut != null) {
            val extras = findPrefixMatches(lower, limit = maxSuggestions + 2, prev = prevLower)
                .map { it.word }
                .filterNot { it.equals(directShortcut, ignoreCase = true) || it.equals(composingWord, ignoreCase = true) }
            val items = buildList {
                add(SuggestionItem(directShortcut, isAutoCorrect = autoCorrectEnabled))
                add(SuggestionItem(composingWord, isExactTyped = true))
                extras.take((maxSuggestions - size).coerceAtLeast(0)).forEach { add(SuggestionItem(it)) }
            }
            return SuggestionResult(
                items = items.take(maxSuggestions),
                autoCorrectWord = if (autoCorrectEnabled) directShortcut else null,
            )
        }

        // 3. Fast prefix completions (pre-sorted bucket, bounded scan)
        val prefixMatches = findPrefixMatches(lower, limit = 6, prev = prevLower)

        // 4. Fast SymSpell + spatial/touch-trace fuzzy candidates
        val isCommonExact = isKnownExact && exactFreq >= RARE_WORD_THRESHOLD
        val maxEditDist = when {
            lower.length <= 2 -> 1.55
            lower.length <= 4 -> 1.65
            else -> 2.15
        }
        val fuzzyMatches = if (lower.length >= 2) {
            if (!isCommonExact) {
                findFuzzyMatches(
                    lowerInput = lower,
                    maxEditDist = maxEditDist,
                    limit = 6,
                    prev = prevLower,
                    tapPoints = activeTaps,
                    keyGeometry = keyGeometry,
                )
            } else if (prevLower != null && exactBigramCount == 0L) {
                // Real-word contextual / touch-border check: only fast SymSpell 1-edit neighbors
                // so e.g. "i will live" vs "love" or "came form" -> "came from" can be caught cleanly.
                findFuzzyMatches(
                    lowerInput = lower,
                    maxEditDist = 0.85,
                    limit = 4,
                    prev = prevLower,
                    tapPoints = activeTaps,
                    keyGeometry = keyGeometry,
                    symSpellOnly = true,
                )
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }

        // 5. Split-word repair ("inthe" -> "in the", "ofcourse" -> "of course")
        val split = if (!isKnownExact && lower.length >= 4) findSplitCorrection(lower) else null

        val bestFuzzy = fuzzyMatches.firstOrNull()
        val hasPersonalPrefix = prefixMatches.any { isPersonalWord(it.lower) }

        // Check whether a rare exact word should be overridden by an overwhelmingly more common
        // same-length adjacent-key typo (e.g. "tome" -> "time", "goof" -> "good"). Never allow
        // 1-delete/insert truncation (0.92) to rewrite real words like "folder", "peach", "router",
        // "creamy", or "taps", and never override a word the user has already confirmed.
        val overridesRareWord = isKnownExact && !isCommonExact && !isPersonal && !isLearned && !preserveTypedForm &&
            bestFuzzy != null &&
            bestFuzzy.entry.lower.length == lower.length &&
            bestFuzzy.distance <= (if (activeTaps != null) 0.58 else 0.62) &&
            bestFuzzy.entry.frequency >= (exactFreq * 80L).coerceAtLeast(80_000L)

        // Check whether a real common exact word should be overridden by overwhelming bigram context.
        // Without live touch coordinates (e.g. dead-center tap / tests), require extreme bigram evidence
        // (>= 40M, like "going to" / "want to") so valid phrases like "will live" are never clobbered.
        val requiredContextBigram = when {
            activeTaps != null && lower.length >= 3 -> REAL_WORD_CONTEXT_OVERRIDE_MIN_BIGRAM
            lower.length == 2 -> 25_000_000L
            else -> 40_000_000L
        }
        val overridesRealWordByContext = isCommonExact && !isPersonal && !isLearned && !preserveTypedForm &&
            lower.length >= 2 && prevLower != null &&
            exactBigramCount == 0L &&
            exactContextBoost == 0.0 &&
            bestFuzzy != null &&
            bestFuzzy.distance <= (if (activeTaps != null) 0.72 else 0.52) &&
            bigramCountFor(prevLower, bestFuzzy.entry.lower) >= requiredContextBigram &&
            bestFuzzy.entry.frequency >= exactFreq / 2

        val unknownAutoDistLimit = when {
            bestFuzzy == null -> 0.0
            lower.length <= 2 -> when {
                bestFuzzy.contextBoost >= 1.5 -> 1.35
                bestFuzzy.entry.frequency >= 500_000L -> 0.98
                else -> 0.78
            }
            lower.length <= 4 -> if (bestFuzzy.contextBoost >= 1.5) 1.65 else 1.45
            else -> if (bestFuzzy.entry.frequency >= 10_000L) 2.05 else 1.85
        }

        val skipAutoBecauseContextWord = shortcutNeedsContext && !shortcutContextAllowed

        val shouldAutoCorrect = autoCorrectEnabled &&
            !isPersonal && !isBlacklisted && !preserveTypedForm && !preserveAmbiguousWord &&
            !hasPersonalPrefix && !skipAutoBecauseContextWord &&
            bestFuzzy != null &&
            (
                (!isKnownExact && bestFuzzy.distance <= unknownAutoDistLimit) ||
                    overridesRareWord ||
                    overridesRealWordByContext
                )

        // When a strong two-word split exists ("inthe" -> "in the", "alot" -> "a lot", "inbthe" -> "in the")
        // and the fuzzy match isn't an almost-exact 1-key typo, prefer the split!
        val preferStrongSplit = autoCorrectEnabled && !isPersonal && !isBlacklisted &&
            !preserveTypedForm && !preserveAmbiguousWord && !skipAutoBecauseContextWord &&
            split != null && split.strong &&
            (bestFuzzy == null || bestFuzzy.distance > 0.85)

        val autoCorrectWord = when {
            lower == "i" && autoCorrectEnabled && !isBlacklisted -> "I"
            preferStrongSplit -> "${split.first} ${split.second}"
            shouldAutoCorrect -> bestFuzzy.entry.word
            autoCorrectEnabled && !isPersonal && !isBlacklisted && !preserveTypedForm && !preserveAmbiguousWord &&
                !skipAutoBecauseContextWord &&
                split != null && split.strong -> "${split.first} ${split.second}"
            else -> null
        }

        // Build clean top 3 suggestions:
        // Slot 0 = primary/autocorrect (rendered in CENTER of strip in UI),
        // Slot 1 = exact typed escape hatch (rendered on LEFT),
        // Slot 2 = runner-up completion/correction (rendered on RIGHT).
        val ranked = LinkedHashMap<String, SuggestionItem>()

        if (autoCorrectWord != null) {
            ranked[autoCorrectWord.lowercase()] = SuggestionItem(autoCorrectWord, isAutoCorrect = true)
        } else if (isKnownExact) {
            ranked[exactEntry.lower] = SuggestionItem(exactEntry.word, isExactTyped = true)
        } else {
            ranked[lower] = SuggestionItem(composingWord, isExactTyped = true)
        }

        if (autoCorrectWord != null && lower !in ranked) {
            ranked[lower] = SuggestionItem(composingWord, isExactTyped = true)
        }

        for (match in prefixMatches) {
            if (ranked.size >= maxSuggestions) break
            if (match.lower !in ranked) {
                ranked[match.lower] = SuggestionItem(match.word)
            }
        }
        for (fuzzy in fuzzyMatches) {
            if (ranked.size >= maxSuggestions) break
            if (fuzzy.entry.lower !in ranked) {
                ranked[fuzzy.entry.lower] = SuggestionItem(fuzzy.entry.word)
            }
        }
        if (split != null && ranked.size < maxSuggestions) {
            val splitText = "${split.first} ${split.second}"
            if (splitText !in ranked) {
                ranked[splitText] = SuggestionItem(splitText)
            }
        }

        return SuggestionResult(
            items = ranked.values.take(maxSuggestions),
            autoCorrectWord = autoCorrectWord,
        )
    }

    /**
     * Retroactive 1-word-back context repair (iOS / Gboard style):
     * When [currentWord] (e.g. "about") commits right after [previousWord] (e.g. "taking"),
     * if (previousWord, currentWord) has near-zero bigram probability while a 1-edit spatial
     * neighbor of [previousWord] (e.g. "talking") has overwhelming bigram probability with
     * [currentWord] ("talking about" = 25M vs "taking about" = 0), return the corrected word.
     *
     * Guards ensure valid English phrases ("taking care", "went to", "to form the") are never touched.
     */
    fun findRetroactiveCorrection(
        prevPrevWord: String?,
        previousWord: String,
        currentWord: String,
    ): String? {
        val prevLower = previousWord.trim().lowercase()
        val curLower = currentWord.trim().lowercase()
        if (prevLower.length < 3 || curLower.length < 2) return null
        if (prevLower in blacklist || curLower in blacklist) return null
        if (prevLower in PROTECTED_AMBIGUOUS_WORDS || curLower in PROTECTED_AMBIGUOUS_WORDS) return null
        if (isPersonalWord(prevLower) || shouldPreserveTypedForm(previousWord) || shouldPreserveTypedForm(currentWord)) return null

        val ppLower = prevPrevWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        // Fast, safe retroactive contraction repair ("its not" -> "it's not", "well be" -> "we'll be",
        // "were going" -> "we're going", "ill be" -> "I'll be", "lets go" -> "let's go").
        // If it's a context-sensitive homograph and the guard blocked contraction, do NOT fall through
        // into generic SymSpell repair (which would ignore the guard on "he lets go", "they were going", etc.).
        if (prevLower in CONTEXT_CONTRACTION_WORDS) {
            return findRetroactiveContraction(ppLower, prevLower, curLower)
        }

        val existingPairCount = bigramCountFor(prevLower, curLower)
        // If the pair is already well-attested in English ("taking care", "went to"), don't touch it
        if (existingPairCount >= 5_000_000L) return null

        // If prevPrev -> previousWord is itself a very strong intentional pair (e.g. "to form"), be conservative
        val prevPrevStrong = ppLower != null && bigramCountFor(ppLower, prevLower) >= 2_500_000L

        val candidates = collectSymSpellCandidates(prevLower)
        var bestWord: String? = null
        var bestScore = Double.NEGATIVE_INFINITY

        for (cand in candidates) {
            if (cand.lower == prevLower || cand.lower in blacklist) continue
            if (abs(cand.lower.length - prevLower.length) > 1) continue
            val pairCount = bigramCountFor(cand.lower, curLower)
            if (pairCount < RETROACTIVE_MIN_BIGRAM) continue
            val requiredRatio = if (prevPrevStrong) 160L else RETROACTIVE_RATIO
            if (pairCount < existingPairCount.coerceAtLeast(1L) * requiredRatio) continue

            // Must be a very tight typo (single adjacent substitution, transposition, or single missing/extra letter)
            val dist = spatialDamerauLevenshtein(prevLower, cand.lower, cutoff = 1.05)
            if (dist > 1.02) continue

            // If prevPrevWord exists, candidate shouldn't be strictly worse after prevPrev when prevPrevStrong
            if (ppLower != null && prevPrevStrong) {
                val candPrevCount = bigramCountFor(ppLower, cand.lower)
                if (candPrevCount < bigramCountFor(ppLower, prevLower)) continue
            }

            // Rank by joint trigram-like context (prevPrev->cand + cand->cur) minus physical edit distance
            val score = ln(pairCount.toDouble()) + contextBoostFor(cand.lower, ppLower) * 1.8 - dist * 5.2
            if (score > bestScore) {
                bestScore = score
                bestWord = cand.word
            }
        }
        return bestWord
    }

    fun bigramCountFor(prevLower: String, nextLower: String): Long {
        val direct = synchronized(this) { bigramsMap[prevLower]?.get(nextLower) }
        if (direct != null) return direct
        if (DEFAULT_BIGRAMS[prevLower]?.contains(nextLower) == true) return 4_000_000L
        return 0L
    }

    private fun findRetroactiveContraction(ppLower: String?, prevLower: String, curLower: String): String? = when (prevLower) {
        "its" -> if (curLower in ITS_CONTRACTION_FOLLOWERS && ppLower !in POSSESSIVE_BLOCKERS) "it's" else null
        "well" -> if (curLower in WELL_CONTRACTION_FOLLOWERS && ppLower !in WELL_ADVERB_PREDECESSORS) "we'll" else null
        "were" -> if (curLower in WERE_CONTRACTION_FOLLOWERS && ppLower !in WERE_VERB_PREDECESSORS) "we're" else null
        "shell" -> if (curLower in WELL_CONTRACTION_FOLLOWERS && ppLower != "the" && ppLower != "a") "she'll" else null
        "hell" -> if (curLower in WELL_CONTRACTION_FOLLOWERS && ppLower != "the" && ppLower != "what" && ppLower != "in") "he'll" else null
        "lets" -> if (curLower in LETS_FOLLOWERS && ppLower !in LETS_VERB_PREDECESSORS) "let's" else null
        "ill" -> if (curLower in ILL_FOLLOWERS && ppLower !in ILL_ADJECTIVE_PREDECESSORS) "I'll" else null
        "id" -> if (curLower in ID_FOLLOWERS && ppLower !in ID_NOUN_PREDECESSORS) "I'd" else null
        else -> null
    }

    private fun isContextualShortcut(lower: String, prevLower: String?): Boolean = when (lower) {
        "id" -> prevLower == null || prevLower !in ID_NOUN_PREDECESSORS
        "ill" -> prevLower == null || prevLower !in ILL_ADJECTIVE_PREDECESSORS
        "lets" -> prevLower == null || prevLower !in LETS_VERB_PREDECESSORS
        else -> false
    }

    /** Preserve acronyms, camelCase identifiers, and other deliberate mixed-case input. */
    private fun shouldPreserveTypedForm(original: String): Boolean {
        val letters = original.filter { it.isLetter() }
        if (letters.length > 1 && letters.all { it.isUpperCase() }) return true
        return original.length > 1 && original.drop(1).any { it.isUpperCase() }
    }

    private fun resolveDirectShortcut(lower: String, prevLower: String?): String? {
        CONTRACTION_MAP[lower]?.let { return it }
        COMMON_TYPO_SHORTCUTS[lower]?.let { return it }
        if (lower == "id" && isContextualShortcut(lower, prevLower)) return "I'd"
        if (lower == "ill" && isContextualShortcut(lower, prevLower)) return "I'll"
        if (lower == "lets" && isContextualShortcut(lower, prevLower)) return "let's"
        return null
    }

    private fun predictNextWords(previousWord: String?, limit: Int): List<String> {
        val prev = previousWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: return emptyList() // Start of empty field -> let ActionBar show quick-tool shortcuts cleanly

        val out = LinkedHashSet<String>()
        synchronized(this) {
            learnedBigrams[prev]
                ?.entries
                ?.sortedByDescending { it.value }
                ?.forEach { (word, _) ->
                    if (word.lowercase() !in blacklist) out.add(word)
                }
            bigramTopFollowers[prev]?.forEach { target ->
                if (target.lower !in blacklist) out.add(target.word)
            }
        }
        DEFAULT_BIGRAMS[prev]?.forEach { w ->
            if (w.lowercase() !in blacklist) out.add(w)
        }
        if (out.isEmpty()) {
            out.addAll(listOf("the", "to", "and"))
        }
        return out.take(limit)
    }

    private fun findPrefixMatches(lowerPrefix: String, limit: Int, prev: String? = null): List<WordEntry> {
        val bucketKey = if (lowerPrefix.length >= 2) lowerPrefix.substring(0, 2) else lowerPrefix.substring(0, 1)
        val candidates = synchronized(this) {
            val bucket = prefixBuckets[bucketKey] ?: return emptyList()
            // Buckets are frequency-sorted! Scanning the top window finds all high-value
            // prefix completions in microseconds without copying/sorting thousands of entries.
            val out = ArrayList<WordEntry>(32)
            val scanLimit = min(bucket.size, if (lowerPrefix.length == 1) 140 else 450)
            for (i in 0 until scanLimit) {
                val e = bucket[i]
                if (e.lower.startsWith(lowerPrefix) && e.lower !in blacklist) {
                    out.add(e)
                    if (out.size >= 24) break
                }
            }
            out
        }
        return candidates
            .sortedByDescending { entry ->
                val learnedBoost = (learnedUnigrams[entry.lower] ?: 0) * 1.5
                val exactBonus = if (entry.lower == lowerPrefix) 4.0 else 0.0
                val lengthPenalty = (entry.lower.length - lowerPrefix.length) * 0.35
                entry.logFreq + learnedBoost + exactBonus + contextBoostFor(entry.lower, prev) - lengthPenalty
            }
            .take(limit)
    }

    /** Bigram context bonus (learned first, then 55k real English bigrams, then built-in fallback). */
    fun contextBoostFor(lowerWord: String, prev: String?): Double {
        val p = prev?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return 0.0
        val learned = synchronized(this) {
            learnedBigrams[p]?.keys?.any { it.lowercase() == lowerWord } == true
        }
        if (learned) return LEARNED_CONTEXT_BOOST
        val bigramCnt = synchronized(this) { bigramsMap[p]?.get(lowerWord) }
        if (bigramCnt != null && bigramCnt > 0L) {
            return bigramCountToBoost(bigramCnt)
        }
        if (DEFAULT_BIGRAMS[p]?.contains(lowerWord) == true) return DEFAULT_CONTEXT_BOOST
        return 0.0
    }

    private data class SplitCorrection(val first: String, val second: String, val strong: Boolean)

    private fun resolveSplitWord(raw: String): Pair<String, Long>? {
        val mapped = SPLIT_CONTRACTION_MAP[raw]
        if (mapped != null) {
            val e = entriesByLower[mapped.lowercase()]
            val freq = e?.frequency ?: 5_000_000L
            if (mapped.lowercase() in blacklist) return null
            return mapped to freq
        }
        val e = entriesByLower[raw] ?: return null
        if (e.lower in blacklist) return null
        return e.word to e.frequency
    }

    /**
     * Split a run-together typing ("inthe" -> "in the", "imgoing" -> "I'm going", "dontknow" -> "don't know")
     * AND catch missed spacebar hits where a thumb tapped b/v/n/m/c instead of Space ("inbthe" -> "in the").
     */
    private fun findSplitCorrection(lower: String): SplitCorrection? {
        var best: SplitCorrection? = null
        var bestScore = 0.0
        synchronized(this) {
            // 1. Direct two-word split (including contraction forms like "im", "dont", "cant", "its")
            for (i in 1 until lower.length) {
                val leftStr = lower.substring(0, i)
                val rightStr = lower.substring(i)
                if (leftStr.length == 1 && leftStr != "i" && leftStr != "a") continue
                if (rightStr.length == 1 && rightStr != "i" && rightStr != "a") continue
                val (aWord, aFreq) = resolveSplitWord(leftStr) ?: continue
                val (bWord, bFreq) = resolveSplitWord(rightStr) ?: continue
                val bgBoost = contextBoostFor(bWord.lowercase(), aWord.lowercase())
                val score = ln(aFreq + 1.0) + ln(bFreq + 1.0) + bgBoost * 1.6
                if (score > bestScore) {
                    bestScore = score
                    val strong = (aFreq >= SPLIT_STRONG_MIN_FREQ && bFreq >= SPLIT_STRONG_MIN_FREQ) ||
                        bigramCountFor(aWord.lowercase(), bWord.lowercase()) >= 4_000_000L ||
                        (leftStr in SPLIT_CONTRACTION_MAP && bFreq >= 120_000L) ||
                        (rightStr in SPLIT_CONTRACTION_MAP && aFreq >= 120_000L)
                    best = SplitCorrection(aWord, bWord, strong)
                }
            }
            if (best?.strong == true) return best

            // 2. Missed spacebar typo (b, v, n, m, c sit right above Space on QWERTY!)
            if (lower.length >= 5) {
                for (i in 1 until lower.length - 1) {
                    if (lower[i] !in SPACEBAR_NEIGHBORS) continue
                    val leftStr = lower.substring(0, i)
                    val rightStr = lower.substring(i + 1)
                    if (leftStr.length == 1 && leftStr != "i" && leftStr != "a") continue
                    if (rightStr.length == 1 && rightStr != "i" && rightStr != "a") continue
                    val (aWord, aFreq) = resolveSplitWord(leftStr) ?: continue
                    val (bWord, bFreq) = resolveSplitWord(rightStr) ?: continue
                    val bgCount = bigramCountFor(aWord.lowercase(), bWord.lowercase())
                    val strong = (aFreq >= 400_000L && bFreq >= 400_000L && bgCount >= 2_000_000L) ||
                        bgCount >= 8_000_000L
                    if (!strong) continue
                    val score = ln(aFreq + 1.0) + ln(bFreq + 1.0) + contextBoostFor(bWord.lowercase(), aWord.lowercase()) * 1.8 - 1.2
                    if (score > bestScore) {
                        bestScore = score
                        best = SplitCorrection(aWord, bWord, true)
                    }
                }
            }
        }
        return best
    }

    private data class FuzzyCandidate(
        val entry: WordEntry,
        val distance: Double,
        val contextBoost: Double,
        val score: Double,
    )

    private fun collectSymSpellCandidates(lowerInput: String): List<WordEntry> {
        val len = lowerInput.length
        val seen = HashSet<String>(96)
        val out = ArrayList<WordEntry>(96)

        synchronized(this) {
            fun addEntry(e: WordEntry) {
                if (e.lower != lowerInput && e.lower !in blacklist && seen.add(e.lower)) {
                    out.add(e)
                }
            }
            // 1. Insertions: words whose 1-delete equals lowerInput ("ou" -> "you", "alking" -> "talking")
            deleteIndex[lowerInput]?.forEach { addEntry(it) }

            // 2. Deletions, substitutions, and transpositions via 1-deletes of lowerInput
            for (i in 0 until len) {
                if (i > 0 && lowerInput[i] == lowerInput[i - 1]) continue
                val del = if (i == 0) {
                    lowerInput.substring(1)
                } else if (i == len - 1) {
                    lowerInput.substring(0, len - 1)
                } else {
                    lowerInput.substring(0, i) + lowerInput.substring(i + 1)
                }
                entriesByLower[del]?.let { addEntry(it) }
                deleteIndex[del]?.forEach { addEntry(it) }
            }

            // 3. Adjacent transpositions directly (catches transposition when word wasn't in 1-delete overlap)
            if (len >= 2) {
                val chars = lowerInput.toCharArray()
                for (i in 0 until len - 1) {
                    if (chars[i] == chars[i + 1]) continue
                    val tmp = chars[i]
                    chars[i] = chars[i + 1]
                    chars[i + 1] = tmp
                    val swapped = String(chars)
                    entriesByLower[swapped]?.let { addEntry(it) }
                    deleteIndex[swapped]?.forEach { addEntry(it) }
                    chars[i + 1] = chars[i]
                    chars[i] = tmp
                }
            }
        }
        return out
    }

    private fun findFuzzyMatches(
        lowerInput: String,
        maxEditDist: Double,
        limit: Int,
        prev: String? = null,
        tapPoints: List<TapPoint>? = null,
        keyGeometry: KeyGeometry? = null,
        symSpellOnly: Boolean = false,
    ): List<FuzzyCandidate> {
        val len = lowerInput.length
        val pool = ArrayList<WordEntry>(128)
        val seen = HashSet<String>(160)

        // Step A: O(len) SymSpell 1-edit & transposition candidates (sub-0.2ms!)
        for (e in collectSymSpellCandidates(lowerInput)) {
            if (seen.add(e.lower)) pool.add(e)
        }

        // Step B: Top bigram followers of previousWord (ensures strong contextual words like
        // "are" + "oi" -> "you" or "even" + "taking" -> "talking" are ALWAYS scored!)
        if (prev != null) {
            synchronized(this) {
                bigramTopFollowers[prev]?.forEach { target ->
                    if (abs(target.lower.length - len) <= 2) {
                        val e = entriesByLower[target.lower]
                        if (e != null && e.lower != lowerInput && e.lower !in blacklist && seen.add(e.lower)) {
                            pool.add(e)
                        }
                    }
                }
            }
        }

        // Step C: Fast 2-edit recall using existing frequency-sorted prefixBuckets (2-char + 1-char)
        // plus bounded length-bucket scan for first-char typos. Covers 2-edit typos across the full
        // 45k vocabulary (e.g. "autocoerct" -> "autocorrect", "frustrtng" -> "frustrating") in < 0.5 ms!
        if (!symSpellOnly) {
            val extraCap = when {
                len <= 3 -> 280
                len <= 5 -> 450
                else -> 320
            }
            synchronized(this) {
                val minLen = (len - 1).coerceAtLeast(1)
                val maxLen = if (len >= 6) len + 2 else len + 1
                // C1. Same 2-char prefix (catches deep 2-edit typos on medium/long words regardless of rank)
                if (len >= 4) {
                    val p2 = prefixBuckets[lowerInput.substring(0, 2)]
                    if (p2 != null) {
                        var added = 0
                        for (e in p2) {
                            if (e.lower.length in minLen..maxLen && e.lower != lowerInput && e.lower !in blacklist) {
                                if (seen.add(e.lower)) {
                                    pool.add(e)
                                    if (++added >= 240) break
                                }
                            }
                        }
                    }
                }
                // C2. Same 1-char prefix (catches 2nd-char + later-char 2-edit typos across full vocab)
                if (len >= 4) {
                    val p1 = prefixBuckets[lowerInput.substring(0, 1)]
                    if (p1 != null) {
                        var added = 0
                        for (e in p1) {
                            if (e.lower.length in minLen..maxLen && e.lower != lowerInput && e.lower !in blacklist) {
                                if (seen.add(e.lower)) {
                                    pool.add(e)
                                    if (++added >= 280) break
                                }
                            }
                        }
                    }
                }
                // C3. Top frequency length buckets (catches 1st-char adjacent/transposed 2-edit typos)
                for (l in minLen..maxLen) {
                    val b = lengthBuckets[l] ?: continue
                    val cap = min(b.size, if (l == len + 2) 220 else extraCap)
                    for (i in 0 until cap) {
                        val e = b[i]
                        if (e.lower == lowerInput || e.lower in blacklist) continue
                        // Keep fast 2-edit fallback focused on plausible words (same/adjacent/shifted first char)
                        val plausibleStart = e.lower[0] == lowerInput[0] ||
                            isQwertyAdjacent(e.lower[0], lowerInput[0]) ||
                            (len >= 2 && e.lower[0] == lowerInput[1]) ||
                            (e.lower.length >= 2 && e.lower[1] == lowerInput[0])
                        if (plausibleStart && seen.add(e.lower)) {
                            pool.add(e)
                        }
                    }
                }
            }
        }

        val results = ArrayList<FuzzyCandidate>(24)
        for (entry in pool) {
            val dist = if (tapPoints != null && keyGeometry != null) {
                touchSpatialDamerauLevenshtein(lowerInput, entry.lower, tapPoints, keyGeometry, maxEditDist)
            } else {
                spatialDamerauLevenshtein(lowerInput, entry.lower, maxEditDist)
            }
            if (dist <= maxEditDist) {
                val learnedBoost = (learnedUnigrams[entry.lower] ?: 0) * 1.2
                val ctxBoost = contextBoostFor(entry.lower, prev)
                val score = entry.logFreq + learnedBoost + ctxBoost * 2.0 - dist * 5.6
                results.add(FuzzyCandidate(entry, dist, ctxBoost, score))
            }
        }
        return results.sortedByDescending { it.score }.take(limit)
    }

    /**
     * Zero-allocation rolling-row keyboard-geometry Damerau-Levenshtein distance.
     * Uses continuous QWERTY Euclidean distances instead of crude binary adjacency.
     */
    fun spatialDamerauLevenshtein(a: String, b: String, cutoff: Double = 3.0): Double {
        val m = a.length
        val n = b.length
        if (abs(m - n) > cutoff + 0.5) return cutoff + 1.0
        // No row-minimum early abandon: a transposition may skip a row, so that minimum is not
        // a lower bound on the final alignment. The length check above still bounds the work.
        val rows = ensureScratch(n + 1)
        var prev2 = rows[0]
        var prev1 = rows[1]
        var cur = rows[2]

        for (j in 0..n) prev1[j] = j * 0.92

        for (i in 1..m) {
            cur[0] = i * 0.92
            val ca = a[i - 1]
            for (j in 1..n) {
                val cb = b[j - 1]
                val subCost = if (ca == cb) 0.0 else qwertySubCost(ca, cb)
                val insCost = if (j > 1 && b[j - 1] == b[j - 2]) 0.55 else 0.92
                val delCost = if (i > 1 && a[i - 1] == a[i - 2]) 0.55 else 0.92
                var best = min(
                    min(prev1[j] + delCost, cur[j - 1] + insCost),
                    prev1[j - 1] + subCost,
                )
                if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                    best = min(best, prev2[j - 2] + 0.50)
                }
                cur[j] = best
            }
            val tmp = prev2
            prev2 = prev1
            prev1 = cur
            cur = tmp
        }
        return prev1[n]
    }

    /**
     * Touch-coordinate-aware Damerau-Levenshtein distance:
     * Uses the user's ACTUAL thumb-down (normX, normY) coordinate for every typed position `i`
     * to measure exact key-width distance to candidate character `b[j-1]`.
     * A tap straddling the edge of 'k' and 'l' pays ~0.22 for 'l' vs ~0.75 for 'j'!
     */
    fun touchSpatialDamerauLevenshtein(
        a: String,
        b: String,
        tapPoints: List<TapPoint>,
        geom: KeyGeometry,
        cutoff: Double = 3.0,
    ): Double {
        val m = a.length
        val n = b.length
        if (abs(m - n) > cutoff + 0.5) return cutoff + 1.0
        val invW = 1.0 / geom.keyWidthNorm.coerceAtLeast(0.02f).toDouble()
        val invH = 1.0 / geom.keyHeightNorm.coerceAtLeast(0.02f).toDouble()
        val rows = ensureScratch(n + 1)
        var prev2 = rows[0]
        var prev1 = rows[1]
        var cur = rows[2]

        for (j in 0..n) prev1[j] = j * 0.92

        for (i in 1..m) {
            cur[0] = i * 0.92
            val ca = a[i - 1]
            val tap = tapPoints[i - 1]
            for (j in 1..n) {
                val cb = b[j - 1]
                val subCost = if (ca == cb) {
                    0.0
                } else {
                    val cPos = geom.centers[cb]
                    if (cPos != null) {
                        val dx = (tap.normX - cPos.first) * invW
                        val dy = (tap.normY - cPos.second) * invH
                        val d = hypot(dx, dy)
                        when {
                            d <= 0.55 -> 0.16
                            d <= 1.05 -> 0.16 + (d - 0.55) * 0.58
                            d <= 1.65 -> 0.45 + (d - 1.05) * 0.72
                            d <= 2.15 -> 0.95
                            else -> 1.18
                        }
                    } else {
                        qwertySubCost(ca, cb)
                    }
                }
                val insCost = if (j > 1 && b[j - 1] == b[j - 2]) 0.55 else 0.92
                val delCost = if (i > 1 && a[i - 1] == a[i - 2]) 0.55 else 0.92
                var best = min(
                    min(prev1[j] + delCost, cur[j - 1] + insCost),
                    prev1[j - 1] + subCost,
                )
                if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                    best = min(best, prev2[j - 2] + 0.48)
                }
                cur[j] = best
            }
            val tmp = prev2
            prev2 = prev1
            prev1 = cur
            cur = tmp
        }
        return prev1[n]
    }

    private fun ensureScratch(size: Int): Array<DoubleArray> {
        var rows = dpScratch.get()!!
        if (rows[0].size < size) {
            val newSize = (size + 16).coerceAtLeast(48)
            rows = Array(3) { DoubleArray(newSize) }
            dpScratch.set(rows)
        }
        return rows
    }

    companion object {
        private const val PERSONAL_WORD_FREQ = 35_000_000L
        private const val LEARNED_WORD_FREQ = 12_000_000L
        private const val MAX_PERSISTED_UNIGRAMS = 500
        private const val MAX_PERSISTED_BIGRAM_HEADS = 250
        private const val RARE_WORD_THRESHOLD = 4_000L
        private const val DELETE_BUCKET_CAP = 24
        private const val LEARNED_CONTEXT_BOOST = 3.2
        private const val DEFAULT_CONTEXT_BOOST = 1.6
        private const val SPLIT_STRONG_MIN_FREQ = 250_000L
        private const val REAL_WORD_CONTEXT_OVERRIDE_MIN_BIGRAM = 2_500_000L
        private const val RETROACTIVE_MIN_BIGRAM = 2_500_000L
        private const val RETROACTIVE_RATIO = 40L

        /** Only protect genuine shell/CLI commands or fragments users intentionally type raw. */
        private val PROTECTED_AMBIGUOUS_WORDS = setOf(
            "ls",
        )

        private val SPACEBAR_NEIGHBORS = setOf('b', 'v', 'n', 'm', 'c')

        private val SPLIT_CONTRACTION_MAP: Map<String, String> = mapOf(
            "im" to "I'm",
            "ive" to "I've",
            "ill" to "I'll",
            "id" to "I'd",
            "dont" to "don't",
            "cant" to "can't",
            "wont" to "won't",
            "didnt" to "didn't",
            "doesnt" to "doesn't",
            "isnt" to "isn't",
            "arent" to "aren't",
            "wasnt" to "wasn't",
            "werent" to "weren't",
            "havent" to "haven't",
            "hasnt" to "hasn't",
            "hadnt" to "hadn't",
            "wouldnt" to "wouldn't",
            "couldnt" to "couldn't",
            "shouldnt" to "shouldn't",
            "thats" to "that's",
            "its" to "it's",
            "youre" to "you're",
            "theyre" to "they're",
            "whats" to "what's",
            "heres" to "here's",
            "theres" to "there's",
            "hes" to "he's",
            "shes" to "she's",
            "lets" to "let's",
        )

        private val json = Json { ignoreUnknownKeys = true }

        fun parseWordListJson(raw: String): List<String> {
            if (raw.isBlank()) return emptyList()
            return try {
                json.decodeFromString<List<String>>(raw)
            } catch (_: Throwable) {
                emptyList()
            }
        }

        fun serializeWordListJson(words: List<String>): String =
            json.encodeToString(words.distinct())

        private fun startEndKey(start: Char, end: Char): Int = (start.code shl 8) or end.code

        private fun bigramCountToBoost(count: Long): Double {
            // Smooth log boost: 250k -> ~0.9, 5M -> ~2.0, 50M -> ~2.9, 500M -> ~3.8
            val lg = ln(count.coerceAtLeast(1L).toDouble())
            return ((lg - 10.5) * 0.42).coerceIn(0.6, 4.2)
        }

        // Normalized QWERTY key coordinates for spatial typo weighting
        private val QWERTY_POS: Map<Char, Pair<Float, Float>> = buildMap {
            val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val offsets = listOf(0f, 0.45f, 1.35f)
            rows.forEachIndexed { r, row ->
                row.forEachIndexed { c, ch ->
                    put(ch, (c + offsets[r]) to r.toFloat())
                }
            }
        }

        // Precomputed 26x26 continuous QWERTY substitution cost matrix (zero allocations in hot loop)
        // Direct horizontal neighbor (d=1.00) -> 0.38, row-staggered (d=1.10) -> 0.46, diagonal (d=1.42) -> 0.60,
        // two keys away -> 0.95, cross-keyboard -> 1.18 (more expensive than adjacent/missing key).
        private val QWERTY_SUB_TABLE: DoubleArray = DoubleArray(26 * 26) { idx ->
            val a = ('a'.code + idx / 26).toChar()
            val b = ('a'.code + idx % 26).toChar()
            if (a == b) {
                0.0
            } else {
                val pa = QWERTY_POS[a]
                val pb = QWERTY_POS[b]
                if (pa == null || pb == null) {
                    1.18
                } else {
                    val d = hypot((pa.first - pb.first).toDouble(), (pa.second - pb.second).toDouble())
                    when {
                        d <= 1.02 -> 0.38
                        d <= 1.60 -> 0.38 + (d - 1.0) * 0.58
                        d <= 2.10 -> 0.95
                        else -> 1.18
                    }
                }
            }
        }

        private fun qwertySubCost(a: Char, b: Char): Double {
            if (a == b) return 0.0
            val ia = a.code - 'a'.code
            val ib = b.code - 'a'.code
            if (ia in 0..25 && ib in 0..25) return QWERTY_SUB_TABLE[ia * 26 + ib]
            return 1.0
        }

        fun isQwertyAdjacent(a: Char, b: Char): Boolean {
            if (a == b) return true
            val ia = a.code - 'a'.code
            val ib = b.code - 'a'.code
            if (ia in 0..25 && ib in 0..25) return QWERTY_SUB_TABLE[ia * 26 + ib] <= 0.60
            return false
        }

        // Smart exclusion lists: "id" / "ill" / "lets" default to contractions (even at start
        // of sentence where prev == null) unless preceded by noun/adjective/subject context.
        private val ID_NOUN_PREDECESSORS = setOf(
            "my", "your", "his", "her", "their", "our", "an", "the", "this", "that",
            "photo", "user", "app", "apple", "face", "touch", "student", "state",
            "valid", "fake", "caller", "order", "session", "client", "device", "tax",
            "new", "old", "steam", "discord", "email", "login", "account", "card",
            "badge", "number", "code", "field", "token", "key", "unique", "player",
        )

        private val CONTEXT_CONTRACTION_WORDS = setOf(
            "its", "well", "were", "shell", "hell", "lets", "ill", "id",
        )

        private val ILL_ADJECTIVE_PREDECESSORS = setOf(
            "feel", "feeling", "felt", "very", "so", "too", "mentally", "terminally",
            "chronically", "seriously", "critically", "severely", "became", "become",
            "get", "getting", "got", "am", "is", "was", "are", "were", "be", "been", "look",
            "looks", "looked", "seem", "seems", "seemed", "sick", "fall", "fell", "fallen",
            "the", "an", "this", "that",
        )

        private val LETS_VERB_PREDECESSORS = setOf(
            "he", "she", "it", "that", "this", "who", "never", "always", "god",
            "mom", "dad", "boss", "teacher", "coach", "system", "app", "android",
            "game", "phone", "browser", "windows", "linux",
        )

        private val POSSESSIVE_BLOCKERS = setOf(
            "in", "on", "of", "by", "from", "with", "for", "at", "into", "over", "under", "to",
        )
        private val ITS_CONTRACTION_FOLLOWERS = setOf(
            "not", "been", "going", "just", "really", "so", "too", "a", "an", "the",
            "fine", "good", "bad", "great", "weird", "broken", "trash", "garbage",
            "still", "always", "never", "like", "hard", "easy", "crazy", "wild",
            "working", "done", "over", "here", "there", "pretty", "literally", "totally",
            "already", "also", "only", "even", "actually", "probably", "definitely", "possible",
            "okay", "ok", "true", "false", "wrong", "right", "time", "getting", "about",
        )
        private val WELL_ADVERB_PREDECESSORS = setOf(
            "as", "very", "so", "too", "pretty", "really", "quite", "how", "doing",
            "did", "does", "done", "going", "went", "gone", "worked", "works", "sleep",
            "slept", "eat", "ate", "feel", "felt", "know", "knew", "known", "plays",
            "played", "looks", "looked", "fits", "fit", "runs", "ran", "not", "all",
        )
        private val WELL_CONTRACTION_FOLLOWERS = setOf(
            "be", "get", "see", "do", "have", "go", "make", "take", "need", "know",
            "try", "let", "check", "figure", "fix", "work", "talk", "send", "find",
            "keep", "start", "stop", "just", "probably", "definitely", "still",
        )
        private val WERE_VERB_PREDECESSORS = setOf(
            "we", "you", "they", "who", "that", "what", "which", "people", "things",
            "guys", "kids", "friends", "there", "all", "both", "many", "some", "these", "those",
        )
        private val WERE_CONTRACTION_FOLLOWERS = setOf(
            "going", "gonna", "not", "trying", "getting", "doing", "making", "looking",
            "working", "talking", "waiting", "running", "coming", "leaving", "having",
            "using", "able", "ready", "good", "fine", "done", "still", "just", "all",
            "here", "there", "about", "pretty", "really", "so", "sorry", "sure",
        )
        private val LETS_FOLLOWERS = setOf(
            "go", "get", "do", "see", "make", "try", "talk", "check", "run", "test",
            "build", "fix", "keep", "start", "stop", "play", "grab", "meet", "head",
            "not", "just", "be", "call", "figure", "ship", "move",
        )
        private val ILL_FOLLOWERS = setOf(
            "be", "get", "do", "try", "check", "let", "send", "make", "take", "go",
            "see", "talk", "call", "fix", "test", "push", "figure", "just", "probably",
            "definitely", "have", "need", "keep", "start", "stop", "grab", "wait",
        )
        private val ID_FOLLOWERS = setOf(
            "love", "like", "rather", "prefer", "hate", "be", "have", "say", "guess",
            "bet", "probably", "definitely", "totally", "honestly", "still", "just", "never",
            "actually", "do", "go", "get", "want", "need",
        )

        private val CONTRACTION_MAP: Map<String, String> = mapOf(
            "im" to "I'm",
            "ive" to "I've",
            "dont" to "don't",
            "cant" to "can't",
            "wont" to "won't",
            "didnt" to "didn't",
            "isnt" to "isn't",
            "arent" to "aren't",
            "wasnt" to "wasn't",
            "werent" to "weren't",
            "doesnt" to "doesn't",
            "havent" to "haven't",
            "hasnt" to "hasn't",
            "hadnt" to "hadn't",
            "wouldnt" to "wouldn't",
            "couldnt" to "couldn't",
            "shouldnt" to "shouldn't",
            "mustnt" to "mustn't",
            "neednt" to "needn't",
            "mightnt" to "mightn't",
            "thats" to "that's",
            "youre" to "you're",
            "youve" to "you've",
            "youll" to "you'll",
            "youd" to "you'd",
            "theyre" to "they're",
            "theyve" to "they've",
            "theyll" to "they'll",
            "theyd" to "they'd",
            "weve" to "we've",
            "hes" to "he's",
            "shes" to "she's",
            "theres" to "there's",
            "heres" to "here's",
            "whats" to "what's",
            "whos" to "who's",
            "wheres" to "where's",
            "whens" to "when's",
            "hows" to "how's",
            "whys" to "why's",
            "lets" to "let's",
            "aint" to "ain't",
            "yall" to "y'all",
            "itll" to "it'll",
            "itd" to "it'd",
            "maam" to "ma'am",
            "oclock" to "o'clock",
            // Broken apostrophe contraction fragments
            "don" to "don't",
            "didn" to "didn't",
            "doesn" to "doesn't",
            "isn" to "isn't",
            "aren" to "aren't",
            "wasn" to "wasn't",
            "weren" to "weren't",
            "haven" to "haven't",
            "hasn" to "hasn't",
            "hadn" to "hadn't",
            "wouldn" to "wouldn't",
            "couldn" to "couldn't",
            "shouldn" to "shouldn't",
        )

        private val COMMON_TYPO_SHORTCUTS: Map<String, String> = mapOf(
            "teh" to "the",
            "adn" to "and",
            "taht" to "that",
            "thta" to "that",
            "waht" to "what",
            "wht" to "what",
            "yuo" to "you",
            "jsut" to "just",
            "ahve" to "have",
            "hvae" to "have",
            "nave" to "have",
            "wiht" to "with",
            "wtih" to "with",
            "fomr" to "from",
            "knwo" to "know",
            "konw" to "know",
            "abotu" to "about",
            "abuot" to "about",
            "becuase" to "because",
            "beacuse" to "because",
            "bcuz" to "because",
            "thnik" to "think",
            "rigth" to "right",
            "rgiht" to "right",
            "gonig" to "going",
            "goign" to "going",
            "realy" to "really",
            "relly" to "really",
            "alwyas" to "always",
            "shoudl" to "should",
            "woudl" to "would",
            "coudl" to "could",
            "peopel" to "people",
            "peole" to "people",
            "diffrent" to "different",
            "somthing" to "something",
            "evrything" to "everything",
            "definitly" to "definitely",
            "definately" to "definitely",
            "probaly" to "probably",
            "probly" to "probably",
            "tommorow" to "tomorrow",
            "tomorow" to "tomorrow",
            "recieve" to "receive",
            "seperate" to "separate",
            "occured" to "occurred",
            "untill" to "until",
            "thier" to "their",
            "freind" to "friend",
            "beleive" to "believe",
            "wierd" to "weird",
            "alot" to "a lot",
            "inteh" to "in the",
            "andteh" to "and the",
            "ofcourse" to "of course",
            "thankyou" to "thank you",
            "rightnow" to "right now",
            "nevermind" to "never mind",
            "keybaord" to "keyboard",
            "didint" to "didn't",
            "shouldent" to "shouldn't",
            "couldent" to "couldn't",
            "wouldent" to "wouldn't",
            "uf" to "if",
            "un" to "in",
            "il" to "I'll",
            "lt" to "it",
            "ls" to "is",
            "lf" to "if",
            "ln" to "in",
            // High-frequency everyday phone typos
            "hte" to "the",
            "tge" to "the",
            "nad" to "and",
            "htat" to "that",
            "tht" to "that",
            "tihs" to "this",
            "thsi" to "this",
            "htis" to "this",
            "oyu" to "you",
            "hwo" to "how",
            "woh" to "who",
            "hwat" to "what",
            "whcih" to "which",
            "wich" to "which",
            "whne" to "when",
            "wehn" to "when",
            "whre" to "where",
            "wheer" to "where",
            "wnat" to "want",
            "haev" to "have",
            "rfom" to "from",
            "baout" to "about",
            "jstu" to "just",
            "kwno" to "know",
            "nkow" to "know",
            "liek" to "like",
            "lkie" to "like",
            "cna" to "can",
            "acn" to "can",
            "rihgt" to "right",
            "riht" to "right",
            "rlealy" to "really",
            "alwasy" to "always",
            "shoud" to "should",
            "woud" to "would",
            "coud" to "could",
            "poeple" to "people",
            "pople" to "people",
            "mroe" to "more",
            "moer" to "more",
            "sned" to "send",
            "sedn" to "send",
            "yeha" to "yeah",
            "yaeh" to "yeah",
            "yeap" to "yep",
            "sometihng" to "something",
            "somethign" to "something",
            "everythign" to "everything",
            "everthing" to "everything",
            "anythign" to "anything",
            "nothign" to "nothing",
            "becasue" to "because",
            "compltly" to "completely",
            "completly" to "completely",
            "absolutly" to "absolutely",
            "absoulte" to "absolute",
            "unfortunatly" to "unfortunately",
            "immediatly" to "immediately",
            "differnt" to "different",
            "diffrnt" to "different",
            "probabl" to "probably",
            "tomorw" to "tomorrow",
            "yestarday" to "yesterday",
            "yesterdy" to "yesterday",
            "mornign" to "morning",
            "mornig" to "morning",
            "evning" to "evening",
            "tonihgt" to "tonight",
            "plase" to "please",
            "plesae" to "please",
            "pleas" to "please",
            "sorrry" to "sorry",
            "sory" to "sorry",
            "thnaks" to "thanks",
            "thansk" to "thanks",
            "thnks" to "thanks",
            "welcom" to "welcome",
            "wlecome" to "welcome",
            "bfore" to "before",
            "befroe" to "before",
            "afetr" to "after",
            "alredy" to "already",
            "alraedy" to "already",
            "keybord" to "keyboard",
            "keybard" to "keyboard",
            "keyboad" to "keyboard",
            "messgae" to "message",
            "mesage" to "message",
            "phoen" to "phone",
            "pohne" to "phone",
            "thign" to "thing",
            "thigns" to "things",
            "thnk" to "think",
            "wrking" to "working",
            "wrok" to "work",
            "wroking" to "working",
            "awesmoe" to "awesome",
            "awsome" to "awesome",
            "godo" to "good",
            "goood" to "good",
            "rember" to "remember",
            "happend" to "happened",
            "intersting" to "interesting",
            "intresting" to "interesting",
            "suprise" to "surprise",
            "goverment" to "government",
            "enviroment" to "environment",
            "resturant" to "restaurant",
            "restaraunt" to "restaurant",
            "specifcly" to "specifically",
            "apreciate" to "appreciate",
            "accomodate" to "accommodate",
            "buisness" to "business",
            "calender" to "calendar",
            "febuary" to "February",
            "libary" to "library",
            "neccessary" to "necessary",
            "necesary" to "necessary",
            "occuring" to "occurring",
            "priviledge" to "privilege",
            "questionaire" to "questionnaire",
            "reccommend" to "recommend",
            "succesful" to "successful",
            "truely" to "truly",
            "usualy" to "usually",
            "begining" to "beginning",
            "commited" to "committed",
            "existance" to "existence",
            "experince" to "experience",
            "independant" to "independent",
            "knowlege" to "knowledge",
            "noticable" to "noticeable",
            "prefered" to "preferred",
            "refered" to "referred",
            "seperately" to "separately",
            "similiar" to "similar",
            "tounge" to "tongue",
            "vacume" to "vacuum",
            "aswell" to "as well",
            "atleast" to "at least",
            "infront" to "in front",
            "eachother" to "each other",
            "goodmorning" to "good morning",
            "goodnight" to "good night",
            "idont" to "I don't",
            "icant" to "I can't",
            "imgoing" to "I'm going",
            "imnot" to "I'm not",
            "dontknow" to "don't know",
            "cantwait" to "can't wait",
            "illbe" to "I'll be",
            "thatsnot" to "that's not",
            "itsnot" to "it's not",
            "letmeknow" to "let me know",
            "onmyway" to "on my way",
        )

        private val DEFAULT_BIGRAMS: Map<String, List<String>> = mapOf(
            "i" to listOf("am", "have", "think"),
            "i'm" to listOf("not", "going", "just"),
            "i'll" to listOf("be", "let", "check"),
            "i've" to listOf("been", "got", "never"),
            "don't" to listOf("know", "think", "worry"),
            "can't" to listOf("wait", "believe", "even"),
            "thank" to listOf("you", "god", "goodness"),
            "thanks" to listOf("for", "so", "again"),
            "good" to listOf("morning", "night", "luck"),
            "see" to listOf("you", "if", "what"),
            "let" to listOf("me", "us", "you"),
            "let's" to listOf("go", "get", "do"),
            "on" to listOf("my", "the", "it"),
            "my" to listOf("way", "phone", "bad"),
            "how" to listOf("are", "about", "much"),
            "what" to listOf("are", "is", "do"),
            "are" to listOf("you", "we", "they"),
            "do" to listOf("you", "it", "not"),
            "going" to listOf("to", "be", "on"),
            "want" to listOf("to", "me", "it"),
            "need" to listOf("to", "a", "some"),
            "have" to listOf("a", "to", "you"),
            "that's" to listOf("a", "not", "awesome"),
            "it's" to listOf("not", "a", "going"),
            "you" to listOf("are", "can", "want"),
            "hey" to listOf("there", "kaori", "how"),
            "just" to listOf("a", "got", "wanted"),
            "will" to listOf("be", "do", "let"),
            "be" to listOf("there", "right", "able"),
        )
    }
}
