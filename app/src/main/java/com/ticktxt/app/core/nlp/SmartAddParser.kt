package com.ticktxt.app.core.nlp

import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Deterministic, 100% offline Natural-Language Capture Engine (zero LLM required):
 *
 * 1. Human-friendly Date & Time Parsing:
 *    - Colloquial & shorthand clock formats: `9:30am`, `9.30pm`, `930am`, `5p`, `9a`, `14:30`, `at 1430`,
 *      `at 9`, `by 5`, `around 3`, `before 7:30`, `gym at 6 30`, `half past 9`, `quarter to 8`, `9 o'clock`.
 *    - Smart AM/PM disambiguation that respects period words (`morning`/`tonight`), future dates,
 *      and current time of day so `"submit report by 5"` -> `17:00` and `"tomorrow morning at 6"` -> `06:00`.
 *    - Natural dates, shorthands & milestones: `tmr`/`tmrw`/`tod`/`2nite`, `day after tomorrow`,
 *      `eod`/`cob`/`eow`/`eom`, `before lunch`/`after work`/`before bed`, `friday morning`,
 *      `in half an hour`, `in two hours`, `in a couple days`, `25/11`, `11/25`, `2026-11-25`,
 *      plus defer dates (`starting monday`, `defer until next week` -> `t:YYYY-MM-DD`).
 *
 * 2. Scored 6-Signal Context (`@`) & Project (`+`) Suggestion Engine (`TagSuggestionEngine`):
 *    - Rules + stemming + bigrams + weighted statistical history (`todo.txt` & `done.txt`)
 *      + fuzzy typo-tolerant matching + action-verb medium cues + cross-tag affinity.
 */
object SmartAddParser {

    private val WEEKDAY_MAP = mapOf(
        "monday" to DayOfWeek.MONDAY, "mon" to DayOfWeek.MONDAY, "mnday" to DayOfWeek.MONDAY,
        "tuesday" to DayOfWeek.TUESDAY, "tue" to DayOfWeek.TUESDAY, "tues" to DayOfWeek.TUESDAY,
        "tuesdy" to DayOfWeek.TUESDAY, "tuesay" to DayOfWeek.TUESDAY,
        "wednesday" to DayOfWeek.WEDNESDAY, "wed" to DayOfWeek.WEDNESDAY,
        "wensday" to DayOfWeek.WEDNESDAY, "wednsday" to DayOfWeek.WEDNESDAY, "wednesdy" to DayOfWeek.WEDNESDAY,
        "thursday" to DayOfWeek.THURSDAY, "thu" to DayOfWeek.THURSDAY, "thurs" to DayOfWeek.THURSDAY,
        "thrusday" to DayOfWeek.THURSDAY, "thurday" to DayOfWeek.THURSDAY, "thursdy" to DayOfWeek.THURSDAY,
        "friday" to DayOfWeek.FRIDAY, "fri" to DayOfWeek.FRIDAY, "fridy" to DayOfWeek.FRIDAY,
        "saturday" to DayOfWeek.SATURDAY, "sat" to DayOfWeek.SATURDAY,
        "saterday" to DayOfWeek.SATURDAY, "saturdy" to DayOfWeek.SATURDAY,
        "sunday" to DayOfWeek.SUNDAY, "sun" to DayOfWeek.SUNDAY, "sundy" to DayOfWeek.SUNDAY
    )

    private val WEEKDAY_SHORT_CODE = mapOf(
        DayOfWeek.MONDAY to "mon",
        DayOfWeek.TUESDAY to "tue",
        DayOfWeek.WEDNESDAY to "wed",
        DayOfWeek.THURSDAY to "thu",
        DayOfWeek.FRIDAY to "fri",
        DayOfWeek.SATURDAY to "sat",
        DayOfWeek.SUNDAY to "sun"
    )

    private val MONTH_MAP = mapOf(
        "january" to 1, "jan" to 1, "januray" to 1,
        "february" to 2, "feb" to 2, "febuary" to 2, "feburary" to 2,
        "march" to 3, "mar" to 3,
        "april" to 4, "apr" to 4, "apirl" to 4,
        "may" to 5,
        "june" to 6, "jun" to 6,
        "july" to 7, "jul" to 7,
        "august" to 8, "aug" to 8, "augst" to 8,
        "september" to 9, "sep" to 9, "sept" to 9, "septmber" to 9,
        "october" to 10, "oct" to 10, "octber" to 10,
        "november" to 11, "nov" to 11, "novmber" to 11,
        "december" to 12, "dec" to 12, "decmber" to 12
    )

    private val WORD_NUMBER_MAP = mapOf(
        "a" to 1.0, "an" to 1.0, "one" to 1.0, "two" to 2.0, "three" to 3.0, "four" to 4.0,
        "five" to 5.0, "six" to 6.0, "seven" to 7.0, "eight" to 8.0, "nine" to 9.0, "ten" to 10.0,
        "eleven" to 11.0, "twelve" to 12.0, "fifteen" to 15.0, "twenty" to 20.0,
        "thirty" to 30.0, "forty" to 40.0, "forty-five" to 45.0, "sixty" to 60.0
    )

    private const val WEEKDAY_ALT =
        "monday|tuesday|wednesday|thursday|friday|saturday|sunday|mnday|tuesdy|tuesay|wensday|wednsday|wednesdy|thrusday|thurday|thursdy|fridy|saterday|saturdy|sundy|mon|tue|tues|wed|thu|thurs|fri|sat|sun"

    private const val MONTH_ALT =
        "jan(?:uary|uray)?|feb(?:ruary|uary|urary)?|mar(?:ch)?|apr(?:il)?|apirl|may|jun(?:e)?|jul(?:y)?|aug(?:ust|st)?|sep(?:t(?:ember|mber)?)?|oct(?:ober|ber)?|nov(?:ember|mber)?|dec(?:ember|mber)?"

    private const val WORD_NUM_ALT =
        "a|an|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|twenty|thirty|forty-five|forty|sixty"

    private const val NON_TIME_UNIT_LOOKAHEAD =
        "(?!\\s*(?:st|nd|rd|th|%|days?|weeks?|wks?|months?|mos?|years?|yrs?|hrs?|hours?|mins?|minutes?|secs?|seconds?|items?|times?|dollars?|usd|eur|gbp|kg|lbs?|km|mi|miles?|ft|px|gb|mb|tb|people|pages?|chapters?|steps?|copies|bottles?|packs?|bags?|boxes?))"

    private val COMMON_FRACTIONS = setOf(
        1 to 2, 1 to 3, 2 to 3, 1 to 4, 3 to 4, 1 to 8, 3 to 8, 5 to 8, 7 to 8
    )

    // Guard bare ratios/ratings/24-7 from being misparsed as slash dates when no date preposition/year is given
    private val NON_DATE_RATIOS = setOf(
        24 to 7, 16 to 9, 16 to 10, 4 to 3, 21 to 9, 9 to 16,
        10 to 10, 9 to 10, 8 to 10, 7 to 10, 5 to 5, 4 to 5
    )

    private val MDY_COUNTRIES = setOf("US", "PH", "FM", "MH", "PW")

    // Pre-compiled regexes hoisted out of `parse()` so live keystroke parsing allocates zero Pattern objects
    private val RX_URL = Regex("\\b(?:https?|ftp|mailto|file|tel):[^\\s]+", RegexOption.IGNORE_CASE)
    private val RX_BACKTICK_ESCAPE = Regex("`([^`]+)`")
    private val RX_PROTECTED = Regex("\"[^\"]+\"|\\b[A-Za-z]+'s\\b|\\b(?:May|March)\\s+(?:I|we|you|madness)\\b", RegexOption.IGNORE_CASE)
    private val RX_EXPLICIT_PRI = Regex("^\\s*\\(([A-Z])\\)(?=\\s|$)")
    private val RX_EXPLICIT_PROJ = Regex("(?<=^|\\s)\\+([A-Za-z0-9_-]*[A-Za-z][A-Za-z0-9_-]*)(?=\\s|$)")
    private val RX_EXPLICIT_CTX = Regex("(?<=^|\\s)@([A-Za-z0-9_-]*[A-Za-z][A-Za-z0-9_-]*)(?=\\s|$)")
    private val RX_EXPLICIT_KV = Regex("(?<=^|\\s)([A-Za-z][A-Za-z0-9_-]*):([^\\s:]+[^\\s]*)(?=\\s|$)")
    private val RX_LEADING_REM = Regex("^\\s*(?:please\\s+)?(alarm|remind|notify|remember)(?:\\s+me)?\\s+to\\b", RegexOption.IGNORE_CASE)
    private val RX_LEADING_REM_DEFERRED = Regex("^\\s*(?:please\\s+)?(alarm|remind|notify)\\s+me(?=\\s+(?:in|after|at|on|by|before|tomorrow|tmr|tmrw|tommorow|tommorrow|tomorow|today|tdy|tonight|next|this|$WEEKDAY_ALT)\\b)", RegexOption.IGNORE_CASE)
    private val RX_NO_REM = Regex("\\b(?:don't|do not|no)\\s+remind(?:\\s+me)?\\b", RegexOption.IGNORE_CASE)
    private val RX_SILENT_REM = Regex("\\b(?:silent(?:ly)?\\s+remind(?:er|\\s+me)?|quiet\\s+remind(?:er)?)\\b", RegexOption.IGNORE_CASE)
    private val RX_REPEAT_ALARM = Regex("\\b(?:repeating\\s+alarm|nag(?:\\s+me)?(?:\\s+every\\s+min(?:ute)?)?)\\b", RegexOption.IGNORE_CASE)
    private val RX_WAKE_ALARM = Regex("\\b(?:set\\s+(?:an?\\s+)?alarm(?:\\s+(?:for|at))?|wake\\s+me(?:\\s+up)?(?:\\s+at)?)\\s+(\\d{1,2})(?:[:.](\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?|a|p)?\\b", RegexOption.IGNORE_CASE)
    private val RX_REM_BEFORE = Regex("\\b(alarm|remind(?:\\s+me)?|notify(?:\\s+me)?|notification)\\s+(\\d+(?:\\.\\d+)?)\\s*(min(?:ute)?s?|m|hr?s?|hours?|h|days?|d|weeks?|w)\\s+before\\b", RegexOption.IGNORE_CASE)
    private val RX_REM_DAY_BEFORE = Regex("\\b(alarm|remind(?:\\s+me)?|notify(?:\\s+me)?)\\s+the\\s+day\\s+before\\b", RegexOption.IGNORE_CASE)
    private val RX_REM_AT = Regex("\\b(alarm|remind(?:\\s+me)?|notify(?:\\s+me)?)\\s+at\\s+(\\d{1,2})(?:[:.](\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?|a|p)?\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_EOM = Regex("\\b(?:(?:strictly\\s+)?every\\s+(?:end\\s+of\\s+(?:the\\s+)?month|eom)|last\\s+day\\s+of\\s+every\\s+month)\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_ORDINAL_DOW = Regex("\\b(?:every\\s+)?(1st|first|2nd|second|3rd|third|4th|fourth|last)\\s+($WEEKDAY_ALT)\\s+of\\s+every\\s+month\\b|\\bevery\\s+(1st|first|2nd|second|3rd|third|4th|fourth|last)\\s+($WEEKDAY_ALT)\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_MULTI_WEEKDAY = Regex("\\bevery\\s+($WEEKDAY_ALT)(?:\\s*(?:,|\\band\\b)\\s*($WEEKDAY_ALT))+\\b", RegexOption.IGNORE_CASE)
    private val RX_WEEKDAY_TOKEN = Regex("\\b($WEEKDAY_ALT)\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_EVERY_OTHER = Regex("\\b(strictly\\s+)?every\\s+other\\s+(day|week|month|year|$WEEKDAY_ALT)\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_SHORTHAND = Regex("\\b(strictly\\s+)?(biweekly|bi-weekly|fortnightly|quarterly|annually)\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_DOM_MONTHLY = Regex("\\b(?:on\\s+)?the\\s+(\\d{1,2})(?:st|nd|rd|th)\\s+of\\s+every\\s+month\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_WEEKDAYS = Regex("\\b(?:every\\s+weekday|on\\s+weekdays|weekdays)\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_PERIODIC = Regex("\\b(strictly\\s+)?(?:every\\s+(\\d+)\\s+(day|week|month|year)s?|every\\s+(day|week|month|year)|daily|weekly|monthly|yearly)(?:\\s+on\\s+the\\s+(\\d{1,2})(?:st|nd|rd|th)?)?\\b", RegexOption.IGNORE_CASE)
    private val RX_REC_WEEKDAY = Regex("\\b(strictly\\s+)?every\\s+($WEEKDAY_ALT)\\b", RegexOption.IGNORE_CASE)
    private val RX_DEFER = Regex("\\b(?:starting|defer(?:\\s+until|\\s+to)?|hide\\s+until|wait\\s+until|not\\s+before|snooze\\s+until)\\s+(?:(next|this)\\s+)?(today|tomorrow|tmr|tmrw|tommorow|tommorrow|tomorow|next\\s+week|next\\s+month|\\d{4}-\\d{2}-\\d{2}|(?:$MONTH_ALT)[\\s-]+\\d{1,2}(?:st|nd|rd|th)?|\\d{1,2}(?:st|nd|rd|th)?[\\s-]+(?:$MONTH_ALT)|$WEEKDAY_ALT)\\b", RegexOption.IGNORE_CASE)
    private val RX_ISO_DATE_ONLY = Regex("\\d{4}-\\d{2}-\\d{2}")
    private val RX_RANGE_MERIDIEM = Regex("\\b(from\\s+|between\\s+)?(\\d{1,2})(?:[:.](\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?)?\\s*(to|until|and|-)\\s*(\\d{1,2})(?:[:.](\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?)\\b", RegexOption.IGNORE_CASE)
    private val RX_RANGE_24H = Regex("\\b(from\\s+|between\\s+)?(\\d{1,2}):([0-5]\\d)\\s*(to|until|and|-)\\s*(\\d{1,2}):([0-5]\\d)\\b", RegexOption.IGNORE_CASE)
    private val RX_DURATION = Regex("\\bfor\\s+(?:half\\s+an?\\s+hour|(\\d+(?:\\.\\d+)?)\\s*(min(?:ute)?s?|m|hr?s?|hours?|h))\\b", RegexOption.IGNORE_CASE)
    private val RX_SPOKEN_OFFSET = Regex("\\b(?:in|after)\\s+(?:a\\s+)?(week\\s+and\\s+a\\s+half|half\\s+(?:an\\s+)?hour|quarter\\s+(?:of\\s+an\\s+)?hour|couple\\s+(?:of\\s+)?(min(?:ute)?s?|hr?s?|hours?|days?|weeks?)|few\\s+(min(?:ute)?s?|hr?s?|hours?|days?))\\b", RegexOption.IGNORE_CASE)
    private val RX_COMPOUND_OFFSET = Regex("\\b(?:in|after)\\s+(\\d+)\\s*(?:hr?s?|hours?|h)\\s*(?:and\\s*)?(\\d+)\\s*(?:min(?:ute)?s?|m)\\b", RegexOption.IGNORE_CASE)
    private val RX_UNIT_OFFSET = Regex("\\b(?:in|after)\\s+($WORD_NUM_ALT|\\d+(?:\\.\\d+)?)\\s*(sec(?:ond)?s?|s|min(?:ute)?s?|m|hr?s?|hours?|h|days?|d|weeks?|wks?|w|fortnights?|months?|mos?|mo|years?|yrs?|y)\\b", RegexOption.IGNORE_CASE)
    private val RX_FROM_NOW = Regex("\\b($WORD_NUM_ALT|\\d+)\\s+(day|week|month)s?\\s+from\\s+(?:now|today)\\b", RegexOption.IGNORE_CASE)
    private val RX_OFFSET_FROM_WEEKDAY = Regex("\\b($WORD_NUM_ALT|\\d+)\\s+(day|week)s?\\s+from\\s+(?:(this|next)\\s+)?($WEEKDAY_ALT)\\b", RegexOption.IGNORE_CASE)
    private val RX_HALF_PAST = Regex("\\b(?:(?:at|by|before|around|until|~)\\s+)?half\\s+(?:past\\s+)?(\\d{1,2})(?:\\s*(a\\.?m\\.?|p\\.?m\\.?))?\\b", RegexOption.IGNORE_CASE)
    private val RX_QUARTER = Regex("\\b(?:(?:at|by|before|around|until|~)\\s+)?quarter\\s+(past|to|till|of)\\s+(\\d{1,2})(?:\\s*(a\\.?m\\.?|p\\.?m\\.?))?\\b", RegexOption.IGNORE_CASE)
    private val RX_OCLOCK = Regex("\\b(?:(?:at|by|before|around|until|~)\\s+)?(\\d{1,2})\\s*o'?clock\\b", RegexOption.IGNORE_CASE)
    private val RX_NOON_MIDNIGHT = Regex("\\b(?:(?:at|by|before|around|until)\\s+)?(noon|midday|midnight)\\b", RegexOption.IGNORE_CASE)
    private val RX_EXPLICIT_AMPM = Regex("\\b(?:(?:at|by|before|around|until|~)\\s+)?(?:(\\d{1,2})(?:[:.](\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?)|(\\d{1,2})(\\d{2})\\s*(am|pm)|(\\d{1,2})(?:[:.](\\d{2}))?(a|p))(?=$|\\s|[,;!?])", RegexOption.IGNORE_CASE)
    private val RX_MILITARY_TIME = Regex("\\b(?:(?:at|by|before|around|until|~)\\s+)?([01]\\d|2[0-3])([0-5]\\d)\\s*(?:h|hrs?)\\b|\\b(?:at|by|before|around|until|~)\\s+([01]\\d|2[0-3])([0-5]\\d)\\b", RegexOption.IGNORE_CASE)
    private val RX_COLON_DOT_TIME = Regex("\\b(?:(?:at|by|before|around|until|~)\\s+)?(\\d{1,2}):([0-5]\\d)\\b|\\b(?:at|by|before|around|until|~)\\s+(\\d{1,2})\\.([0-5]\\d)\\b", RegexOption.IGNORE_CASE)
    private val RX_BARE_PREP_HOUR = Regex("\\b(?:at|by|before|around|until|~)\\s+(\\d{1,2})(?:\\s+([0-5]\\d))?\\b$NON_TIME_UNIT_LOOKAHEAD", RegexOption.IGNORE_CASE)
    private val RX_EOD = Regex("\\b(?:(?:by|before|until)\\s+)?(eod|end\\s+of\\s+(?:the\\s+)?day|cob|close\\s+of\\s+business)\\b", RegexOption.IGNORE_CASE)
    private val RX_NAMED_PERIOD = Regex("\\b(tonight|tonite|2nite|early\\s+morning|late\\s+afternoon|late\\s+evening|at\\s+dusk|after\\s+lunch|before\\s+lunch|at\\s+lunch|lunchtime|after\\s+work|before\\s+bed|bedtime)\\b", RegexOption.IGNORE_CASE)
    private val RX_RESCHEDULE_DATE = Regex("\\b(from\\s+(?:(?:this|next)\\s+)?(?:$WEEKDAY_ALT|today|tomorrow|tmr|tmrw|tommorow|tomorow))\\s+(to\\s+(?:(this|next)\\s+)?($WEEKDAY_ALT|today|tomorrow|tmr|tmrw|tommorow|tomorow)(?:\\s+(morning|afternoon|evening|night))?)\\b", RegexOption.IGNORE_CASE)
    private val RX_OVERMORROW = Regex("\\b(?:(?:by|before|until|on)\\s+)?(?:the\\s+)?(day\\s+after\\s+tomorrow|overmorrow)(?:\\s+(morning|afternoon|evening|night))?\\b", RegexOption.IGNORE_CASE)
    private val RX_TODAY_TMRW = Regex("\\b(?:(?:by|before|until|on)\\s+)?(today|tdy|2day|tomorrow|tmrw|tmr|tmrrw|tomo|tomorow|tommorow|tommorrow|2mrw)(?:\\s+(morning|afternoon|evening|night))?\\b", RegexOption.IGNORE_CASE)
    private val RX_THIS_PERIOD = Regex("\\b(this\\s+(morning|afternoon|evening)|later\\s+today)\\b", RegexOption.IGNORE_CASE)
    private val RX_ORDINAL_DOW_MONTH = Regex("\\b(?:(?:by|before|until|on)\\s+)?(?:the\\s+)?(1st|first|2nd|second|3rd|third|4th|fourth|last)\\s+($WEEKDAY_ALT)\\s+of\\s+(this|next)\\s+month\\b", RegexOption.IGNORE_CASE)
    private val RX_NEXT_WEEK_DOW = Regex("\\b(?:(?:by|before|until|on)\\s+)?(?:next\\s+week\\s+($WEEKDAY_ALT)|($WEEKDAY_ALT)\\s+next\\s+week)(?:\\s+(morning|afternoon|evening|night))?\\b", RegexOption.IGNORE_CASE)
    private val RX_MILESTONES = Regex("\\b(?:(?:by|before|until|on)\\s+)?(eow|end\\s+of\\s+(?:the\\s+)?week|eom|end\\s+of\\s+(?:the\\s+)?month|last\\s+day\\s+of\\s+(?:the\\s+|this\\s+)?month|eoq|end\\s+of\\s+(?:the\\s+)?quarter|next\\s+weekend|this\\s+weekend|next\\s+week|next\\s+month)\\b", RegexOption.IGNORE_CASE)
    private val RX_BARE_ISO_DATE = Regex("\\b(?:(?:by|before|until|on|due)\\s+)?(\\d{4})-(\\d{2})-(\\d{2})\\b", RegexOption.IGNORE_CASE)
    private val RX_SLASH_DATE = Regex("\\b(?:(by|before|until|on|due)\\s+)?(\\d{1,2})/(\\d{1,2})(?:/(\\d{2,4}))?\\b", RegexOption.IGNORE_CASE)
    private val RX_ORDINAL_DAY = Regex("\\b(?:(?:by|before|until|on)\\s+)?the\\s+(\\d{1,2})(?:st|nd|rd|th)\\b", RegexOption.IGNORE_CASE)
    private val RX_MONTH_DAY = Regex("\\b(?:(?:by|before|until|on)\\s+)?(?:($MONTH_ALT)[\\s-]+(\\d{1,2})(?:st|nd|rd|th)?|(\\d{1,2})(?:st|nd|rd|th)?[\\s-]+($MONTH_ALT))(?:,?\\s*(20\\d{2}))?(?:\\s+(morning|afternoon|evening|night))?\\b", RegexOption.IGNORE_CASE)
    private val RX_WEEKDAY = Regex("\\b(?:(by|before|until|next|this\\s+coming|this|on)\\s+)?($WEEKDAY_ALT)(?:\\s+(morning|afternoon|evening|night))?\\b", RegexOption.IGNORE_CASE)
    private val RX_STANDALONE_PERIOD = Regex("\\b(?:in\\s+the\\s+)?(morning|afternoon|evening)\\b", RegexOption.IGNORE_CASE)
    private val RX_PRIORITY_KW = Regex("(?<=^|\\s)(!!!|!!|!|\\bp1\\b|\\bp2\\b|\\bp3\\b|\\burgent\\b|\\basap\\b|\\bimportant\\b|\\bhigh\\s+priority\\b|\\bmedium\\s+priority\\b|\\blow\\s+priority\\b)(?=\\s|$)", RegexOption.IGNORE_CASE)
    private val RX_MULTI_WS = Regex("\\s+")
    private val RX_LEADING_CONJ = Regex("^\\s*(?:to|and)\\s+", RegexOption.IGNORE_CASE)
    private val RX_TRAILING_PREP = Regex("\\s+(?:at|on|by|in|for|to|of|around|before|until|~)\\s*$", RegexOption.IGNORE_CASE)
    private val RX_SPACE_BEFORE_PUNCT = Regex("\\s+([,;])")
    private val RX_DUP_PUNCT = Regex("([,;])(?:\\s*[,;])+")
    private val RX_EDGE_PUNCT = Regex("^(?:\\s*[,;:\\-–—]+\\s*)|(?:\\s*[,;\\-–—]+\\s*)$")

    fun parse(
        input: String,
        now: LocalDateTime,
        rules: TickRulesConfig = TickRulesConfig(),
        disabledSpanIds: Set<String> = emptySet()
    ): SmartAddParseResult {
        val today = now.toLocalDate()
        val trimmed = input.trim()

        // 0. Quick Note prefix ("note: ...")
        if (trimmed.lowercase().startsWith("note:")) {
            val noteBody = trimmed.substring(5).trim()
            val span = RecognizedSpan(
                id = "note_prefix",
                startIndex = 0,
                endIndex = 5,
                matchedText = trimmed.substring(0, 5),
                category = SpanCategory.NOTE_MODE,
                resolvedToken = "note",
                stripFromTitle = true
            )
            return SmartAddParseResult(
                rawInput = input,
                isNoteCapture = true,
                noteTitle = noteBody.lines().firstOrNull()?.take(48) ?: "untitled",
                strippedTitle = noteBody,
                creationDate = today,
                recognizedSpans = listOf(span),
                formattedTodoLine = noteBody
            )
        }

        val spans = mutableListOf<RecognizedSpan>()
        val consumedMask = BooleanArray(input.length)

        fun isRangeFree(start: Int, end: Int): Boolean {
            if (start < 0 || end > input.length || start >= end) return false
            for (i in start until end) {
                if (consumedMask[i]) return false
            }
            return true
        }

        fun markRange(start: Int, end: Int) {
            for (i in start until end) consumedMask[i] = true
        }

        fun addSpan(
            start: Int,
            end: Int,
            category: SpanCategory,
            resolvedToken: String,
            stripFromTitle: Boolean = true
        ): Boolean {
            val spanId = "${category.name}:$start..$end"
            if (spanId in disabledSpanIds) return false
            if (!isRangeFree(start, end)) return false
            if (stripFromTitle) markRange(start, end)
            spans.add(
                RecognizedSpan(
                    id = spanId,
                    startIndex = start,
                    endIndex = end,
                    matchedText = input.substring(start, end),
                    category = category,
                    resolvedToken = resolvedToken,
                    stripFromTitle = stripFromTitle
                )
            )
            return true
        }

        // Protect URLs, backtick-escaped literals, possessive/proper constructs ("Tuesday's cafe"), and quoted text
        val protectedMask = BooleanArray(input.length)
        RX_URL.findAll(input).forEach { m ->
            for (i in m.range) protectedMask[i] = true
        }
        RX_BACKTICK_ESCAPE.findAll(input).forEach { m ->
            // Strip the surrounding backtick delimiters while keeping interior text protected & literal
            consumedMask[m.range.first] = true
            consumedMask[m.range.last] = true
            for (i in (m.range.first + 1) until m.range.last) protectedMask[i] = true
        }
        RX_PROTECTED.findAll(input).forEach { m ->
            for (i in m.range) protectedMask[i] = true
        }

        fun isUnprotected(range: IntRange): Boolean =
            range.all { !protectedMask[it] && !consumedMask[it] }

        var explicitPriority: Char? = null
        var explicitDueDate: LocalDate? = null
        var explicitDueTime: LocalTime? = null
        var explicitThreshold: LocalDate? = null
        var explicitRecurrence: String? = null
        val explicitProjects = mutableListOf<String>()
        val explicitContexts = mutableListOf<String>()
        val explicitReminders = mutableListOf<String>()
        val passthroughTags = mutableListOf<String>()

        // =====================================================================
        // PASS 1: Explicit todo.txt tokens (highest precedence)
        // =====================================================================
        RX_EXPLICIT_PRI.find(input)?.let { m ->
            val p = m.groupValues[1][0]
            if (addSpan(m.range.first, m.range.last + 1, SpanCategory.PRIORITY, "($p)")) {
                explicitPriority = p
            }
        }

        RX_EXPLICIT_PROJ.findAll(input).forEach { m ->
            if (isUnprotected(m.range)) {
                val proj = m.groupValues[1]
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.PROJECT, "+$proj")) {
                    explicitProjects.add(proj)
                }
            }
        }

        RX_EXPLICIT_CTX.findAll(input).forEach { m ->
            if (isUnprotected(m.range)) {
                val ctx = m.groupValues[1]
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.CONTEXT, "@$ctx")) {
                    explicitContexts.add(ctx)
                }
            }
        }

        RX_EXPLICIT_KV.findAll(input).forEach { m ->
            if (!isUnprotected(m.range)) return@forEach
            val key = m.groupValues[1]
            val keyLower = key.lowercase()
            val value = m.groupValues[2]
            val isProseOrUrl = keyLower in setOf(
                "http", "https", "mailto", "ftp", "file", "tel", "geo",
                "re", "fw", "fwd", "cc", "bcc", "vs", "eg", "ie", "nb", "ps", "tl"
            ) || value.startsWith("//")
            val isNonFileNote = keyLower == "note" &&
                '/' !in value &&
                !value.endsWith(".md", ignoreCase = true) &&
                !value.endsWith(".txt", ignoreCase = true)
            if (!isProseOrUrl && !isNonFileNote) {
                when (keyLower) {
                    "due" -> runCatching { LocalDate.parse(value.substringBefore('T')) }.getOrNull()?.let { parsedDate ->
                        val parsedInlineTime = if ('T' in value) {
                            runCatching { LocalTime.parse(value.substringAfter('T')) }.getOrNull()
                        } else null
                        val tokenLabel = if (parsedInlineTime != null) "due:$parsedDate duetime:$parsedInlineTime" else "due:$parsedDate"
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, tokenLabel)) {
                            explicitDueDate = parsedDate
                            if (parsedInlineTime != null && explicitDueTime == null) {
                                explicitDueTime = parsedInlineTime
                            }
                        }
                    }
                    "duetime" -> runCatching { LocalTime.parse(value) }.getOrNull()?.let {
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$it")) {
                            explicitDueTime = it
                        }
                    }
                    "t" -> runCatching { LocalDate.parse(value) }.getOrNull()?.let {
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "t:$it")) {
                            explicitThreshold = it
                        }
                    }
                    "rec" -> {
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:$value")) {
                            explicitRecurrence = value
                        }
                    }
                    "rem" -> {
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:$value")) {
                            explicitReminders.add(value)
                        }
                    }
                    else -> {
                        if (':' !in value) {
                            markRange(m.range.first, m.range.last + 1)
                            passthroughTags.add("${key}:${value}")
                        }
                    }
                }
            }
        }

        var inferredDueDate: LocalDate? = null
        var inferredDueTime: LocalTime? = null
        var inferredThreshold: LocalDate? = null
        var inferredDurationMinutes: Int? = null
        var inferredRecurrence: String? = null
        var suppressReminder = false
        var hasLeadingReminderIntent = false
        var leadingReminderKind = "n"
        var hasImmediateRelativeOffset = false
        var exactOffsetMillis: Long? = null
        val inferredReminders = mutableListOf<String>()
        val pendingAmbiguousRemAt = mutableListOf<Triple<Int, Int, String>>() // (hour12, min, kind)
        var overrideReminderKind: String? = null // e.g. "s" for silent, "ar" for repeating alarm

        // Track meridiem-less 12h clock times (e.g. "at 9", "by 5", "half past 2") so we can
        // resolve AM vs PM accurately AFTER dates and period words ("morning", "tonight") are parsed.
        var ambiguousHourMinute: Pair<Int, Int>? = null
        var periodHint: String? = null // "morning", "afternoon", "evening", "night"
        var pendingBareWeekday: DayOfWeek? = null

        // PASS 1b: Leading reminder command prefix ("remind me to ...", "remind me in 10m to ...", "remember to ...")
        val leadingMatch = RX_LEADING_REM.find(input) ?: RX_LEADING_REM_DEFERRED.find(input)
        leadingMatch?.let { m ->
            if (isUnprotected(m.range)) {
                val verb = m.groupValues[1].lowercase()
                leadingReminderKind = if (verb.startsWith("alarm")) "a" else "n"
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:0m/$leadingReminderKind")) {
                    hasLeadingReminderIntent = true
                }
            }
        }

        // =====================================================================
        // PASS 2: Explicit Reminder intents
        // =====================================================================
        RX_NO_REM.find(input)?.let { m ->
            if (isUnprotected(m.range) && addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:none")) {
                suppressReminder = true
            }
        }

        RX_SILENT_REM.find(input)?.let { m ->
            if (isUnprotected(m.range) && addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:/s")) {
                overrideReminderKind = "s"
                hasLeadingReminderIntent = true
                leadingReminderKind = "s"
            }
        }

        RX_REPEAT_ALARM.find(input)?.let { m ->
            if (isUnprotected(m.range) && addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:/a/svr")) {
                overrideReminderKind = "a/svr"
                hasLeadingReminderIntent = true
                leadingReminderKind = "a/svr"
            }
        }

        RX_WAKE_ALARM.find(input)?.let { m ->
            if (isUnprotected(m.range)) {
                val h = m.groupValues[1].toIntOrNull()
                val min = m.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: 0
                val mer = m.groupValues[3]
                if (h != null && h in 0..23 && min in 0..59) {
                    val alarmKind = overrideReminderKind ?: "a"
                    if (mer.isNotEmpty() || h == 0 || h >= 13) {
                        val parsedTime = parseClockTokens(m.groupValues[1], m.groupValues[2], mer)
                        if (parsedTime != null) {
                            val tStr = "%02d:%02d".format(parsedTime.hour, parsedTime.minute)
                            if (addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "duetime:$tStr rem:0m/$alarmKind")) {
                                if (inferredDueTime == null && ambiguousHourMinute == null) inferredDueTime = parsedTime
                                inferredReminders.add("0m/$alarmKind")
                                leadingReminderKind = alarmKind
                                hasLeadingReminderIntent = true
                            }
                        }
                    } else if (h in 1..12) {
                        val tStr = "%02d:%02d".format(h, min)
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "duetime:$tStr rem:0m/$alarmKind")) {
                            if (inferredDueTime == null && ambiguousHourMinute == null) ambiguousHourMinute = h to min
                            inferredReminders.add("0m/$alarmKind")
                            leadingReminderKind = alarmKind
                            hasLeadingReminderIntent = true
                        }
                    }
                }
            }
        }

        RX_REM_BEFORE.findAll(input).forEach { m ->
            if (isUnprotected(m.range)) {
                val kind = overrideReminderKind ?: if (m.groupValues[1].lowercase().startsWith("alarm")) "a" else "n"
                val amount = m.groupValues[2].toDoubleOrNull() ?: 15.0
                val unitChar = m.groupValues[3].lowercase()[0]
                val spec = if (amount % 1.0 == 0.0) {
                    "-${amount.toInt()}${unitChar}/$kind"
                } else {
                    val mins = when (unitChar) {
                        'h' -> (amount * 60).roundToLong()
                        'd' -> (amount * 1440).roundToLong()
                        'w' -> (amount * 10080).roundToLong()
                        else -> amount.roundToLong()
                    }
                    "-${mins}m/$kind"
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:$spec")) {
                    inferredReminders.add(spec)
                }
            }
        }

        RX_REM_DAY_BEFORE.findAll(input).forEach { m ->
            if (isUnprotected(m.range)) {
                val kind = overrideReminderKind ?: if (m.groupValues[1].lowercase().startsWith("alarm")) "a" else "n"
                val spec = "-1d/$kind"
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:$spec")) {
                    inferredReminders.add(spec)
                }
            }
        }

        RX_REM_AT.findAll(input).forEach { m ->
            if (isUnprotected(m.range)) {
                val kind = overrideReminderKind ?: if (m.groupValues[1].lowercase().startsWith("alarm")) "a" else "n"
                val hStr = m.groupValues[2]
                val minStr = m.groupValues[3]
                val mer = m.groupValues[4]
                val h = hStr.toIntOrNull()
                val min = minStr.ifEmpty { "0" }.toIntOrNull() ?: 0
                if (h != null && h in 0..23 && min in 0..59) {
                    val isExplicit24h = mer.isNotEmpty() || h == 0 || h >= 13 || (hStr.length == 2 && hStr.startsWith("0"))
                    if (isExplicit24h) {
                        val parsedTime = parseClockTokens(hStr, minStr, mer)
                        if (parsedTime != null) {
                            val timeStr = "%02d:%02d".format(parsedTime.hour, parsedTime.minute)
                            val spec = "$timeStr/$kind"
                            if (addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:$spec")) {
                                inferredReminders.add(spec)
                            }
                        }
                    } else if (h in 1..12) {
                        val provisional = "%02d:%02d/$kind".format(h, min)
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.REMINDER, "rem:$provisional")) {
                            pendingAmbiguousRemAt.add(Triple(h, min, kind))
                        }
                    }
                }
            }
        }

        // =====================================================================
        // PASS 3: Recurrence & Defer / Threshold (`t:`)
        // =====================================================================
        RX_REC_EOM.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range)) {
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:+eom")) {
                    inferredRecurrence = "+eom"
                    if (inferredDueDate == null) {
                        inferredDueDate = today.with(TemporalAdjusters.lastDayOfMonth())
                    }
                }
            }
        }

        RX_REC_ORDINAL_DOW.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range)) {
                val ordRaw = m.groupValues[1].ifEmpty { m.groupValues[3] }.lowercase()
                val dowRaw = m.groupValues[2].ifEmpty { m.groupValues[4] }.lowercase()
                val dow = WEEKDAY_MAP[dowRaw]
                val ordCode = normalizeOrdinalCode(ordRaw)
                val dowCode = dow?.let { WEEKDAY_SHORT_CODE[it] }
                if (dow != null && ordCode != null && dowCode != null) {
                    val recToken = "+$ordCode-$dowCode"
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:$recToken")) {
                        inferredRecurrence = recToken
                        if (inferredDueDate == null) {
                            inferredDueDate = resolveOrdinalWeekdayInMonth(today, ordCode, dow, nextMonthOnly = false)
                        }
                    }
                }
            }
        }

        RX_REC_MULTI_WEEKDAY.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range)) {
                val dows = RX_WEEKDAY_TOKEN.findAll(m.value)
                    .mapNotNull { WEEKDAY_MAP[it.groupValues[1].lowercase()] }
                    .distinct()
                    .toList()
                if (dows.size >= 2) {
                    val recToken = dows.mapNotNull { WEEKDAY_SHORT_CODE[it] }.joinToString(",")
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:$recToken")) {
                        inferredRecurrence = recToken
                        if (inferredDueDate == null) {
                            inferredDueDate = resolveNextOfWeekdays(today, dows.toSet())
                        }
                    }
                }
            }
        }

        RX_REC_EVERY_OTHER.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range)) {
                val strictPrefix = if (m.groupValues[1].isNotEmpty()) "+" else ""
                val target = m.groupValues[2].lowercase()
                val dow = WEEKDAY_MAP[target]
                val recToken = when {
                    dow != null -> "${strictPrefix}2w"
                    target == "day" -> "${strictPrefix}2d"
                    target == "week" -> "${strictPrefix}2w"
                    target == "month" -> "${strictPrefix}2m"
                    else -> "${strictPrefix}2y"
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:$recToken")) {
                    inferredRecurrence = recToken
                    if (dow != null && inferredDueDate == null) {
                        inferredDueDate = resolveBareWeekday(today, now.toLocalTime(), dow, inferredDueTime)
                        pendingBareWeekday = dow
                    }
                }
            }
        }

        RX_REC_SHORTHAND.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range)) {
                val strictPrefix = if (m.groupValues[1].isNotEmpty()) "+" else ""
                val kw = m.groupValues[2].lowercase()
                val recToken = when (kw) {
                    "biweekly", "bi-weekly", "fortnightly" -> "${strictPrefix}2w"
                    "quarterly" -> "${strictPrefix}3m"
                    else -> "${strictPrefix}1y"
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:$recToken")) {
                    inferredRecurrence = recToken
                }
            }
        }

        RX_REC_DOM_MONTHLY.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range)) {
                val dom = m.groupValues[1].toIntOrNull()
                if (dom != null && dom in 1..31 && addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:+1m")) {
                    inferredRecurrence = "+1m"
                    if (inferredDueDate == null) {
                        inferredDueDate = resolveDayOfMonth(today, dom)
                    }
                }
            }
        }

        RX_REC_WEEKDAYS.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range) && addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:1b")) {
                inferredRecurrence = "1b"
            }
        }

        RX_REC_PERIODIC.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range)) {
                val isStrictWord = m.groupValues[1].isNotEmpty()
                val count = m.groupValues[2].ifEmpty { "1" }.toInt()
                val unitWord = (m.groupValues[3].ifEmpty { m.groupValues[4] }.ifEmpty { m.value.removePrefix(m.groupValues[1]) }).lowercase().trim()
                val unit = when {
                    unitWord.startsWith("d") -> "d"
                    unitWord.startsWith("w") -> "w"
                    unitWord.startsWith("m") -> "m"
                    unitWord.startsWith("y") -> "y"
                    else -> "d"
                }
                val dom = m.groupValues[5].toIntOrNull()
                val strictPrefix = if (isStrictWord || dom != null) "+" else ""
                val recToken = "${strictPrefix}${count}${unit}"
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:$recToken")) {
                    inferredRecurrence = recToken
                    if (dom != null && dom in 1..31) {
                        inferredDueDate = resolveDayOfMonth(today, dom)
                    }
                }
            }
        }

        RX_REC_WEEKDAY.find(input)?.let { m ->
            if (inferredRecurrence == null && isUnprotected(m.range)) {
                val strictPrefix = if (m.groupValues[1].isNotEmpty()) "+" else ""
                val dow = WEEKDAY_MAP[m.groupValues[2].lowercase()]
                val recToken = "${strictPrefix}1w"
                if (dow != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.RECURRENCE, "rec:$recToken")) {
                    inferredRecurrence = recToken
                    inferredDueDate = resolveBareWeekday(today, now.toLocalTime(), dow, inferredDueTime)
                    pendingBareWeekday = dow
                }
            }
        }

        // Defer / Threshold date ("starting tomorrow", "hide until monday", "wait until May 5", "not before friday")
        RX_DEFER.find(input)?.let { m ->
            if (explicitThreshold == null && isUnprotected(m.range)) {
                val mod = m.groupValues[1].lowercase()
                val target = m.groupValues[2].lowercase().replace(RX_MULTI_WS, " ")
                val resolvedThreshold = when {
                    target == "today" -> today
                    target in setOf("tomorrow", "tmr", "tmrw", "tommorow", "tommorrow", "tomorow") -> today.plusDays(1)
                    target == "next week" -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                    target == "next month" -> today.plusMonths(1).withDayOfMonth(1)
                    RX_ISO_DATE_ONLY.matches(target) -> runCatching { LocalDate.parse(target) }.getOrNull()
                    target in WEEKDAY_MAP -> {
                        val dow = WEEKDAY_MAP[target]!!
                        if (mod == "next") resolveNextWeekday(today, dow, rules.nextWeekdayMode)
                        else resolveBareWeekday(today, now.toLocalTime(), dow, null)
                    }
                    else -> parseMonthDaySimple(target, today)
                }
                if (resolvedThreshold != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "t:$resolvedThreshold")) {
                    inferredThreshold = resolvedThreshold
                }
            }
        }

        // =====================================================================
        // PASS 4: Ranges & Durations ("2 to 3pm", "between 2 and 4pm", "14:00-15:30", "for 45 min")
        // =====================================================================
        RX_RANGE_MERIDIEM.findAll(input).forEach { m ->
            if (inferredDueTime == null && isUnprotected(m.range)) {
                val prefix = m.groupValues[1].lowercase().trim()
                val sep = m.groupValues[5].lowercase()
                if (sep == "and" && prefix != "between") return@forEach
                val endMeridiem = m.groupValues[8]
                val startMeridiem = m.groupValues[4].ifEmpty { endMeridiem }
                val startTime = parseClockTokens(m.groupValues[2], m.groupValues[3], startMeridiem)
                val endTime = parseClockTokens(m.groupValues[6], m.groupValues[7], endMeridiem)
                if (startTime != null && endTime != null) {
                    val diffMins = Duration.between(startTime, endTime).toMinutes().toInt()
                        .let { if (it <= 0) it + 12 * 60 else it }
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DURATION_RANGE, "duetime:$startTime dur:${diffMins}m")) {
                        inferredDueTime = startTime
                        inferredDurationMinutes = diffMins
                    }
                }
            }
        }

        // 24h or colon time ranges without am/pm ("14:00-15:30", "between 9:30 and 10:30")
        RX_RANGE_24H.findAll(input).forEach { m ->
            if (inferredDueTime == null && isUnprotected(m.range)) {
                val prefix = m.groupValues[1].lowercase().trim()
                val sep = m.groupValues[4].lowercase()
                if (sep == "and" && prefix != "between") return@forEach
                val startTime = parseClockTokens(m.groupValues[2], m.groupValues[3], "")
                val endTime = parseClockTokens(m.groupValues[5], m.groupValues[6], "")
                if (startTime != null && endTime != null) {
                    val diffMins = Duration.between(startTime, endTime).toMinutes().toInt()
                        .let { if (it <= 0) it + 12 * 60 else it }
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DURATION_RANGE, "duetime:$startTime dur:${diffMins}m")) {
                        inferredDueTime = startTime
                        inferredDurationMinutes = diffMins
                    }
                }
            }
        }

        RX_DURATION.find(input)?.let { m ->
            if (isUnprotected(m.range)) {
                val mins = if (m.groupValues[1].isEmpty()) {
                    30
                } else {
                    val qty = m.groupValues[1].toDoubleOrNull() ?: 1.0
                    val isHours = m.groupValues[2].lowercase().startsWith("h")
                    if (isHours) (qty * 60.0).roundToLong().toInt() else qty.roundToLong().toInt()
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DURATION_RANGE, "dur:${mins}m")) {
                    inferredDurationMinutes = mins
                }
            }
        }

        // =====================================================================
        // PASS 5: Granular Relative Offsets (digits, word-numbers & English idioms)
        // =====================================================================
        // 5a. Spoken offset idioms ("in a week and a half", "in half an hour", "in a quarter hour", "in a couple of hours", "in a few minutes")
        RX_SPOKEN_OFFSET.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val phrase = m.groupValues[1].lowercase().replace(RX_MULTI_WS, " ")
                val (targetDt, offsetMs, assignTime) = when {
                    phrase.startsWith("week") -> Triple(now.plusDays(10), null, false)
                    phrase.startsWith("half") -> Triple(now.plusMinutes(30), 30 * 60_000L, true)
                    phrase.startsWith("quarter") -> Triple(now.plusMinutes(15), 15 * 60_000L, true)
                    phrase.startsWith("couple") -> {
                        val u = m.groupValues[2].lowercase()
                        when {
                            u.startsWith("m") -> Triple(now.plusMinutes(2), 2 * 60_000L, true)
                            u.startsWith("h") -> Triple(now.plusHours(2), 2 * 3_600_000L, true)
                            u.startsWith("d") -> Triple(now.plusDays(2), null, false)
                            else -> Triple(now.plusWeeks(2), null, false)
                        }
                    }
                    else -> { // "few ..."
                        val u = m.groupValues[3].lowercase()
                        when {
                            u.startsWith("m") -> Triple(now.plusMinutes(15), 15 * 60_000L, true)
                            u.startsWith("h") -> Triple(now.plusHours(3), 3 * 3_600_000L, true)
                            else -> Triple(now.plusDays(3), null, false)
                        }
                    }
                }
                val dLocal = targetDt.toLocalDate()
                val tLocal = LocalTime.of(targetDt.hour, targetDt.minute)
                val label = if (assignTime) "due:$dLocal duetime:${"%02d:%02d".format(tLocal.hour, tLocal.minute)}" else "due:$dLocal"
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, label)) {
                    inferredDueDate = dLocal
                    if (assignTime) {
                        inferredDueTime = tLocal
                        hasImmediateRelativeOffset = true
                        exactOffsetMillis = offsetMs
                    }
                }
            }
        }

        // 5b. Compound "in 1h 30m" / "in 1 hr and 30 mins"
        RX_COMPOUND_OFFSET.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val hrs = m.groupValues[1].toLongOrNull() ?: 0L
                val mins = m.groupValues[2].toLongOrNull() ?: 0L
                val targetDt = now.plusHours(hrs).plusMinutes(mins)
                val tStr = "%02d:%02d".format(targetDt.hour, targetDt.minute)
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:${targetDt.toLocalDate()} duetime:$tStr")) {
                    inferredDueDate = targetDt.toLocalDate()
                    inferredDueTime = LocalTime.of(targetDt.hour, targetDt.minute)
                    hasImmediateRelativeOffset = true
                    exactOffsetMillis = (hrs * 3600L + mins * 60L) * 1000L
                }
            }
        }

        // 5c. "in <number or word-number> <unit>" ("in 1 min", "in two hours", "in 1.5 hrs", "in five days", "in 1 month")
        RX_UNIT_OFFSET.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val rawAmt = m.groupValues[1].lowercase()
                val amount = WORD_NUMBER_MAP[rawAmt] ?: rawAmt.toDoubleOrNull() ?: 1.0
                val unit = m.groupValues[2].lowercase()
                val isSubDayOrExact = unit.startsWith("s") ||
                    unit in setOf("m", "min", "mins", "minute", "minutes") ||
                    unit.startsWith("h") ||
                    (amount % 1.0 != 0.0)

                val targetDt: LocalDateTime = when {
                    unit.startsWith("s") -> now.plusSeconds(amount.roundToLong().coerceAtLeast(1L))
                    unit in setOf("m", "min", "mins", "minute", "minutes") -> now.plusMinutes(amount.roundToLong())
                    unit.startsWith("h") -> now.plusMinutes((amount * 60.0).roundToLong())
                    unit.startsWith("d") -> {
                        if (amount % 1.0 == 0.0) now.plusDays(amount.toLong())
                        else now.plusMinutes((amount * 1440.0).roundToLong())
                    }
                    unit.startsWith("fortnight") -> now.plusWeeks((amount * 2).roundToLong())
                    unit.startsWith("w") -> {
                        if (amount % 1.0 == 0.0) now.plusWeeks(amount.toLong())
                        else now.plusMinutes((amount * 10080.0).roundToLong())
                    }
                    unit.startsWith("mo") || unit.startsWith("month") -> {
                        val wholeMonths = amount.toLong()
                        val extraDays = ((amount - wholeMonths) * 30.0).roundToLong()
                        now.plusMonths(wholeMonths).plusDays(extraDays)
                    }
                    unit.startsWith("y") -> {
                        val wholeYears = amount.toLong()
                        val extraDays = ((amount - wholeYears) * 365.0).roundToLong()
                        now.plusYears(wholeYears).plusDays(extraDays)
                    }
                    else -> now.plusMinutes(amount.roundToLong())
                }

                val dLocal = targetDt.toLocalDate()
                val tLocal = LocalTime.of(targetDt.hour, targetDt.minute)
                // Only attach a clock time for sub-day/fractional offsets or explicit leading reminder intent
                val assignTime = isSubDayOrExact || hasLeadingReminderIntent
                val resolvedLabel = if (assignTime) "due:$dLocal duetime:${"%02d:%02d".format(tLocal.hour, tLocal.minute)}" else "due:$dLocal"

                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, resolvedLabel)) {
                    inferredDueDate = dLocal
                    if (assignTime) {
                        inferredDueTime = tLocal
                        if (isSubDayOrExact) {
                            hasImmediateRelativeOffset = true
                            exactOffsetMillis = when {
                                unit.startsWith("s") -> (amount * 1000.0).roundToLong().coerceAtLeast(1000L)
                                unit in setOf("m", "min", "mins", "minute", "minutes") -> (amount * 60_000.0).roundToLong()
                                unit.startsWith("h") -> (amount * 3_600_000.0).roundToLong()
                                unit.startsWith("d") -> (amount * 86_400_000.0).roundToLong()
                                unit.startsWith("w") -> (amount * 604_800_000.0).roundToLong()
                                else -> null
                            }
                        }
                    }
                }
            }
        }

        // 5d. "a week from now" / "2 days from today"
        RX_FROM_NOW.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val amt = (WORD_NUMBER_MAP[m.groupValues[1].lowercase()] ?: m.groupValues[1].toDoubleOrNull() ?: 1.0).toLong()
                val d = when (m.groupValues[2].lowercase()) {
                    "day" -> today.plusDays(amt)
                    "week" -> today.plusWeeks(amt)
                    else -> today.plusMonths(amt)
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$d")) {
                    inferredDueDate = d
                }
            }
        }

        // 5e. "2 weeks from Friday" / "3 days from Monday"
        RX_OFFSET_FROM_WEEKDAY.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val amt = (WORD_NUMBER_MAP[m.groupValues[1].lowercase()] ?: m.groupValues[1].toDoubleOrNull() ?: 1.0).toLong()
                val unit = m.groupValues[2].lowercase()
                val mod = m.groupValues[3].lowercase()
                val dow = WEEKDAY_MAP[m.groupValues[4].lowercase()]
                if (dow != null) {
                    val anchor = if (mod == "next") {
                        resolveNextWeekday(today, dow, rules.nextWeekdayMode)
                    } else {
                        today.with(TemporalAdjusters.nextOrSame(dow))
                    }
                    val d = if (unit == "week") anchor.plusWeeks(amt) else anchor.plusDays(amt)
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$d")) {
                        inferredDueDate = d
                    }
                }
            }
        }

        // =====================================================================
        // PASS 6: Natural & Shorthand Clock Times (far beyond "at 9:30 am")
        // =====================================================================
        // 6a. Spoken English clock idioms ("half past 9", "quarter past 3", "quarter to 8", "9 o'clock")
        RX_HALF_PAST.find(input)?.let { m ->
            if (inferredDueTime == null && ambiguousHourMinute == null && isUnprotected(m.range)) {
                val h = m.groupValues[1].toIntOrNull()
                val mer = m.groupValues[2]
                if (h != null && h in 1..23) {
                    if (mer.isNotEmpty() || h > 12) {
                        val tm = parseClockTokens(h.toString(), "30", mer)
                        if (tm != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                            inferredDueTime = tm
                        }
                    } else if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:${"%02d:30".format(h)}")) {
                        ambiguousHourMinute = h to 30
                    }
                }
            }
        }

        RX_QUARTER.find(input)?.let { m ->
            if (inferredDueTime == null && ambiguousHourMinute == null && isUnprotected(m.range)) {
                val dir = m.groupValues[1].lowercase()
                val rawH = m.groupValues[2].toIntOrNull()
                val mer = m.groupValues[3]
                if (rawH != null && rawH in 1..23) {
                    val (h, min) = if (dir == "past") {
                        rawH to 15
                    } else {
                        val prev = if (rawH == 1) 12 else rawH - 1
                        prev to 45
                    }
                    // Fix meridiem flip across 12: "quarter to 12pm" is 11:45 AM; "quarter to 12am" is 11:45 PM
                    val cleanMer = mer.lowercase().replace(".", "")
                    val adjustedMer = if (dir != "past" && rawH == 12 && cleanMer.isNotEmpty()) {
                        when (cleanMer) {
                            "pm", "p" -> "am"
                            "am", "a" -> "pm"
                            else -> mer
                        }
                    } else {
                        mer
                    }
                    if (adjustedMer.isNotEmpty() || rawH > 12) {
                        val tm = parseClockTokens(h.toString(), min.toString(), adjustedMer)
                        if (tm != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                            inferredDueTime = tm
                        }
                    } else if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:${"%02d:%02d".format(h, min)}")) {
                        ambiguousHourMinute = h to min
                    }
                }
            }
        }

        RX_OCLOCK.find(input)?.let { m ->
            if (inferredDueTime == null && ambiguousHourMinute == null && isUnprotected(m.range)) {
                val h = m.groupValues[1].toIntOrNull()
                if (h != null && h in 1..12) {
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:${"%02d:00".format(h)}")) {
                        ambiguousHourMinute = h to 0
                    }
                }
            }
        }

        // 6b. Noon / Midday / Midnight
        RX_NOON_MIDNIGHT.find(input)?.let { m ->
            if (inferredDueTime == null && ambiguousHourMinute == null && isUnprotected(m.range)) {
                val w = m.groupValues[1].lowercase()
                val tm = if (w == "midnight") LocalTime.of(0, 0) else LocalTime.of(12, 0)
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                    inferredDueTime = tm
                }
            }
        }

        // 6c. Explicit AM/PM & compact times: "9:30am", "9.30 pm", "9:30 a.m.", "930am", "5p", "9a", "by 2pm"
        RX_EXPLICIT_AMPM.findAll(input).forEach { m ->
            if (inferredDueTime == null && ambiguousHourMinute == null && isUnprotected(m.range)) {
                val tm = when {
                    m.groupValues[1].isNotEmpty() -> parseClockTokens(m.groupValues[1], m.groupValues[2], m.groupValues[3])
                    m.groupValues[4].isNotEmpty() -> parseClockTokens(m.groupValues[4], m.groupValues[5], m.groupValues[6])
                    else -> parseClockTokens(m.groupValues[7], m.groupValues[8], m.groupValues[9])
                }
                if (tm != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                    inferredDueTime = tm
                }
            }
        }

        // 6d. Military / 4-digit 24h times ("1430h", "0930hrs", "at 1430", "by 1730" excluding 1900..2099 years)
        RX_MILITARY_TIME.find(input)?.let { m ->
            if (inferredDueTime == null && ambiguousHourMinute == null && isUnprotected(m.range)) {
                val (hStr, mStr, hadUnit) = if (m.groupValues[1].isNotEmpty()) {
                    Triple(m.groupValues[1], m.groupValues[2], true)
                } else {
                    Triple(m.groupValues[3], m.groupValues[4], false)
                }
                val fullNum = (hStr + mStr).toIntOrNull() ?: 0
                val looksLikeYear = !hadUnit && fullNum in 1900..2099
                if (!looksLikeYear) {
                    val tm = parseClockTokens(hStr, mStr, "")
                    if (tm != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                        inferredDueTime = tm
                    }
                }
            }
        }

        // 6e. Colon or dotted times without am/pm ("14:30", "09:00", "9:30", "2:15", "at 9.30", "by 5.15")
        RX_COLON_DOT_TIME.findAll(input).forEach { m ->
            if (inferredDueTime == null && ambiguousHourMinute == null && isUnprotected(m.range)) {
                val (hStr, mStr) = if (m.groupValues[1].isNotEmpty()) {
                    m.groupValues[1] to m.groupValues[2]
                } else {
                    m.groupValues[3] to m.groupValues[4]
                }
                val h = hStr.toIntOrNull()
                val min = mStr.toIntOrNull()
                if (h != null && min != null && h in 0..23 && min in 0..59) {
                    val isExplicit24h = h == 0 || h >= 13 || (hStr.length == 2 && hStr.startsWith("0"))
                    if (isExplicit24h) {
                        val tm = LocalTime.of(h, min)
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                            inferredDueTime = tm
                        }
                    } else if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:${"%02d:%02d".format(h, min)}")) {
                        ambiguousHourMinute = h to min
                    }
                }
            }
        }

        // 6f. Bare clock hours with time preposition ("do this at 9", "submit by 5", "meeting around 3", "gym at 6 30")
        RX_BARE_PREP_HOUR.findAll(input).forEach { m ->
            if (inferredDueTime == null && ambiguousHourMinute == null && isUnprotected(m.range)) {
                val h = m.groupValues[1].toIntOrNull()
                val min = m.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: 0
                if (h != null && h in 1..23 && min in 0..59) {
                    if (h >= 13) {
                        val tm = LocalTime.of(h, min)
                        if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                            inferredDueTime = tm
                        }
                    } else if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:${"%02d:%02d".format(h, min)}")) {
                        ambiguousHourMinute = h to min
                    }
                }
            }
        }

        // 6g. Workday & everyday named periods ("eod", "cob", "tonight", "2nite", "after lunch", "before lunch", "after work", "before bed")
        RX_EOD.find(input)?.let { m ->
            if (isUnprotected(m.range)) {
                val tm = rules.eodTime
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                    if (inferredDueTime == null && ambiguousHourMinute == null) inferredDueTime = tm
                    if (inferredDueDate == null) {
                        inferredDueDate = if (now.toLocalTime().isBefore(tm)) today else today.plusDays(1)
                    }
                }
            }
        }

        RX_NAMED_PERIOD.find(input)?.let { m ->
            if (isUnprotected(m.range)) {
                val phrase = m.groupValues[1].lowercase().replace(RX_MULTI_WS, "_")
                val (tm, hint) = when (phrase) {
                    "tonight", "tonite", "2nite" -> rules.tonightTime to "night"
                    "early_morning" -> LocalTime.of(7, 30) to "morning"
                    "late_afternoon" -> LocalTime.of(16, 30) to "afternoon"
                    "late_evening" -> LocalTime.of(21, 0) to "evening"
                    "at_dusk" -> LocalTime.of(18, 30) to "evening"
                    "after_lunch" -> rules.afterLunchTime to "afternoon"
                    "before_lunch" -> LocalTime.of(11, 30) to "morning"
                    "at_lunch", "lunchtime" -> LocalTime.of(12, 30) to "afternoon"
                    "after_work" -> LocalTime.of(18, 0) to "evening"
                    else -> LocalTime.of(22, 0) to "night"
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$tm")) {
                    periodHint = hint
                    if (inferredDueTime == null && ambiguousHourMinute == null) inferredDueTime = tm
                    if (inferredDueDate == null) {
                        inferredDueDate = if (now.toLocalTime().isBefore(tm)) today else today.plusDays(1)
                    }
                }
            }
        }

        // =====================================================================
        // PASS 7: Calendar & Relative Dates (abbreviations, milestones, numeric, weekdays)
        // =====================================================================
        // 7.0. Rescheduling phrases ("move meeting from Monday to Thursday") -> keep "from Monday" in title, use Thursday as due date
        RX_RESCHEDULE_DATE.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val fromGroup = m.groups[1]
                val toGroup = m.groups[2]
                val mod = m.groupValues[3].lowercase()
                val targetTok = m.groupValues[4].lowercase()
                val period = m.groupValues[5].lowercase()
                val targetDate = when {
                    targetTok == "today" -> today
                    targetTok in setOf("tomorrow", "tmr", "tmrw", "tommorow", "tomorow") -> today.plusDays(1)
                    targetTok in WEEKDAY_MAP -> {
                        val dow = WEEKDAY_MAP[targetTok]!!
                        if (mod == "next") resolveNextWeekday(today, dow, rules.nextWeekdayMode)
                        else {
                            pendingBareWeekday = dow
                            resolveBareWeekday(today, now.toLocalTime(), dow, inferredDueTime ?: explicitDueTime)
                        }
                    }
                    else -> null
                }
                if (fromGroup != null && toGroup != null && targetDate != null) {
                    for (i in fromGroup.range) protectedMask[i] = true
                    if (addSpan(toGroup.range.first, toGroup.range.last + 1, SpanCategory.DATE_TIME, "due:$targetDate")) {
                        inferredDueDate = targetDate
                        if (period.isNotEmpty()) {
                            periodHint = period
                            if (inferredDueTime == null && ambiguousHourMinute == null) {
                                inferredDueTime = periodToDefaultTime(period, rules)
                            }
                        }
                    }
                }
            }
        }

        // 7a. "day after tomorrow" / "overmorrow"
        RX_OVERMORROW.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val baseD = today.plusDays(2)
                val period = m.groupValues[2].lowercase()
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$baseD")) {
                    inferredDueDate = baseD
                    if (period.isNotEmpty()) {
                        periodHint = period
                        if (inferredDueTime == null && ambiguousHourMinute == null) {
                            inferredDueTime = periodToDefaultTime(period, rules)
                        }
                    }
                }
            }
        }

        // 7b. "today" / "tdy" / "2day" / "tomorrow" / "tmr" / "tmrw" / typos (+ optional period)
        RX_TODAY_TMRW.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val tok = m.groupValues[1].lowercase()
                val isTomorrow = tok !in setOf("today", "tdy", "2day")
                val baseD = if (isTomorrow) today.plusDays(1) else today
                val period = m.groupValues[2].lowercase()
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$baseD")) {
                    inferredDueDate = baseD
                    if (period.isNotEmpty()) {
                        periodHint = period
                        if (inferredDueTime == null && ambiguousHourMinute == null) {
                            inferredDueTime = periodToDefaultTime(period, rules)
                        }
                    }
                }
            }
        }

        // 7c. "this morning / this afternoon / this evening / later today"
        RX_THIS_PERIOD.find(input)?.let { m ->
            if (isUnprotected(m.range)) {
                val period = m.groupValues[2].lowercase()
                val fallbackTime = when {
                    period.isNotEmpty() -> periodToDefaultTime(period, rules)
                    else -> now.plusHours(2).toLocalTime().withSecond(0).withNano(0)
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$today")) {
                    if (inferredDueDate == null) inferredDueDate = today
                    if (period.isNotEmpty()) periodHint = period
                    if (inferredDueTime == null && ambiguousHourMinute == null && fallbackTime != null) {
                        inferredDueTime = fallbackTime
                    }
                }
            }
        }

        // 7c2. Ordinal weekday of this/next month ("first Monday of next month", "last Friday of this month")
        RX_ORDINAL_DOW_MONTH.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val ordCode = normalizeOrdinalCode(m.groupValues[1].lowercase())
                val dow = WEEKDAY_MAP[m.groupValues[2].lowercase()]
                val whichMonth = m.groupValues[3].lowercase()
                if (ordCode != null && dow != null) {
                    val d = resolveOrdinalWeekdayInMonth(today, ordCode, dow, nextMonthOnly = (whichMonth == "next"))
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$d")) {
                        inferredDueDate = d
                    }
                }
            }
        }

        // 7c3. Explicit "next week Tuesday" / "Tuesday next week"
        RX_NEXT_WEEK_DOW.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val dowStr = m.groupValues[1].ifEmpty { m.groupValues[2] }.lowercase()
                val period = m.groupValues[3].lowercase()
                val dow = WEEKDAY_MAP[dowStr]
                if (dow != null) {
                    val d = resolveNextWeekWeekday(today, dow)
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$d")) {
                        inferredDueDate = d
                        if (period.isNotEmpty()) {
                            periodHint = period
                            if (inferredDueTime == null && ambiguousHourMinute == null) {
                                inferredDueTime = periodToDefaultTime(period, rules)
                            }
                        }
                    }
                }
            }
        }

        // 7d. Milestones: eow, eom, last day of month, eoq, this/next weekend, next week, next month
        RX_MILESTONES.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val phrase = m.groupValues[1].lowercase().replace(RX_MULTI_WS, " ")
                val (d, defaultTm) = when {
                    phrase == "eow" || phrase.endsWith("of week") || phrase.endsWith("of the week") -> {
                        val fri = if (today.dayOfWeek == DayOfWeek.FRIDAY) today else today.with(TemporalAdjusters.next(DayOfWeek.FRIDAY))
                        fri to rules.eodTime
                    }
                    phrase == "eom" || phrase.contains("of month") || phrase.contains("of the month") || phrase.contains("of this month") ->
                        today.with(TemporalAdjusters.lastDayOfMonth()) to null
                    phrase == "eoq" || phrase.contains("quarter") -> {
                        val quarterEndMonth = ((today.monthValue - 1) / 3 + 1) * 3
                        LocalDate.of(today.year, quarterEndMonth, 1).with(TemporalAdjusters.lastDayOfMonth()) to null
                    }
                    phrase == "next weekend" ->
                        today.with(TemporalAdjusters.next(DayOfWeek.SATURDAY)).plusWeeks(1) to null
                    phrase == "this weekend" -> {
                        val sat = if (today.dayOfWeek == DayOfWeek.SATURDAY || today.dayOfWeek == DayOfWeek.SUNDAY) today
                        else today.with(TemporalAdjusters.next(DayOfWeek.SATURDAY))
                        sat to null
                    }
                    phrase == "next month" -> today.plusMonths(1).withDayOfMonth(1) to null
                    else -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)) to null
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$d")) {
                    inferredDueDate = d
                    if (inferredDueTime == null && ambiguousHourMinute == null && defaultTm != null) {
                        inferredDueTime = defaultTm
                    }
                }
            }
        }

        // 7e. Bare ISO date ("2026-11-25")
        RX_BARE_ISO_DATE.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val d = runCatching {
                    LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
                }.getOrNull()
                if (d != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$d")) {
                    inferredDueDate = d
                }
            }
        }

        // 7f. Slash numeric dates ("25/11", "11/25", "11/25/2026", "25/11/26")
        // Guards bare fractions ("1/2") and common ratios/ratings ("24/7", "16/9", "10/10") and respects `date_order`.
        val preferDmy = resolveIsDmy(rules.dateOrder)
        RX_SLASH_DATE.findAll(input).forEach { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val prep = m.groupValues[1]
                val a = m.groupValues[2].toIntOrNull()
                val b = m.groupValues[3].toIntOrNull()
                val rawYear = m.groupValues[4].toIntOrNull()
                val explicitYear = when {
                    rawYear == null -> null
                    rawYear < 100 -> 2000 + rawYear
                    else -> rawYear
                }
                val hasLeadingZero = m.groupValues[2].startsWith("0") || m.groupValues[3].startsWith("0")
                val isBareNonDate = !hasLeadingZero && explicitYear == null && prep.isEmpty() && a != null && b != null &&
                    ((a to b) in COMMON_FRACTIONS || (a to b) in NON_DATE_RATIOS)
                if (!isBareNonDate && a != null && b != null && a in 1..31 && b in 1..31) {
                    val (monthNum, dayNum) = when {
                        a > 12 && b in 1..12 -> b to a // Unambiguous DD/MM (e.g. 25/11)
                        b > 12 && a in 1..12 -> a to b // Unambiguous MM/DD (e.g. 11/25)
                        a in 1..12 && b in 1..12 -> if (preferDmy) (b to a) else (a to b)
                        else -> null to null
                    }
                    if (monthNum != null && dayNum != null) {
                        val yr = explicitYear ?: today.year
                        var candidate = runCatching { LocalDate.of(yr, monthNum, dayNum) }.getOrNull()
                        if (explicitYear == null && candidate != null && candidate.isBefore(today)) {
                            candidate = runCatching { LocalDate.of(today.year + 1, monthNum, dayNum) }.getOrNull()
                        }
                        if (candidate != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$candidate")) {
                            inferredDueDate = candidate
                        }
                    }
                }
            }
        }

        // 7g. Ordinal day ("the 15th", "by the 1st")
        RX_ORDINAL_DAY.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val dom = m.groupValues[1].toIntOrNull()
                if (dom != null && dom in 1..31) {
                    val d = resolveDayOfMonth(today, dom)
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$d")) {
                        inferredDueDate = d
                    }
                }
            }
        }

        // 7h. Named month + day or day + month ("Nov 15", "15 Nov", "25-Nov", "Nov 15, 2026") + optional period
        RX_MONTH_DAY.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val mName = m.groupValues[1].ifEmpty { m.groupValues[4] }.lowercase()
                val dNum = (m.groupValues[2].ifEmpty { m.groupValues[3] }).toIntOrNull()
                val explicitYr = m.groupValues[5].toIntOrNull()
                val period = m.groupValues[6].lowercase()
                val monthNum = MONTH_MAP[mName]
                if (monthNum != null && dNum != null && dNum in 1..31) {
                    val yr = explicitYr ?: today.year
                    var candidate = runCatching { LocalDate.of(yr, monthNum, dNum) }.getOrNull()
                    if (explicitYr == null && candidate != null && candidate.isBefore(today)) {
                        candidate = runCatching { LocalDate.of(today.year + 1, monthNum, dNum) }.getOrNull()
                    }
                    if (candidate != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$candidate")) {
                        inferredDueDate = candidate
                        if (period.isNotEmpty()) {
                            periodHint = period
                            if (inferredDueTime == null && ambiguousHourMinute == null) {
                                inferredDueTime = periodToDefaultTime(period, rules)
                            }
                        }
                    }
                }
            }
        }

        // 7i. Weekday ("Tuesday", "next Tuesday", "this coming Friday", "by Friday", "Fri morning", "this Thu evening")
        RX_WEEKDAY.find(input)?.let { m ->
            if (inferredDueDate == null && isUnprotected(m.range)) {
                val mod = m.groupValues[1].lowercase().replace(RX_MULTI_WS, " ")
                val dow = WEEKDAY_MAP[m.groupValues[2].lowercase()]
                val period = m.groupValues[3].lowercase()
                if (dow != null) {
                    val d = if (mod == "next") {
                        resolveNextWeekday(today, dow, rules.nextWeekdayMode)
                    } else {
                        pendingBareWeekday = dow
                        resolveBareWeekday(today, now.toLocalTime(), dow, inferredDueTime ?: explicitDueTime)
                    }
                    if (addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "due:$d")) {
                        inferredDueDate = d
                        if (period.isNotEmpty()) {
                            periodHint = period
                            if (inferredDueTime == null && ambiguousHourMinute == null) {
                                inferredDueTime = periodToDefaultTime(period, rules)
                            }
                        }
                    }
                }
            }
        }

        // 7j. Standalone period ("in the morning", "in the evening", "morning", "afternoon", "evening")
        RX_STANDALONE_PERIOD.find(input)?.let { m ->
            if (periodHint == null && isUnprotected(m.range)) {
                val period = m.groupValues[1].lowercase()
                val defaultTm = periodToDefaultTime(period, rules)
                if (defaultTm != null && addSpan(m.range.first, m.range.last + 1, SpanCategory.DATE_TIME, "duetime:$defaultTm")) {
                    periodHint = period
                    if (inferredDueTime == null && ambiguousHourMinute == null) {
                        inferredDueTime = defaultTm
                    }
                }
            }
        }

        // =====================================================================
        // PASS 7k: Finalize Smart AM/PM Resolution & Date Rollover
        // =====================================================================
        if (inferredDueTime == null && ambiguousHourMinute != null) {
            val (ambH, ambM) = ambiguousHourMinute!!
            inferredDueTime = resolveSmartAmPm(
                hour12 = ambH,
                minute = ambM,
                periodHint = periodHint,
                targetDate = explicitDueDate ?: inferredDueDate,
                today = today,
                currentTime = now.toLocalTime()
            )
            // Re-check bare weekday if time was finalized after weekday resolution
            if (pendingBareWeekday != null && explicitDueDate == null) {
                inferredDueDate = resolveBareWeekday(today, now.toLocalTime(), pendingBareWeekday!!, inferredDueTime)
            }
        }

        // Finalize meridiem-less "remind at 5" / "alarm at 7" via resolveSmartAmPm
        if (pendingAmbiguousRemAt.isNotEmpty()) {
            for ((remH, remM, remKind) in pendingAmbiguousRemAt) {
                val resolvedRemTime = resolveSmartAmPm(
                    hour12 = remH,
                    minute = remM,
                    periodHint = periodHint,
                    targetDate = explicitDueDate ?: inferredDueDate,
                    today = today,
                    currentTime = now.toLocalTime()
                )
                inferredReminders.add("%02d:%02d/$remKind".format(resolvedRemTime.hour, resolvedRemTime.minute))
            }
        }

        if (inferredDueDate == null && explicitDueDate == null && (inferredDueTime != null || explicitDueTime != null)) {
            val targetTime = explicitDueTime ?: inferredDueTime!!
            inferredDueDate = if (targetTime.isAfter(now.toLocalTime())) today else today.plusDays(1)
        }

        // =====================================================================
        // PASS 8: Priority keywords
        // =====================================================================
        var inferredPriority: Char? = null
        RX_PRIORITY_KW.find(input)?.let { m ->
            if (explicitPriority == null && isUnprotected(m.range)) {
                val tok = m.groupValues[1].lowercase().replace(RX_MULTI_WS, " ")
                val p = when (tok) {
                    "p3", "low priority" -> 'C'
                    "!", "p2", "important", "medium priority" -> 'B'
                    else -> 'A'
                }
                if (addSpan(m.range.first, m.range.last + 1, SpanCategory.PRIORITY, "($p)")) {
                    inferredPriority = p
                }
            }
        }

        // =====================================================================
        // PASS 9 & 10: Scored 6-Signal Context (@) & Project (+) Inference
        // =====================================================================
        val tagResult = TagSuggestionEngine.inferTags(
            input = input,
            rules = rules,
            explicitProjects = explicitProjects,
            explicitContexts = explicitContexts,
            consumedMask = consumedMask,
            protectedMask = protectedMask,
            addSpan = ::addSpan
        )

        // Build clean stripped title (collapsing mid-sentence orphaned commas/dashes & dangling prepositions)
        val rawTitleChars = StringBuilder()
        for (i in input.indices) {
            if (!consumedMask[i]) rawTitleChars.append(input[i])
        }
        val strippedTitle = rawTitleChars.toString()
            .replace(RX_MULTI_WS, " ")
            .replace(RX_SPACE_BEFORE_PUNCT, "$1")
            .replace(RX_DUP_PUNCT, "$1")
            .replace(RX_EDGE_PUNCT, "")
            .replace(RX_LEADING_CONJ, "")
            .replace(RX_TRAILING_PREP, "")
            .replace(RX_EDGE_PUNCT, "")
            .trim()
            .ifEmpty { input.trim() }

        val finalPriority = explicitPriority ?: inferredPriority
        val finalDueDate = explicitDueDate ?: inferredDueDate
        val finalDueTime = explicitDueTime ?: inferredDueTime
        val finalThreshold = explicitThreshold ?: inferredThreshold
        val finalRecurrence = explicitRecurrence ?: inferredRecurrence
        val finalProjects = (explicitProjects + tagResult.inferredProjects).distinct()
        val finalContexts = (explicitContexts + tagResult.inferredContexts).distinct()

        val effectiveRemKind = overrideReminderKind ?: leadingReminderKind
        val finalReminders = when {
            suppressReminder -> emptyList()
            explicitReminders.isNotEmpty() || inferredReminders.isNotEmpty() -> {
                val combined = (explicitReminders + inferredReminders).distinct()
                if (overrideReminderKind != null && explicitReminders.isEmpty()) {
                    combined.map { spec ->
                        val base = spec.substringBefore("/")
                        "$base/$overrideReminderKind"
                    }.distinct()
                } else {
                    combined
                }
            }
            hasImmediateRelativeOffset || hasLeadingReminderIntent -> listOf("0m/$effectiveRemKind")
            finalDueDate != null && finalDueTime != null -> listOf(rules.timedReminderDefault)
            finalDueDate != null -> listOf(rules.dateOnlyReminderDefault)
            else -> emptyList()
        }

        val lineParts = mutableListOf<String>()
        if (finalPriority != null) lineParts.add("($finalPriority)")
        lineParts.add(today.toString())
        lineParts.add(strippedTitle)
        finalProjects.forEach { lineParts.add("+$it") }
        finalContexts.forEach { lineParts.add("@$it") }
        if (finalDueDate != null) lineParts.add("due:$finalDueDate")
        if (finalDueTime != null) lineParts.add("duetime:${"%02d:%02d".format(finalDueTime.hour, finalDueTime.minute)}")
        if (finalThreshold != null) lineParts.add("t:$finalThreshold")
        if (inferredDurationMinutes != null) lineParts.add("dur:${inferredDurationMinutes}m")
        if (finalRecurrence != null) lineParts.add("rec:$finalRecurrence")
        finalReminders.forEach { lineParts.add("rem:$it") }
        passthroughTags.forEach { lineParts.add(it) }

        return SmartAddParseResult(
            rawInput = input,
            isNoteCapture = false,
            strippedTitle = strippedTitle,
            priority = finalPriority,
            creationDate = today,
            dueDate = finalDueDate,
            dueTime = finalDueTime,
            exactOffsetMillis = exactOffsetMillis,
            thresholdDate = finalThreshold,
            durationMinutes = inferredDurationMinutes,
            recurrence = finalRecurrence,
            projects = finalProjects,
            contexts = finalContexts,
            reminders = finalReminders,
            suppressReminder = suppressReminder,
            passthroughTags = passthroughTags,
            recognizedSpans = spans.sortedBy { it.startIndex },
            suggestedTags = tagResult.suggestedTags,
            formattedTodoLine = lineParts.joinToString(" ")
        )
    }

    private fun periodToDefaultTime(period: String, rules: TickRulesConfig): LocalTime? = when (period) {
        "morning" -> rules.morningTime
        "afternoon" -> rules.afternoonTime
        "evening" -> rules.eveningTime
        "night" -> rules.tonightTime
        else -> null
    }

    private fun parseClockTokens(hourStr: String, minStr: String?, meridiemStr: String?): LocalTime? {
        var h = hourStr.toIntOrNull() ?: return null
        val m = minStr?.ifEmpty { "0" }?.toIntOrNull() ?: 0
        val mer = meridiemStr?.lowercase()?.replace(".", "") ?: ""
        if (m !in 0..59) return null
        val isPm = mer == "pm" || mer == "p"
        val isAm = mer == "am" || mer == "a"
        if (isPm && h in 1..11) h += 12
        if (isAm && h == 12) h = 0
        if (h !in 0..23) return null
        return LocalTime.of(h, m)
    }

    /**
     * Human-centric AM/PM disambiguation for meridiem-less times ("at 9", "by 5", "half past 2", "call bob 8:30"):
     * 1. Explicit period hint (`morning` -> AM, `afternoon`/`evening`/`night` -> PM) always wins.
     * 2. Future date specified (`tomorrow by 5`, `friday at 9`): `1..6` -> PM (`13..18`), `7..12` -> `07..12`.
     * 3. Same-day / no date specified:
     *    - `12` -> `12:00`
     *    - `1..6` -> PM (`13..18`)
     *    - `7..11`: AM if still ahead today; else PM if still ahead today and `<= 22:59`; else AM (rolls to tomorrow).
     */
    internal fun resolveSmartAmPm(
        hour12: Int,
        minute: Int,
        periodHint: String?,
        targetDate: LocalDate?,
        today: LocalDate,
        currentTime: LocalTime
    ): LocalTime {
        val h = hour12.coerceIn(1, 12)
        val m = minute.coerceIn(0, 59)

        when (periodHint) {
            "morning" -> return LocalTime.of(if (h == 12) 0 else h, m)
            "afternoon", "evening", "night" -> return LocalTime.of(if (h == 12) 12 else h + 12, m)
        }

        if (h == 12) return LocalTime.of(12, m)

        val isFutureDate = targetDate != null && targetDate.isAfter(today)
        if (isFutureDate) {
            return if (h in 1..6) LocalTime.of(h + 12, m) else LocalTime.of(h, m)
        }

        if (h in 1..6) {
            return LocalTime.of(h + 12, m)
        }

        // h in 7..11 for today / unspecified date
        val amCandidate = LocalTime.of(h, m)
        val pmCandidate = LocalTime.of(h + 12, m)
        return when {
            amCandidate.isAfter(currentTime) -> amCandidate
            h <= 10 && pmCandidate.isAfter(currentTime) -> pmCandidate
            else -> amCandidate
        }
    }

    private fun resolveBareWeekday(
        today: LocalDate,
        currentTime: LocalTime,
        targetDow: DayOfWeek,
        targetTime: LocalTime?
    ): LocalDate {
        if (today.dayOfWeek == targetDow) {
            return if (targetTime != null && targetTime.isAfter(currentTime)) {
                today
            } else {
                today.plusWeeks(1)
            }
        }
        return today.with(TemporalAdjusters.next(targetDow))
    }

    private fun resolveDayOfMonth(today: LocalDate, dom: Int): LocalDate {
        val maxThisMonth = today.lengthOfMonth()
        val clampedThis = dom.coerceAtMost(maxThisMonth)
        val thisMonthDate = today.withDayOfMonth(clampedThis)
        return if (!thisMonthDate.isBefore(today)) {
            thisMonthDate
        } else {
            val nextMonth = today.plusMonths(1)
            nextMonth.withDayOfMonth(dom.coerceAtMost(nextMonth.lengthOfMonth()))
        }
    }

    private fun resolveIsDmy(dateOrder: String): Boolean = when (dateOrder.lowercase().trim()) {
        "dmy" -> true
        "mdy" -> false
        else -> Locale.getDefault().country.uppercase() !in MDY_COUNTRIES
    }

    private fun resolveNextWeekday(today: LocalDate, dow: DayOfWeek, mode: String): LocalDate {
        return if (mode.equals("next_week", ignoreCase = true)) {
            resolveNextWeekWeekday(today, dow)
        } else {
            today.with(TemporalAdjusters.next(dow))
        }
    }

    private fun resolveNextWeekWeekday(today: LocalDate, dow: DayOfWeek): LocalDate {
        val nextMonday = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return nextMonday.with(TemporalAdjusters.nextOrSame(dow))
    }

    private fun normalizeOrdinalCode(raw: String): String? = when (raw.lowercase()) {
        "1st", "first" -> "1st"
        "2nd", "second" -> "2nd"
        "3rd", "third" -> "3rd"
        "4th", "fourth" -> "4th"
        "last" -> "last"
        else -> null
    }

    private fun resolveOrdinalWeekdayInMonth(
        today: LocalDate,
        ordCode: String,
        dow: DayOfWeek,
        nextMonthOnly: Boolean
    ): LocalDate {
        val adjuster = when (ordCode) {
            "1st" -> TemporalAdjusters.dayOfWeekInMonth(1, dow)
            "2nd" -> TemporalAdjusters.dayOfWeekInMonth(2, dow)
            "3rd" -> TemporalAdjusters.dayOfWeekInMonth(3, dow)
            "4th" -> TemporalAdjusters.dayOfWeekInMonth(4, dow)
            else -> TemporalAdjusters.lastInMonth(dow)
        }
        if (nextMonthOnly) {
            return today.plusMonths(1).withDayOfMonth(1).with(adjuster)
        }
        val thisMonth = today.withDayOfMonth(1).with(adjuster)
        return if (!thisMonth.isBefore(today)) {
            thisMonth
        } else {
            today.plusMonths(1).withDayOfMonth(1).with(adjuster)
        }
    }

    private fun resolveNextOfWeekdays(today: LocalDate, days: Set<DayOfWeek>): LocalDate {
        var candidate = today
        for (i in 0 until 7) {
            if (candidate.dayOfWeek in days) return candidate
            candidate = candidate.plusDays(1)
        }
        return today.plusDays(1)
    }

    private fun parseMonthDaySimple(text: String, today: LocalDate): LocalDate? {
        val m = RX_MONTH_DAY.matchEntire(text.trim()) ?: return null
        val mName = m.groupValues[1].ifEmpty { m.groupValues[4] }.lowercase()
        val dNum = (m.groupValues[2].ifEmpty { m.groupValues[3] }).toIntOrNull() ?: return null
        val monthNum = MONTH_MAP[mName] ?: return null
        if (dNum !in 1..31) return null
        var candidate = runCatching { LocalDate.of(today.year, monthNum, dNum) }.getOrNull() ?: return null
        if (candidate.isBefore(today)) {
            candidate = runCatching { LocalDate.of(today.year + 1, monthNum, dNum) }.getOrNull() ?: return null
        }
        return candidate
    }
}
