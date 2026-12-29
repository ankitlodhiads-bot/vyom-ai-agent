package com.vyom.agent.service

data class WakeMatchResult(
    val matched: Boolean,
    val wakePhrase: String? = null,
    val trailingCommand: String? = null
)

object WakeWordMatcher {
    const val DEFAULT_WAKE_WORDS = "hey vyom, ok vyom, suno vyom, vyom, व्योम, सुनो व्योम"

    // Common phonetic transcriptions produced by Google Speech-to-Text (en-IN & hi-IN) for "Vyom"
    private val VYOM_PHONETICS = listOf(
        "vyom", "viom", "byom", "veom", "vyoom", "vym", "biyon", "bium", "wiyom",
        "vyon", "vion", "beyom", "viyam", "vyam", "vyoam", "biyam", "byam",
        "व्योम", "ब्योम", "विओम", "वियोम", "वीओम", "बियोम", "विऔम", "व्यौम",
        "ब्यौम", "विअम", "वयोम", "बयोम", "वायोम"
    )

    private val WAKE_PREFIXES = listOf(
        "hey", "hi", "he", "hello", "ok", "okay", "suno", "are", "oy", "oye",
        "हे", "हाय", "हेलो", "ओके", "सुनो", "अरे", "ओय"
    )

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
        val customPhrases = parseWakeWords(wakeWordsCsv)
        val usesDefaultVyom = customPhrases.isEmpty() || customPhrases.any { it.contains("vyom") || it.contains("व्योम") }

        // 1. Check explicit configured phrases first (longest first)
        val ordered = customPhrases.ifEmpty { parseWakeWords(DEFAULT_WAKE_WORDS) }
        for (phrase in ordered) {
            extractMatch(text, lower, phrase)?.let { return it }
        }

        // 2. Check phonetic variations of "Vyom" (only when default Vyom wake word is active)
        if (usesDefaultVyom) {
            // Prefix + phonetic variant (e.g. "hey byom", "ओके वियोम", "suno viom", "hey om")
            val allPhoneticsWithShort = VYOM_PHONETICS + listOf("om", "yom", "ओम")
            for (prefix in WAKE_PREFIXES) {
                for (v in allPhoneticsWithShort) {
                    val combo = "$prefix $v"
                    extractMatch(text, lower, combo)?.let { return it }
                }
            }
            // Bare phonetic variant (word-bounded for ASCII so words like "axiom" don't false-trigger!)
            for (v in VYOM_PHONETICS) {
                if (v.all { it.code < 128 }) {
                    val m = Regex("\\b${Regex.escape(v)}\\b", RegexOption.IGNORE_CASE).find(text)
                    if (m != null) {
                        val trailing = cleanTrailing(text.substring(m.range.last + 1))
                        return WakeMatchResult(true, v, trailing)
                    }
                } else {
                    extractMatch(text, lower, v)?.let { return it }
                }
            }
        }

        return WakeMatchResult(false)
    }

    private fun extractMatch(original: String, lower: String, phrase: String): WakeMatchResult? {
        val idx = lower.indexOf(phrase)
        if (idx < 0) return null
        val afterIdx = idx + phrase.length
        val trailing = cleanTrailing(original.substring(afterIdx))
        return WakeMatchResult(matched = true, wakePhrase = phrase, trailingCommand = trailing)
    }

    private fun cleanTrailing(raw: String): String? {
        return raw.trimStart(',', ':', '.', '!', '।', ' ', '-', '?')
            .trim()
            .ifBlank { null }
    }
}
