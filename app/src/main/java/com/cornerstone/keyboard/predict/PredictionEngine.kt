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

/**
 * Clean-room predictive text, spatial autocorrect, bigram next-word prediction,
 * personal dictionary, user learning, and word blacklist engine.
 */
class PredictionEngine {

    private val entriesByLower = HashMap<String, WordEntry>(32768)
    private val prefixBuckets = HashMap<String, MutableList<WordEntry>>(1024)
    private val lengthBuckets = HashMap<Int, MutableList<WordEntry>>(32)
    private val startEndBuckets = HashMap<Int, MutableList<WordEntry>>(1024)

    private val personalWords = LinkedHashSet<String>()
    private val blacklist = HashSet<String>()
    private val learnedUnigrams = HashMap<String, Int>()
    private val learnedBigrams = HashMap<String, MutableMap<String, Int>>()
    private var lengthBucketsDirty = false

    /** Keep the per-length scan capped at the most frequent words; keeps fuzzy latency flat. */
    private fun sortLengthBucketsLocked() {
        for ((_, list) in lengthBuckets) {
            list.sortByDescending { it.frequency }
        }
        lengthBucketsDirty = false
    }

    @Volatile
    var isLoaded: Boolean = false
        private set

    fun loadFromAssets(context: Context, assetPath: String = "dict/en_freq.tsv") {
        if (isLoaded) return
        val lines = try {
            context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        } catch (_: Throwable) {
            emptyList()
        }
        loadFromLines(lines)
    }

    fun loadFromLines(lines: List<String>) {
        synchronized(this) {
            entriesByLower.clear()
            prefixBuckets.clear()
            lengthBuckets.clear()
            startEndBuckets.clear()

            for (raw in lines) {
                val tab = raw.indexOf('\t')
                if (tab <= 0) continue
                val word = raw.substring(0, tab).trim()
                val freq = raw.substring(tab + 1).trim().toLongOrNull() ?: continue
                if (word.isEmpty()) continue
                addDictionaryWordInternal(word, freq)
            }
            sortLengthBucketsLocked()
            isLoaded = true
        }
    }

    private fun addDictionaryWordInternal(word: String, freq: Long) {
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
        lengthBucketsDirty = true

        val alphaOnly = lower.filter { it in 'a'..'z' }
        if (alphaOnly.length >= 2) {
            val key = startEndKey(alphaOnly.first(), alphaOnly.last())
            startEndBuckets.getOrPut(key) { mutableListOf() }.add(entry)
        }
    }

    fun updatePersonalDictionary(words: Collection<String>) {
        synchronized(this) {
            personalWords.clear()
            words.forEach { w ->
                val clean = w.trim()
                if (clean.isNotEmpty()) {
                    personalWords.add(clean)
                    addDictionaryWordInternal(clean, PERSONAL_WORD_FREQ)
                }
            }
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
                addDictionaryWordInternal(clean, LEARNED_WORD_FREQ)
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
            bucket.any { it.lower.startsWith(lower) && it.lower !in blacklist }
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
    ): SuggestionResult {
        if (composingWord.isEmpty()) {
            val nextWords = predictNextWords(previousWord, maxSuggestions)
            return SuggestionResult(items = nextWords.map { SuggestionItem(it) }, autoCorrectWord = null)
        }

        val lower = composingWord.lowercase()

        // 1. Direct contraction shortcut ("dont" -> "don't", "im" -> "I'm")
        val contraction = CONTRACTION_MAP[lower]
        if (contraction != null && contraction.lowercase() !in blacklist) {
            val extras = findPrefixMatches(lower, limit = maxSuggestions + 2)
                .map { it.word }
                .filterNot { it.equals(contraction, ignoreCase = true) || it.equals(composingWord, ignoreCase = true) }
            val items = buildList {
                add(SuggestionItem(contraction, isAutoCorrect = autoCorrectEnabled))
                add(SuggestionItem(composingWord, isExactTyped = true))
                extras.take((maxSuggestions - size).coerceAtLeast(0)).forEach { add(SuggestionItem(it)) }
            }
            return SuggestionResult(
                items = items.take(maxSuggestions),
                autoCorrectWord = if (autoCorrectEnabled) contraction else null,
            )
        }

        // 2. Check if exact word exists in dictionary or personal words
        val exactEntry = synchronized(this) { entriesByLower[lower] }
        val isKnownExact = exactEntry != null && lower !in blacklist

        // 3. Prefix completions (boosted by the previous word's bigram context)
        val prefixMatches = findPrefixMatches(lower, limit = 8, prev = previousWord)

        // 4. Spatial fuzzy correction (when word isn't already a common exact match)
        val exactFreq = exactEntry?.frequency ?: 0L
        val isCommonExact = isKnownExact && exactFreq >= RARE_WORD_THRESHOLD
        val fuzzyMatches = if (lower.length >= 2 && !isCommonExact) {
            findFuzzyMatches(lower, maxEditDist = if (lower.length <= 4) 1.6 else 2.2, limit = 6, prev = previousWord)
        } else {
            emptyList()
        }

        // 5. Split-word repair ("inthe" -> "in the") when the typed string is a run-together
        val split = if (!isKnownExact && lower.length >= 4) findSplitCorrection(lower) else null

        val bestFuzzy = fuzzyMatches.firstOrNull()
        val hasPersonalPrefix = prefixMatches.any { it.word in personalWords }
        val overridesRareWord = isKnownExact && !isCommonExact &&
            bestFuzzy != null &&
            bestFuzzy.distance <= 1.05 &&
            bestFuzzy.entry.frequency >= (exactFreq * 40L).coerceAtLeast(50_000L)
        val shouldAutoCorrect = autoCorrectEnabled &&
            !hasPersonalPrefix &&
            bestFuzzy != null &&
            (
                (!isKnownExact && bestFuzzy.distance <= (if (lower.length <= 4) 1.15 else 1.65)) ||
                    overridesRareWord
                )

        val autoCorrectWord = when {
            lower == "i" && autoCorrectEnabled -> "I"
            shouldAutoCorrect -> bestFuzzy.entry.word
            autoCorrectEnabled && split != null && split.strong -> "${split.first.word} ${split.second.word}"
            else -> null
        }

        // Build top 3 suggestion slots cleanly (center/primary slot highlighted when autocorrecting)
        val ranked = LinkedHashMap<String, SuggestionItem>()

        if (autoCorrectWord != null) {
            ranked[autoCorrectWord.lowercase()] = SuggestionItem(autoCorrectWord, isAutoCorrect = true)
        } else if (isKnownExact) {
            ranked[exactEntry.lower] = SuggestionItem(exactEntry.word, isExactTyped = true)
        } else {
            ranked[lower] = SuggestionItem(composingWord, isExactTyped = true)
        }

        // Add exact typed word as an easy escape hatch if autocorrect is proposed
        if (autoCorrectWord != null && lower !in ranked) {
            ranked[lower] = SuggestionItem(composingWord, isExactTyped = true)
        }

        // Prioritize genuine prefix completions (e.g. personal dictionary or common completions),
        // then fill remaining slots with runner-up fuzzy corrections.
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

    private fun predictNextWords(previousWord: String?, limit: Int): List<String> {
        val prev = previousWord?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: return listOf("I", "The", "Hey").take(limit)

        val out = LinkedHashSet<String>()
        synchronized(this) {
            learnedBigrams[prev]
                ?.entries
                ?.sortedByDescending { it.value }
                ?.forEach { (word, _) ->
                    if (word.lowercase() !in blacklist) out.add(word)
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
        val bucket = synchronized(this) { prefixBuckets[bucketKey]?.toList() } ?: return emptyList()
        return bucket
            .asSequence()
            .filter { it.lower.startsWith(lowerPrefix) && it.lower !in blacklist }
            .sortedByDescending { entry ->
                val learnedBoost = (learnedUnigrams[entry.lower] ?: 0) * 1.5
                val exactBonus = if (entry.lower == lowerPrefix) 4.0 else 0.0
                val lengthPenalty = (entry.lower.length - lowerPrefix.length) * 0.35
                entry.logFreq + learnedBoost + exactBonus + contextBoostFor(entry.lower, prev) - lengthPenalty
            }
            .take(limit)
            .toList()
    }

    /** Bigram context bonus (learned first, built-in fallback) like a real language model. */
    fun contextBoostFor(lowerWord: String, prev: String?): Double {
        val p = prev?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return 0.0
        val learned = synchronized(this) {
            learnedBigrams[p]?.keys?.any { it.lowercase() == lowerWord } == true
        }
        if (learned) return LEARNED_CONTEXT_BOOST
        if (DEFAULT_BIGRAMS[p]?.contains(lowerWord) == true) return DEFAULT_CONTEXT_BOOST
        return 0.0
    }

    private data class SplitCorrection(val first: WordEntry, val second: WordEntry, val strong: Boolean)

    /** Split a run-together typing ("inthe") into the best two dictionary words ("in the"). */
    private fun findSplitCorrection(lower: String): SplitCorrection? {
        var best: SplitCorrection? = null
        var bestScore = 0.0
        for (i in 2 until lower.length - 1) {
            val a = entriesByLower[lower.substring(0, i)] ?: continue
            val b = entriesByLower[lower.substring(i)] ?: continue
            if (a.lower in blacklist || b.lower in blacklist) continue
            val score = a.logFreq + b.logFreq
            if (score > bestScore) {
                bestScore = score
                val strong = a.frequency >= SPLIT_STRONG_MIN_FREQ && b.frequency >= SPLIT_STRONG_MIN_FREQ
                best = SplitCorrection(a, b, strong)
            }
        }
        return best
    }

    private data class FuzzyCandidate(
        val entry: WordEntry,
        val distance: Double,
        val score: Double,
    )

    private fun findFuzzyMatches(lowerInput: String, maxEditDist: Double, limit: Int, prev: String? = null): List<FuzzyCandidate> {
        val len = lowerInput.length
        val candidatePool = synchronized(this) {
            if (lengthBucketsDirty) sortLengthBucketsLocked()
            val pool = ArrayList<WordEntry>(2048)
            for (l in (len - 1).coerceAtLeast(1)..(len + 1)) {
                val b = lengthBuckets[l] ?: continue
                // Buckets are frequency-sorted, so the cap keeps the most likely corrections
                val cap = min(b.size, 3200)
                for (i in 0 until cap) {
                    val e = b[i]
                    if (e.lower !in blacklist) pool.add(e)
                }
            }
            pool
        }

        val results = ArrayList<FuzzyCandidate>(32)
        for (entry in candidatePool) {
            if (entry.lower == lowerInput) continue
            // Fast first-char or second-char screen to skip obvious mismatches
            val firstMatch = entry.lower[0] == lowerInput[0] ||
                isQwertyAdjacent(entry.lower[0], lowerInput[0]) ||
                (len >= 2 && entry.lower.length >= 2 && entry.lower[0] == lowerInput[1] && entry.lower[1] == lowerInput[0])
            if (!firstMatch) continue

            val dist = spatialDamerauLevenshtein(lowerInput, entry.lower, maxEditDist)
            if (dist <= maxEditDist) {
                val learnedBoost = (learnedUnigrams[entry.lower] ?: 0) * 1.2
                // Lower distance + higher frequency + bigram context wins cleanly
                val score = entry.logFreq + learnedBoost + contextBoostFor(entry.lower, prev) - dist * 5.8
                results.add(FuzzyCandidate(entry, dist, score))
            }
        }
        return results.sortedByDescending { it.score }.take(limit)
    }

    companion object {
        private const val PERSONAL_WORD_FREQ = 35_000_000L
        private const val LEARNED_WORD_FREQ = 12_000_000L
        private const val RARE_WORD_THRESHOLD = 4_000L
        private const val LEARNED_CONTEXT_BOOST = 2.5
        private const val DEFAULT_CONTEXT_BOOST = 1.4
        private const val SPLIT_STRONG_MIN_FREQ = 300_000L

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

        fun isQwertyAdjacent(a: Char, b: Char): Boolean {
            if (a == b) return true
            val pa = QWERTY_POS[a] ?: return false
            val pb = QWERTY_POS[b] ?: return false
            return hypot((pa.first - pb.first).toDouble(), (pa.second - pb.second).toDouble()) <= 1.55
        }

        /**
         * Keyboard-geometry-aware Damerau-Levenshtein distance:
         *  - Adjacent-key substitution: 0.48
         *  - Adjacent character transposition ("teh" -> "the"): 0.55
         *  - Non-adjacent substitution / insertion / deletion: 1.0
         *
         * Three rolling rows (transposition needs row i-2) instead of a full
         * matrix: identical results, ~10x less allocation per candidate.
         */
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
                    val subCost = when {
                        ca == cb -> 0.0
                        isQwertyAdjacent(ca, cb) -> 0.48
                        else -> 1.0
                    }
                    val insCost = if (j > 1 && b[j - 1] == b[j - 2]) 0.62 else 1.0
                    val delCost = if (i > 1 && a[i - 1] == a[i - 2]) 0.62 else 1.0
                    var best = min(
                        min(prev1[j] + delCost, cur[j - 1] + insCost),
                        prev1[j - 1] + subCost,
                    )
                    if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                        best = min(best, prev2[j - 2] + 0.55)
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

        private val CONTRACTION_MAP: Map<String, String> = mapOf(
            "im" to "I'm",
            "ive" to "I've",
            "id" to "I'd",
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
            "thats" to "that's",
            "youre" to "you're",
            "youve" to "you've",
            "youll" to "you'll",
            "youd" to "you'd",
            "theyre" to "they're",
            "theyve" to "they've",
            "theyll" to "they'll",
            "weve" to "we've",
            "hes" to "he's",
            "shes" to "she's",
            "theres" to "there's",
            "heres" to "here's",
            "whats" to "what's",
            "whos" to "who's",
            "wheres" to "where's",
            "lets" to "let's",
            "aint" to "ain't",
            "yall" to "y'all",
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
