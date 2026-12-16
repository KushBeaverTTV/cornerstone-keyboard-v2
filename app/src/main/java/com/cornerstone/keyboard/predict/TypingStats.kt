package com.cornerstone.keyboard.predict

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Local-only typing health counters (never leaves the device, cleared by incognito).
 * This is the measurement layer behind "greatest keyboard ever": accept rates tell
 * us whether correction changes actually helped instead of guessing.
 *
 * Pure Kotlin, no Android deps: 100% unit-testable.
 */
class TypingStats {

    @Serializable
    data class Snapshot(
        val autoCorrectApplied: Long = 0,
        val autoCorrectReverted: Long = 0,
        val swipeWordsCommitted: Long = 0,
        val suggestionsPicked: Long = 0,
        val tapsRecorded: Long = 0,
        val suggestRuns: Long = 0,
        val suggestTotalNanos: Long = 0,
        val suggestMaxNanos: Long = 0,
        val lmVerdicts: Long = 0,
        val lmVetoes: Long = 0,
        val lmRuns: Long = 0,
        val lmTotalNanos: Long = 0,
        val lmMaxNanos: Long = 0,
    )

    private var snapshot = Snapshot()

    fun recordAutoCorrect(applied: Boolean) = synchronized(this) {
        snapshot = if (applied) {
            snapshot.copy(autoCorrectApplied = snapshot.autoCorrectApplied + 1)
        } else {
            snapshot.copy(autoCorrectReverted = snapshot.autoCorrectReverted + 1)
        }
    }

    fun recordSwipeCommit() = synchronized(this) {
        snapshot = snapshot.copy(swipeWordsCommitted = snapshot.swipeWordsCommitted + 1)
    }

    fun recordSuggestionPick() = synchronized(this) {
        snapshot = snapshot.copy(suggestionsPicked = snapshot.suggestionsPicked + 1)
    }

    fun recordTap() = synchronized(this) {
        snapshot = snapshot.copy(tapsRecorded = snapshot.tapsRecorded + 1)
    }

    fun recordSuggestLatency(nanos: Long) = synchronized(this) {
        snapshot = snapshot.copy(
            suggestRuns = snapshot.suggestRuns + 1,
            suggestTotalNanos = snapshot.suggestTotalNanos + nanos,
            suggestMaxNanos = maxOf(snapshot.suggestMaxNanos, nanos),
        )
    }

    fun recordLmRun(nanos: Long) = synchronized(this) {
        snapshot = snapshot.copy(
            lmRuns = snapshot.lmRuns + 1,
            lmTotalNanos = snapshot.lmTotalNanos + nanos,
            lmMaxNanos = maxOf(snapshot.lmMaxNanos, nanos),
        )
    }

    fun recordLmVerdict(veto: Boolean) = synchronized(this) {
        snapshot = snapshot.copy(
            lmVerdicts = snapshot.lmVerdicts + 1,
            lmVetoes = snapshot.lmVetoes + if (veto) 1 else 0,
        )
    }

    fun avgLmMs(): Double {
        val s = get()
        return if (s.lmRuns == 0L) 0.0 else s.lmTotalNanos.toDouble() / s.lmRuns / 1_000_000.0
    }

    fun get(): Snapshot = synchronized(this) { snapshot }

    fun autoCorrectKeepRate(): Double {
        val s = get()
        val total = s.autoCorrectApplied + s.autoCorrectReverted
        return if (total == 0L) 1.0 else s.autoCorrectApplied.toDouble() / total
    }

    fun avgSuggestMs(): Double {
        val s = get()
        return if (s.suggestRuns == 0L) 0.0 else s.suggestTotalNanos.toDouble() / s.suggestRuns / 1_000_000.0
    }

    fun serialize(): String = json.encodeToString(get())

    fun restore(raw: String) {
        val parsed: Snapshot = try {
            json.decodeFromString(raw)
        } catch (_: Throwable) {
            return
        }
        synchronized(this) { snapshot = parsed }
    }

    fun reset() = synchronized(this) { snapshot = Snapshot() }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
    }
}
