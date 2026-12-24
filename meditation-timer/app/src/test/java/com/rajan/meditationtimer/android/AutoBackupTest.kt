package com.rajan.meditationtimer

import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.time.ZoneId

/** The copy of the history in Downloads: the safety net for a reinstall, so it must hold when things go wrong. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutoBackupTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val zone = ZoneId.systemDefault()

    /** Stands in for the phone's Downloads: real files, made and opened as MediaStore does. */
    class Downloads : ContentProvider() {
        val folder get() = File(context!!.cacheDir, "Downloads").apply { mkdirs() }
        var full = false
        var broken = false
        private var last = 0L

        private fun file(uri: Uri) = File(folder, ContentUris.parseId(uri).toString())
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri =
            ContentUris.withAppendedId(uri, ++last).also { if (full) noRoomFor(file(it)) else file(it).createNewFile() }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (!file(uri).exists()) throw FileNotFoundException(uri.toString())
            // Already closed: whatever is done with it fails, closing it too.
            if (broken) return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode)).apply { close() }
            return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode))
        }
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = if (file(uri).delete()) 1 else 0
        override fun query(uri: Uri, a: Array<out String>?, b: String?, c: Array<out String>?, d: String?) = null
        override fun update(uri: Uri, a: ContentValues?, b: String?, c: Array<out String>?) = 0
        override fun getType(uri: Uri) = "text/csv"

        /** Every write ends in "No space left on device". */
        private fun noRoomFor(file: File) {
            Files.createSymbolicLink(file.toPath(), File("/dev/full").toPath())
        }
    }

    private lateinit var downloads: Downloads
    private val copies get() = downloads.folder.listFiles()!!.toList()
    private fun sitsIn(file: File) = History.fromCsv(file.readText(), zone).map { it.startedAtMs / 60_000 }
    private fun sit(day: Int) = SessionRecord(1_790_000_000_000 + day * 86_400_000L, 1200, 1200, 4, offsetSec = 19800)

    @Before
    fun setUp() {
        SessionLog.resetForTests()
        downloads = Robolectric.setupContentProvider(Downloads::class.java, "media")
    }

    @Test
    fun `one file follows the history, longer or shorter, and comes back if it was deleted`() {
        val log = SessionLog.get(app)
        for (day in 0..9) log.add(sit(day))
        assertEquals(log.records.value.map { it.startedAtMs / 60_000 }, sitsIn(copies.single()))
        // Shorter now: nothing of the longer copy may be left behind its end.
        for (day in 2..9) log.delete(sit(day).startedAtMs)
        assertEquals(listOf(sit(0), sit(1)).map { it.startedAtMs / 60_000 }, sitsIn(copies.single()))
        assertEquals(History.toCsv(log.records.value, zone, Prefs(app).exportSettings(), log.deleted), copies.single().readText())

        copies.single().delete()
        log.add(sit(20))
        assertEquals(3, sitsIn(copies.single()).size)
    }

    @Test
    fun `with no storage left no empty file is made, and the copy is written once there is room`() {
        assumeTrue(File("/dev/full").exists()) // Linux: here and on the build server
        downloads.full = true
        val log = SessionLog.get(app)
        log.add(sit(0))
        assertEquals(emptyList<File>(), copies)
        downloads.full = false
        log.add(sit(1))
        assertEquals(2, sitsIn(copies.single()).size)
    }

    @Test
    fun `a backup that fails in any way never takes the sit with it`() {
        val log = SessionLog.get(app)
        log.add(sit(0))
        downloads.broken = true
        log.add(sit(1))
        log.annotate(sit(1).startedAtMs, 5, "kept")
        assertEquals(2, log.records.value.size)
        downloads.broken = false
        log.add(sit(2))
        assertEquals(3, sitsIn(copies.single()).size)
    }

    /** A file on a disk with room for only [room] bytes: what fits is written, and then it fails. */
    private class Tight(var data: ByteArray, val room: Int) : SeekableByteChannel {
        private var at = 0
        override fun write(src: ByteBuffer): Int {
            val n = minOf(src.remaining(), room - at)
            if (n <= 0) throw IOException("No space left on device")
            if (at + n > data.size) data = data.copyOf(at + n)
            src.get(data, at, n)
            at += n
            return n
        }
        override fun truncate(size: Long) = apply { if (size < data.size) data = data.copyOf(size.toInt()) }
        override fun size() = data.size.toLong()
        override fun position() = at.toLong()
        override fun position(newPosition: Long) = apply { at = newPosition.toInt() }
        override fun read(dst: ByteBuffer) = throw UnsupportedOperationException()
        override fun isOpen() = true
        override fun close() = Unit
    }

    @Test
    fun `however little room is left, the old copy is never lost`() {
        val before = History.toCsv((0..9).map(::sit), zone).toByteArray()
        val after = History.toCsv((0..10).map(::sit), zone).toByteArray()
        for (room in before.size..after.size) {
            val file = Tight(before, room)
            assertEquals(room == after.size, AutoBackup.overwrite(file, after))
            val kept = History.fromCsv(String(file.data), zone)
            // It used to be emptied first. Now all it can lack is the newest sit, and never half of it.
            assertEquals("room for $room", (0..(if (room == after.size) 10 else 9)).map(::sit), kept)
        }
        // A disk that fails outright changes nothing.
        val broken = Tight(before, 0)
        assertFalse(AutoBackup.overwrite(broken, after))
        assertTrue(before.contentEquals(broken.data))
    }
}
