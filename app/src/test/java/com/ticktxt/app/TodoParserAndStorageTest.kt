package com.ticktxt.app

import com.ticktxt.app.core.notes.NotesRepository
import com.ticktxt.app.core.notes.PlainTextSearchIndex
import com.ticktxt.app.core.storage.ConflictMerger
import com.ticktxt.app.core.todotxt.RecurrenceCalculator
import com.ticktxt.app.core.todotxt.TodoParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import java.time.LocalTime

class TodoParserAndStorageTest {

    @Test
    fun `parses full todo_txt line with priority, creation date, projects, contexts, and tags`() {
        val line = "(A) 2026-11-01 coffee with mum +family @home due:2026-11-03 duetime:14:00 rem:-15m/n custom:preserve_me"
        val task = TodoParser.parseLine(line)

        assertFalse(task.isCompleted)
        assertEquals('A', task.priority)
        assertEquals(LocalDate.of(2026, 11, 1), task.creationDate)
        assertEquals("coffee with mum", task.description)
        assertEquals(listOf("family"), task.projects)
        assertEquals(listOf("home"), task.contexts)
        assertEquals(LocalDate.of(2026, 11, 3), task.dueDate)
        assertEquals(LocalTime.of(14, 0), task.dueTime)
        assertEquals(listOf("-15m/n"), task.reminderSpecs)
        assertEquals("preserve_me", task.getTagValue("custom"))
    }

    @Test
    fun `lossless round-trip preserves unknown tokens, URLs, and math expressions`() {
        val trickyLines = listOf(
            "(B) 2026-11-01 check https://plaintextsports.com/ and 2+2=4 email@example.com +reading @web custom_tag:42",
            "x 2026-11-01 2026-10-29 file tax return +finance @desk due:2026-11-01 pri:A",
            "Task with no priority or creation date just plain text"
        )
        for (raw in trickyLines) {
            val parsed = TodoParser.parseLine(raw)
            assertEquals(raw, TodoParser.serializeLine(parsed))
        }
    }

    @Test
    fun `strict vs flexible recurrence advances due and threshold dates accurately`() {
        val strictLine = "2026-10-25 pay rent +home due:2026-11-01 t:2026-10-28 rec:+1m"
        val strictTask = TodoParser.parseLine(strictLine)
        val (_, nextStrict) = TodoParser.markCompleted(strictTask, LocalDate.of(2026, 11, 3))
        assertNotNull(nextStrict)
        assertEquals(LocalDate.of(2026, 12, 1), nextStrict!!.dueDate)
        assertEquals(LocalDate.of(2026, 11, 27), nextStrict.thresholdDate)

        val flexLine = "2026-10-25 water plants +home due:2026-11-01 rec:7d"
        val flexTask = TodoParser.parseLine(flexLine)
        val (_, nextFlex) = TodoParser.markCompleted(flexTask, LocalDate.of(2026, 11, 4))
        assertNotNull(nextFlex)
        assertEquals(LocalDate.of(2026, 11, 11), nextFlex!!.dueDate)
    }

    @Test
    fun `3-way merge resolves concurrent external Syncthing edits without data loss`() {
        val base = "2026-11-01 buy milk +groceries\n2026-11-01 call dentist +health\n"
        val local = "x 2026-11-01 2026-11-01 buy milk +groceries\n2026-11-01 call dentist +health\n"
        val remote = "2026-11-01 buy milk +groceries\n2026-11-01 call dentist +health\n2026-11-01 synced from desktop +work\n"

        val result = ConflictMerger.mergeThreeWay(base, local, remote)
        assertFalse(result.hasConflict)
        assertTrue(result.mergedText.contains("x 2026-11-01 2026-11-01 buy milk +groceries"))
        assertTrue(result.mergedText.contains("2026-11-01 synced from desktop +work"))
    }

    @Test
    fun `3-way merge preserves duplicate tasks and blank lines without dropping them`() {
        val base = "2026-11-01 water plants +home\n2026-11-01 water plants +home\n"
        val local = "x 2026-11-02 2026-11-01 water plants +home\n2026-11-01 water plants +home\n"
        val remote = "2026-11-01 water plants +home\n2026-11-01 water plants +home\n2026-11-02 new task +work\n"

        val result = ConflictMerger.mergeThreeWay(base, local, remote)
        val lines = result.mergedText.lines().filter { it.isNotBlank() }
        assertEquals(3, lines.size)
        assertTrue(lines.any { it.startsWith("x 2026-11-02") })
        assertTrue(lines.any { it == "2026-11-01 water plants +home" })
        assertTrue(lines.any { it == "2026-11-02 new task +work" })
    }

    @Test
    fun `markCompleted replaces stale pri tag and markIncomplete rejects invalid pri values`() {
        val stalePriTask = TodoParser.parseLine("(A) 2026-11-01 ship release pri:C")
        val (done, _) = TodoParser.markCompleted(stalePriTask, LocalDate.of(2026, 11, 2))
        assertEquals("A", done.getTagValue("pri"))

        val invalidPriDone = TodoParser.parseLine("x 2026-11-02 2026-11-01 task with bad pri:high")
        val reopened = TodoParser.markIncomplete(invalidPriDone)
        assertNull(reopened.priority)
        assertNull(reopened.getTagValue("pri"))
    }

    @Test
    fun `recurrence preserves inline ISO time, advances absolute reminders, detaches gcal, and handles large business days`() {
        val src = TodoParser.parseLine(
            "2026-11-01 weekly standup +work due:2026-11-02T09:30 rem:2026-11-02@09:15/a gcal:99123 rec:+1w"
        )
        val (_, next) = TodoParser.markCompleted(src, LocalDate.of(2026, 11, 2))
        assertNotNull(next)
        assertEquals("2026-11-09T09:30", next!!.getTagValue("due"))
        assertEquals(LocalTime.of(9, 30), next.dueTime)
        assertEquals(listOf("2026-11-09@09:15/a"), next.reminderSpecs)
        assertNull(next.getTagValue("gcal"))

        // O(1) business-day advancement across weekends and huge counts
        val fri = LocalDate.of(2026, 11, 6) // Friday
        val rule1b = RecurrenceCalculator.parseRule("1b")!!
        assertEquals(LocalDate.of(2026, 11, 9), RecurrenceCalculator.advanceDate(fri, rule1b))
        val sat = LocalDate.of(2026, 11, 7) // Saturday
        assertEquals(LocalDate.of(2026, 11, 9), RecurrenceCalculator.advanceDate(sat, rule1b))
        val ruleHuge = RecurrenceCalculator.parseRule("50000b")!!
        assertEquals(fri.plusWeeks(10000), RecurrenceCalculator.advanceDate(fri, ruleHuge))
    }

    @Test
    fun `search index matches dirty edited tasks and exposes custom key-value tags`(@TempDir tempDir: File) {
        val original = TodoParser.parseLine("2026-11-01 old title ref:42 +work")
        assertEquals(listOf("ref:42"), original.customKeyValues.map { it.rawText })
        val edited = TodoParser.withUpdatedTag(original, "due", "2026-12-25")

        val idx = PlainTextSearchIndex()
        idx.rebuildFromFiles(listOf(edited), emptyList())
        val hits = idx.search("2026-12-25")
        assertEquals(1, hits.size)

        val notesRepo = NotesRepository(tempDir)
        val saved = notesRepo.saveNote("spec.md", "# Spec\n- [ ] Item", listOf("2026-11-10@09:00/n"))
        assertEquals(listOf("2026-11-10@09:00/n"), saved.reminderSpecs)
        assertTrue(saved.rawContent.startsWith("<!-- tick: rem:2026-11-10@09:00/n -->"))
        assertTrue(saved.isMarkdown)

        val savedTxt = notesRepo.saveNote("scratch.txt", "plain text line", listOf("2026-11-11@08:00/n"))
        assertEquals("scratch.txt", savedTxt.filename)
        assertFalse(savedTxt.isMarkdown)
        assertTrue(savedTxt.rawContent.startsWith("@tick rem:2026-11-11@08:00/n"))
        val listed = notesRepo.listNotes()
        assertEquals(2, listed.size)
        assertTrue(listed.any { it.filename == "scratch.txt" && !it.isMarkdown })
    }

    @Test
    fun `hardened todo_txt parser handles trailing punctuation, numeric plus, prose colons, comments, hidden tasks, case-insensitive tags, and completed priority`() {
        // Trailing punctuation on +project, @context, due: stays lossless while parsing clean values
        val punctLine = "2026-11-01 call Bob +work, @office. due:2026-11-05,"
        val punctTask = TodoParser.parseLine(punctLine)
        assertEquals(listOf("work"), punctTask.projects)
        assertEquals(listOf("office"), punctTask.contexts)
        assertEquals(LocalDate.of(2026, 11, 5), punctTask.dueDate)
        assertEquals(punctLine, TodoParser.serializeLine(punctTask))

        // Numeric +1 / +50% / phone numbers and @14:00 are words, not tags
        val numLine = "2026-11-01 dial +9779801234567 and add +1 or +50% @14:00 +realproj"
        val numTask = TodoParser.parseLine(numLine)
        assertEquals(listOf("realproj"), numTask.projects)
        assertTrue(numTask.contexts.isEmpty())
        assertTrue(numTask.description.contains("+9779801234567"))
        assertTrue(numTask.description.contains("+50%"))

        // Prose colons stay in description while real note:file.md links remain metadata
        val proseTask = TodoParser.parseLine("2026-11-01 re:invoice ratio:3:1 note:check note:plan.md")
        assertEquals("re:invoice ratio:3:1 note:check", proseTask.description)
        assertEquals(listOf("plan.md"), proseTask.linkedNotes)

        // Comments (# ...) and hidden tasks (h:1)
        assertTrue(TodoParser.parseLine("# Section Header").isBlankOrComment)
        val hiddenTask = TodoParser.parseLine("2026-11-01 secret chore h:1")
        assertTrue(hiddenTask.isHidden)

        // Case-insensitive tag lookup and update
        val upperTag = TodoParser.parseLine("2026-11-01 ship app DUE:2026-11-10 REC:+1w")
        assertEquals(LocalDate.of(2026, 11, 10), upperTag.dueDate)
        assertEquals("+1w", upperTag.recurrenceSpec)
        val replaced = TodoParser.withUpdatedTag(upperTag, "due", "2026-11-12")
        assertEquals(1, replaced.keyValues.count { it.key.equals("due", ignoreCase = true) })
        assertEquals(LocalDate.of(2026, 11, 12), replaced.dueDate)

        // Third-party completed task with inline priority `x (A) ...`
        val thirdPartyDone = TodoParser.parseLine("x (A) 2026-11-02 2026-11-01 finished task +work")
        assertTrue(thirdPartyDone.isCompleted)
        assertEquals('A', thirdPartyDone.priority)
        assertEquals(LocalDate.of(2026, 11, 2), thirdPartyDone.completionDate)
        assertEquals(LocalDate.of(2026, 11, 1), thirdPartyDone.creationDate)
        val reopened = TodoParser.markIncomplete(thirdPartyDone)
        assertEquals('A', reopened.priority)
        assertFalse(reopened.isCompleted)
    }

    @Test
    fun `extended recurrence supports multi-weekday lists, ordinal monthly weekdays, and end-of-month clamping`() {
        // Multi-weekday: Mon Nov 2 -> Wed Nov 4 -> Fri Nov 6 -> Mon Nov 9
        val mwf = RecurrenceCalculator.parseRule("mon,wed,fri")!!
        val mon = LocalDate.of(2026, 11, 2)
        val wed = RecurrenceCalculator.advanceDate(mon, mwf)
        assertEquals(LocalDate.of(2026, 11, 4), wed)
        val fri = RecurrenceCalculator.advanceDate(wed, mwf)
        assertEquals(LocalDate.of(2026, 11, 6), fri)
        assertEquals(LocalDate.of(2026, 11, 9), RecurrenceCalculator.advanceDate(fri, mwf))

        // Ordinal monthly weekday: 1st Monday and last Friday
        val firstMon = RecurrenceCalculator.parseRule("+1st-mon")!!
        assertEquals(LocalDate.of(2026, 12, 7), RecurrenceCalculator.advanceDate(LocalDate.of(2026, 11, 2), firstMon))
        val lastFri = RecurrenceCalculator.parseRule("+last-fri")!!
        assertEquals(LocalDate.of(2026, 12, 25), RecurrenceCalculator.advanceDate(LocalDate.of(2026, 11, 27), lastFri))

        // End-of-month clamping: Jan 31 -> Feb 28 -> Mar 31 -> Apr 30
        val eom = RecurrenceCalculator.parseRule("+eom")!!
        val feb = RecurrenceCalculator.advanceDate(LocalDate.of(2026, 1, 31), eom)
        assertEquals(LocalDate.of(2026, 2, 28), feb)
        val mar = RecurrenceCalculator.advanceDate(feb, eom)
        assertEquals(LocalDate.of(2026, 3, 31), mar)
        assertEquals(LocalDate.of(2026, 4, 30), RecurrenceCalculator.advanceDate(mar, eom))
    }
}
