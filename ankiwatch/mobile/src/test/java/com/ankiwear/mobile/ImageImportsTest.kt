package com.ankiwear.mobile

import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The image import outlives the screen that started it (the phone turned mid-import makes a
 * new one): one import at a time, and how it ended is shown once, by the screen open then.
 */
class ImageImportsTest {

    /** Waits for the running import to end, and returns how it ended. */
    private fun finish(): ImageImports.Finished = runBlocking {
        withTimeout(10_000) {
            ImageImports.running.first { !it }
            ImageImports.finished.filterNotNull().first()
        }
    }

    @Test
    fun oneImportAtATimeAndItsOutcomeIsShownOnce() {
        val gate = CountDownLatch(1)
        assertTrue(ImageImports.start { gate.await(10, TimeUnit.SECONDS); "Imported 3 images (0 MB)." })
        assertTrue(ImageImports.running.value)
        // A screen made afresh meanwhile can't start a second import over the first.
        assertFalse(ImageImports.start { "a second import" })
        assertNull(ImageImports.finished.value)
        gate.countDown()
        val done = finish()
        assertEquals("Imported 3 images (0 MB).", done.message)
        assertTrue(ImageImports.consume(done))
        // A screen opened later doesn't show it again.
        assertFalse(ImageImports.consume(done))
        assertNull(ImageImports.finished.value)
    }

    @Test
    fun aFailedImportSaysWhyAndAnotherCanStart() {
        assertTrue(ImageImports.start { throw IOException("The export is damaged: bad entry") })
        assertEquals("The export is damaged: bad entry", finish().message)
        assertFalse(ImageImports.running.value)
        assertTrue(ImageImports.start { "Imported 1 image (0 MB)." })
        val done = finish()
        assertEquals("Imported 1 image (0 MB).", done.message)
        assertTrue(ImageImports.consume(done))
    }
}
