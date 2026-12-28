package com.vyom.agent.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.widget.RemoteViews
import com.vyom.agent.R
import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.data.VyomPrefs
import com.vyom.agent.ui.MainActivity

class VyomWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_TOGGLE_TORCH = "com.vyom.agent.ACTION_WIDGET_TORCH"
        const val ACTION_REFRESH = "com.vyom.agent.ACTION_WIDGET_REFRESH"
        const val EXTRA_OPEN_TAB = "open_tab"
        const val TAB_PLANNER = "planner"

        @Volatile
        private var widgetTorchOn = false

        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, VyomWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidget(context, mgr, id)
            }
        }

        private fun updateWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val db = VyomDatabase(context)
            val prefs = VyomPrefs(context)
            val habits = db.getHabits()
            val habitsDone = habits.count { it.completedToday }
            val pendingTasks = db.getTasks().count { !it.isDone }

            val views = RemoteViews(context.packageName, R.layout.vyom_widget)
            views.setTextViewText(
                R.id.tvWidgetStats,
                "Habits $habitsDone/${habits.size} • Tasks $pendingTasks left"
            )
            views.setTextViewText(
                R.id.tvWidgetWakeBadge,
                if (prefs.wakeWordEnabled) "Wake ON" else "EN · हिं"
            )
            views.setTextViewText(
                R.id.btnWidgetTorch,
                if (widgetTorchOn) "Torch ON" else "Torch"
            )

            // Mic orb launches MainActivity straight into voice listening
            val voiceIntent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VOICE_COMMAND
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val voicePi = PendingIntent.getActivity(
                context, 101, voiceIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetMic, voicePi)

            // Planner shortcut opens Habits & Tasks tab
            val plannerIntent = Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_OPEN_TAB, TAB_PLANNER)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val plannerPi = PendingIntent.getActivity(
                context, 102, plannerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetPlanner, plannerPi)
            views.setOnClickPendingIntent(R.id.widgetInfoArea, plannerPi)

            // Quick torch toggle broadcast
            val torchIntent = Intent(context, VyomWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE_TORCH
            }
            val torchPi = PendingIntent.getBroadcast(
                context, 103, torchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetTorch, torchPi)

            mgr.updateAppWidget(widgetId, views)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateWidget(context, appWidgetManager, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_TOGGLE_TORCH -> {
                toggleTorch(context)
                refreshAll(context)
            }
            ACTION_REFRESH -> refreshAll(context)
        }
    }

    private fun toggleTorch(context: Context) {
        runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return
            widgetTorchOn = !widgetTorchOn
            cm.setTorchMode(camId, widgetTorchOn)
        }
    }
}
