package com.vyom.agent.core

data class ConversationTurn(
    val role: String, // "user" or "model"
    val text: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Shared rolling multi-turn conversation memory across MainActivity, Floating Bubble,
 * and Wake-Word Service. Keeps strict alternating user/model turns for Gemini API
 * and expires stale context older than 45 minutes so old chats don't confuse new commands.
 */
object VyomConversationMemory {
    private const val MAX_TURNS = 16
    private const val STALE_AFTER_MS = 45 * 60_000L

    private val turns = mutableListOf<ConversationTurn>()

    @Synchronized
    fun recordExchange(userText: String, modelReply: String, nowMs: Long = System.currentTimeMillis()) {
        pruneStale(nowMs)
        val u = userText.trim()
        val m = modelReply.trim()
        if (u.isBlank() || m.isBlank()) return

        appendTurn("user", u, nowMs)
        appendTurn("model", m, nowMs)
        trimToLimit()
    }

    @Synchronized
    fun snapshot(nowMs: Long = System.currentTimeMillis()): List<ConversationTurn> {
        pruneStale(nowMs)
        return turns.toList()
    }

    /**
     * Returns strictly alternating turns (starting with "user") including the new user prompt.
     */
    @Synchronized
    fun buildHistoryWithCurrent(userText: String, nowMs: Long = System.currentTimeMillis()): List<ConversationTurn> {
        pruneStale(nowMs)
        val merged = mutableListOf<ConversationTurn>()
        for (t in turns) {
            if (merged.isEmpty() && t.role != "user") continue
            if (merged.isNotEmpty() && merged.last().role == t.role) {
                val prev = merged.removeAt(merged.lastIndex)
                merged.add(prev.copy(text = "${prev.text}\n${t.text}"))
            } else {
                merged.add(t)
            }
        }
        val current = userText.trim()
        if (current.isNotEmpty()) {
            if (merged.isNotEmpty() && merged.last().role == "user") {
                val prev = merged.removeAt(merged.lastIndex)
                merged.add(prev.copy(text = "${prev.text}\n$current", timestampMs = nowMs))
            } else {
                merged.add(ConversationTurn("user", current, nowMs))
            }
        }
        return merged
    }

    @Synchronized
    fun clear() {
        turns.clear()
    }

    @Synchronized
    fun size(): Int = turns.size

    private fun appendTurn(role: String, text: String, nowMs: Long) {
        if (turns.isNotEmpty() && turns.last().role == role) {
            val prev = turns.removeAt(turns.lastIndex)
            turns.add(prev.copy(text = "${prev.text}\n$text", timestampMs = nowMs))
        } else {
            turns.add(ConversationTurn(role, text, nowMs))
        }
    }

    private fun pruneStale(nowMs: Long) {
        val last = turns.lastOrNull() ?: return
        if (nowMs - last.timestampMs > STALE_AFTER_MS) {
            turns.clear()
        }
    }

    private fun trimToLimit() {
        while (turns.size > MAX_TURNS) {
            turns.removeAt(0)
        }
        while (turns.isNotEmpty() && turns.first().role != "user") {
            turns.removeAt(0)
        }
    }
}
