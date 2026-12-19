package com.ankiwear.wear

import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ankiwatch.core.MediaFile
import com.ankiwatch.core.OfflinePack
import com.ankiwatch.core.OfflinePackCodec
import com.ankiwatch.core.PackCard
import com.ankiwatch.core.Wire
import com.ankiwear.wear.media.ImageStore
import com.ankiwear.wear.offline.OfflineStore
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/**
 * Pictures a download's cards show but it didn't bring (no room, or not on the phone yet) are
 * asked for afterwards and kept; those the phone hasn't got either are counted, for the
 * Offline screen to say so, and not asked for again for a while.
 */
@RunWith(AndroidJUnit4::class)
class PictureTopUpTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val data = Wearable.getDataClient(context)
    private val mediaPath: Uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(Wire.PATH_MEDIA).build()
    private val dir = File(context.cacheDir, "topup-test-${System.nanoTime()}")

    @After
    fun cleanUp() {
        dir.deleteRecursively()
        runBlocking {
            try {
                data.deleteDataItems(mediaPath).await()
            } catch (e: Exception) {
                // No Data Layer here: nothing was put.
            }
        }
    }

    private fun dataLayerHere(): Boolean = runBlocking {
        try {
            data.dataItems.await().release()
            true
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun waitUntil(what: String, ok: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 20_000
        while (!ok()) {
            assertTrue("timed out waiting for $what", SystemClock.uptimeMillis() < until)
            delay(50)
        }
    }

    private fun bytes(seed: Int) = ByteArray(2_000) { (it * seed).toByte() }

    private fun card(id: Long, html: String) = PackCard(id, 0, 4, emptyList(), html, "")

    @Test
    fun picturesADownloadLacksAreAskedForAndKept() {
        assumeTrue("The Wear OS Data Layer isn't available on this device", dataLayerHere())
        runBlocking {
            data.deleteDataItems(mediaPath).await()
            val images = ImageStore(File(dir, "images"))
            val store = OfflineStore(File(dir, "offline"), images)
            // Three pictures on its cards; the download brought one.
            val cards = listOf(card(1, "<img src=\"a.png\">"), card(2, "Map <img src=\"b.png\"> <img src=\"c.png\">"))
            store.import(OfflinePackCodec.encode(OfflinePack(1, 7, "Geo::00 Covered", 0, cards, listOf(MediaFile("a.png", bytes(3))))))
            // All three stay on the watch while the download does, those still to come too.
            assertTrue(store.pinnedMedia().containsAll(listOf("a.png", "b.png", "c.png")))

            val asked = Collections.synchronizedList(mutableListOf<List<String>>())
            val first = DataLayerClient(context, store, sendToPhone = { path, payload ->
                if (path == Wire.PATH_REQUEST_MEDIA) asked += DataMap.fromByteArray(payload).getStringArray(Wire.KEY_NAMES)!!.toList()
                true
            }, images = images)
            try {
                first.register()
                waitUntil("the watch asking for the pictures") { asked.isNotEmpty() }
                assertEquals(listOf("b.png", "c.png"), asked[0])
                // Asked once, not again while the answer is on its way.
                first.requestMissingImages()
                assertEquals(1, asked.size)
            } finally {
                first.unregister()
            }

            // The phone's answer, found when the app opens next: b, and c isn't on the phone.
            val reply = PutDataMapRequest.create(Wire.PATH_MEDIA).apply {
                dataMap.putStringArray(Wire.KEY_MEDIA_NAMES, arrayOf("b.png"))
                dataMap.putAsset(Wire.mediaKey(0), Asset.createFromBytes(bytes(5)))
                dataMap.putStringArray(Wire.KEY_MEDIA_MISSING, arrayOf("c.png"))
                dataMap.putLong(Wire.KEY_TIMESTAMP, System.currentTimeMillis())
            }
            data.putDataItem(reply.asPutDataRequest()).await()
            asked.clear()
            val second = DataLayerClient(context, store, sendToPhone = { path, payload ->
                if (path == Wire.PATH_REQUEST_MEDIA) asked += DataMap.fromByteArray(payload).getStringArray(Wire.KEY_NAMES)!!.toList()
                true
            }, images = images)
            try {
                second.register()
                waitUntil("b kept") { images.has("b.png") }
                waitUntil("c counted as not on the phone") { second.picturesNotOnPhone.value == 1 }
                assertFalse(images.has("c.png"))
                // Nothing left to ask for: c was just said to be missing.
                delay(500)
                assertTrue("asked again: $asked", asked.isEmpty())
                // Back on the Offline screen after importing on the phone: c is asked for again.
                second.requestMissingImages(again = true)
                waitUntil("c asked for again") { asked.isNotEmpty() }
                assertEquals(listOf("c.png"), asked[0])
                // The answer, once read, is gone from the Data Layer.
                waitUntil("the answer removed") {
                    runBlocking { data.getDataItems(mediaPath).await().let { b -> b.count.also { b.release() } } } == 0
                }
            } finally {
                second.unregister()
            }
        }
    }
}
