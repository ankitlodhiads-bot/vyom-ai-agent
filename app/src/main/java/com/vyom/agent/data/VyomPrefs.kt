package com.vyom.agent.data

import android.content.Context
import com.vyom.agent.model.LanguageMode

class VyomPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("vyom_prefs", Context.MODE_PRIVATE)

    var geminiApiKey: String
        get() = prefs.getString("gemini_api_key", "") ?: ""
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var geminiModel: String
        get() = prefs.getString("gemini_model", com.vyom.agent.ai.GeminiBrain.DEFAULT_MODEL)
            ?: com.vyom.agent.ai.GeminiBrain.DEFAULT_MODEL
        set(value) = prefs.edit().putString(
            "gemini_model",
            value.trim().ifEmpty { com.vyom.agent.ai.GeminiBrain.DEFAULT_MODEL }
        ).apply()

    var languageMode: LanguageMode
        get() {
            val saved = prefs.getString("language_mode", LanguageMode.AUTO.name)
            return runCatching { LanguageMode.valueOf(saved ?: "AUTO") }.getOrDefault(LanguageMode.AUTO)
        }
        set(value) = prefs.edit().putString("language_mode", value.name).apply()

    var speakReplies: Boolean
        get() = prefs.getBoolean("speak_replies", true)
        set(value) = prefs.edit().putBoolean("speak_replies", value).apply()

    var confirmBeforeCall: Boolean
        get() = prefs.getBoolean("confirm_before_call", false)
        set(value) = prefs.edit().putBoolean("confirm_before_call", value).apply()

    // Wake-word settings
    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean("wake_word_enabled", false)
        set(value) = prefs.edit().putBoolean("wake_word_enabled", value).apply()

    var wakeWordsCsv: String
        get() = prefs.getString("wake_words_csv", com.vyom.agent.service.WakeWordMatcher.DEFAULT_WAKE_WORDS)
            ?: com.vyom.agent.service.WakeWordMatcher.DEFAULT_WAKE_WORDS
        set(value) = prefs.edit().putString(
            "wake_words_csv",
            value.trim().ifEmpty { com.vyom.agent.service.WakeWordMatcher.DEFAULT_WAKE_WORDS }
        ).apply()

    // Cloud Sync settings
    var cloudSyncUrl: String
        get() = prefs.getString("cloud_sync_url", "") ?: ""
        set(value) = prefs.edit().putString("cloud_sync_url", value.trim()).apply()

    var cloudAuthToken: String
        get() = prefs.getString("cloud_auth_token", "") ?: ""
        set(value) = prefs.edit().putString("cloud_auth_token", value.trim()).apply()

    var autoSyncEnabled: Boolean
        get() = prefs.getBoolean("auto_sync_enabled", false)
        set(value) = prefs.edit().putBoolean("auto_sync_enabled", value).apply()

    var lastSyncTimestamp: Long
        get() = prefs.getLong("last_sync_ts", 0L)
        set(value) = prefs.edit().putLong("last_sync_ts", value).apply()

    // Floating side bubble overlay (defaults ON once user grants Display over other apps)
    var floatingBubbleEnabled: Boolean
        get() = prefs.getBoolean("floating_bubble_enabled", true)
        set(value) = prefs.edit().putBoolean("floating_bubble_enabled", value).apply()

    // Optional default city for weather (leave blank to auto-detect via IP location)
    var defaultCity: String
        get() = prefs.getString("default_city", "") ?: ""
        set(value) = prefs.edit().putString("default_city", value.trim()).apply()

    // Active AI Persona / Mode on Home screen
    var selectedPersona: com.vyom.agent.model.VyomPersona
        get() {
            val saved = prefs.getString("selected_persona", com.vyom.agent.model.VyomPersona.VYOM.name)
            return runCatching { com.vyom.agent.model.VyomPersona.valueOf(saved ?: "VYOM") }
                .getOrDefault(com.vyom.agent.model.VyomPersona.VYOM)
        }
        set(value) = prefs.edit().putString("selected_persona", value.name).apply()

    // Continuous hands-free Live Conversation mode (auto re-opens mic after Vyom speaks)
    var liveAutoListen: Boolean
        get() = prefs.getBoolean("live_auto_listen", true)
        set(value) = prefs.edit().putBoolean("live_auto_listen", value).apply()

    // Duplicate alarm guard (tracks "HH:mm" alarms already handed to Android Clock)
    fun hasScheduledAlarm(hour: Int, minute: Int): Boolean {
        val key = String.format("%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        val set = prefs.getStringSet("scheduled_alarms", emptySet()) ?: emptySet()
        return key in set
    }

    fun recordScheduledAlarm(hour: Int, minute: Int) {
        val key = String.format("%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        val updated = (prefs.getStringSet("scheduled_alarms", emptySet()) ?: emptySet()).toMutableSet()
        updated.add(key)
        prefs.edit().putStringSet("scheduled_alarms", updated).apply()
    }

    fun clearScheduledAlarm(hour: Int, minute: Int) {
        val key = String.format("%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        val updated = (prefs.getStringSet("scheduled_alarms", emptySet()) ?: emptySet()).toMutableSet()
        updated.remove(key)
        prefs.edit().putStringSet("scheduled_alarms", updated).apply()
    }
}
