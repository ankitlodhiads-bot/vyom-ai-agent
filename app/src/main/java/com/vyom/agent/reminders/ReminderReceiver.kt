package com.vyom.agent.reminders

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.vyom.agent.R
import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.ui.MainActivity
import com.vyom.agent.widget.VyomWidgetProvider

class ReminderReceiver : BroadcastReceiver() {

    companion object {
        const val CHANNEL_ID = "vyom_reminders_channel"
        const val ACTION_MARK_DONE = "com.vyom.agent.ACTION_REMINDER_DONE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(ReminderScheduler.EXTRA_ID, -1L)
        val kind = intent.getStringExtra(ReminderScheduler.EXTRA_KIND) ?: ReminderScheduler.KIND_TASK
        val title = intent.getStringExtra(ReminderScheduler.EXTRA_TITLE) ?: "Reminder"
        val time24 = intent.getStringExtra(ReminderScheduler.EXTRA_TIME)
        val notifId = (if (kind == ReminderScheduler.KIND_HABIT) 7000 else 9000) + (id.toInt() and 0x0FFF)

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (intent.action == ACTION_MARK_DONE && id >= 0) {
            val db = VyomDatabase(context)
            if (kind == ReminderScheduler.KIND_HABIT) {
                val h = db.getHabitById(id)
                if (h != null && !h.completedToday) db.toggleHabit(id)
            } else {
                val t = db.getTaskById(id)
                if (t != null && !t.isDone) db.toggleTask(id)
                ReminderScheduler.cancel(context, kind, id)
            }
            VyomWidgetProvider.refreshAll(context)
            nm.cancel(notifId)
            return
        }

        ensureChannel(nm)

        // Open Vyom Planner when tapping reminder notification
        val openIntent = Intent(context, MainActivity::class.java).apply {
            putExtra(VyomWidgetProvider.EXTRA_OPEN_TAB, VyomWidgetProvider.TAB_PLANNER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPi = PendingIntent.getActivity(
            context, notifId, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val doneIntent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_MARK_DONE
            putExtra(ReminderScheduler.EXTRA_ID, id)
            putExtra(ReminderScheduler.EXTRA_KIND, kind)
        }
        val donePi = PendingIntent.getBroadcast(
            context, notifId + 100, doneIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val label = if (kind == ReminderScheduler.KIND_HABIT) "Habit Reminder" else "Task Reminder"
        val timeLabel = ReminderTimeParser.format12h(time24)
        val body = if (timeLabel.isNotBlank()) "Time for: $title ($timeLabel)" else "Time for: $title"

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_check)
            .setContentTitle("⏰ Vyom $label")
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .addAction(0, "Mark Done", donePi)
            .build()

        nm.notify(notifId, notif)

        // Daily repeat for Habits!
        if (kind == ReminderScheduler.KIND_HABIT && id >= 0 && !time24.isNullOrBlank()) {
            val (h, m) = ReminderTimeParser.parse24h(time24) ?: return
            ReminderScheduler.schedule(context, kind, id, title, h, m, forceTomorrow = true)
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Vyom Habits & Tasks Reminders",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifies you on time for your scheduled habits and tasks"
                    enableVibration(true)
                }
            )
        }
    }
}
