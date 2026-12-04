package com.ticktxt.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import com.ticktxt.app.MainActivity
import com.ticktxt.app.R
import com.ticktxt.app.core.reminders.ReminderScheduler
import com.ticktxt.app.core.storage.TickStorageRepository
import com.ticktxt.app.core.todotxt.TodoParser
import com.ticktxt.app.core.todotxt.TodoTask
import com.ticktxt.app.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Interactive, zero-dependency pure-ASCII home-screen widget styled in the user's
 * active Dracula / AMOLED / Alucard palette, with 1-tap `[ ]` task check-off
 * and `[+ Add Task]` capture. Runs all disk/SAF I/O off the main thread.
 */
class TickAsciiWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                ReminderScheduler(appContext).scheduleMidnightRollover()
                for (widgetId in appWidgetIds) {
                    updateSingleWidget(appContext, appWidgetManager, widgetId)
                }
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_REFRESH_WIDGET -> {
                val appContext = context.applicationContext
                val pendingResult = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        refreshAllWidgets(appContext)
                    } finally {
                        runCatching { pendingResult.finish() }
                    }
                }
                return
            }
            ACTION_WIDGET_TOGGLE_DONE -> {
                val appContext = context.applicationContext
                val targetId = intent.getStringExtra(EXTRA_WIDGET_TASK_ID)
                val targetLine = intent.getIntExtra(EXTRA_WIDGET_TASK_LINE, -1)
                val pendingResult = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        completeTaskFromWidget(appContext, targetId, targetLine)
                    } finally {
                        runCatching { pendingResult.finish() }
                    }
                }
                return
            }
        }
        super.onReceive(context, intent)
    }

    private data class WidgetColors(
        val bg: Int,
        val fg: Int,
        val muted: Int,
        val project: Int,
        val add: Int,
        val sync: Int
    )

    companion object {
        const val ACTION_REFRESH_WIDGET = "com.ticktxt.app.ACTION_REFRESH_WIDGET"
        const val ACTION_WIDGET_TOGGLE_DONE = "com.ticktxt.app.ACTION_WIDGET_TOGGLE_DONE"
        private const val EXTRA_WIDGET_TASK_ID = "extra_widget_task_id"
        private const val EXTRA_WIDGET_TASK_LINE = "extra_widget_task_line"

        private val ROW_IDS = intArrayOf(
            R.id.widget_row_0, R.id.widget_row_1, R.id.widget_row_2, R.id.widget_row_3, R.id.widget_row_4
        )
        private val CHECK_IDS = intArrayOf(
            R.id.widget_check_0, R.id.widget_check_1, R.id.widget_check_2, R.id.widget_check_3, R.id.widget_check_4
        )
        private val TEXT_IDS = intArrayOf(
            R.id.widget_text_0, R.id.widget_text_1, R.id.widget_text_2, R.id.widget_text_3, R.id.widget_text_4
        )

        private fun completeTaskFromWidget(context: Context, targetStableId: String?, targetLineNumber: Int) {
            val repo = TickStorageRepository(context)
            val tasks = repo.loadTasks()
            val idx = tasks.indexOfFirst { !it.isCompleted && targetStableId != null && it.stableId == targetStableId }
                .takeIf { it >= 0 }
                ?: tasks.indexOfFirst { !it.isCompleted && it.lineNumber == targetLineNumber }
            if (idx < 0) {
                refreshAllWidgets(context)
                return
            }
            val targetTask = tasks[idx]
            val updated = mutableListOf<TodoTask>()
            for ((i, t) in tasks.withIndex()) {
                if (i == idx) {
                    val (doneTask, nextRec) = TodoParser.markCompleted(t, LocalDate.now())
                    updated.add(doneTask)
                    if (nextRec != null) updated.add(nextRec)
                } else {
                    updated.add(t)
                }
            }
            val saved = repo.saveTasks(updated)
            val notes = repo.loadNotes()
            ReminderScheduler(context).syncTaskSchedules(saved, ZonedDateTime.now(), notes = notes)
            refreshAllWidgets(context)
            context.sendBroadcast(
                Intent(ReminderScheduler.ACTION_TASKS_UPDATED).apply {
                    setPackage(context.packageName)
                    putExtra("extra_status_msg", "[x Done] ${targetTask.description}")
                }
            )
        }

        fun refreshAllWidgets(context: Context) {
            runCatching {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, TickAsciiWidgetProvider::class.java))
                for (id in ids) {
                    updateSingleWidget(context, manager, id)
                }
            }
        }

        private fun updateSingleWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val repo = TickStorageRepository(context)
            val settings = repo.loadSettings()
            val today = LocalDate.now()

            val isSysDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val effectiveTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> if (isSysDark) ThemeMode.DRACULA_DARK else ThemeMode.ALUCARD_LIGHT
                else -> settings.themeMode
            }

            val colors = when (effectiveTheme) {
                ThemeMode.AMOLED_BLACK -> WidgetColors(
                    bg = Color.parseColor("#000000"),
                    fg = Color.parseColor("#EBEBF0"),
                    muted = Color.parseColor("#6E7594"),
                    project = Color.parseColor("#BD93F9"),
                    add = Color.parseColor("#50FA7B"),
                    sync = Color.parseColor("#8BE9FD")
                )
                ThemeMode.ALUCARD_LIGHT -> WidgetColors(
                    bg = Color.parseColor("#FFFBEB"),
                    fg = Color.parseColor("#1F1F1F"),
                    muted = Color.parseColor("#595649"),
                    project = Color.parseColor("#644AC9"),
                    add = Color.parseColor("#14710A"),
                    sync = Color.parseColor("#036A96")
                )
                else -> WidgetColors(
                    bg = Color.parseColor("#282A36"),
                    fg = Color.parseColor("#F8F8F2"),
                    muted = Color.parseColor("#8F96BA"),
                    project = Color.parseColor("#BD93F9"),
                    add = Color.parseColor("#50FA7B"),
                    sync = Color.parseColor("#8BE9FD")
                )
            }

            val openTasks = runCatching { repo.loadTasks() }.getOrDefault(emptyList())
                .filter {
                    !it.isBlankOrComment && !it.isHidden && !it.isCompleted &&
                        (it.thresholdDate == null || !it.thresholdDate!!.isAfter(today))
                }
                .sortedWith(
                    compareBy<TodoTask> { it.priority ?: '[' }
                        .thenBy { it.dueDate ?: LocalDate.MAX }
                        .thenBy { it.dueTime ?: LocalTime.MAX }
                        .thenBy { it.lineNumber }
                )

            val shortDateFmt = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
            val views = RemoteViews(context.packageName, R.layout.widget_tick_ascii)
            views.setInt(R.id.widget_root, "setBackgroundColor", colors.bg)
            views.setTextColor(R.id.widget_header_left, colors.project)
            views.setTextColor(R.id.widget_header_right, colors.muted)
            views.setTextColor(R.id.widget_empty_text, colors.muted)
            views.setTextColor(R.id.widget_btn_add, colors.add)
            views.setTextColor(R.id.widget_btn_refresh, colors.sync)
            views.setTextViewText(R.id.widget_header_right, "[${openTasks.size} open]--+")

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPi = PendingIntent.getActivity(
                context,
                widgetId * 20 + 1,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_header_left, openAppPi)
            views.setOnClickPendingIntent(R.id.widget_empty_text, openAppPi)

            if (openTasks.isEmpty()) {
                views.setViewVisibility(R.id.widget_empty_text, View.VISIBLE)
                for (i in ROW_IDS.indices) {
                    views.setViewVisibility(ROW_IDS[i], View.GONE)
                }
            } else {
                views.setViewVisibility(R.id.widget_empty_text, View.GONE)
                val visible = openTasks.take(ROW_IDS.size)
                for (i in ROW_IDS.indices) {
                    if (i < visible.size) {
                        val task = visible[i]
                        val pri = task.priority?.let { "($it) " } ?: ""
                        val dueTag = when {
                            task.dueDate == null -> ""
                            task.dueDate == today && task.dueTime != null ->
                                " [${"%02d:%02d".format(task.dueTime!!.hour, task.dueTime!!.minute)}]"
                            task.dueDate == today -> " [today]"
                            task.dueDate!!.isBefore(today) -> " [!late]"
                            else -> " [${task.dueDate!!.format(shortDateFmt)}]"
                        }
                        views.setViewVisibility(ROW_IDS[i], View.VISIBLE)
                        views.setTextColor(CHECK_IDS[i], colors.project)
                        views.setTextColor(TEXT_IDS[i], colors.fg)
                        views.setTextViewText(TEXT_IDS[i], "$pri${task.description}$dueTag")
                        views.setOnClickPendingIntent(TEXT_IDS[i], openAppPi)

                        // 1-Tap direct check-off from the home screen!
                        val toggleIntent = Intent(context, TickAsciiWidgetProvider::class.java).apply {
                            action = ACTION_WIDGET_TOGGLE_DONE
                            putExtra(EXTRA_WIDGET_TASK_ID, task.stableId)
                            putExtra(EXTRA_WIDGET_TASK_LINE, task.lineNumber)
                        }
                        val togglePi = PendingIntent.getBroadcast(
                            context,
                            widgetId * 20 + 5 + i,
                            toggleIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        views.setOnClickPendingIntent(CHECK_IDS[i], togglePi)
                    } else {
                        views.setViewVisibility(ROW_IDS[i], View.GONE)
                    }
                }
            }

            // Tapping [+ Add Task] jumps directly into Smart Add
            val quickAddIntent = Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_QUICK_ADD
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val quickAddPi = PendingIntent.getActivity(
                context,
                widgetId * 20 + 2,
                quickAddIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_add, quickAddPi)

            // Tapping [~ Sync] refreshes widget from todo.txt / SAF
            val refreshIntent = Intent(context, TickAsciiWidgetProvider::class.java).apply {
                action = ACTION_REFRESH_WIDGET
            }
            val refreshPi = PendingIntent.getBroadcast(
                context,
                widgetId * 20 + 3,
                refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_btn_refresh, refreshPi)

            manager.updateAppWidget(widgetId, views)
        }
    }
}
