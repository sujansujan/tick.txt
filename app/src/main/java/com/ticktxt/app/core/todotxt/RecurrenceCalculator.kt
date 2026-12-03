package com.ticktxt.app.core.todotxt

import com.ticktxt.app.core.reminders.ReminderSpec
import com.ticktxt.app.core.reminders.ReminderTrigger
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/**
 * Supports community-standard todo.txt `rec:` tags:
 * - Flexible recurrence (`rec:1d`, `rec:2w`, `rec:1m`, `rec:1y`, `rec:3b`):
 *   Next due date is calculated from the completion date.
 * - Strict recurrence (`rec:+1d`, `rec:+2w`, `rec:+1m`, `rec:+1y`, `rec:+3b`):
 *   Next due date is calculated from the original `due:` date.
 */
object RecurrenceCalculator {

    data class RecurrenceRule(
        val isStrict: Boolean,
        val amount: Int,
        val unit: Char // 'd' days, 'b' business days, 'w' weeks, 'm' months, 'y' years
    )

    private val REC_REGEX = Regex("^(\\+)?([1-9]\\d*)([dbwmyDBWMY])$")

    fun parseRule(spec: String?): RecurrenceRule? {
        if (spec == null) return null
        val match = REC_REGEX.matchEntire(spec.trim()) ?: return null
        val isStrict = match.groupValues[1] == "+"
        val amount = match.groupValues[2].toIntOrNull() ?: return null
        val unit = match.groupValues[3].lowercase()[0]
        return RecurrenceRule(isStrict = isStrict, amount = amount, unit = unit)
    }

    fun advanceDate(baseDate: LocalDate, rule: RecurrenceRule): LocalDate {
        return when (rule.unit) {
            'd' -> baseDate.plusDays(rule.amount.toLong())
            'w' -> baseDate.plusWeeks(rule.amount.toLong())
            'm' -> baseDate.plusMonths(rule.amount.toLong())
            'y' -> baseDate.plusYears(rule.amount.toLong())
            'b' -> {
                val total = rule.amount.toLong()
                var current = baseDate
                var remaining = total
                when (current.dayOfWeek) {
                    DayOfWeek.SATURDAY -> {
                        current = current.plusDays(2)
                        remaining -= 1
                    }
                    DayOfWeek.SUNDAY -> {
                        current = current.plusDays(1)
                        remaining -= 1
                    }
                    else -> Unit
                }
                if (remaining > 0) {
                    val fullWeeks = remaining / 5L
                    var extraDays = (remaining % 5L).toInt()
                    current = current.plusWeeks(fullWeeks)
                    while (extraDays > 0) {
                        current = current.plusDays(1)
                        if (current.dayOfWeek != DayOfWeek.SATURDAY && current.dayOfWeek != DayOfWeek.SUNDAY) {
                            extraDays--
                        }
                    }
                }
                current
            }
            else -> baseDate.plusDays(rule.amount.toLong())
        }
    }

    fun spawnNextRecurringTask(completedSource: TodoTask, completionDate: LocalDate): TodoTask? {
        val rule = parseRule(completedSource.recurrenceSpec) ?: return null
        val currentDue = completedSource.dueDate
        val anchorDate = if (rule.isStrict && currentDue != null) currentDue else completionDate
        val nextDue = advanceDate(anchorDate, rule)

        var spawned = completedSource.copy(
            isCompleted = false,
            completionDate = null,
            creationDate = completionDate,
            isDirty = true
        )
        // Preserve inline ISO time if the source used `due:YYYY-MM-DDTHH:mm`
        val rawDue = completedSource.getTagValue("due")
        val nextDueValue = if (rawDue != null && 'T' in rawDue) {
            "${nextDue}T${rawDue.substringAfter('T')}"
        } else {
            nextDue.toString()
        }
        spawned = TodoParser.withUpdatedTag(spawned, "due", nextDueValue)

        // Detach previous Google Calendar event ID so the new occurrence syncs independently
        if (spawned.getTagValue("gcal") != null) {
            spawned = TodoParser.withUpdatedTag(spawned, "gcal", null)
        }

        val currentThreshold = completedSource.thresholdDate
        if (currentThreshold != null) {
            val nextThreshold = if (currentDue != null) {
                val leadDays = ChronoUnit.DAYS.between(currentThreshold, currentDue)
                nextDue.minusDays(leadDays)
            } else {
                advanceDate(currentThreshold, rule)
            }
            spawned = TodoParser.withUpdatedTag(spawned, "t", nextThreshold.toString())
        }

        // Advance any absolute `rem:YYYY-MM-DD@HH:mm` reminders alongside the recurrence
        if (completedSource.reminderSpecs.isNotEmpty()) {
            var anyAbsoluteUpdated = false
            val updatedReminders = completedSource.reminderSpecs.map { rawRem ->
                val spec = ReminderSpec.parse(rawRem)
                val trigger = spec?.trigger
                if (spec != null && trigger is ReminderTrigger.AbsoluteDateTime) {
                    anyAbsoluteUpdated = true
                    val remDate = trigger.dateTime.toLocalDate()
                    val nextRemDate = if (currentDue != null) {
                        val leadDays = ChronoUnit.DAYS.between(remDate, currentDue)
                        nextDue.minusDays(leadDays)
                    } else {
                        advanceDate(remDate, rule)
                    }
                    val updatedSpec = spec.copy(
                        trigger = ReminderTrigger.AbsoluteDateTime(
                            LocalDateTime.of(nextRemDate, trigger.dateTime.toLocalTime())
                        )
                    )
                    updatedSpec.toCanonicalSpec()
                } else {
                    rawRem
                }
            }
            if (anyAbsoluteUpdated) {
                spawned = TodoParser.withReplacedMultiTag(spawned, "rem", updatedReminders)
            }
        }
        return spawned
    }
}
