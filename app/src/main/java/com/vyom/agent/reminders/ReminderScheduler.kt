package com.vyom.agent.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.vyom.agent.data.VyomDatabase
import java.util.Calendar

object ReminderScheduler {

    const val KIND_HABIT = "habit"
    const val KIND_TASK = "task"
    const val EXTRA_ID = "reminder_id"
    const val EXTRA_KIND = "reminder_kind"
    const val EXTRA_TITLE = "reminder_title"
    const val EXTRA_TIME = "reminder_time"

    private fun requestCode(kind: String, id: Long): Int {
        val offset = if (kind == KIND_HABIT) 10_000 else 50_000
        return offset + (id % 30_000).toInt()
    }

    fun scheduleHabit(context: Context, id: Long, title: String, time24: String?) {
        val (hour, minute) = ReminderTimeParser.parse24h(time24) ?: return
        schedule(context, KIND_HABIT, id, title, hour, minute, forceTomorrow = false)
    }

    fun scheduleTask(context: Context, id: Long, title: String, time24: String?) {
        val (hour, minute) = ReminderTimeParser.parse24h(time24) ?: return
        schedule(context, KIND_TASK, id, title, hour, minute, forceTomorrow = false)
    }

    fun schedule(
        context: Context,
        kind: String,
        id: Long,
        title: String,
        hour: Int,
        minute: Int,
        forceTomorrow: Boolean = false
    ) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (forceTomorrow || timeInMillis <= System.currentTimeMillis() + 5_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }

        val intent = Intent(context, ReminderReceiver::class.java).apply {
            putExtra(EXTRA_ID, id)
            putExtra(EXTRA_KIND, kind)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_TIME, ReminderTimeParser.format24h(hour, minute))
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode(kind, id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        runCatching {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            }
        }
    }

    fun cancel(context: Context, kind: String, id: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ReminderReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode(kind, id),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        am.cancel(pi)
        pi.cancel()
    }

    fun rescheduleAll(context: Context) {
        val db = VyomDatabase(context)
        db.getHabits().forEach { h ->
            if (!h.reminderTime.isNullOrBlank()) {
                scheduleHabit(context, h.id, h.title, h.reminderTime)
            }
        }
        db.getTasks().forEach { t ->
            if (!t.isDone && !t.reminderTime.isNullOrBlank()) {
                scheduleTask(context, t.id, t.title, t.reminderTime)
            }
        }
    }
}
