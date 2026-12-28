package com.vyom.agent.service

data class WakeMatchResult(
    val matched: Boolean,
    val wakePhrase: String? = null,
    val trailingCommand: String? = null
)

object WakeWordMatcher {
    const val DEFAULT_WAKE_WORDS = "hey vyom, ok vyom, suno vyom, vyom, व्योम, सुनो व्योम"

    fun parseWakeWords(csv: String): List<String> {
        return csv.split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .sortedByDescending { it.length }
            .distinct()
    }

    fun match(transcript: String, wakeWordsCsv: String = DEFAULT_WAKE_WORDS): WakeMatchResult {
        val text = transcript.trim()
        if (text.isEmpty()) return WakeMatchResult(false)
        val lower = text.lowercase()
        val phrases = parseWakeWords(wakeWordsCsv).ifEmpty { parseWakeWords(DEFAULT_WAKE_WORDS) }

        for (phrase in phrases) {
            val idx = lower.indexOf(phrase)
            if (idx >= 0) {
                val afterIdx = idx + phrase.length
                val trailing = text.substring(afterIdx)
                    .trimStart(',', ':', '.', '!', '।', ' ', '-')
                    .trim()
                return WakeMatchResult(
                    matched = true,
                    wakePhrase = phrase,
                    trailingCommand = trailing.ifBlank { null }
                )
            }
        }
        return WakeMatchResult(false)
    }
}
