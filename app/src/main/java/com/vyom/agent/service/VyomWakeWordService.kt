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
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vyom.agent.R
import com.vyom.agent.core.VyomOrchestrator
import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.data.VyomPrefs
import com.vyom.agent.model.DetectedLanguage
import com.vyom.agent.model.LanguageMode
import com.vyom.agent.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class VyomWakeWordService : Service(), TextToSpeech.OnInitListener {

    companion object {
        private const val CHANNEL_ID = "vyom_wake_channel"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_STOP = "com.vyom.agent.ACTION_STOP_WAKE"

        @Volatile
        var instance: VyomWakeWordService? = null
            private set

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastHeardText: String = ""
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
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var destroyed = false
    private var pausedForOverlay = false
    private var awaitingFollowUp = false
    private var handledCurrentCycle = false
    private var lastTriggerMs = 0L
    private var consecutiveErrors = 0
    private var cycleCount = 0

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = VyomPrefs(this)
        db = VyomDatabase(this)
        orchestrator = VyomOrchestrator(this, db, prefs)
        tts = TextToSpeech(this, this)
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
        scheduleListen(delayMs = 200)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun pauseForOverlay() {
        pausedForOverlay = true
        awaitingFollowUp = false
        handler.removeCallbacksAndMessages(null)
        handler.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    fun resumeAfterOverlay() {
        if (!pausedForOverlay) return
        pausedForOverlay = false
        scheduleListen(delayMs = 500L)
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        instance = null
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        tts?.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun scheduleListen(delayMs: Long) {
        if (destroyed || pausedForOverlay || !prefs.wakeWordEnabled) return
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ startListeningCycle() }, delayMs)
    }

    private fun nextLocale(): String {
        return when (prefs.languageMode) {
            LanguageMode.ENGLISH -> "en-IN"
            LanguageMode.HINDI -> "hi-IN"
            LanguageMode.HINGLISH -> "en-IN"
            LanguageMode.AUTO -> if (cycleCount % 2 == 0) "en-IN" else "hi-IN"
        }
    }

    private fun startListeningCycle() {
        if (destroyed || pausedForOverlay || !prefs.wakeWordEnabled) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

        handledCurrentCycle = false
        cycleCount++

        runCatching {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (awaitingFollowUp) {
                            VyomFloatingService.instance?.showListeningHint("Bolo, sun raha hoon…")
                        }
                    }
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit

                    override fun onError(error: Int) {
                        if (handledCurrentCycle) return
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            updateNotification("Mic permission missing — wake word paused")
                            prefs.wakeWordEnabled = false
                            stopSelf()
                            return
                        }
                        if (awaitingFollowUp) {
                            awaitingFollowUp = false
                            VyomFloatingService.instance?.setIdleState()
                        }
                        consecutiveErrors++
                        val backoff = when (error) {
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                            SpeechRecognizer.ERROR_AUDIO -> 1800L
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 250L
                            else -> (800L * consecutiveErrors.coerceAtMost(4))
                        }
                        scheduleListen(backoff)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (handledCurrentCycle || awaitingFollowUp) return
                        val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val first = partials.firstOrNull().orEmpty()
                        if (first.isNotBlank()) lastHeardText = first

                        // Trigger immediately on bare wake word from partial results (don't cut off one-shot commands!)
                        val match = partials.asSequence()
                            .map { WakeWordMatcher.match(it, prefs.wakeWordsCsv) }
                            .firstOrNull { it.matched && it.trailingCommand.isNullOrBlank() }

                        if (match != null && allowTrigger()) {
                            handledCurrentCycle = true
                            runCatching { recognizer?.stopListening() }
                            onBareWakeDetected()
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        if (handledCurrentCycle) return
                        consecutiveErrors = 0
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        matches.firstOrNull()?.takeIf { it.isNotBlank() }?.let { lastHeardText = it }
                        handleCandidates(matches)
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, nextLocale())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            }
            recognizer?.startListening(intent)
        }.onFailure {
            scheduleListen(2000L)
        }
    }

    private fun allowTrigger(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastTriggerMs < 2200L) return false
        lastTriggerMs = now
        return true
    }

    private fun handleCandidates(candidates: List<String>) {
        if (awaitingFollowUp) {
            awaitingFollowUp = false
            val command = candidates.firstOrNull { it.isNotBlank() }
            if (!command.isNullOrBlank()) {
                handledCurrentCycle = true
                runBackgroundCommand(command)
            } else {
                VyomFloatingService.instance?.setIdleState()
                scheduleListen(300L)
            }
            return
        }

        val wakeCsv = prefs.wakeWordsCsv
        val match = candidates.asSequence()
            .map { WakeWordMatcher.match(it, wakeCsv) }
            .firstOrNull { it.matched }

        if (match == null) {
            scheduleListen(250L)
            return
        }
        if (!allowTrigger()) {
            scheduleListen(600L)
            return
        }

        handledCurrentCycle = true
        val trailing = match.trailingCommand
        if (!trailing.isNullOrBlank()) {
            runBackgroundCommand(trailing)
        } else {
            onBareWakeDetected()
        }
    }

    private fun onBareWakeDetected() {
        if (Settings.canDrawOverlays(this) && prefs.floatingBubbleEnabled) {
            if (!VyomFloatingService.isRunning) {
                VyomFloatingService.start(this, "Haan bolo, sun raha hoon…")
            } else {
                VyomFloatingService.instance?.showListeningHint("Haan bolo, sun raha hoon…")
            }
            awaitingFollowUp = true
            updateNotification("Heard wake word — listening for command…")
            scheduleListen(200L)
        } else {
            updateNotification("Heard wake word — opening Vyom")
            val launch = Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_VOICE_COMMAND
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(launch)
            scheduleListen(3500L)
        }
    }

    private fun runBackgroundCommand(command: String) {
        if (VyomOrchestrator.isEndConversationPhrase(command)) {
            tts?.stop()
            VyomFloatingService.instance?.setIdleState()
            updateNotification("Stopped speaking — listening for \"Hey Vyom\"")
            scheduleListen(600L)
            return
        }
        updateNotification("Running: \"$command\"")
        VyomFloatingService.instance?.showStatus("“$command”", autoHideMs = 0L)
        serviceScope.launch {
            val res = orchestrator.handleCommand(command)
            updateNotification("Vyom: ${res.reply.take(60)}")
            if (prefs.speakReplies && ttsReady) {
                VyomFloatingService.instance?.showSpeakingHint(res.reply)
                speak(res.reply, res.language)
            } else {
                VyomFloatingService.instance?.showStatus(res.reply, autoHideMs = 4000L)
                scheduleListen(1500L)
            }
        }
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    handler.post {
                        VyomFloatingService.instance?.setIdleState()
                        scheduleListen(400L)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    handler.post {
                        VyomFloatingService.instance?.setIdleState()
                        scheduleListen(500L)
                    }
                }
            })
        }
    }

    private fun speak(text: String, lang: DetectedLanguage) {
        val persona = prefs.selectedPersona
        val locale = when (lang) {
            DetectedLanguage.HINDI -> Locale("hi", "IN")
            DetectedLanguage.HINGLISH, DetectedLanguage.ENGLISH -> Locale("en", "IN")
        }
        tts?.language = locale
        tts?.setPitch(persona.ttsPitch)
        tts?.setSpeechRate(persona.ttsRate)
        val clean = text.replace(Regex("[*#`_]+"), "").replace(Regex("\\s+"), " ").trim()
        val maxLen = persona.ttsMaxChars
        val short = if (clean.length > maxLen) clean.take(maxLen) else clean
        tts?.speak(short, TextToSpeech.QUEUE_FLUSH, null, "vyom_wake_${System.currentTimeMillis()}")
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
