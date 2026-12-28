package com.vyom.agent.ai

import com.vyom.agent.core.LanguageDetector
import com.vyom.agent.model.AgentAction
import com.vyom.agent.model.DetectedLanguage
import com.vyom.agent.model.LanguageMode
import com.vyom.agent.model.ParsedCommand
import com.vyom.agent.model.ScrollDirection
import com.vyom.agent.model.SettingAction
import com.vyom.agent.model.SettingType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiBrain {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun interpret(
        userText: String,
        apiKey: String,
        model: String = "gemini-2.5-flash",
        preferredMode: LanguageMode = LanguageMode.AUTO
    ): ParsedCommand? = interpretMulti(userText, apiKey, model, preferredMode)?.firstOrNull()

    suspend fun interpretMulti(
        userText: String,
        apiKey: String,
        model: String = "gemini-2.5-flash",
        preferredMode: LanguageMode = LanguageMode.AUTO
    ): List<ParsedCommand>? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext null
        val lang = LanguageDetector.detect(userText, preferredMode)

        val systemPrompt = """
            You are Vyom, a personal AI phone-control agent for an Android user.
            You fluently understand English, Hindi (Devanagari), and Hinglish (Romanized Hindi).
            Always mirror the user's language (English, Hindi, or Hinglish) in replies and concise confirmation messages.
            When the user asks for MULTIPLE tasks in one sentence (e.g. "open youtube and search best camera",
            "light on and volume 70%", "torch jalao aur wifi band karo"), emit MULTIPLE function calls in exact order!
            Important shortcuts:
            - "light on", "light off", "light jalao", "light band karo", "batti" mean FLASHLIGHT (torch), NOT brightness.
              Only use BRIGHTNESS for "brightness", "roshni", "screen light", or numeric % / increase / decrease.
            - For "open YouTube and search X", call browse_url(url_or_query=X, youtube=true).
            If the user just chats or asks a general question, reply directly in their language.
        """.trimIndent()

        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userText)))
            }))
            put("tools", JSONArray().put(JSONObject().apply {
                put("functionDeclarations", buildFunctionDeclarations())
            }))
            put("generationConfig", JSONObject().put("temperature", 0.2))
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()

        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val body = response.body?.string() ?: return@runCatching null
                parseGeminiResponseMulti(body, lang)
            }
        }.getOrNull()
    }

    suspend fun research(
        query: String,
        apiKey: String,
        lang: DetectedLanguage,
        model: String = "gemini-2.5-flash"
    ): String? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext null
        val langLabel = when (lang) {
            DetectedLanguage.HINDI -> "Hindi (Devanagari script)"
            DetectedLanguage.HINGLISH -> "friendly Hinglish (Roman script)"
            DetectedLanguage.ENGLISH -> "clear, concise English"
        }
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().put(
                    JSONObject().put(
                        "text",
                        "You are Vyom, a personal AI research assistant. Answer concisely in $langLabel with 3-5 clear bullet points or a crisp summary:\n\n$query"
                    )
                ))
            }))
            put("generationConfig", JSONObject().put("temperature", 0.4))
        }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()

        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val root = JSONObject(response.body?.string() ?: return@runCatching null)
                root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text")
                    ?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private fun parseGeminiResponseMulti(body: String, lang: DetectedLanguage): List<ParsedCommand>? {
        val root = JSONObject(body)
        val parts = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return null

        val calls = mutableListOf<ParsedCommand>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val fc = part.optJSONObject("functionCall")
            if (fc != null) {
                val name = fc.optString("name")
                val args = fc.optJSONObject("args") ?: JSONObject()
                val action = mapFunctionCall(name, args)
                if (action != null) {
                    val hint = args.optString("reply").takeIf { it.isNotBlank() }
                    calls.add(ParsedCommand(action, lang, hint, engine = "Gemini"))
                }
            }
        }
        if (calls.isNotEmpty()) return calls

        val text = parts.optJSONObject(0)?.optString("text")?.trim().orEmpty()
        return if (text.isNotEmpty()) {
            listOf(ParsedCommand(AgentAction.Chat(text), lang, text, engine = "Gemini"))
        } else null
    }

    private fun mapFunctionCall(name: String, args: JSONObject): AgentAction? {
        return when (name) {
        "open_app" -> AgentAction.OpenApp(args.optString("app_name"))
        "close_app" -> AgentAction.CloseApp
        "system_navigation" -> when (args.optString("action").uppercase()) {
            "HOME" -> AgentAction.GoHome
            "BACK" -> AgentAction.GoBack
            "RECENTS" -> AgentAction.OpenRecents
            "NOTIFICATIONS" -> AgentAction.OpenNotifications
            "QUICK_SETTINGS" -> AgentAction.OpenQuickSettings
            "LOCK" -> AgentAction.LockScreen
            "SCREENSHOT" -> AgentAction.TakeScreenshot
            else -> AgentAction.GoHome
        }
        "scroll_screen" -> {
            val dir = runCatching { ScrollDirection.valueOf(args.optString("direction").uppercase()) }
                .getOrDefault(ScrollDirection.DOWN)
            AgentAction.Scroll(dir, args.optInt("amount", 1).coerceIn(1, 5))
        }
        "tap_text" -> AgentAction.TapText(args.optString("text"))
        "type_text" -> AgentAction.TypeText(args.optString("text"))
        "change_setting" -> {
            val type = runCatching { SettingType.valueOf(args.optString("setting").uppercase()) }.getOrNull()
                ?: return null
            val act = runCatching { SettingAction.valueOf(args.optString("action").uppercase()) }
                .getOrDefault(SettingAction.TOGGLE)
            val v = if (args.has("value") && !args.isNull("value")) args.optInt("value") else null
            AgentAction.ChangeSetting(type, act, v)
        }
        "call_contact" -> AgentAction.CallContact(args.optString("target"), args.optBoolean("speaker_on", false))
        "search_contact" -> AgentAction.SearchContact(args.optString("query"))
        "send_sms" -> AgentAction.SendSms(args.optString("target"), args.optString("message"))
        "add_habit" -> AgentAction.AddHabit(args.optString("title"), args.optString("reminder_time").ifBlank { null })
        "complete_habit" -> AgentAction.CompleteHabit(args.optString("title"))
        "list_habits" -> AgentAction.ListHabits
        "add_task" -> AgentAction.AddTask(args.optString("title"), args.optString("due_label").ifBlank { null })
        "complete_task" -> AgentAction.CompleteTask(args.optString("title"))
        "delete_task" -> AgentAction.DeleteTask(args.optString("title"))
        "list_tasks" -> AgentAction.ListTasks
        "add_calendar_event" -> AgentAction.AddCalendarEvent(
            title = args.optString("title", "Event"),
            hour = if (args.has("hour") && !args.isNull("hour")) args.optInt("hour") else null,
            minute = args.optInt("minute", 0),
            dayOffset = args.optInt("day_offset", 0),
            durationMin = args.optInt("duration_min", 60),
            location = args.optString("location").ifBlank { null }
        )
        "list_calendar_events" -> AgentAction.ListCalendarEvents
        "set_alarm" -> AgentAction.SetAlarm(args.optInt("hour", 7), args.optInt("minute", 0), args.optString("label").ifBlank { null })
        "set_timer" -> AgentAction.SetTimer(args.optInt("seconds", 60), args.optString("label").ifBlank { null })
        "open_map" -> AgentAction.OpenMap(args.optString("query"), args.optBoolean("navigate", false))
        "browse_url" -> AgentAction.BrowseUrl(args.optString("url_or_query"), args.optBoolean("youtube", false))
        "research" -> AgentAction.Research(args.optString("query"))
        else -> null
        }
    }

    private fun fn(name: String, description: String, props: JSONObject = JSONObject(), required: List<String> = emptyList()): JSONObject {
        return JSONObject().apply {
            put("name", name)
            put("description", description)
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", props)
                if (required.isNotEmpty()) put("required", JSONArray(required))
            })
        }
    }

    private fun strProp(desc: String) = JSONObject().put("type", "STRING").put("description", desc)
    private fun intProp(desc: String) = JSONObject().put("type", "INTEGER").put("description", desc)
    private fun boolProp(desc: String) = JSONObject().put("type", "BOOLEAN").put("description", desc)

    private fun buildFunctionDeclarations(): JSONArray = JSONArray().apply {
        put(fn("open_app", "Open an installed Android app by name", JSONObject().put("app_name", strProp("App name e.g. WhatsApp, YouTube, Camera")), listOf("app_name")))
        put(fn("close_app", "Close the currently open app and go home"))
        put(fn("system_navigation", "Perform global Android navigation action", JSONObject().put("action", strProp("HOME, BACK, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, LOCK, or SCREENSHOT")), listOf("action")))
        put(fn("scroll_screen", "Scroll the current app screen", JSONObject().put("direction", strProp("UP, DOWN, LEFT, RIGHT")).put("amount", intProp("1 to 5 swipes")), listOf("direction")))
        put(fn("tap_text", "Tap an element on screen matching visible text", JSONObject().put("text", strProp("Button or label text")), listOf("text")))
        put(fn("type_text", "Type text into the currently focused field", JSONObject().put("text", strProp("Text to enter")), listOf("text")))
        put(fn(
            "change_setting",
            "Control any phone setting",
            JSONObject()
                .put("setting", strProp("WIFI, BLUETOOTH, MOBILE_DATA, HOTSPOT, AIRPLANE_MODE, LOCATION, FLASHLIGHT, BRIGHTNESS, AUTO_BRIGHTNESS, VOLUME_MEDIA, VOLUME_RING, VOLUME_ALARM, VOLUME_CALL, MUTE, VIBRATE, RING_NORMAL, DND, AUTO_ROTATE, DARK_MODE, BATTERY_SAVER, NFC, SCREEN_TIMEOUT, SOUND_SETTINGS, DISPLAY_SETTINGS, STORAGE_SETTINGS, BATTERY_SETTINGS, APPS_SETTINGS, SECURITY_SETTINGS, ACCESSIBILITY_SETTINGS, ALL_SETTINGS"))
                .put("action", strProp("ON, OFF, TOGGLE, SET, INCREASE, DECREASE, OPEN_PANEL"))
                .put("value", intProp("0-100 percentage if SET")),
            listOf("setting", "action")
        ))
        put(fn("call_contact", "Call a contact by name, Hindi relation (mummy, papa, bhai), or phone number", JSONObject().put("target", strProp("Contact name or number")).put("speaker_on", boolProp("Enable speakerphone")), listOf("target")))
        put(fn("search_contact", "Look up a contact phone number", JSONObject().put("query", strProp("Name to search")), listOf("query")))
        put(fn("send_sms", "Compose/send SMS message to a contact", JSONObject().put("target", strProp("Contact name or number")).put("message", strProp("Message text")), listOf("target", "message")))
        put(fn("add_habit", "Create a daily habit to track", JSONObject().put("title", strProp("Habit title")).put("reminder_time", strProp("Optional time")), listOf("title")))
        put(fn("complete_habit", "Mark a habit completed today", JSONObject().put("title", strProp("Habit title")), listOf("title")))
        put(fn("list_habits", "List all tracked habits"))
        put(fn("add_task", "Add a task or to-do item", JSONObject().put("title", strProp("Task description")).put("due_label", strProp("Today, Tomorrow, etc.")), listOf("title")))
        put(fn("complete_task", "Mark a task done", JSONObject().put("title", strProp("Task title")), listOf("title")))
        put(fn("delete_task", "Delete a task", JSONObject().put("title", strProp("Task title")), listOf("title")))
        put(fn("list_tasks", "List pending and completed tasks"))
        put(fn("add_calendar_event", "Create a calendar event", JSONObject().put("title", strProp("Event title")).put("hour", intProp("0-23 hour")).put("minute", intProp("0-59 minute")).put("day_offset", intProp("0 today, 1 tomorrow")).put("duration_min", intProp("Duration in minutes")).put("location", strProp("Optional place")), listOf("title")))
        put(fn("list_calendar_events", "Show upcoming calendar events"))
        put(fn("set_alarm", "Set an alarm", JSONObject().put("hour", intProp("0-23")).put("minute", intProp("0-59")).put("label", strProp("Alarm label")), listOf("hour")))
        put(fn("set_timer", "Start a countdown timer", JSONObject().put("seconds", intProp("Duration in seconds")).put("label", strProp("Timer label")), listOf("seconds")))
        put(fn("open_map", "Open Google Maps to search or navigate", JSONObject().put("query", strProp("Place or address")).put("navigate", boolProp("Start turn-by-turn navigation")), listOf("query")))
        put(fn("browse_url", "Open a website URL, Google search, or YouTube search", JSONObject().put("url_or_query", strProp("URL or search query")).put("youtube", boolProp("True for YouTube search")), listOf("url_or_query")))
        put(fn("research", "Research and summarize a topic or answer a factual question", JSONObject().put("query", strProp("Topic or question")), listOf("query")))
    }
}
