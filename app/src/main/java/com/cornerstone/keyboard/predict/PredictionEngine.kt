package com.cornerstone.keyboard.predict

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min

data class WordEntry(
    val word: String,
    val lower: String,
    val frequency: Long,
    val logFreq: Double,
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
    private val blacklist = HashSet<String>()
    private val learnedUnigrams = HashMap<String, Int>()
    private val learnedBigrams = HashMap<String, MutableMap<String, Int>>()

    private var bucketsDirty = false

    // Thread-local reusable DP scratch rows — zero heap allocations inside hot scoring loops.
    private val dpScratch = ThreadLocal.withInitial {
        Array(3) { DoubleArray(40) }
    }

    @Volatile
    var isLoaded: Boolean = false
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

            var loadedCount = 0
            for (raw in lines) {
                val tab = raw.indexOf('\t')
                if (tab <= 0) continue
                val word = raw.substring(0, tab).trim()
                val freq = raw.substring(tab + 1).trim().toLongOrNull() ?: continue
                if (word.isEmpty()) continue
                addDictionaryWordInternal(word, freq, indexDeletes = loadedCount < SYMSPELL_INDEX_CAP)
                loadedCount++
            }
            sortAllBucketsLocked()
            loadBigramsLocked(bigramLines)
            isLoaded = true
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

    private fun sortAllBucketsLocked() {
        for ((_, list) in lengthBuckets) {
            list.sortByDescending { it.frequency }
        }
        for ((_, list) in prefixBuckets) {
            list.sortByDescending { it.frequency }
        }
        for ((_, list) in deleteIndex) {
            if (list.size > 1) list.sortByDescending { it.frequency }
        }
        bucketsDirty = false
    }

    private fun addDictionaryWordInternal(word: String, freq: Long, indexDeletes: Boolean = true) {
        val lower = word.lowercase()
        val existing = entriesByLower[lower]
        if (existing != null && existing.frequency >= freq) return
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
        bucketsDirty = true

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
            words.forEach { w ->
                val clean = w.trim()
                if (clean.isNotEmpty()) {
                    personalWords.add(clean)
                    addDictionaryWordInternal(clean, PERSONAL_WORD_FREQ, indexDeletes = true)
                }
            }
            if (bucketsDirty) sortAllBucketsLocked()
        }
    }

    fun updateBlacklist(words: Collection<String>) {
        synchronized(this) {
            blacklist.clear()
            words.forEach { w ->
                val clean = w.trim().lowercase()
                if (clean.isNotEmpty()) blacklist.add(clean)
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
        val bucket = synchronized(this) { prefixBuckets[bucketKey] } ?: return false
        return synchronized(this) {
            val scanLimit = min(bucket.size, 600)
            for (i in 0 until scanLimit) {
                val e = bucket[i]
                if (e.lower.startsWith(lower) && e.lower !in blacklist) return@synchronized true
            }
            false
        }
    }

    fun candidatesForStartEnd(startChars: Set<Char>, endChars: Set<Char>): List<WordEntry> {
        synchronized(this) {
            val out = ArrayList<WordEntry>(256)
            for (s in startChars) {
                for (e in endChars) {
                    val bucket = startEndBuckets[startEndKey(s, e)] ?: continue
                    for (entry in bucket) {
                        if (entry.lower !in blacklist) out.add(entry)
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

        // 1. Direct contraction & unambiguous typo shortcut ("dont" -> "don't", "im" -> "I'm", "teh" -> "the")
        val directShortcut = resolveDirectShortcut(lower, prevLower)
        if (directShortcut != null && directShortcut.lowercase() !in blacklist) {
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

        // 2. Check exact match in dictionary / personal words
        val exactEntry = synchronized(this) {
            if (bucketsDirty) sortAllBucketsLocked()
            entriesByLower[lower]
        }
        val isKnownExact = exactEntry != null && lower !in blacklist
        val exactFreq = exactEntry?.frequency ?: 0L
        val exactBigramCount = if (prevLower != null) bigramCountFor(prevLower, lower) else 0L
        val exactContextBoost = contextBoostFor(lower, prevLower)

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
        val hasPersonalPrefix = prefixMatches.any { it.word in personalWords }

        // Check whether a rare exact word should be overridden by a much more common adjacent typo
        val overridesRareWord = isKnownExact && !isCommonExact &&
            bestFuzzy != null &&
            bestFuzzy.distance <= 1.05 &&
            bestFuzzy.entry.frequency >= (exactFreq * 25L).coerceAtLeast(40_000L)

        // Check whether a real exact word should be overridden by overwhelming bigram context + tight spatial hit
        val overridesRealWordByContext = isCommonExact &&
            prevLower != null &&
            exactBigramCount == 0L &&
            exactContextBoost == 0.0 &&
            bestFuzzy != null &&
            bestFuzzy.distance <= 0.68 &&
            bigramCountFor(prevLower, bestFuzzy.entry.lower) >= REAL_WORD_CONTEXT_OVERRIDE_MIN_BIGRAM &&
            bestFuzzy.entry.frequency >= exactFreq / 2

        val unknownAutoDistLimit = when {
            bestFuzzy == null -> 0.0
            lower.length <= 2 -> if (bestFuzzy.contextBoost >= 2.2) 1.50 else 0.72
            lower.length <= 4 -> if (bestFuzzy.contextBoost >= 1.8) 1.50 else 1.25
            else -> 1.75
        }

        val shouldAutoCorrect = autoCorrectEnabled &&
            !hasPersonalPrefix &&
            bestFuzzy != null &&
            (
                (!isKnownExact && bestFuzzy.distance <= unknownAutoDistLimit) ||
                    overridesRareWord ||
                    overridesRealWordByContext
                )

        val autoCorrectWord = when {
            lower == "i" && autoCorrectEnabled -> "I"
            shouldAutoCorrect -> bestFuzzy.entry.word
            autoCorrectEnabled && split != null && split.strong -> "${split.first.word} ${split.second.word}"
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
            val splitText = "${split.first.word} ${split.second.word}"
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
        if (personalWords.any { it.equals(prevLower, ignoreCase = true) }) return null

        val existingPairCount = bigramCountFor(prevLower, curLower)
        // If the pair is already well-attested in English ("taking care", "went to"), don't touch it
        if (existingPairCount >= 5_000_000L) return null

        val ppLower = prevPrevWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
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

    private fun resolveDirectShortcut(lower: String, prevLower: String?): String? {
        CONTRACTION_MAP[lower]?.let { return it }
        COMMON_TYPO_SHORTCUTS[lower]?.let { return it }
        if (lower == "id" && prevLower !in ID_NOUN_PREDECESSORS) return "I'd"
        if (lower == "ill" && prevLower !in ILL_ADJECTIVE_PREDECESSORS) return "I'll"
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

    private data class SplitCorrection(val first: WordEntry, val second: WordEntry, val strong: Boolean)

    /** Split a run-together typing ("inthe") into the best two dictionary words ("in the"). */
    private fun findSplitCorrection(lower: String): SplitCorrection? {
        var best: SplitCorrection? = null
        var bestScore = 0.0
        synchronized(this) {
            for (i in 1 until lower.length) {
                val leftStr = lower.substring(0, i)
                val rightStr = lower.substring(i)
                // Only allow 1-letter left/right halves for "i" or "a" ("iam" -> "I am", "alot" -> "a lot")
                if (leftStr.length == 1 && leftStr != "i" && leftStr != "a") continue
                if (rightStr.length == 1 && rightStr != "i" && rightStr != "a") continue
                val a = entriesByLower[leftStr] ?: continue
                val b = entriesByLower[rightStr] ?: continue
                if (a.lower in blacklist || b.lower in blacklist) continue
                val bgBoost = contextBoostFor(b.lower, a.lower)
                val score = a.logFreq + b.logFreq + bgBoost * 1.6
                if (score > bestScore) {
                    bestScore = score
                    val strong = (a.frequency >= SPLIT_STRONG_MIN_FREQ && b.frequency >= SPLIT_STRONG_MIN_FREQ) ||
                        bigramCountFor(a.lower, b.lower) >= 5_000_000L
                    best = SplitCorrection(a, b, strong)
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

        // Step C: Bounded high-frequency length-bucket fallback for 2-edit typos ("lana" -> "llama",
        // "definitly" -> "definitely", short 2-3 char typos). Tiny cap keeps total latency < 0.5 ms!
        if (!symSpellOnly) {
            val extraCap = when {
                len <= 3 -> 280
                len <= 5 -> 450
                else -> 320
            }
            synchronized(this) {
                for (l in (len - 1).coerceAtLeast(1)..(len + 1)) {
                    val b = lengthBuckets[l] ?: continue
                    val cap = min(b.size, extraCap)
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
        val rows = ensureScratch(n + 1)
        var prev2 = rows[0]
        var prev1 = rows[1]
        var cur = rows[2]

        for (j in 0..n) prev1[j] = j * 0.92

        for (i in 1..m) {
            cur[0] = i * 0.92
            var rowMin = Double.MAX_VALUE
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
                if (best < rowMin) rowMin = best
            }
            if (rowMin > cutoff) return cutoff + 1.0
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
            var rowMin = Double.MAX_VALUE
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
                if (best < rowMin) rowMin = best
            }
            if (rowMin > cutoff) return cutoff + 1.0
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
        private const val RARE_WORD_THRESHOLD = 4_000L
        private const val SYMSPELL_INDEX_CAP = 20_000
        private const val DELETE_BUCKET_CAP = 24
        private const val LEARNED_CONTEXT_BOOST = 3.2
        private const val DEFAULT_CONTEXT_BOOST = 1.6
        private const val SPLIT_STRONG_MIN_FREQ = 250_000L
        private const val REAL_WORD_CONTEXT_OVERRIDE_MIN_BIGRAM = 2_500_000L
        private const val RETROACTIVE_MIN_BIGRAM = 2_500_000L
        private const val RETROACTIVE_RATIO = 40L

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

        /** Static helper retained for tests calling PredictionEngine.spatialDamerauLevenshtein directly. */
        fun spatialDamerauLevenshtein(a: String, b: String, cutoff: Double = 3.0): Double {
            val m = a.length
            val n = b.length
            if (abs(m - n) > cutoff + 0.5) return cutoff + 1.0
            var prev2 = DoubleArray(n + 1)
            var prev1 = DoubleArray(n + 1) { j -> j.toDouble() }
            var cur = DoubleArray(n + 1)
            for (i in 1..m) {
                cur[0] = i.toDouble()
                var rowMin = Double.MAX_VALUE
                for (j in 1..n) {
                    val ca = a[i - 1]
                    val cb = b[j - 1]
                    val subCost = qwertySubCost(ca, cb)
                    val insCost = if (j > 1 && b[j - 1] == b[j - 2]) 0.58 else 1.0
                    val delCost = if (i > 1 && a[i - 1] == a[i - 2]) 0.58 else 1.0
                    var best = min(min(prev1[j] + delCost, cur[j - 1] + insCost), prev1[j - 1] + subCost)
                    if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                        best = min(best, prev2[j - 2] + 0.52)
                    }
                    cur[j] = best
                    if (best < rowMin) rowMin = best
                }
                if (rowMin > cutoff) return cutoff + 1.0
                val tmp = prev2
                prev2 = prev1
                prev1 = cur
                cur = tmp
            }
            return prev1[n]
        }

        private val ID_NOUN_PREDECESSORS = setOf(
            "my", "your", "his", "her", "their", "our", "an", "the", "this", "that",
            "photo", "user", "app", "apple", "face", "touch", "student", "state",
            "valid", "fake", "caller", "order", "session", "client", "device", "tax",
        )

        private val ILL_ADJECTIVE_PREDECESSORS = setOf(
            "feel", "feeling", "felt", "very", "so", "too", "mentally", "terminally",
            "chronically", "seriously", "critically", "severely", "became", "become",
            "get", "getting", "got", "is", "was", "are", "were", "been", "look",
            "looks", "looked", "seem", "seems", "seemed", "sick", "fall", "fell", "fallen",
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
