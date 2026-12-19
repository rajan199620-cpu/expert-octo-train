package com.ankiwear.wear.offline

import android.content.Context
import android.util.Log
import com.ankiwatch.core.CardKey
import com.ankiwatch.core.OfflinePack
import com.ankiwatch.core.OfflinePackCodec
import com.ankiwatch.core.OfflineQueue
import com.ankiwatch.core.images
import com.ankiwear.wear.media.ImageStore
import java.io.File
import java.io.IOException

/**
 * The decks downloaded for reviewing without the phone, kept as files in the app's storage:
 * each deck's pack as the phone sent it, and how far its review has got. Every write goes to
 * a temporary file that then replaces the old one, so the watch dying mid-write never leaves
 * half a file; a pack that can't be read any more is dropped rather than crashing the app.
 *
 * One download per deck: a new one for the same deck replaces it. Grades already given are
 * not stored here; they wait in the Data Layer until the phone has them.
 */
class OfflineStore(private val dir: File, private val images: ImageStore? = null) {

    data class Summary(
        val deckId: Long,
        val deckName: String,
        val packId: Long,
        /** When the phone built the download (epoch millis). */
        val createdAt: Long,
        val total: Int,
        val remaining: Int,
        val answers: Int
    )

    private val packs = HashMap<Long, OfflinePack>()

    init {
        dir.mkdirs()
        // Leftovers of writes the watch didn't finish.
        dir.listFiles { f -> f.name.endsWith(TMP) }?.forEach { it.delete() }
        // The images downloads need stay on the watch: the phone isn't there to send them again.
        images?.pinned = ::pinnedMedia
    }

    /**
     * The images every stored download needs, from the small list kept beside each pack. Read
     * without this store's lock: the image store asks while saving, possibly while this store
     * is saving images into it.
     */
    fun pinnedMedia(): Set<String> {
        val names = HashSet<String>()
        dir.listFiles { f -> f.name.startsWith(MEDIA) && f.name.endsWith(TXT) }?.forEach { f ->
            try {
                f.readLines().filterTo(names) { it.isNotEmpty() }
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't read ${f.name}", e)
            }
        }
        return names
    }

    private fun mediaFile(deckId: Long) = File(dir, "$MEDIA$deckId$TXT")

    private fun mediaList(deckId: Long): List<String> =
        read(mediaFile(deckId))?.toString(Charsets.UTF_8)?.lines()?.filter { it.isNotEmpty() }.orEmpty()

    private fun lines(names: List<String>) = names.joinToString("\n").toByteArray(Charsets.UTF_8)

    /** Every downloaded deck, newest download first. */
    @Synchronized
    fun summaries(): List<Summary> = deckIds()
        .mapNotNull { open(it)?.let(::summary) }
        .sortedByDescending { it.createdAt }

    /** The deck's review where it was left, or null if it isn't downloaded (or is damaged). */
    @Synchronized
    fun open(deckId: Long): OfflineQueue? {
        val pack = pack(deckId) ?: return null
        val state = read(stateFile(deckId))?.let { OfflineQueue.decodeState(pack.id, it) } ?: OfflineQueue.State()
        return OfflineQueue(pack, state)
    }

    /** Remembers how far [queue]'s review has got. */
    @Synchronized
    fun save(queue: OfflineQueue) {
        if (!packFile(queue.pack.deckId).exists()) return // removed meanwhile
        write(stateFile(queue.pack.deckId), OfflineQueue.encodeState(queue.pack.id, queue.state))
    }

    /**
     * Stores a download from the phone, replacing the deck's previous one; the same download
     * twice changes nothing (its review isn't reset). Throws [IllegalArgumentException] for
     * bytes that aren't an intact pack, leaving what was stored before untouched.
     */
    @Synchronized
    fun import(bytes: ByteArray): Summary {
        val decoded = OfflinePackCodec.decode(bytes)
        val pack = decoded.copy(media = emptyList())
        val existing = pack(pack.deckId)
        if (existing?.id != pack.id) {
            // Every picture its cards show, not just those it brought: the ones it had no room
            // for, or the phone hadn't got yet, come later (DataLayerClient's top-up), and stay
            // too.
            val names = (decoded.media.map { it.name } + pack.cards.flatMap { it.images() }).distinct()
            // Which images it needs first, so none it brings is trimmed away while saving; the
            // previous download's stay too, until this one is safely stored in its place.
            write(mediaFile(pack.deckId), lines((mediaList(pack.deckId) + names).distinct()))
            // The images go to the image store, where live cards find them too; the stored
            // pack keeps only the cards, so opening it stays quick.
            decoded.media.forEach { images?.put(it.name, it.bytes) }
            write(packFile(pack.deckId), if (decoded.media.isEmpty()) bytes else OfflinePackCodec.encode(pack))
            packs[pack.deckId] = pack
            // Only now that the new pack is in: had saving failed (the watch full), the previous
            // download would still be there whole, with its review where it was left.
            stateFile(pack.deckId).delete()
            try {
                write(mediaFile(pack.deckId), lines(names))
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't shorten the image list of deck ${pack.deckId}; the old images stay a while", e)
            }
        }
        return summary(open(pack.deckId)!!)
    }

    @Synchronized
    fun remove(deckId: Long) {
        packs.remove(deckId)
        packFile(deckId).delete()
        stateFile(deckId).delete()
        mediaFile(deckId).delete()
    }

    /** [key] was answered somewhere (online, or in another download holding the same card). */
    @Synchronized
    fun markDone(key: CardKey, exceptDeckId: Long? = null) {
        for (deckId in deckIds()) {
            if (deckId == exceptDeckId) continue
            val queue = open(deckId) ?: continue
            if (key !in queue) continue
            queue.markDone(key)
            save(queue)
        }
    }

    private fun summary(queue: OfflineQueue) = Summary(
        deckId = queue.pack.deckId,
        deckName = queue.pack.deckName,
        packId = queue.pack.id,
        createdAt = queue.pack.createdAt,
        total = queue.cards.size,
        remaining = queue.remaining,
        answers = queue.state.answers
    )

    /**
     * The pictures the stored downloads' cards show, each once: what the watch should have to
     * show them whole, whether or not it has them yet.
     */
    @Synchronized
    fun neededImages(): List<String> =
        deckIds().flatMap { id -> pack(id)?.cards.orEmpty().flatMap { it.images() } }.distinct()

    private fun pack(deckId: Long): OfflinePack? {
        packs[deckId]?.let { return it }
        val bytes = read(packFile(deckId)) ?: return null
        return try {
            OfflinePackCodec.decode(bytes).also { packs[deckId] = it }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Dropping damaged download for deck $deckId: ${e.message}")
            remove(deckId)
            null
        }
    }

    private fun deckIds(): List<Long> = dir.listFiles()
        ?.mapNotNull { f -> f.name.removePrefix(PACK).removeSuffix(BIN).takeIf { f.name.startsWith(PACK) && f.name.endsWith(BIN) }?.toLongOrNull() }
        .orEmpty()

    private fun packFile(deckId: Long) = File(dir, "$PACK$deckId$BIN")
    private fun stateFile(deckId: Long) = File(dir, "$STATE$deckId$BIN")

    private fun read(file: File): ByteArray? = try {
        if (file.exists()) file.readBytes() else null
    } catch (e: IOException) {
        Log.w(TAG, "Couldn't read ${file.name}: ${e.message}")
        null
    }

    private fun write(file: File, bytes: ByteArray) {
        val tmp = File(dir, file.name + TMP)
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            // The old file goes only for a new copy that is there to take its place.
            if (!tmp.isFile) throw IOException("couldn't save ${file.name}: its new copy is gone")
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("couldn't save ${file.name}")
        }
    }

    companion object {
        private const val TAG = "OfflineStore"
        private const val PACK = "pack-"
        private const val STATE = "state-"
        private const val BIN = ".bin"
        private const val MEDIA = "media-"
        private const val TXT = ".txt"
        private const val TMP = ".tmp"

        @Volatile
        private var shared: OfflineStore? = null

        /**
         * The app's store: one for the whole process. The screen is made afresh each time the
         * app is opened (the process often lives on), and a store per screen would clear away
         * the half-written files of one still saving, and keep its own stale copy of a deck.
         */
        fun get(context: Context): OfflineStore = shared ?: synchronized(this) {
            shared ?: OfflineStore(File(context.applicationContext.filesDir, "offline"), ImageStore.get(context)).also { shared = it }
        }
    }
}
