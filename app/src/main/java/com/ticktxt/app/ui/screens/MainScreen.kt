package com.ticktxt.app.ui.screens

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items as staggeredItems
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ticktxt.app.core.nlp.SmartAddParser
import com.ticktxt.app.core.notes.NotesRepository
import com.ticktxt.app.core.notes.PlainTextSearchIndex
import com.ticktxt.app.core.reminders.ReminderScheduler
import com.ticktxt.app.core.storage.SwipeLeftAction
import com.ticktxt.app.core.storage.TaskSortMode
import com.ticktxt.app.core.todotxt.TodoParser
import com.ticktxt.app.core.todotxt.TodoTask
import com.ticktxt.app.ui.ascii.AsciiBoxBodyRow
import com.ticktxt.app.ui.ascii.AsciiBoxLeftRightRow
import com.ticktxt.app.ui.ascii.AsciiBoxOptionRow
import com.ticktxt.app.ui.ascii.AsciiFloatingAddButton
import com.ticktxt.app.ui.ascii.AsciiHorizontalBorder
import com.ticktxt.app.ui.ascii.AsciiSectionDivider
import com.ticktxt.app.ui.ascii.AsciiTitledTopBorder
import com.ticktxt.app.ui.ascii.PlainTextSportsAscii
import com.ticktxt.app.ui.ascii.rememberTickHaptics
import com.ticktxt.app.ui.components.AddTaskDialog
import com.ticktxt.app.ui.components.ConflictViewerDialog
import com.ticktxt.app.ui.components.EditTaskDialog
import com.ticktxt.app.ui.components.KeepAsciiMarkdownCard
import com.ticktxt.app.ui.components.NoteEditorDialog
import com.ticktxt.app.ui.components.RawTextEditorDialog
import com.ticktxt.app.ui.components.TagsFilterDialog
import com.ticktxt.app.ui.components.UsableTaskCard
import com.ticktxt.app.ui.theme.LocalTickFontFamily
import com.ticktxt.app.ui.theme.LocalTickPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val NEW_NOTE_SENTINEL = "__NEW_NOTE__"

data class ActiveAlarmPayload(
    val reminderId: String,
    val taskId: String,
    val taskTitle: String,
    val rawSpec: String,
    val notifId: Int = 100
)

private sealed class TaskListEntry(val listKey: String) {
    data class SectionHeader(val id: String, val title: String, val color: Color) : TaskListEntry("hdr:$id")
    data class TaskRow(val task: TodoTask) : TaskListEntry("${task.lineNumber}:${task.rawLine}")
    data class ArchivedRow(val index: Int, val rawLine: String, val parsed: TodoTask) : TaskListEntry("arch:$index:$rawLine")
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: TickViewModel,
    initialSharedText: String? = null,
    quickAddNonce: Int = 0,
    onConsumeSharedText: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptics = rememberTickHaptics()
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val palette = LocalTickPalette.current
    val appFont = LocalTickFontFamily.current
    val monoFont = FontFamily.Monospace

    val uiState by viewModel.uiState.collectAsState()
    val settings = uiState.settings
    val tasks = uiState.tasks
    val doneLines = uiState.doneLines
    val activeRules = uiState.activeRules
    val notes = uiState.notes
    val activeSnoozes = uiState.activeSnoozes
    val conflictSnapshots = uiState.conflictSnapshots
    val backupCount = uiState.backupCount
    val isInitialLoadDone = uiState.isInitialLoadDone
    val activeFilter = uiState.activeFilter
    val notesTwoColumnMode = uiState.notesTwoColumnMode
    val showSearchBar = uiState.showSearchBar
    val searchQuery = uiState.searchQuery
    val statusBanner = uiState.statusBanner
    val showBannerUndo = uiState.showBannerUndo
    val undoStackSize = uiState.undoStack.size
    val activeAlarmOverlay = uiState.activeAlarmOverlay
    val fontScaleSp = settings.fontSizeSp

    // Ephemeral UI-only state
    var completingFlashKeys by remember { mutableStateOf(setOf<String>()) }
    var expandedTriageKey by remember { mutableStateOf<String?>(null) }
    var showEditDueDateWheel by remember { mutableStateOf(false) }
    var showAddDueDateWheel by remember { mutableStateOf(false) }
    var showTagsPopup by remember { mutableStateOf(false) }

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
    val searchFocusRequester = remember { FocusRequester() }
    val addInputFocusRequester = remember { FocusRequester() }

    val searchIndex = remember(tasks, notes) {
        PlainTextSearchIndex().apply { rebuildFromFiles(tasks, notes) }
    }
    val searchHits = remember(searchIndex, searchQuery) {
        if (searchQuery.isBlank()) emptyList() else searchIndex.search(searchQuery)
    }
    val matchedNoteHits = remember(searchHits) {
        searchHits.filter { it.kind == "note" }
    }

    LaunchedEffect(showSearchBar) {
        if (showSearchBar) {
            delay(80L)
            runCatching { searchFocusRequester.requestFocus() }
        }
    }

    // Navigation history for Back Gesture
    var lastCommittedPage by remember { mutableIntStateOf(0) }
    var previousPlace by remember { mutableStateOf<Pair<Int, String>?>(null) }

    LaunchedEffect(pagerState.currentPage) {
        if (pagerState.currentPage != lastCommittedPage) {
            previousPlace = Pair(lastCommittedPage, activeFilter)
            lastCommittedPage = pagerState.currentPage
            expandedTriageKey = null
        }
    }

    fun updateFilterWithHistory(newFilter: String) {
        if (newFilter != activeFilter) {
            previousPlace = Pair(pagerState.currentPage, activeFilter)
            viewModel.setActiveFilter(newFilter)
            expandedTriageKey = null
        }
    }

    // Handle incoming Android Share / CREATE_NOTE intents
    LaunchedEffect(initialSharedText) {
        if (!initialSharedText.isNullOrBlank()) {
            viewModel.openAddTaskPopup(prefillText = initialSharedText)
            onConsumeSharedText()
        }
    }

    // Handle Widget / App Shortcut / Quick Settings Tile direct launch into Smart Add
    LaunchedEffect(quickAddNonce) {
        if (quickAddNonce > 0) {
            viewModel.openAddTaskPopup()
            pagerState.scrollToPage(0)
        }
    }

    // Auto-Focus Keyboard when `[+ Add]` Popup opens
    LaunchedEffect(uiState.showAddTaskPopup, showAddDueDateWheel) {
        if (uiState.showAddTaskPopup && !showAddDueDateWheel) {
            delay(80L)
            runCatching { addInputFocusRequester.requestFocus() }
        }
    }

    // One-Tap Voice-to-Smart-Add launcher
    val voiceInputLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrEmpty()) {
                haptics.confirm()
                viewModel.appendSpokenInput(spoken)
            }
        }
    }

    fun launchVoiceCapture() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak task (e.g. submit report friday by 5)")
        }
        val launched = runCatching {
            voiceInputLauncher.launch(intent)
            true
        }.getOrDefault(false)
        if (!launched) {
            haptics.reject()
            viewModel.showStatus("[!] Voice input unavailable on this device")
        }
    }

    // Lifecycle-Aware Minute-Boundary Clock Tick
    var isAppResumed by remember { mutableStateOf(true) }
    var currentNow by remember { mutableStateOf(LocalDateTime.now()) }
    LaunchedEffect(isAppResumed) {
        while (isAppResumed) {
            currentNow = LocalDateTime.now()
            val delayToNextMinuteMs = (60_000L - (System.currentTimeMillis() % 60_000L)).coerceIn(1_000L, 60_000L)
            delay(delayToNextMinuteMs)
        }
    }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val granted = perms[Manifest.permission.WRITE_CALENDAR] == true
        if (granted) {
            viewModel.syncAllToGoogleCalendar()
        } else {
            haptics.reject()
            viewModel.showStatus("[!] Calendar permission needed")
        }
    }

    val latestTasks by rememberUpdatedState(tasks)

    fun toggleTaskCompletionWithFlash(task: TodoTask) {
        val flashKey = "${task.lineNumber}:${task.rawLine}"
        if (task.isCompleted) {
            haptics.toggle()
            viewModel.completeOrReopenTask(task)
        } else {
            if (flashKey in completingFlashKeys) return
            haptics.confirm()
            completingFlashKeys = completingFlashKeys + flashKey
            coroutineScope.launch {
                delay(240L)
                val stillPresent = latestTasks.firstOrNull { it.lineNumber == task.lineNumber && !it.isCompleted }
                if (stillPresent != null) {
                    viewModel.completeOrReopenTask(stillPresent)
                }
                completingFlashKeys = completingFlashKeys - flashKey
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                isAppResumed = false
                viewModel.autosaveOpenNoteOnStop()
            } else if (event == Lifecycle.Event.ON_RESUME) {
                isAppResumed = true
                currentNow = LocalDateTime.now()
                viewModel.refreshOnResume()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    ReminderScheduler.ACTION_TASKS_UPDATED -> {
                        val msg = intent.getStringExtra("extra_status_msg") ?: "Updated todo.txt"
                        viewModel.refreshTasksFromBroadcast(msg)
                    }
                    ReminderScheduler.ACTION_ALARM_FIRED_UI -> {
                        val remId = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_ID) ?: "notif"
                        val tId = intent.getStringExtra(ReminderScheduler.EXTRA_TASK_ID) ?: "task"
                        val spec = intent.getStringExtra(ReminderScheduler.EXTRA_RAW_SPEC) ?: "0m/n"
                        val title = intent.getStringExtra(ReminderScheduler.EXTRA_TASK_TITLE) ?: "scheduled task"
                        val nId = intent.getIntExtra("extra_notif_id", (remId.hashCode() and 0x7FFFFFFF).coerceAtLeast(100))
                        viewModel.showAlarmOverlayFromBroadcast(ActiveAlarmPayload(remId, tId, title, spec, nId))
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ReminderScheduler.ACTION_TASKS_UPDATED)
            addAction(ReminderScheduler.ACTION_ALARM_FIRED_UI)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    fun handleBackOrEscape(): Boolean {
        when {
            showEditDueDateWheel -> showEditDueDateWheel = false
            showAddDueDateWheel -> showAddDueDateWheel = false
            uiState.viewingConflict != null -> viewModel.closeConflictViewer()
            uiState.rawEditorKind != null -> viewModel.closeRawEditor()
            activeAlarmOverlay != null -> viewModel.dismissAlarmOverlayToTray()
            uiState.editingTask != null -> viewModel.closeEditTask()
            uiState.showAddTaskPopup -> viewModel.closeAddTaskPopup()
            uiState.activeNotePopupFilename != null -> viewModel.commitNoteDraftAndClose(closePopup = true)
            showTagsPopup -> showTagsPopup = false
            expandedTriageKey != null -> expandedTriageKey = null
            showSearchBar -> viewModel.setShowSearchBar(false)
            previousPlace != null && (previousPlace!!.first != pagerState.currentPage || previousPlace!!.second != activeFilter) -> {
                val (prevPage, prevFilter) = previousPlace!!
                previousPlace = null
                viewModel.setActiveFilter(prevFilter)
                lastCommittedPage = prevPage
                coroutineScope.launch { pagerState.animateScrollToPage(prevPage) }
            }
            pagerState.currentPage != 0 || activeFilter != "open" -> {
                previousPlace = null
                viewModel.setActiveFilter("open")
                lastCommittedPage = 0
                coroutineScope.launch { pagerState.animateScrollToPage(0) }
            }
            else -> return false
        }
        return true
    }

    BackHandler(enabled = true) {
        if (!handleBackOrEscape()) {
            (context as? Activity)?.finish()
        }
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val uriStr = uri.toString()
            viewModel.updateSettings(settings.copy(customSafUri = uriStr))
            viewModel.reloadAllFromSafOrDisk(customSafUriStr = uriStr) {
                coroutineScope.launch { pagerState.animateScrollToPage(0) }
            }
        }
    }

    val parsePreview = remember(uiState.smartInput, uiState.disabledSpans, activeRules, currentNow) {
        if (uiState.smartInput.isBlank()) null
        else SmartAddParser.parse(uiState.smartInput, currentNow, activeRules, uiState.disabledSpans)
    }

    fun handleSubmitSmartAdd(keepOpen: Boolean) {
        val res = parsePreview ?: return
        haptics.confirm()
        val wasNote = res.isNoteCapture
        viewModel.submitSmartAdd(res, keepOpen)
        if (keepOpen) {
            if (!wasNote) runCatching { addInputFocusRequester.requestFocus() }
        } else {
            focusManager.clearFocus()
            if (wasNote) coroutineScope.launch { pagerState.animateScrollToPage(1) }
        }
    }

    val dynamicProjects = remember(tasks, activeRules) {
        (tasks.flatMap { it.projects } + activeRules.knownProjects).distinct().map { "+$it" }
    }
    val dynamicContexts = remember(tasks, activeRules) {
        (tasks.flatMap { it.contexts } + activeRules.knownContexts).distinct().map { "@$it" }
    }
    val quickTagChips = remember(dynamicProjects, dynamicContexts) {
        (dynamicProjects + dynamicContexts).take(8)
    }

    val todayDate = currentNow.toLocalDate()

    val taskComparator = remember(settings.sortMode) {
        when (settings.sortMode) {
            TaskSortMode.PRIORITY ->
                compareBy<TodoTask> { it.isCompleted }
                    .thenBy { it.priority ?: '[' }
                    .thenBy { it.dueDate ?: LocalDate.MAX }
                    .thenBy { it.dueTime ?: LocalTime.MAX }
                    .thenBy { it.lineNumber }
            TaskSortMode.DUE_DATE ->
                compareBy<TodoTask> { it.isCompleted }
                    .thenBy { it.dueDate ?: LocalDate.MAX }
                    .thenBy { it.dueTime ?: LocalTime.MAX }
                    .thenBy { it.priority ?: '[' }
                    .thenBy { it.lineNumber }
            TaskSortMode.NEWEST ->
                compareBy<TodoTask> { it.isCompleted }
                    .thenByDescending { it.creationDate ?: LocalDate.MIN }
                    .thenByDescending { it.lineNumber }
        }
    }

    val filteredTasks = remember(tasks, activeFilter, searchQuery, searchHits, todayDate, taskComparator) {
        if (activeFilter == "archive" && searchQuery.isBlank()) return@remember emptyList()
        val matchedTaskIds = if (searchQuery.isBlank()) null else searchHits.filter { it.kind == "task" }.map { it.id }.toSet()
        tasks.filter { task ->
            if (task.isBlankOrComment) return@filter false
            if (matchedTaskIds != null && task.stableId !in matchedTaskIds) return@filter false
            val isDeferred = task.thresholdDate != null && task.thresholdDate!!.isAfter(todayDate)
            when {
                matchedTaskIds != null -> true
                activeFilter == "open" -> !task.isCompleted && !task.isHidden && !isDeferred
                activeFilter == "due" -> !task.isCompleted && !task.isHidden && !isDeferred && task.dueDate != null
                activeFilter == "deferred" -> !task.isCompleted && !task.isHidden && isDeferred
                activeFilter == "done" -> task.isCompleted
                activeFilter == "archive" -> false
                activeFilter.startsWith("+") -> !task.isHidden && task.projects.contains(activeFilter.drop(1))
                activeFilter.startsWith("@") -> !task.isHidden && task.contexts.contains(activeFilter.drop(1))
                else -> true
            }
        }.sortedWith(taskComparator)
    }

    val archivedEntries = remember(doneLines, activeFilter, searchQuery) {
        if (activeFilter != "archive") emptyList()
        else {
            val qTerms = searchQuery.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            doneLines.asReversed().mapIndexedNotNull { idx, line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@mapIndexedNotNull null
                if (qTerms.isNotEmpty() && !qTerms.all { trimmed.lowercase().contains(it) }) return@mapIndexedNotNull null
                TaskListEntry.ArchivedRow(idx, trimmed, TodoParser.parseLine(trimmed, idx + 1))
            }
        }
    }

    val taskListEntries: List<TaskListEntry> = remember(filteredTasks, archivedEntries, activeFilter, searchQuery, currentNow, palette) {
        if (activeFilter == "archive") {
            archivedEntries
        } else if (activeFilter != "open" || searchQuery.isNotBlank() || filteredTasks.isEmpty()) {
            filteredTasks.map { TaskListEntry.TaskRow(it) }
        } else {
            val overdue = mutableListOf<TodoTask>()
            val dueToday = mutableListOf<TodoTask>()
            val upcoming = mutableListOf<TodoTask>()
            val someday = mutableListOf<TodoTask>()

            for (t in filteredTasks) {
                val d = t.dueDate
                when {
                    d == null -> someday.add(t)
                    d.isBefore(todayDate) -> overdue.add(t)
                    d == todayDate && t.dueTime != null && LocalDateTime.of(d, t.dueTime!!).isBefore(currentNow) -> overdue.add(t)
                    d == todayDate -> dueToday.add(t)
                    else -> upcoming.add(t)
                }
            }

            val nonEmptyBuckets = listOf(overdue, dueToday, upcoming, someday).count { it.isNotEmpty() }
            if (nonEmptyBuckets <= 1 && overdue.isEmpty()) {
                filteredTasks.map { TaskListEntry.TaskRow(it) }
            } else {
                buildList<TaskListEntry> {
                    if (overdue.isNotEmpty()) {
                        add(TaskListEntry.SectionHeader("overdue", "! OVERDUE (${overdue.size})", palette.priorityA))
                        overdue.forEach { add(TaskListEntry.TaskRow(it)) }
                    }
                    if (dueToday.isNotEmpty()) {
                        add(TaskListEntry.SectionHeader("today", "* TODAY (${dueToday.size})", palette.reminder))
                        dueToday.forEach { add(TaskListEntry.TaskRow(it)) }
                    }
                    if (upcoming.isNotEmpty()) {
                        add(TaskListEntry.SectionHeader("upcoming", "UPCOMING (${upcoming.size})", palette.priorityB))
                        upcoming.forEach { add(TaskListEntry.TaskRow(it)) }
                    }
                    if (someday.isNotEmpty()) {
                        add(TaskListEntry.SectionHeader("someday", "SOMEDAY (${someday.size})", palette.fgMuted))
                        someday.forEach { add(TaskListEntry.TaskRow(it)) }
                    }
                }
            }
        }
    }

    // 7-Day ASCII Scoreboard stats (across both todo.txt completed & done.txt archive)
    val weeklyScoreboard = remember(tasks, doneLines, todayDate) {
        val countsByDate = HashMap<LocalDate, Int>()
        for (t in tasks) {
            if (t.isCompleted && t.completionDate != null) {
                countsByDate[t.completionDate] = (countsByDate[t.completionDate] ?: 0) + 1
            }
        }
        for (line in doneLines) {
            val parsed = TodoParser.parseLine(line)
            val d = parsed.completionDate
            if (d != null) {
                countsByDate[d] = (countsByDate[d] ?: 0) + 1
            }
        }
        (6 downTo 0).map { daysAgo ->
            val d = todayDate.minusDays(daysAgo.toLong())
            val dayLabel = d.format(DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH)).take(2)
            dayLabel to (countsByDate[d] ?: 0)
        }
    }

    val filteredNotes = remember(notes, searchQuery, matchedNoteHits) {
        if (searchQuery.isBlank()) {
            notes
        } else {
            val matchedNames = matchedNoteHits.map { it.id }.toSet()
            notes.filter { it.filename in matchedNames }
        }
    }

    val noteBacklinkCounts = remember(tasks) {
        val counts = HashMap<String, Int>()
        for (t in tasks) {
            if (t.isBlankOrComment) continue
            for (linked in t.linkedNotes) {
                val defaultExt = if (linked.endsWith(".txt", ignoreCase = true)) ".txt" else ".md"
                val key = NotesRepository.toHumanReadableFilename(linked, defaultExt).lowercase()
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        counts
    }

    val completedTodayCount = remember(tasks, doneLines, todayDate) {
        val todayPrefix = "x $todayDate"
        val inTodo = tasks.count { it.isCompleted && it.completionDate == todayDate }
        val inDone = doneLines.count { it.trimStart().startsWith(todayPrefix) }
        inTodo + inDone
    }
    val activeOpenCount = remember(tasks, todayDate) {
        tasks.count {
            !it.isBlankOrComment && !it.isHidden && !it.isCompleted &&
                (it.thresholdDate == null || !it.thresholdDate!!.isAfter(todayDate))
        }
    }
    val deferredCount = remember(tasks, todayDate) {
        tasks.count {
            !it.isBlankOrComment && !it.isHidden && !it.isCompleted &&
                it.thresholdDate != null && it.thresholdDate!!.isAfter(todayDate)
        }
    }
    val headerDateLabel = remember(todayDate) {
        todayDate.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH))
    }

    // =========================================================================
    // FULL-SCREEN 3-OPTION NOTIFICATION OVERLAY
    // =========================================================================
    if (activeAlarmOverlay != null) {
        AsciiFullScreenAlarmSurface(
            taskTitle = activeAlarmOverlay.taskTitle,
            rawSpec = activeAlarmOverlay.rawSpec,
            fontSizeSp = fontScaleSp,
            onSnoozeWithPreset = { presetSpec ->
                haptics.confirm()
                viewModel.snoozeAlarmOverlay(presetSpec)
            },
            onDismiss = {
                haptics.tap()
                viewModel.dismissAlarmOverlayToTray()
            },
            onMarkDone = {
                haptics.confirm()
                viewModel.markAlarmOverlayDone()
            }
        )
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    keyEvent.key == Key.Escape -> handleBackOrEscape()
                    keyEvent.isCtrlPressed && keyEvent.key == Key.N -> {
                        viewModel.openAddTaskPopup()
                        true
                    }
                    keyEvent.isCtrlPressed && keyEvent.key == Key.F -> {
                        viewModel.setShowSearchBar(true)
                        true
                    }
                    keyEvent.isCtrlPressed && keyEvent.key == Key.Z -> {
                        if (uiState.undoStack.isNotEmpty()) {
                            viewModel.performUndo()
                            true
                        } else false
                    }
                    keyEvent.isCtrlPressed && keyEvent.key == Key.One -> {
                        coroutineScope.launch { pagerState.animateScrollToPage(0) }
                        true
                    }
                    keyEvent.isCtrlPressed && keyEvent.key == Key.Two -> {
                        coroutineScope.launch { pagerState.animateScrollToPage(1) }
                        true
                    }
                    keyEvent.isCtrlPressed && keyEvent.key == Key.Three -> {
                        coroutineScope.launch { pagerState.animateScrollToPage(2) }
                        true
                    }
                    else -> false
                }
            }
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // DAILY SCOREBOARD MICRO-HEADER
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = palette.fg, fontWeight = FontWeight.Bold)) { append("tick") }
                        withStyle(SpanStyle(color = palette.project, fontWeight = FontWeight.Bold)) { append(".txt") }
                    },
                    fontSize = 12.sp,
                    fontFamily = monoFont
                )
                val totalTodayPool = completedTodayCount + activeOpenCount
                val scoreColor = if (completedTodayCount > 0 && activeOpenCount == 0) palette.reminder else palette.fgMuted
                Text(
                    text = "[$completedTodayCount/$totalTodayPool done]  $headerDateLabel",
                    color = scoreColor,
                    fontSize = 11.sp,
                    fontFamily = monoFont,
                    fontWeight = if (completedTodayCount > 0 && activeOpenCount == 0) FontWeight.Bold else FontWeight.Normal
                )
            }

            // SWIPEABLE HORIZONTAL PAGER FOR TABS (Tasks <-> Notes <-> Settings)
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) { pageIndex ->
                when (pageIndex) {
                    0 -> {
                        // TAB 0: TASKS
                        Box(modifier = Modifier.fillMaxSize()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 12.dp, vertical = 2.dp)
                            ) {
                                val isTagFiltered = activeFilter.startsWith("+") || activeFilter.startsWith("@")
                                val tagButtonLabel = if (isTagFiltered) " $activeFilter " else "[+@]"

                                AsciiHorizontalBorder()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(text = "| ", color = palette.border, fontSize = 12.sp, fontFamily = monoFont)
                                    Row(
                                        modifier = Modifier
                                            .weight(1f)
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        val allTabCount = tasks.count { !it.isBlankOrComment }
                                        val dueTabCount = tasks.count {
                                            !it.isBlankOrComment && !it.isHidden && !it.isCompleted && it.dueDate != null &&
                                                (it.thresholdDate == null || !it.thresholdDate!!.isAfter(todayDate))
                                        }
                                        val doneTabCount = tasks.count { !it.isBlankOrComment && it.isCompleted }

                                        buildList {
                                            add("open" to (if (activeOpenCount > 0) "Open($activeOpenCount)" else "Open"))
                                            add("due" to (if (dueTabCount > 0) "Due($dueTabCount)" else "Due"))
                                            if (deferredCount > 0 || activeFilter == "deferred") {
                                                add("deferred" to "Defer($deferredCount)")
                                            }
                                            add("done" to (if (doneTabCount > 0) "Done($doneTabCount)" else "Done"))
                                            add("archive" to (if (doneLines.isNotEmpty()) "Arch(${doneLines.size})" else "Arch"))
                                            add("all" to (if (allTabCount > 0) "All($allTabCount)" else "All"))
                                        }.forEach { (fKey, fLabel) ->
                                            val active = activeFilter == fKey && searchQuery.isBlank()
                                            Text(
                                                text = if (active) " $fLabel " else fLabel,
                                                color = if (active) palette.bg else palette.fg,
                                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                                fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                                fontFamily = appFont,
                                                softWrap = false,
                                                maxLines = 1,
                                                modifier = Modifier
                                                    .then(if (active) Modifier.background(palette.project) else Modifier)
                                                    .clickable {
                                                        haptics.tap()
                                                        viewModel.setSearchQuery("")
                                                        updateFilterWithHistory(fKey)
                                                    }
                                                    .padding(vertical = 4.dp, horizontal = 3.dp)
                                            )
                                        }

                                        Text(
                                            text = tagButtonLabel,
                                            color = if (isTagFiltered) palette.bg else palette.fgMuted,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                            fontFamily = appFont,
                                            softWrap = false,
                                            maxLines = 1,
                                            modifier = Modifier
                                                .then(if (isTagFiltered) Modifier.background(palette.contextTag) else Modifier)
                                                .clickable {
                                                    haptics.tap()
                                                    showTagsPopup = true
                                                }
                                                .padding(vertical = 4.dp, horizontal = 3.dp)
                                        )

                                        // 1-Tap Sort Cycle (`Pri | Due | New`)
                                        Text(
                                            text = "[S:${settings.sortMode.label}]",
                                            color = palette.priorityB,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                            fontFamily = monoFont,
                                            softWrap = false,
                                            maxLines = 1,
                                            modifier = Modifier
                                                .clickable {
                                                    haptics.tap()
                                                    viewModel.cycleSortMode()
                                                }
                                                .padding(vertical = 4.dp, horizontal = 3.dp)
                                        )

                                        val searchActive = showSearchBar || searchQuery.isNotBlank()
                                        Text(
                                            text = if (searchActive) " / " else "[/]",
                                            color = if (searchActive) palette.bg else palette.fgMuted,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                            fontFamily = monoFont,
                                            softWrap = false,
                                            maxLines = 1,
                                            modifier = Modifier
                                                .then(if (searchActive) Modifier.background(palette.reminder) else Modifier)
                                                .clickable {
                                                    haptics.tap()
                                                    viewModel.setShowSearchBar(!showSearchBar)
                                                }
                                                .padding(vertical = 4.dp, horizontal = 3.dp)
                                        )
                                    }
                                    Text(text = " |", color = palette.border, fontSize = 12.sp, fontFamily = monoFont)
                                }

                                if (conflictSnapshots.isNotEmpty()) {
                                    AsciiHorizontalBorder(corner = "|")
                                    AsciiBoxLeftRightRow(
                                        left = "! Sync conflict (${conflictSnapshots.size} snapshot)",
                                        right = "[Review ->]",
                                        leftColor = palette.priorityA,
                                        rightColor = palette.priorityB,
                                        fontSizeSp = (fontScaleSp - 2).coerceAtLeast(11),
                                        boldLeft = true,
                                        boldRight = true,
                                        onClick = {
                                            haptics.tap()
                                            viewModel.openConflictViewer(conflictSnapshots.first())
                                        }
                                    )
                                }

                                if (showSearchBar) {
                                    AsciiHorizontalBorder(corner = "|")
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "| / ",
                                            color = palette.reminder,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp,
                                            fontFamily = monoFont
                                        )
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(vertical = 4.dp),
                                            contentAlignment = Alignment.CenterStart
                                        ) {
                                            if (searchQuery.isEmpty()) {
                                                Text(
                                                    text = "Search tasks, notes & archive...",
                                                    color = palette.fgMuted,
                                                    fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                                    fontFamily = monoFont,
                                                    maxLines = 1
                                                )
                                            }
                                            BasicTextField(
                                                value = searchQuery,
                                                onValueChange = { viewModel.setSearchQuery(it) },
                                                singleLine = true,
                                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                                                textStyle = TextStyle(
                                                    fontFamily = monoFont,
                                                    color = palette.fg,
                                                    fontSize = (fontScaleSp - 1).coerceAtLeast(13).sp
                                                ),
                                                cursorBrush = SolidColor(palette.reminder),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .focusRequester(searchFocusRequester)
                                            )
                                        }
                                        Text(
                                            text = "[X]",
                                            color = palette.fgMuted,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp,
                                            fontFamily = monoFont,
                                            modifier = Modifier
                                                .clickable {
                                                    haptics.tap()
                                                    viewModel.setShowSearchBar(false)
                                                    focusManager.clearFocus()
                                                }
                                                .padding(horizontal = 6.dp, vertical = 4.dp)
                                        )
                                        Text(text = " |", color = palette.border, fontSize = 12.sp, fontFamily = monoFont)
                                    }
                                    if (matchedNoteHits.isNotEmpty()) {
                                        AsciiBoxOptionRow(
                                            label = "[/ Notes]",
                                            options = matchedNoteHits.map { it.id to it.title },
                                            selectedValue = "",
                                            onSelect = { noteFile ->
                                                val targetNote = notes.firstOrNull { it.filename == noteFile }
                                                viewModel.setShowSearchBar(false)
                                                coroutineScope.launch { pagerState.animateScrollToPage(1) }
                                                if (targetNote != null) {
                                                    haptics.tap()
                                                    viewModel.openNoteInPopup(targetNote, startInEditMode = false)
                                                }
                                            },
                                            activeColor = palette.project,
                                            fontSizeSp = (fontScaleSp - 2).coerceAtLeast(12)
                                        )
                                    }
                                }
                                val completedInTodoCount = tasks.count { !it.isBlankOrComment && it.isCompleted }
                                if (activeFilter == "done" && completedInTodoCount > 0) {
                                    AsciiHorizontalBorder(corner = "|")
                                    AsciiBoxLeftRightRow(
                                        left = "$completedInTodoCount completed in todo.txt",
                                        right = "[x Archive -> done.txt]",
                                        leftColor = palette.fgMuted,
                                        rightColor = palette.reminder,
                                        fontSizeSp = (fontScaleSp - 2).coerceAtLeast(11),
                                        boldRight = true,
                                        onClick = {
                                            haptics.confirm()
                                            viewModel.archiveAllCompletedTasks()
                                        }
                                    )
                                }
                                AsciiHorizontalBorder()

                                Spacer(modifier = Modifier.height(4.dp))

                                LazyColumn(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth(),
                                    contentPadding = PaddingValues(bottom = 58.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    // 7-Day ASCII Scoreboard at top of Done / Archive views
                                    if ((activeFilter == "done" || activeFilter == "archive") && searchQuery.isBlank()) {
                                        item(key = "weekly_scoreboard") {
                                            val weekTotal = weeklyScoreboard.sumOf { it.second }
                                            val maxDay = (weeklyScoreboard.maxOfOrNull { it.second } ?: 1).coerceAtLeast(1)
                                            val sparkChars = listOf("·", "▁", "▂", "▃", "▄", "▅", "▆", "█")
                                            val barLine = weeklyScoreboard.joinToString("  ") { (lbl, cnt) ->
                                                val idx = if (cnt == 0) 0 else ((cnt.toFloat() / maxDay) * 7f).toInt().coerceIn(1, 7)
                                                "$lbl:${sparkChars[idx]}$cnt"
                                            }
                                            Column(modifier = Modifier.fillMaxWidth()) {
                                                AsciiTitledTopBorder(
                                                    badgeText = "* 7-DAY SCOREBOARD",
                                                    badgeColor = palette.reminder,
                                                    rightBadgeText = "7d:$weekTotal | arch:${doneLines.size}",
                                                    rightBadgeColor = palette.project
                                                )
                                                AsciiBoxBodyRow(
                                                    text = barLine,
                                                    textColor = palette.fg,
                                                    fontSizeSp = (fontScaleSp - 3).coerceAtLeast(11),
                                                    singleLine = true
                                                )
                                                AsciiHorizontalBorder()
                                            }
                                        }
                                    }

                                    if (taskListEntries.isEmpty() && isInitialLoadDone) {
                                        item {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 14.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally
                                            ) {
                                                AsciiTitledTopBorder(
                                                    badgeText = "ALL CLEAR",
                                                    badgeColor = palette.reminder,
                                                    rightBadgeText = activeFilter.uppercase()
                                                )
                                                if (searchQuery.isBlank()) {
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(vertical = 6.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Text(
                                                            text = "|\n|\n|\n|",
                                                            color = palette.border,
                                                            fontSize = 12.sp,
                                                            lineHeight = 15.sp,
                                                            fontFamily = monoFont
                                                        )
                                                        Text(
                                                            text = PlainTextSportsAscii.TROPHY_ART,
                                                            color = palette.priorityB,
                                                            fontSize = 12.sp,
                                                            lineHeight = 15.sp,
                                                            fontFamily = monoFont,
                                                            textAlign = TextAlign.Center,
                                                            modifier = Modifier.weight(1f)
                                                        )
                                                        Text(
                                                            text = "|\n|\n|\n|",
                                                            color = palette.border,
                                                            fontSize = 12.sp,
                                                            lineHeight = 15.sp,
                                                            fontFamily = monoFont
                                                        )
                                                    }
                                                }
                                                AsciiBoxBodyRow(
                                                    text = if (searchQuery.isNotBlank()) {
                                                        "No items matching \"$searchQuery\""
                                                    } else if (activeFilter == "archive") {
                                                        "done.txt archive is empty."
                                                    } else {
                                                        "Zero items in [$activeFilter] -- plain text is clean."
                                                    },
                                                    textColor = palette.fgMuted,
                                                    fontSizeSp = (fontScaleSp - 1).coerceAtLeast(12)
                                                )
                                                AsciiHorizontalBorder(corner = "|")
                                                AsciiBoxLeftRightRow(
                                                    left = "Create a new task",
                                                    right = "[+ Add Task]",
                                                    leftColor = palette.fg,
                                                    rightColor = palette.reminder,
                                                    boldRight = true,
                                                    onClick = {
                                                        haptics.tap()
                                                        viewModel.openAddTaskPopup()
                                                    }
                                                )
                                                AsciiHorizontalBorder()
                                            }
                                        }
                                    } else {
                                        items(taskListEntries, key = { it.listKey }) { entry ->
                                            when (entry) {
                                                is TaskListEntry.SectionHeader -> {
                                                    AsciiSectionDivider(
                                                        title = entry.title,
                                                        accentColor = entry.color,
                                                        rightActionLabel = if (entry.id == "overdue") "[-> Today]" else null,
                                                        rightActionColor = palette.reminder,
                                                        onRightAction = if (entry.id == "overdue") {
                                                            {
                                                                haptics.confirm()
                                                                viewModel.rescheduleAllOverdueToToday(currentNow)
                                                            }
                                                        } else null
                                                    )
                                                }
                                                is TaskListEntry.ArchivedRow -> {
                                                    val archivedTask = entry.parsed
                                                    Column(modifier = Modifier.fillMaxWidth()) {
                                                        AsciiTitledTopBorder(
                                                            badgeText = "DONE ${archivedTask.completionDate ?: ""}".trim(),
                                                            borderColor = palette.border.copy(alpha = 0.6f),
                                                            badgeColor = palette.fgMuted,
                                                            rightBadgeText = archivedTask.projects.firstOrNull()?.let { "+$it" }
                                                        )
                                                        AsciiBoxBodyRow(
                                                            text = "[x] ${archivedTask.description.ifEmpty { entry.rawLine }}",
                                                            textColor = palette.fgMuted,
                                                            borderColor = palette.border.copy(alpha = 0.6f),
                                                            fontSizeSp = (fontScaleSp - 1).coerceAtLeast(12),
                                                            strikethrough = true
                                                        )
                                                        AsciiHorizontalBorder(color = palette.border.copy(alpha = 0.6f))
                                                    }
                                                }
                                                is TaskListEntry.TaskRow -> {
                                                    val task = entry.task
                                                    val rowKey = entry.listKey
                                                    val swipeLeftMode = settings.swipeLeftAction
                                                    val allowEndToStart = task.isCompleted || swipeLeftMode != SwipeLeftAction.OFF

                                                    val dismissState = rememberSwipeToDismissBoxState(
                                                        confirmValueChange = { targetValue ->
                                                            when (targetValue) {
                                                                SwipeToDismissBoxValue.StartToEnd -> {
                                                                    haptics.confirm()
                                                                    viewModel.completeOrReopenTask(task)
                                                                    false
                                                                }
                                                                SwipeToDismissBoxValue.EndToStart -> {
                                                                    if (task.isCompleted) {
                                                                        haptics.confirm()
                                                                        viewModel.archiveSingleCompletedTask(task)
                                                                        true
                                                                    } else {
                                                                        when (swipeLeftMode) {
                                                                            SwipeLeftAction.BUMP_TOMORROW -> {
                                                                                haptics.confirm()
                                                                                viewModel.bumpTaskDueDateByOneDay(task)
                                                                                false
                                                                            }
                                                                            SwipeLeftAction.SNOOZE_1H -> {
                                                                                haptics.confirm()
                                                                                viewModel.snoozeTaskByPreset(task, "1h")
                                                                                false
                                                                            }
                                                                            SwipeLeftAction.DELETE -> {
                                                                                haptics.reject()
                                                                                viewModel.deleteTask(task)
                                                                                true
                                                                            }
                                                                            SwipeLeftAction.OFF -> false
                                                                        }
                                                                    }
                                                                }
                                                                SwipeToDismissBoxValue.Settled -> false
                                                            }
                                                        }
                                                    )

                                                    SwipeToDismissBox(
                                                        state = dismissState,
                                                        enableDismissFromEndToStart = allowEndToStart,
                                                        backgroundContent = {
                                                            val dir = dismissState.dismissDirection
                                                            val bgText = when (dir) {
                                                                SwipeToDismissBoxValue.StartToEnd ->
                                                                    if (task.isCompleted) "| [< Reopen] >>>" else "| [x Done] >>>"
                                                                SwipeToDismissBoxValue.EndToStart -> when {
                                                                    task.isCompleted -> "<<< [x Archive] |"
                                                                    swipeLeftMode == SwipeLeftAction.BUMP_TOMORROW -> "<<< [+1d Tomorrow] |"
                                                                    swipeLeftMode == SwipeLeftAction.SNOOZE_1H -> "<<< [zZ Snooze 1h] |"
                                                                    swipeLeftMode == SwipeLeftAction.DELETE -> "<<< [X Delete] |"
                                                                    else -> ""
                                                                }
                                                                else -> ""
                                                            }
                                                            val bgColor = when (dir) {
                                                                SwipeToDismissBoxValue.StartToEnd -> palette.reminder
                                                                SwipeToDismissBoxValue.EndToStart -> when {
                                                                    task.isCompleted -> palette.contextTag
                                                                    swipeLeftMode == SwipeLeftAction.DELETE -> palette.priorityA
                                                                    swipeLeftMode == SwipeLeftAction.SNOOZE_1H -> palette.project
                                                                    else -> palette.priorityB
                                                                }
                                                                else -> palette.fgMuted
                                                            }
                                                            val align = when (dir) {
                                                                SwipeToDismissBoxValue.StartToEnd -> Alignment.CenterStart
                                                                else -> Alignment.CenterEnd
                                                            }
                                                            Box(
                                                                modifier = Modifier
                                                                    .fillMaxSize()
                                                                    .background(palette.bgElevated)
                                                                    .padding(horizontal = 12.dp),
                                                                contentAlignment = align
                                                            ) {
                                                                Text(
                                                                    text = bgText,
                                                                    color = bgColor,
                                                                    fontWeight = FontWeight.Bold,
                                                                    fontSize = fontScaleSp.sp,
                                                                    fontFamily = monoFont
                                                                )
                                                            }
                                                        },
                                                        content = {
                                                            UsableTaskCard(
                                                                task = task,
                                                                currentNow = currentNow,
                                                                fontSizeSp = fontScaleSp,
                                                                isCompletingFlash = rowKey in completingFlashKeys,
                                                                isTriageExpanded = expandedTriageKey == rowKey,
                                                                snoozedUntilEpochMs = activeSnoozes[task.stableId],
                                                                searchQuery = searchQuery,
                                                                onToggleDone = { toggleTaskCompletionWithFlash(task) },
                                                                onTapTask = {
                                                                    expandedTriageKey = null
                                                                    viewModel.openEditTask(task)
                                                                },
                                                                onLongPressTask = {
                                                                    expandedTriageKey = if (expandedTriageKey == rowKey) null else rowKey
                                                                },
                                                                onQuickBumpTomorrow = {
                                                                    expandedTriageKey = null
                                                                    haptics.confirm()
                                                                    viewModel.bumpTaskDueDateByOneDay(task)
                                                                },
                                                                onQuickSetPriority = { newPri ->
                                                                    expandedTriageKey = null
                                                                    haptics.confirm()
                                                                    viewModel.setTaskPriority(task, newPri)
                                                                },
                                                                onQuickCopy = {
                                                                    expandedTriageKey = null
                                                                    haptics.confirm()
                                                                    clipboardManager.setText(AnnotatedString(TodoParser.serializeLine(task)))
                                                                    viewModel.showStatus("[Copy] Copied todo.txt line")
                                                                },
                                                                onQuickDelete = {
                                                                    expandedTriageKey = null
                                                                    haptics.reject()
                                                                    viewModel.deleteTask(task)
                                                                },
                                                                onOpenLinkedNote = { noteRef ->
                                                                    expandedTriageKey = null
                                                                    haptics.tap()
                                                                    viewModel.openLinkedNoteByName(noteRef)
                                                                },
                                                                onCancelSnooze = {
                                                                    viewModel.cancelSnoozeForTask(task)
                                                                }
                                                            )
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (statusBanner != null) {
                                val undoLabel = when {
                                    !showBannerUndo || undoStackSize == 0 -> "[X]"
                                    undoStackSize > 1 -> "[< Undo ($undoStackSize)]"
                                    else -> "[< Undo]"
                                }
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(start = 12.dp, end = 108.dp, bottom = 6.dp)
                                        .background(palette.bgSurface)
                                ) {
                                    AsciiHorizontalBorder()
                                    AsciiBoxLeftRightRow(
                                        left = statusBanner,
                                        right = undoLabel,
                                        leftColor = palette.reminder,
                                        rightColor = palette.project,
                                        fontSizeSp = (fontScaleSp - 2).coerceAtLeast(11),
                                        boldRight = true,
                                        onClick = {
                                            haptics.confirm()
                                            if (showBannerUndo && undoStackSize > 0) {
                                                viewModel.performUndo()
                                            } else {
                                                viewModel.clearStatus()
                                            }
                                        }
                                    )
                                    AsciiHorizontalBorder()
                                }
                            }

                            AsciiFloatingAddButton(
                                onClick = { viewModel.openAddTaskPopup() },
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 12.dp, bottom = 6.dp)
                            )
                        }
                    }

                    1 -> {
                        // TAB 1: LAZY STAGGERED MARKDOWN & PLAIN-TEXT NOTES BOARD
                        Box(modifier = Modifier.fillMaxSize()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 12.dp, vertical = 2.dp)
                            ) {
                                AsciiHorizontalBorder()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(text = "| ", color = palette.border, fontSize = 12.sp, fontFamily = monoFont)
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "/ NOTES (${filteredNotes.size})",
                                            color = palette.project,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                            fontFamily = monoFont
                                        )
                                        Text(
                                            text = if (notesTwoColumnMode) " 2-Col " else "2-Col",
                                            color = if (notesTwoColumnMode) palette.bg else palette.fg,
                                            fontWeight = if (notesTwoColumnMode) FontWeight.Bold else FontWeight.Normal,
                                            fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                            fontFamily = appFont,
                                            modifier = Modifier
                                                .then(if (notesTwoColumnMode) Modifier.background(palette.project) else Modifier)
                                                .clickable {
                                                    haptics.tap()
                                                    viewModel.setNotesTwoColumnMode(true)
                                                }
                                                .padding(vertical = 4.dp, horizontal = 3.dp)
                                        )
                                        Text(
                                            text = if (!notesTwoColumnMode) " 1-Col " else "1-Col",
                                            color = if (!notesTwoColumnMode) palette.bg else palette.fg,
                                            fontWeight = if (!notesTwoColumnMode) FontWeight.Bold else FontWeight.Normal,
                                            fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                            fontFamily = appFont,
                                            modifier = Modifier
                                                .then(if (!notesTwoColumnMode) Modifier.background(palette.project) else Modifier)
                                                .clickable {
                                                    haptics.tap()
                                                    viewModel.setNotesTwoColumnMode(false)
                                                }
                                                .padding(vertical = 4.dp, horizontal = 3.dp)
                                        )
                                        val noteSearchActive = showSearchBar || searchQuery.isNotBlank()
                                        Text(
                                            text = if (noteSearchActive) " / " else "[/]",
                                            color = if (noteSearchActive) palette.bg else palette.fgMuted,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                            fontFamily = monoFont,
                                            modifier = Modifier
                                                .then(if (noteSearchActive) Modifier.background(palette.reminder) else Modifier)
                                                .clickable {
                                                    haptics.tap()
                                                    viewModel.setShowSearchBar(!showSearchBar)
                                                }
                                                .padding(vertical = 4.dp, horizontal = 3.dp)
                                        )
                                    }
                                    Text(text = " |", color = palette.border, fontSize = 12.sp, fontFamily = monoFont)
                                }

                                if (showSearchBar) {
                                    AsciiHorizontalBorder(corner = "|")
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "| / ",
                                            color = palette.reminder,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp,
                                            fontFamily = monoFont
                                        )
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(vertical = 4.dp),
                                            contentAlignment = Alignment.CenterStart
                                        ) {
                                            if (searchQuery.isEmpty()) {
                                                Text(
                                                    text = "Search notes...",
                                                    color = palette.fgMuted,
                                                    fontSize = (fontScaleSp - 2).coerceAtLeast(12).sp,
                                                    fontFamily = monoFont,
                                                    maxLines = 1
                                                )
                                            }
                                            BasicTextField(
                                                value = searchQuery,
                                                onValueChange = { viewModel.setSearchQuery(it) },
                                                singleLine = true,
                                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                                                textStyle = TextStyle(
                                                    fontFamily = monoFont,
                                                    color = palette.fg,
                                                    fontSize = (fontScaleSp - 1).coerceAtLeast(13).sp
                                                ),
                                                cursorBrush = SolidColor(palette.reminder),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .focusRequester(searchFocusRequester)
                                            )
                                        }
                                        Text(
                                            text = "[X]",
                                            color = palette.fgMuted,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp,
                                            fontFamily = monoFont,
                                            modifier = Modifier
                                                .clickable {
                                                    haptics.tap()
                                                    viewModel.setShowSearchBar(false)
                                                    focusManager.clearFocus()
                                                }
                                                .padding(horizontal = 6.dp, vertical = 4.dp)
                                        )
                                        Text(text = " |", color = palette.border, fontSize = 12.sp, fontFamily = monoFont)
                                    }
                                }
                                AsciiHorizontalBorder()

                                Spacer(modifier = Modifier.height(6.dp))

                                if (filteredNotes.isEmpty() && isInitialLoadDone) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        AsciiTitledTopBorder(
                                            badgeText = "NOTES BOARD EMPTY",
                                            badgeColor = palette.project,
                                            rightBadgeText = ".md / .txt"
                                        )
                                        AsciiBoxBodyRow(
                                            text = if (searchQuery.isNotBlank()) {
                                                "No notes matching \"$searchQuery\""
                                            } else {
                                                "No notes (.md / .txt) on the board yet."
                                            },
                                            textColor = palette.fgMuted,
                                            fontSizeSp = (fontScaleSp - 1).coerceAtLeast(12)
                                        )
                                        AsciiHorizontalBorder(corner = "|")
                                        AsciiBoxLeftRightRow(
                                            left = "Start a Markdown checklist or note",
                                            right = "[+ New Note]",
                                            leftColor = palette.fg,
                                            rightColor = palette.reminder,
                                            boldRight = true,
                                            onClick = {
                                                haptics.tap()
                                                viewModel.createAndOpenNewMarkdownNote()
                                            }
                                        )
                                        AsciiHorizontalBorder()
                                    }
                                } else {
                                    LazyVerticalStaggeredGrid(
                                        columns = StaggeredGridCells.Fixed(if (notesTwoColumnMode) 2 else 1),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalItemSpacing = 8.dp,
                                        contentPadding = PaddingValues(bottom = 62.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                    ) {
                                        staggeredItems(filteredNotes, key = { it.filename }) { note ->
                                            val cardFontSize = if (notesTwoColumnMode) {
                                                (fontScaleSp - 2).coerceAtLeast(12)
                                            } else {
                                                (fontScaleSp - 1).coerceAtLeast(13)
                                            }
                                            KeepAsciiMarkdownCard(
                                                note = note,
                                                fontSizeSp = cardFontSize,
                                                maxHalfScreenVisualLines = 14,
                                                backlinkCount = noteBacklinkCounts[note.filename.lowercase()] ?: 0,
                                                searchQuery = searchQuery,
                                                onTapCard = {
                                                    haptics.tap()
                                                    viewModel.openNoteInPopup(note, startInEditMode = false)
                                                },
                                                onToggleChecklistLine = { lineIdx ->
                                                    haptics.toggle()
                                                    viewModel.toggleNoteCardCheckbox(note, lineIdx)
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            if (statusBanner != null) {
                                val undoLabel = when {
                                    !showBannerUndo || undoStackSize == 0 -> "[X]"
                                    undoStackSize > 1 -> "[< Undo ($undoStackSize)]"
                                    else -> "[< Undo]"
                                }
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(start = 12.dp, end = 108.dp, bottom = 6.dp)
                                        .background(palette.bgSurface)
                                ) {
                                    AsciiHorizontalBorder()
                                    AsciiBoxLeftRightRow(
                                        left = statusBanner,
                                        right = undoLabel,
                                        leftColor = palette.reminder,
                                        rightColor = palette.project,
                                        fontSizeSp = (fontScaleSp - 2).coerceAtLeast(11),
                                        boldRight = true,
                                        onClick = {
                                            haptics.confirm()
                                            if (showBannerUndo && undoStackSize > 0) {
                                                viewModel.performUndo()
                                            } else {
                                                viewModel.clearStatus()
                                            }
                                        }
                                    )
                                    AsciiHorizontalBorder()
                                }
                            }

                            AsciiFloatingAddButton(
                                onClick = {
                                    haptics.tap()
                                    viewModel.createAndOpenNewMarkdownNote()
                                },
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 12.dp, bottom = 6.dp)
                            )
                        }
                    }

                    else -> {
                        // TAB 2: SETTINGS
                        SettingsScreen(
                            baseDir = viewModel.storageRepo.baseDir,
                            storageFolderPath = settings.customSafUri ?: viewModel.storageRepo.baseDir.absolutePath,
                            settings = settings,
                            permissionDiagnostics = uiState.permissionDiagnostics,
                            backupCount = backupCount,
                            completedCount = tasks.count { !it.isBlankOrComment && it.isCompleted },
                            conflictCount = conflictSnapshots.size,
                            onUpdateSettings = { viewModel.updateSettings(it) },
                            onSyncAllToGoogleCalendar = {
                                if (viewModel.gcalManager.hasCalendarPermissions()) {
                                    haptics.confirm()
                                    viewModel.syncAllToGoogleCalendar()
                                } else {
                                    calendarPermissionLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.READ_CALENDAR,
                                            Manifest.permission.WRITE_CALENDAR
                                        )
                                    )
                                }
                            },
                            onPickFolderWithSaf = { folderPickerLauncher.launch(null) },
                            onReloadFromFolder = { viewModel.reloadAllFromSafOrDisk() },
                            onOpenSavedFileLocation = {
                                coroutineScope.launch(Dispatchers.IO) {
                                    val text = runCatching { viewModel.storageRepo.todoFile.readText() }.getOrDefault("")
                                    withContext(Dispatchers.Main) {
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, "todo.txt")
                                            putExtra(Intent.EXTRA_TEXT, text)
                                        }
                                        runCatching {
                                            context.startActivity(Intent.createChooser(shareIntent, "Share or open todo.txt"))
                                        }
                                    }
                                }
                            },
                            onEditRulesFile = { viewModel.openRawEditor("rules") },
                            onEditRawTodoFile = { viewModel.openRawEditor("todo") },
                            onOpenConflicts = {
                                conflictSnapshots.firstOrNull()?.let { viewModel.openConflictViewer(it) }
                            },
                            onArchiveCompletedTasks = {
                                haptics.confirm()
                                viewModel.archiveAllCompletedTasks()
                            },
                            onRestoreLatestBackup = {
                                viewModel.restoreLatestBackup { ok ->
                                    if (ok) haptics.confirm() else haptics.reject()
                                }
                            },
                            onFireImmediateNotification = {
                                haptics.confirm()
                                viewModel.triggerFullNotification(
                                    taskTitle = "(A) review architecture notes +work @desk rem:${settings.defaultTimedReminder}",
                                    rawSpec = settings.defaultTimedReminder,
                                    taskId = "test_notif"
                                )
                            }
                        )
                    }
                }
            }

            // BOTTOM NAVIGATION TABS BOX (` Tasks (N) | Notes (M) | Settings `)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.bg)
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                AsciiHorizontalBorder()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = "| ", color = palette.border, fontSize = 12.sp, fontFamily = monoFont)
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        listOf(
                            0 to "Tasks ($activeOpenCount)",
                            1 to "Notes (${notes.size})",
                            2 to "Settings"
                        ).forEach { (tabIdx, tabLabel) ->
                            val selected = pagerState.currentPage == tabIdx
                            Text(
                                text = if (selected) " $tabLabel " else tabLabel,
                                color = if (selected) palette.bg else palette.fg,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                fontSize = (fontScaleSp - 1).coerceAtLeast(13).sp,
                                fontFamily = appFont,
                                modifier = Modifier
                                    .then(if (selected) Modifier.background(palette.project) else Modifier)
                                    .clickable {
                                        haptics.tap()
                                        viewModel.closeModalsForTabSwitch()
                                        showTagsPopup = false
                                        expandedTriageKey = null
                                        coroutineScope.launch { pagerState.animateScrollToPage(tabIdx) }
                                    }
                                    .padding(vertical = 6.dp, horizontal = 5.dp)
                            )
                        }
                    }
                    Text(text = " |", color = palette.border, fontSize = 12.sp, fontFamily = monoFont)
                }
                AsciiHorizontalBorder()
            }
        }

        // =====================================================================
        // MODAL OVERLAYS
        // =====================================================================
        if (uiState.viewingConflict != null) {
            val snap = uiState.viewingConflict!!
            ConflictViewerDialog(
                snapshot = snap,
                fontSizeSp = fontScaleSp,
                onOpenRawTodo = {
                    viewModel.closeConflictViewer()
                    viewModel.openRawEditor("todo")
                },
                onMarkResolved = {
                    haptics.confirm()
                    viewModel.resolveConflict(snap.filename)
                },
                onDismiss = { viewModel.closeConflictViewer() }
            )
        }

        if (uiState.rawEditorKind != null) {
            val isRules = uiState.rawEditorKind == "rules"
            RawTextEditorDialog(
                titleBadge = if (isRules) "~ tick.rules.txt" else "# RAW todo.txt",
                subtitleHint = if (isRules) {
                    "Customize time defaults (morning/eod/daily_digest) & keyword -> +project / @context rules."
                } else {
                    "Direct plain-text todo.txt editor -- one task per line."
                },
                draftText = uiState.rawEditorDraft,
                fontSizeSp = fontScaleSp,
                onDraftChange = { viewModel.updateRawEditorDraft(it) },
                onSave = {
                    haptics.confirm()
                    viewModel.saveRawEditor()
                },
                onDismiss = {
                    haptics.tap()
                    viewModel.closeRawEditor()
                }
            )
        }

        if (uiState.activeNotePopupFilename != null) {
            val activeNoteName = uiState.activeNotePopupFilename!!
            val isNewNoteDraft = activeNoteName == NEW_NOTE_SENTINEL
            val currentNote = notes.firstOrNull { it.filename == activeNoteName }
            val backlinkedTasks = remember(activeNoteName, tasks) {
                if (isNewNoteDraft) emptyList()
                else tasks.filter { task ->
                    task.linkedNotes.any { ref ->
                        val ext = if (ref.endsWith(".txt", ignoreCase = true)) ".txt" else ".md"
                        ref.equals(activeNoteName, ignoreCase = true) ||
                            NotesRepository.toHumanReadableFilename(ref, ext)
                                .equals(activeNoteName, ignoreCase = true)
                    }
                }
            }
            NoteEditorDialog(
                isNewNoteDraft = isNewNoteDraft,
                currentNote = currentNote,
                noteEditMode = uiState.noteEditMode,
                noteDraftName = uiState.noteDraftName,
                noteDraftText = uiState.noteDraftText,
                noteDraftReminders = uiState.noteDraftReminders,
                backlinkedTasks = backlinkedTasks,
                fontSizeSp = fontScaleSp,
                onNoteDraftNameChange = { viewModel.updateNoteDraftName(it) },
                onNoteDraftTextChange = { viewModel.updateNoteDraftText(it) },
                onUpdateReminders = { viewModel.updateNoteDraftReminders(it) },
                onSetEditMode = { viewModel.setNoteEditMode(it) },
                onTogglePreviewCheckbox = { idx ->
                    haptics.toggle()
                    viewModel.togglePreviewNoteCheckbox(idx)
                },
                onPromoteChecklistItem = { itemText ->
                    haptics.confirm()
                    val linkName = if (isNewNoteDraft) uiState.noteDraftName.ifBlank { "note.md" } else activeNoteName
                    viewModel.promoteNoteItemToTask(linkName, itemText)
                },
                onOpenWikiNote = { targetNote ->
                    haptics.tap()
                    viewModel.commitNoteDraftAndClose(closePopup = true)
                    viewModel.openLinkedNoteByName(targetNote)
                },
                onOpenUrl = { url ->
                    haptics.tap()
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                },
                onTapBacklinkedTask = { linked ->
                    viewModel.commitNoteDraftAndClose(closePopup = true)
                    viewModel.openEditTask(linked)
                },
                onCommitAndKeepOpen = {
                    haptics.confirm()
                    viewModel.commitNoteDraftAndClose(closePopup = false)
                },
                onCommitAndClose = {
                    haptics.confirm()
                    viewModel.commitNoteDraftAndClose(closePopup = true)
                },
                onDeleteNote = {
                    haptics.reject()
                    viewModel.deleteActiveNote()
                }
            )
        }

        if (showTagsPopup) {
            TagsFilterDialog(
                dynamicProjects = dynamicProjects,
                dynamicContexts = dynamicContexts,
                activeFilter = activeFilter,
                fontSizeSp = fontScaleSp,
                onSelectFilter = { updateFilterWithHistory(it) },
                onDismiss = { showTagsPopup = false }
            )
        }

        if (uiState.editingTask != null) {
            val target = uiState.editingTask!!
            EditTaskDialog(
                target = target,
                editingTaskDraft = uiState.editingTaskDraft,
                showDueDateWheel = showEditDueDateWheel,
                quickTagChips = quickTagChips,
                availableNoteNames = notes.map { it.filename },
                defaultTimedReminder = settings.defaultTimedReminder,
                activeRules = activeRules,
                currentNow = currentNow,
                fontSizeSp = fontScaleSp,
                onDraftChange = { viewModel.updateEditingTaskDraft(it) },
                onSetShowDueDateWheel = { showEditDueDateWheel = it },
                onSyncGcal = { parsed ->
                    if (viewModel.gcalManager.hasCalendarPermissions()) {
                        haptics.confirm()
                        viewModel.syncSingleTaskToGoogleCalendar(target.lineNumber, parsed) {
                            viewModel.gcalManager.openInGoogleCalendarApp(parsed)
                        }
                    } else {
                        viewModel.gcalManager.openInGoogleCalendarApp(parsed)
                    }
                },
                onSave = { reParsed ->
                    haptics.confirm()
                    viewModel.saveEditedTask(target.lineNumber, reParsed)
                },
                onDelete = {
                    haptics.reject()
                    viewModel.deleteTask(target)
                    viewModel.closeEditTask()
                },
                onDismiss = { viewModel.closeEditTask() }
            )
        }

        if (uiState.showAddTaskPopup) {
            AddTaskDialog(
                smartInput = uiState.smartInput,
                parsePreview = parsePreview,
                addTaskPriority = uiState.addTaskPriority,
                dismissedInferredTags = uiState.dismissedInferredTags,
                quickTagChips = quickTagChips,
                showDueDateWheel = showAddDueDateWheel,
                sessionAddedCount = uiState.sessionAddedCount,
                currentNow = currentNow,
                fontSizeSp = fontScaleSp,
                inputFocusRequester = addInputFocusRequester,
                onSmartInputChange = { viewModel.updateSmartInput(it) },
                onDismissInferredTag = {
                    haptics.tap()
                    viewModel.dismissInferredTag(it)
                },
                onDisableSpan = {
                    haptics.tap()
                    viewModel.disableSpan(it)
                },
                onSelectPriority = { viewModel.setAddTaskPriority(it) },
                onSetShowDueDateWheel = { showAddDueDateWheel = it },
                onLaunchVoiceInput = { launchVoiceCapture() },
                onSubmitAndContinue = { handleSubmitSmartAdd(keepOpen = true) },
                onSubmitBatch = {
                    haptics.confirm()
                    viewModel.submitBatchSmartAdd(uiState.smartInput, currentNow)
                    focusManager.clearFocus()
                },
                onSubmit = { handleSubmitSmartAdd(keepOpen = false) },
                onDismiss = { viewModel.closeAddTaskPopup() }
            )
        }
    }
}
