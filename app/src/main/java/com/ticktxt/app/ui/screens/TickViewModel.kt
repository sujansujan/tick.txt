package com.ticktxt.app.ui.screens

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ticktxt.app.core.calendar.GoogleCalendarSyncManager
import com.ticktxt.app.core.nlp.RulesEngine
import com.ticktxt.app.core.nlp.SmartAddParseResult
import com.ticktxt.app.core.nlp.TickRulesConfig
import com.ticktxt.app.core.notes.NoteFile
import com.ticktxt.app.core.notes.NotesRepository
import com.ticktxt.app.core.reminders.AlarmBroadcastReceiver
import com.ticktxt.app.core.reminders.PermissionDiagnostics
import com.ticktxt.app.core.reminders.ReminderScheduleCalculator
import com.ticktxt.app.core.reminders.ReminderScheduler
import com.ticktxt.app.core.reminders.ReminderSpec
import com.ticktxt.app.core.storage.PersistedSettings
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
    val undoSnapshot: UndoSnapshot? = null,
    val activeAlarmOverlay: ActiveAlarmPayload? = null,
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
            val settings = _uiState.value.settings
            val rules = computeActiveRules(loaded.rulesText, settings, loaded.tasks, loaded.doneLines)
            scheduler.syncTaskSchedules(
                tasks = loaded.tasks,
                now = ZonedDateTime.now(),
                notes = loaded.notes,
                defaultMorningTime = rules.morningTime,
                defaultMaxSnoozes = rules.maxSnoozes
            )
            val diag = scheduler.getPermissionDiagnostics()
            _uiState.update {
                it.copy(
                    tasks = loaded.tasks,
                    doneLines = loaded.doneLines,
                    rulesText = loaded.rulesText,
                    activeRules = rules,
                    notes = loaded.notes,
                    backupCount = baks,
                    permissionDiagnostics = diag,
                    isInitialLoadDone = true
                )
            }
        }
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
        _uiState.update {
            it.copy(
                statusBanner = message,
                undoSnapshot = if (message != null) undo else null
            )
        }
        if (message != null) {
            bannerDismissJob = viewModelScope.launch {
                delay(4000L)
                _uiState.update { it.copy(statusBanner = null, undoSnapshot = null) }
            }
        }
    }

    fun clearStatus() = showStatus(null, null)

    fun updateSettings(updated: PersistedSettings) {
        _uiState.update { it.copy(settings = updated) }
        scheduleRulesRecompute()
        persistIoScope.launch {
            storageRepo.saveSettings(updated)
            TickAsciiWidgetProvider.refreshAllWidgets(appContext)
        }
    }

    fun refreshOnResume() {
        val diag = scheduler.getPermissionDiagnostics()
        _uiState.update { it.copy(permissionDiagnostics = diag) }
        if (!_uiState.value.isInitialLoadDone) return
        viewModelScope.launch(Dispatchers.IO) {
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
            _uiState.update { it.copy(tasks = freshTasks, permissionDiagnostics = diag) }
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
            _uiState.update {
                it.copy(
                    tasks = res.tasks,
                    doneLines = res.doneLines,
                    rulesText = res.rulesText,
                    activeRules = rules,
                    notes = res.notes,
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
            _uiState.update { current ->
                current.copy(
                    tasks = if (mergedTasks != current.tasks) mergedTasks else current.tasks,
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
        val currentRulesText = _uiState.value.rulesText
        val updatedRules = RulesEngine.learnFromTask(currentRulesText, task, dismissed)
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

        var newTask = TodoParser.parseLine(res.formattedTodoLine, snap.tasks.size + 1)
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
        val snap = _uiState.value.undoSnapshot ?: return
        clearStatus()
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
    // Notes Operations (preserving `<!-- tick: rem:... -->` headers)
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
                noteEditMode = startInEditMode
            )
        }
    }

    fun openLinkedNoteByName(rawNoteRef: String) {
        val normalized = NotesRepository.toHumanReadableFilename(rawNoteRef, ".md")
        val target = _uiState.value.notes.firstOrNull {
            it.filename.equals(rawNoteRef, ignoreCase = true) ||
                it.filename.equals(normalized, ignoreCase = true)
        }
        if (target != null) {
            openNoteInPopup(target, startInEditMode = false)
        } else {
            _uiState.update {
                it.copy(
                    activeNotePopupFilename = NEW_NOTE_SENTINEL,
                    noteDraftName = normalized,
                    noteDraftText = "# ${normalized.substringBeforeLast('.')}\n\n",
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
                noteEditMode = true
            )
        }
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
        val safeTargetName = NotesRepository.toHumanReadableFilename(derivedNameSource, ".md")
        val bodyToSave = snap.noteDraftText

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
                val saved = storageRepo.saveNoteBody(filename = origin, bodyContent = toggled)
                _uiState.update { it.copy(notes = saved) }
            }
        }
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
        persistIoScope.launch {
            val targetName = NotesRepository.toHumanReadableFilename(
                draftName.ifBlank { if (originNote != NEW_NOTE_SENTINEL) originNote else "note" },
                ".md"
            )
            val saved = storageRepo.saveNoteBody(
                filename = targetName,
                bodyContent = draftText,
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
            persistIoScope.launch { storageRepo.saveRulesText(updatedRules) }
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
            undoSnapshot = null,
            editingTask = null,
            showAddTaskPopup = false,
            activeNotePopupFilename = null
        )
    }
}
