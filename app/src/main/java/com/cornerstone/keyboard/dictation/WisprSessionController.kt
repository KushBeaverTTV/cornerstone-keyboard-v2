package com.cornerstone.keyboard.dictation

enum class WisprStartDecision {
    START,
    ALREADY_ACTIVE,
    DEBOUNCED,
}

/** Pure session gate for the external Wispr Flow ownership boundary. */
class WisprSessionController(
    private val debounceMs: Long = 750L,
) {
    private var lastTriggerAtMs: Long? = null

    var isActive: Boolean = false
        private set
    var generation: Long = 0L
        private set

    fun tryStart(nowMs: Long): WisprStartDecision {
        if (isActive) return WisprStartDecision.ALREADY_ACTIVE
        val last = lastTriggerAtMs
        if (last != null && nowMs >= last && nowMs - last < debounceMs) {
            return WisprStartDecision.DEBOUNCED
        }
        lastTriggerAtMs = nowMs
        isActive = true
        generation++
        return WisprStartDecision.START
    }

    fun onTriggerFailed() {
        if (isActive) generation++
        isActive = false
    }

    fun cancel() {
        if (isActive) generation++
        isActive = false
        lastTriggerAtMs = null
    }
}
