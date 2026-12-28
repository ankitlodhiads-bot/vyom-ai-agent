package com.vyom.agent.core

import com.vyom.agent.model.DetectedLanguage
import com.vyom.agent.model.LanguageMode

object LanguageDetector {
    private val devanagariRegex = Regex("[\u0900-\u097F]")

    private val hinglishCues = setOf(
        "kholo", "khol", "band", "karo", "kar", "kardo", "bulao", "lagao", "laga",
        "dikhao", "dikha", "badhao", "badha", "kam", "ghatao", "mera", "meri", "mere",
        "mujhe", "humko", "aaj", "kal", "parso", "subah", "dopahar", "shaam", "raat",
        "niche", "neeche", "upar", "piche", "peeche", "waapas", "wapas", "ghar", "batti",
        "awaz", "awaaz", "roshni", "chalu", "chalo", "rakh", "jodo", "jod", "hatao",
        "dhundo", "jaao", "jao", "rasta", "raasta", "bhejo", "bhej", "batao", "bata",
        "kya", "kaise", "hai", "hain", "hoon", "hu", "baje", "baji", "mein", "me", "ko",
        "ka", "ki", "ke", "se", "aur", "yaar", "bhai", "dost", "mummy", "papa", "didi",
        "maa", "bare", "liye", "wala", "wali", "kitna", "kitni", "abhi", "jaldi",
        "shuru", "khatam", "pura", "poora", "nahi", "nhi", "haan", "ha", "theek", "sahi"
    )

    fun detect(text: String, preferred: LanguageMode = LanguageMode.AUTO): DetectedLanguage {
        return when (preferred) {
            LanguageMode.ENGLISH -> DetectedLanguage.ENGLISH
            LanguageMode.HINDI -> DetectedLanguage.HINDI
            LanguageMode.HINGLISH -> DetectedLanguage.HINGLISH
            LanguageMode.AUTO -> {
                if (devanagariRegex.containsMatchIn(text)) {
                    DetectedLanguage.HINDI
                } else {
                    val tokens = text.lowercase().split(Regex("[^a-z]+")).filter { it.isNotBlank() }
                    val cueCount = tokens.count { it in hinglishCues }
                    if (cueCount >= 1) DetectedLanguage.HINGLISH else DetectedLanguage.ENGLISH
                }
            }
        }
    }

    fun pick(
        lang: DetectedLanguage,
        en: String,
        hi: String,
        hinglish: String
    ): String = when (lang) {
        DetectedLanguage.ENGLISH -> en
        DetectedLanguage.HINDI -> hi
        DetectedLanguage.HINGLISH -> hinglish
    }
}
