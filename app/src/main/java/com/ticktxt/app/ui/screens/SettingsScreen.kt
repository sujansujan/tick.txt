package com.ticktxt.app.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ticktxt.app.core.reminders.PermissionDiagnostics
import com.ticktxt.app.core.storage.PersistedSettings
import com.ticktxt.app.core.storage.SwipeLeftAction
import com.ticktxt.app.ui.ascii.AsciiBoxActionRow
import com.ticktxt.app.ui.ascii.AsciiBoxBodyRow
import com.ticktxt.app.ui.ascii.AsciiBoxOptionRow
import com.ticktxt.app.ui.ascii.AsciiHorizontalBorder
import com.ticktxt.app.ui.ascii.AsciiTitledTopBorder
import com.ticktxt.app.ui.theme.FontMode
import com.ticktxt.app.ui.theme.LocalTickPalette
import com.ticktxt.app.ui.theme.ThemeMode
import java.io.File

private fun formatReadableStoragePath(rawPath: String): String {
    val decoded = runCatching { Uri.decode(rawPath) }.getOrDefault(rawPath)
    return when {
        decoded.contains("/tree/") -> "SAF: " + decoded.substringAfter("/tree/")
        else -> decoded
    }
}

/**
 * Compact Settings screen with all options strictly inside full-width ASCII boxes:
 * - Dracula / Alucard / AMOLED theme selector (`System | Dracula | AMOLED | Alucard`)
 * - Reminder lead-time presets (`0m | -5m | -15m | -30m | -1h`)
 * - Single-line human-readable SAF storage path + `[/ Folder]`, `[@ Reload]`, `[> Share]`,
 *   `[x Archive -> done.txt]`, and `[< Restore Backup]`.
 */
@Composable
fun SettingsScreen(
    baseDir: File,
    storageFolderPath: String,
    settings: PersistedSettings,
    permissionDiagnostics: PermissionDiagnostics = PermissionDiagnostics(true, false, true, true, 0),
    backupCount: Int = 0,
    completedCount: Int = 0,
    conflictCount: Int = 0,
    onUpdateSettings: (PersistedSettings) -> Unit,
    onSyncAllToGoogleCalendar: () -> Unit,
    onPickFolderWithSaf: () -> Unit,
    onReloadFromFolder: () -> Unit = {},
    onOpenSavedFileLocation: () -> Unit,
    onEditRulesFile: () -> Unit = {},
    onEditRawTodoFile: () -> Unit = {},
    onOpenConflicts: () -> Unit = {},
    onArchiveCompletedTasks: () -> Unit,
    onRestoreLatestBackup: () -> Unit = {},
    onFireImmediateNotification: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalTickPalette.current
    val baseSp = settings.fontSizeSp

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. +--[* APPEARANCE]-----------------------------------------+
        Column(modifier = Modifier.fillMaxWidth()) {
            AsciiTitledTopBorder(
                badgeText = "* APPEARANCE",
                badgeColor = palette.project,
                rightBadgeText = "${settings.fontSizeSp}sp"
            )
            AsciiBoxOptionRow(
                label = "Theme",
                options = listOf(
                    ThemeMode.SYSTEM to "System",
                    ThemeMode.DRACULA_DARK to "Dracula",
                    ThemeMode.AMOLED_BLACK to "AMOLED",
                    ThemeMode.ALUCARD_LIGHT to "Alucard"
                ),
                selectedValue = settings.themeMode,
                onSelect = { onUpdateSettings(settings.copy(themeMode = it)) },
                activeColor = palette.project,
                fontSizeSp = baseSp
            )
            AsciiBoxOptionRow(
                label = "Font",
                options = listOf(
                    FontMode.MONOSPACE to "Mono",
                    FontMode.SYSTEM_SANS to "Sans",
                    FontMode.SYSTEM_SERIF to "Serif"
                ),
                selectedValue = settings.fontMode,
                onSelect = { onUpdateSettings(settings.copy(fontMode = it)) },
                activeColor = palette.project,
                fontSizeSp = baseSp
            )
            AsciiBoxOptionRow(
                label = "Size",
                options = listOf(14, 16, 18, 20).map { it to "${it}sp" },
                selectedValue = settings.fontSizeSp,
                onSelect = { onUpdateSettings(settings.copy(fontSizeSp = it)) },
                activeColor = palette.project,
                fontSizeSp = baseSp
            )
            AsciiBoxOptionRow(
                label = "Swipe<-",
                options = SwipeLeftAction.entries.map { it to it.label },
                selectedValue = settings.swipeLeftAction,
                onSelect = { onUpdateSettings(settings.copy(swipeLeftAction = it)) },
                activeColor = palette.priorityB,
                fontSizeSp = (baseSp - 1).coerceAtLeast(12)
            )
            AsciiHorizontalBorder()
        }

        // 2. +--[! REMINDERS]------------------------------------------+
        Column(modifier = Modifier.fillMaxWidth()) {
            val normalizedOffset = settings.defaultTimedReminder.substringBefore("/")
            val currentTypeCode = settings.defaultTimedReminder.substringAfter("/", "n").take(1).ifEmpty { "n" }
            val selectedRemValue = "$normalizedOffset/$currentTypeCode"
            AsciiTitledTopBorder(
                badgeText = "! REMINDERS",
                badgeColor = palette.priorityB,
                rightBadgeText = "rem:$selectedRemValue (${permissionDiagnostics.scheduledCount})",
                rightBadgeColor = palette.reminder
            )
            AsciiBoxOptionRow(
                label = "Default",
                options = listOf(
                    "0m/$currentTypeCode" to "0m",
                    "-5m/$currentTypeCode" to "-5m",
                    "-15m/$currentTypeCode" to "-15m",
                    "-30m/$currentTypeCode" to "-30m",
                    "-1h/$currentTypeCode" to "-1h"
                ),
                selectedValue = selectedRemValue,
                onSelect = { onUpdateSettings(settings.copy(defaultTimedReminder = it)) },
                activeColor = palette.reminder,
                fontSizeSp = baseSp
            )
            AsciiBoxOptionRow(
                label = "Mode",
                options = listOf(
                    "n" to "Notify (/n)",
                    "a" to "Alarm (/a)",
                    "s" to "Silent (/s)"
                ),
                selectedValue = currentTypeCode,
                onSelect = { newType ->
                    val dateOffset = settings.defaultDateOnlyReminder.substringBefore("/")
                    onUpdateSettings(
                        settings.copy(
                            defaultTimedReminder = "$normalizedOffset/$newType",
                            defaultDateOnlyReminder = "$dateOffset/$newType"
                        )
                    )
                },
                activeColor = palette.priorityB,
                fontSizeSp = (baseSp - 1).coerceAtLeast(12)
            )
            val digestSelection = if (settings.dailyDigestEnabled) settings.dailyDigestTime else "OFF"
            AsciiBoxOptionRow(
                label = "Brief",
                options = listOf(
                    "OFF" to "Off",
                    "07:30" to "07:30",
                    "08:30" to "08:30",
                    "09:00" to "09:00"
                ),
                selectedValue = digestSelection,
                onSelect = { choice ->
                    if (choice == "OFF") {
                        onUpdateSettings(settings.copy(dailyDigestEnabled = false))
                    } else {
                        onUpdateSettings(settings.copy(dailyDigestEnabled = true, dailyDigestTime = choice))
                    }
                },
                activeColor = palette.contextTag,
                fontSizeSp = (baseSp - 1).coerceAtLeast(12)
            )
            val diagSummary = buildString {
                append(if (permissionDiagnostics.canScheduleExactAlarms) "Exact:OK" else "Exact:OFF")
                append(" | ")
                append(if (permissionDiagnostics.fullScreenIntentAllowed) "FullScr:OK" else "FullScr:OFF")
                append(" | ")
                append(if (permissionDiagnostics.notificationsEnabled) "Notif:OK" else "Notif:OFF")
                append(" | ")
                append(if (permissionDiagnostics.ignoringBatteryOptimizations) "Batt:OK" else "Batt:OPT")
            }
            val allPermsOk = permissionDiagnostics.canScheduleExactAlarms &&
                permissionDiagnostics.fullScreenIntentAllowed &&
                permissionDiagnostics.notificationsEnabled
            AsciiBoxBodyRow(
                text = diagSummary,
                textColor = if (allPermsOk) palette.fgMuted else palette.priorityB,
                fontSizeSp = (baseSp - 3).coerceAtLeast(10),
                singleLine = true
            )
            AsciiBoxActionRow(
                actions = listOf(
                    Triple<String, Color, () -> Unit>("[! Exact]", if (permissionDiagnostics.canScheduleExactAlarms) palette.fgMuted else palette.priorityA) {
                        runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                        Uri.parse("package:${context.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                        Unit
                    },
                    Triple<String, Color, () -> Unit>("[! FullScr]", if (permissionDiagnostics.fullScreenIntentAllowed) palette.fgMuted else palette.priorityA) {
                        runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                        Uri.parse("package:${context.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            } else {
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                )
                            }
                        }
                        Unit
                    },
                    Triple<String, Color, () -> Unit>("[! Overlay]", palette.project) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                        Unit
                    },
                    Triple<String, Color, () -> Unit>("[! Test]", palette.priorityA) {
                        onFireImmediateNotification()
                    }
                ),
                fontSizeSp = (baseSp - 2).coerceAtLeast(11)
            )
            AsciiHorizontalBorder()
        }

        // 3. +--[# GOOGLE CALENDAR]------------------------------------+
        Column(modifier = Modifier.fillMaxWidth()) {
            AsciiTitledTopBorder(
                badgeText = "# GOOGLE CALENDAR",
                badgeColor = palette.contextTag,
                rightBadgeText = if (settings.autoSyncGoogleCalendar) "AUTO:ON" else "AUTO:OFF",
                rightBadgeColor = if (settings.autoSyncGoogleCalendar) palette.reminder else palette.fgMuted
            )
            AsciiBoxActionRow(
                actions = listOf(
                    Triple<String, Color, () -> Unit>(
                        if (settings.autoSyncGoogleCalendar) "[x] Auto-Sync" else "[ ] Auto-Sync",
                        if (settings.autoSyncGoogleCalendar) palette.reminder else palette.fgMuted
                    ) {
                        onUpdateSettings(settings.copy(autoSyncGoogleCalendar = !settings.autoSyncGoogleCalendar))
                    },
                    Triple<String, Color, () -> Unit>("[# GCal Sync]", palette.contextTag) {
                        onSyncAllToGoogleCalendar()
                    }
                ),
                fontSizeSp = baseSp
            )
            AsciiHorizontalBorder()
        }

        // 4. +--[/ PLAIN TEXT STORAGE & BACKUPS]-----------------------+
        Column(modifier = Modifier.fillMaxWidth()) {
            val readablePath = remember(storageFolderPath) {
                formatReadableStoragePath(storageFolderPath)
            }
            AsciiTitledTopBorder(
                badgeText = "/ PLAIN TEXT STORAGE",
                badgeColor = palette.project,
                rightBadgeText = "bak:$backupCount"
            )
            AsciiBoxBodyRow(
                text = readablePath,
                textColor = palette.fgMuted,
                fontSizeSp = (baseSp - 2).coerceAtLeast(11),
                singleLine = true
            )
            AsciiBoxActionRow(
                actions = listOf(
                    Triple<String, Color, () -> Unit>("[/ Folder]", palette.project) { onPickFolderWithSaf() },
                    Triple<String, Color, () -> Unit>("[~ Reload]", palette.contextTag) { onReloadFromFolder() },
                    Triple<String, Color, () -> Unit>("[> Share]", palette.fg) { onOpenSavedFileLocation() }
                ),
                fontSizeSp = (baseSp - 1).coerceAtLeast(12)
            )
            AsciiHorizontalBorder(corner = "|")
            AsciiBoxActionRow(
                actions = buildList {
                    add(Triple<String, Color, () -> Unit>("[~ Edit Rules]", palette.project) { onEditRulesFile() })
                    add(Triple<String, Color, () -> Unit>("[# Raw todo.txt]", palette.contextTag) { onEditRawTodoFile() })
                    if (conflictCount > 0) {
                        add(Triple<String, Color, () -> Unit>("[! Conflicts ($conflictCount)]", palette.priorityA) { onOpenConflicts() })
                    }
                },
                fontSizeSp = (baseSp - 1).coerceAtLeast(12)
            )
            AsciiHorizontalBorder(corner = "|")
            AsciiBoxActionRow(
                actions = listOf(
                    Triple<String, Color, () -> Unit>(
                        if (completedCount > 0) "[x Archive ($completedCount) -> done.txt]" else "[x Archive -> done.txt]",
                        if (completedCount > 0) palette.reminder else palette.fgMuted
                    ) { onArchiveCompletedTasks() },
                    Triple<String, Color, () -> Unit>(
                        if (backupCount > 0) "[< Restore Backup ($backupCount)]" else "[< No Backups]",
                        if (backupCount > 0) palette.priorityB else palette.fgMuted
                    ) { onRestoreLatestBackup() }
                ),
                fontSizeSp = (baseSp - 2).coerceAtLeast(11)
            )
            AsciiHorizontalBorder()
        }
    }
}
