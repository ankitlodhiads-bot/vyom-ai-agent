package com.vyom.agent.core

import android.content.Context
import com.vyom.agent.ai.GeminiBrain
import com.vyom.agent.controllers.AppLauncher
import com.vyom.agent.controllers.ContactCallController
import com.vyom.agent.controllers.ProductivityController
import com.vyom.agent.controllers.SettingsController
import com.vyom.agent.data.VyomDatabase
import com.vyom.agent.data.VyomPrefs
import com.vyom.agent.model.AgentAction
import com.vyom.agent.model.DetectedLanguage
import com.vyom.agent.model.ExecutionResult
import com.vyom.agent.model.ParsedCommand
import com.vyom.agent.service.VyomAccessibilityService

class VyomOrchestrator(
    private val context: Context,
    private val db: VyomDatabase,
    private val prefs: VyomPrefs
) {
    private val gemini = GeminiBrain()
    private val appLauncher = AppLauncher(context)
    private val settingsController = SettingsController(context)
    private val contactController = ContactCallController(context)
    private val productivity = ProductivityController(context)
    private val liveInfo = com.vyom.agent.controllers.LiveInfoController()
    private val locationHelper = com.vyom.agent.controllers.LocationHelper(context)

    suspend fun testGeminiKey(apiKey: String, model: String): Triple<Boolean, String, String?> {
        return gemini.testApiKey(apiKey, model)
    }

    fun clearConversation() {
        VyomConversationMemory.clear()
    }

    @Volatile
    private var lastCommandText: String = ""
    @Volatile
    private var lastCommandTimeMs: Long = 0L

    suspend fun handleCommand(
        rawText: String,
        onCallConfirmNeeded: ((target: String, speakerOn: Boolean) -> Unit)? = null
    ): ExecutionResult {
        val text = rawText.trim()
        val normCmd = text.lowercase().replace(Regex("\\s+"), " ")
        val now = System.currentTimeMillis()
        // Prevent accidental double execution from mic bounce / double-tap / wake+bubble overlap
        if (normCmd.isNotBlank() && normCmd == lastCommandText && (now - lastCommandTimeMs) < 3000L) {
            val lang = LanguageDetector.detect(text, prefs.languageMode)
            return ExecutionResult(
                true,
                LanguageDetector.pick(lang, "Already ran that just now.", "यह कमांड अभी-अभी चलाया जा चुका है।", "Yeh command abhi-abhi chal gaya hai — dobara nahi chalaya."),
                "DEDUP",
                lang,
                "Local"
            )
        }
        lastCommandText = normCmd
        lastCommandTimeMs = now

        val historyWithCurrent = VyomConversationMemory.buildHistoryWithCurrent(text)
        val persona = prefs.selectedPersona

        // Power: Vyom Swift runs known local phone commands instantly without waiting on Gemini
        val localDirect = if (persona == com.vyom.agent.model.VyomPersona.SWIFT) {
            LocalCommandParser.parseMulti(text, prefs.languageMode)
                .takeIf { list -> list.isNotEmpty() && list.none { it.action is AgentAction.Unknown } }
        } else null

        // Hybrid AI Brain: pass rolling multi-turn conversation history + active persona style to Gemini
        val commands: List<ParsedCommand> = localDirect ?: if (prefs.geminiApiKey.isNotBlank()) {
            gemini.interpretMulti(
                userText = text,
                rawApiKey = prefs.geminiApiKey,
                model = prefs.geminiModel,
                preferredMode = prefs.languageMode,
                history = historyWithCurrent,
                personaPrompt = "${persona.powerTitle}: ${persona.promptStyle}"
            )?.takeIf { it.isNotEmpty() }
                ?: LocalCommandParser.parseMulti(text, prefs.languageMode)
        } else {
            LocalCommandParser.parseMulti(text, prefs.languageMode)
        }

        if (commands.size == 1) {
            val cmd = commands.first()
            val rawResult = execute(cmd, onCallConfirmNeeded)
            val ext = rawResult.launchedExternal || launchesExternalUi(cmd.action)
            val result = applyPersonaPostProcess(persona, cmd.action, rawResult).copy(launchedExternal = ext)
            VyomConversationMemory.recordExchange(text, result.reply)
            db.logCommand(text, result.reply, result.language.name, result.engine, result.success)
            if (result.actionBadge in setOf("HABIT+", "HABIT ✓", "TASK+", "TASK ✓", "TASK-")) {
                com.vyom.agent.widget.VyomWidgetProvider.refreshAll(context)
            }
            if (result.success && ext) {
                maybeShowFloatingBubble(result.reply)
            }
            return result
        }

        // Execute multi-task sequence with smart waits for app cold-start & screenshot save
        val uiDelayMs = when (persona) {
            com.vyom.agent.model.VyomPersona.CYBER -> 1400L
            com.vyom.agent.model.VyomPersona.SWIFT -> 1300L
            else -> 1800L
        }
        val screenshotSaveDelayMs = 1400L
        val stepDelayMs = when (persona) {
            com.vyom.agent.model.VyomPersona.CYBER -> 250L
            com.vyom.agent.model.VyomPersona.SWIFT -> 200L
            else -> 350L
        }

        val results = mutableListOf<ExecutionResult>()
        var plannerChanged = false
        var launchedExternal = false
        for (i in commands.indices) {
            val cmd = commands[i]
            if (i > 0) {
                val prev = commands[i - 1].action
                val prevLaunchedUi = launchesExternalUi(prev)
                val curNeedsUi = cmd.action is AgentAction.Scroll ||
                    cmd.action is AgentAction.TapText ||
                    cmd.action is AgentAction.TypeText ||
                    cmd.action is AgentAction.TakeScreenshot
                when {
                    prevLaunchedUi && curNeedsUi -> kotlinx.coroutines.delay(uiDelayMs)
                    prev is AgentAction.TakeScreenshot -> kotlinx.coroutines.delay(screenshotSaveDelayMs)
                    prevLaunchedUi && launchesExternalUi(cmd.action) -> kotlinx.coroutines.delay(900L)
                    else -> kotlinx.coroutines.delay(stepDelayMs)
                }
            }
            val r = execute(cmd, onCallConfirmNeeded)
            results.add(r)
            if (r.success && (r.launchedExternal || launchesExternalUi(cmd.action))) {
                launchedExternal = true
            }
            if (r.actionBadge in setOf("HABIT+", "HABIT ✓", "TASK+", "TASK ✓", "TASK-")) {
                plannerChanged = true
            }
        }

        if (plannerChanged) {
            com.vyom.agent.widget.VyomWidgetProvider.refreshAll(context)
        }
        if (launchedExternal) {
            maybeShowFloatingBubble(results.last().reply)
        }

        val combinedReply = results.mapIndexed { idx, r -> "${idx + 1}. ${r.reply}" }.joinToString("\n")
        val allOk = results.all { it.success }
        val firstHint = results.firstNotNullOfOrNull { it.needsPermissionHint }
        val primary = results.first()
        val multiBadge = if (persona == com.vyom.agent.model.VyomPersona.CYBER) {
            "CYBER ×${results.size}"
        } else {
            "MULTI (${results.size})"
        }
        val combined = ExecutionResult(
            success = allOk,
            reply = combinedReply,
            actionBadge = multiBadge,
            language = primary.language,
            engine = primary.engine,
            needsPermissionHint = firstHint,
            launchedExternal = launchedExternal
        )
        VyomConversationMemory.recordExchange(text, combined.reply)
        db.logCommand(text, combined.reply, combined.language.name, combined.engine, combined.success)
        return combined
    }

    private fun applyPersonaPostProcess(
        persona: com.vyom.agent.model.VyomPersona,
        action: AgentAction,
        result: ExecutionResult
    ): ExecutionResult {
        return when (persona) {
            com.vyom.agent.model.VyomPersona.SWIFT -> {
                // Keep replies ultra-crisp (single short line) for instant hands-free speed
                val shortReply = if (result.reply.length > 150 && action !is AgentAction.ListHabits && action !is AgentAction.ListTasks) {
                    val firstSentence = result.reply.split(Regex("(?<=[.!?।])\\s+")).firstOrNull()?.trim().orEmpty()
                    if (firstSentence.isNotBlank()) firstSentence.take(150) else result.reply.take(150)
                } else result.reply
                result.copy(
                    reply = shortReply,
                    needsPermissionHint = if (result.success) null else result.needsPermissionHint
                )
            }
            com.vyom.agent.model.VyomPersona.GURU -> {
                // Add calm mentor coaching insight on habits & tasks
                if (result.success && (action is AgentAction.AddHabit || action is AgentAction.CompleteHabit || action is AgentAction.ListHabits ||
                        action is AgentAction.AddTask || action is AgentAction.CompleteTask || action is AgentAction.ListTasks)
                ) {
                    val pendingTasks = db.getTasks().count { !it.isDone }
                    val doneHabits = db.getHabits().count { it.completedToday }
                    val totalHabits = db.getHabits().size
                    val tip = LanguageDetector.pick(
                        result.language,
                        "Coach tip: $doneHabits/$totalHabits habits done today • $pendingTasks task(s) left. Small steady steps win.",
                        "गुरु टिप: आज $doneHabits/$totalHabits हैबिट पूरी हुईं • $pendingTasks टास्क बाकी। शांत मन से एक कदम आगे बढ़ो।",
                        "Guru tip: Aaj $doneHabits/$totalHabits habits done • $pendingTasks task baaki. Consistency hi asli power hai."
                    )
                    result.copy(reply = "${result.reply}\n$tip")
                } else result
            }
            com.vyom.agent.model.VyomPersona.CYBER -> {
                if (result.success && action is AgentAction.ChangeSetting) {
                    result.copy(actionBadge = "CYBER • ${result.actionBadge}")
                } else result
            }
            else -> result
        }
    }

    private fun launchesExternalUi(action: AgentAction): Boolean =
        action is AgentAction.OpenApp ||
            action is AgentAction.BrowseUrl ||
            action is AgentAction.OpenMap ||
            action is AgentAction.Research ||
            action is AgentAction.AddCalendarEvent ||
            action is AgentAction.ListCalendarEvents ||
            action is AgentAction.CallContact

    private fun maybeShowFloatingBubble(statusHint: String) {
        if (!prefs.floatingBubbleEnabled) return
        if (!android.provider.Settings.canDrawOverlays(context)) return
        if (!com.vyom.agent.service.VyomFloatingService.isRunning) {
            com.vyom.agent.service.VyomFloatingService.start(context, statusHint)
        } else {
            com.vyom.agent.service.VyomFloatingService.instance?.showStatus(statusHint, autoHideMs = 3000L)
        }
    }

    fun executeConfirmedCall(target: String, speakerOn: Boolean, lang: DetectedLanguage): ExecutionResult {
        val (ok, detail, hint) = contactController.placeCall(target, speakerOn)
        val reply = if (ok) {
            LanguageDetector.pick(lang, "Calling $detail", "$detail को कॉल कर रहा हूँ", "$detail ko call laga raha hoon")
        } else {
            detail
        }
        return ExecutionResult(ok, reply, "CALL", lang, "Local", hint, launchedExternal = ok)
    }

    private suspend fun execute(
        parsed: ParsedCommand,
        onCallConfirmNeeded: ((String, Boolean) -> Unit)?
    ): ExecutionResult {
        val l = parsed.language
        val eng = parsed.engine

        return when (val a = parsed.action) {
            is AgentAction.Chat -> ExecutionResult(true, a.reply, "CHAT", l, eng)

            is AgentAction.OpenApp -> {
                val (ok, label) = appLauncher.launch(a.appName)
                val reply = if (ok) {
                    LanguageDetector.pick(l, "Opening $label", "$label खोल रहा हूँ", "$label khol raha hoon")
                } else {
                    LanguageDetector.pick(
                        l,
                        "I couldn't find \"$label\" installed on your phone.",
                        "मुझे आपके फ़ोन में \"$label\" ऐप नहीं मिला।",
                        "Mujhe phone mein \"$label\" app nahi mila."
                    )
                }
                ExecutionResult(ok, reply, "APP", l, eng)
            }

            AgentAction.CloseApp -> withAccessibility(l, eng, "CLOSE APP") { svc ->
                val ok = svc.goHome()
                ok to LanguageDetector.pick(l, "Closed app and returned home", "ऐप बंद करके होम पर आ गया", "App band kar diya, home screen par hoon")
            }

            AgentAction.GoHome -> withAccessibility(l, eng, "HOME") { svc ->
                svc.goHome() to LanguageDetector.pick(l, "Going home", "होम स्क्रीन खोल रहा हूँ", "Home screen par ja raha hoon")
            }

            AgentAction.GoBack -> withAccessibility(l, eng, "BACK") { svc ->
                svc.goBack() to LanguageDetector.pick(l, "Going back", "पीछे जा रहा हूँ", "Piche ja raha hoon")
            }

            AgentAction.OpenRecents -> withAccessibility(l, eng, "RECENTS") { svc ->
                svc.openRecents() to LanguageDetector.pick(l, "Opening recent apps", "रीसेंट ऐप्स खोल रहा हूँ", "Recent apps khol raha hoon")
            }

            AgentAction.OpenNotifications -> withAccessibility(l, eng, "NOTIFICATIONS") { svc ->
                svc.openNotifications() to LanguageDetector.pick(l, "Opening notifications", "नोटिफिकेशन खोल रहा हूँ", "Notifications khol raha hoon")
            }

            AgentAction.OpenQuickSettings -> withAccessibility(l, eng, "QUICK SETTINGS") { svc ->
                svc.openQuickSettings() to LanguageDetector.pick(l, "Opening Quick Settings", "क्विक सेटिंग्स खोल रहा हूँ", "Quick settings khol raha hoon")
            }

            AgentAction.LockScreen -> withAccessibility(l, eng, "LOCK") { svc ->
                svc.lockScreen() to LanguageDetector.pick(l, "Locking screen", "स्क्रीन लॉक कर रहा हूँ", "Screen lock kar raha hoon")
            }

            AgentAction.TakeScreenshot -> withAccessibility(l, eng, "SCREENSHOT") { svc ->
                svc.takeScreenshotAction() to LanguageDetector.pick(l, "Taking screenshot", "स्क्रीनशॉट ले रहा हूँ", "Screenshot le raha hoon")
            }

            is AgentAction.Scroll -> withAccessibility(l, eng, "SCROLL ${a.direction}") { svc ->
                svc.scroll(a.direction, a.amount) to LanguageDetector.pick(
                    l,
                    "Scrolling ${a.direction.name.lowercase()}",
                    "${a.direction.name.lowercase()} स्क्रॉल कर रहा हूँ",
                    "${a.direction.name.lowercase()} scroll kar raha hoon"
                )
            }

            is AgentAction.TapText -> withAccessibility(l, eng, "TAP") { svc ->
                val ok = svc.tapByText(a.targetText)
                val msg = if (ok) {
                    LanguageDetector.pick(l, "Tapped \"${a.targetText}\"", "\"${a.targetText}\" पर टैप किया", "\"${a.targetText}\" par tap kiya")
                } else {
                    LanguageDetector.pick(l, "Couldn't find \"${a.targetText}\" on screen", "स्क्रीन पर \"${a.targetText}\" नहीं मिला", "Screen par \"${a.targetText}\" nahi mila")
                }
                ok to msg
            }

            is AgentAction.TypeText -> withAccessibility(l, eng, "TYPE") { svc ->
                val ok = svc.typeIntoFocused(a.text)
                val msg = if (ok) "Typed: ${a.text}" else "Focus a text field first"
                ok to msg
            }

            is AgentAction.ChangeSetting -> {
                val out = settingsController.apply(a.setting, a.action, a.value)
                ExecutionResult(out.ok, out.detail, "SETTING", l, eng, out.permissionHint)
            }

            is AgentAction.CallContact -> {
                if (prefs.confirmBeforeCall && onCallConfirmNeeded != null) {
                    onCallConfirmNeeded.invoke(a.target, a.speakerOn)
                    ExecutionResult(
                        true,
                        LanguageDetector.pick(l, "Confirm calling ${a.target}", "${a.target} को कॉल करने की पुष्टि करें", "${a.target} ko call karne se pehle confirm karo"),
                        "CALL CONFIRM",
                        l,
                        eng
                    )
                } else {
                    executeConfirmedCall(a.target, a.speakerOn, l)
                }
            }

            is AgentAction.SearchContact -> {
                val matches = contactController.findContacts(a.query)
                val reply = if (matches.isEmpty()) {
                    LanguageDetector.pick(l, "No contacts found for \"${a.query}\"", "\"${a.query}\" के लिए कोई कॉन्टैक्ट नहीं मिला", "\"${a.query}\" ka contact nahi mila")
                } else {
                    matches.take(5).joinToString("\n") { "• ${it.name}: ${it.number}" }
                }
                ExecutionResult(matches.isNotEmpty(), reply, "CONTACT", l, eng)
            }

            is AgentAction.SendSms -> {
                val (ok, msg) = contactController.composeSms(a.target, a.message)
                ExecutionResult(ok, msg, "SMS", l, eng)
            }

            is AgentAction.AddHabit -> {
                val parsedTime = a.reminderTime?.let {
                    com.vyom.agent.reminders.ReminderTimeParser.extractHourMinute(it)
                        ?: com.vyom.agent.reminders.ReminderTimeParser.parse24h(it)
                } ?: com.vyom.agent.reminders.ReminderTimeParser.extractHourMinute(a.title)
                val time24 = parsedTime?.let { com.vyom.agent.reminders.ReminderTimeParser.format24h(it.first, it.second) }
                val existing = db.findHabitByTitle(a.title)
                val id = db.addHabit(a.title, time24)
                if (time24 != null) {
                    com.vyom.agent.reminders.ReminderScheduler.scheduleHabit(context, id, a.title, time24)
                }
                val timeLabel = time24?.let { " at ${com.vyom.agent.reminders.ReminderTimeParser.format12h(it)}" } ?: ""
                val reply = if (existing != null) {
                    if (time24 != null) {
                        LanguageDetector.pick(
                            l,
                            "Habit \"${existing.title}\" already exists — reminder updated$timeLabel.",
                            "हैबिट \"${existing.title}\" पहले से है — रिमाइंडर$timeLabel पर अपडेट किया।",
                            "Habit \"${existing.title}\" pehle se hai — reminder$timeLabel set kar diya."
                        )
                    } else {
                        LanguageDetector.pick(
                            l,
                            "Habit \"${existing.title}\" already exists — didn't add a duplicate.",
                            "हैबिट \"${existing.title}\" पहले से मौजूद है।",
                            "Habit \"${existing.title}\" pehle se hai — duplicate nahi joda."
                        )
                    }
                } else {
                    LanguageDetector.pick(
                        l,
                        "Habit added: \"${a.title}\"$timeLabel",
                        "नई हैबिट जोड़ी गई: \"${a.title}\"$timeLabel",
                        "Habit add ho gayi: \"${a.title}\"$timeLabel"
                    )
                }
                ExecutionResult(true, reply, "HABIT+", l, eng)
            }

            is AgentAction.CompleteHabit -> {
                val updated = db.completeHabitByName(a.title)
                val reply = if (updated != null) {
                    LanguageDetector.pick(
                        l,
                        "Done! \"${updated.title}\" streak is now ${updated.streak} day(s).",
                        "शाबाश! \"${updated.title}\" पूरा हुआ (${updated.streak} दिन स्ट्रीक)।",
                        "Badhiya! \"${updated.title}\" done (${updated.streak} day streak)."
                    )
                } else {
                    "Habit not found: \"${a.title}\""
                }
                ExecutionResult(updated != null, reply, "HABIT ✓", l, eng)
            }

            AgentAction.ListHabits -> {
                val habits = db.getHabits()
                val reply = if (habits.isEmpty()) {
                    LanguageDetector.pick(l, "No habits yet. Say \"add habit 9 am morning walk\".", "अभी कोई हैबिट नहीं है।", "Abhi koi habit nahi hai. Bolo \"add habit 9 am morning walk\".")
                } else {
                    habits.joinToString("\n") {
                        val rem = it.reminderTime?.let { r -> " ⏰${com.vyom.agent.reminders.ReminderTimeParser.format12h(r)}" } ?: ""
                        "${if (it.completedToday) "✓" else "○"} ${it.title}$rem (${it.streak}d)"
                    }
                }
                ExecutionResult(true, reply, "HABITS", l, eng)
            }

            is AgentAction.AddTask -> {
                val parsedTime = com.vyom.agent.reminders.ReminderTimeParser.extractHourMinute(a.title)
                val time24 = parsedTime?.let { com.vyom.agent.reminders.ReminderTimeParser.format24h(it.first, it.second) }
                val existing = db.findTaskByTitle(a.title)
                val id = db.addTask(a.title, a.dueLabel, time24)
                if (time24 != null) {
                    com.vyom.agent.reminders.ReminderScheduler.scheduleTask(context, id, a.title, time24)
                }
                val due = if (a.dueLabel != null) " (${a.dueLabel})" else ""
                val timeLabel = time24?.let { " ⏰${com.vyom.agent.reminders.ReminderTimeParser.format12h(it)}" } ?: ""
                val reply = if (existing != null) {
                    LanguageDetector.pick(
                        l,
                        "Task \"${existing.title}\" already exists — didn't add a duplicate.",
                        "टास्क \"${existing.title}\" पहले से मौजूद है।",
                        "Task \"${existing.title}\" pehle se hai — duplicate nahi joda."
                    )
                } else {
                    LanguageDetector.pick(
                        l,
                        "Task added: \"${a.title}\"$due$timeLabel",
                        "टास्क जोड़ा गया: \"${a.title}\"$due$timeLabel",
                        "Task add ho gaya: \"${a.title}\"$due$timeLabel"
                    )
                }
                ExecutionResult(true, reply, "TASK+", l, eng)
            }

            is AgentAction.CompleteTask -> {
                val t = db.completeTaskByName(a.title)
                if (t != null) com.vyom.agent.reminders.ReminderScheduler.cancel(context, com.vyom.agent.reminders.ReminderScheduler.KIND_TASK, t.id)
                val reply = if (t != null) {
                    LanguageDetector.pick(l, "Completed task: \"${t.title}\"", "टास्क पूरा हुआ: \"${t.title}\"", "Task complete: \"${t.title}\"")
                } else "Task not found: \"${a.title}\""
                ExecutionResult(t != null, reply, "TASK ✓", l, eng)
            }

            is AgentAction.DeleteTask -> {
                val t = db.deleteTaskByName(a.title)
                if (t != null) com.vyom.agent.reminders.ReminderScheduler.cancel(context, com.vyom.agent.reminders.ReminderScheduler.KIND_TASK, t.id)
                val reply = if (t != null) "Deleted task: \"${t.title}\"" else "Task not found: \"${a.title}\""
                ExecutionResult(t != null, reply, "TASK-", l, eng)
            }

            AgentAction.ListTasks -> {
                val tasks = db.getTasks()
                val reply = if (tasks.isEmpty()) {
                    LanguageDetector.pick(l, "No tasks yet.", "अभी कोई टास्क नहीं है।", "Abhi koi task nahi hai.")
                } else {
                    tasks.joinToString("\n") {
                        val rem = it.reminderTime?.let { r -> " ⏰${com.vyom.agent.reminders.ReminderTimeParser.format12h(r)}" } ?: ""
                        "${if (it.isDone) "✓" else "•"} ${it.title}${it.dueLabel?.let { d -> " [$d]" } ?: ""}$rem"
                    }
                }
                ExecutionResult(true, reply, "TASKS", l, eng)
            }

            is AgentAction.AddCalendarEvent -> {
                val ok = productivity.addCalendarEvent(a.title, a.hour, a.minute, a.dayOffset, a.durationMin, a.location)
                val reply = if (ok) {
                    LanguageDetector.pick(l, "Opening Calendar to save \"${a.title}\"", "\"${a.title}\" सेव करने के लिए कैलेंडर खोल रहा हूँ", "\"${a.title}\" ke liye calendar khol raha hoon")
                } else "Could not open Calendar"
                ExecutionResult(ok, reply, "CALENDAR", l, eng)
            }

            AgentAction.ListCalendarEvents -> {
                val ok = productivity.openCalendar()
                ExecutionResult(ok, LanguageDetector.pick(l, "Opening Calendar", "कैलेंडर खोल रहा हूँ", "Calendar khol raha hoon"), "CALENDAR", l, eng)
            }

            is AgentAction.SetAlarm -> {
                val timeStr = String.format("%02d:%02d", a.hour, a.minute)
                val nice = com.vyom.agent.reminders.ReminderTimeParser.format12h(timeStr)
                if (prefs.hasScheduledAlarm(a.hour, a.minute)) {
                    val reply = LanguageDetector.pick(
                        l,
                        "An alarm for $nice is already set — didn't create a duplicate.",
                        "$nice का अलार्म पहले से सेट है — दोबारा नहीं लगाया।",
                        "$nice ka alarm pehle se set hai — duplicate nahi lagaya."
                    )
                    ExecutionResult(true, reply, "ALARM EXISTS", l, eng)
                } else {
                    val ok = productivity.setAlarm(a.hour, a.minute, a.label)
                    if (ok) prefs.recordScheduledAlarm(a.hour, a.minute)
                    val reply = if (ok) {
                        LanguageDetector.pick(l, "Alarm set for $nice", "$nice का अलार्म सेट किया गया", "$nice ka alarm lag gaya")
                    } else "Could not set alarm"
                    ExecutionResult(ok, reply, "ALARM", l, eng)
                }
            }

            is AgentAction.SetTimer -> {
                val ok = productivity.setTimer(a.seconds, a.label)
                val mins = a.seconds / 60
                val secs = a.seconds % 60
                val label = if (mins > 0) "${mins}m ${secs}s" else "${secs}s"
                val reply = if (ok) {
                    LanguageDetector.pick(l, "Timer started for $label", "$label का टाइमर शुरू किया", "$label ka timer chalu kar diya")
                } else "Could not start timer"
                ExecutionResult(ok, reply, "TIMER", l, eng)
            }

            is AgentAction.OpenMap -> {
                val loc = if (a.nearby) locationHelper.getCurrentLocation() else null
                val ok = productivity.openMap(a.query, a.navigate, loc?.lat, loc?.lon)
                val reply = when {
                    a.nearby && loc != null -> LanguageDetector.pick(
                        l,
                        "Showing ${a.query} near ${loc.placeName}",
                        "${loc.placeName} के पास ${a.query} दिखा रहा हूँ",
                        "${loc.placeName} ke aas paas ${a.query} dikha raha hoon"
                    )
                    a.navigate -> LanguageDetector.pick(l, "Navigating to ${a.query}", "${a.query} का रास्ता दिखा रहा हूँ", "${a.query} ka rasta dikha raha hoon")
                    else -> LanguageDetector.pick(l, "Showing map for ${a.query}", "${a.query} मैप पर दिखा रहा हूँ", "${a.query} map par dikha raha hoon")
                }
                ExecutionResult(ok, reply, if (a.nearby) "NEAR ME" else "MAPS", l, eng)
            }

            is AgentAction.BrowseUrl -> {
                val ok = productivity.browse(a.urlOrQuery, a.youtube)
                val label = if (a.youtube) "YouTube" else "Browser"
                ExecutionResult(ok, "Opening $label for \"${a.urlOrQuery}\"", label.uppercase(), l, eng)
            }

            is AgentAction.GetWeather -> {
                val devLoc = if (a.city.isNullOrBlank()) locationHelper.getCurrentLocation() else null
                val (ok, msg) = liveInfo.getWeather(a.city, prefs.defaultCity, a.tomorrow, l, devLoc)
                val src = when {
                    !ok -> eng
                    devLoc?.fromGps == true -> "GPS + Open-Meteo"
                    else -> "Open-Meteo"
                }
                ExecutionResult(ok, msg, "WEATHER", l, src)
            }

            is AgentAction.GetNews -> {
                val (ok, msg) = liveInfo.getNews(a.topic, l)
                ExecutionResult(ok, msg, "NEWS", l, if (ok) "Google News" else eng)
            }

            AgentAction.GetDateTime -> {
                ExecutionResult(true, liveInfo.getDateTime(l), "TIME", l, "Local")
            }

            is AgentAction.Calculate -> {
                val (ok, msg) = liveInfo.calculate(a.expression, l)
                ExecutionResult(ok, msg, "MATH", l, "Local")
            }

            is AgentAction.Research -> {
                val activePersona = prefs.selectedPersona
                val isPro = activePersona == com.vyom.agent.model.VyomPersona.EXTRAORDINARY
                val isSwift = activePersona == com.vyom.agent.model.VyomPersona.SWIFT

                // Always direct user to the live Google Search page so they can SEE AND HEAR the answer!
                val openedBrowser = productivity.browse(a.query, youtube = false)

                val geminiAns = if (prefs.geminiApiKey.isNotBlank()) {
                    gemini.research(
                        query = a.query,
                        rawApiKey = prefs.geminiApiKey,
                        lang = l,
                        model = prefs.geminiModel,
                        detailed = isPro,
                        shortOnly = isSwift,
                        personaHint = activePersona.promptStyle
                    )
                } else null

                val ddg = if (geminiAns.isNullOrBlank()) liveInfo.fetchDuckDuckGoSummary(a.query) else null
                val wiki = if (geminiAns.isNullOrBlank() && ddg.isNullOrBlank()) {
                    productivity.fetchWikipediaSummary(a.query, l == DetectedLanguage.HINDI)
                        ?: productivity.fetchWikipediaSummary(a.query, false)
                } else null

                val finalAnswer = geminiAns ?: ddg ?: wiki
                val usedEngine = when {
                    !geminiAns.isNullOrBlank() -> gemini.lastUsedModel ?: "Gemini"
                    !ddg.isNullOrBlank() -> "Web Search"
                    !wiki.isNullOrBlank() -> "Wikipedia"
                    else -> eng
                }
                val badge = if (isPro) "PRO SEARCH" else "SEARCH"

                if (!finalAnswer.isNullOrBlank()) {
                    ExecutionResult(true, finalAnswer, badge, l, usedEngine, launchedExternal = openedBrowser)
                } else {
                    val errNote = if (prefs.geminiApiKey.isNotBlank() && !gemini.lastError.isNullOrBlank()) {
                        "\n(Gemini note: ${gemini.lastError})"
                    } else ""
                    ExecutionResult(
                        true,
                        LanguageDetector.pick(
                            l,
                            "Opening Google Search for \"${a.query}\".$errNote",
                            "\"${a.query}\" के लिए Google Search खोल रहा हूँ।$errNote",
                            "\"${a.query}\" ke liye Google Search khol raha hoon.$errNote"
                        ),
                        badge,
                        l,
                        eng,
                        launchedExternal = openedBrowser
                    )
                }
            }

            is AgentAction.Unknown -> {
                val chatFallback = offlineJarvisReply(a.rawText, l, prefs.selectedPersona.displayName)
                if (chatFallback != null) {
                    ExecutionResult(true, chatFallback, "JARVIS", l, "Local")
                } else {
                    val errHint = if (prefs.geminiApiKey.isNotBlank() && !gemini.lastError.isNullOrBlank()) {
                        "Gemini API issue: ${gemini.lastError}"
                    } else null
                    ExecutionResult(
                        false,
                        LanguageDetector.pick(
                            l,
                            "I'm ready to talk about anything — add your Gemini API key in Settings for full Jarvis conversations, or ask for weather, news, calls, alarms, or apps.",
                            "मैं किसी भी विषय पर बात कर सकता हूँ — फुल जार्विस मोड के लिए Settings में Gemini API key जोड़ें, या मौसम, न्यूज़, कॉल, अलार्म या ऐप पूछें।",
                            "Main kuch bhi baat kar sakta hoon — full Jarvis / OpenAI chat ke liye Settings mein Gemini API key add karo, ya abhi mausam, news, calls, alarm, ya apps bolo."
                        ),
                        "CHAT",
                        l,
                        eng,
                        needsPermissionHint = errHint
                    )
                }
            }
        }
    }

    private fun offlineJarvisReply(raw: String, lang: DetectedLanguage, name: String): String? {
        val low = raw.lowercase().trim()
        return when {
            Regex("\\b(hello|hi|hey|namaste|namaskar|hlo|hallo)\\b").containsMatchIn(low) || low.contains("नमस्ते") || low.contains("हेलो") ->
                LanguageDetector.pick(lang, "Hey! Always online. What are we working on today?", "नमस्ते! मैं तैयार हूँ। आज क्या करना है?", "Hey! Online hoon. Batao, aaj kya plan hai?")
            low.contains("kaise ho") || low.contains("how are you") || low.contains("kya haal") || low.contains("कैसे हो") ->
                LanguageDetector.pick(lang, "Running at 100% and ready to help! How are you doing?", "बिल्कुल ठीक और तैयार! आप कैसे हैं?", "Ekdam mast chal raha hoon aur ready hoon! Tum batao, kaise ho?")
            low.contains("kya kar rahe") || low.contains("what are you doing") || low.contains("क्या कर रहे") ->
                LanguageDetector.pick(lang, "Just standing by like Jarvis, waiting for your next command.", "जार्विस की तरह तैयार बैठा हूँ, आपके अगले आदेश के इंतज़ार में।", "Jarvis ki tarah standby par hoon — bas tumhare agle idea ya command ka wait kar raha hoon.")
            low.contains("who are you") || low.contains("tum kaun") || low.contains("apna naam") || low.contains("तुम कौन") ->
                LanguageDetector.pick(lang, "I'm $name, your personal voice AI assistant built to chat and run your phone hands-free.", "मैं $name हूँ, आपका पर्सनल वॉइस AI असिस्टेंट।", "Main $name hoon — tumhara personal AI agent, bilkul Jarvis ki tarah!")
            low.contains("joke") || low.contains("chutkula") || low.contains("जोक") || low.contains("चुटकुला") ->
                LanguageDetector.pick(
                    lang,
                    "Why do programmers prefer dark mode? Because light attracts bugs!",
                    "टीचर: बिजली कहाँ से आती है? छात्र: मामा के घर से, क्योंकि जब जाती है तो पापा कहते हैं फिर से काट दी!",
                    "Doctor: Aapka dimag kamzor ho raha hai, badam khao. Patient: Yaad rakhunga sir… kya khana tha?"
                )
            low.contains("thank") || low.contains("shukriya") || low.contains("dhanyawad") || low.contains("धन्यवाद") || low.contains("शुक्रिया") ->
                LanguageDetector.pick(lang, "Anytime! Always here whenever you need me.", "कोई बात नहीं! जब चाहें बुला लेना।", "Anytime! Kuch aur chahiye to bas bol dena.")
            low.contains("good morning") || low.contains("suprabhat") || low.contains("सुप्रभात") ->
                LanguageDetector.pick(lang, "Good morning! Let's make today awesome. Want your weather or news?", "सुप्रभात! आज का दिन शानदार बनाएं। मौसम या न्यूज़ सुनना है?", "Good morning! Aaj ka din zabardast banate hain. Mausam ya news bataoon?")
            low.contains("good night") || low.contains("shubh ratri") || low.contains("शुभ रात्रि") ->
                LanguageDetector.pick(lang, "Good night! Sleep well — want me to set a morning alarm?", "शुभ रात्रि! आराम से सोएं। सुबह का अलार्म लगा दूँ?", "Good night! Aaram se so jao — subah ka alarm lagana hai kya?")
            low.contains("bore") || low.contains("बोर") ->
                LanguageDetector.pick(lang, "Let's fix that! Want a quick joke, latest tech news, or should I open YouTube?", "चलो बोरियत दूर करते हैं! जोक सुनना है, न्यूज़, या YouTube खोल दूँ?", "Bore mat ho! Joke sunaoon, latest news bataoon, ya YouTube khol doon?")
            else -> null
        }
    }

    companion object {
        fun isEndConversationPhrase(raw: String): Boolean {
            val low = raw.lowercase().trim()
                .replace(Regex("[.,!?।]"), "")
                .replace(Regex("\\s+"), " ")
            if (low.isBlank()) return false
            val exact = setOf(
                "bas", "bas karo", "bas ab", "ruk", "ruk jao", "ruko", "chup", "chup ho jao", "chup raho",
                "band karo", "sunna band karo", "bolna band karo", "stop", "stop speaking", "stop talking",
                "stop listening", "quiet", "silence", "bye", "ok bye",
                "okay bye", "goodbye", "good bye", "see you", "sleep", "go to sleep",
                "bus", "बस", "बस करो", "रुक जाओ", "रुको", "चुप", "चुप हो जाओ", "चुप रहो",
                "बोलना बंद करो", "बाय", "बंद करो"
            )
            return low in exact ||
                low.startsWith("stop listening") ||
                low.startsWith("stop speaking") ||
                low.startsWith("stop talking") ||
                low.startsWith("sunna band") ||
                low.startsWith("bolna band") ||
                low.endsWith("stop listening") ||
                low.endsWith("stop speaking")
        }
    }

    private fun withAccessibility(
        lang: DetectedLanguage,
        engine: String,
        badge: String,
        block: (VyomAccessibilityService) -> Pair<Boolean, String>
    ): ExecutionResult {
        val svc = VyomAccessibilityService.instance
            ?: return ExecutionResult(
                false,
                LanguageDetector.pick(
                    lang,
                    "Enable \"Vyom Phone Control\" in Accessibility settings to control apps & scroll.",
                    "ऐप्स कंट्रोल और स्क्रॉल करने के लिए Accessibility सेटिंग्स में \"Vyom Phone Control\" चालू करें।",
                    "Apps control aur scroll ke liye Accessibility settings mein \"Vyom Phone Control\" ON karo."
                ),
                badge,
                lang,
                engine,
                needsPermissionHint = "Enable Vyom Accessibility Service"
            )
        val (ok, msg) = block(svc)
        return ExecutionResult(ok, msg, badge, lang, engine)
    }
}
