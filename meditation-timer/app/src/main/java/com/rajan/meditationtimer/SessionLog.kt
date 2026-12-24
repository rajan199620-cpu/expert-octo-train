package com.rajan.meditationtimer

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Log of finished sessions, one CSV line each, in app-private storage (included in Android's
 * automatic backup, so history follows the user to a new phone). Sits you delete leave a
 * one-line marker ("x,<start minute>") behind, so no backup can bring them back.
 */
class SessionLog private constructor(private val context: Context, private val file: File) {
    private val _records = MutableStateFlow(emptyList<SessionRecord>())
    val records: StateFlow<List<SessionRecord>> = _records.asStateFlow()

    private val _unsaved = MutableStateFlow(false)
    /** The phone's storage is full: everything is here, but the latest isn't on disk yet. */
    val unsaved: StateFlow<Boolean> = _unsaved.asStateFlow()

    /** Start minutes (epoch minutes) of the sits deleted on purpose. */
    @Volatile var deleted: Set<Long> = emptySet()
        private set

    init {
        load()
    }

    @Synchronized
    fun add(record: SessionRecord) {
        // A new sit in the very minute of a deleted one (the clock was changed) is still a sit.
        if (key(record) in deleted || _unsaved.value) {
            deleted = deleted - key(record)
            rewrite(_records.value + record)
        } else {
            toDisk { append(record.encode()) }
            changed(_records.value + record)
        }
        ReminderScheduler.dismiss(context)
    }

    /** Attaches the post-sit reflection to an already logged session. */
    @Synchronized
    fun annotate(startedAtMs: Long, rating: Int, note: String, after: Int = 0) {
        val updated = _records.value.map {
            if (it.startedAtMs == startedAtMs) it.copy(rating = rating, note = note.trim(), after = after) else it
        }
        rewrite(updated)
    }

    /** Removes a sit for good: from here, and (through the marker it leaves) from every backup. */
    @Synchronized
    fun delete(startedAtMs: Long) {
        val gone = startedAtMs / 60_000
        deleted = deleted + gone
        rewrite(_records.value.filter { key(it) != gone })
    }

    /**
     * Restores sessions from a backup. Sessions already here (same start minute) are kept as
     * they are, so restoring the same file twice changes nothing, and restoring the note-less
     * automatic copy never erases notes already on the phone. Sits deleted here or in the
     * backup ([deletedThere]) stay deleted. Returns how many were added.
     */
    @Synchronized
    fun merge(imported: List<SessionRecord>, deletedThere: Set<Long> = emptySet()): Int {
        val allDeleted = deleted + deletedThere
        val kept = _records.value.filter { key(it) !in allDeleted }
        val existing = (kept.map(::key) + allDeleted).toMutableSet()
        val added = imported.filter { existing.add(key(it)) }
        if (added.isNotEmpty() || kept.size != _records.value.size || allDeleted != deleted) {
            deleted = allDeleted
            rewrite((kept + added).sortedBy { it.startedAtMs })
        }
        return added.size
    }

    /** Saves what a full phone had no room for, if there is any: tried whenever the app is opened. */
    @Synchronized
    fun catchUp() {
        if (_unsaved.value) rewrite(_records.value)
    }

    /** Writes both backups again, for history that lives outside this log (attention-check scores). */
    fun backUp() {
        AutoBackup.write(context, _records.value, deleted)
        GoogleBackup.backupSoon(context)
    }

    private fun changed(records: List<SessionRecord>) {
        _records.value = records
        backUp()
        SitWidget.refresh(context)
    }

    private fun key(record: SessionRecord) = record.startedAtMs / 60_000

    /**
     * Writes, or notes that it couldn't. A full phone used to crash the app at the final bell, and
     * again each time it was opened; now the sit stays in memory until there's room (see [catchUp]).
     */
    private fun toDisk(write: () -> Unit) {
        _unsaved.value = try {
            write()
            false
        } catch (_: IOException) {
            true
        }
    }

    /**
     * Adds a line and waits until it is really on the disk: a battery that dies as the last bell
     * rings can't take the sit with it. If there was only room for half the line, that half goes.
     */
    private fun append(line: String) {
        val before = file.length()
        try {
            FileOutputStream(file, true).use {
                it.write((line + "\n").toByteArray())
                it.fd.sync()
            }
        } catch (e: IOException) {
            runCatching { RandomAccessFile(file, "rw").use { it.setLength(before) } }
            throw e
        }
    }

    private fun rewrite(records: List<SessionRecord>) {
        toDisk {
            // Write-then-rename so a crash mid-write, or no room for it, can't truncate the history.
            val tmp = File(file.path + ".tmp")
            try {
                FileOutputStream(tmp).use {
                    it.write((records.joinToString("") { r -> r.encode() + "\n" } + deleted.sorted().joinToString("") { d -> "$DELETED_MARK$d\n" }).toByteArray())
                    it.fd.sync()
                }
            } catch (e: IOException) {
                tmp.delete()
                throw e
            }
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
        changed(records)
    }

    private fun load() {
        if (!file.exists()) return
        // Every line ends in a line break, so a last one without was cut off while it was written (a
        // dead battery). It goes, as "…,1200,12" would read as a sit of 12 seconds; the checkpoint,
        // which is only cleared once the log is written, still has that sit.
        val bytes = file.readBytes()
        val end = bytes.lastIndexOf('\n'.code.toByte()) + 1
        if (end < bytes.size) toDisk { RandomAccessFile(file, "rw").use { it.setLength(end.toLong()) } }
        val lines = String(bytes, 0, end).lines()
        deleted = lines.filter { it.startsWith(DELETED_MARK) }.mapNotNull { it.removePrefix(DELETED_MARK).trim().toLongOrNull() }.toSet()
        _records.value = lines.mapNotNull(SessionRecord::decode).filter { key(it) !in deleted }
    }

    companion object {
        /** Two fields, so the record decoder (which needs 3, 5, 8 or 9) skips the line. */
        private const val DELETED_MARK = "x,"

        @Volatile
        private var instance: SessionLog? = null

        /** Tests only: forget the instance so the next [get] reads a fresh file. */
        internal fun resetForTests() {
            instance = null
        }

        fun get(context: Context): SessionLog = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                SessionLog(app, File(app.filesDir, "sessions.csv")).also { instance = it }
            }
        }
    }
}
