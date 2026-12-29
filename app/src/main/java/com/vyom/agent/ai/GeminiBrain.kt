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

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private val FALLBACK_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-3.6-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash"
        )
    }

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var lastUsedModel: String? = null
        private set

    @Volatile
    private var cachedDiscoveredModels: List<String> = emptyList()

    private fun sanitizeKey(raw: String): String {
        return raw.trim()
            .removePrefix("key=")
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .replace(Regex("\\s+"), "")
    }

    private fun normalizeModelName(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("models/")
            .lowercase()
            .replace(Regex("\\s+"), "-")
        return when {
            cleaned.isBlank() -> DEFAULT_MODEL
            cleaned == "gemini-flash" || cleaned == "flash" -> DEFAULT_MODEL
            cleaned == "gemini-2.0-flash" || cleaned == "gemini-1.5-flash" -> DEFAULT_MODEL
            else -> cleaned
        }
    }

    /**
     * Queries Google's live ListModels endpoint so Vyom automatically picks a real,
     * non-deprecated Flash model that works for the user's specific API key.
     */
    private fun discoverFlashModels(apiKey: String): List<String> {
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")
            .header("x-goog-api-key", apiKey)
            .get()
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                val root = JSONObject(resp.body?.string() ?: return@runCatching emptyList())
                val arr = root.optJSONArray("models") ?: return@runCatching emptyList()
                val found = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val methods = m.optJSONArray("supportedGenerationMethods") ?: continue
                    var supportsGen = false
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") {
                            supportsGen = true
                            break
                        }
                    }
                    if (!supportsGen) continue
                    val id = m.optString("name").removePrefix("models/").trim()
                    if (id.isBlank()) continue
                    val low = id.lowercase()
                    if (low.contains("image") || low.contains("tts") || low.contains("audio") ||
                        low.contains("live") || low.contains("embed") || low.contains("imagen") ||
                        low.contains("veo") || low.contains("computer-use") || low.contains("robotics")
                    ) continue
                    if (low.startsWith("gemini-") && (low.contains("flash") || low.contains("lite") || low.contains("hydrogen") || low.contains("neon"))) {
                        found.add(id)
                    }
                }
                // Rank newest/fastest general flash-lite & flash models first
                val scored = found.distinct().sortedWith(
                    compareBy<String>(
                        { name ->
                            when {
                                name == "gemini-3.5-flash-lite" -> 0
                                name == "gemini-3.8-flash" -> 1
                                name == "gemini-3.6-flash" -> 2
                                name == "gemini-2.5-flash-lite" -> 3
                                name.contains("flash-lite") && !name.contains("preview") -> 4
                                name.contains("flash") && !name.contains("preview") -> 5
                                name.contains("flash") -> 6
                                else -> 7
                            }
                        },
                        { it.length }
                    )
                )
                if (scored.isNotEmpty()) cachedDiscoveredModels = scored
                scored
            }
        }.getOrDefault(emptyList())
    }

    private fun candidateModels(apiKey: String, preferred: String, forceDiscover: Boolean = false): List<String> {
        val norm = normalizeModelName(preferred)
        val discovered = if (forceDiscover || cachedDiscoveredModels.isEmpty()) {
            discoverFlashModels(apiKey)
        } else {
            cachedDiscoveredModels
        }
        return (listOf(norm) + discovered + FALLBACK_MODELS).distinct().take(8)
    }

    suspend fun testApiKey(
        rawApiKey: String,
        preferredModel: String = DEFAULT_MODEL
    ): Triple<Boolean, String, String?> = withContext(Dispatchers.IO) {
        val apiKey = sanitizeKey(rawApiKey)
        if (apiKey.isBlank()) return@withContext Triple(false, "API key is empty.", null)

        val modelsToTry = candidateModels(apiKey, preferredModel, forceDiscover = true)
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
                return@withContext Triple(true, "Connected! Auto-selected model: $model", model)
            }
            lastErr = friendlyError(code, body)
            // Stop immediately only on invalid/blocked key errors (401/403 or invalid key message)
            if (isFatalKeyError(code, lastErr)) break
        }
        lastError = lastErr
        Triple(false, lastErr, null)
    }

    suspend fun interpret(
        userText: String,
        apiKey: String,
        model: String = DEFAULT_MODEL,
        preferredMode: LanguageMode = LanguageMode.AUTO,
        history: List<com.vyom.agent.core.ConversationTurn> = emptyList(),
        personaPrompt: String = ""
    ): ParsedCommand? = interpretMulti(userText, apiKey, model, preferredMode, history, personaPrompt)?.firstOrNull()

    suspend fun interpretMulti(
        userText: String,
        rawApiKey: String,
        model: String = DEFAULT_MODEL,
        preferredMode: LanguageMode = LanguageMode.AUTO,
        history: List<com.vyom.agent.core.ConversationTurn> = emptyList(),
        personaPrompt: String = ""
    ): List<ParsedCommand>? = withContext(Dispatchers.IO) {
        val apiKey = sanitizeKey(rawApiKey)
        if (apiKey.isBlank()) return@withContext null
        lastError = null
        val lang = LanguageDetector.detect(userText, preferredMode)

        val nowLabel = java.text.SimpleDateFormat("EEEE, d MMMM yyyy, h:mm a", java.util.Locale.ENGLISH)
            .format(java.util.Date())

        val systemPrompt = """
            You are Vyom — a brilliant, warm, witty personal AI voice agent inspired by Tony Stark's J.A.R.V.I.S. and OpenAI/Gemini Live, built for an Android user in India.
            Current local date & time: $nowLabel.
            ${if (personaPrompt.isNotBlank()) "Active model persona: $personaPrompt" else ""}
            You fluently understand and speak English, Hindi (Devanagari), and Hinglish (Romanized Hindi).
            Always mirror the user's exact language style (English, Hindi, or Hinglish) naturally.

            TWO SEAMLESS MODES — decide automatically like Jarvis:
            1. OPEN CONVERSATION (chat like ChatGPT Voice / Gemini Live / Jarvis):
               If the user wants to talk, brainstorm, ask advice, tell jokes/stories/shayari, learn concepts, discuss coding/business/life, vent, debate, or just hang out — reply directly as natural spoken text (NO tool call!). Be genuinely intelligent, witty, warm, and human. Use plain sentences with NO markdown stars, hashtags, or heavy bullet lists so it sounds amazing aloud. Keep replies crisp and conversational (1-3 lively sentences unless the user asks for depth or the persona requests detail). Add a light natural follow-up question when it keeps the conversation flowing naturally.
            2. PHONE AGENT & LIVE ACTIONS:
               Emit function call(s) when the user asks to control the phone or fetch live real-world data:
               - Multiple tasks in one sentence (e.g. "open youtube take screenshot then go to gallery and then open google and search python", "light on and volume 70%") -> emit ALL function calls in exact order!
               - Weather ("aaj ka mausam", "mausam ka haal", "today's weather", "kal barish hogi kya") -> call get_weather(city, tomorrow). Leave city empty for current auto-detected location.
               - Nearby / aas paas ("mere aas paas petrol pump", "near me hospital") -> call open_map(query=..., navigate=false, nearby=true).
               - News / Headlines ("aaj ki news", "cricket news") -> call get_news(topic).
               - Current time / date ("kitne baje hain", "aaj kya tarikh hai") -> call get_date_time().
               - Math / Percentage ("15% of 2000") -> call calculate(expression).
               - "light on/off", "light jalao/band karo", "batti" mean FLASHLIGHT (torch), NOT brightness. Only use BRIGHTNESS for "brightness", "roshni", "screen light", or numeric % / increase / decrease.
               - "open YouTube and search X" -> call browse_url(url_or_query=X, youtube=true).
               - Live real-time web lookup ("google search X", "open google and search X", "latest score/price/result", "research X") -> call research(query=X, open_browser=true) so Vyom OPENS the live page AND speaks the answer aloud! Do NOT call research for casual chat, jokes, stories, opinions, or general knowledge you already know well.
               - NEVER call close_app when the user simply says "stop", "chup", "bas", or "ruk jao" — those only mean stop speaking!

            MULTI-TURN MEMORY:
            You receive the recent conversation history. ALWAYS remember what you and the user were just talking about!
            If you previously asked a confirmation/follow-up question (e.g. "Kya main abhi 9 AM ka alarm set karoon?", "Should I call Rahul?") and the user replies "haan", "ha", "yes", "ok", "kar do", "set kar do", "हाँ", "जी", "sure", IMMEDIATELY call the tool function for that action.
            If they say "nahi", "no", "cancel", "mat karo", acknowledge warmly without calling the tool.
            If they adjust a detail ("9:30 kar do", "speaker par"), apply the update to the previous request.
            Never duplicate an alarm or habit that recent history shows was ALREADY created unless explicitly asked again.
        """.trimIndent()

        val contentsArray = JSONArray()
        val turnsToSend = if (history.isNotEmpty()) history else listOf(com.vyom.agent.core.ConversationTurn("user", userText))
        for (turn in turnsToSend) {
            contentsArray.put(JSONObject().apply {
                put("role", turn.role)
                put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
            })
        }

        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            })
            put("contents", contentsArray)
            put("tools", JSONArray().put(JSONObject().apply {
                put("functionDeclarations", buildFunctionDeclarations())
            }))
            put("generationConfig", JSONObject().put("temperature", 0.55))
        }

        for (candidate in candidateModels(apiKey, model)) {
            val (code, body) = postGenerate(apiKey, candidate, payload)
            if (code in 200..299 && body != null) {
                lastUsedModel = candidate
                lastError = null
                return@withContext parseGeminiResponseMulti(body, lang)
            }
            val err = friendlyError(code, body)
            lastError = err
            if (isFatalKeyError(code, err)) return@withContext null
        }
        null
    }

    suspend fun research(
        query: String,
        rawApiKey: String,
        lang: DetectedLanguage,
        model: String = DEFAULT_MODEL,
        detailed: Boolean = false,
        shortOnly: Boolean = false,
        personaHint: String = ""
    ): String? = withContext(Dispatchers.IO) {
        val apiKey = sanitizeKey(rawApiKey)
        if (apiKey.isBlank()) return@withContext null
        val langLabel = when (lang) {
            DetectedLanguage.HINDI -> "simple, natural Hindi (Devanagari script)"
            DetectedLanguage.HINGLISH -> "friendly Hinglish (Roman script)"
            DetectedLanguage.ENGLISH -> "clear, concise English"
        }
        val lengthInstruction = when {
            shortOnly -> "Keep it to 1 ultra-short direct sentence."
            detailed -> "Give a rich, well-structured 4-6 sentence answer with key facts, context, and one smart takeaway."
            else -> "Keep it to 2-4 concise plain sentences."
        }
        val styleLine = if (personaHint.isNotBlank()) "Style: $personaHint " else ""
        val prompt = "Answer this query accurately in $langLabel as a spoken voice assistant. " +
            "$styleLine$lengthInstruction Use NO markdown stars or hashtags:\n\n$query"

        val candidates = candidateModels(apiKey, model)

        // 1. First try Gemini WITH live Google Search grounding
        for (candidate in candidates) {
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
            val err = friendlyError(code, body)
            lastError = err
            if (isFatalKeyError(code, err)) return@withContext null
        }

        // 2. Fallback: plain Gemini without search grounding tool
        for (candidate in candidates) {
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
            val err = friendlyError(code, body)
            lastError = err
            if (isFatalKeyError(code, err)) break
        }
        null
    }

    private fun postGenerate(apiKey: String, model: String, payload: JSONObject): Pair<Int, String?> {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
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

    private fun isFatalKeyError(code: Int, message: String): Boolean {
        return code == 401 || code == 403 ||
            message.contains("API key not valid", ignoreCase = true) ||
            message.contains("API_KEY_INVALID", ignoreCase = true)
    }

    private fun friendlyError(code: Int, body: String?): String {
        if (code == -1) return "Network error: ${body ?: "check internet"}"
        val rawMsg = runCatching {
            val errObj = JSONObject(body ?: "").optJSONObject("error")
            errObj?.optString("message").orEmpty()
        }.getOrDefault("")
        return when {
            rawMsg.contains("API key not valid", ignoreCase = true) || code == 401 ->
                "Invalid API key — copy it fresh from Google AI Studio (aistudio.google.com/apikey) without spaces."
            code == 403 ->
                "Key blocked (HTTP 403): ${rawMsg.ifBlank { "check API restrictions in Google AI Studio." }}"
            code == 429 ->
                "Rate limit / quota reached (HTTP 429): ${rawMsg.ifBlank { "wait a moment or try Flash-Lite." }}"
            rawMsg.isNotBlank() -> "HTTP $code: $rawMsg"
            else -> "HTTP $code"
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
            "open_map" -> AgentAction.OpenMap(
                query = args.optString("query"),
                navigate = args.optBoolean("navigate", false),
                nearby = args.optBoolean("nearby", false)
            )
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
        put(fn("open_map", "Open Google Maps to search, navigate, or find nearby ('aas paas' / 'near me') places using auto-detected GPS location", JSONObject().put("query", strProp("Place or category e.g. petrol pump, hospital, India Gate")).put("navigate", boolProp("Start turn-by-turn navigation")).put("nearby", boolProp("True for aas paas / near me searches")), listOf("query")))
        put(fn("browse_url", "Open a website URL or YouTube search", JSONObject().put("url_or_query", strProp("URL or YouTube search query")).put("youtube", boolProp("True for YouTube search")), listOf("url_or_query")))
        put(fn("research", "Search the live web (Google Search) and read back a concise spoken answer", JSONObject().put("query", strProp("Search query or question")).put("open_browser", boolProp("True only if user asked to open browser too")), listOf("query")))
        put(fn("get_weather", "Get live current or tomorrow weather forecast", JSONObject().put("city", strProp("City name if specified, else empty for current auto-detected location")).put("tomorrow", boolProp("True for tomorrow's forecast"))))
        put(fn("get_news", "Fetch latest India news headlines", JSONObject().put("topic", strProp("Optional topic e.g. cricket, tech, business"))))
        put(fn("get_date_time", "Get current time, day of week, and date"))
        put(fn("calculate", "Evaluate math or percentage expressions", JSONObject().put("expression", strProp("e.g. 25 + 75 or 15% of 2000")), listOf("expression")))
    }
}
