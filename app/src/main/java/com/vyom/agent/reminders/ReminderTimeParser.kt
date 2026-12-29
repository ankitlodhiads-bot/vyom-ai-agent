package com.vyom.agent.reminders

/**
 * Pure Kotlin helper for extracting reminder times from Habit / Task titles
 * in English, Hindi (Devanagari), or Hinglish.
 */
object ReminderTimeParser {

    fun extractHourMinute(text: String): Pair<Int, Int>? {
        val lower = text.lowercase()
        val m = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.|baje|बजे)?").find(lower) ?: return null
        val rawNum = m.groupValues[1].toIntOrNull() ?: return null
        val hasMinutes = m.groupValues[2].isNotEmpty()
        val suffix = m.groupValues[3]
        val hasDayCue = lower.contains("morning") || lower.contains("subah") || lower.contains("सुबह") ||
            lower.contains("evening") || lower.contains("shaam") || lower.contains("शाम") ||
            lower.contains("night") || lower.contains("raat") || lower.contains("रात") ||
            lower.contains("afternoon") || lower.contains("dopahar") || lower.contains("दोपहर")

        // Avoid treating standalone numbers like "Drink 3L water" or "Read 20 pages" as clock times
        if (!hasMinutes && suffix.isBlank() && !hasDayCue && !lower.contains(" at ")) {
            return null
        }

        var hour = rawNum
        val minute = (m.groupValues[2].toIntOrNull() ?: 0).coerceIn(0, 59)
        val isPm = suffix.startsWith("p") || lower.contains("evening") || lower.contains("shaam") ||
            lower.contains("night") || lower.contains("raat") || lower.contains("afternoon") ||
            lower.contains("dopahar") || lower.contains("शाम") || lower.contains("रात") || lower.contains("दोपहर")
        val isAm = suffix.startsWith("a") || lower.contains("morning") || lower.contains("subah") || lower.contains("सुबह")

        if (isPm && hour in 1..11) hour += 12
        if (isAm && hour == 12) hour = 0
        if (hour !in 0..23) return null
        return hour to minute
    }

    fun format24h(hour: Int, minute: Int): String = String.format("%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))

    fun parse24h(timeStr: String?): Pair<Int, Int>? {
        if (timeStr.isNullOrBlank()) return null
        val m = Regex("^(\\d{1,2}):(\\d{2})$").find(timeStr.trim()) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || min !in 0..59) return null
        return h to min
    }

    fun format12h(timeStr: String?): String {
        val (h, min) = parse24h(timeStr) ?: return timeStr.orEmpty()
        val amPm = if (h >= 12) "PM" else "AM"
        val h12 = when {
            h == 0 -> 12
            h > 12 -> h - 12
            else -> h
        }
        return String.format("%d:%02d %s", h12, min, amPm)
    }
}
