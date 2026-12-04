package com.ticktxt.app.core.todotxt

import com.ticktxt.app.core.reminders.ReminderSpec
import com.ticktxt.app.core.reminders.ReminderTrigger
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * Supports community-standard and extended todo.txt `rec:` tags:
 * - Flexible periodic (`rec:1d`, `rec:2w`, `rec:1m`, `rec:1y`, `rec:3b`):
 *   Next due date is calculated from the completion date.
 * - Strict periodic (`rec:+1d`, `rec:+2w`, `rec:+1m`, `rec:+1y`, `rec:+3b`):
 *   Next due date is calculated from the original `due:` date.
 * - Multi-weekday (`rec:mon,wed,fri`, `rec:+tue,thu`):
 *   Advances to the next matching day of week strictly after the anchor date.
 * - Ordinal monthly weekday (`rec:1st-mon`, `rec:+2nd-tue`, `rec:last-fri`):
 *   Advances to that weekday in the month (next month if anchor is on/after it).
 * - End-of-month (`rec:eom`, `rec:+eom`):
 *   Advances to the last day of the next month (preserving Jan 31 -> Feb 28 -> Mar 31 -> Apr 30).
 */
object RecurrenceCalculator {

    sealed class RecurrenceRule {
        abstract val isStrict: Boolean

        data class Periodic(
            override val isStrict: Boolean,
            val amount: Int,
            val unit: Char // 'd' days, 'b' business days, 'w' weeks, 'm' months, 'y' years
        ) : RecurrenceRule()

        data class Weekdays(
            override val isStrict: Boolean,
            val days: Set<DayOfWeek>
        ) : RecurrenceRule()

        data class MonthlyOrdinalWeekday(
            override val isStrict: Boolean,
            val ordinal: Int, // 1..4 or -1 for last
            val dayOfWeek: DayOfWeek
        ) : RecurrenceRule()

        data class EndOfMonth(
            override val isStrict: Boolean
        ) : RecurrenceRule()
    }

    private val REC_PERIODIC_REGEX = Regex("^(\\+)?([1-9]\\d*)([dbwmyDBWMY])$")
    private val REC_ORDINAL_DOW_REGEX = Regex("^(\\+)?(1st|2nd|3rd|4th|last)-(mon(?:day)?|tue(?:s(?:day)?)?|wed(?:nesday)?|thu(?:r(?:s(?:day)?)?)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?)$", RegexOption.IGNORE_CASE)
    private val REC_EOM_REGEX = Regex("^(\\+)?(?:eom|last-day)$", RegexOption.IGNORE_CASE)

    private val DOW_MAP = mapOf(
        "mon" to DayOfWeek.MONDAY, "monday" to DayOfWeek.MONDAY,
        "tue" to DayOfWeek.TUESDAY, "tues" to DayOfWeek.TUESDAY, "tuesday" to DayOfWeek.TUESDAY,
        "wed" to DayOfWeek.WEDNESDAY, "wednesday" to DayOfWeek.WEDNESDAY,
        "thu" to DayOfWeek.THURSDAY, "thur" to DayOfWeek.THURSDAY, "thurs" to DayOfWeek.THURSDAY, "thursday" to DayOfWeek.THURSDAY,
        "fri" to DayOfWeek.FRIDAY, "friday" to DayOfWeek.FRIDAY,
        "sat" to DayOfWeek.SATURDAY, "saturday" to DayOfWeek.SATURDAY,
        "sun" to DayOfWeek.SUNDAY, "sunday" to DayOfWeek.SUNDAY
    )

    fun parseRule(spec: String?): RecurrenceRule? {
        if (spec == null) return null
        val trimmed = spec.trim()
        if (trimmed.isEmpty()) return null

        // 1. Periodic: [+]<N><d|b|w|m|y>
        REC_PERIODIC_REGEX.matchEntire(trimmed)?.let { match ->
            val isStrict = match.groupValues[1] == "+"
            val amount = match.groupValues[2].toIntOrNull() ?: return null
            val unit = match.groupValues[3].lowercase()[0]
            return RecurrenceRule.Periodic(isStrict = isStrict, amount = amount, unit = unit)
        }

        // 2. End of month: [+]eom | [+]last-day
        REC_EOM_REGEX.matchEntire(trimmed)?.let { match ->
            return RecurrenceRule.EndOfMonth(isStrict = match.groupValues[1] == "+")
        }

        // 3. Ordinal weekday of month: [+]1st-mon, [+]last-fri
        REC_ORDINAL_DOW_REGEX.matchEntire(trimmed)?.let { match ->
            val isStrict = match.groupValues[1] == "+"
            val ord = when (match.groupValues[2].lowercase()) {
                "1st" -> 1
                "2nd" -> 2
                "3rd" -> 3
                "4th" -> 4
                else -> -1
            }
            val dow = DOW_MAP[match.groupValues[3].lowercase()] ?: return null
            return RecurrenceRule.MonthlyOrdinalWeekday(isStrict = isStrict, ordinal = ord, dayOfWeek = dow)
        }

        // 4. Multi-weekday list: [+]mon,wed,fri
        val isStrict = trimmed.startsWith("+")
        val body = if (isStrict) trimmed.substring(1) else trimmed
        val parts = body.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (parts.isNotEmpty() && parts.all { it in DOW_MAP }) {
            val days = parts.mapNotNull { DOW_MAP[it] }.toSet()
            if (days.isNotEmpty()) {
                return RecurrenceRule.Weekdays(isStrict = isStrict, days = days)
            }
        }

        return null
    }

    fun advanceDate(baseDate: LocalDate, rule: RecurrenceRule): LocalDate {
        return when (rule) {
            is RecurrenceRule.Periodic -> when (rule.unit) {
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
            is RecurrenceRule.Weekdays -> {
                var candidate = baseDate.plusDays(1)
                for (i in 0 until 7) {
                    if (candidate.dayOfWeek in rule.days) return candidate
                    candidate = candidate.plusDays(1)
                }
                baseDate.plusWeeks(1)
            }
            is RecurrenceRule.MonthlyOrdinalWeekday -> {
                val adjuster = if (rule.ordinal == -1) {
                    TemporalAdjusters.lastInMonth(rule.dayOfWeek)
                } else {
                    TemporalAdjusters.dayOfWeekInMonth(rule.ordinal, rule.dayOfWeek)
                }
                val thisMonth = baseDate.withDayOfMonth(1).with(adjuster)
                if (thisMonth.isAfter(baseDate)) {
                    thisMonth
                } else {
                    baseDate.plusMonths(1).withDayOfMonth(1).with(adjuster)
                }
            }
            is RecurrenceRule.EndOfMonth -> {
                val thisEom = baseDate.with(TemporalAdjusters.lastDayOfMonth())
                if (thisEom.isAfter(baseDate)) {
                    thisEom
                } else {
                    baseDate.plusMonths(1).with(TemporalAdjusters.lastDayOfMonth())
                }
            }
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
