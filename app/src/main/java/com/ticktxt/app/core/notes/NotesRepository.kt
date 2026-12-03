package com.ticktxt.app.core.notes

import com.ticktxt.app.core.reminders.ReminderSpec
import com.ticktxt.app.core.storage.AtomicFileWriter
import com.ticktxt.app.core.todotxt.TodoTask
import java.io.File

data class NoteFile(
    val filename: String,       // Always ".md", e.g. "architecture.md" or "packing-list.md"
    val isMarkdown: Boolean = true,
    val title: String,
    val rawContent: String,
    val bodyContent: String,
    val reminderSpecs: List<String>,
    val linkedTaskIds: List<String>,
    val lastModifiedMs: Long
)

/**
 * Manages Markdown (`.md`) and plain-text (`.txt`) notes in `notes/`.
 *
 * Metadata convention (100% plain-text friendly):
 * - `.md` files: optional line-1 HTML comment `<!-- tick: rem:2026-11-03@09:00/n -->`
 * - `.txt` files: optional line-1 directive `@tick rem:2026-11-03@09:00/n`
 * - Existing `.txt` notes are preserved untouched as plain text (never auto-converted).
 */
class NotesRepository(private val notesDir: File) {

    init {
        if (!notesDir.exists()) notesDir.mkdirs()
    }

    fun listNotes(): List<NoteFile> {
        val files = notesDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".md", ignoreCase = true) || f.name.endsWith(".txt", ignoreCase = true))
        } ?: return emptyList()

        return files.map { parseNoteFile(it) }.sortedBy { it.filename.lowercase() }
    }

    fun parseNoteFile(file: File): NoteFile {
        val raw = if (file.exists()) file.readText(Charsets.UTF_8) else ""
        return parseNoteContent(file.name, raw, file.lastModified())
    }

    fun saveNote(
        filename: String,
        bodyContent: String,
        reminderSpecs: List<String> = emptyList()
    ): NoteFile {
        val safeName = toHumanReadableFilename(filename, ".md")
        val isMd = safeName.endsWith(".md", ignoreCase = true)
        val fullContent = buildString {
            if (reminderSpecs.isNotEmpty()) {
                val remTags = reminderSpecs.joinToString(" ") { "rem:$it" }
                if (isMd) {
                    appendLine("<!-- tick: $remTags -->")
                } else {
                    appendLine("@tick $remTags")
                }
            }
            append(bodyContent.trimEnd())
            appendLine()
        }
        val target = File(notesDir, safeName)
        AtomicFileWriter.writeAtomically(target, fullContent)
        return parseNoteFile(target)
    }

    fun findTasksLinkingToNote(filename: String, allTasks: List<TodoTask>): List<TodoTask> {
        return allTasks.filter { task ->
            task.linkedNotes.any { it.equals(filename, ignoreCase = true) }
        }
    }

    companion object {
        private val MD_META_REGEX = Regex("^<!--\\s*tick:\\s*(.+?)\\s*-->\\s*$")
        private val TXT_META_REGEX = Regex("^@tick\\s+(.+?)\\s*$")
        private val REM_TOKEN_REGEX = Regex("(?<=^|\\s)rem:([^\\s]+)")

        fun parseNoteContent(filename: String, raw: String, lastModifiedMs: Long = 0L): NoteFile {
            val safeName = toHumanReadableFilename(filename, ".md")
            val isMd = safeName.endsWith(".md", ignoreCase = true)
            val lines = raw.lines()
            val firstLine = lines.firstOrNull()?.trim() ?: ""

            val metaMatch = MD_META_REGEX.matchEntire(firstLine) ?: TXT_META_REGEX.matchEntire(firstLine)
            val reminders = mutableListOf<String>()
            val bodyLines: List<String>

            if (metaMatch != null) {
                val metaBody = metaMatch.groupValues[1]
                REM_TOKEN_REGEX.findAll(metaBody).forEach { m ->
                    val spec = m.groupValues[1]
                    if (ReminderSpec.parse(spec) != null) {
                        reminders.add(spec)
                    }
                }
                bodyLines = lines.drop(1)
            } else {
                bodyLines = lines
            }

            val body = bodyLines.joinToString("\n").trimStart('\n')
            val firstHeading = bodyLines.firstOrNull { it.isNotBlank() }
                ?.removePrefix("###")
                ?.removePrefix("##")
                ?.removePrefix("#")
                ?.removePrefix("- [ ]")
                ?.removePrefix("- [x]")
                ?.removePrefix("- [X]")
                ?.removePrefix("-")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: safeName.substringBeforeLast('.')

            return NoteFile(
                filename = safeName,
                isMarkdown = isMd,
                title = firstHeading,
                rawContent = raw,
                bodyContent = body,
                reminderSpecs = reminders,
                linkedTaskIds = emptyList(),
                lastModifiedMs = lastModifiedMs
            )
        }

        fun toHumanReadableFilename(input: String, defaultExt: String = ".md"): String {
            val trimmed = input.trim()
            val ext = when {
                trimmed.endsWith(".txt", ignoreCase = true) -> ".txt"
                trimmed.endsWith(".md", ignoreCase = true) -> ".md"
                else -> defaultExt
            }
            val hasExt = trimmed.endsWith(".md", ignoreCase = true) || trimmed.endsWith(".txt", ignoreCase = true)
            val base = if (hasExt) trimmed.substringBeforeLast('.') else trimmed
            val slug = base.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .ifEmpty { "note" }
            return "$slug$ext"
        }
    }
}
