package com.vyom.agent.core

import com.vyom.agent.model.AgentAction
import com.vyom.agent.model.LanguageMode
import com.vyom.agent.model.ParsedCommand
import com.vyom.agent.model.ScrollDirection
import com.vyom.agent.model.SettingAction
import com.vyom.agent.model.SettingType

object LocalCommandParser {

    private val multiSplitRegex = Regex(
        """(?:\s*;\s*|\s*,\s*|\s+&\s+|\s+(?:and\s+then|after\s+that|uske\s+baad|phir|fir|then|and|aur|उसके\s+बाद|फिर|और)\s+)""",
        RegexOption.IGNORE_CASE
    )

    private val leadingFillerRegex = Regex(
        """^(?:please|pls|kindly|also|then|and|now|just|ab|phir|fir|aur|jara|zara|जरा|कृपया|और|फिर|अब)\s+""",
        RegexOption.IGNORE_CASE
    )

    private val implicitBoundaryRegex = Regex(
        """(?<!^)(?<!;\s)(?<!,\s)\s+(?=(?:take\s+(?:a\s+)?screenshot|screen\s*shot|screenshot\s+lo|open\s+(?:the\s+)?[a-z\u0900-\u097F]+|launch\s+[a-z\u0900-\u097F]+|go\s+to\s+(?:the\s+)?[a-z\u0900-\u097F]+|close\s+(?:this\s+)?app|go\s+home|go\s+back|scroll\s+(?:up|down|left|right))\b)""",
        RegexOption.IGNORE_CASE
    )

    private fun normalizeImplicitMulti(text: String): String {
        // Insert ';' before implicit next-command starters that weren't separated by 'and'/'then'/'phir'/','/';'
        return text.replace(implicitBoundaryRegex, " ; ")
            // Clean up any accidental "then ;" / "and ;" / "after that ;" duplicates
            .replace(Regex("\\b(and\\s+then|after\\s+that|uske\\s+baad|then|and|aur|phir|fir)\\s*;\\s*", RegexOption.IGNORE_CASE), " ; ")
    }

    fun parseMulti(rawInput: String, preferredMode: LanguageMode = LanguageMode.AUTO): List<ParsedCommand> {
        val original = rawInput.trim()
        if (original.isEmpty()) {
            return listOf(ParsedCommand(AgentAction.Unknown(original), LanguageDetector.detect(original, preferredMode)))
        }

        val cleaned = stripWakeWord(original)
        val normalized = normalizeImplicitMulti(cleaned)
        val segments = normalized.split(multiSplitRegex)
            .map { it.replace(leadingFillerRegex, "").trim() }
            .filter { it.isNotBlank() }

        if (segments.size >= 2) {
            val parsedParts = segments.map { seg -> parseSingle(seg, preferredMode) }
            val knownCount = parsedParts.count { it.action !is AgentAction.Unknown }
            // Only split if at least 2 parts are real commands (so "add task buy milk and eggs" stays 1 task!)
            if (knownCount >= 2 && parsedParts.all { it.action !is AgentAction.Unknown }) {
                return coalesceActions(parsedParts)
            }
            // Handle partial valid chains like "open youtube and search best camera" where all parts parse
            if (knownCount >= 2 && parsedParts.first().action !is AgentAction.Research &&
                parsedParts.first().action !is AgentAction.AddTask &&
                parsedParts.first().action !is AgentAction.AddHabit &&
                parsedParts.first().action !is AgentAction.SendSms
            ) {
                return coalesceActions(parsedParts.filter { it.action !is AgentAction.Unknown })
            }
        }

        return listOf(parseSingle(cleaned, preferredMode))
    }

    private fun coalesceActions(list: List<ParsedCommand>): List<ParsedCommand> {
        if (list.size < 2) return list
        val result = mutableListOf<ParsedCommand>()
        var i = 0
        while (i < list.size) {
            val cur = list[i]
            val next = list.getOrNull(i + 1)
            if (cur.action is AgentAction.OpenApp && next != null) {
                val app = cur.action.appName.lowercase().trim()
                if (next.action is AgentAction.BrowseUrl && !next.action.youtube) {
                    when {
                        app in setOf("youtube", "yt", "यूट्यूब") -> {
                            result.add(next.copy(action = AgentAction.BrowseUrl(next.action.urlOrQuery, youtube = true)))
                            i += 2
                            continue
                        }
                        app in setOf("maps", "google maps", "map", "मैप") -> {
                            result.add(next.copy(action = AgentAction.OpenMap(next.action.urlOrQuery, navigate = false)))
                            i += 2
                            continue
                        }
                        app in setOf("chrome", "browser", "google", "क्रोम") -> {
                            result.add(next)
                            i += 2
                            continue
                        }
                    }
                }
                if (next.action is AgentAction.Research) {
                    when {
                        app in setOf("youtube", "yt", "यूट्यूब") -> {
                            result.add(next.copy(action = AgentAction.BrowseUrl(next.action.query, youtube = true)))
                            i += 2
                            continue
                        }
                        app in setOf("maps", "google maps", "map", "मैप") -> {
                            result.add(next.copy(action = AgentAction.OpenMap(next.action.query, navigate = false)))
                            i += 2
                            continue
                        }
                        app in setOf("google", "chrome", "browser", "क्रोम", "गूगल") -> {
                            result.add(next)
                            i += 2
                            continue
                        }
                    }
                }
            }
            result.add(cur)
            i++
        }
        return result
    }

    private fun stripWakeWord(original: String): String {
        return original
            .replace(Regex("^(hey|hi|hello|ok|okay|suno|सुनो|अरे|are)?\\s*(vyom|व्योम)[,:!।\\s]*", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifEmpty { original }
    }

    fun parse(rawInput: String, preferredMode: LanguageMode = LanguageMode.AUTO): ParsedCommand {
        return parseSingle(stripWakeWord(rawInput.trim()), preferredMode)
    }

    private fun parseSingle(cleaned: String, preferredMode: LanguageMode = LanguageMode.AUTO): ParsedCommand {
        val lang = LanguageDetector.detect(cleaned, preferredMode)
        if (cleaned.isEmpty()) {
            return ParsedCommand(AgentAction.Unknown(cleaned), lang)
        }

        val lower = cleaned.lowercase().replace(Regex("\\s+"), " ").trim()

        // 1. Greetings / Identity
        if (matchesGreeting(lower)) {
            val reply = LanguageDetector.pick(
                lang,
                en = "Hi! I'm Vyom, your personal AI agent. Tell me to call someone, control phone settings, open apps, scroll, manage habits/tasks, check maps, or research anything.",
                hi = "नमस्ते! मैं व्योम हूँ, आपका पर्सनल एआई एजेंट। आप मुझे कॉल करने, फ़ोन सेटिंग बदलने, ऐप खोलने/स्क्रॉल करने, हैबिट/टास्क, मैप या रिसर्च के लिए कह सकते हैं।",
                hinglish = "Hello! Main Vyom hoon, aapka personal AI agent. Bol ke kuch bhi karwao — call, settings, apps open/close/scroll, habits, tasks, calendar, maps ya research!"
            )
            return ParsedCommand(AgentAction.Chat(reply), lang, reply)
        }

        // 2. Phone Calls & Contacts (EN / HI / Hinglish)
        parseCall(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 3. SMS / Message
        parseSms(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 4. Navigation / Close App / Scroll / Tap / Type
        parseNavigationOrGesture(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 5. Alarm & Timer
        parseAlarmOrTimer(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 6. Calendar events
        parseCalendar(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 7. Habits
        parseHabits(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 8. Tasks / To-Do
        parseTasks(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 9. Phone Settings (Wi-Fi, Bluetooth, Torch, Brightness, Volume, DND, Dark Mode, etc.)
        parseSetting(lower)?.let { return ParsedCommand(it, lang) }

        // 10. Live Weather, News, Date/Time & Calculator (EN / HI / Hinglish)
        parseWeather(cleaned, lower)?.let { return ParsedCommand(it, lang) }
        parseNews(cleaned, lower)?.let { return ParsedCommand(it, lang) }
        parseDateTime(cleaned, lower)?.let { return ParsedCommand(it, lang) }
        parseCalculator(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 11. Maps & Navigation
        parseMap(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 12. Research / Q&A (searches & reads answer aloud!)
        parseResearch(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 13. Browse / Search / YouTube
        parseBrowse(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        // 14. Open App (last so specific phrases match first)
        parseOpenApp(cleaned, lower)?.let { return ParsedCommand(it, lang) }

        return ParsedCommand(AgentAction.Unknown(cleaned), lang)
    }

    private fun parseWeather(original: String, lower: String): AgentAction? {
        val hasWeatherCue = lower.contains("weather") || lower.contains("mausam") || lower.contains("mosam") ||
            lower.contains("temperature") || lower.contains("temp ") || lower.contains("forecast") ||
            lower.contains("barish") || lower.contains("baarish") || lower.contains("rain") ||
            lower.contains("humidity") || lower.contains("garmi") || lower.contains("thandi") ||
            lower.contains("thand ") || lower.contains("dhoop") ||
            original.contains("मौसम") || original.contains("तापमान") || original.contains("बारिश") ||
            original.contains("गर्मी") || original.contains("ठंड")

        if (!hasWeatherCue) return null

        val tomorrow = lower.contains("tomorrow") || lower.contains("kal") || original.contains("कल")

        // Try extracting city name (EN/HI/Hinglish)
        var city: String? = null
        Regex("(?:weather|forecast|temperature|temp|rain)\\s+(?:in|of|for|at)\\s+([a-zA-Z ]+?)(?:\\s+(?:today|tomorrow))?$").find(lower)?.let {
            city = it.groupValues[1].trim()
        }
        if (city == null) {
            Regex("^([a-zA-Z ]+?)\\s+(?:ka|ki|ke)\\s+(?:mausam|mosam|weather|temperature)").find(lower)?.let {
                val c = it.groupValues[1]
                    .replace(Regex("\\b(aaj|kal|today|tomorrow|mujhe|batao|abhi|tell|me|yahan|mere|apna)\\b"), "")
                    .trim()
                if (c.isNotBlank()) city = c
            }
        }
        if (city == null) {
            Regex("^(.+?)\\s+का\\s+(?:मौसम|तापमान)").find(original)?.let {
                val c = it.groupValues[1].replace(Regex("(आज|कल|मुझे|अभी|यहाँ|यहा|मेरे)"), "").trim()
                if (c.isNotBlank()) city = c
            }
        }
        // Reject filler words that aren't city names
        val nonCities = setOf(
            "aaj", "kal", "today", "tomorrow", "abhi", "bahar", "outside", "here", "yahan",
            "aas paas", "aaspass", "near me", "mere", "आज", "कल", "यहाँ", "बाहर", "आस पास"
        )
        if (city?.lowercase() in nonCities) {
            city = null
        }

        return AgentAction.GetWeather(city = city, tomorrow = tomorrow)
    }

    private fun parseNews(original: String, lower: String): AgentAction? {
        val hasNewsCue = lower.contains("news") || lower.contains("headline") || lower.contains("khabar") ||
            lower.contains("khabrein") || lower.contains("samachar") ||
            original.contains("खबर") || original.contains("खबरें") || original.contains("समाचार") || original.contains("न्यूज़") || original.contains("न्यूज")
        if (!hasNewsCue) return null

        val topic = original
            .replace(Regex("\\b(tell|me|show|read|latest|today|todays|today's|breaking|top|give|aaj|ki|ke|ka|batao|sunao|padho|dikhao|news|headlines|headline|khabar|khabrein|samachar|about|on|for)\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("(आज|की|के|का|ताज़ा|ताजा|मुख्य|खबर|खबरें|समाचार|न्यूज़|न्यूज|बताओ|सुनाओ|दिखाओ|पढ़ो)"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf { it.length >= 2 }

        return AgentAction.GetNews(topic = topic)
    }

    private fun parseDateTime(original: String, lower: String): AgentAction? {
        val asksTime = lower in setOf("time", "what time is it", "what's the time", "whats the time", "current time", "tell me the time") ||
            lower.contains("kitne baje") || lower.contains("time kya hua") || lower.contains("kya time") ||
            original.contains("कितने बजे") || original.contains("टाइम क्या") || original.contains("समय क्या")
        val asksDate = lower in setOf("date", "today's date", "todays date", "what is the date", "what day is it", "what day is today") ||
            lower.contains("aaj ki date") || lower.contains("kya tarikh") || lower.contains("aaj kya tarikh") ||
            lower.contains("kaunsa din") || lower.contains("aaj kaunsa din") ||
            original.contains("क्या तारीख") || original.contains("कौन सा दिन") || original.contains("आज की तारीख")
        return if (asksTime || asksDate) AgentAction.GetDateTime else null
    }

    private fun parseCalculator(original: String, lower: String): AgentAction? {
        // Explicit math percentage e.g. "15% of 2000", "2000 ka 15%"
        if (Regex("\\d+\\s*%\\s*of\\s*\\d+").containsMatchIn(lower) ||
            Regex("\\d+\\s*ka\\s*\\d+\\s*%").containsMatchIn(lower)
        ) {
            return AgentAction.Calculate(original)
        }
        // Explicit arithmetic expression e.g. "25 + 75", "120 * 5", "25 plus 75 kitna hota hai"
        val stripped = lower
            .replace(Regex("\\b(calculate|compute|what is|kitna|hota|hai|batao|equals|solve)\\b"), "")
            .trim()
        if (Regex("\\d+\\s*([+\\-*/×÷]|plus|minus|into|multiply|multiplied|divide|divided|jodo|ghatao)\\s*\\d+").containsMatchIn(stripped)) {
            return AgentAction.Calculate(stripped)
        }
        return null
    }

    private fun matchesGreeting(lower: String): Boolean {
        val exact = setOf(
            "hi", "hello", "hey", "namaste", "नमस्ते", "हेलो", "हाय",
            "who are you", "tum kaun ho", "aap kaun ho", "तुम कौन हो", "आप कौन हो",
            "what can you do", "kya kar sakte ho", "तुम क्या कर सकते हो", "help", "madad"
        )
        return lower in exact
    }

    private fun parseCall(original: String, lower: String): AgentAction? {
        val speakerOn = lower.contains("speaker") || lower.contains("स्पीकर") || lower.contains("loudspeaker")

        // Search contact
        Regex("^(search|find)\\s+contact\\s+(.+)$").find(lower)?.let {
            return AgentAction.SearchContact(it.groupValues[2].trim())
        }
        Regex("^(.+?)\\s+(ka|ki)?\\s*number\\s+(dikhao|batao|dhundo|find)$").find(lower)?.let {
            return AgentAction.SearchContact(it.groupValues[1].trim())
        }
        Regex("^(.+?)\\s+का\\s+नंबर\\s+(दिखाओ|बताओ|ढूंढो)$").find(original)?.let {
            return AgentAction.SearchContact(it.groupValues[1].trim())
        }

        // Hinglish: "Rahul ko call karo", "mummy ko phone lagao", "bhai ko call mila do"
        val hinglishCall = Regex("^(.+?)\\s+ko\\s+(?:call|phone|ring|dial)(?:\\s+(?:karo|kar\\s*do|kardo|lagao|laga\\s*do|lagado|milao|mila\\s*do))?(?:\\s+(?:on|par)\\s+speaker)?$").find(lower)
        if (hinglishCall != null) {
            val target = cleanCallTarget(hinglishCall.groupValues[1])
            if (target.isNotBlank()) return AgentAction.CallContact(target, speakerOn)
        }

        // Devanagari Hindi: "मम्मी को कॉल करो", "राहुल को फोन लगाओ"
        val hindiCall = Regex("^(.+?)\\s+को\\s+(?:कॉल|फोन|फ़ोन|डायल)(?:\\s+(?:करो|लगाओ|मिलाओ|कर\\s*दो|लगा\\s*दो))?(?:\\s+स्पीकर\\s*(?:पर|पे))?$").find(original)
        if (hindiCall != null) {
            val target = cleanCallTarget(hindiCall.groupValues[1])
            if (target.isNotBlank()) return AgentAction.CallContact(target, speakerOn)
        }

        // English: "call Rahul", "dial 9876543210", "phone mom on speaker"
        val englishCall = Regex("^(?:call|dial|phone|ring|make a call to|call karo|call lagao)\\s+(.+)$").find(lower)
        if (englishCall != null) {
            val target = cleanCallTarget(englishCall.groupValues[1])
            if (target.isNotBlank()) return AgentAction.CallContact(target, speakerOn)
        }

        // Hindi prefix: "कॉल करो राहुल को"
        val hindiPrefix = Regex("^(?:कॉल|फोन|फ़ोन|डायल)(?:\\s+(?:करो|लगाओ))?\\s+(.+?)(?:\\s+को)?$").find(original)
        if (hindiPrefix != null) {
            val target = cleanCallTarget(hindiPrefix.groupValues[1])
            if (target.isNotBlank()) return AgentAction.CallContact(target, speakerOn)
        }

        return null
    }

    private fun cleanCallTarget(raw: String): String {
        return raw
            .replace(Regex("\\s+(on|par|pe|in)\\s+(loud)?speaker.*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+(करो|लगाओ|मिलाओ|karo|lagao|ko|को)$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^(to|ko|को)\\s+", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun parseSms(original: String, lower: String): AgentAction? {
        Regex("^(?:send\\s+)?(?:sms|message|text)\\s+([a-zA-Z0-9 +]+?)\\s+(?:saying|that|:)\\s+(.+)$").find(original)?.let {
            return AgentAction.SendSms(it.groupValues[1].trim(), it.groupValues[2].trim())
        }
        Regex("^(.+?)\\s+ko\\s+(?:message|sms)\\s+(?:bhejo|send\\s+karo|karo)\\s+(.+)$").find(lower)?.let {
            return AgentAction.SendSms(it.groupValues[1].trim(), it.groupValues[2].trim())
        }
        Regex("^(.+?)\\s+को\\s+(?:मैसेज|संदेश)\\s+(?:भेजो|करो)\\s+(.+)$").find(original)?.let {
            return AgentAction.SendSms(it.groupValues[1].trim(), it.groupValues[2].trim())
        }
        return null
    }

    private fun parseNavigationOrGesture(original: String, lower: String): AgentAction? {
        // Scroll commands
        if (lower.contains("scroll down") || lower.contains("niche scroll") || lower.contains("neeche scroll") ||
            lower.contains("niche jao") || lower.contains("neeche jao") || lower == "niche" || lower == "neeche" ||
            original.contains("नीचे स्क्रॉल") || original.contains("नीचे जाओ") || lower.contains("scroll niche") ||
            lower.contains("scroll neeche") || lower.contains("page down")
        ) {
            val amount = if (lower.contains("fast") || lower.contains("zyada") || lower.contains("bahut")) 3 else 1
            return AgentAction.Scroll(ScrollDirection.DOWN, amount)
        }
        if (lower.contains("scroll up") || lower.contains("upar scroll") || lower.contains("upar jao") ||
            lower == "upar" || original.contains("ऊपर स्क्रॉल") || original.contains("ऊपर जाओ") ||
            lower.contains("scroll upar") || lower.contains("page up")
        ) {
            val amount = if (lower.contains("fast") || lower.contains("zyada") || lower.contains("bahut")) 3 else 1
            return AgentAction.Scroll(ScrollDirection.UP, amount)
        }
        if (lower.contains("scroll left") || lower.contains("swipe left") || lower.contains("baaye") || original.contains("बाएं")) {
            return AgentAction.Scroll(ScrollDirection.LEFT, 1)
        }
        if (lower.contains("scroll right") || lower.contains("swipe right") || lower.contains("daaye") || original.contains("दाएं")) {
            return AgentAction.Scroll(ScrollDirection.RIGHT, 1)
        }

        // Tap / Click text
        Regex("^(?:tap|click|press|daba|dabao|क्लिक करो|टैप करो)(?:\\s+on)?\\s+(.+)$", RegexOption.IGNORE_CASE).find(original)?.let {
            return AgentAction.TapText(it.groupValues[1].trim())
        }

        // Type text
        Regex("^(?:type|likho|write|टाइप करो|लिखो)\\s+(.+)$", RegexOption.IGNORE_CASE).find(original)?.let {
            return AgentAction.TypeText(it.groupValues[1].trim())
        }

        // Close app (never match bare stop/chup/bas/ruk jao which only stop speaking!)
        if (lower in setOf("stop", "stop speaking", "chup", "chup ho jao", "bas", "bas karo", "ruk", "ruk jao", "ruko", "quiet", "silence")) {
            return null
        }
        if (Regex("^(close(\\s+this)?\\s+app|close\\s+it|exit\\s+app|app\\s+band(\\s+karo|\\s+kar\\s*do)?|band\\s+karo|ise\\s+band\\s+karo|ऐप\\s+बंद(\\s+करो)?|बंद\\s+करो)$").matches(lower) ||
            Regex("^(.+?)\\s+(?:band\\s+karo|close\\s+karo|बंद\\s+करो)$").matches(original) && !isKnownSettingPhrase(lower)
        ) {
            if (!isKnownSettingPhrase(lower)) return AgentAction.CloseApp
        }

        // Home
        if (lower in setOf("home", "go home", "home screen", "ghar jao", "ghar", "home jao", "होम", "घर जाओ", "होम स्क्रीन")) {
            return AgentAction.GoHome
        }
        // Back
        if (lower in setOf("back", "go back", "piche", "piche jao", "peeche jao", "wapas", "waapas", "वापस", "पीछे", "पीछे जाओ")) {
            return AgentAction.GoBack
        }
        // Recents
        if (lower in setOf("recents", "recent apps", "open recents", "app switcher", "recent kholo", "रीसेंट", "रीसेंट ऐप्स")) {
            return AgentAction.OpenRecents
        }
        // Notifications
        if (lower.contains("open notification") || lower.contains("show notification") || lower.contains("notification kholo") ||
            lower.contains("notifications dikhao") || original.contains("नोटिफिकेशन खोलो") || original.contains("नोटिफिकेशन दिखाओ")
        ) {
            return AgentAction.OpenNotifications
        }
        // Quick Settings panel
        if (lower.contains("quick settings") || lower.contains("control center") || lower.contains("notification shade")) {
            return AgentAction.OpenQuickSettings
        }
        // Screenshot
        if (lower.contains("screenshot") || lower.contains("screen shot") || original.contains("स्क्रीनशॉट")) {
            return AgentAction.TakeScreenshot
        }
        // Lock screen
        if (lower in setOf("lock phone", "lock screen", "phone lock karo", "screen lock karo", "फोन लॉक करो", "स्क्रीन लॉक करो")) {
            return AgentAction.LockScreen
        }

        return null
    }

    private fun parseAlarmOrTimer(original: String, lower: String): AgentAction? {
        // Timer: "set timer for 5 minutes", "10 minute ka timer lagao", "30 second timer"
        if (lower.contains("timer") || original.contains("टाइमर")) {
            val secMatch = Regex("(\\d+)\\s*(second|sec|seconds|सेकंड)").find(lower)
            val minMatch = Regex("(\\d+)\\s*(minute|min|minutes|मिनट)").find(lower)
            val hrMatch = Regex("(\\d+)\\s*(hour|hr|hours|ghanta|ghante|घंटा|घंटे)").find(lower)
            val totalSeconds = (secMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0) +
                (minMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0) * 60 +
                (hrMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0) * 3600
            if (totalSeconds > 0) {
                return AgentAction.SetTimer(totalSeconds, "Vyom Timer")
            }
        }

        // Alarm: "set alarm for 6:30 am", "subah 7 baje alarm lagao", "सुबह 6:30 बजे अलार्म लगाओ"
        // Guard against past complaints ("9 baje ka alarm set kiya tha lekin baja hi nahi")
        val isComplaint = lower.contains("baja hi nahi") || lower.contains("nahi baja") || lower.contains("kiya tha") ||
            lower.contains("didn't ring") || lower.contains("did not ring") || lower.contains("not ringing") ||
            lower.contains("kyun nahi") || original.contains("नहीं बजा") || original.contains("किया था")
        if (!isComplaint && (lower.contains("alarm") || lower.contains("wake me") || original.contains("अलार्म") || original.contains("जगाना"))) {
            val time = extractTime(lower)
            if (time != null) {
                return AgentAction.SetAlarm(time.first, time.second, "Vyom Alarm")
            }
        }
        return null
    }

    private fun parseCalendar(original: String, lower: String): AgentAction? {
        if (lower in setOf("show calendar", "my calendar", "today schedule", "aaj ka schedule", "calendar dikhao", "कैलेंडर दिखाओ", "आज का शेड्यूल")) {
            return AgentAction.ListCalendarEvents
        }

        val hasCalendarCue = lower.contains("calendar") || lower.contains("schedule") || lower.contains("meeting") ||
            lower.contains("appointment") || lower.contains("event") || lower.contains("remind me") ||
            original.contains("कैलेंडर") || original.contains("मीटिंग") || original.contains("इवेंट") || original.contains("अपॉइंटमेंट")

        if (hasCalendarCue && !lower.startsWith("open calendar") && lower != "calendar kholo" && !original.contains("कैलेंडर खोलो")) {
            val dayOffset = when {
                lower.contains("tomorrow") || lower.contains("kal") || original.contains("कल") -> 1
                lower.contains("parso") || lower.contains("day after") || original.contains("परसों") -> 2
                else -> 0
            }
            val time = extractTime(lower)
            val title = original
                .replace(Regex("(add to calendar|schedule|create event|set meeting|add event|calendar me add karo|calendar mein jodo|add karo|lagao|banao|कैलेंडर में जोड़ो|कैलेंडर में ऐड करो)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\b(today|tomorrow|kal|parso|aaj|subah|shaam|raat|morning|evening|night|at|on|for|baje|am|pm|a\\.m\\.|p\\.m\\.)\\b", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\b\\d{1,2}(:\\d{2})?\\b"), "")
                .replace(Regex("(आज|कल|परसों|सुबह|शाम|रात|बजे)"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifEmpty { "Meeting" }
            return AgentAction.AddCalendarEvent(
                title = title,
                hour = time?.first,
                minute = time?.second ?: 0,
                dayOffset = dayOffset
            )
        }
        return null
    }

    private fun parseHabits(original: String, lower: String): AgentAction? {
        if (lower.contains("habit") || original.contains("हैबिट") || original.contains("आदत")) {
            if (lower.contains("list") || lower.contains("show") || lower.contains("my habit") ||
                lower.contains("dikhao") || lower.contains("batao") || original.contains("दिखाओ") || original.contains("बताओ")
            ) {
                return AgentAction.ListHabits
            }
            if (lower.contains("complete") || lower.contains("done") || lower.contains("finish") ||
                lower.contains("check") || lower.contains("ho gaya") || lower.contains("poora") || original.contains("पूरा")
            ) {
                val title = original
                    .replace(Regex("(mark|complete|done|finished|check off|habit|ho gaya|kar liya|poora|complete karo|हैबिट|आदत|पूरा|हो गया)", RegexOption.IGNORE_CASE), "")
                    .trim()
                if (title.isNotBlank()) return AgentAction.CompleteHabit(title)
            }
            val title = original
                .replace(Regex("\\b(add|create|new|start|track|habit|jodo|jod\\s+do|add\\s+karo|shuru\\s+karo|banao)\\b", RegexOption.IGNORE_CASE), "")
                .replace(Regex("(नई|हैबिट|आदत|जोड़ो|शुरू करो)"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (title.isNotBlank()) return AgentAction.AddHabit(title)
            return AgentAction.ListHabits
        }
        return null
    }

    private fun parseTasks(original: String, lower: String): AgentAction? {
        if (lower.contains("task") || lower.contains("to-do") || lower.contains("todo") || lower.contains("to do") ||
            original.contains("टास्क") || original.contains("काम")
        ) {
            if (lower.contains("list") || lower.contains("show") || lower.contains("my task") || lower.contains("dikhao") ||
                lower.contains("batao") || lower.contains("what are") || original.contains("दिखाओ") || original.contains("बताओ")
            ) {
                return AgentAction.ListTasks
            }
            if (lower.contains("delete") || lower.contains("remove") || lower.contains("hatao") || original.contains("हटाओ")) {
                val title = original
                    .replace(Regex("\\b(delete|remove|task|to-do|todo|hatao)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("(टास्क|हटाओ)"), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (title.isNotBlank()) return AgentAction.DeleteTask(title)
            }
            if (lower.contains("complete") || lower.contains("done") || lower.contains("finish") ||
                lower.contains("ho gaya") || lower.contains("khatam") || original.contains("पूरा") || original.contains("खत्म")
            ) {
                val title = original
                    .replace(Regex("\\b(mark|complete|done|finished|task|to-do|todo|ho\\s+gaya|kar\\s+diya|khatam)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("(टास्क|पूरा|हो गया|खत्म)"), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (title.isNotBlank()) return AgentAction.CompleteTask(title)
            }
            if (lower.contains("add") || lower.contains("create") || lower.contains("new") ||
                lower.contains("jodo") || lower.contains("banao") || lower.contains("likho") ||
                original.contains("जोड़ो") || original.contains("बनाओ") || original.contains("लिखो") || original.contains("ऐड")
            ) {
                val due = when {
                    lower.contains("today") || lower.contains("aaj") || original.contains("आज") -> "Today"
                    lower.contains("tomorrow") || lower.contains("kal") || original.contains("कल") -> "Tomorrow"
                    else -> null
                }
                val title = original
                    .replace(Regex("\\b(add|create|new|a|my|task|to-do|todo|jodo|jod\\s+do|add\\s+karo|banao|likho)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("(नई|नया|टास्क|काम|जोड़ो|बनाओ|लिखो|ऐड करो)"), "")
                    .replace(Regex("\\b(today|tomorrow|aaj|kal|for|to)\\b", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("(आज|कल)"), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (title.isNotBlank()) return AgentAction.AddTask(title, due)
            }
            return AgentAction.ListTasks
        }
        return null
    }

    private fun isKnownSettingPhrase(lower: String): Boolean {
        val keywords = listOf(
            "wifi", "wi-fi", "वाईफाई", "bluetooth", "ब्लूटूथ", "flashlight", "torch", "batti", "light", "टॉर्च", "लाइट", "बत्ती",
            "brightness", "roshni", "ब्राइटनेस", "volume", "awaz", "awaaz", "sound", "वॉल्यूम", "आवाज़",
            "dnd", "do not disturb", "silent", "mute", "vibrate", "hotspot", "हॉटस्पॉट",
            "airplane", "flight mode", "mobile data", "internet", "location", "gps",
            "dark mode", "auto rotate", "rotation", "battery saver", "nfc", "setting"
        )
        return keywords.any { lower.contains(it) }
    }

    private fun parseSetting(lower: String): AgentAction? {
        val number = Regex("(\\d{1,3})\\s*%?").find(lower)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)

        val wantsOff = Regex("\\b(off|disable|band|close|stop|turn off|shut|bujhao)\\b").containsMatchIn(lower) ||
            lower.contains("बंद") || lower.contains("हटाओ") || lower.contains("ऑफ") || lower.contains("बुझाओ")
        val wantsOn = Regex("\\b(on|enable|chalu|start|jalao|turn on|activate|open)\\b").containsMatchIn(lower) ||
            lower.contains("चालू") || lower.contains("जलाओ") || lower.contains("ऑन") || lower.contains("खोलो")
        val wantsIncrease = Regex("\\b(increase|up|raise|boost|max|full|badhao|badha|jyada|zyada|tez)\\b").containsMatchIn(lower) ||
            lower.contains("बढ़ाओ") || lower.contains("ज्यादा") || lower.contains("तेज़")
        val wantsDecrease = Regex("\\b(decrease|down|lower|dim|reduce|kam|ghatao|dheema|dhima)\\b").containsMatchIn(lower) ||
            lower.contains("कम") || lower.contains("घटाओ") || lower.contains("धीमा")
        val wantsMax = Regex("\\b(max|maximum|full|100)\\b").containsMatchIn(lower)
        val wantsMin = Regex("\\b(min|minimum|zero|lowest)\\b").containsMatchIn(lower)

        fun onOffToggle(): SettingAction = when {
            wantsOff && !wantsOn -> SettingAction.OFF
            wantsOn && !wantsOff -> SettingAction.ON
            else -> SettingAction.TOGGLE
        }

        val mentionsScreenLight = lower.contains("screen") || lower.contains("display") ||
            lower.contains("स्क्रीन") || lower.contains("डिस्प्ले")
        val mentionsLight = lower.contains("light") || lower.contains("लाइट")

        // Flashlight / Torch (including "light on", "light off", "light jalao", "light band karo", "phone ki light")
        val explicitTorch = lower.contains("flashlight") || lower.contains("torch") || lower.contains("flash light") ||
            lower.contains("batti") || lower.contains("टॉर्च") || lower.contains("बत्ती") || lower.contains("फ्लैशलाइट") ||
            lower.contains("flash")
        val lightMeansTorch = mentionsLight && !mentionsScreenLight && number == null && !wantsIncrease && !wantsDecrease

        if (explicitTorch || lightMeansTorch) {
            return AgentAction.ChangeSetting(SettingType.FLASHLIGHT, onOffToggle())
        }

        // Brightness
        if (lower.contains("auto brightness") || lower.contains("adaptive brightness")) {
            return AgentAction.ChangeSetting(SettingType.AUTO_BRIGHTNESS, onOffToggle())
        }
        if (lower.contains("brightness") || lower.contains("roshni") || lower.contains("ब्राइटनेस") || lower.contains("रोशनी") ||
            (mentionsLight && (mentionsScreenLight || number != null || wantsIncrease || wantsDecrease))
        ) {
            val act = when {
                number != null -> SettingAction.SET
                wantsMax -> SettingAction.SET
                wantsMin -> SettingAction.SET
                wantsIncrease -> SettingAction.INCREASE
                wantsDecrease -> SettingAction.DECREASE
                else -> SettingAction.OPEN_PANEL
            }
            val valToSet = number ?: when {
                wantsMax -> 100
                wantsMin -> 10
                else -> null
            }
            return AgentAction.ChangeSetting(SettingType.BRIGHTNESS, act, valToSet)
        }

        // Ringer / Mute / Vibrate
        if (lower.contains("unmute") || lower.contains("normal mode") || lower.contains("ring mode") || lower.contains("sound on")) {
            return AgentAction.ChangeSetting(SettingType.RING_NORMAL, SettingAction.ON)
        }
        if (lower.contains("vibrate") || lower.contains("vibration") || lower.contains("वाइब्रेट")) {
            return AgentAction.ChangeSetting(SettingType.VIBRATE, if (wantsOff) SettingAction.OFF else SettingAction.ON)
        }
        if (lower.contains("mute") || lower.contains("silent mode") || lower == "silent" || lower.contains("साइलेंट") || lower.contains("म्यूट")) {
            return AgentAction.ChangeSetting(SettingType.MUTE, if (wantsOff) SettingAction.OFF else SettingAction.ON)
        }

        // Volume streams
        if (lower.contains("volume") || lower.contains("awaz") || lower.contains("awaaz") || lower.contains("sound") ||
            lower.contains("वॉल्यूम") || lower.contains("आवाज़") || lower.contains("आवाज")
        ) {
            if (lower.contains("sound setting")) {
                return AgentAction.ChangeSetting(SettingType.SOUND_SETTINGS, SettingAction.OPEN_PANEL)
            }
            val stream = when {
                lower.contains("ring") || lower.contains("रिंग") -> SettingType.VOLUME_RING
                lower.contains("alarm") || lower.contains("अलार्म") -> SettingType.VOLUME_ALARM
                lower.contains("call") || lower.contains("कॉल") -> SettingType.VOLUME_CALL
                else -> SettingType.VOLUME_MEDIA
            }
            val act = when {
                number != null || wantsMax || wantsMin -> SettingAction.SET
                wantsIncrease -> SettingAction.INCREASE
                wantsDecrease -> SettingAction.DECREASE
                else -> SettingAction.OPEN_PANEL
            }
            val v = number ?: when {
                wantsMax -> 100
                wantsMin -> 0
                else -> null
            }
            return AgentAction.ChangeSetting(stream, act, v)
        }

        // DND
        if (lower.contains("dnd") || lower.contains("do not disturb") || lower.contains("disturb")) {
            return AgentAction.ChangeSetting(SettingType.DND, onOffToggle())
        }

        // Connectivity
        if (lower.contains("wifi") || lower.contains("wi-fi") || lower.contains("वाईफाई") || lower.contains("वाई-फाई")) {
            return AgentAction.ChangeSetting(SettingType.WIFI, onOffToggle())
        }
        if (lower.contains("bluetooth") || lower.contains("ब्लूटूथ")) {
            return AgentAction.ChangeSetting(SettingType.BLUETOOTH, onOffToggle())
        }
        if (lower.contains("hotspot") || lower.contains("hot spot") || lower.contains("हॉटस्पॉट")) {
            return AgentAction.ChangeSetting(SettingType.HOTSPOT, onOffToggle())
        }
        if (lower.contains("airplane") || lower.contains("flight mode") || lower.contains("aeroplane") || lower.contains("फ्लाइट मोड")) {
            return AgentAction.ChangeSetting(SettingType.AIRPLANE_MODE, onOffToggle())
        }
        if (lower.contains("mobile data") || lower.contains("cellular") || lower.contains("data on") || lower.contains("data off") ||
            lower.contains("data chalu") || lower.contains("data band") || lower.contains("डेटा चालू") || lower.contains("डेटा बंद")
        ) {
            return AgentAction.ChangeSetting(SettingType.MOBILE_DATA, onOffToggle())
        }
        if (lower.contains("location") || lower.contains("gps") || lower.contains("लोकेशन")) {
            return AgentAction.ChangeSetting(SettingType.LOCATION, onOffToggle())
        }
        if (lower.contains("nfc")) {
            return AgentAction.ChangeSetting(SettingType.NFC, onOffToggle())
        }

        // Display & System
        if (lower.contains("auto rotate") || lower.contains("auto-rotate") || lower.contains("screen rotate") || lower.contains("rotation")) {
            return AgentAction.ChangeSetting(SettingType.AUTO_ROTATE, onOffToggle())
        }
        if (lower.contains("dark mode") || lower.contains("night mode") || lower.contains("डार्क मोड")) {
            return AgentAction.ChangeSetting(SettingType.DARK_MODE, onOffToggle())
        }
        if (lower.contains("battery saver") || lower.contains("power saving") || lower.contains("low power") || lower.contains("बैटरी सेवर")) {
            return AgentAction.ChangeSetting(SettingType.BATTERY_SAVER, onOffToggle())
        }
        if (lower.contains("screen timeout") || lower.contains("sleep timeout")) {
            return AgentAction.ChangeSetting(SettingType.SCREEN_TIMEOUT, SettingAction.OPEN_PANEL)
        }

        // Deep-link settings pages
        if (lower.contains("display setting")) return AgentAction.ChangeSetting(SettingType.DISPLAY_SETTINGS, SettingAction.OPEN_PANEL)
        if (lower.contains("storage setting") || lower.contains("open storage")) return AgentAction.ChangeSetting(SettingType.STORAGE_SETTINGS, SettingAction.OPEN_PANEL)
        if (lower.contains("battery setting") || lower.contains("open battery")) return AgentAction.ChangeSetting(SettingType.BATTERY_SETTINGS, SettingAction.OPEN_PANEL)
        if (lower.contains("app setting") || lower.contains("manage apps")) return AgentAction.ChangeSetting(SettingType.APPS_SETTINGS, SettingAction.OPEN_PANEL)
        if (lower.contains("security setting") || lower.contains("privacy setting")) return AgentAction.ChangeSetting(SettingType.SECURITY_SETTINGS, SettingAction.OPEN_PANEL)
        if (lower.contains("accessibility setting") || lower.contains("open accessibility")) return AgentAction.ChangeSetting(SettingType.ACCESSIBILITY_SETTINGS, SettingAction.OPEN_PANEL)
        if (lower in setOf("open settings", "settings", "phone settings", "settings kholo", "सेटिंग्स खोलो", "सेटिंग खोलो")) {
            return AgentAction.ChangeSetting(SettingType.ALL_SETTINGS, SettingAction.OPEN_PANEL)
        }

        return null
    }

    private fun parseMap(original: String, lower: String): AgentAction? {
        // Navigation
        Regex("^(?:navigate|directions|route|take me)\\s+(?:to\\s+)?(.+)$").find(lower)?.let {
            return AgentAction.OpenMap(it.groupValues[1].trim(), navigate = true, nearby = false)
        }
        Regex("^(.+?)\\s+(?:ka\\s+rasta|ka\\s+raasta|tak\\s+jao|directions)\\s*(?:dikhao|batao)?$").find(lower)?.let {
            return AgentAction.OpenMap(it.groupValues[1].trim(), navigate = true, nearby = false)
        }
        Regex("^(.+?)\\s+का\\s+रास्ता\\s*(?:दिखाओ|बताओ)?$").find(original)?.let {
            return AgentAction.OpenMap(it.groupValues[1].trim(), navigate = true, nearby = false)
        }

        // Nearby / "aas paas" / "near me" / "पाास में"
        val isNearby = lower.contains("nearby") || lower.contains("near me") || lower.contains("nearest") ||
            lower.contains("aas paas") || lower.contains("aaspass") || lower.contains("aaspas") ||
            lower.contains("paas mein") || lower.contains("paas me") || lower.contains("as pas") ||
            original.contains("आस पास") || original.contains("आसपास") || original.contains("पास में") || original.contains("नजदीक")

        if (isNearby) {
            val cleanedQuery = original
                .replace(Regex("\\b(find|show|search|locate|mere|meray|mera|meri|aas\\s*paas|aaspass|aaspas|as\\s*pas|paas\\s+mein|paas\\s+me|near\\s+me|nearby|nearest|on\\s+map|dikhao|batao|dhundo|kahan|hai|ka|ki|ke|kuch|kuchh|kya|places?)\\b", RegexOption.IGNORE_CASE), "")
                .replace(Regex("(मेरे|आस\\s*पास|आसपास|पास\\s*में|नजदीक|दिखाओ|बताओ|ढूंढो|कहाँ|कहा|है|क्या)"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { "places" }
            return AgentAction.OpenMap(cleanedQuery, navigate = false, nearby = true)
        }

        Regex("^(?:show\\s+map\\s+(?:of|for)|map\\s+(?:of|for))\\s+(.+)$").find(lower)?.let {
            return AgentAction.OpenMap(it.groupValues[1].trim(), navigate = false, nearby = false)
        }
        return null
    }

    private fun parseResearch(original: String, lower: String): AgentAction? {
        val patterns = listOf(
            Regex("^(?:research|explain|tell me about|summarize|what is|who is|why is|how does|how to)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:ke\\s+bare\\s+(?:mein|me)|kya\\s+hai)\\s*(?:batao|research\\s+karo|samjhao)?$")
        )
        for (p in patterns) {
            p.find(lower)?.let {
                val q = it.groupValues[1].trim()
                if (q.isNotBlank() && q != "time") return AgentAction.Research(q, openBrowserToo = true)
            }
        }
        Regex("^(.+?)\\s+(?:के\\s+बारे\\s+में\\s*(?:बताओ|रिसर्च\\s*करो)?|क्या\\s+है)$").find(original)?.let {
            return AgentAction.Research(it.groupValues[1].trim(), openBrowserToo = true)
        }
        return null
    }

    private fun parseBrowse(original: String, lower: String): AgentAction? {
        // Direct URL
        Regex("^(?:open|browse|go to|visit|kholo)\\s+((?:https?://)?[a-z0-9-]+\\.[a-z]{2,}(?:/\\S*)?)$").find(lower)?.let {
            return AgentAction.BrowseUrl(it.groupValues[1].trim(), youtube = false)
        }
        Regex("^((?:https?://)?[a-z0-9-]+\\.[a-z]{2,}(?:/\\S*)?)\\s+(?:kholo|browse\\s+karo)$").find(lower)?.let {
            return AgentAction.BrowseUrl(it.groupValues[1].trim(), youtube = false)
        }
        // YouTube search (all common EN/HI/Hinglish phrasings)
        Regex("^(?:play|search\\s+youtube\\s+for|youtube\\s+search|youtube\\s+par\\s+search\\s+karo|youtube\\s+pe\\s+chalao)\\s+(.+)$").find(lower)?.let {
            return AgentAction.BrowseUrl(it.groupValues[1].trim(), youtube = true)
        }
        Regex("^(?:search\\s+)?(.+?)\\s+(?:on|in)\\s+youtube$").find(lower)?.let {
            val q = it.groupValues[1].replace(Regex("^(?:for|about)\\s+"), "").trim()
            if (q.isNotBlank()) return AgentAction.BrowseUrl(q, youtube = true)
        }
        Regex("^youtube\\s+(?:par|pe|mein|me)\\s+(.+?)\\s+(?:search|dhundo|chalao)(?:\\s+karo)?$").find(lower)?.let {
            return AgentAction.BrowseUrl(it.groupValues[1].trim(), youtube = true)
        }
        Regex("^यूट्यूब\\s+(?:पर|पे|में)\\s+(.+?)\\s+(?:सर्च\\s*करो|खोजो|चलाओ)$").find(original)?.let {
            return AgentAction.BrowseUrl(it.groupValues[1].trim(), youtube = true)
        }
        // Web search & Google Search -> open live Google page AND read aloud summary!
        Regex("^(?:google\\s+search|search\\s+google\\s+for|search\\s+on\\s+google|search|google|find\\s+online|search\\s+karo|google\\s+karo|dhundo)\\s+(?:for\\s+|about\\s+)?(.+)$").find(lower)?.let {
            val q = it.groupValues[1]
                .replace(Regex("\\s+(?:and\\s+(?:read|tell|explain)(?:\\s+it|\\s+me)?|aur\\s+(?:padh|pad|batao)(?:\\s+ke\\s+batao)?|karke\\s+batao)$"), "")
                .trim()
            if (q.isNotBlank()) return AgentAction.Research(q, openBrowserToo = true)
        }
        Regex("^(.+?)\\s+(?:google\\s+par\\s+search\\s+karo|google\\s+pe\\s+search\\s+karo|google\\s+karo|search\\s+karo|search\\s+karke\\s+batao|सर्च\\s*करो|गूगल\\s*सर्च\\s*करो)$").find(original)?.let {
            return AgentAction.Research(it.groupValues[1].trim(), openBrowserToo = true)
        }
        Regex("^browse\\s+(?:for\\s+)?(.+)$").find(lower)?.let {
            val q = it.groupValues[1].trim()
            if (q.isNotBlank()) return AgentAction.BrowseUrl(q, youtube = false)
        }
        return null
    }

    private fun parseOpenApp(original: String, lower: String): AgentAction? {
        Regex("^(?:open|launch|start|run|go\\s+to)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$").find(lower)?.let {
            val app = it.groupValues[1].trim()
            if (app !in setOf("sleep", "bed", "home", "back")) {
                return AgentAction.OpenApp(app)
            }
        }
        Regex("^(.+?)\\s+(?:app\\s+)?(?:kholo|khol\\s*do|kholdo|open\\s+karo|chalu\\s+karo|par\\s+jao|pe\\s+jao|mein\\s+jao|me\\s+jao)$").find(lower)?.let {
            return AgentAction.OpenApp(it.groupValues[1].trim())
        }
        Regex("^(.+?)\\s+(?:ऐप\\s+)?(?:खोलो|खोल\\s*दो|ओपन\\s*करो|चालू\\s*करो|पर\\s*जाओ|में\\s*जाओ)$").find(original)?.let {
            return AgentAction.OpenApp(it.groupValues[1].trim())
        }
        return null
    }

    private fun extractTime(lower: String): Pair<Int, Int>? {
        val m = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.|baje|बजे)?").find(lower) ?: return null
        var hour = m.groupValues[1].toIntOrNull() ?: return null
        val minute = (m.groupValues[2].toIntOrNull() ?: 0).coerceIn(0, 59)
        val suffix = m.groupValues[3]
        val isPm = suffix.startsWith("p") || lower.contains("evening") || lower.contains("shaam") ||
            lower.contains("night") || lower.contains("raat") || lower.contains("dopahar") ||
            lower.contains("शाम") || lower.contains("रात") || lower.contains("दोपहर")
        val isAm = suffix.startsWith("a") || lower.contains("morning") || lower.contains("subah") || lower.contains("सुबह")

        if (isPm && hour in 1..11) hour += 12
        if (isAm && hour == 12) hour = 0
        if (hour !in 0..23) return null
        return hour to minute
    }
}
