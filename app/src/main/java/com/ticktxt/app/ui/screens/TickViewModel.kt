package com.ticktxt.app.ui.screens

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ticktxt.app.core.calendar.GoogleCalendarSyncManager
import com.ticktxt.app.core.nlp.RulesEngine
import com.ticktxt.app.core.nlp.SmartAddParseResult
import com.ticktxt.app.core.nlp.SmartAddParser
import com.ticktxt.app.core.nlp.TickRulesConfig
import com.ticktxt.app.core.notes.NoteFile
import com.ticktxt.app.core.notes.NotesRepository
import com.ticktxt.app.core.reminders.AlarmBroadcastReceiver
import com.ticktxt.app.core.reminders.PermissionDiagnostics
import com.ticktxt.app.core.reminders.ReminderScheduleCalculator
import com.ticktxt.app.core.reminders.ReminderScheduler
import com.ticktxt.app.core.reminders.ReminderSpec
import com.ticktxt.app.core.storage.ConflictSnapshot
import com.ticktxt.app.core.storage.PersistedSettings
import com.ticktxt.app.core.storage.TaskSortMode
import com.ticktxt.app.core.storage.TickStorageRepository
import com.ticktxt.app.core.todotxt.RawToken
import com.ticktxt.app.core.todotxt.TodoParser
import com.ticktxt.app.core.todotxt.TodoTask
import com.ticktxt.app.ui.ascii.toggleMarkdownCheckboxAtLine
import com.ticktxt.app.widget.TickAsciiWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class UndoSnapshot(
    val tasks: List<TodoTask>? = null,
    val doneLines: List<String>? = null,
    val deletedNote: Pair<String, String>? = null
)

data class TickUiState(
    val settings: PersistedSettings = PersistedSettings(),
    val tasks: List<TodoTask> = emptyList(),
    val doneLines: List<String> = emptyList(),
    val rulesText: String = TickRulesConfig.DEFAULT_RULES_FILE_CONTENT,
    val activeRules: TickRulesConfig = TickRulesConfig(),
    val notes: List<NoteFile> = emptyList(),
    val activeSnoozes: Map<String, Long> = emptyMap(),
    val conflictSnapshots: List<ConflictSnapshot> = emptyList(),
    val backupCount: Int = 0,
    val isInitialLoadDone: Boolean = false,
    val permissionDiagnostics: PermissionDiagnostics = PermissionDiagnostics(
        canScheduleExactAlarms = true,
        ignoringBatteryOptimizations = false,
        notificationsEnabled = true,
        fullScreenIntentAllowed = true,
        scheduledCount = 0
    ),
    val activeFilter: String = "open",
    val notesTwoColumnMode: Boolean = true,
    val showSearchBar: Boolean = false,
    val searchQuery: String = "",
    val statusBanner: String? = null,
    val undoStack: List<UndoSnapshot> = emptyList(),
    val showBannerUndo: Boolean = false,
    val activeAlarmOverlay: ActiveAlarmPayload? = null,
    val viewingConflict: ConflictSnapshot? = null,
    // Dialog / editor drafts preserved across configuration changes
    val showAddTaskPopup: Boolean = false,
    val smartInput: String = "",
    val addTaskPriority: Char? = null,
    val disabledSpans: Set<String> = emptySet(),
    val dismissedInferredTags: Set<String> = emptySet(),
    val sessionAddedCount: Int = 0,
    val editingTask: TodoTask? = null,
    val editingTaskDraft: String = "",
    val activeNotePopupFilename: String? = null,
    val noteEditMode: Boolean = false,
    val noteDraftName: String = "",
    val noteDraftText: String = "",
    val noteDraftReminders: List<String> = emptyList(),
    val rawEditorKind: String? = null,
    val rawEditorDraft: String = ""
)

class TickViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    val storageRepo = TickStorageRepository(appContext)
    val scheduler = ReminderScheduler(appContext)
    val gcalManager = GoogleCalendarSyncManager(appContext)

    // Non-cancellable I/O scope for ON_STOP autosaves so closing the app never aborts a write mid-flight
    private val persistIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(
        TickUiState(
            settings = storageRepo.loadSettings(),
            permissionDiagnostics = scheduler.getPermissionDiagnostics()
        )
    )
    val uiState: StateFlow<TickUiState> = _uiState.asStateFlow()

    private var bannerDismissJob: Job? = null
    private var rulesRecomputeJob: Job? = null

    init {
        loadInitialData()
    }

    private fun loadInitialData() {
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = storageRepo.loadAllFromSafFolder()
            val baks = storageRepo.getTodoBackupCount()
            val conflicts = storageRepo.listConflictSnapshots()
            val settings = _uiState.value.settings
            val rules = computeActiveRules(loaded.rulesText, settings, loaded.tasks, loaded.doneLines)
            val now = ZonedDateTime.now()
            scheduler.syncTaskSchedules(
                tasks = loaded.tasks,
                now = now,
                notes = loaded.notes,
                defaultMorningTime = rules.morningTime,
                defaultMaxSnoozes = rules.maxSnoozes
            )
            syncDailyDigestAndMidnight(settings, rules, now)
            val diag = scheduler.getPermissionDiagnostics()
            val snoozes = scheduler.getActiveSnoozes()
            _uiState.update {
                it.copy(
                    tasks = loaded.tasks,
                    doneLines = loaded.doneLines,
                    rulesText = loaded.rulesText,
                    activeRules = rules,
                    notes = loaded.notes,
                    activeSnoozes = snoozes,
                    conflictSnapshots = conflicts,
                    backupCount = baks,
                    permissionDiagnostics = diag,
                    isInitialLoadDone = true
                )
            }
        }
    }

    private fun syncDailyDigestAndMidnight(
        settings: PersistedSettings,
        rules: TickRulesConfig,
        now: ZonedDateTime = ZonedDateTime.now()
    ) {
        val digestTime = rules.dailyDigestTime
            ?: TodoParser.parseTimeOrNull(settings.dailyDigestTime)
            ?: LocalTime.of(8, 30)
        val enabled = settings.dailyDigestEnabled || rules.dailyDigestTime != null
        scheduler.scheduleDailyDigest(enabled, digestTime, now)
        scheduler.scheduleMidnightRollover(now)
    }

    private fun computeActiveRules(
        rulesText: String,
        settings: PersistedSettings,
        tasks: List<TodoTask>,
        doneLines: List<String>
    ): TickRulesConfig {
        val base = RulesEngine.parse(rulesText).copy(
            timedReminderDefault = settings.defaultTimedReminder,
            dateOnlyReminderDefault = settings.defaultDateOnlyReminder
        )
        return RulesEngine.withHistoricalLearning(base, tasks, doneLines)
    }

    private fun scheduleRulesRecompute() {
        rulesRecomputeJob?.cancel()
        rulesRecomputeJob = viewModelScope.launch(Dispatchers.Default) {
            val snap = _uiState.value
            val computed = computeActiveRules(snap.rulesText, snap.settings, snap.tasks, snap.doneLines)
            _uiState.update { it.copy(activeRules = computed) }
        }
    }

    fun showStatus(message: String?, undo: UndoSnapshot? = null) {
        bannerDismissJob?.cancel()
        _uiState.update { current ->
            val nextStack = if (undo != null) {
                (current.undoStack + undo).takeLast(MAX_UNDO_STACK)
            } else {
                current.undoStack
            }
            current.copy(
                statusBanner = message,
                undoStack = nextStack,
                showBannerUndo = message != null && undo != null
            )
        }
        if (message != null) {
            bannerDismissJob = viewModelScope.launch {
                delay(4200L)
                _uiState.update { it.copy(statusBanner = null, showBannerUndo = false) }
            }
        }
    }

    fun clearStatus() {
        bannerDismissJob?.cancel()
        _uiState.update { it.copy(statusBanner = null, showBannerUndo = false) }
    }

    fun updateSettings(updated: PersistedSettings) {
        _uiState.update { it.copy(settings = updated) }
        scheduleRulesRecompute()
        persistIoScope.launch {
            storageRepo.saveSettings(updated)
            syncDailyDigestAndMidnight(updated, _uiState.value.activeRules)
            TickAsciiWidgetProvider.refreshAllWidgets(appContext)
        }
    }

    fun cycleSortMode() {
        val current = _uiState.value.settings
        val modes = TaskSortMode.entries
        val next = modes[(modes.indexOf(current.sortMode) + 1) % modes.size]
        updateSettings(current.copy(sortMode = next))
        showStatus("[Sort: ${next.label}]")
    }

    fun refreshOnResume() {
        val diag = scheduler.getPermissionDiagnostics()
        _uiState.update { it.copy(permissionDiagnostics = diag) }
        if (!_uiState.value.isInitialLoadDone) return
        viewModelScope.launch(Dispatchers.IO) {
            val snoozes = scheduler.getActiveSnoozes()
            val conflicts = storageRepo.listConflictSnapshots()
            // Skip expensive SAF stream reads if SAF file timestamps & sizes haven't changed
            if (!storageRepo.hasSafChangedSinceLastLoad()) {
                _uiState.update {
                    it.copy(
                        activeSnoozes = snoozes,
                        conflictSnapshots = conflicts,
                        permissionDiagnostics = scheduler.getPermissionDiagnostics()
                    )
                }
                return@launch
            }
            val res = storageRepo.loadAllFromSafFolder()
            val latestBaks = storageRepo.getTodoBackupCount()
            val settings = _uiState.value.settings
            val rules = computeActiveRules(res.rulesText, settings, res.tasks, res.doneLines)
            scheduler.syncTaskSchedules(
                tasks = res.tasks,
                now = ZonedDateTime.now(),
                notes = res.notes,
                defaultMorningTime = rules.morningTime,
                defaultMaxSnoozes = rules.maxSnoozes
            )
            val freshDiag = scheduler.getPermissionDiagnostics()
            _uiState.update {
                it.copy(
                    tasks = res.tasks,
                    doneLines = res.doneLines,
                    rulesText = res.rulesText,
                    activeRules = rules,
                    notes = res.notes,
                    activeSnoozes = snoozes,
                    conflictSnapshots = storageRepo.listConflictSnapshots(),
                    backupCount = latestBaks,
                    permissionDiagnostics = freshDiag
                )
            }
        }
    }

    fun refreshTasksFromBroadcast(statusMsg: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val freshTasks = storageRepo.loadTasks()
            TickAsciiWidgetProvider.refreshAllWidgets(appContext)
            val diag = scheduler.getPermissionDiagnostics()
            val snoozes = scheduler.getActiveSnoozes()
            _uiState.update {
                it.copy(
                    tasks = freshTasks,
                    activeSnoozes = snoozes,
                    permissionDiagnostics = diag
                )
            }
            scheduleRulesRecompute()
            withContext(Dispatchers.Main) {
                showStatus(statusMsg, undo = null)
            }
        }
    }

    fun reloadAllFromSafOrDisk(customSafUriStr: String? = null, onLoaded: () -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = storageRepo.loadAllFromSafFolder(customSafUriStr)
            val latestBaks = storageRepo.getTodoBackupCount()
            val settings = _uiState.value.settings
            val rules = computeActiveRules(res.rulesText, settings, res.tasks, res.doneLines)
            scheduler.syncTaskSchedules(
                tasks = res.tasks,
                now = ZonedDateTime.now(),
                forceAll = true,
                notes = res.notes,
                defaultMorningTime = rules.morningTime,
                defaultMaxSnoozes = rules.maxSnoozes
            )
            TickAsciiWidgetProvider.refreshAllWidgets(appContext)
            val diag = scheduler.getPermissionDiagnostics()
            val snoozes = scheduler.getActiveSnoozes()
            val conflicts = storageRepo.listConflictSnapshots()
            _uiState.update {
                it.copy(
                    tasks = res.tasks,
                    doneLines = res.doneLines,
                    rulesText = res.rulesText,
                    activeRules = rules,
                    notes = res.notes,
                    activeSnoozes = snoozes,
                    conflictSnapshots = conflicts,
                    backupCount = latestBaks,
                    permissionDiagnostics = diag,
                    activeNotePopupFilename = null,
                    noteEditMode = false
                )
            }
            withContext(Dispatchers.Main) {
                showStatus("[/ Folder] Loaded ${res.tasks.size} task(s), ${res.notes.size} note(s)")
                onLoaded()
            }
        }
    }

    fun persistAndSchedule(
        updatedTasks: List<TodoTask>,
        exactDelayMillisForLastTask: Long? = null,
        lastTaskRawSpec: String = "0m/n",
        syncLastToCalendar: Boolean = false,
        deletedTasksForCalendarCleanup: List<TodoTask> = emptyList()
    ) {
        val normalized = updatedTasks.mapIndexed { idx, t ->
            val serialized = TodoParser.serializeLine(t)
            t.copy(lineNumber = idx + 1, rawLine = serialized, isDirty = false)
        }
        _uiState.update { it.copy(tasks = normalized) }
        scheduleRulesRecompute()

        val protectedIds = mutableSetOf<String>()
        if (exactDelayMillisForLastTask != null && normalized.isNotEmpty()) {
            val lastTask = normalized.last()
            val remId = "${lastTask.stableId}|$lastTaskRawSpec"
            protectedIds.add(remId)
            scheduleExactDelayNotification(lastTask, exactDelayMillisForLastTask, lastTaskRawSpec)
        }

        persistIoScope.launch {
            var finalTasks = normalized
            val stateSnap = _uiState.value
            if (deletedTasksForCalendarCleanup.isNotEmpty() && gcalManager.hasCalendarPermissions()) {
                for (deleted in deletedTasksForCalendarCleanup) {
                    gcalManager.deleteEventForTask(deleted)
                }
            }
            if (syncLastToCalendar && stateSnap.settings.autoSyncGoogleCalendar && finalTasks.isNotEmpty()) {
                val last = finalTasks.last()
                if (last.dueDate != null && gcalManager.hasCalendarPermissions()) {
                    val (syncedLast, _) = gcalManager.syncTaskToGoogleCalendar(last)
                    finalTasks = finalTasks.dropLast(1) + syncedLast
                }
            }
            val mergedTasks = storageRepo.saveTasks(finalTasks)
            val latestBaks = storageRepo.getTodoBackupCount()
            val conflicts = storageRepo.listConflictSnapshots()
            val rules = stateSnap.activeRules
            scheduler.syncTaskSchedules(
                tasks = mergedTasks,
                now = ZonedDateTime.now(),
                notes = stateSnap.notes,
                protectedReminderIds = protectedIds,
                defaultMorningTime = rules.morningTime,
                defaultMaxSnoozes = rules.maxSnoozes
            )
            TickAsciiWidgetProvider.refreshAllWidgets(appContext)
            val diag = scheduler.getPermissionDiagnostics()
            val snoozes = scheduler.getActiveSnoozes()
            _uiState.update { current ->
                current.copy(
                    tasks = if (mergedTasks != current.tasks) mergedTasks else current.tasks,
                    activeSnoozes = snoozes,
                    conflictSnapshots = conflicts,
                    backupCount = latestBaks,
                    permissionDiagnostics = diag
                )
            }
        }
    }

    private fun scheduleExactDelayNotification(task: TodoTask, delayMs: Long, rawSpec: String) {
        val safeDelay = delayMs.coerceAtLeast(1_000L)
        val targetEpochMs = System.currentTimeMillis() + safeDelay
        val typeCode = ReminderSpec.parse(rawSpec)?.type?.code
            ?: rawSpec.substringAfter("/", "n").take(1).ifEmpty { "n" }
        scheduler.scheduleRaw(
            reminderId = "${task.stableId}|$rawSpec",
            taskStableId = task.stableId,
            rawSpec = rawSpec,
            taskDescription = task.description,
            typeCode = typeCode,
            triggerEpochMs = targetEpochMs
        )
    }

    fun learnRuleFromSavedTask(task: TodoTask, dismissed: Set<String> = emptySet()) {
        val snap = _uiState.value
        val currentRulesText = snap.rulesText
        val updatedRules = RulesEngine.learnFromTask(
            existingContent = currentRulesText,
            task = task,
            dismissedTags = dismissed,
            historicalModel = snap.activeRules.historicalModel
        )
        if (updatedRules != currentRulesText) {
            _uiState.update { it.copy(rulesText = updatedRules) }
            scheduleRulesRecompute()
            persistIoScope.launch {
                storageRepo.saveRulesText(updatedRules)
            }
        }
    }

    fun submitSmartAdd(res: SmartAddParseResult, keepOpen: Boolean) {
        val snap = _uiState.value
        if (res.isNoteCapture) {
            val fn = NotesRepository.toHumanReadableFilename(res.noteTitle ?: "quick-note", ".md")
            val content = "# ${res.strippedTitle}\n"
            persistIoScope.launch {
                val saved = storageRepo.saveNoteBody(fn, content)
                _uiState.update { it.copy(notes = saved) }
            }
            _uiState.update {
                it.copy(
                    smartInput = "",
                    addTaskPriority = null,
                    disabledSpans = emptySet(),
                    dismissedInferredTags = emptySet(),
                    sessionAddedCount = if (keepOpen) it.sessionAddedCount + 1 else 0,
                    showAddTaskPopup = keepOpen
                )
            }
            return
        }

        val previousTasks = snap.tasks
        val (newTask, chosenSpec) = buildTaskFromParseResult(res, snap)
        learnRuleFromSavedTask(newTask, snap.dismissedInferredTags)
        val updatedList = snap.tasks + newTask
        persistAndSchedule(
            updatedTasks = updatedList,
            exactDelayMillisForLastTask = res.exactOffsetMillis,
            lastTaskRawSpec = chosenSpec,
            syncLastToCalendar = true
        )
        _uiState.update {
            it.copy(
                smartInput = "",
                addTaskPriority = null,
                disabledSpans = emptySet(),
                dismissedInferredTags = emptySet(),
                sessionAddedCount = if (keepOpen) it.sessionAddedCount + 1 else 0,
                showAddTaskPopup = keepOpen
            )
        }
        if (!keepOpen) {
            showStatus("[+ Added] ${newTask.description}", UndoSnapshot(tasks = previousTasks))
        }
    }

    /**
     * Batch multi-line capture: parses every non-blank line through `SmartAddParser`
     * (stripping pasted bullet prefixes like `- `, `* `, `• `, `1. `) in a single atomic save.
     */
    fun submitBatchSmartAdd(rawMultiline: String, now: LocalDateTime) {
        val snap = _uiState.value
        val lines = rawMultiline.lines()
            .map { it.trim().replace(Regex("^(?:[-*•]|\\d+[.)]|\\[[ xX]\\])\\s+"), "").trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return

        val previousTasks = snap.tasks
        val addedTasks = mutableListOf<TodoTask>()
        for ((offset, line) in lines.withIndex()) {
            val parsed = SmartAddParser.parse(line, now, snap.activeRules)
            if (!parsed.isNoteCapture) {
                val (task, _) = buildTaskFromParseResult(parsed, snap.copy(tasks = snap.tasks + addedTasks), offset)
                addedTasks.add(task)
            }
        }
        if (addedTasks.isEmpty()) return

        persistAndSchedule(snap.tasks + addedTasks)
        _uiState.update {
            it.copy(
                smartInput = "",
                addTaskPriority = null,
                disabledSpans = emptySet(),
                dismissedInferredTags = emptySet(),
                sessionAddedCount = 0,
                showAddTaskPopup = false
            )
        }
        showStatus("[+ Batch] Added ${addedTasks.size} task(s)", UndoSnapshot(tasks = previousTasks))
    }

    private fun buildTaskFromParseResult(
        res: SmartAddParseResult,
        snap: TickUiState,
        extraIndexOffset: Int = 0
    ): Pair<TodoTask, String> {
        var newTask = TodoParser.parseLine(res.formattedTodoLine, snap.tasks.size + 1 + extraIndexOffset)
        if (snap.dismissedInferredTags.isNotEmpty()) {
            val filteredTokens = newTask.bodyTokens.filterNot { tok ->
                when (tok) {
                    is RawToken.Project -> "+${tok.name}" in snap.dismissedInferredTags || tok.rawText in snap.dismissedInferredTags
                    is RawToken.ContextTag -> "@${tok.name}" in snap.dismissedInferredTags || tok.rawText in snap.dismissedInferredTags
                    else -> tok.rawText in snap.dismissedInferredTags
                }
            }
            newTask = newTask.copy(bodyTokens = filteredTokens, isDirty = true)
        }
        if (snap.addTaskPriority != null && newTask.priority == null) {
            newTask = newTask.copy(priority = snap.addTaskPriority, isDirty = true)
        }
        val chosenSpec = if (newTask.reminderSpecs.isNotEmpty()) {
            newTask.reminderSpecs.first()
        } else {
            val fallback = if (newTask.dueTime != null) snap.settings.defaultTimedReminder else snap.settings.defaultDateOnlyReminder
            if (!res.suppressReminder && (newTask.dueDate != null || res.exactOffsetMillis != null)) {
                newTask = TodoParser.withReplacedMultiTag(newTask, "rem", listOf(fallback))
            }
            fallback
        }
        return newTask to chosenSpec
    }

    fun bumpTaskDueDateByOneDay(task: TodoTask) {
        val currentList = _uiState.value.tasks
        val today = LocalDate.now()
        val baseDate = task.dueDate?.takeIf { !it.isBefore(today) } ?: today
        val nextDue = baseDate.plusDays(1)
        val bumped = TodoParser.withUpdatedTag(task, "due", nextDue.toString())
        persistAndSchedule(currentList.map { if (it.lineNumber == task.lineNumber) bumped else it })
        showStatus("[+1d] ${task.description} -> $nextDue", UndoSnapshot(tasks = currentList))
    }

    /**
     * 1-tap morning overdue triage: reschedules all overdue open tasks to today in one atomic save.
     */
    fun rescheduleAllOverdueToToday(now: LocalDateTime = LocalDateTime.now()) {
        val currentList = _uiState.value.tasks
        val today = now.toLocalDate()
        var movedCount = 0
        val updated = currentList.map { task ->
            val d = task.dueDate
            val isOverdue = !task.isBlankOrComment && !task.isHidden && !task.isCompleted && d != null && (
                d.isBefore(today) ||
                    (d == today && task.dueTime != null && LocalDateTime.of(d, task.dueTime!!).isBefore(now))
                )
            if (isOverdue) {
                movedCount++
                var res = TodoParser.withUpdatedTag(task, "due", today.toString())
                if (d == today && task.dueTime != null) {
                    // Push past same-day overdue time to +1h so it leaves the Overdue bucket cleanly
                    val bumpedTime = now.plusHours(1).withMinute(0).toLocalTime()
                    res = TodoParser.withUpdatedTag(res, "duetime", "%02d:%02d".format(bumpedTime.hour, bumpedTime.minute))
                }
                res
            } else {
                task
            }
        }
        if (movedCount == 0) return
        persistAndSchedule(updated)
        showStatus("[-> Today] Moved $movedCount overdue task(s)", UndoSnapshot(tasks = currentList))
    }

    fun snoozeTaskByPreset(task: TodoTask, preset: String = "1h") {
        val rules = _uiState.value.activeRules
        val rawSpec = task.reminderSpecs.firstOrNull() ?: _uiState.value.settings.defaultTimedReminder
        val parsedSpec = ReminderSpec.parse(rawSpec)
        val maxAllowed = parsedSpec?.maxSnoozes ?: rules.maxSnoozes
        val targetZdt = ReminderScheduleCalculator.computeSnoozeTarget(ZonedDateTime.now(), preset, rules.morningTime)
        val targetEpochMs = targetZdt.toInstant().toEpochMilli()
        val typeCode = parsedSpec?.type?.code ?: "n"

        persistIoScope.launch {
            val snoozeStore = scheduler.getSnoozeStateStore()
            val allowed = snoozeStore.recordSnooze(task.stableId, rawSpec, targetEpochMs, maxAllowed)
            if (!allowed) {
                withContext(Dispatchers.Main) { showStatus("[!] Max snoozes reached ($maxAllowed)") }
                return@launch
            }
            scheduler.scheduleRaw(
                reminderId = "${task.stableId}|$rawSpec",
                taskStableId = task.stableId,
                rawSpec = rawSpec,
                taskDescription = task.description,
                typeCode = typeCode,
                triggerEpochMs = targetEpochMs
            )
            val freshSnoozes = scheduler.getActiveSnoozes()
            _uiState.update { it.copy(activeSnoozes = freshSnoozes) }
            val fmtTime = targetZdt.format(DateTimeFormatter.ofPattern("HH:mm"))
            withContext(Dispatchers.Main) {
                showStatus("[zZ Snooze] ${task.description} -> $fmtTime")
            }
        }
    }

    fun cancelSnoozeForTask(task: TodoTask) {
        persistIoScope.launch {
            scheduler.clearSnoozeForTask(task.stableId)
            val snap = _uiState.value
            scheduler.syncTaskSchedules(
                tasks = snap.tasks,
                now = ZonedDateTime.now(),
                notes = snap.notes,
                defaultMorningTime = snap.activeRules.morningTime,
                defaultMaxSnoozes = snap.activeRules.maxSnoozes
            )
            val freshSnoozes = scheduler.getActiveSnoozes()
            _uiState.update { it.copy(activeSnoozes = freshSnoozes) }
            withContext(Dispatchers.Main) {
                showStatus("[zZ Cleared] ${task.description}")
            }
        }
    }

    fun setTaskPriority(task: TodoTask, newPri: Char?) {
        val currentList = _uiState.value.tasks
        val updated = task.copy(priority = newPri, isDirty = true)
        persistAndSchedule(currentList.map { if (it.lineNumber == task.lineNumber) updated else it })
        val msg = if (newPri != null) "[($newPri)] ${task.description}" else "[Pri cleared] ${task.description}"
        showStatus(msg, UndoSnapshot(tasks = currentList))
    }

    fun deleteTask(task: TodoTask) {
        val currentList = _uiState.value.tasks
        persistAndSchedule(
            updatedTasks = currentList.filterNot { it.lineNumber == task.lineNumber },
            deletedTasksForCalendarCleanup = listOf(task)
        )
        showStatus("[X Delete] ${task.description}", UndoSnapshot(tasks = currentList))
    }

    fun completeOrReopenTask(task: TodoTask) {
        val currentList = _uiState.value.tasks
        val updated = if (task.isCompleted) {
            TodoParser.markIncomplete(task) to null
        } else {
            TodoParser.markCompleted(task, LocalDate.now())
        }
        val nextList = currentList.map {
            if (it.lineNumber == task.lineNumber) updated.first else it
        } + listOfNotNull(
            updated.second?.copy(lineNumber = currentList.size + 1)
        )
        if (!task.isCompleted) {
            persistIoScope.launch { scheduler.clearSnoozeForTask(task.stableId) }
        }
        persistAndSchedule(nextList)
        val msg = if (task.isCompleted) "[< Reopen] ${task.description}" else "[x Done] ${task.description}"
        showStatus(msg, UndoSnapshot(tasks = currentList))
    }

    fun archiveAllCompletedTasks() {
        val snap = _uiState.value
        val completed = snap.tasks.filter { it.isCompleted }
        if (completed.isEmpty()) return
        val previousTasks = snap.tasks
        val previousDone = snap.doneLines
        persistIoScope.launch {
            val (remaining, newDone, count) = storageRepo.archiveCompletedTasks(previousTasks, previousDone)
            scheduler.syncTaskSchedules(
                tasks = remaining,
                now = ZonedDateTime.now(),
                notes = _uiState.value.notes,
                defaultMorningTime = _uiState.value.activeRules.morningTime,
                defaultMaxSnoozes = _uiState.value.activeRules.maxSnoozes
            )
            TickAsciiWidgetProvider.refreshAllWidgets(appContext)
            val bCount = storageRepo.getTodoBackupCount()
            _uiState.update {
                it.copy(
                    tasks = remaining,
                    doneLines = newDone,
                    backupCount = bCount
                )
            }
            scheduleRulesRecompute()
            withContext(Dispatchers.Main) {
                showStatus(
                    "[x Archive] Moved $count task(s) to done.txt",
                    UndoSnapshot(tasks = previousTasks, doneLines = previousDone)
                )
            }
        }
    }

    fun archiveSingleCompletedTask(task: TodoTask) {
        val snap = _uiState.value
        val previousTasks = snap.tasks
        val previousDone = snap.doneLines
        val remaining = previousTasks.filterNot { it.lineNumber == task.lineNumber }
        val serialized = TodoParser.serializeLine(task).trim()
        val newDone = previousDone + serialized
        _uiState.update { it.copy(doneLines = newDone) }
        persistIoScope.launch {
            storageRepo.saveDoneLines(newDone)
        }
        persistAndSchedule(remaining)
        showStatus(
            "[x Archive] ${task.description}",
            UndoSnapshot(tasks = previousTasks, doneLines = previousDone)
        )
    }

    fun performUndo() {
        val stack = _uiState.value.undoStack
        if (stack.isEmpty()) return
        val snap = stack.last()
        val remainingStack = stack.dropLast(1)
        bannerDismissJob?.cancel()
        _uiState.update {
            it.copy(
                undoStack = remainingStack,
                statusBanner = if (remainingStack.isNotEmpty()) "[< Undone] (${remainingStack.size} more)" else "[< Undone]",
                showBannerUndo = remainingStack.isNotEmpty()
            )
        }
        bannerDismissJob = viewModelScope.launch {
            delay(3500L)
            _uiState.update { it.copy(statusBanner = null, showBannerUndo = false) }
        }

        if (snap.doneLines != null) {
            val restoredDone = snap.doneLines
            _uiState.update { it.copy(doneLines = restoredDone) }
            persistIoScope.launch { storageRepo.saveDoneLines(restoredDone) }
        }
        if (snap.tasks != null) {
            persistAndSchedule(snap.tasks)
        }
        if (snap.deletedNote != null) {
            val (restoredName, restoredRaw) = snap.deletedNote
            persistIoScope.launch {
                val saved = storageRepo.saveNote(restoredName, restoredRaw)
                resyncNoteReminders(saved)
                _uiState.update { it.copy(notes = saved) }
            }
        }
    }

    fun restoreLatestBackup(onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val restored = storageRepo.restoreLatestTodoBackup()
            val bCount = storageRepo.getTodoBackupCount()
            if (restored != null) {
                val rules = _uiState.value.activeRules
                scheduler.syncTaskSchedules(
                    tasks = restored,
                    now = ZonedDateTime.now(),
                    forceAll = true,
                    notes = _uiState.value.notes,
                    defaultMorningTime = rules.morningTime,
                    defaultMaxSnoozes = rules.maxSnoozes
                )
                TickAsciiWidgetProvider.refreshAllWidgets(appContext)
                _uiState.update { it.copy(tasks = restored, backupCount = bCount) }
                scheduleRulesRecompute()
                withContext(Dispatchers.Main) {
                    showStatus("[< Backup] Restored ${restored.size} task(s)")
                    onResult(true)
                }
            } else {
                _uiState.update { it.copy(backupCount = bCount) }
                withContext(Dispatchers.Main) {
                    showStatus("[< Backup] No backup snapshots available")
                    onResult(false)
                }
            }
        }
    }

    fun openConflictViewer(snapshot: ConflictSnapshot) {
        _uiState.update { it.copy(viewingConflict = snapshot) }
    }

    fun closeConflictViewer() {
        _uiState.update { it.copy(viewingConflict = null) }
    }

    fun resolveConflict(filename: String) {
        _uiState.update { it.copy(viewingConflict = null) }
        persistIoScope.launch {
            storageRepo.resolveConflictSnapshot(filename)
            val remaining = storageRepo.listConflictSnapshots()
            _uiState.update { it.copy(conflictSnapshots = remaining) }
            withContext(Dispatchers.Main) {
                showStatus("[x Conflict] Resolved $filename")
            }
        }
    }

    fun syncAllToGoogleCalendar() {
        viewModelScope.launch(Dispatchers.IO) {
            val current = _uiState.value.tasks
            val (syncedList, count) = gcalManager.syncAllDueTasks(current)
            val merged = storageRepo.saveTasks(syncedList)
            TickAsciiWidgetProvider.refreshAllWidgets(appContext)
            _uiState.update { it.copy(tasks = merged) }
            withContext(Dispatchers.Main) {
                showStatus("[# GCal] Synced $count task(s)")
            }
        }
    }

    fun syncSingleTaskToGoogleCalendar(
        targetLineNumber: Int,
        parsed: TodoTask,
        onFallbackOpenApp: () -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val (synced, ok) = gcalManager.syncTaskToGoogleCalendar(parsed)
            withContext(Dispatchers.Main) {
                if (ok) {
                    val current = _uiState.value.tasks
                    persistAndSchedule(current.map { if (it.lineNumber == targetLineNumber) synced else it })
                    _uiState.update { it.copy(editingTask = null) }
                    showStatus("[# GCal] Synced")
                } else {
                    onFallbackOpenApp()
                }
            }
        }
    }

    // =========================================================================
    // In-App Alarm Overlay Handlers (with SnoozeStateStore + Recurrence support)
    // =========================================================================

    fun triggerFullNotification(taskTitle: String, rawSpec: String = "0m/n", taskId: String = "immediate") {
        val remId = "$taskId|$rawSpec"
        val notifId = (remId.hashCode() and 0x7FFFFFFF).coerceAtLeast(100)
        cancelShadeNotification(notifId)
        AlarmAudioController.playForSpec(appContext, ReminderSpec.parse(rawSpec))
        _uiState.update {
            it.copy(
                activeAlarmOverlay = ActiveAlarmPayload(
                    reminderId = remId,
                    taskId = taskId,
                    taskTitle = taskTitle,
                    rawSpec = rawSpec,
                    notifId = notifId
                )
            )
        }
    }

    fun showAlarmOverlayFromBroadcast(payload: ActiveAlarmPayload) {
        cancelShadeNotification(payload.notifId)
        _uiState.update { it.copy(activeAlarmOverlay = payload) }
    }

    fun dismissAlarmOverlayToTray() {
        val alarm = _uiState.value.activeAlarmOverlay ?: return
        AlarmAudioController.stopAll()
        AlarmBroadcastReceiver.postTrayNotificationOnDismiss(
            context = appContext,
            reminderId = alarm.reminderId,
            taskId = alarm.taskId,
            rawSpec = alarm.rawSpec,
            taskTitle = alarm.taskTitle,
            notifId = alarm.notifId
        )
        _uiState.update { it.copy(activeAlarmOverlay = null) }
    }

    fun snoozeAlarmOverlay(presetSpec: String) {
        val alarm = _uiState.value.activeAlarmOverlay ?: return
        AlarmAudioController.stopAll()
        cancelShadeNotification(alarm.notifId)
        val rules = _uiState.value.activeRules
        val parsedSpec = ReminderSpec.parse(alarm.rawSpec)
        val maxAllowed = parsedSpec?.maxSnoozes ?: rules.maxSnoozes
        val targetZdt = ReminderScheduleCalculator.computeSnoozeTarget(
            ZonedDateTime.now(),
            presetSpec,
            rules.morningTime
        )
        val targetEpochMs = targetZdt.toInstant().toEpochMilli()
        val typeCode = parsedSpec?.type?.code ?: "n"

        _uiState.update { it.copy(activeAlarmOverlay = null) }
        persistIoScope.launch {
            val snoozeStore = scheduler.getSnoozeStateStore()
            val allowed = snoozeStore.recordSnooze(alarm.taskId, alarm.rawSpec, targetEpochMs, maxAllowed)
            if (!allowed) {
                withContext(Dispatchers.Main) {
                    showStatus("[!] Max snoozes reached ($maxAllowed)")
                }
                return@launch
            }
            scheduler.scheduleRaw(
                reminderId = alarm.reminderId,
                taskStableId = alarm.taskId,
                rawSpec = alarm.rawSpec,
                taskDescription = alarm.taskTitle,
                typeCode = typeCode,
                triggerEpochMs = targetEpochMs
            )
            val freshSnoozes = scheduler.getActiveSnoozes()
            _uiState.update { it.copy(activeSnoozes = freshSnoozes) }
            val fmtTime = targetZdt.format(DateTimeFormatter.ofPattern("HH:mm"))
            withContext(Dispatchers.Main) {
                showStatus("[zZ Snooze] Until $fmtTime")
            }
        }
    }

    fun markAlarmOverlayDone() {
        val alarm = _uiState.value.activeAlarmOverlay ?: return
        AlarmAudioController.stopAll()
        cancelShadeNotification(alarm.notifId)
        _uiState.update { it.copy(activeAlarmOverlay = null) }

        persistIoScope.launch {
            scheduler.getSnoozeStateStore().acknowledgeAndDismiss(alarm.taskId, alarm.rawSpec)
        }

        if (!alarm.taskId.startsWith("note:")) {
            val currentList = _uiState.value.tasks
            val targetIdx = currentList.indexOfFirst { !it.isCompleted && it.stableId == alarm.taskId }
                .takeIf { it >= 0 }
                ?: currentList.indexOfFirst { !it.isCompleted && it.description.equals(alarm.taskTitle, ignoreCase = true) }
            if (targetIdx >= 0) {
                val updated = mutableListOf<TodoTask>()
                for ((idx, t) in currentList.withIndex()) {
                    if (idx == targetIdx) {
                        val (doneTask, nextRec) = TodoParser.markCompleted(t, LocalDate.now())
                        updated.add(doneTask)
                        if (nextRec != null) updated.add(nextRec)
                    } else {
                        updated.add(t)
                    }
                }
                persistAndSchedule(updated)
                showStatus("[x Done] ${alarm.taskTitle}", UndoSnapshot(tasks = currentList))
                return
            }
        }
        showStatus("[x Done] ${alarm.taskTitle}")
    }

    fun cancelShadeNotification(notifId: Int) {
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(notifId)
        }
    }

    // =========================================================================
    // Notes Operations (preserving `.txt`/`.md` & `rem:` headers + Promote to Task)
    // =========================================================================

    private fun resyncNoteReminders(updatedNotes: List<NoteFile>) {
        val snap = _uiState.value
        scheduler.syncTaskSchedules(
            tasks = snap.tasks,
            now = ZonedDateTime.now(),
            notes = updatedNotes,
            defaultMorningTime = snap.activeRules.morningTime,
            defaultMaxSnoozes = snap.activeRules.maxSnoozes
        )
    }

    fun openNoteInPopup(note: NoteFile, startInEditMode: Boolean = false) {
        _uiState.update {
            it.copy(
                activeNotePopupFilename = note.filename,
                noteDraftName = note.filename,
                noteDraftText = note.bodyContent,
                noteDraftReminders = note.reminderSpecs,
                noteEditMode = startInEditMode
            )
        }
    }

    fun openLinkedNoteByName(rawNoteRef: String) {
        val defaultExt = if (rawNoteRef.endsWith(".txt", ignoreCase = true)) ".txt" else ".md"
        val normalized = NotesRepository.toHumanReadableFilename(rawNoteRef, defaultExt)
        val target = _uiState.value.notes.firstOrNull {
            it.filename.equals(rawNoteRef, ignoreCase = true) ||
                it.filename.equals(normalized, ignoreCase = true) ||
                it.filename.substringBeforeLast('.').equals(rawNoteRef.substringBeforeLast('.'), ignoreCase = true)
        }
        if (target != null) {
            openNoteInPopup(target, startInEditMode = false)
        } else {
            _uiState.update {
                it.copy(
                    activeNotePopupFilename = NEW_NOTE_SENTINEL,
                    noteDraftName = normalized,
                    noteDraftText = "# ${normalized.substringBeforeLast('.')}\n\n",
                    noteDraftReminders = emptyList(),
                    noteEditMode = true
                )
            }
        }
    }

    fun createAndOpenNewMarkdownNote() {
        _uiState.update {
            it.copy(
                activeNotePopupFilename = NEW_NOTE_SENTINEL,
                noteDraftName = "",
                noteDraftText = "",
                noteDraftReminders = emptyList(),
                noteEditMode = true
            )
        }
    }

    fun updateNoteDraftReminders(reminders: List<String>) {
        _uiState.update { it.copy(noteDraftReminders = reminders) }
    }

    fun commitNoteDraftAndClose(closePopup: Boolean = true) {
        val snap = _uiState.value
        val currentOrigin = snap.activeNotePopupFilename ?: return
        val trimmedTitle = snap.noteDraftName.trim()
        val trimmedBody = snap.noteDraftText.trim()

        if (currentOrigin == NEW_NOTE_SENTINEL && trimmedTitle.isEmpty() && trimmedBody.isEmpty()) {
            if (closePopup) {
                _uiState.update { it.copy(noteEditMode = false, activeNotePopupFilename = null) }
            }
            return
        }

        val derivedNameSource = when {
            trimmedTitle.isNotEmpty() -> trimmedTitle
            currentOrigin != NEW_NOTE_SENTINEL -> currentOrigin
            else -> {
                trimmedBody.lines().firstOrNull { it.isNotBlank() }
                    ?.trimStart('#', '-', '*', '>', ' ')
                    ?.take(28)
                    ?.ifBlank { "note-${snap.notes.size + 1}" }
                    ?: "note-${snap.notes.size + 1}"
            }
        }
        val defaultExt = if (currentOrigin.endsWith(".txt", ignoreCase = true)) ".txt" else ".md"
        val safeTargetName = NotesRepository.toHumanReadableFilename(derivedNameSource, defaultExt)
        val bodyToSave = snap.noteDraftText
        val remindersToSave = snap.noteDraftReminders

        if (closePopup) {
            _uiState.update { it.copy(noteEditMode = false, activeNotePopupFilename = null) }
        } else {
            _uiState.update {
                it.copy(
                    noteEditMode = false,
                    activeNotePopupFilename = safeTargetName,
                    noteDraftName = safeTargetName
                )
            }
        }

        persistIoScope.launch {
            val saved = storageRepo.saveNoteBody(
                filename = safeTargetName,
                bodyContent = bodyToSave,
                reminderSpecs = remindersToSave,
                previousFilename = currentOrigin.takeIf { it != NEW_NOTE_SENTINEL }
            )
            resyncNoteReminders(saved)
            _uiState.update { it.copy(notes = saved) }
        }
    }

    fun toggleNoteCardCheckbox(note: NoteFile, lineIdx: Int) {
        val toggledBody = toggleMarkdownCheckboxAtLine(note.bodyContent, lineIdx)
        persistIoScope.launch {
            val saved = storageRepo.saveNoteBody(
                filename = note.filename,
                bodyContent = toggledBody,
                reminderSpecs = note.reminderSpecs
            )
            _uiState.update { it.copy(notes = saved) }
        }
    }

    fun togglePreviewNoteCheckbox(lineIdx: Int) {
        val snap = _uiState.value
        val toggled = toggleMarkdownCheckboxAtLine(snap.noteDraftText, lineIdx)
        _uiState.update { it.copy(noteDraftText = toggled) }
        val origin = snap.activeNotePopupFilename
        if (origin != null && origin != NEW_NOTE_SENTINEL) {
            persistIoScope.launch {
                val saved = storageRepo.saveNoteBody(
                    filename = origin,
                    bodyContent = toggled,
                    reminderSpecs = snap.noteDraftReminders
                )
                _uiState.update { it.copy(notes = saved) }
            }
        }
    }

    /**
     * Promotes a Markdown checklist item (`- [ ] ...`) into a `todo.txt` task
     * with `note:<filename>` backlink automatically attached.
     */
    fun promoteNoteItemToTask(noteFilename: String, rawItemText: String) {
        val cleanText = rawItemText.trim()
        if (cleanText.isEmpty()) return
        val snap = _uiState.value
        val previousTasks = snap.tasks
        val parsed = SmartAddParser.parse(cleanText, LocalDateTime.now(), snap.activeRules)
        var newTask = TodoParser.parseLine(parsed.formattedTodoLine, snap.tasks.size + 1)
        newTask = TodoParser.withUpdatedTag(newTask, "note", noteFilename)
        persistAndSchedule(snap.tasks + newTask)
        showStatus("[+ Task] Promoted from $noteFilename", UndoSnapshot(tasks = previousTasks))
    }

    fun deleteActiveNote() {
        val snap = _uiState.value
        val targetToDelete = snap.activeNotePopupFilename ?: snap.noteDraftName
        if (targetToDelete.isBlank() || targetToDelete == NEW_NOTE_SENTINEL) {
            _uiState.update { it.copy(noteEditMode = false, activeNotePopupFilename = null) }
            return
        }
        val currentNote = snap.notes.firstOrNull { it.filename == targetToDelete }
        val backupRaw = currentNote?.rawContent ?: snap.noteDraftText
        _uiState.update { it.copy(noteEditMode = false, activeNotePopupFilename = null) }
        showStatus("[X Delete] $targetToDelete", UndoSnapshot(deletedNote = targetToDelete to backupRaw))
        persistIoScope.launch {
            val updated = storageRepo.deleteNote(targetToDelete)
            resyncNoteReminders(updated)
            _uiState.update { it.copy(notes = updated) }
        }
    }

    fun autosaveOpenNoteOnStop() {
        val snap = _uiState.value
        val originNote = snap.activeNotePopupFilename ?: return
        if (snap.noteDraftName.isBlank() && snap.noteDraftText.isBlank()) return
        val draftName = snap.noteDraftName
        val draftText = snap.noteDraftText
        val draftReminders = snap.noteDraftReminders
        persistIoScope.launch {
            val defaultExt = if (originNote.endsWith(".txt", ignoreCase = true)) ".txt" else ".md"
            val targetName = NotesRepository.toHumanReadableFilename(
                draftName.ifBlank { if (originNote != NEW_NOTE_SENTINEL) originNote else "note" },
                defaultExt
            )
            val saved = storageRepo.saveNoteBody(
                filename = targetName,
                bodyContent = draftText,
                reminderSpecs = draftReminders,
                previousFilename = originNote.takeIf { it != NEW_NOTE_SENTINEL }
            )
            _uiState.update { it.copy(notes = saved) }
        }
    }

    // =========================================================================
    // Raw Editor & Simple UI State Setters
    // =========================================================================

    fun openRawEditor(kind: String) {
        val snap = _uiState.value
        val draft = if (kind == "rules") snap.rulesText else TodoParser.serializeFile(snap.tasks)
        _uiState.update { it.copy(rawEditorKind = kind, rawEditorDraft = draft) }
    }

    fun updateRawEditorDraft(draft: String) {
        _uiState.update { it.copy(rawEditorDraft = draft) }
    }

    fun closeRawEditor() {
        _uiState.update { it.copy(rawEditorKind = null) }
    }

    fun saveRawEditor() {
        val snap = _uiState.value
        val kind = snap.rawEditorKind ?: return
        if (kind == "rules") {
            val updatedRules = snap.rawEditorDraft
            _uiState.update { it.copy(rulesText = updatedRules, rawEditorKind = null) }
            scheduleRulesRecompute()
            showStatus("[~ Rules] Saved tick.rules.txt")
            persistIoScope.launch {
                storageRepo.saveRulesText(updatedRules)
                syncDailyDigestAndMidnight(_uiState.value.settings, RulesEngine.parse(updatedRules))
            }
        } else {
            val previousTasks = snap.tasks
            val reparsed = TodoParser.parseFile(snap.rawEditorDraft)
            _uiState.update { it.copy(rawEditorKind = null) }
            persistAndSchedule(reparsed)
            showStatus(
                "[# Raw] Saved ${reparsed.count { !it.isBlankOrComment }} task(s)",
                UndoSnapshot(tasks = previousTasks)
            )
        }
    }

    fun setActiveFilter(filter: String) = _uiState.update { it.copy(activeFilter = filter) }
    fun setNotesTwoColumnMode(twoCol: Boolean) = _uiState.update { it.copy(notesTwoColumnMode = twoCol) }
    fun setShowSearchBar(show: Boolean) = _uiState.update {
        it.copy(showSearchBar = show, searchQuery = if (!show) "" else it.searchQuery)
    }
    fun setSearchQuery(q: String) = _uiState.update { it.copy(searchQuery = q) }

    fun openAddTaskPopup(prefillText: String? = null) = _uiState.update {
        it.copy(
            showAddTaskPopup = true,
            sessionAddedCount = 0,
            smartInput = prefillText ?: it.smartInput
        )
    }
    fun closeAddTaskPopup() = _uiState.update { it.copy(showAddTaskPopup = false, sessionAddedCount = 0) }
    fun updateSmartInput(text: String) = _uiState.update {
        it.copy(
            smartInput = text,
            disabledSpans = if (text.isBlank()) emptySet() else it.disabledSpans,
            dismissedInferredTags = if (text.isBlank()) emptySet() else it.dismissedInferredTags
        )
    }
    fun appendSpokenInput(spoken: String) = _uiState.update {
        val next = if (it.smartInput.isBlank()) spoken else "${it.smartInput} $spoken"
        it.copy(smartInput = next)
    }
    fun setAddTaskPriority(pri: Char?) = _uiState.update { it.copy(addTaskPriority = pri) }
    fun disableSpan(spanId: String) = _uiState.update { it.copy(disabledSpans = it.disabledSpans + spanId) }
    fun dismissInferredTag(tag: String) = _uiState.update { it.copy(dismissedInferredTags = it.dismissedInferredTags + tag) }

    fun openEditTask(task: TodoTask) = _uiState.update {
        it.copy(editingTask = task, editingTaskDraft = TodoParser.serializeLine(task))
    }
    fun updateEditingTaskDraft(draft: String) = _uiState.update { it.copy(editingTaskDraft = draft) }
    fun closeEditTask() = _uiState.update { it.copy(editingTask = null) }
    fun saveEditedTask(targetLineNumber: Int, reParsed: TodoTask) {
        val currentList = _uiState.value.tasks
        val oldTask = currentList.firstOrNull { it.lineNumber == targetLineNumber }
        val clearedDueForCal = if (oldTask != null && oldTask.dueDate != null && reParsed.dueDate == null) {
            listOf(oldTask)
        } else {
            emptyList()
        }
        learnRuleFromSavedTask(reParsed)
        persistAndSchedule(
            updatedTasks = currentList.map { if (it.lineNumber == targetLineNumber) reParsed else it },
            deletedTasksForCalendarCleanup = clearedDueForCal
        )
        _uiState.update { it.copy(editingTask = null) }
        showStatus("[+ Saved] ${reParsed.description}", UndoSnapshot(tasks = currentList))
    }

    fun updateNoteDraftName(name: String) = _uiState.update { it.copy(noteDraftName = name) }
    fun updateNoteDraftText(text: String) = _uiState.update { it.copy(noteDraftText = text) }
    fun setNoteEditMode(editMode: Boolean) = _uiState.update { it.copy(noteEditMode = editMode) }
    fun closeModalsForTabSwitch() = _uiState.update {
        it.copy(
            statusBanner = null,
            showBannerUndo = false,
            editingTask = null,
            showAddTaskPopup = false,
            activeNotePopupFilename = null,
            viewingConflict = null
        )
    }

    companion object {
        private const val MAX_UNDO_STACK = 10
    }
}
