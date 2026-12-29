package com.vyom.agent.model

enum class LanguageMode(val label: String, val speechLocale: String) {
    AUTO("Auto (EN / HI / Hinglish)", "hi-IN"),
    ENGLISH("English", "en-IN"),
    HINDI("हिन्दी", "hi-IN"),
    HINGLISH("Hinglish", "en-IN")
}

enum class DetectedLanguage {
    ENGLISH,
    HINDI,
    HINGLISH
}

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

enum class SettingAction { ON, OFF, TOGGLE, SET, INCREASE, DECREASE, OPEN_PANEL }

enum class SettingType {
    WIFI,
    BLUETOOTH,
    MOBILE_DATA,
    HOTSPOT,
    AIRPLANE_MODE,
    LOCATION,
    FLASHLIGHT,
    BRIGHTNESS,
    AUTO_BRIGHTNESS,
    VOLUME_MEDIA,
    VOLUME_RING,
    VOLUME_ALARM,
    VOLUME_CALL,
    MUTE,
    VIBRATE,
    RING_NORMAL,
    DND,
    AUTO_ROTATE,
    DARK_MODE,
    BATTERY_SAVER,
    NFC,
    SCREEN_TIMEOUT,
    SOUND_SETTINGS,
    DISPLAY_SETTINGS,
    STORAGE_SETTINGS,
    BATTERY_SETTINGS,
    APPS_SETTINGS,
    SECURITY_SETTINGS,
    ACCESSIBILITY_SETTINGS,
    ALL_SETTINGS
}

sealed class AgentAction {
    data class OpenApp(val appName: String) : AgentAction()
    data object CloseApp : AgentAction()
    data object GoHome : AgentAction()
    data object GoBack : AgentAction()
    data object OpenRecents : AgentAction()
    data object OpenNotifications : AgentAction()
    data object OpenQuickSettings : AgentAction()
    data object LockScreen : AgentAction()
    data object TakeScreenshot : AgentAction()
    data class Scroll(val direction: ScrollDirection, val amount: Int = 1) : AgentAction()
    data class TapText(val targetText: String) : AgentAction()
    data class TypeText(val text: String) : AgentAction()

    data class ChangeSetting(
        val setting: SettingType,
        val action: SettingAction,
        val value: Int? = null
    ) : AgentAction()

    data class CallContact(val target: String, val speakerOn: Boolean = false) : AgentAction()
    data class SearchContact(val query: String) : AgentAction()
    data class SendSms(val target: String, val message: String) : AgentAction()

    data class AddHabit(val title: String, val reminderTime: String? = null) : AgentAction()
    data class CompleteHabit(val title: String) : AgentAction()
    data object ListHabits : AgentAction()

    data class AddTask(val title: String, val dueLabel: String? = null) : AgentAction()
    data class CompleteTask(val title: String) : AgentAction()
    data class DeleteTask(val title: String) : AgentAction()
    data object ListTasks : AgentAction()

    data class AddCalendarEvent(
        val title: String,
        val hour: Int? = null,
        val minute: Int = 0,
        val dayOffset: Int = 0,
        val durationMin: Int = 60,
        val location: String? = null
    ) : AgentAction()
    data object ListCalendarEvents : AgentAction()

    data class SetAlarm(val hour: Int, val minute: Int, val label: String? = null) : AgentAction()
    data class SetTimer(val seconds: Int, val label: String? = null) : AgentAction()

    data class OpenMap(val query: String, val navigate: Boolean = false, val nearby: Boolean = false) : AgentAction()
    data class BrowseUrl(val urlOrQuery: String, val youtube: Boolean = false) : AgentAction()
    data class Research(val query: String, val openBrowserToo: Boolean = false) : AgentAction()

    data class GetWeather(val city: String? = null, val tomorrow: Boolean = false) : AgentAction()
    data class GetNews(val topic: String? = null) : AgentAction()
    data object GetDateTime : AgentAction()
    data class Calculate(val expression: String) : AgentAction()

    data class Chat(val reply: String) : AgentAction()
    data class Unknown(val rawText: String) : AgentAction()
}

data class ParsedCommand(
    val action: AgentAction,
    val language: DetectedLanguage,
    val replyHint: String? = null,
    val engine: String = "Local"
)

data class ExecutionResult(
    val success: Boolean,
    val reply: String,
    val actionBadge: String,
    val language: DetectedLanguage,
    val engine: String,
    val needsPermissionHint: String? = null,
    val launchedExternal: Boolean = false
)

enum class VyomPersona(
    val displayName: String,
    val shortName: String,
    val tagline: String,
    val powerTitle: String,
    val powerDesc: String,
    val ttsPitch: Float,
    val ttsRate: Float,
    val ttsMaxChars: Int,
    val promptStyle: String
) {
    VYOM(
        displayName = "Vyom",
        shortName = "Vyom",
        tagline = "Warm daily AI companion",
        powerTitle = "Smart Routine",
        powerDesc = "Balanced daily assistant & context memory",
        ttsPitch = 1.00f,
        ttsRate = 1.00f,
        ttsMaxChars = 420,
        promptStyle = "Be crisp, warm, friendly, balanced, and helpful for everyday tasks."
    ),
    EXTRAORDINARY(
        displayName = "Vyom Extraordinary",
        shortName = "Extraordinary",
        tagline = "Deep reasoning & research pro",
        powerTitle = "Deep Research",
        powerDesc = "In-depth web answers & pro reasoning",
        ttsPitch = 0.96f,
        ttsRate = 0.97f,
        ttsMaxChars = 650,
        promptStyle = "Think deeply and give thorough, well-structured, insightful answers with smart suggestions and key details."
    ),
    CYBER(
        displayName = "Vyom Cyber",
        shortName = "Cyber",
        tagline = "Tech & automation power mode",
        powerTitle = "Turbo Automation",
        powerDesc = "Fast multi-task chaining & tech control",
        ttsPitch = 1.02f,
        ttsRate = 1.05f,
        ttsMaxChars = 420,
        promptStyle = "Be sharp, tech-savvy, and direct. Prefer chaining multiple phone actions when helpful and give concise actionable steps."
    ),
    SWIFT(
        displayName = "Vyom Swift",
        shortName = "Swift",
        tagline = "Ultra-fast hands-free speed",
        powerTitle = "Instant Mode",
        powerDesc = "Offline-first speed & 1-line replies",
        ttsPitch = 1.04f,
        ttsRate = 1.07f,
        ttsMaxChars = 160,
        promptStyle = "Be super quick and minimal — 1 short sentence max, zero fluff, instant hands-free clarity."
    ),
    GURU(
        displayName = "Vyom Guru",
        shortName = "Guru",
        tagline = "Calm Hindi/Hinglish mentor",
        powerTitle = "Habit Coach",
        powerDesc = "Streak insights & mindful guidance",
        ttsPitch = 0.94f,
        ttsRate = 0.95f,
        ttsMaxChars = 460,
        promptStyle = "Speak like a warm, calm, encouraging mentor focused on habits, discipline, clarity, and daily balance."
    )
}

data class HabitItem(
    val id: Long,
    val title: String,
    val streak: Int,
    val completedToday: Boolean,
    val reminderTime: String?,
    val syncKey: String = "",
    val lastCompletedDate: String? = null,
    val updatedAt: Long = 0L,
    val deleted: Boolean = false
)

data class TaskItem(
    val id: Long,
    val title: String,
    val dueLabel: String?,
    val isDone: Boolean,
    val syncKey: String = "",
    val updatedAt: Long = 0L,
    val deleted: Boolean = false,
    val reminderTime: String? = null
)

data class ChatMessage(
    val isUser: Boolean,
    val text: String,
    val meta: String = "",
    val isError: Boolean = false
)
