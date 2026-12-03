package com.ticktxt.app.core.reminders

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.ticktxt.app.MainActivity
import com.ticktxt.app.core.nlp.RulesEngine
import com.ticktxt.app.core.storage.TickStorageRepository
import com.ticktxt.app.core.todotxt.TodoParser
import com.ticktxt.app.ui.screens.AlarmAudioController
import com.ticktxt.app.ui.screens.FullScreenAlarmActivity
import com.ticktxt.app.widget.TickAsciiWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Full-Screen First Notification Receiver (Off-Main-Thread `goAsync()` + Lock-Screen Wake Handshake):
 * - When a reminder triggers (`ACTION_FIRE_REMINDER`), it acquires a 5s wake lock, plays the chime,
 *   and opens `FullScreenAlarmActivity` directly in front WITHOUT cluttering the system notification tray.
 * - If the screen is locked or Android 12–15 blocks direct background activity start (verified via a
 *   320ms `FullScreenAlarmActivity.isCurrentlyVisible` handshake), it fires a high-priority
 *   `fullScreenIntent` to wake the lock screen—and `FullScreenAlarmActivity.onResume()` immediately
 *   cancels the tray notification the moment the full-screen window appears.
 * - ONLY when the user dismisses the full-screen notification (`[X Dismiss]` or Back) without
 *   choosing Done or Snooze does `postTrayNotificationOnDismiss(...)` place the notification
 *   into the system notification shade.
 */
class AlarmBroadcastReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val pendingResult = goAsync()

        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tick.txt:ReminderWakeLock")?.apply {
                setReferenceCounted(false)
                acquire(5_000L)
            }
        }.getOrNull()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                handleIntentOffMainThread(appContext, intent)
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                runCatching { pendingResult.finish() }
            }
        }
    }

    private suspend fun handleIntentOffMainThread(context: Context, intent: Intent) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(context, nm)

        val reminderId = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_ID) ?: "default_id"
        val taskId = intent.getStringExtra(ReminderScheduler.EXTRA_TASK_ID) ?: "task_id"
        val rawSpec = intent.getStringExtra(ReminderScheduler.EXTRA_RAW_SPEC) ?: "0m/n"
        val taskTitle = intent.getStringExtra(ReminderScheduler.EXTRA_TASK_TITLE) ?: "tick.txt task"
        val parsedSpec = ReminderSpec.parse(rawSpec)
        val effectiveType = parsedSpec?.type ?: ReminderType.fromCode(
            intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_TYPE)
        )
        val notifId = intent.getIntExtra(
            "extra_notif_id",
            (reminderId.hashCode() and 0x7FFFFFFF).coerceAtLeast(100)
        )

        val repo = TickStorageRepository(context)
        val tickDir = File(repo.baseDir, ".tick").apply { mkdirs() }
        val snoozeStore = SnoozeStateStore(File(tickDir, "alarm-state.json"))
        val rules = runCatching { RulesEngine.parse(repo.loadRulesText()) }.getOrNull()

        when (intent.action) {
            ReminderScheduler.ACTION_FIRE_REMINDER -> {
                snoozeStore.recordFired(taskId, rawSpec, System.currentTimeMillis())

                // Silent reminders (/s) stay strictly quiet in the notification shade without waking the screen
                if (effectiveType == ReminderType.SILENT) {
                    postTrayNotificationOnDismiss(
                        context = context,
                        reminderId = reminderId,
                        taskId = taskId,
                        rawSpec = rawSpec,
                        taskTitle = taskTitle,
                        notifId = notifId,
                        attachFullScreenIntent = false
                    )
                    return
                }

                // Make sure no tray notification is showing while the Full-Screen UI is active
                nm.cancel(notifId)

                val fullScreenIntent = Intent(context, FullScreenAlarmActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    putExtra(ReminderScheduler.EXTRA_REMINDER_ID, reminderId)
                    putExtra(ReminderScheduler.EXTRA_TASK_ID, taskId)
                    putExtra(ReminderScheduler.EXTRA_RAW_SPEC, rawSpec)
                    putExtra(ReminderScheduler.EXTRA_TASK_TITLE, taskTitle)
                    putExtra(ReminderScheduler.EXTRA_REMINDER_TYPE, effectiveType.code)
                    putExtra("extra_notif_id", notifId)
                }

                val launchedDirectly = withContext(Dispatchers.Main) {
                    AlarmAudioController.playForSpec(context, parsedSpec)
                    context.sendBroadcast(
                        Intent(ReminderScheduler.ACTION_ALARM_FIRED_UI).apply {
                            setPackage(context.packageName)
                            putExtra(ReminderScheduler.EXTRA_REMINDER_ID, reminderId)
                            putExtra(ReminderScheduler.EXTRA_TASK_ID, taskId)
                            putExtra(ReminderScheduler.EXTRA_RAW_SPEC, rawSpec)
                            putExtra(ReminderScheduler.EXTRA_TASK_TITLE, taskTitle)
                            putExtra(ReminderScheduler.EXTRA_REMINDER_TYPE, effectiveType.code)
                            putExtra("extra_notif_id", notifId)
                        }
                    )
                    runCatching {
                        context.startActivity(fullScreenIntent)
                        true
                    }.getOrDefault(false)
                }

                // Lock-Screen / Android 12–15 Handshake:
                // Wait 320ms; if FullScreenAlarmActivity hasn't entered onStart/onResume (e.g. keyguard locked
                // or background start silently suppressed), trigger a fullScreenIntent wake-up.
                // As soon as FullScreenAlarmActivity.onResume() fires, it immediately cancels `notifId`!
                val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val isLockedOrScreenOff = (km?.isKeyguardLocked == true) || (pm?.isInteractive == false)

                if (!launchedDirectly || isLockedOrScreenOff) {
                    delay(320L)
                    if (!FullScreenAlarmActivity.isCurrentlyVisible.get()) {
                        postTrayNotificationOnDismiss(
                            context = context,
                            reminderId = reminderId,
                            taskId = taskId,
                            rawSpec = rawSpec,
                            taskTitle = taskTitle,
                            notifId = notifId,
                            attachFullScreenIntent = true
                        )
                    }
                }
            }

            ReminderScheduler.ACTION_SNOOZE_REMINDER -> {
                withContext(Dispatchers.Main) { AlarmAudioController.stopAll() }
                val preset = intent.getStringExtra(ReminderScheduler.EXTRA_SNOOZE_PRESET) ?: "10m"
                val morningDefault = rules?.morningTime ?: java.time.LocalTime.of(9, 0)
                val maxAllowed = parsedSpec?.maxSnoozes ?: rules?.maxSnoozes ?: 5
                val targetZdt = ReminderScheduleCalculator.computeSnoozeTarget(ZonedDateTime.now(), preset, morningDefault)
                val targetEpochMs = targetZdt.toInstant().toEpochMilli()
                val allowed = snoozeStore.recordSnooze(taskId, rawSpec, targetEpochMs, maxAllowed)
                if (!allowed) {
                    context.sendBroadcast(
                        Intent(ReminderScheduler.ACTION_TASKS_UPDATED).apply {
                            setPackage(context.packageName)
                            putExtra("extra_status_msg", "[!] Max snoozes reached ($maxAllowed)")
                        }
                    )
                    return
                }
                ReminderScheduler(context).scheduleRaw(
                    reminderId = reminderId,
                    taskStableId = taskId,
                    rawSpec = rawSpec,
                    taskDescription = taskTitle,
                    typeCode = effectiveType.code,
                    triggerEpochMs = targetEpochMs
                )
                nm.cancel(notifId)
                val fmtTime = targetZdt.format(DateTimeFormatter.ofPattern("HH:mm"))
                context.sendBroadcast(
                    Intent(ReminderScheduler.ACTION_TASKS_UPDATED).apply {
                        setPackage(context.packageName)
                        putExtra("extra_status_msg", "[zZ Snooze] +$preset ($fmtTime)")
                    }
                )
            }

            ReminderScheduler.ACTION_MARK_DONE -> {
                withContext(Dispatchers.Main) { AlarmAudioController.stopAll() }
                snoozeStore.acknowledgeAndDismiss(taskId, rawSpec)
                if (!taskId.startsWith("note:")) {
                    val currentTasks = repo.loadTasks()
                    val targetIdx = currentTasks.indexOfFirst { !it.isCompleted && it.stableId == taskId }
                        .takeIf { it >= 0 }
                        ?: currentTasks.indexOfFirst { !it.isCompleted && it.description.equals(taskTitle, ignoreCase = true) }
                    if (targetIdx >= 0) {
                        val updated = mutableListOf<com.ticktxt.app.core.todotxt.TodoTask>()
                        for ((idx, t) in currentTasks.withIndex()) {
                            if (idx == targetIdx) {
                                val (doneTask, nextRec) = TodoParser.markCompleted(t, LocalDate.now())
                                updated.add(doneTask)
                                if (nextRec != null) updated.add(nextRec)
                            } else {
                                updated.add(t)
                            }
                        }
                        val saved = repo.saveTasks(updated)
                        val notes = repo.loadNotes()
                        ReminderScheduler(context).syncTaskSchedules(
                            tasks = saved,
                            now = ZonedDateTime.now(),
                            notes = notes
                        )
                        TickAsciiWidgetProvider.refreshAllWidgets(context)
                    }
                }
                nm.cancel(notifId)
                context.sendBroadcast(
                    Intent(ReminderScheduler.ACTION_TASKS_UPDATED).apply {
                        setPackage(context.packageName)
                        putExtra("extra_status_msg", "[✓ Done] $taskTitle")
                    }
                )
            }

            ReminderScheduler.ACTION_DISMISS_REMINDER -> {
                // Triggered when the user explicitly swipes away the notification from the system shade
                withContext(Dispatchers.Main) { AlarmAudioController.stopAll() }
                snoozeStore.acknowledgeAndDismiss(taskId, rawSpec)
                nm.cancel(notifId)
            }

            ReminderScheduler.ACTION_DAILY_DIGEST -> {
                postMorningBriefingNotification(context, nm, repo)
                val settings = repo.loadSettings()
                val digestTime = rules?.dailyDigestTime
                    ?: TodoParser.parseTimeOrNull(settings.dailyDigestTime)
                    ?: java.time.LocalTime.of(8, 30)
                val enabled = settings.dailyDigestEnabled || rules?.dailyDigestTime != null
                ReminderScheduler(context).scheduleDailyDigest(enabled, digestTime, ZonedDateTime.now())
            }

            ReminderScheduler.ACTION_MIDNIGHT_ROLLOVER -> {
                TickAsciiWidgetProvider.refreshAllWidgets(context)
                ReminderScheduler(context).scheduleMidnightRollover(ZonedDateTime.now())
            }
        }
    }

    private fun postMorningBriefingNotification(
        context: Context,
        nm: NotificationManager,
        repo: TickStorageRepository
    ) {
        ensureDigestChannel(nm)
        val today = LocalDate.now()
        val tasks = repo.loadTasks().filter { !it.isBlankOrComment && !it.isCompleted }
        val overdue = tasks.filter { it.dueDate != null && it.dueDate!!.isBefore(today) }
        val dueToday = tasks.filter { it.dueDate == today }
        val topPriA = tasks.filter { it.priority == 'A' && it !in overdue && it !in dueToday }

        if (overdue.isEmpty() && dueToday.isEmpty() && topPriA.isEmpty()) return

        val asciiBrief = buildString {
            appendLine("+--[MORNING BRIEFING $today]--+")
            if (overdue.isNotEmpty()) appendLine("| ! OVERDUE: ${overdue.size}")
            if (dueToday.isNotEmpty()) appendLine("| * TODAY  : ${dueToday.size}")
            val highlights = (overdue + dueToday + topPriA).distinct().take(5)
            highlights.forEach { t ->
                val pri = t.priority?.let { "($it) " } ?: ""
                val badge = if (t.dueDate != null && t.dueDate!!.isBefore(today)) "[!late] " else ""
                appendLine("| [ ] $badge$pri${t.description.take(28)}")
            }
            append("+--------------------------------+")
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            context,
            900201,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summaryTitle = buildString {
            append("[tick.txt] ")
            if (dueToday.isNotEmpty()) append("${dueToday.size} today")
            if (overdue.isNotEmpty()) {
                if (dueToday.isNotEmpty()) append(" · ")
                append("${overdue.size} overdue")
            }
            if (dueToday.isEmpty() && overdue.isEmpty()) append("${topPriA.size} (A) priority")
        }

        val notif = NotificationCompat.Builder(context, DIGEST_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(summaryTitle)
            .setContentText((dueToday + overdue + topPriA).firstOrNull()?.description ?: "Open tick.txt")
            .setStyle(NotificationCompat.BigTextStyle().bigText(asciiBrief))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()

        nm.notify(DIGEST_NOTIF_ID, notif)
    }

    companion object {
        const val CHANNEL_ID = "tick_tray_on_dismiss_channel_v6"
        const val DIGEST_CHANNEL_ID = "tick_daily_digest_channel_v1"
        private const val DIGEST_NOTIF_ID = 900200

        fun ensureDigestChannel(nm: NotificationManager) {
            val channel = NotificationChannel(
                DIGEST_CHANNEL_ID,
                "tick.txt Morning Briefing",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Optional daily ASCII summary of today's due and overdue tasks"
            }
            nm.createNotificationChannel(channel)
        }

        fun ensureChannel(
            context: Context,
            nm: NotificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "tick.txt Dismissed Notifications",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Holds reminders in the notification shade after dismissing the full-screen notification"
                enableVibration(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                setBypassDnd(true)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }

        /**
         * Posts the reminder into the system notification shade ONLY when the user dismisses
         * the Full-Screen Notification without marking Done or Snooze (or as a lock-screen wake fallback).
         * Stays in the shade (`setAutoCancel(false)`) until swiped away or acted on there.
         */
        fun postTrayNotificationOnDismiss(
            context: Context,
            reminderId: String,
            taskId: String,
            rawSpec: String,
            taskTitle: String,
            notifId: Int = (reminderId.hashCode() and 0x7FFFFFFF).coerceAtLeast(100),
            attachFullScreenIntent: Boolean = false
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannel(context, nm)

            val parsedTypeCode = ReminderSpec.parse(rawSpec)?.type?.code ?: "n"
            val fullScreenIntent = Intent(context, FullScreenAlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                putExtra(ReminderScheduler.EXTRA_REMINDER_ID, reminderId)
                putExtra(ReminderScheduler.EXTRA_TASK_ID, taskId)
                putExtra(ReminderScheduler.EXTRA_RAW_SPEC, rawSpec)
                putExtra(ReminderScheduler.EXTRA_TASK_TITLE, taskTitle)
                putExtra(ReminderScheduler.EXTRA_REMINDER_TYPE, parsedTypeCode)
                putExtra("extra_notif_id", notifId)
            }

            val fullScreenPendingIntent = PendingIntent.getActivity(
                context,
                notifId + 50,
                fullScreenIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            fun buildActionIntent(actionStr: String, preset: String?, reqOffset: Int): PendingIntent {
                val aIntent = Intent(context, AlarmBroadcastReceiver::class.java).apply {
                    action = actionStr
                    putExtra(ReminderScheduler.EXTRA_REMINDER_ID, reminderId)
                    putExtra(ReminderScheduler.EXTRA_TASK_ID, taskId)
                    putExtra(ReminderScheduler.EXTRA_RAW_SPEC, rawSpec)
                    putExtra(ReminderScheduler.EXTRA_TASK_TITLE, taskTitle)
                    putExtra(ReminderScheduler.EXTRA_REMINDER_TYPE, parsedTypeCode)
                    putExtra("extra_notif_id", notifId)
                    if (preset != null) putExtra(ReminderScheduler.EXTRA_SNOOZE_PRESET, preset)
                }
                return PendingIntent.getBroadcast(
                    context,
                    notifId + reqOffset,
                    aIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            val cleanSpec = rawSpec.substringBefore("/")
            val asciiBigText = buildString {
                appendLine("+--[NOTIFICATION]----------------------+")
                appendLine("| [ ] ${taskTitle.take(32).padEnd(32)} |")
                appendLine("| Spec: rem:${cleanSpec.take(26).padEnd(26)} |")
                append("+--------------------------------------+")
            }

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("[NOTIFICATION] $taskTitle")
                .setContentText("Tap to reopen full-screen or use actions below")
                .setStyle(NotificationCompat.BigTextStyle().bigText(asciiBigText))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSilent(true)
                .setAutoCancel(false)
                .setContentIntent(fullScreenPendingIntent)
                .setDeleteIntent(buildActionIntent(ReminderScheduler.ACTION_DISMISS_REMINDER, null, 9))
                .addAction(
                    0,
                    "[✓ Done]",
                    buildActionIntent(ReminderScheduler.ACTION_MARK_DONE, null, 1)
                )
                .addAction(
                    0,
                    "[zZ +10m]",
                    buildActionIntent(ReminderScheduler.ACTION_SNOOZE_REMINDER, "10m", 2)
                )
                .addAction(
                    0,
                    "[zZ Snooze...]",
                    fullScreenPendingIntent
                )

            if (attachFullScreenIntent) {
                builder.setFullScreenIntent(fullScreenPendingIntent, true)
            }

            nm.notify(notifId, builder.build())
        }
    }
}
