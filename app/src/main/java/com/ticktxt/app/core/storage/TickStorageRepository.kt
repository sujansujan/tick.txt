package com.ticktxt.app.core.storage

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.ticktxt.app.core.nlp.TickRulesConfig
import com.ticktxt.app.core.notes.NoteFile
import com.ticktxt.app.core.notes.NotesRepository
import com.ticktxt.app.core.reminders.ReminderSpec
import com.ticktxt.app.core.todotxt.TodoParser
import com.ticktxt.app.core.todotxt.TodoTask
import com.ticktxt.app.ui.theme.FontMode
import com.ticktxt.app.ui.theme.ThemeMode
import java.io.File
import java.time.LocalDate

enum class TaskSortMode(val label: String) {
    PRIORITY("Pri"),
    DUE_DATE("Due"),
    NEWEST("New")
}

enum class SwipeLeftAction(val label: String) {
    BUMP_TOMORROW("+1d"),
    SNOOZE_1H("zZ 1h"),
    DELETE("Del"),
    OFF("Off")
}

data class ConflictSnapshot(
    val filename: String,
    val timestampMs: Long,
    val content: String
)

data class PersistedSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val fontMode: FontMode = FontMode.MONOSPACE,
    val fontSizeSp: Int = 16,
    val autoSyncGoogleCalendar: Boolean = true,
    val defaultTimedReminder: String = "0m/n",
    val defaultDateOnlyReminder: String = "09:00/n",
    val customSafUri: String? = null,
    val sortMode: TaskSortMode = TaskSortMode.PRIORITY,
    val swipeLeftAction: SwipeLeftAction = SwipeLeftAction.BUMP_TOMORROW,
    val dailyDigestEnabled: Boolean = false,
    val dailyDigestTime: String = "08:30"
)

data class SafFolderLoadResult(
    val tasks: List<TodoTask>,
    val doneLines: List<String>,
    val rulesText: String,
    val notes: List<NoteFile>,
    val foundExistingData: Boolean
)

/**
 * Single source-of-truth disk manager for `todo.txt`, `done.txt`, `tick.rules.txt`,
 * Markdown `.md` notes in `notes/`, rolling `.tick/backups/` snapshots, and `SharedPreferences` settings.
 */
class TickStorageRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val baseDir: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "tick").apply { mkdirs() }

    val todoFile: File get() = File(baseDir, "todo.txt")
    val doneFile: File get() = File(baseDir, "done.txt")
    val rulesFile: File get() = File(baseDir, "tick.rules.txt")
    val notesDir: File get() = File(baseDir, "notes").apply { mkdirs() }
    val backupsDir: File get() = File(File(baseDir, ".tick"), "backups").apply { mkdirs() }
    val conflictsDir: File get() = File(File(baseDir, ".tick"), "conflicts").apply { mkdirs() }
    private val notesRepo: NotesRepository get() = NotesRepository(notesDir)

    fun ensureInitialized() = synchronized(ioLock) {
        val alreadySeeded = prefs.getBoolean(KEY_INITIAL_SEED_DONE, false)
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val twoDaysAgo = today.minusDays(2)
        val inTwoDays = today.plusDays(2)
        val inThreeDays = today.plusDays(3)

        if (!todoFile.exists()) {
            val initialTodo = if (!alreadySeeded) {
                listOf(
                    "$today coffee with mum +family @home due:$today duetime:09:00 rem:0m/n",
                    "(A) $today ship quarterly invoice +work @office due:$today duetime:17:00 rem:0m/n",
                    "$today review architecture notes +architecture @desk note:architecture.md"
                ).joinToString("\n") + "\n"
            } else {
                ""
            }
            AtomicFileWriter.writeAtomically(todoFile, initialTodo)
        }
        if (!doneFile.exists()) {
            AtomicFileWriter.writeAtomically(
                doneFile,
                if (!alreadySeeded) "x $yesterday $twoDaysAgo set up plain text folder on android +ops @phone\n" else ""
            )
        }
        if (!rulesFile.exists()) {
            AtomicFileWriter.writeAtomically(rulesFile, TickRulesConfig.DEFAULT_RULES_FILE_CONTENT)
        }
        if (!alreadySeeded && notesDir.listFiles().isNullOrEmpty()) {
            notesRepo.saveNote(
                "architecture.md",
                "# tick.txt storage\n\n- **todo.txt** & **done.txt** follow the spec\n- `tick.rules.txt` holds smart-add rules\n- [x] Offline NLP inference\n- [ ] Sync SAF folder",
                listOf("$inTwoDays@09:00/n")
            )
            notesRepo.saveNote(
                "packing-list.md",
                "# Packing List\n\n- [x] Passport\n- [ ] USB-C cable\n- [ ] Notebook & pen\n> Ready for departure",
                listOf("$inThreeDays@07:30/n")
            )
        }
        if (!alreadySeeded) {
            prefs.edit().putBoolean(KEY_INITIAL_SEED_DONE, true).apply()
        }
    }

    /**
     * Records a rolling plain-text backup in `.tick/backups/` before modifying `todo.txt`,
     * `done.txt`, or `tick.rules.txt` (retaining the latest 5 snapshots per file).
     */
    private fun recordRollingBackup(sourceFile: File, incomingContent: String) {
        runCatching {
            if (!sourceFile.exists()) return
            val existing = sourceFile.readText(Charsets.UTF_8)
            if (existing.isBlank() || existing.trim() == incomingContent.trim()) return

            val prefix = "${sourceFile.nameWithoutExtension}_"
            val existingBaks = backupsDir.listFiles { f ->
                f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".bak")
            }?.sortedByDescending { it.lastModified() } ?: emptyList()

            val oldLineCount = existing.lines().count { it.isNotBlank() }
            val newLineCount = incomingContent.lines().count { it.isNotBlank() }
            val isShrinkOrDelete = newLineCount < oldLineCount
            val nowMs = System.currentTimeMillis()
            val enoughTimeElapsed = existingBaks.isEmpty() || (nowMs - existingBaks.first().lastModified() >= 15_000L)

            if (isShrinkOrDelete || enoughTimeElapsed) {
                val bakFile = File(backupsDir, "${prefix}${nowMs}.bak")
                AtomicFileWriter.writeAtomically(bakFile, existing)
                val updatedBaks = backupsDir.listFiles { f ->
                    f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".bak")
                }?.sortedByDescending { it.lastModified() } ?: emptyList()
                updatedBaks.drop(5).forEach { oldBak -> runCatching { oldBak.delete() } }
            }
        }
    }

    fun getTodoBackupCount(): Int {
        return runCatching {
            backupsDir.listFiles { f ->
                f.isFile && f.name.startsWith("todo_") && f.name.endsWith(".bak")
            }?.size ?: 0
        }.getOrDefault(0)
    }

    fun listConflictSnapshots(): List<ConflictSnapshot> = synchronized(ioLock) {
        runCatching {
            conflictsDir.listFiles { f -> f.isFile && f.name.endsWith(".conflict") }
                ?.sortedByDescending { it.lastModified() }
                ?.map { f ->
                    ConflictSnapshot(
                        filename = f.name,
                        timestampMs = f.lastModified(),
                        content = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
                    )
                }
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    fun resolveConflictSnapshot(filename: String) = synchronized(ioLock) {
        runCatching {
            File(conflictsDir, filename).takeIf { it.exists() }?.delete()
        }
        Unit
    }

    fun restoreLatestTodoBackup(): List<TodoTask>? = synchronized(ioLock) {
        runCatching {
            val latestBak = backupsDir.listFiles { f ->
                f.isFile && f.name.startsWith("todo_") && f.name.endsWith(".bak")
            }?.maxByOrNull { it.lastModified() } ?: return@synchronized null

            val restoredRaw = latestBak.readText(Charsets.UTF_8)
            // Write restored content BEFORE deleting the backup so a write failure never loses data
            AtomicFileWriter.writeAtomically(todoFile, restoredRaw)
            writeToSafFile("todo.txt", "text/plain", restoredRaw)
            runCatching { latestBak.delete() }
            sharedLastSyncedTodoText = restoredRaw
            TodoParser.parseFile(restoredRaw)
        }.getOrNull()
    }

    /**
     * Moves all completed (`x ...`) tasks from `todo.txt` into `done.txt` atomically.
     * Reloads latest `done.txt` under lock so concurrent external changes aren't lost.
     * Returns `(remainingTasks, updatedDoneLines, archivedCount)`.
     */
    fun archiveCompletedTasks(currentTasks: List<TodoTask>, currentDoneLines: List<String>): Triple<List<TodoTask>, List<String>, Int> = synchronized(ioLock) {
        val completed = currentTasks.filter { it.isCompleted }
        if (completed.isEmpty()) {
            return@synchronized Triple(currentTasks, currentDoneLines, 0)
        }
        val remaining = currentTasks.filterNot { it.isCompleted }
            .mapIndexed { idx, task ->
                val serialized = TodoParser.serializeLine(task)
                task.copy(lineNumber = idx + 1, rawLine = serialized, isDirty = false)
            }
        val latestDiskDone = loadDoneLines()
        val baseDone = if (latestDiskDone.isNotEmpty() || currentDoneLines.isEmpty()) latestDiskDone else currentDoneLines
        val newlyArchivedLines = completed.map { TodoParser.serializeLine(it).trim() }.filter { it.isNotEmpty() }
        val mergedDone = baseDone + newlyArchivedLines

        saveDoneLines(mergedDone)
        val savedRemaining = saveTasks(remaining)
        Triple(savedRemaining, mergedDone, completed.size)
    }

    /**
     * Checks whether the SAF folder's files changed since the last sync using metadata (`lastModified` + `length`)
     * so `ON_RESUME` avoids redundant SAF stream reads when nothing changed externally.
     */
    fun hasSafChangedSinceLastLoad(): Boolean = synchronized(ioLock) {
        val uriStr = prefs.getString(KEY_SAF_URI, null) ?: return@synchronized false
        val safDir = resolveSafDirectory(uriStr) ?: return@synchronized false
        val sig = computeSafMetadataSignature(safDir)
        val prev = sharedLastSafSignature
        prev == null || prev != sig
    }

    private fun computeSafMetadataSignature(safDir: DocumentFile): String {
        val sb = StringBuilder()
        fun appendDoc(label: String, doc: DocumentFile?) {
            if (doc != null) sb.append(label).append('=').append(doc.lastModified()).append(':').append(doc.length()).append(';')
        }
        appendDoc("todo", findFileIgnoreCase(safDir, "todo.txt") ?: findFileIgnoreCase(safDir, "tasks.txt"))
        appendDoc("done", findFileIgnoreCase(safDir, "done.txt"))
        appendDoc("rules", findFileIgnoreCase(safDir, "tick.rules.txt"))
        val notesSub = findSubdirIgnoreCase(safDir, "notes")
        if (notesSub != null) {
            notesSub.listFiles().sortedBy { it.name.orEmpty() }.forEach { doc ->
                if (doc.isFile) appendDoc("n:${doc.name}", doc)
            }
        }
        return sb.toString()
    }

    /**
     * Called immediately when the user selects a folder via `[/ Folder]` (or taps `[~ Reload]`).
     * Loads `todo.txt`, `done.txt`, `tick.rules.txt`, and Markdown/plain-text notes from the SAF folder.
     */
    fun loadAllFromSafFolder(customUriStr: String? = null): SafFolderLoadResult = synchronized(ioLock) {
        ensureInitialized()
        if (customUriStr != null) {
            prefs.edit().putString(KEY_SAF_URI, customUriStr).commit()
        }
        val uriStr = customUriStr ?: prefs.getString(KEY_SAF_URI, null)
        val safDir = resolveSafDirectory(uriStr)

        if (safDir == null) {
            val localTodoRaw = runCatching { todoFile.readText(Charsets.UTF_8) }.getOrDefault("")
            sharedLastSyncedTodoText = localTodoRaw
            return@synchronized SafFolderLoadResult(
                tasks = TodoParser.parseFile(localTodoRaw),
                doneLines = runCatching { doneFile.readText(Charsets.UTF_8) }.getOrDefault("").lines().filter { it.isNotBlank() },
                rulesText = runCatching { rulesFile.readText(Charsets.UTF_8) }.getOrDefault(TickRulesConfig.DEFAULT_RULES_FILE_CONTENT),
                notes = notesRepo.listNotes(),
                foundExistingData = false
            )
        }

        val safTodoDoc = findFileIgnoreCase(safDir, "todo.txt") ?: findFileIgnoreCase(safDir, "tasks.txt")
        val safDoneDoc = findFileIgnoreCase(safDir, "done.txt")
        val safRulesDoc = findFileIgnoreCase(safDir, "tick.rules.txt")
        val safNotesSubdirExists = findSubdirIgnoreCase(safDir, "notes") != null
        val safNotes = readNotesFromSafDir(safDir)

        val hasExistingSaves = (safTodoDoc != null) || (safDoneDoc != null) || (safRulesDoc != null) || safNotes.isNotEmpty() || safNotesSubdirExists

        val loadedTasks: List<TodoTask> = if (safTodoDoc != null) {
            val rawTodo = readDocumentText(safTodoDoc) ?: ""
            recordRollingBackup(todoFile, rawTodo)
            runCatching { AtomicFileWriter.writeAtomically(todoFile, rawTodo) }
            sharedLastSyncedTodoText = rawTodo
            TodoParser.parseFile(rawTodo)
        } else if (!hasExistingSaves) {
            val localRaw = runCatching { todoFile.readText(Charsets.UTF_8) }.getOrDefault("")
            writeToSafFile("todo.txt", "text/plain", localRaw, safDir)
            sharedLastSyncedTodoText = localRaw
            TodoParser.parseFile(localRaw)
        } else {
            val rawTodo = readFromSafFile("todo.txt", safDir) ?: ""
            if (rawTodo.isNotEmpty()) {
                recordRollingBackup(todoFile, rawTodo)
                runCatching { AtomicFileWriter.writeAtomically(todoFile, rawTodo) }
            }
            val effectiveRaw = rawTodo.ifEmpty { runCatching { todoFile.readText(Charsets.UTF_8) }.getOrDefault("") }
            sharedLastSyncedTodoText = effectiveRaw
            TodoParser.parseFile(effectiveRaw)
        }

        val loadedDoneLines: List<String> = if (safDoneDoc != null) {
            val rawDone = readDocumentText(safDoneDoc) ?: ""
            recordRollingBackup(doneFile, rawDone)
            runCatching { AtomicFileWriter.writeAtomically(doneFile, rawDone) }
            rawDone.lines().filter { it.isNotBlank() }
        } else {
            val localDone = runCatching { doneFile.readText(Charsets.UTF_8) }.getOrDefault("")
            if (!hasExistingSaves && localDone.isNotBlank()) {
                writeToSafFile("done.txt", "text/plain", localDone, safDir)
            }
            localDone.lines().filter { it.isNotBlank() }
        }

        val loadedRulesText: String = if (safRulesDoc != null) {
            val rawRules = readDocumentText(safRulesDoc) ?: TickRulesConfig.DEFAULT_RULES_FILE_CONTENT
            recordRollingBackup(rulesFile, rawRules)
            runCatching { AtomicFileWriter.writeAtomically(rulesFile, rawRules) }
            rawRules
        } else {
            val localRules = runCatching { rulesFile.readText(Charsets.UTF_8) }
                .getOrDefault(TickRulesConfig.DEFAULT_RULES_FILE_CONTENT)
            if (!hasExistingSaves) {
                writeToSafFile("tick.rules.txt", "text/plain", localRules, safDir)
            }
            localRules
        }

        val loadedNotes: List<NoteFile> = if (safNotes.isNotEmpty() || (hasExistingSaves && safNotesSubdirExists)) {
            syncSafNotesToLocalDir(safNotes)
            notesRepo.listNotes()
        } else {
            val localNotes = notesRepo.listNotes()
            if (!hasExistingSaves) {
                for (n in localNotes) {
                    writeNoteToSaf(n.filename, n.rawContent, safDir)
                }
            }
            localNotes
        }

        sharedLastSafSignature = computeSafMetadataSignature(safDir)

        SafFolderLoadResult(
            tasks = loadedTasks,
            doneLines = loadedDoneLines,
            rulesText = loadedRulesText,
            notes = loadedNotes,
            foundExistingData = hasExistingSaves
        )
    }

    private fun syncSafNotesToLocalDir(safNotes: List<Pair<String, String>>) {
        val incomingNames = HashSet<String>()
        for ((fname, content) in safNotes) {
            val defaultExt = if (fname.endsWith(".txt", ignoreCase = true)) ".txt" else ".md"
            val safeName = NotesRepository.toHumanReadableFilename(fname, defaultExt)
            incomingNames.add(safeName.lowercase())
            val target = File(notesDir, safeName)
            AtomicFileWriter.writeAtomically(target, content.trimEnd() + "\n")
        }
        // Only remove stale local notes AFTER writing incoming notes atomically
        notesDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.lowercase() !in incomingNames) {
                runCatching { f.delete() }
            }
        }
    }

    fun loadTasks(): List<TodoTask> = synchronized(ioLock) {
        ensureInitialized()
        val safContent = readFromSafFile("todo.txt")
        val raw = safContent ?: runCatching { todoFile.readText(Charsets.UTF_8) }.getOrDefault("")
        if (safContent != null) {
            recordRollingBackup(todoFile, safContent)
            runCatching { AtomicFileWriter.writeAtomically(todoFile, safContent) }
        }
        sharedLastSyncedTodoText = raw
        TodoParser.parseFile(raw)
    }

    /**
     * Writes `todo.txt` atomically and mirrors it to SAF.
     * Normalizes `rawLine` and clears `isDirty` on returned tasks so search & UI stay in sync.
     * If an external tool (Syncthing, Dropbox, desktop editor) modified the SAF file
     * since the last sync, performs a lossless 3-way merge via `ConflictMerger` before writing
     * and writes a `.tick/conflicts/` snapshot if true conflicts occur.
     */
    fun saveTasks(tasks: List<TodoTask>): List<TodoTask> = synchronized(ioLock) {
        val normalized = tasks.mapIndexed { index, task ->
            val serialized = TodoParser.serializeLine(task)
            task.copy(lineNumber = index + 1, rawLine = serialized, isDirty = false)
        }
        val localSerialized = TodoParser.serializeFile(normalized)

        val baseSnapshot = sharedLastSyncedTodoText
        val remoteSerialized = if (baseSnapshot != null) readFromSafFile("todo.txt") else null
        val finalSerialized = if (
            baseSnapshot != null &&
            remoteSerialized != null &&
            remoteSerialized != baseSnapshot &&
            remoteSerialized != localSerialized
        ) {
            val mergeRes = ConflictMerger.mergeThreeWay(baseSnapshot, localSerialized, remoteSerialized)
            if (mergeRes.hasConflict) {
                runCatching {
                    val conflictFile = File(conflictsDir, "todo_${System.currentTimeMillis()}.conflict")
                    val report = buildString {
                        appendLine("# tick.txt 3-way merge conflict snapshot")
                        appendLine("# Both local and remote variants were preserved in todo.txt.")
                        mergeRes.conflictLines.forEach { appendLine(it) }
                    }
                    AtomicFileWriter.writeAtomically(conflictFile, report)
                }
            }
            mergeRes.mergedText
        } else {
            localSerialized
        }

        recordRollingBackup(todoFile, finalSerialized)
        AtomicFileWriter.writeAtomically(todoFile, finalSerialized)
        writeToSafFile("todo.txt", "text/plain", finalSerialized)
        sharedLastSyncedTodoText = finalSerialized
        if (finalSerialized == localSerialized) normalized else TodoParser.parseFile(finalSerialized)
    }

    fun loadDoneLines(): List<String> = synchronized(ioLock) {
        ensureInitialized()
        val safContent = readFromSafFile("done.txt")
        val raw = safContent ?: runCatching { doneFile.readText(Charsets.UTF_8) }.getOrDefault("")
        if (safContent != null) {
            recordRollingBackup(doneFile, safContent)
            runCatching { AtomicFileWriter.writeAtomically(doneFile, safContent) }
        }
        raw.lines().filter { it.isNotBlank() }
    }

    fun saveDoneLines(lines: List<String>) = synchronized(ioLock) {
        val content = if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n"
        recordRollingBackup(doneFile, content)
        AtomicFileWriter.writeAtomically(doneFile, content)
        writeToSafFile("done.txt", "text/plain", content)
    }

    fun loadRulesText(): String = synchronized(ioLock) {
        ensureInitialized()
        val safContent = readFromSafFile("tick.rules.txt")
        if (safContent != null) {
            recordRollingBackup(rulesFile, safContent)
            runCatching { AtomicFileWriter.writeAtomically(rulesFile, safContent) }
        }
        safContent ?: runCatching { rulesFile.readText(Charsets.UTF_8) }
            .getOrDefault(TickRulesConfig.DEFAULT_RULES_FILE_CONTENT)
    }

    fun saveRulesText(content: String) = synchronized(ioLock) {
        recordRollingBackup(rulesFile, content)
        AtomicFileWriter.writeAtomically(rulesFile, content)
        writeToSafFile("tick.rules.txt", "text/plain", content)
    }

    fun loadNotes(): List<NoteFile> = synchronized(ioLock) {
        ensureInitialized()
        val safDir = resolveSafDirectory(prefs.getString(KEY_SAF_URI, null))
        if (safDir != null) {
            val safNotesSubdirExists = findSubdirIgnoreCase(safDir, "notes") != null
            val safNotes = readNotesFromSafDir(safDir)
            if (safNotes.isNotEmpty() || safNotesSubdirExists) {
                syncSafNotesToLocalDir(safNotes)
            }
        }
        notesRepo.listNotes()
    }

    fun saveNote(filename: String, rawContent: String): List<NoteFile> = synchronized(ioLock) {
        val safeName = NotesRepository.toHumanReadableFilename(filename, ".md")
        val target = File(notesDir, safeName)
        val normalized = rawContent.trimEnd() + "\n"
        AtomicFileWriter.writeAtomically(target, normalized)
        writeNoteToSaf(safeName, normalized)
        notesRepo.listNotes()
    }

    /**
     * Saves a note's Markdown body while preserving any first-line `<!-- tick: rem:... -->`
     * metadata directive from the existing file (or applying explicit `reminderSpecs`).
     */
    fun saveNoteBody(
        filename: String,
        bodyContent: String,
        reminderSpecs: List<String>? = null,
        previousFilename: String? = null
    ): List<NoteFile> = synchronized(ioLock) {
        val safeName = NotesRepository.toHumanReadableFilename(filename, ".md")
        val existingReminders = reminderSpecs ?: run {
            val lookupName = previousFilename?.let { NotesRepository.toHumanReadableFilename(it, ".md") } ?: safeName
            val existingFile = File(notesDir, lookupName).takeIf { it.exists() }
                ?: File(notesDir, safeName).takeIf { it.exists() }
            existingFile?.let { notesRepo.parseNoteFile(it).reminderSpecs }.orEmpty()
        }
        val savedNote = notesRepo.saveNote(safeName, bodyContent, existingReminders)
        writeNoteToSaf(safeName, savedNote.rawContent)
        if (previousFilename != null) {
            val prevSafe = NotesRepository.toHumanReadableFilename(previousFilename, ".md")
            if (!prevSafe.equals(safeName, ignoreCase = true)) {
                deleteNote(prevSafe)
            }
        }
        notesRepo.listNotes()
    }

    fun deleteNote(filename: String): List<NoteFile> = synchronized(ioLock) {
        val safeName = NotesRepository.toHumanReadableFilename(filename, ".md")
        val target = File(notesDir, safeName)
        if (target.exists()) target.delete()
        File(notesDir, filename).takeIf { it.exists() }?.delete()
        deleteNoteFromSaf(safeName)
        deleteNoteFromSaf(filename)
        notesRepo.listNotes()
    }

    fun loadSettings(): PersistedSettings {
        val themeStr = prefs.getString(KEY_THEME, ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name
        val fontStr = prefs.getString(KEY_FONT_MODE, FontMode.MONOSPACE.name) ?: FontMode.MONOSPACE.name
        val sizeSp = prefs.getInt(KEY_FONT_SIZE, 16)
        val autoSyncCal = prefs.getBoolean(KEY_AUTO_GCAL, true)
        val rawTimedRem = prefs.getString(KEY_TIMED_REM, "0m/n")?.trim().orEmpty()
        val timedRem = if (ReminderSpec.parse(rawTimedRem) != null) rawTimedRem else "0m/n"
        val rawDateRem = prefs.getString(KEY_DATE_REM, "09:00/n")?.trim().orEmpty()
        val dateOnlyRem = if (ReminderSpec.parse(rawDateRem) != null) rawDateRem else "09:00/n"
        val safUri = prefs.getString(KEY_SAF_URI, null)
        val sortStr = prefs.getString(KEY_SORT_MODE, TaskSortMode.PRIORITY.name) ?: TaskSortMode.PRIORITY.name
        val swipeStr = prefs.getString(KEY_SWIPE_LEFT, SwipeLeftAction.BUMP_TOMORROW.name) ?: SwipeLeftAction.BUMP_TOMORROW.name
        val digestEnabled = prefs.getBoolean(KEY_DIGEST_ENABLED, false)
        val digestTime = prefs.getString(KEY_DIGEST_TIME, "08:30") ?: "08:30"

        return PersistedSettings(
            themeMode = runCatching { ThemeMode.valueOf(themeStr) }.getOrDefault(ThemeMode.SYSTEM),
            fontMode = runCatching { FontMode.valueOf(fontStr) }.getOrDefault(FontMode.MONOSPACE),
            fontSizeSp = sizeSp,
            autoSyncGoogleCalendar = autoSyncCal,
            defaultTimedReminder = timedRem,
            defaultDateOnlyReminder = dateOnlyRem,
            customSafUri = safUri,
            sortMode = runCatching { TaskSortMode.valueOf(sortStr) }.getOrDefault(TaskSortMode.PRIORITY),
            swipeLeftAction = runCatching { SwipeLeftAction.valueOf(swipeStr) }.getOrDefault(SwipeLeftAction.BUMP_TOMORROW),
            dailyDigestEnabled = digestEnabled,
            dailyDigestTime = digestTime
        )
    }

    fun saveSettings(settings: PersistedSettings) {
        prefs.edit()
            .putString(KEY_THEME, settings.themeMode.name)
            .putString(KEY_FONT_MODE, settings.fontMode.name)
            .putInt(KEY_FONT_SIZE, settings.fontSizeSp)
            .putBoolean(KEY_AUTO_GCAL, settings.autoSyncGoogleCalendar)
            .putString(KEY_TIMED_REM, settings.defaultTimedReminder)
            .putString(KEY_DATE_REM, settings.defaultDateOnlyReminder)
            .putString(KEY_SAF_URI, settings.customSafUri)
            .putString(KEY_SORT_MODE, settings.sortMode.name)
            .putString(KEY_SWIPE_LEFT, settings.swipeLeftAction.name)
            .putBoolean(KEY_DIGEST_ENABLED, settings.dailyDigestEnabled)
            .putString(KEY_DIGEST_TIME, settings.dailyDigestTime)
            .commit()
    }

    private fun resolveSafDirectory(uriStr: String?): DocumentFile? {
        if (uriStr.isNullOrBlank()) return null
        return runCatching {
            val treeUri = Uri.parse(uriStr)
            val rootDir = DocumentFile.fromTreeUri(context, treeUri) ?: return null
            if (findFileIgnoreCase(rootDir, "todo.txt") == null) {
                val childTick = rootDir.listFiles().firstOrNull {
                    it.isDirectory && (it.name.equals("tick", ignoreCase = true) || it.name.equals("tick-txt", ignoreCase = true))
                }
                if (childTick != null && findFileIgnoreCase(childTick, "todo.txt") != null) {
                    return childTick
                }
            }
            rootDir
        }.getOrNull()
    }

    private fun findFileIgnoreCase(dir: DocumentFile, filename: String): DocumentFile? {
        dir.findFile(filename)?.takeIf { it.isFile }?.let { return it }
        val all = dir.listFiles()
        all.firstOrNull { it.isFile && it.name.equals(filename, ignoreCase = true) }?.let { return it }
        val base = filename.substringBeforeLast('.')
        val ext = filename.substringAfterLast('.', "")
        return all.firstOrNull { f ->
            val n = f.name?.lowercase() ?: return@firstOrNull false
            f.isFile && (n == "$base.$ext.$ext" || (n.startsWith("$base ") && n.endsWith(".$ext")))
        }
    }

    private fun findSubdirIgnoreCase(dir: DocumentFile, subdirName: String): DocumentFile? {
        dir.findFile(subdirName)?.takeIf { it.isDirectory }?.let { return it }
        return dir.listFiles().firstOrNull { it.isDirectory && it.name.equals(subdirName, ignoreCase = true) }
    }

    private fun readDocumentText(doc: DocumentFile): String? {
        return runCatching {
            context.contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }.getOrNull()
    }

    private fun writeDocumentText(doc: DocumentFile, content: String) {
        runCatching {
            val os = context.contentResolver.openOutputStream(doc.uri, "wt")
                ?: context.contentResolver.openOutputStream(doc.uri, "rwt")
                ?: context.contentResolver.openOutputStream(doc.uri, "w")
                ?: context.contentResolver.openOutputStream(doc.uri)
            os?.use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        }
    }

    private fun readFromSafFile(filename: String, preResolvedDir: DocumentFile? = null): String? {
        val dir = preResolvedDir ?: resolveSafDirectory(prefs.getString(KEY_SAF_URI, null)) ?: return null
        val doc = findFileIgnoreCase(dir, filename) ?: return null
        return readDocumentText(doc)
    }

    private fun writeToSafFile(
        filename: String,
        mimeType: String,
        content: String,
        preResolvedDir: DocumentFile? = null
    ) {
        val dir = preResolvedDir ?: resolveSafDirectory(prefs.getString(KEY_SAF_URI, null)) ?: return
        runCatching {
            val doc = findFileIgnoreCase(dir, filename) ?: dir.createFile(mimeType, filename) ?: return
            writeDocumentText(doc, content)
        }
    }

    private fun readNotesFromSafDir(safDir: DocumentFile): List<Pair<String, String>> {
        val reservedNames = setOf("todo.txt", "tasks.txt", "done.txt", "tick.rules.txt", "alarm-state.json", "reminder-state.json")
        val collected = LinkedHashMap<String, String>()

        val notesSubdir = findSubdirIgnoreCase(safDir, "notes")
        if (notesSubdir != null) {
            for (doc in notesSubdir.listFiles()) {
                val name = doc.name ?: continue
                if (doc.isFile && (name.endsWith(".md", ignoreCase = true) || name.endsWith(".txt", ignoreCase = true))) {
                    if (name.lowercase() !in reservedNames) {
                        val text = readDocumentText(doc) ?: continue
                        val ext = if (name.endsWith(".txt", ignoreCase = true)) ".txt" else ".md"
                        val safeName = NotesRepository.toHumanReadableFilename(name, ext)
                        collected[safeName] = text
                    }
                }
            }
        }

        for (doc in safDir.listFiles()) {
            val name = doc.name ?: continue
            if (doc.isFile && name.endsWith(".md", ignoreCase = true)) {
                if (name.lowercase() !in reservedNames) {
                    val mdName = NotesRepository.toHumanReadableFilename(name, ".md")
                    if (mdName !in collected) {
                        val text = readDocumentText(doc) ?: continue
                        collected[mdName] = text
                    }
                }
            }
        }

        return collected.entries.map { it.key to it.value }
    }

    private fun writeNoteToSaf(
        filename: String,
        content: String,
        preResolvedDir: DocumentFile? = null
    ) {
        val defaultExt = if (filename.endsWith(".txt", ignoreCase = true)) ".txt" else ".md"
        val safeName = NotesRepository.toHumanReadableFilename(filename, defaultExt)
        val mimeType = if (safeName.endsWith(".txt", ignoreCase = true)) "text/plain" else "text/markdown"
        val safDir = preResolvedDir ?: resolveSafDirectory(prefs.getString(KEY_SAF_URI, null)) ?: return
        runCatching {
            val rootExisting = findFileIgnoreCase(safDir, safeName)
            if (rootExisting != null) {
                writeDocumentText(rootExisting, content)
                return
            }
            val notesSubdir = findSubdirIgnoreCase(safDir, "notes") ?: safDir.createDirectory("notes") ?: safDir
            val doc = findFileIgnoreCase(notesSubdir, safeName) ?: notesSubdir.createFile(mimeType, safeName) ?: return
            writeDocumentText(doc, content)
        }
    }

    private fun deleteNoteFromSaf(filename: String) {
        val safDir = resolveSafDirectory(prefs.getString(KEY_SAF_URI, null)) ?: return
        runCatching {
            findFileIgnoreCase(safDir, filename)?.delete()
            findSubdirIgnoreCase(safDir, "notes")?.let { sub ->
                findFileIgnoreCase(sub, filename)?.delete()
            }
        }
    }

    companion object {
        private val ioLock = Any()
        @Volatile
        private var sharedLastSyncedTodoText: String? = null
        @Volatile
        private var sharedLastSafSignature: String? = null

        const val PREFS_NAME = "tick_txt_preferences"
        private const val KEY_THEME = "pref_theme_mode"
        private const val KEY_FONT_MODE = "pref_font_mode"
        private const val KEY_FONT_SIZE = "pref_font_size_sp"
        private const val KEY_TIMED_REM = "pref_timed_rem"
        private const val KEY_DATE_REM = "pref_date_rem"
        private const val KEY_SAF_URI = "pref_saf_uri"
        private const val KEY_AUTO_GCAL = "pref_auto_gcal"
        private const val KEY_INITIAL_SEED_DONE = "pref_initial_seed_done"
        private const val KEY_SORT_MODE = "pref_sort_mode"
        private const val KEY_SWIPE_LEFT = "pref_swipe_left"
        private const val KEY_DIGEST_ENABLED = "pref_digest_enabled"
        private const val KEY_DIGEST_TIME = "pref_digest_time"
    }
}
