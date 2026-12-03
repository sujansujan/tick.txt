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
}
