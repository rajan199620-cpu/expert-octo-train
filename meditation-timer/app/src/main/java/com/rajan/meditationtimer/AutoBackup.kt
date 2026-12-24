package com.rajan.meditationtimer

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.time.ZoneId

/**
 * Mirrors the history to Downloads/Meditation Timer/meditation-history.csv after every change.
 * Files in Downloads survive uninstalling the app, so a reinstall (or a new phone, after copying
 * the file) never loses history: History -> Restore and pick that file.
 * Android 10+ only: older versions would need a storage permission for this.
 */
object AutoBackup {
    private const val FILE_NAME = "meditation-history.csv"
    private val FOLDER = Environment.DIRECTORY_DOWNLOADS + "/Meditation Timer"
    const val LOCATION = "Downloads/Meditation Timer/$FILE_NAME"

    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun write(context: Context, records: List<SessionRecord>, deleted: Set<Long> = emptySet()) {
        if (!supported || (records.isEmpty() && deleted.isEmpty())) return
        // Downloads is shared storage that other apps with file access can read, so the automatic
        // copy leaves out journal notes. Back up (to a place you choose) keeps everything.
        val csv = History.toCsv(records.map { it.copy(note = "") }, ZoneId.systemDefault(), Prefs(context).exportSettings(), deleted)
        val prefs = context.getSharedPreferences("autobackup", Context.MODE_PRIVATE)
        // Keep rewriting the same file; if the user deleted it, quietly create a fresh one.
        val saved = prefs.getString(KEY_URI, null)?.let(Uri::parse)
        if (saved != null && writeTo(context, saved, csv) != null) return
        val created = create(context) ?: return
        if (writeTo(context, created, csv) == true) {
            prefs.edit { putString(KEY_URI, created.toString()) }
        } else {
            runCatching { context.contentResolver.delete(created, null, null) }
        }
    }

    /**
     * After a restore, keep backing up into the file that was restored from (if it is one of our
     * backups) instead of creating "meditation-history (1).csv" next to it after every reinstall.
     */
    fun adopt(context: Context, uri: Uri) {
        if (!supported) return
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: return
        if (!name.startsWith("meditation-history")) return
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        context.getSharedPreferences("autobackup", Context.MODE_PRIVATE).edit { putString(KEY_URI, uri.toString()) }
    }

    /** The backup folder, so the file picker can open straight into it. */
    val folderUri: Uri
        get() = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$FOLDER")

    private fun create(context: Context): Uri? = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, FILE_NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
        }
        context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
    }.getOrNull()

    /** Whether [csv] was written in full, or null if the file isn't there (any more). */
    private fun writeTo(context: Context, uri: Uri, csv: String): Boolean? {
        val resolver = context.contentResolver
        val bytes = csv.toByteArray()
        runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()?.let { file ->
            return runCatching { file.use { overwrite(FileOutputStream(it.fileDescriptor).channel, bytes) } }.getOrDefault(false)
        }
        // A backup restored from a cloud folder may only take being written from scratch.
        val out = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull() ?: return null
        return runCatching { out.use { it.write(bytes) } }.isSuccess
    }

    /**
     * Writes over the old copy and only then cuts it to length. This used to empty the file first,
     * and a phone with no storage left was then left with an empty backup. Now, if the new end
     * doesn't fit, the copy just stops after the last line that does.
     */
    internal fun overwrite(file: SeekableByteChannel, bytes: ByteArray): Boolean {
        val before = file.size()
        val rest = ByteBuffer.wrap(bytes)
        runCatching { while (rest.hasRemaining()) file.write(rest) }
        val fits = !rest.hasRemaining()
        val end = if (fits) bytes.size else bytes.copyOf(rest.position()).lastIndexOf('\n'.code.toByte()) + 1
        if (fits || rest.position() >= before) runCatching { file.truncate(end.toLong()) }
        return fits
    }

    private const val KEY_URI = "uri"
}

/** File picker for a backup CSV that opens in Downloads/Meditation Timer. */
class OpenBackup : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).apply {
            if (AutoBackup.supported) putExtra(DocumentsContract.EXTRA_INITIAL_URI, AutoBackup.folderUri)
        }
}
