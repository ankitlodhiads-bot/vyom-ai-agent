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

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var lastUsedModel: String? = null
        private set

    suspend fun testApiKey(
        apiKey: String,
        preferredModel: String = "gemini-2.5-flash"
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext false to "API key is empty."
        val modelsToTry = candidateModels(preferredModel)
        var lastErr = "Unknown error"
        for (model in modelsToTry) {
            val payload = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", "Reply with just: OK")))
                }))
            }
            val (code, body) = postGenerate(apiKey, model, payload)
            if (code in 200..299 && body != null) {
                lastError = null
                lastUsedModel = model
                return@withContext true to "Connected! Model: $model"
            }
            lastErr = extractErrorMessage(code, body)
            if (code != 404 && !lastErr.contains("not found", ignoreCase = true)) {
                break
            }
        }
        lastError = lastErr
        false to "Gemini error: $lastErr"
    }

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
        lastError = null
        val lang = LanguageDetector.detect(userText, preferredMode)

        val systemPrompt = """
            You are Vyom, a personal AI phone-control agent for an Android user in India.
            You fluently understand English, Hindi (Devanagari), and Hinglish (Romanized Hindi).
            Always mirror the user's language (English, Hindi, or Hinglish) in replies and concise confirmation messages.
            When the user asks for MULTIPLE tasks in one sentence (e.g. "open youtube and search best camera",
            "light on and volume 70%", "torch jalao aur wifi band karo"), emit MULTIPLE function calls in exact order!
            Important routing rules:
            - Weather ("aaj ka mausam", "today's weather", "Delhi ka weather", "kal barish hogi kya") -> call get_weather(city, tomorrow).
            - News / Headlines ("aaj ki news", "today's headlines", "cricket news") -> call get_news(topic).
            - Current time / date / day ("kitne baje hain", "aaj kya tarikh hai") -> call get_date_time().
            - Math / Percentage ("15% of 2000", "25 plus 75") -> call calculate(expression).
            - "light on", "light off", "light jalao", "light band karo", "batti" mean FLASHLIGHT (torch), NOT brightness.
              Only use BRIGHTNESS for "brightness", "roshni", "screen light", or numeric % / increase / decrease.
            - For "open YouTube and search X", call browse_url(url_or_query=X, youtube=true).
            - For "google search X", "search X and tell me", "research X", "X ke bare mein batao", or ANY real-time question -> call research(query=X) so Vyom searches the live web and reads the answer aloud!
            If the user just chats casually, reply directly in their language.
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

        for (candidate in candidateModels(model)) {
            val (code, body) = postGenerate(apiKey, candidate, payload)
            if (code in 200..299 && body != null) {
                lastUsedModel = candidate
                lastError = null
                return@withContext parseGeminiResponseMulti(body, lang)
            }
            val err = extractErrorMessage(code, body)
            lastError = err
            if (code != 404 && !err.contains("not found", ignoreCase = true)) {
                return@withContext null
            }
        }
        null
    }

    suspend fun research(
        query: String,
        apiKey: String,
        lang: DetectedLanguage,
        model: String = "gemini-2.5-flash"
    ): String? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext null
        val langLabel = when (lang) {
            DetectedLanguage.HINDI -> "simple, natural Hindi (Devanagari script)"
            DetectedLanguage.HINGLISH -> "friendly Hinglish (Roman script)"
            DetectedLanguage.ENGLISH -> "clear, concise English"
        }
        val prompt = "Answer this query accurately in $langLabel as a spoken voice assistant. " +
            "Keep it to 2-4 concise plain sentences with NO markdown stars or hashtags:\n\n$query"

        // 1. First try Gemini WITH live Google Search grounding
        for (candidate in candidateModels(model)) {
            val groundedPayload = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                }))
                put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                put("generationConfig", JSONObject().put("temperature", 0.3))
            }
            val (code, body) = postGenerate(apiKey, candidate, groundedPayload)
            if (code in 200..299 && body != null) {
                extractText(body)?.let {
                    lastUsedModel = candidate
                    lastError = null
                    return@withContext cleanForDisplay(it)
                }
            }
            // If grounding tool isn't supported on this model/tier, fall through to plain Gemini
            if (code == 400 || code == 403 || code == 404) {
                lastError = extractErrorMessage(code, body)
                continue
            }
            lastError = extractErrorMessage(code, body)
        }

        // 2. Fallback: plain Gemini without search grounding tool
        for (candidate in candidateModels(model)) {
            val plainPayload = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                }))
                put("generationConfig", JSONObject().put("temperature", 0.4))
            }
            val (code, body) = postGenerate(apiKey, candidate, plainPayload)
            if (code in 200..299 && body != null) {
                extractText(body)?.let {
                    lastUsedModel = candidate
                    lastError = null
                    return@withContext cleanForDisplay(it)
                }
            }
            lastError = extractErrorMessage(code, body)
            if (code != 404) break
        }
        null
    }

    private fun candidateModels(preferred: String): List<String> {
        val clean = preferred.trim().ifEmpty { "gemini-2.5-flash" }
        return listOf(clean, "gemini-2.5-flash", "gemini-2.0-flash", "gemini-1.5-flash").distinct()
    }

    private fun postGenerate(apiKey: String, model: String, payload: JSONObject): Pair<Int, String?> {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                response.code to response.body?.string()
            }
        }.getOrElse { ex ->
            -1 to (ex.message ?: "Network error")
        }
    }

    private fun extractText(body: String): String? = runCatching {
        val root = JSONObject(body)
        val parts = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return@runCatching null
        buildString {
            for (i in 0 until parts.length()) {
                val t = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (t.isNotBlank()) append(t).append(' ')
            }
        }.trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun extractErrorMessage(code: Int, body: String?): String {
        if (code == -1) return body ?: "Network error"
        if (body.isNullOrBlank()) return "HTTP $code"
        return runCatching {
            val errObj = JSONObject(body).optJSONObject("error")
            val msg = errObj?.optString("message").orEmpty()
            if (msg.isNotBlank()) "HTTP $code: $msg" else "HTTP $code"
        }.getOrDefault("HTTP $code")
    }

    private fun cleanForDisplay(text: String): String {
        return text
            .replace("**", "")
            .replace("##", "")
            .replace("# ", "")
            .trim()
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

        val text = extractText(body)
        return if (!text.isNullOrBlank()) {
            listOf(ParsedCommand(AgentAction.Chat(cleanForDisplay(text)), lang, text, engine = "Gemini"))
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
            "research" -> AgentAction.Research(args.optString("query"), args.optBoolean("open_browser", false))
            "get_weather" -> AgentAction.GetWeather(
                city = args.optString("city").ifBlank { null },
                tomorrow = args.optBoolean("tomorrow", false)
            )
            "get_news" -> AgentAction.GetNews(args.optString("topic").ifBlank { null })
            "get_date_time" -> AgentAction.GetDateTime
            "calculate" -> AgentAction.Calculate(args.optString("expression"))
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
            "Control any phone setting. Note: 'light on/off' means FLASHLIGHT (torch).",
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
        put(fn("browse_url", "Open a website URL or YouTube search", JSONObject().put("url_or_query", strProp("URL or YouTube search query")).put("youtube", boolProp("True for YouTube search")), listOf("url_or_query")))
        put(fn("research", "Search the live web (Google Search) and read back a concise spoken answer", JSONObject().put("query", strProp("Search query or question")).put("open_browser", boolProp("True only if user asked to open browser too")), listOf("query")))
        put(fn("get_weather", "Get live current or tomorrow weather forecast", JSONObject().put("city", strProp("City name if specified, else empty for current location")).put("tomorrow", boolProp("True for tomorrow's forecast"))))
        put(fn("get_news", "Fetch latest India news headlines", JSONObject().put("topic", strProp("Optional topic e.g. cricket, tech, business"))))
        put(fn("get_date_time", "Get current time, day of week, and date"))
        put(fn("calculate", "Evaluate math or percentage expressions", JSONObject().put("expression", strProp("e.g. 25 + 75 or 15% of 2000")), listOf("expression")))
    }
}
