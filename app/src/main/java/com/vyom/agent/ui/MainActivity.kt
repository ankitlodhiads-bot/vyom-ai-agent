package com.vyom.agent.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.vyom.agent.R
import com.vyom.agent.core.LanguageDetector
import com.vyom.agent.core.VyomOrchestrator
import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.data.VyomPrefs
import com.vyom.agent.databinding.ActivityMainBinding
import com.vyom.agent.model.ChatMessage
import com.vyom.agent.model.DetectedLanguage
import com.vyom.agent.model.LanguageMode
import com.vyom.agent.model.VyomPersona
import com.vyom.agent.reminders.ReminderScheduler
import com.vyom.agent.reminders.ReminderTimeParser
import com.vyom.agent.service.VyomAccessibilityService
import com.vyom.agent.service.VyomFloatingService
import com.vyom.agent.service.VyomWakeWordService
import com.vyom.agent.sync.CloudSyncManager
import com.vyom.agent.widget.VyomWidgetProvider
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var db: VyomDatabase
    private lateinit var prefs: VyomPrefs
    private lateinit var orchestrator: VyomOrchestrator
    private lateinit var cloudSync: CloudSyncManager
    private val chatAdapter = ChatAdapter()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isListening = false
    private var isSpeaking = false
    private var pausedWakeForMic = false
    private var liveSessionActive = false
    private var shouldReopenMicAfterTts = false
    private var consecutiveSilences = 0
    private var isActivityPaused = false
    private var autoListenRunnable: Runnable? = null
    private var pulseAnimator: ObjectAnimator? = null
    private var ambientGlowAnimator: ObjectAnimator? = null
    private var sideGlowAnimators: List<ObjectAnimator> = emptyList()
    private var waveAnimators: List<ObjectAnimator> = emptyList()
    private val personaViews = mutableMapOf<VyomPersona, View>()
    private var shouldResetToHome = false
    private var skipNextHomeReset = false

    private val runtimePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        db = VyomDatabase(this)
        prefs = VyomPrefs(this)
        orchestrator = VyomOrchestrator(this, db, prefs)
        cloudSync = CloudSyncManager(db, prefs)
        tts = TextToSpeech(this, this)

        setupPersonaStrip()
        setupChat()
        setupVoiceOrb()
        setupNavigation()
        setupPlanner()
        setupSettings()
        refreshEngineBadge()
        showHomeTab()
        updateAmbientGlow(active = false)
        runCatching { ReminderScheduler.rescheduleAll(this) }

        handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getStringExtra(VyomWidgetProvider.EXTRA_OPEN_TAB) != VyomWidgetProvider.TAB_PLANNER) {
            showHomeTab()
        }
        handleLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val openedPlanner = intent?.getStringExtra(VyomWidgetProvider.EXTRA_OPEN_TAB) == VyomWidgetProvider.TAB_PLANNER
        if (shouldResetToHome && !openedPlanner) {
            showHomeTab()
        }
        shouldResetToHome = false
    }

    override fun onStop() {
        super.onStop()
        if (!skipNextHomeReset) {
            shouldResetToHome = true
        }
        skipNextHomeReset = false
    }

    private fun showHomeTab() {
        binding.bottomNav.selectedItemId = R.id.nav_agent
        binding.tabAgent.visibility = View.VISIBLE
        binding.tabPlanner.visibility = View.GONE
        binding.tabSettings.visibility = View.GONE
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent?.getStringExtra(VyomWidgetProvider.EXTRA_OPEN_TAB) == VyomWidgetProvider.TAB_PLANNER) {
            binding.bottomNav.selectedItemId = R.id.nav_planner
            refreshPlannerLists()
        } else if (intent?.action == Intent.ACTION_VOICE_COMMAND) {
            showHomeTab()
            startVoiceListening()
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityPaused = false
        updateLiveToggleUi()
        updatePermissionStatus()
        updateWakeAndSyncStatus()
        refreshPlannerLists()
        refreshEngineBadge()
        VyomWidgetProvider.refreshAll(this)
    }

    override fun onPause() {
        super.onPause()
        isActivityPaused = true
        cancelLiveSession(stopTts = false)
    }

    private fun personaAvatarRes(persona: VyomPersona): Int = when (persona) {
        VyomPersona.VYOM -> R.drawable.model_vyom
        VyomPersona.EXTRAORDINARY -> R.drawable.model_extraordinary
        VyomPersona.CYBER -> R.drawable.model_cyber
        VyomPersona.SWIFT -> R.drawable.model_swift
        VyomPersona.GURU -> R.drawable.model_guru
    }

    private fun personaAccentHex(persona: VyomPersona): String = when (persona) {
        VyomPersona.VYOM -> "#6C8CFF"
        VyomPersona.EXTRAORDINARY -> "#38BDF8"
        VyomPersona.CYBER -> "#EC4899"
        VyomPersona.SWIFT -> "#A855F7"
        VyomPersona.GURU -> "#F59E0B"
    }

    private fun personaGlowRes(persona: VyomPersona): Int = when (persona) {
        VyomPersona.VYOM -> R.drawable.bg_ambient_vyom
        VyomPersona.EXTRAORDINARY -> R.drawable.bg_ambient_extraordinary
        VyomPersona.CYBER -> R.drawable.bg_ambient_cyber
        VyomPersona.SWIFT -> R.drawable.bg_ambient_swift
        VyomPersona.GURU -> R.drawable.bg_ambient_guru
    }

    private fun setupPersonaStrip() {
        val inflater = LayoutInflater.from(this)
        binding.personaStrip.removeAllViews()
        personaViews.clear()

        VyomPersona.entries.forEach { persona ->
            val pill = inflater.inflate(R.layout.item_persona_pill, binding.personaStrip, false)
            val thumb = pill.findViewById<ImageView>(R.id.ivThumb)
            val label = pill.findViewById<TextView>(R.id.tvPersonaName)
            thumb.setImageResource(personaAvatarRes(persona))
            label.text = persona.shortName
            pill.setOnClickListener {
                prefs.selectedPersona = persona
                applyPersonaUi(persona)
            }
            personaViews[persona] = pill
            binding.personaStrip.addView(pill)
        }

        // Tapping the big portrait cycles to the next AI model
        binding.cardActiveCore.setOnClickListener {
            val entries = VyomPersona.entries
            val next = entries[(entries.indexOf(prefs.selectedPersona) + 1) % entries.size]
            prefs.selectedPersona = next
            applyPersonaUi(next)
        }

        applyPersonaUi(prefs.selectedPersona)
    }

    private fun applyPersonaUi(persona: VyomPersona) {
        val accentColor = Color.parseColor(personaAccentHex(persona))
        val avatarRes = personaAvatarRes(persona)

        personaViews.forEach { (p, view) ->
            val selected = p == persona
            val label = view.findViewById<TextView>(R.id.tvPersonaName)
            val cardThumb = view.findViewById<MaterialCardView>(R.id.cardThumb)
            view.setBackgroundResource(if (selected) R.drawable.bg_persona_selected else R.drawable.bg_card)
            label.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.vyom_text else R.color.vyom_text_muted
                )
            )
            label.paint.isFakeBoldText = selected
            cardThumb.strokeColor = if (selected) accentColor else ContextCompat.getColor(this, R.color.vyom_border)
            view.alpha = if (selected) 1f else 0.78f
        }

        binding.ivActiveCore.setImageResource(avatarRes)
        binding.ivHeaderAvatar.setImageResource(avatarRes)
        binding.cardActiveCore.strokeColor = accentColor
        binding.cardHeaderAvatar.strokeColor = accentColor
        binding.tvActiveModelName.text = persona.displayName
        binding.tvActiveModelTagline.text = persona.tagline
        binding.tvActiveModelPower.text = "⚡ ${persona.powerTitle}"
        binding.tvActiveModelPower.setTextColor(accentColor)

        binding.ambientGlowView.setBackgroundResource(personaGlowRes(persona))
        val tint = ColorStateList.valueOf(accentColor)
        binding.ambientSideLeft.backgroundTintList = tint
        binding.ambientSideRight.backgroundTintList = tint
        updateAmbientGlow(active = isSpeaking || isListening)
    }

    private fun updateAmbientGlow(active: Boolean) {
        ambientGlowAnimator?.cancel()
        sideGlowAnimators.forEach { it.cancel() }

        if (active) {
            ambientGlowAnimator = ObjectAnimator.ofPropertyValuesHolder(
                binding.ambientGlowView,
                PropertyValuesHolder.ofFloat(View.ALPHA, 0.50f, 0.96f, 0.50f),
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 1.18f, 1.0f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 1.18f, 1.0f)
            ).apply {
                duration = 1100L
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
            sideGlowAnimators = listOf(binding.ambientSideLeft, binding.ambientSideRight).map { strip ->
                ObjectAnimator.ofPropertyValuesHolder(
                    strip,
                    PropertyValuesHolder.ofFloat(View.ALPHA, 0.36f, 0.95f, 0.36f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.86f, 1.24f, 0.86f)
                ).apply {
                    duration = 950L
                    repeatCount = ObjectAnimator.INFINITE
                    start()
                }
            }
        } else {
            binding.ambientGlowView.scaleX = 1f
            binding.ambientGlowView.scaleY = 1f
            binding.ambientSideLeft.scaleY = 1f
            binding.ambientSideRight.scaleY = 1f
            ambientGlowAnimator = ObjectAnimator.ofFloat(
                binding.ambientGlowView, View.ALPHA, 0.24f, 0.42f, 0.24f
            ).apply {
                duration = 3200L
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
            sideGlowAnimators = listOf(binding.ambientSideLeft, binding.ambientSideRight).map { strip ->
                ObjectAnimator.ofFloat(strip, View.ALPHA, 0.14f, 0.28f, 0.14f).apply {
                    duration = 3200L
                    repeatCount = ObjectAnimator.INFINITE
                    start()
                }
            }
        }
    }

    private fun setupChat() {
        binding.rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvChat.adapter = chatAdapter
        binding.rvChat.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                applyChatBubbleFade()
            }
        })
        binding.rvChat.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyChatBubbleFade()
        }

        updateLiveToggleUi()
        binding.btnLiveToggle.setOnClickListener {
            val next = !prefs.liveAutoListen
            prefs.liveAutoListen = next
            if (!next) {
                cancelLiveSession(stopTts = false)
                Toast.makeText(this, "Auto-listen OFF — tap orb per command", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Live Auto-Listen ON — hands-free Jarvis chat!", Toast.LENGTH_SHORT).show()
            }
            updateLiveToggleUi()
        }

        binding.btnNewChat.setOnClickListener {
            cancelLiveSession(stopTts = true)
            orchestrator.clearConversation()
            chatAdapter.clear()
            showHomeTab()
            Toast.makeText(this, "Started new chat", Toast.LENGTH_SHORT).show()
        }

        binding.btnSend.setOnClickListener {
            val text = binding.etCommand.text.toString().trim()
            if (text.isNotEmpty()) {
                binding.etCommand.text?.clear()
                runCommand(text, fromVoice = false)
            }
        }
        binding.etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                val text = binding.etCommand.text.toString().trim()
                if (text.isNotEmpty()) {
                    binding.etCommand.text?.clear()
                    runCommand(text, fromVoice = false)
                }
                true
            } else false
        }
    }

    private fun updateLiveToggleUi() {
        val on = prefs.liveAutoListen
        binding.btnLiveToggle.text = if (on) "● Live" else "Live Off"
        binding.btnLiveToggle.setTextColor(
            ContextCompat.getColor(
                this,
                if (on) R.color.vyom_success else R.color.vyom_text_muted
            )
        )
    }

    private fun setupVoiceOrb() {
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            binding.btnVoiceOrb,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.14f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.14f, 1f)
        ).apply {
            duration = 950
            repeatCount = ObjectAnimator.INFINITE
        }

        val bars = listOf(
            binding.waveBar1, binding.waveBar2, binding.waveBar3,
            binding.waveBar4, binding.waveBar5, binding.waveBar6, binding.waveBar7
        )
        waveAnimators = bars.mapIndexed { idx, bar ->
            val maxScale = if (idx == 3) 1.0f else if (idx == 2 || idx == 4) 1.15f else 1.25f
            val minScale = 0.25f
            ObjectAnimator.ofFloat(bar, View.SCALE_Y, minScale, maxScale, minScale).apply {
                duration = 520L + (idx % 4) * 110L
                startDelay = idx * 70L
                repeatCount = ObjectAnimator.INFINITE
            }
        }

        binding.btnVoiceOrb.setOnClickListener {
            when {
                isSpeaking || isListening || liveSessionActive -> {
                    cancelLiveSession(stopTts = true)
                    stopVoiceListening()
                    setSpeakingUi(false)
                }
                else -> {
                    liveSessionActive = prefs.liveAutoListen
                    consecutiveSilences = 0
                    startVoiceListening(isAutoContinue = false)
                }
            }
        }
    }

    private fun startWaveAnimation() {
        binding.speakingWaveContainer.visibility = View.VISIBLE
        waveAnimators.forEach { if (!it.isRunning) it.start() }
    }

    private fun stopWaveAnimation() {
        waveAnimators.forEach { it.cancel() }
        binding.speakingWaveContainer.visibility = View.INVISIBLE
        listOf(
            binding.waveBar1, binding.waveBar2, binding.waveBar3,
            binding.waveBar4, binding.waveBar5, binding.waveBar6, binding.waveBar7
        ).forEach { it.scaleY = 1f }
    }

    private fun scheduleAutoReListen(delayMs: Long = 450L) {
        autoListenRunnable?.let { mainHandler.removeCallbacks(it) }
        if (!liveSessionActive || !prefs.liveAutoListen || isActivityPaused || binding.tabAgent.visibility != View.VISIBLE) {
            return
        }
        val r = Runnable {
            if (liveSessionActive && prefs.liveAutoListen && !isActivityPaused && !isSpeaking && !isListening && binding.tabAgent.visibility == View.VISIBLE) {
                startVoiceListening(isAutoContinue = true)
            }
        }
        autoListenRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelLiveSession(stopTts: Boolean) {
        liveSessionActive = false
        shouldReopenMicAfterTts = false
        consecutiveSilences = 0
        autoListenRunnable?.let { mainHandler.removeCallbacks(it) }
        autoListenRunnable = null
        if (stopTts) {
            tts?.stop()
        }
        if (!isListening) {
            resumeWakeIfPaused()
        }
    }

    private fun startVoiceListening(isAutoContinue: Boolean = false) {
        if (isSpeaking) {
            tts?.stop()
            setSpeakingUi(false)
        }
        autoListenRunnable?.let { mainHandler.removeCallbacks(it) }
        autoListenRunnable = null

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            cancelLiveSession(stopTts = false)
            requestAllRuntimePermissions()
            Toast.makeText(this, "Grant Microphone permission to talk to Vyom", Toast.LENGTH_SHORT).show()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            cancelLiveSession(stopTts = false)
            Toast.makeText(this, "Speech recognition not available on this device", Toast.LENGTH_SHORT).show()
            return
        }

        if (VyomWakeWordService.isRunning && !pausedWakeForMic) {
            VyomWakeWordService.instance?.pauseForOverlay()
            pausedWakeForMic = true
        }

        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    val label = if (isAutoContinue || liveSessionActive) {
                        "Live • Sun raha hoon… (tap orb to stop)"
                    } else {
                        getString(R.string.listening)
                    }
                    setListeningUi(true, label)
                }
                override fun onBeginningOfSpeech() {
                    consecutiveSilences = 0
                }
                override fun onRmsChanged(rmsdB: Float) {
                    if (isListening) {
                        val norm = ((rmsdB + 2f) / 10f).coerceIn(0.25f, 1.35f)
                        binding.waveBar4.scaleY = norm
                        binding.waveBar3.scaleY = (norm * 0.85f).coerceAtLeast(0.25f)
                        binding.waveBar5.scaleY = (norm * 0.85f).coerceAtLeast(0.25f)
                    }
                }
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    setListeningUi(false, "Thinking…")
                }
                override fun onError(error: Int) {
                    val isSilence = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    if (isSilence && liveSessionActive && prefs.liveAutoListen && !isActivityPaused && binding.tabAgent.visibility == View.VISIBLE) {
                        consecutiveSilences++
                        if (consecutiveSilences <= 3) {
                            setListeningUi(false, "Live • Sun raha hoon…")
                            scheduleAutoReListen(delayMs = 450L)
                            return
                        }
                    }
                    cancelLiveSession(stopTts = false)
                    val idleMsg = if (isSilence && prefs.liveAutoListen) {
                        "Live paused — tap orb to continue"
                    } else {
                        getString(R.string.tap_to_speak)
                    }
                    setListeningUi(false, idleMsg)
                    resumeWakeIfPaused()
                }
                override fun onResults(results: Bundle?) {
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (spoken.isNullOrBlank()) {
                        setListeningUi(false, getString(R.string.tap_to_speak))
                        if (liveSessionActive && prefs.liveAutoListen && consecutiveSilences < 3) {
                            consecutiveSilences++
                            scheduleAutoReListen(450L)
                        } else {
                            cancelLiveSession(stopTts = false)
                            resumeWakeIfPaused()
                        }
                        return
                    }

                    consecutiveSilences = 0
                    if (VyomOrchestrator.isEndConversationPhrase(spoken)) {
                        val lang = LanguageDetector.detect(spoken, prefs.languageMode)
                        val bye = LanguageDetector.pick(
                            lang,
                            "Okay, standing by! Tap the orb anytime you want to talk.",
                            "ठीक है, मैं यहीं हूँ! जब बात करनी हो तो टैप कर लेना।",
                            "Theek hai, main yahin hoon! Jab baat karni ho to orb tap kar dena."
                        )
                        cancelLiveSession(stopTts = false)
                        setListeningUi(false, getString(R.string.tap_to_speak))
                        appendMessage(ChatMessage(isUser = true, text = spoken))
                        appendMessage(ChatMessage(isUser = false, text = bye, meta = "LIVE • STANDBY"))
                        speak(bye, lang)
                        return
                    }

                    setListeningUi(false, "Thinking…")
                    runCommand(spoken, fromVoice = true)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!partial.isNullOrBlank()) {
                        binding.tvVoiceStatus.text = "“$partial”"
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.languageMode.speechLocale)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L)
        }
        speechRecognizer?.startListening(intent)
    }

    private fun resumeWakeIfPaused() {
        if (pausedWakeForMic) {
            pausedWakeForMic = false
            VyomWakeWordService.instance?.resumeAfterOverlay()
        }
    }

    private fun stopVoiceListening() {
        runCatching { speechRecognizer?.stopListening() }
        runCatching { speechRecognizer?.cancel() }
        setListeningUi(false, getString(R.string.tap_to_speak))
        resumeWakeIfPaused()
    }

    private fun setListeningUi(active: Boolean, status: String) {
        isListening = active
        if (isSpeaking && !active) return
        binding.tvVoiceStatus.text = status
        binding.tvVoiceStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (active) R.color.vyom_success else R.color.vyom_text_muted
            )
        )
        binding.btnVoiceOrb.setBackgroundResource(
            if (active) R.drawable.bg_voice_orb_active else R.drawable.bg_voice_orb
        )
        if (active) {
            pulseAnimator?.start()
            startWaveAnimation()
            updateAmbientGlow(active = true)
        } else {
            pulseAnimator?.cancel()
            binding.btnVoiceOrb.scaleX = 1f
            binding.btnVoiceOrb.scaleY = 1f
            stopWaveAnimation()
            updateAmbientGlow(active = isSpeaking)
        }
    }

    private fun setSpeakingUi(active: Boolean) {
        isSpeaking = active
        if (active) {
            binding.tvVoiceStatus.text = if (liveSessionActive && shouldReopenMicAfterTts) {
                "${prefs.selectedPersona.displayName} bol raha hai… (phir auto sunega)"
            } else {
                "${prefs.selectedPersona.displayName} bol raha hai… (tap orb to stop)"
            }
            binding.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.vyom_accent))
            binding.btnVoiceOrb.setBackgroundResource(R.drawable.bg_voice_orb_speaking)
            pulseAnimator?.start()
            startWaveAnimation()
            updateAmbientGlow(active = true)
        } else if (!isListening) {
            binding.tvVoiceStatus.text = if (shouldReopenMicAfterTts && liveSessionActive) {
                "Live • Sun raha hoon…"
            } else {
                getString(R.string.tap_to_speak)
            }
            binding.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.vyom_text_muted))
            binding.btnVoiceOrb.setBackgroundResource(R.drawable.bg_voice_orb)
            pulseAnimator?.cancel()
            binding.btnVoiceOrb.scaleX = 1f
            binding.btnVoiceOrb.scaleY = 1f
            stopWaveAnimation()
            updateAmbientGlow(active = false)
        }
    }

    private fun runCommand(text: String, fromVoice: Boolean = false) {
        appendMessage(ChatMessage(isUser = true, text = text))
        binding.tvVoiceStatus.text = "Processing…"

        lifecycleScope.launch {
            val lang = LanguageDetector.detect(text, prefs.languageMode)
            val result = orchestrator.handleCommand(
                rawText = text,
                onCallConfirmNeeded = { target, speakerOn ->
                    shouldReopenMicAfterTts = false
                    liveSessionActive = false
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Confirm Voice Call")
                        .setMessage("Call $target${if (speakerOn) " on speaker" else ""}?")
                        .setPositiveButton("Call") { _, _ ->
                            val callRes = orchestrator.executeConfirmedCall(target, speakerOn, lang)
                            appendMessage(
                                ChatMessage(
                                    isUser = false,
                                    text = callRes.reply,
                                    meta = "${callRes.actionBadge} • ${callRes.language}",
                                    isError = !callRes.success
                                )
                            )
                            speak(callRes.reply, callRes.language)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            )

            val meta = "${result.actionBadge} • ${result.engine} • ${result.language}"
            val displayText = if (!result.needsPermissionHint.isNullOrBlank()) {
                "${result.reply}\n→ Tip: ${result.needsPermissionHint}"
            } else result.reply

            appendMessage(
                ChatMessage(
                    isUser = false,
                    text = displayText,
                    meta = meta,
                    isError = !result.success
                )
            )

            val openedExternal = result.actionBadge in setOf("CALL", "YOUTUBE", "BROWSER", "MAP", "CALENDAR", "APP")
            val shouldContinueLive = fromVoice && liveSessionActive && prefs.liveAutoListen &&
                !openedExternal && !isActivityPaused && binding.tabAgent.visibility == View.VISIBLE

            if (shouldContinueLive) {
                if (prefs.speakReplies && ttsReady) {
                    shouldReopenMicAfterTts = true
                } else {
                    shouldReopenMicAfterTts = false
                    scheduleAutoReListen(delayMs = 600L)
                }
            } else {
                shouldReopenMicAfterTts = false
                if (!shouldContinueLive && openedExternal) {
                    liveSessionActive = false
                }
                if (!prefs.speakReplies || !ttsReady) {
                    binding.tvVoiceStatus.text = getString(R.string.tap_to_speak)
                    resumeWakeIfPaused()
                }
            }

            speak(result.reply, result.language)
            refreshPlannerLists()
            if (result.actionBadge in setOf("HABIT+", "HABIT ✓", "TASK+", "TASK ✓", "TASK-")) {
                maybeAutoSync()
            }
        }
    }

    private fun appendMessage(msg: ChatMessage) {
        chatAdapter.add(msg)
        binding.rvChat.scrollToPosition(chatAdapter.itemCount - 1)
        binding.rvChat.post { applyChatBubbleFade() }
    }

    private fun applyChatBubbleFade() {
        val rv = binding.rvChat
        val h = rv.height.toFloat()
        if (h <= 0f) return
        val fadeFloor = h * 0.86f
        val topExit = h * 0.14f
        val count = rv.childCount
        for (i in 0 until count) {
            val child = rv.getChildAt(i)
            val norm = (child.bottom.toFloat() / fadeFloor).coerceIn(0f, 1f)
            val baseAlpha = (norm * norm).coerceIn(0f, 0.96f)
            child.alpha = if (child.top < topExit && count > 1) {
                val topFactor = (child.top.toFloat() / topExit).coerceIn(0f, 1f)
                baseAlpha * topFactor
            } else {
                baseAlpha
            }
        }
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (item.itemId != R.id.nav_agent) {
                cancelLiveSession(stopTts = false)
            }
            binding.tabAgent.visibility = if (item.itemId == R.id.nav_agent) View.VISIBLE else View.GONE
            binding.tabPlanner.visibility = if (item.itemId == R.id.nav_planner) View.VISIBLE else View.GONE
            binding.tabSettings.visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            if (item.itemId == R.id.nav_planner) refreshPlannerLists()
            if (item.itemId == R.id.nav_settings) {
                updatePermissionStatus()
                updateWakeAndSyncStatus()
            }
            true
        }
    }

    private fun setupPlanner() {
        binding.btnAddHabit.setOnClickListener {
            val title = binding.etNewHabit.text.toString().trim()
            if (title.isNotEmpty()) {
                val parsedTime = ReminderTimeParser.extractHourMinute(title)
                    ?.let { ReminderTimeParser.format24h(it.first, it.second) }
                val existing = db.findHabitByTitle(title)
                val id = db.addHabit(title, parsedTime)
                if (existing != null) {
                    if (parsedTime != null) {
                        ReminderScheduler.scheduleHabit(this, existing.id, existing.title, parsedTime)
                        Toast.makeText(
                            this,
                            "Habit already exists — reminder updated to ${ReminderTimeParser.format12h(parsedTime)}",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(this, "Habit already exists", Toast.LENGTH_SHORT).show()
                    }
                } else if (parsedTime != null) {
                    ReminderScheduler.scheduleHabit(this, id, title, parsedTime)
                    Toast.makeText(
                        this,
                        "Habit added with daily reminder at ${ReminderTimeParser.format12h(parsedTime)}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                binding.etNewHabit.text?.clear()
                onPlannerChanged()
            }
        }
        binding.btnAddTask.setOnClickListener {
            val title = binding.etNewTask.text.toString().trim()
            if (title.isNotEmpty()) {
                val parsedTime = ReminderTimeParser.extractHourMinute(title)
                    ?.let { ReminderTimeParser.format24h(it.first, it.second) }
                val existing = db.findTaskByTitle(title)
                val id = db.addTask(title, "Today", parsedTime)
                if (existing != null) {
                    if (parsedTime != null) {
                        ReminderScheduler.scheduleTask(this, existing.id, existing.title, parsedTime)
                        Toast.makeText(
                            this,
                            "Task already exists — reminder updated to ${ReminderTimeParser.format12h(parsedTime)}",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(this, "Task already exists", Toast.LENGTH_SHORT).show()
                    }
                } else if (parsedTime != null) {
                    ReminderScheduler.scheduleTask(this, id, title, parsedTime)
                    Toast.makeText(
                        this,
                        "Task added with reminder at ${ReminderTimeParser.format12h(parsedTime)}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                binding.etNewTask.text?.clear()
                onPlannerChanged()
            }
        }
    }

    private fun onPlannerChanged() {
        refreshPlannerLists()
        VyomWidgetProvider.refreshAll(this)
        maybeAutoSync()
    }

    private fun maybeAutoSync() {
        if (!prefs.autoSyncEnabled || prefs.cloudSyncUrl.isBlank()) return
        lifecycleScope.launch {
            cloudSync.syncNow()
            updateWakeAndSyncStatus()
        }
    }

    private fun refreshPlannerLists() {
        val inflater = LayoutInflater.from(this)

        binding.listHabits.removeAllViews()
        val habits = db.getHabits()
        if (habits.isEmpty()) {
            binding.listHabits.addView(emptyHint("No habits yet — add above or say \"9 am morning walk habit add karo\""))
        } else {
            habits.forEach { habit ->
                val row = inflater.inflate(R.layout.item_checkable, binding.listHabits, false)
                val cb = row.findViewById<CheckBox>(R.id.cbDone)
                val title = row.findViewById<TextView>(R.id.tvItemTitle)
                val sub = row.findViewById<TextView>(R.id.tvItemSub)
                val btnTime = row.findViewById<TextView>(R.id.btnReminderTime)
                val del = row.findViewById<TextView>(R.id.btnDelete)
                cb.isChecked = habit.completedToday
                title.text = habit.title
                sub.visibility = View.VISIBLE
                sub.text = "🔥 ${habit.streak} day streak"
                btnTime.text = if (!habit.reminderTime.isNullOrBlank()) {
                    "⏰ ${ReminderTimeParser.format12h(habit.reminderTime)}"
                } else {
                    "⏰ Set"
                }
                btnTime.setOnClickListener {
                    openReminderTimePicker(habit.reminderTime) { hour, minute ->
                        val t24 = ReminderTimeParser.format24h(hour, minute)
                        db.updateHabitReminder(habit.id, t24)
                        ReminderScheduler.scheduleHabit(this, habit.id, habit.title, t24)
                        Toast.makeText(
                            this,
                            "Daily reminder set for ${ReminderTimeParser.format12h(t24)}",
                            Toast.LENGTH_SHORT
                        ).show()
                        onPlannerChanged()
                    }
                }
                btnTime.setOnLongClickListener {
                    db.updateHabitReminder(habit.id, null)
                    ReminderScheduler.cancel(this, ReminderScheduler.KIND_HABIT, habit.id)
                    Toast.makeText(this, "Reminder cleared", Toast.LENGTH_SHORT).show()
                    onPlannerChanged()
                    true
                }
                cb.setOnCheckedChangeListener { _, _ ->
                    db.toggleHabit(habit.id)
                    onPlannerChanged()
                }
                del.setOnClickListener {
                    ReminderScheduler.cancel(this, ReminderScheduler.KIND_HABIT, habit.id)
                    db.deleteHabit(habit.id)
                    onPlannerChanged()
                }
                binding.listHabits.addView(row)
            }
        }

        binding.listTasks.removeAllViews()
        val tasks = db.getTasks()
        if (tasks.isEmpty()) {
            binding.listTasks.addView(emptyHint("No tasks yet — add above or say \"add task 9 am morning walk\""))
        } else {
            tasks.forEach { task ->
                val row = inflater.inflate(R.layout.item_checkable, binding.listTasks, false)
                val cb = row.findViewById<CheckBox>(R.id.cbDone)
                val title = row.findViewById<TextView>(R.id.tvItemTitle)
                val sub = row.findViewById<TextView>(R.id.tvItemSub)
                val btnTime = row.findViewById<TextView>(R.id.btnReminderTime)
                val del = row.findViewById<TextView>(R.id.btnDelete)
                cb.isChecked = task.isDone
                title.text = task.title
                if (!task.dueLabel.isNullOrBlank()) {
                    sub.visibility = View.VISIBLE
                    sub.text = "Due: ${task.dueLabel}"
                }
                btnTime.text = if (!task.reminderTime.isNullOrBlank()) {
                    "⏰ ${ReminderTimeParser.format12h(task.reminderTime)}"
                } else {
                    "⏰ Set"
                }
                btnTime.setOnClickListener {
                    openReminderTimePicker(task.reminderTime) { hour, minute ->
                        val t24 = ReminderTimeParser.format24h(hour, minute)
                        db.updateTaskReminder(task.id, t24)
                        if (!task.isDone) {
                            ReminderScheduler.scheduleTask(this, task.id, task.title, t24)
                        }
                        Toast.makeText(
                            this,
                            "Task reminder set for ${ReminderTimeParser.format12h(t24)}",
                            Toast.LENGTH_SHORT
                        ).show()
                        onPlannerChanged()
                    }
                }
                btnTime.setOnLongClickListener {
                    db.updateTaskReminder(task.id, null)
                    ReminderScheduler.cancel(this, ReminderScheduler.KIND_TASK, task.id)
                    Toast.makeText(this, "Reminder cleared", Toast.LENGTH_SHORT).show()
                    onPlannerChanged()
                    true
                }
                cb.setOnCheckedChangeListener { _, _ ->
                    val updated = db.toggleTask(task.id)
                    if (updated?.isDone == true) {
                        ReminderScheduler.cancel(this, ReminderScheduler.KIND_TASK, task.id)
                    } else if (updated != null && !updated.reminderTime.isNullOrBlank()) {
                        ReminderScheduler.scheduleTask(this, updated.id, updated.title, updated.reminderTime)
                    }
                    onPlannerChanged()
                }
                del.setOnClickListener {
                    ReminderScheduler.cancel(this, ReminderScheduler.KIND_TASK, task.id)
                    db.deleteTask(task.id)
                    onPlannerChanged()
                }
                binding.listTasks.addView(row)
            }
        }
    }

    private fun openReminderTimePicker(current24h: String?, onPicked: (Int, Int) -> Unit) {
        val (initHour, initMin) = ReminderTimeParser.parse24h(current24h) ?: (9 to 0)
        TimePickerDialog(
            this,
            { _, hour, minute -> onPicked(hour, minute) },
            initHour,
            initMin,
            false
        ).show()
    }

    private fun emptyHint(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vyom_text_muted))
        textSize = 12f
        setPadding(4, 6, 4, 6)
    }

    private fun setupSettings() {
        binding.etGeminiKey.setText(prefs.geminiApiKey)
        binding.switchSpeak.isChecked = prefs.speakReplies
        binding.switchConfirmCall.isChecked = prefs.confirmBeforeCall
        binding.switchWakeWord.isChecked = prefs.wakeWordEnabled
        binding.etWakeWords.setText(prefs.wakeWordsCsv)
        binding.etCloudUrl.setText(prefs.cloudSyncUrl)
        binding.etCloudToken.setText(prefs.cloudAuthToken)
        binding.switchAutoSync.isChecked = prefs.autoSyncEnabled

        val langLabels = LanguageMode.entries.map { it.label }
        binding.spinnerLanguage.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, langLabels)
        binding.spinnerLanguage.setSelection(LanguageMode.entries.indexOf(prefs.languageMode))

        binding.btnSaveSettings.setOnClickListener {
            saveAllSettings()
            Toast.makeText(this, "Vyom settings saved", Toast.LENGTH_SHORT).show()
        }

        binding.etGeminiModel.setText(prefs.geminiModel)
        binding.etDefaultCity.setText(prefs.defaultCity)
        binding.btnTestGemini.setOnClickListener {
            saveAllSettings()
            val key = prefs.geminiApiKey
            val model = prefs.geminiModel
            binding.tvGeminiStatus.text = "Finding working Flash model & testing key…"
            binding.tvGeminiStatus.setTextColor(ContextCompat.getColor(this, R.color.vyom_accent))
            lifecycleScope.launch {
                val (ok, msg, workingModel) = orchestrator.testGeminiKey(key, model)
                if (ok && !workingModel.isNullOrBlank()) {
                    prefs.geminiModel = workingModel
                    binding.etGeminiModel.setText(workingModel)
                }
                binding.tvGeminiStatus.text = if (ok) "✓ $msg" else "✗ $msg"
                binding.tvGeminiStatus.setTextColor(
                    ContextCompat.getColor(this@MainActivity, if (ok) R.color.vyom_success else R.color.vyom_error)
                )
                refreshEngineBadge()
            }
        }

        // Wake-word toggle starts/stops foreground service immediately
        binding.switchWakeWord.setOnCheckedChangeListener { _, isChecked ->
            prefs.wakeWordsCsv = binding.etWakeWords.text.toString()
            prefs.wakeWordEnabled = isChecked
            if (isChecked) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    binding.switchWakeWord.isChecked = false
                    prefs.wakeWordEnabled = false
                    requestAllRuntimePermissions()
                    Toast.makeText(this, "Grant Microphone permission first", Toast.LENGTH_SHORT).show()
                } else {
                    VyomWakeWordService.start(this)
                }
            } else {
                VyomWakeWordService.stop(this)
            }
            updateWakeAndSyncStatus()
            VyomWidgetProvider.refreshAll(this)
        }

        // Cloud Sync buttons
        binding.btnSyncNow.setOnClickListener {
            saveAllSettings()
            binding.tvSyncStatus.text = "Syncing with cloud…"
            lifecycleScope.launch {
                val out = cloudSync.syncNow()
                binding.tvSyncStatus.text = out.message
                refreshPlannerLists()
                VyomWidgetProvider.refreshAll(this@MainActivity)
                Toast.makeText(this@MainActivity, out.message, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnExportJson.setOnClickListener {
            val json = cloudSync.exportJson()
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_SUBJECT, "Vyom Habits & Tasks Backup")
                putExtra(Intent.EXTRA_TEXT, json)
            }
            startActivity(Intent.createChooser(shareIntent, "Export Vyom Backup JSON"))
        }

        binding.btnImportJson.setOnClickListener {
            val input = EditText(this).apply {
                hint = "Paste exported Vyom backup JSON here"
                minLines = 5
            }
            AlertDialog.Builder(this)
                .setTitle("Import Backup JSON")
                .setView(input)
                .setPositiveButton("Merge") { _, _ ->
                    val outcome = cloudSync.importJson(input.text.toString())
                    Toast.makeText(this, outcome.message, Toast.LENGTH_SHORT).show()
                    binding.tvSyncStatus.text = outcome.message
                    refreshPlannerLists()
                    VyomWidgetProvider.refreshAll(this)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // Home-screen widget pin request
        binding.btnPinWidget.setOnClickListener {
            val mgr = AppWidgetManager.getInstance(this)
            val provider = ComponentName(this, VyomWidgetProvider::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && mgr.isRequestPinAppWidgetSupported) {
                mgr.requestPinAppWidget(provider, null, null)
            } else {
                Toast.makeText(this, "Long-press your home screen → Widgets → Vyom", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnPermRuntime.setOnClickListener {
            skipNextHomeReset = true
            requestAllRuntimePermissions()
        }
        binding.btnPermAccessibility.setOnClickListener {
            skipNextHomeReset = true
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.btnPermWriteSettings.setOnClickListener {
            skipNextHomeReset = true
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
            startActivity(intent)
        }
        binding.btnPermDnd.setOnClickListener {
            skipNextHomeReset = true
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }
        binding.btnPermOverlay.setOnClickListener {
            skipNextHomeReset = true
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(intent)
        }
        binding.btnBatteryUnrestricted.setOnClickListener {
            skipNextHomeReset = true
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "Battery optimization already unrestricted ✓", Toast.LENGTH_SHORT).show()
            } else {
                val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                runCatching { startActivity(direct) }
                    .onFailure {
                        runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }
            }
        }

        binding.switchFloatingBubble.isChecked = prefs.floatingBubbleEnabled
        binding.switchFloatingBubble.setOnCheckedChangeListener { _, isChecked ->
            prefs.floatingBubbleEnabled = isChecked
            if (!isChecked) {
                VyomFloatingService.stop(this)
            } else if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Tap 'Allow Display Over Other Apps' to enable the bubble", Toast.LENGTH_SHORT).show()
            }
            updateWakeAndSyncStatus()
        }

        binding.btnShowBubbleNow.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                skipNextHomeReset = true
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                Toast.makeText(this, "Allow 'Display over other apps' first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (VyomFloatingService.isRunning) {
                VyomFloatingService.stop(this)
            } else {
                prefs.floatingBubbleEnabled = true
                binding.switchFloatingBubble.isChecked = true
                VyomFloatingService.start(this, "Vyom ready! Tap orb anytime.")
            }
            updateWakeAndSyncStatus()
        }
    }

    private fun saveAllSettings() {
        prefs.geminiApiKey = binding.etGeminiKey.text.toString()
        prefs.geminiModel = binding.etGeminiModel.text.toString()
        prefs.defaultCity = binding.etDefaultCity.text.toString()
        prefs.languageMode = LanguageMode.entries[binding.spinnerLanguage.selectedItemPosition]
        prefs.speakReplies = binding.switchSpeak.isChecked
        prefs.confirmBeforeCall = binding.switchConfirmCall.isChecked
        prefs.wakeWordsCsv = binding.etWakeWords.text.toString()
        prefs.cloudSyncUrl = binding.etCloudUrl.text.toString()
        prefs.cloudAuthToken = binding.etCloudToken.text.toString()
        prefs.autoSyncEnabled = binding.switchAutoSync.isChecked
        prefs.floatingBubbleEnabled = binding.switchFloatingBubble.isChecked
        refreshEngineBadge()
    }

    private fun updateWakeAndSyncStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val bubbleState = when {
            !overlayOk -> "Needs 'Display over other apps' permission"
            VyomFloatingService.isRunning -> "Active on screen"
            prefs.floatingBubbleEnabled -> "Ready (auto-shows when opening apps)"
            else -> "Off"
        }
        binding.tvBubbleStatus.text = "Status: $bubbleState"

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batteryUnrestricted = pm.isIgnoringBatteryOptimizations(packageName)
        val wakeState = if (VyomWakeWordService.isRunning || prefs.wakeWordEnabled) "Active" else "Off"
        val lastHeard = VyomWakeWordService.lastHeardText.trim()
        binding.tvWakeStatus.text = buildString {
            append("Status: $wakeState")
            append(if (batteryUnrestricted) " • Battery: Unrestricted ✓" else " • Battery: Optimized (may sleep)")
            if (lastHeard.isNotEmpty()) {
                append("\nLast heard: \"$lastHeard\"")
            } else {
                append(" — say \"Hey Vyom\" over YouTube/apps for hands-free follow-ups.")
            }
        }

        val lastTs = prefs.lastSyncTimestamp
        if (lastTs > 0L) {
            val formatted = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(lastTs))
            binding.tvSyncStatus.text = "Last synced: $formatted • Two-way merge active."
        }
    }

    private fun requestAllRuntimePermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        runtimePermLauncher.launch(perms.toTypedArray())
    }

    private fun updatePermissionStatus() {
        fun mark(ok: Boolean) = if (ok) "✓ ON" else "○ OFF"
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val contacts = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val call = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val loc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val acc = VyomAccessibilityService.isEnabled
        val writeSys = Settings.System.canWrite(this)
        val dnd = (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).isNotificationPolicyAccessGranted
        val overlay = Settings.canDrawOverlays(this)

        binding.tvPermStatus.text = buildString {
            appendLine("Microphone: ${mark(mic)}   Contacts: ${mark(contacts)}   Call: ${mark(call)}")
            appendLine("Location: ${mark(loc)}   Overlay Bubble: ${mark(overlay)}")
            appendLine("Accessibility: ${mark(acc)}   Write Settings: ${mark(writeSys)}   DND: ${mark(dnd)}")
        }.trim()
    }

    private fun refreshEngineBadge() {
        val hasGemini = prefs.geminiApiKey.isNotBlank()
        binding.tvEngineBadge.text = if (hasGemini) "Gemini + Local" else "Offline Local"
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    runOnUiThread { setSpeakingUi(true) }
                }
                override fun onDone(utteranceId: String?) {
                    runOnUiThread { onTtsFinished() }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread { onTtsFinished() }
                }
                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    runOnUiThread {
                        shouldReopenMicAfterTts = false
                        setSpeakingUi(false)
                        if (!isListening) resumeWakeIfPaused()
                    }
                }
            })
        }
    }

    private fun onTtsFinished() {
        setSpeakingUi(false)
        if (shouldReopenMicAfterTts && liveSessionActive && prefs.liveAutoListen &&
            !isActivityPaused && binding.tabAgent.visibility == View.VISIBLE
        ) {
            shouldReopenMicAfterTts = false
            scheduleAutoReListen(delayMs = 450L)
        } else {
            shouldReopenMicAfterTts = false
            if (!isListening) {
                resumeWakeIfPaused()
            }
        }
    }

    private fun speak(text: String, lang: DetectedLanguage) {
        if (!prefs.speakReplies || !ttsReady) return
        val persona = prefs.selectedPersona
        val locale = when (lang) {
            DetectedLanguage.HINDI -> Locale("hi", "IN")
            DetectedLanguage.HINGLISH, DetectedLanguage.ENGLISH -> Locale("en", "IN")
        }
        tts?.language = locale
        tts?.setPitch(persona.ttsPitch)
        tts?.setSpeechRate(persona.ttsRate)
        val cleanForSpeech = text
            .replace(Regex("[*#`_]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        val maxLen = persona.ttsMaxChars
        val short = if (cleanForSpeech.length > maxLen) cleanForSpeech.take(maxLen) else cleanForSpeech
        val utteranceId = "vyom_tts_${System.currentTimeMillis()}"
        tts?.speak(short, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        cancelLiveSession(stopTts = false)
        resumeWakeIfPaused()
        speechRecognizer?.destroy()
        tts?.shutdown()
        pulseAnimator?.cancel()
        ambientGlowAnimator?.cancel()
        sideGlowAnimators.forEach { it.cancel() }
        waveAnimators.forEach { it.cancel() }
    }
}
