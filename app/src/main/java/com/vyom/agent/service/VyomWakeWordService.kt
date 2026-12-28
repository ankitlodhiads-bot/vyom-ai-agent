package com.vyom.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vyom.agent.R
import com.vyom.agent.core.VyomOrchestrator
import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.data.VyomPrefs
import com.vyom.agent.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class VyomWakeWordService : Service() {

    companion object {
        private const val CHANNEL_ID = "vyom_wake_channel"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_STOP = "com.vyom.agent.ACTION_STOP_WAKE"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, VyomWakeWordService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VyomWakeWordService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: VyomPrefs
    private lateinit var db: VyomDatabase
    private lateinit var orchestrator: VyomOrchestrator
    private var recognizer: SpeechRecognizer? = null
    private var destroyed = false
    private var consecutiveErrors = 0

    override fun onCreate() {
        super.onCreate()
        prefs = VyomPrefs(this)
        db = VyomDatabase(this)
        orchestrator = VyomOrchestrator(this, db, prefs)
        createNotificationChannel()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            prefs.wakeWordEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification("Listening for \"Hey Vyom\"…"))
        scheduleListen(delayMs = 250)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun scheduleListen(delayMs: Long) {
        if (destroyed || !prefs.wakeWordEnabled) return
        handler.postDelayed({ startListeningCycle() }, delayMs)
    }

    private fun startListeningCycle() {
        if (destroyed || !prefs.wakeWordEnabled) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

        runCatching {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit

                    override fun onError(error: Int) {
                        consecutiveErrors++
                        // Gentle backoff so silent rooms or transient mic contention don't churn battery
                        val backoff = when (error) {
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                            SpeechRecognizer.ERROR_AUDIO -> 2500L
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 500L
                            else -> (1000L * consecutiveErrors.coerceAtMost(5))
                        }
                        scheduleListen(backoff)
                    }

                    override fun onResults(results: Bundle?) {
                        consecutiveErrors = 0
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        handleCandidates(matches)
                    }

                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.languageMode.speechLocale)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            recognizer?.startListening(intent)
        }.onFailure {
            scheduleListen(3000L)
        }
    }

    private fun handleCandidates(candidates: List<String>) {
        val wakeCsv = prefs.wakeWordsCsv
        val match = candidates.asSequence()
            .map { WakeWordMatcher.match(it, wakeCsv) }
            .firstOrNull { it.matched }

        if (match == null) {
            scheduleListen(350L)
            return
        }

        val trailing = match.trailingCommand
        if (!trailing.isNullOrBlank()) {
            // One-shot command right after wake word! e.g. "Hey Vyom torch jalao"
            updateNotification("Running: \"$trailing\"")
            serviceScope.launch {
                val res = orchestrator.handleCommand(trailing)
                updateNotification("Vyom: ${res.reply.take(60)}")
                scheduleListen(2200L)
            }
        } else {
            // Only wake word heard — open Vyom straight into interactive voice orb mode
            updateNotification("Heard wake word — opening Vyom")
            val launch = Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_VOICE_COMMAND
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(launch)
            scheduleListen(4000L)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Vyom Wake Word",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Vyom listening for your custom wake phrase"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateNotification(status: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(status))
    }

    private fun buildNotification(status: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 201,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 202,
            Intent(this, VyomWakeWordService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Vyom Wake Word Active")
            .setContentText(status)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }
}
