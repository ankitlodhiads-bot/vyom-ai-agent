package com.vyom.agent.service

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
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
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vyom.agent.R
import com.vyom.agent.core.VyomOrchestrator
import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.data.VyomPrefs
import com.vyom.agent.model.DetectedLanguage
import com.vyom.agent.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class VyomFloatingService : Service(), TextToSpeech.OnInitListener {

    companion object {
        private const val CHANNEL_ID = "vyom_floating_channel"
        private const val NOTIFICATION_ID = 4105
        const val ACTION_STOP = "com.vyom.agent.ACTION_STOP_FLOATING"
        const val ACTION_LISTEN = "com.vyom.agent.ACTION_FLOATING_LISTEN"

        @Volatile
        var instance: VyomFloatingService? = null
            private set

        val isRunning: Boolean
            get() = instance != null

        fun start(context: Context, initialStatus: String? = null) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, VyomFloatingService::class.java).apply {
                if (!initialStatus.isNullOrBlank()) putExtra("initial_status", initialStatus)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VyomFloatingService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var windowManager: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var overlayView: LinearLayout
    private lateinit var statusPill: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var btnClose: TextView
    private lateinit var orb: FrameLayout

    private lateinit var prefs: VyomPrefs
    private lateinit var db: VyomDatabase
    private lateinit var orchestrator: VyomOrchestrator

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pulseAnimator: ObjectAnimator? = null
    private var isListening = false
    private var isSpeaking = false
    private var dockedRight = true
    private var hidePillRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = VyomPrefs(this)
        db = VyomDatabase(this)
        orchestrator = VyomOrchestrator(this, db, prefs)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        tts = TextToSpeech(this, this)

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        setupOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LISTEN -> {
                startListening()
            }
            else -> {
                intent?.getStringExtra("initial_status")?.let { showStatus(it, autoHideMs = 3200L) }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun setupOverlay() {
        val inflater = LayoutInflater.from(this)
        overlayView = inflater.inflate(R.layout.vyom_floating_bubble, null) as LinearLayout
        statusPill = overlayView.findViewById(R.id.floatingStatusPill)
        tvStatus = overlayView.findViewById(R.id.tvFloatingText)
        btnClose = overlayView.findViewById(R.id.btnFloatingClose)
        orb = overlayView.findViewById(R.id.floatingOrb)

        val dm = resources.displayMetrics
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dm.widthPixels - dp(68)
            y = (dm.heightPixels * 0.36f).toInt()
        }

        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            orb,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.16f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.16f, 1f)
        ).apply {
            duration = 850
            repeatCount = ObjectAnimator.INFINITE
        }

        btnClose.setOnClickListener { stopSelf() }

        // Handle drag-to-move + edge snap + tap-to-listen + long-press-to-open-app
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        var longPressTriggered = false
        val longPressRunnable = Runnable {
            if (!moved) {
                longPressTriggered = true
                if (statusPill.visibility == View.VISIBLE) {
                    val open = Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    startActivity(open)
                } else {
                    showStatus("Tap orb to speak • Tap ✕ to hide", autoHideMs = 4500L)
                }
            }
        }

        orb.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    longPressTriggered = false
                    handler.postDelayed(longPressRunnable, 550L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    params.x = startX + dx
                    params.y = (startY + dy).coerceIn(dp(40), resources.displayMetrics.heightPixels - dp(120))
                    runCatching { windowManager.updateViewLayout(overlayView, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressTriggered) {
                        onOrbTap()
                    } else if (moved) {
                        snapToNearestEdge()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(overlayView, params)
    }

    private fun snapToNearestEdge() {
        val w = resources.displayMetrics.widthPixels
        val isRight = (params.x + orb.width / 2) >= w / 2
        params.x = if (isRight) w - overlayView.width.coerceAtLeast(dp(64)) else 0
        if (isRight != dockedRight) {
            dockedRight = isRight
            overlayView.removeAllViews()
            val lp = statusPill.layoutParams as LinearLayout.LayoutParams
            if (dockedRight) {
                lp.marginEnd = dp(6)
                lp.marginStart = 0
                statusPill.layoutParams = lp
                overlayView.addView(statusPill)
                overlayView.addView(orb)
            } else {
                lp.marginStart = dp(6)
                lp.marginEnd = 0
                statusPill.layoutParams = lp
                overlayView.addView(orb)
                overlayView.addView(statusPill)
            }
        }
        runCatching { windowManager.updateViewLayout(overlayView, params) }
    }

    private fun onOrbTap() {
        when {
            isSpeaking -> {
                tts?.stop()
                setIdleState()
            }
            isListening -> {
                speechRecognizer?.stopListening()
                setIdleState()
                VyomWakeWordService.instance?.resumeAfterOverlay()
            }
            else -> startListening()
        }
    }

    private fun startListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            showStatus("Mic permission needed — open Vyom", autoHideMs = 3500L)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showStatus("Voice recognition unavailable", autoHideMs = 3000L)
            return
        }

        // Pause wake-word mic briefly so Android doesn't hit ERROR_RECOGNIZER_BUSY
        VyomWakeWordService.instance?.pauseForOverlay()

        if (isSpeaking) tts?.stop()
        isSpeaking = false
        isListening = true
        setOrbVisual(state = "LISTENING")
        showStatus("Sun raha hoon…", autoHideMs = 0L)

        runCatching {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() {
                        showStatus("Thinking…", autoHideMs = 0L)
                    }
                    override fun onError(error: Int) {
                        isListening = false
                        setOrbVisual("IDLE")
                        hidePillLater(1200L)
                        VyomWakeWordService.instance?.resumeAfterOverlay()
                    }
                    override fun onResults(results: Bundle?) {
                        isListening = false
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (spoken.isNullOrBlank()) {
                            setOrbVisual("IDLE")
                            hidePillLater(900L)
                            VyomWakeWordService.instance?.resumeAfterOverlay()
                            return
                        }
                        executeFloatingCommand(spoken)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (!partial.isNullOrBlank()) showStatus("“$partial”", autoHideMs = 0L)
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.languageMode.speechLocale)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            speechRecognizer?.startListening(intent)
        }.onFailure {
            isListening = false
            setOrbVisual("IDLE")
            VyomWakeWordService.instance?.resumeAfterOverlay()
        }
    }

    private fun executeFloatingCommand(command: String) {
        if (VyomOrchestrator.isEndConversationPhrase(command)) {
            tts?.stop()
            isSpeaking = false
            setOrbVisual("IDLE")
            showStatus("Stopped — tap orb anytime", autoHideMs = 2000L)
            VyomWakeWordService.instance?.resumeAfterOverlay()
            return
        }
        showStatus("“$command”", autoHideMs = 0L)
        serviceScope.launch {
            val res = orchestrator.handleCommand(command)
            showStatus(res.reply, autoHideMs = 4200L)
            if (prefs.speakReplies && ttsReady) {
                speak(res.reply, res.language)
            } else {
                setOrbVisual("IDLE")
                VyomWakeWordService.instance?.resumeAfterOverlay()
            }
        }
    }

    fun showListeningHint(text: String) {
        handler.post {
            setOrbVisual("LISTENING")
            showStatus(text, autoHideMs = 0L)
        }
    }

    fun showSpeakingHint(text: String) {
        handler.post {
            isSpeaking = true
            setOrbVisual("SPEAKING")
            showStatus(text, autoHideMs = 4500L)
        }
    }

    fun showStatus(text: String, autoHideMs: Long = 3500L) {
        handler.post {
            hidePillRunnable?.let { handler.removeCallbacks(it) }
            tvStatus.text = text
            statusPill.visibility = View.VISIBLE
            // Keep right-docked bubble pinned neatly against the right screen edge as pill expands
            if (dockedRight) {
                overlayView.post {
                    val w = resources.displayMetrics.widthPixels
                    params.x = (w - overlayView.width).coerceAtLeast(0)
                    runCatching { windowManager.updateViewLayout(overlayView, params) }
                }
            }
            if (autoHideMs > 0L) hidePillLater(autoHideMs)
        }
    }

    fun setIdleState() {
        handler.post {
            isListening = false
            isSpeaking = false
            setOrbVisual("IDLE")
            hidePillLater(1500L)
        }
    }

    private fun hidePillLater(delayMs: Long) {
        hidePillRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            statusPill.visibility = View.GONE
            if (dockedRight) {
                overlayView.post {
                    val w = resources.displayMetrics.widthPixels
                    params.x = (w - overlayView.width.coerceAtLeast(dp(60))).coerceAtLeast(0)
                    runCatching { windowManager.updateViewLayout(overlayView, params) }
                }
            }
        }
        hidePillRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun setOrbVisual(state: String) {
        when (state) {
            "LISTENING" -> {
                orb.setBackgroundResource(R.drawable.bg_voice_orb_active)
                pulseAnimator?.start()
            }
            "SPEAKING" -> {
                orb.setBackgroundResource(R.drawable.bg_voice_orb_speaking)
                pulseAnimator?.start()
            }
            else -> {
                orb.setBackgroundResource(R.drawable.bg_voice_orb)
                pulseAnimator?.cancel()
                orb.scaleX = 1f
                orb.scaleY = 1f
            }
        }
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    handler.post {
                        isSpeaking = true
                        setOrbVisual("SPEAKING")
                    }
                }
                override fun onDone(utteranceId: String?) {
                    handler.post {
                        isSpeaking = false
                        setOrbVisual("IDLE")
                        VyomWakeWordService.instance?.resumeAfterOverlay()
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    handler.post {
                        isSpeaking = false
                        setOrbVisual("IDLE")
                        VyomWakeWordService.instance?.resumeAfterOverlay()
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
        tts?.speak(short, TextToSpeech.QUEUE_FLUSH, null, "vyom_float_${System.currentTimeMillis()}")
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Vyom Floating Bubble", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows the side bubble over other apps for follow-up voice commands"
                    setShowBadge(false)
                }
            )
        }
    }

    private fun buildNotification(): Notification {
        val stopPi = PendingIntent.getService(
            this, 302,
            Intent(this, VyomFloatingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Vyom Bubble Active")
            .setContentText("Tap the side orb anytime over any app")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Hide", stopPi)
            .build()
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        speechRecognizer?.destroy()
        tts?.shutdown()
        pulseAnimator?.cancel()
        runCatching { windowManager.removeView(overlayView) }
        serviceScope.cancel()
        super.onDestroy()
    }
}
