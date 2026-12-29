package com.vyom.agent.controllers

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Calendar
import java.util.concurrent.TimeUnit

class ProductivityController(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    fun addCalendarEvent(
        title: String,
        hour: Int?,
        minute: Int,
        dayOffset: Int,
        durationMin: Int,
        location: String?
    ): Boolean {
        val cal = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, dayOffset)
            if (hour != null) {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
            }
        }
        val start = cal.timeInMillis
        val end = start + durationMin * 60_000L
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
            if (!location.isNullOrBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun openCalendar(): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("content://com.android.calendar/time/${System.currentTimeMillis()}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun setAlarm(hour: Int, minute: Int, label: String?): Boolean {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label ?: "Vyom Alarm")
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun setTimer(seconds: Int, label: String?): Boolean {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
            putExtra(AlarmClock.EXTRA_MESSAGE, label ?: "Vyom Timer")
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    fun openMap(
        query: String,
        navigate: Boolean,
        lat: Double? = null,
        lon: Double? = null
    ): Boolean {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val uri = when {
            navigate -> Uri.parse("google.navigation:q=$encoded")
            lat != null && lon != null -> Uri.parse("geo:$lat,$lon?q=$encoded")
            else -> Uri.parse("geo:0,0?q=$encoded")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.google.android.apps.maps")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching { context.startActivity(intent); true }.getOrDefault(false)
        if (launched) return true

        // Fallback to any map / browser app
        val webUrl = if (lat != null && lon != null && !navigate) {
            "https://www.google.com/maps/search/$encoded/@$lat,$lon,14z"
        } else {
            "https://www.google.com/maps/search/?api=1&query=$encoded"
        }
        val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(fallback); true }.getOrDefault(false)
    }

    fun browse(urlOrQuery: String, youtube: Boolean): Boolean {
        val encoded = URLEncoder.encode(urlOrQuery, "UTF-8")
        val targetUrl = when {
            youtube -> "https://www.youtube.com/results?search_query=$encoded"
            urlOrQuery.startsWith("http://") || urlOrQuery.startsWith("https://") -> urlOrQuery
            Regex("^[a-zA-Z0-9-]+\\.[a-zA-Z]{2,}(/.*)?$").matches(urlOrQuery) -> "https://$urlOrQuery"
            else -> "https://www.google.com/search?q=$encoded"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    suspend fun fetchWikipediaSummary(query: String, preferHindi: Boolean): String? = withContext(Dispatchers.IO) {
        val langHost = if (preferHindi) "hi" else "en"
        val encoded = URLEncoder.encode(query.trim().replace(' ', '_'), "UTF-8")
        val req = Request.Builder()
            .url("https://$langHost.wikipedia.org/api/rest_v1/page/summary/$encoded")
            .header("User-Agent", "VyomPersonalAgent/1.0")
            .build()

        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val json = JSONObject(resp.body?.string() ?: return@runCatching null)
                json.optString("extract").takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }
}
