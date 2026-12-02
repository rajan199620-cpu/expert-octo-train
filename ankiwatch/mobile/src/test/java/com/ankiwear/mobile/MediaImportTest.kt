package com.ankiwear.mobile

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/** Taking images out of an Anki export: the older layout read, everything else refused cleanly. */
class MediaImportTest {

    private fun dir(): File = Files.createTempDirectory("media").toFile()

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun legacy(files: Map<String, ByteArray>, extra: List<Pair<String, ByteArray>> = emptyList()): ByteArray {
        val map = JSONObject()
        val entries = ArrayList<Pair<String, ByteArray>>()
        entries += "collection.anki21" to ByteArray(100)
        files.entries.forEachIndexed { i, (name, bytes) ->
            map.put(i.toString(), name)
            entries += i.toString() to bytes
        }
        // The map after the files, as Anki writes it: the importer reads the zip twice.
        entries += "media" to map.toString().toByteArray()
        return zip(*(entries + extra).toTypedArray())
    }

    private fun run(into: File, bytes: ByteArray, max: Long = MediaImport.MAX_FILE_BYTES) =
        MediaImport(into, max).run { ByteArrayInputStream(bytes) }

    @Test
    fun imagesComeOutUnderTheirNames() {
        val into = dir()
        val png = ByteArray(300) { it.toByte() }
        // Android's file names are UTF-8; a JVM set up otherwise can't store this one.
        val unicode = if (System.getProperty("sun.jnu.encoding")?.uppercase()?.replace("-", "") == "UTF8") "Ünï.svg" else "uni.svg"
        val report = run(into, legacy(mapOf("heart.png" to png, "paste 1.jpg" to byteArrayOf(1, 2, 3), "sound.mp3" to byteArrayOf(9), unicode to "<svg/>".toByteArray())))
        assertEquals(3, report.images)
        assertEquals(1, report.skipped)
        assertArrayEquals(png, File(into, "heart.png").readBytes())
        assertTrue(File(into, "paste 1.jpg").isFile)
        assertTrue(File(into, unicode).isFile)
        assertFalse(File(into, "sound.mp3").exists())
        // Importing again replaces, and leaves no temporary files.
        run(into, legacy(mapOf("heart.png" to byteArrayOf(7))))
        assertArrayEquals(byteArrayOf(7), File(into, "heart.png").readBytes())
        assertEquals(setOf("heart.png", "paste 1.jpg", unicode), into.list()!!.toSet())
    }

    @Test
    fun picturesWithAnUnusualNameAreImportedByTheirContent() {
        val into = dir()
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(200) { 7 }
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()) + ByteArray(50)
        val report = run(into, legacy(mapOf(
            "map.jfif" to jpeg, "diagram" to png, "notes.bin" to ByteArray(40) { 1 }, "tiny" to byteArrayOf(1), "song.mp3" to jpeg
        )))
        assertEquals(2, report.images)
        assertEquals(3, report.skipped)
        // Written whole: the bytes read to tell what it is come first.
        assertArrayEquals(jpeg, File(into, "map.jfif").readBytes())
        assertArrayEquals(png, File(into, "diagram").readBytes())
        assertEquals(setOf("map.jfif", "diagram"), into.list()!!.toSet())
    }

    @Test
    fun leftoversOfACutOffImportAreCleared() {
        val into = dir()
        File(into, ".import-123").writeBytes(ByteArray(10))
        run(into, legacy(mapOf("a.png" to byteArrayOf(1))))
        assertEquals(listOf("a.png"), into.list()!!.toList())
    }

    @Test
    fun namesThatWouldEscapeAreSkipped() {
        val root = dir()
        val into = File(root, "media")
        val report = run(into, legacy(mapOf(
            "../evil.png" to byteArrayOf(1), "a/b.png" to byteArrayOf(1), "..\\\\x.png" to byteArrayOf(1),
            "C:x.png" to byteArrayOf(1), ".hidden.png" to byteArrayOf(1), "ok.png" to byteArrayOf(1)
        )))
        assertEquals(1, report.images)
        assertEquals(5, report.skipped)
        assertEquals(listOf("media"), root.list()!!.toList())
        assertEquals(listOf("ok.png"), into.list()!!.toList())
    }

    @Test
    fun tooLargeFilesAreSkipped() {
        val into = dir()
        val report = run(into, legacy(mapOf("big.png" to ByteArray(5_000), "small.png" to ByteArray(10))), max = 1_000)
        assertEquals(1, report.images)
        assertEquals(1, report.skipped)
        assertEquals(listOf("small.png"), into.list()!!.toList())
    }

    @Test
    fun theNewerLayoutAsksForAReExport() {
        val zstd = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 1, 2, 3)
        for (bytes in listOf(
            zip("collection.anki21b" to ByteArray(10), "media" to zstd, "0" to zstd),
            zip("meta" to byteArrayOf(0x08, 0x03), "media" to "{}".toByteArray())
        )) {
            try {
                run(dir(), bytes)
                fail("accepted the newer layout")
            } catch (e: MediaImport.Unsupported) {
                assertTrue(e.message, e.message!!.contains("Support older Anki versions"))
            }
        }
        // An older layout's own meta record (version 2) is fine.
        assertEquals(1, run(dir(), legacy(mapOf("a.png" to byteArrayOf(1)), listOf("meta" to byteArrayOf(0x08, 0x02)))).images)
    }

    @Test
    fun notAnExportIsRefusedWithAReason() {
        for (bytes in listOf(ByteArray(0), "hello".toByteArray(), zip("collection.anki2" to ByteArray(3)), zip("media" to "not json".toByteArray()))) {
            try {
                run(dir(), bytes)
                fail("accepted ${bytes.size} bytes")
            } catch (e: IOException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun randomArchivesNeverCrash() {
        val rnd = Random(12)
        val names = listOf("a.png", "b.jpg", "../c.png", "d/e.png", "f.mp3", "g.svg", "", "h.PNG", "\u0000.png", "x".repeat(300) + ".png")
        repeat(300) { run ->
            val into = dir()
            val files = (0 until rnd.nextInt(0, 6)).associate { names[rnd.nextInt(names.size)] to ByteArray(rnd.nextInt(0, 200)) { rnd.nextInt().toByte() } }
            var bytes = legacy(files)
            when (rnd.nextInt(4)) {
                0 -> bytes = bytes.copyOf(rnd.nextInt(0, bytes.size))
                1 -> bytes = bytes.copyOf().also { b -> repeat(3) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() } }
                else -> Unit
            }
            try {
                val report = run(into, bytes)
                assertTrue(report.images >= 0)
            } catch (e: IOException) {
                // A clean refusal.
            } catch (e: Throwable) {
                fail("run $run threw $e")
            }
            // Never anything outside the folder, never a leftover temporary file.
            assertTrue("run $run: ${into.list()!!.toList()}", into.list()!!.none { it.startsWith(".import-") })
        }
    }
}
