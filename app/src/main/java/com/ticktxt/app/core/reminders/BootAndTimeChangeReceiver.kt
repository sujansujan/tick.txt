package com.ticktxt.app.core.reminders

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import com.ticktxt.app.core.nlp.RulesEngine
import com.ticktxt.app.core.storage.TickStorageRepository
import com.ticktxt.app.core.todotxt.TodoParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * Listens for:
 * - ACTION_BOOT_COMPLETED
 * - ACTION_MY_PACKAGE_REPLACED (app update)
 * - ACTION_TIMEZONE_CHANGED / ACTION_TIME_CHANGED ("android.intent.action.TIME_SET")
 *
 * Uses `goAsync()` on `Dispatchers.IO` so loading `todo.txt` (including SAF streams)
 * and rescheduling alarms never blocks the main receiver thread.
 */
class BootAndTimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val validActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            "android.intent.action.TIME_SET"
        )
        if (intent.action in validActions) {
            val appContext = context.applicationContext
            val um = appContext.getSystemService(Context.USER_SERVICE) as? UserManager
            if (um != null && !um.isUserUnlocked) return

            val pendingResult = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    AlarmResyncWorker.enqueueImmediateResync(appContext, reason = intent.action ?: "boot")
                } finally {
                    runCatching { pendingResult.finish() }
                }
            }
        }
    }
}

object AlarmResyncWorker {
    fun enqueueImmediateResync(context: Context, @Suppress("UNUSED_PARAMETER") reason: String) {
        runCatching {
            val repo = TickStorageRepository(context)
            val loaded = repo.loadAllFromSafFolder()
            val rules = RulesEngine.parse(loaded.rulesText)
            val settings = repo.loadSettings()
            val scheduler = ReminderScheduler(context)
            val now = ZonedDateTime.now()
            scheduler.syncTaskSchedules(
                tasks = loaded.tasks,
                now = now,
                forceAll = true,
                notes = loaded.notes,
                defaultMorningTime = rules.morningTime,
                defaultMaxSnoozes = rules.maxSnoozes
            )
            val digestTime = rules.dailyDigestTime
                ?: TodoParser.parseTimeOrNull(settings.dailyDigestTime)
                ?: LocalTime.of(8, 30)
            scheduler.scheduleDailyDigest(
                enabled = settings.dailyDigestEnabled || rules.dailyDigestTime != null,
                time = digestTime,
                now = now
            )
            scheduler.scheduleMidnightRollover(now)
        }
    }
}
