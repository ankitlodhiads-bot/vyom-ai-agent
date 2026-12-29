package com.vyom.agent.controllers

import com.vyom.agent.core.LanguageDetector
import com.vyom.agent.model.DetectedLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class LiveInfoController {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // --- LIVE WEATHER (Open-Meteo + zero-key IP/city geocoding) ---

    suspend fun getWeather(
        requestedCity: String?,
        defaultCity: String,
        tomorrow: Boolean,
        lang: DetectedLanguage,
        deviceLocation: ResolvedLocation? = null
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cityHint = requestedCity?.trim()?.takeIf { it.isNotBlank() }

        val geo = when {
            cityHint != null -> geocodeCity(cityHint)
            deviceLocation != null -> Triple(deviceLocation.placeName, deviceLocation.lat, deviceLocation.lon)
            defaultCity.isNotBlank() -> geocodeCity(defaultCity.trim())
            else -> detectLocationByIp()
        } ?: return@withContext false to LanguageDetector.pick(
            lang,
            en = "Couldn't detect your location for weather. Grant Location permission in Settings or say \"weather in Delhi\".",
            hi = "मौसम के लिए लोकेशन नहीं मिल सकी। सेटिंग्स में Location अनुमति दें या कहें \"दिल्ली का मौसम\"।",
            hinglish = "Weather ke liye location nahi mil paayi. Settings mein Location ON karo ya bolo \"Delhi ka mausam\"."
        )

        val (place, lat, lon) = geo
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code" +
            "&timezone=auto"

        val req = Request.Builder().url(url).header("User-Agent", "VyomPersonalAgent/1.0").build()
        val body = runCatching {
            http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
        }.getOrNull() ?: return@withContext false to LanguageDetector.pick(
            lang,
            en = "Could not reach the weather service. Please check your internet.",
            hi = "मौसम सेवा से संपर्क नहीं हो पाया। कृपया इंटरनेट चेक करें।",
            hinglish = "Weather service connect nahi ho paayi. Internet check kar lo."
        )

        runCatching {
            val root = JSONObject(body)
            val daily = root.optJSONObject("daily")
            val dayIdx = if (tomorrow) 1 else 0

            val maxT = daily?.optJSONArray("temperature_2m_max")?.optDouble(dayIdx) ?: Double.NaN
            val minT = daily?.optJSONArray("temperature_2m_min")?.optDouble(dayIdx) ?: Double.NaN
            val rainPct = daily?.optJSONArray("precipitation_probability_max")?.optInt(dayIdx) ?: 0
            val dailyCode = daily?.optJSONArray("weather_code")?.optInt(dayIdx) ?: 0

            if (tomorrow) {
                val cond = weatherCodeText(dailyCode, lang)
                val msg = LanguageDetector.pick(
                    lang,
                    en = "Tomorrow's weather in $place: $cond. High ${fmt(maxT)}°C, low ${fmt(minT)}°C. Rain chance: $rainPct%.",
                    hi = "कल $place का मौसम: $cond। अधिकतम ${fmt(maxT)}°C, न्यूनतम ${fmt(minT)}°C। बारिश की संभावना: $rainPct%।",
                    hinglish = "Kal $place ka mausam: $cond. Max ${fmt(maxT)}°C, min ${fmt(minT)}°C. Baarish ka chance: $rainPct%."
                )
                return@runCatching true to msg
            }

            val cur = root.optJSONObject("current")
            val temp = cur?.optDouble("temperature_2m") ?: Double.NaN
            val feels = cur?.optDouble("apparent_temperature") ?: temp
            val hum = cur?.optInt("relative_humidity_2m") ?: 0
            val wind = cur?.optDouble("wind_speed_10m") ?: 0.0
            val code = cur?.optInt("weather_code") ?: dailyCode
            val cond = weatherCodeText(code, lang)

            val msg = LanguageDetector.pick(
                lang,
                en = "Right now in $place, it's ${fmt(temp)}°C (feels like ${fmt(feels)}°C) with $cond. High ${fmt(maxT)}°C, low ${fmt(minT)}°C. Humidity $hum%, wind ${fmt(wind)} km/h, rain chance $rainPct%.",
                hi = "अभी $place में तापमान ${fmt(temp)}°C है (महसूस ${fmt(feels)}°C), मौसम $cond है। आज अधिकतम ${fmt(maxT)}°C और न्यूनतम ${fmt(minT)}°C रहेगा। नमी $hum%, हवा ${fmt(wind)} km/h, बारिश की संभावना $rainPct%।",
                hinglish = "Abhi $place mein temperature ${fmt(temp)}°C hai (feels like ${fmt(feels)}°C), mausam $cond hai. Aaj max ${fmt(maxT)}°C aur min ${fmt(minT)}°C. Humidity $hum%, wind ${fmt(wind)} km/h, baarish ka chance $rainPct%."
            )
            true to msg
        }.getOrElse {
            false to "Could not parse weather data."
        }
    }

    private fun geocodeCity(city: String): Triple<String, Double, Double>? {
        val enc = URLEncoder.encode(city, "UTF-8")
        val req = Request.Builder()
            .url("https://geocoding-api.open-meteo.com/v1/search?name=$enc&count=1&language=en")
            .header("User-Agent", "VyomPersonalAgent/1.0")
            .build()
        return runCatching {
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@runCatching null
                val root = JSONObject(r.body?.string() ?: return@runCatching null)
                val first = root.optJSONArray("results")?.optJSONObject(0) ?: return@runCatching null
                Triple(first.optString("name", city), first.optDouble("latitude"), first.optDouble("longitude"))
            }
        }.getOrNull()
    }

    private fun detectLocationByIp(): Triple<String, Double, Double>? {
        val req = Request.Builder()
            .url("https://ipwho.is/")
            .header("User-Agent", "VyomPersonalAgent/1.0")
            .build()
        return runCatching {
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@runCatching null
                val json = JSONObject(r.body?.string() ?: return@runCatching null)
                if (!json.optBoolean("success", false)) return@runCatching null
                val city = json.optString("city").ifBlank { json.optString("region", "your area") }
                Triple(city, json.optDouble("latitude"), json.optDouble("longitude"))
            }
        }.getOrNull()
    }

    private fun fmt(v: Double): String = if (v.isNaN()) "--" else v.toInt().toString()

    private fun weatherCodeText(code: Int, lang: DetectedLanguage): String = when (code) {
        0 -> LanguageDetector.pick(lang, "clear sky", "साफ़ आसमान", "saaf aasman")
        1, 2 -> LanguageDetector.pick(lang, "partly cloudy", "हल्के बादल", "halke badal")
        3 -> LanguageDetector.pick(lang, "cloudy", "बादल छाए हुए", "badal chhaye hue")
        45, 48 -> LanguageDetector.pick(lang, "foggy", "कोहरा", "kohra")
        51, 53, 55, 56, 57 -> LanguageDetector.pick(lang, "light drizzle", "हल्की बूंदाबांदी", "halki boondabandi")
        61, 63, 65, 66, 67 -> LanguageDetector.pick(lang, "rain", "बारिश", "baarish")
        71, 73, 75, 77 -> LanguageDetector.pick(lang, "snow", "बर्फबारी", "barfbari")
        80, 81, 82 -> LanguageDetector.pick(lang, "rain showers", "तेज़ बारिश", "tez baarish")
        95, 96, 99 -> LanguageDetector.pick(lang, "thunderstorm", "आंधी-तूफान", "aandhi-toofan")
        else -> LanguageDetector.pick(lang, "pleasant weather", "सामान्य मौसम", "normal mausam")
    }

    // --- LIVE NEWS (Google News RSS — zero API key, India Hindi & English) ---

    suspend fun getNews(topic: String?, lang: DetectedLanguage): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val hl = if (lang == DetectedLanguage.HINDI) "hi" else "en-IN"
        val ceid = if (lang == DetectedLanguage.HINDI) "IN:hi" else "IN:en"
        val url = if (!topic.isNullOrBlank()) {
            val enc = URLEncoder.encode(topic.trim(), "UTF-8")
            "https://news.google.com/rss/search?q=$enc&hl=$hl&gl=IN&ceid=$ceid"
        } else {
            "https://news.google.com/rss?hl=$hl&gl=IN&ceid=$ceid"
        }

        val req = Request.Builder().url(url).header("User-Agent", "VyomPersonalAgent/1.0").build()
        val xml = runCatching {
            http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
        }.getOrNull() ?: return@withContext false to LanguageDetector.pick(
            lang,
            en = "Couldn't fetch latest news right now. Check your internet.",
            hi = "अभी ताज़ा खबरें नहीं मिल सकीं। इंटरनेट चेक करें।",
            hinglish = "Abhi news nahi mil paayi. Internet check karo."
        )

        // Extract top 5 <item><title>...</title> headlines cleanly
        val headlines = Regex("<item>.*?<title>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</title>", setOf(RegexOption.DOT_MATCHES_ALL))
            .findAll(xml)
            .map { it.groupValues[1].replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").substringBeforeLast(" - ").trim() }
            .filter { it.isNotBlank() }
            .take(5)
            .toList()

        if (headlines.isEmpty()) {
            return@withContext false to "No headlines found for that topic."
        }

        val header = if (topic.isNullOrBlank()) {
            LanguageDetector.pick(lang, "Top headlines:", "आज की मुख्य खबरें:", "Aaj ki top news:")
        } else {
            LanguageDetector.pick(lang, "Top news for $topic:", "$topic की खबरें:", "$topic ki top news:")
        }
        val body = headlines.mapIndexed { i, h -> "${i + 1}. $h" }.joinToString("\n")
        true to "$header\n$body"
    }

    // --- DUCKDUCKGO INSTANT ANSWER FALLBACK ---

    suspend fun fetchDuckDuckGoSummary(query: String): String? = withContext(Dispatchers.IO) {
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        val req = Request.Builder()
            .url("https://api.duckduckgo.com/?q=$enc&format=json&no_html=1&skip_disambig=1")
            .header("User-Agent", "VyomPersonalAgent/1.0")
            .build()
        runCatching {
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@runCatching null
                val j = JSONObject(r.body?.string() ?: return@runCatching null)
                val abs = j.optString("AbstractText").trim()
                if (abs.isNotBlank()) return@runCatching abs
                val ans = j.optString("Answer").trim()
                if (ans.isNotBlank()) return@runCatching ans
                val related = j.optJSONArray("RelatedTopics")?.optJSONObject(0)?.optString("Text")?.trim().orEmpty()
                related.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    // --- LIVE DATE & TIME ---

    fun getDateTime(lang: DetectedLanguage): String {
        val now = Date()
        val time = SimpleDateFormat("h:mm a", Locale.ENGLISH).format(now)
        val dateEn = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.ENGLISH).format(now)
        val dateHi = SimpleDateFormat("EEEE, d MMMM yyyy", Locale("hi", "IN")).format(now)
        return LanguageDetector.pick(
            lang,
            en = "It's $time on $dateEn.",
            hi = "अभी $time बजे हैं। आज $dateHi है।",
            hinglish = "Abhi $time baje hain. Aaj $dateEn hai."
        )
    }

    // --- SAFE CALCULATOR ---

    fun calculate(rawExpr: String, lang: DetectedLanguage): Pair<Boolean, String> {
        val norm = rawExpr.lowercase()
            .replace("plus", "+")
            .replace("jodo", "+")
            .replace("minus", "-")
            .replace("ghatao", "-")
            .replace("multiply by", "*")
            .replace("multiplied by", "*")
            .replace("into", "*")
            .replace("x", "*")
            .replace("×", "*")
            .replace("divided by", "/")
            .replace("divide by", "/")
            .replace("divide", "/")
            .replace("÷", "/")

        // Handle "15% of 2000" or "2000 ka 15%"
        Regex("(\\d+(?:\\.\\d+)?)\\s*%\\s*of\\s*(\\d+(?:\\.\\d+)?)").find(norm)?.let {
            val res = (it.groupValues[1].toDouble() / 100.0) * it.groupValues[2].toDouble()
            return true to formatMath(res, rawExpr, lang)
        }
        Regex("(\\d+(?:\\.\\d+)?)\\s*ka\\s*(\\d+(?:\\.\\d+)?)\\s*%").find(norm)?.let {
            val res = (it.groupValues[2].toDouble() / 100.0) * it.groupValues[1].toDouble()
            return true to formatMath(res, rawExpr, lang)
        }

        val cleaned = norm.replace(Regex("[^0-9+\\-*/().]"), "")
        if (cleaned.isBlank()) return false to "Couldn't read that math expression."

        return runCatching {
            val value = evalExpr(cleaned)
            true to formatMath(value, cleaned, lang)
        }.getOrElse {
            false to "Couldn't calculate \"$rawExpr\"."
        }
    }

    private fun formatMath(v: Double, expr: String, lang: DetectedLanguage): String {
        val df = DecimalFormat("#.####")
        val ans = df.format(v)
        return LanguageDetector.pick(lang, "$expr = $ans", "$expr का उत्तर $ans है", "$expr ka answer $ans hai")
    }

    private fun evalExpr(s: String): Double {
        var pos = -1
        var ch = 0
        fun nextChar() { ch = if (++pos < s.length) s[pos].code else -1 }
        fun eat(charToEat: Int): Boolean {
            while (ch == ' '.code) nextChar()
            if (ch == charToEat) { nextChar(); return true }
            return false
        }
        lateinit var parseExpression: () -> Double
        lateinit var parseTerm: () -> Double
        lateinit var parseFactor: () -> Double

        parseFactor = {
            if (eat('+'.code)) parseFactor()
            else if (eat('-'.code)) -parseFactor()
            else {
                var x: Double
                val startPos = pos
                if (eat('('.code)) {
                    x = parseExpression()
                    eat(')'.code)
                } else if (ch in '0'.code..'9'.code || ch == '.'.code) {
                    while (ch in '0'.code..'9'.code || ch == '.'.code) nextChar()
                    x = s.substring(startPos, pos).toDouble()
                } else {
                    throw IllegalArgumentException("Unexpected char")
                }
                x
            }
        }
        parseTerm = {
            var x = parseFactor()
            while (true) {
                when {
                    eat('*'.code) -> x *= parseFactor()
                    eat('/'.code) -> x /= parseFactor()
                    else -> break
                }
            }
            x
        }
        parseExpression = {
            var x = parseTerm()
            while (true) {
                when {
                    eat('+'.code) -> x += parseTerm()
                    eat('-'.code) -> x -= parseTerm()
                    else -> break
                }
            }
            x
        }
        nextChar()
        return parseExpression()
    }
}
