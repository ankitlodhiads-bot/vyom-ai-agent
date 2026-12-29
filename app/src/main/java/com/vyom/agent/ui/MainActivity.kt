package com.vyom.agent.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.NotificationManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.vyom.agent.R
import com.vyom.agent.core.LanguageDetector
import com.vyom.agent.core.VyomOrchestrator
import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.data.VyomPrefs
import com.vyom.agent.databinding.ActivityMainBinding
import com.vyom.agent.model.ChatMessage
import com.vyom.agent.model.DetectedLanguage
import com.vyom.agent.model.LanguageMode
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

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isListening = false
    private var isSpeaking = false
    private var pulseAnimator: ObjectAnimator? = null
    private var waveAnimators: List<ObjectAnimator> = emptyList()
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

        setupChat()
        setupQuickChips()
        setupVoiceOrb()
        setupNavigation()
        setupPlanner()
        setupSettings()
        refreshEngineBadge()
        showHomeTab()

        appendMessage(
            ChatMessage(
                isUser = false,
                text = "Namaste! Main Vyom hoon — aapka personal AI agent.\nSpeak or type in English, हिन्दी, or Hinglish to control your phone, settings, calls, apps, habits, tasks, calendar, maps, or research.",
                meta = "VYOM • READY"
            )
        )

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
        updatePermissionStatus()
        updateWakeAndSyncStatus()
        refreshPlannerLists()
        refreshEngineBadge()
        VyomWidgetProvider.refreshAll(this)
    }

    private fun setupChat() {
        binding.rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvChat.adapter = chatAdapter

        binding.btnNewChat.setOnClickListener {
            orchestrator.clearConversation()
            chatAdapter.clear()
            showHomeTab()
            appendMessage(
                ChatMessage(
                    isUser = false,
                    text = "Fresh chat started! Previous context cleared — ab kya karna hai?",
                    meta = "VYOM • NEW CHAT"
                )
            )
            Toast.makeText(this, "Started new chat", Toast.LENGTH_SHORT).show()
        }

        binding.btnSend.setOnClickListener {
            val text = binding.etCommand.text.toString().trim()
            if (text.isNotEmpty()) {
                binding.etCommand.text?.clear()
                runCommand(text)
            }
        }
        binding.etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                val text = binding.etCommand.text.toString().trim()
                if (text.isNotEmpty()) {
                    binding.etCommand.text?.clear()
                    runCommand(text)
                }
                true
            } else false
        }
    }

    private fun setupQuickChips() {
        val samples = listOf(
            "Aaj ka mausam kaisa hai",
            "Today's news",
            "Google search gold rate today",
            "Light on",
            "Open YouTube and search best camera",
            "Kitne baje hain",
            "15% of 2000",
            "Rahul ko call karo",
            "मम्मी को कॉल करो",
            "Scroll down"
        )
        samples.forEach { sample ->
            val chip = Chip(this).apply {
                text = sample
                setChipBackgroundColorResource(R.color.vyom_surface_elevated)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vyom_text))
                setChipStrokeColorResource(R.color.vyom_border)
                chipStrokeWidth = 1f
                setOnClickListener { runCommand(sample) }
            }
            binding.chipGroupQuick.addView(chip)
        }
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
                isSpeaking -> {
                    tts?.stop()
                    setSpeakingUi(false)
                }
                isListening -> stopVoiceListening()
                else -> startVoiceListening()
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

    private fun startVoiceListening() {
        if (isSpeaking) {
            tts?.stop()
            setSpeakingUi(false)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestAllRuntimePermissions()
            Toast.makeText(this, "Grant Microphone permission to talk to Vyom", Toast.LENGTH_SHORT).show()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition not available on this device", Toast.LENGTH_SHORT).show()
            return
        }

        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    setListeningUi(true, getString(R.string.listening))
                }
                override fun onBeginningOfSpeech() = Unit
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
                    setListeningUi(false, getString(R.string.tap_to_speak))
                }
                override fun onResults(results: Bundle?) {
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    setListeningUi(false, getString(R.string.tap_to_speak))
                    if (!spoken.isNullOrBlank()) {
                        runCommand(spoken)
                    }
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
        }
        speechRecognizer?.startListening(intent)
    }

    private fun stopVoiceListening() {
        speechRecognizer?.stopListening()
        setListeningUi(false, getString(R.string.tap_to_speak))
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
        } else {
            pulseAnimator?.cancel()
            binding.btnVoiceOrb.scaleX = 1f
            binding.btnVoiceOrb.scaleY = 1f
            stopWaveAnimation()
        }
    }

    private fun setSpeakingUi(active: Boolean) {
        isSpeaking = active
        if (active) {
            binding.tvVoiceStatus.text = "Vyom bol raha hai… (tap orb to stop)"
            binding.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.vyom_accent))
            binding.btnVoiceOrb.setBackgroundResource(R.drawable.bg_voice_orb_speaking)
            pulseAnimator?.start()
            startWaveAnimation()
        } else if (!isListening) {
            binding.tvVoiceStatus.text = getString(R.string.tap_to_speak)
            binding.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.vyom_text_muted))
            binding.btnVoiceOrb.setBackgroundResource(R.drawable.bg_voice_orb)
            pulseAnimator?.cancel()
            binding.btnVoiceOrb.scaleX = 1f
            binding.btnVoiceOrb.scaleY = 1f
            stopWaveAnimation()
        }
    }

    private fun runCommand(text: String) {
        appendMessage(ChatMessage(isUser = true, text = text))
        binding.tvVoiceStatus.text = "Processing…"

        lifecycleScope.launch {
            val lang = LanguageDetector.detect(text, prefs.languageMode)
            val result = orchestrator.handleCommand(
                rawText = text,
                onCallConfirmNeeded = { target, speakerOn ->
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

            binding.tvVoiceStatus.text = getString(R.string.tap_to_speak)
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
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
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
                db.addHabit(title)
                binding.etNewHabit.text?.clear()
                onPlannerChanged()
            }
        }
        binding.btnAddTask.setOnClickListener {
            val title = binding.etNewTask.text.toString().trim()
            if (title.isNotEmpty()) {
                db.addTask(title, "Today")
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
            binding.listHabits.addView(emptyHint("No habits yet — add above or say \"add habit read 20 mins\""))
        } else {
            habits.forEach { habit ->
                val row = inflater.inflate(R.layout.item_checkable, binding.listHabits, false)
                val cb = row.findViewById<CheckBox>(R.id.cbDone)
                val title = row.findViewById<TextView>(R.id.tvItemTitle)
                val sub = row.findViewById<TextView>(R.id.tvItemSub)
                val del = row.findViewById<TextView>(R.id.btnDelete)
                cb.isChecked = habit.completedToday
                title.text = habit.title
                sub.visibility = View.VISIBLE
                sub.text = "🔥 ${habit.streak} day streak"
                cb.setOnCheckedChangeListener { _, _ ->
                    db.toggleHabit(habit.id)
                    onPlannerChanged()
                }
                del.setOnClickListener {
                    db.deleteHabit(habit.id)
                    onPlannerChanged()
                }
                binding.listHabits.addView(row)
            }
        }

        binding.listTasks.removeAllViews()
        val tasks = db.getTasks()
        if (tasks.isEmpty()) {
            binding.listTasks.addView(emptyHint("No tasks yet — add above or say \"add task buy milk\""))
        } else {
            tasks.forEach { task ->
                val row = inflater.inflate(R.layout.item_checkable, binding.listTasks, false)
                val cb = row.findViewById<CheckBox>(R.id.cbDone)
                val title = row.findViewById<TextView>(R.id.tvItemTitle)
                val sub = row.findViewById<TextView>(R.id.tvItemSub)
                val del = row.findViewById<TextView>(R.id.btnDelete)
                cb.isChecked = task.isDone
                title.text = task.title
                if (!task.dueLabel.isNullOrBlank()) {
                    sub.visibility = View.VISIBLE
                    sub.text = "Due: ${task.dueLabel}"
                }
                cb.setOnCheckedChangeListener { _, _ ->
                    db.toggleTask(task.id)
                    onPlannerChanged()
                }
                del.setOnClickListener {
                    db.deleteTask(task.id)
                    onPlannerChanged()
                }
                binding.listTasks.addView(row)
            }
        }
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

        val wakeState = if (VyomWakeWordService.isRunning || prefs.wakeWordEnabled) "Active" else "Off"
        binding.tvWakeStatus.text = "Status: $wakeState — say \"Hey Vyom\" over YouTube/apps to give follow-up commands without going back."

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
                    runOnUiThread { setSpeakingUi(false) }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread { setSpeakingUi(false) }
                }
                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    runOnUiThread { setSpeakingUi(false) }
                }
            })
        }
    }

    private fun speak(text: String, lang: DetectedLanguage) {
        if (!prefs.speakReplies || !ttsReady) return
        val locale = when (lang) {
            DetectedLanguage.HINDI -> Locale("hi", "IN")
            DetectedLanguage.HINGLISH, DetectedLanguage.ENGLISH -> Locale("en", "IN")
        }
        tts?.language = locale
        val cleanForSpeech = text
            .replace(Regex("[*#`_]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        val short = if (cleanForSpeech.length > 450) cleanForSpeech.take(450) else cleanForSpeech
        val utteranceId = "vyom_tts_${System.currentTimeMillis()}"
        tts?.speak(short, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    override fun onDestroy() {
        super.onDestroy()
        speechRecognizer?.destroy()
        tts?.shutdown()
        pulseAnimator?.cancel()
        waveAnimators.forEach { it.cancel() }
    }
}
