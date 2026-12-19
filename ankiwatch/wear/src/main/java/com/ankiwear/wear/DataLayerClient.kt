package com.ankiwear.wear

import android.content.Context
import android.net.Uri
import android.util.Log
import com.ankiwatch.core.DeckListCodec
import com.ankiwatch.core.Link
import com.ankiwatch.core.MediaTopUp
import com.ankiwatch.core.OcclusionCard
import com.ankiwatch.core.Wire
import com.ankiwear.wear.media.ImageStore
import com.ankiwear.wear.model.CardData
import com.ankiwear.wear.model.ClozeCard
import com.ankiwear.wear.model.DeckInfo
import com.ankiwear.wear.offline.AnswerSequence
import com.ankiwear.wear.offline.Download
import com.ankiwear.wear.offline.OfflineStore
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.NodeClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Watch-side client for communicating with the phone module via the Wearable Data Layer.
 */
class DataLayerClient(
    context: Context,
    /** Where offline downloads go; null where there are none (tests, demo). */
    private val offlineStore: OfflineStore? = null,
    /** How long an answer stays undoable ([HOLD_MS]); shorter in tests. */
    private val holdMs: Long = HOLD_MS,
    /** Stands in for the phone in tests: gets each message, says whether it was sent. */
    private val sendToPhone: (suspend (path: String, data: ByteArray) -> Boolean)? = null,
    /** Where images that arrive with cards are kept; null drops them (tests). */
    private val images: ImageStore? = null,
    /**
     * Where the held answer is also kept, so a grade isn't lost when the app is closed before
     * it goes out: the card is already done on the watch. The app's own client; tests pass none.
     */
    private val heldFile: File? = null
) : DataClient.OnDataChangedListener,
    MessageClient.OnMessageReceivedListener {

    private val sequence = AnswerSequence(context)

    private val dataClient: DataClient = Wearable.getDataClient(context)
    private val messageClient: MessageClient = Wearable.getMessageClient(context)
    private val nodeClient: NodeClient = Wearable.getNodeClient(context)
    private val capabilityClient: CapabilityClient = Wearable.getCapabilityClient(context)

    // Background scope for fire-and-forget cleanup (deleting acked answer DataItems).
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // uuid -> the DataItem uri we wrote for that answer, so we can delete it once the
    // phone acks having applied it. Bounded implicitly: entries are removed on ack.
    private val pendingAnswers = ConcurrentHashMap<String, Uri>()

    // One count (with its clean-up of acknowledged grades) at a time: the screens, the
    // answer path and the Data Layer callback all ask for one.
    private val gradesLock = Mutex()

    // Deck the watch is currently viewing cards for. Used to drop a slow /response/cards
    // that arrives after the user has switched decks (#7).
    @Volatile
    private var activeDeckId: Long? = null

    // Debounce for deck requests — the initial poll loop and ON_RESUME can otherwise fire
    // duplicate requests milliseconds apart.
    @Volatile
    private var lastDecksRequestAt = 0L

    private val _decks = MutableStateFlow<List<DeckInfo>>(emptyList())
    val decks: StateFlow<List<DeckInfo>> = _decks.asStateFlow()

    private val _cards = MutableStateFlow<List<CardData>>(emptyList())
    val cards: StateFlow<List<CardData>> = _cards.asStateFlow()

    /** Authoritative count of cards still due in the deck, reported by the phone with
     *  every cards response. The watch shows this directly so the counter can't drift. */
    private val _cardsRemaining = MutableStateFlow(0)
    val cardsRemaining: StateFlow<Int> = _cardsRemaining.asStateFlow()

    /** Per-category remaining counts, matching AnkiDroid's blue/red/green breakdown. */
    private val _newRemaining = MutableStateFlow(0)
    val newRemaining: StateFlow<Int> = _newRemaining.asStateFlow()
    private val _learnRemaining = MutableStateFlow(0)
    val learnRemaining: StateFlow<Int> = _learnRemaining.asStateFlow()
    private val _reviewRemaining = MutableStateFlow(0)
    val reviewRemaining: StateFlow<Int> = _reviewRemaining.asStateFlow()

    /** Increments every time a cards response arrives, even if the list content is identical.
     *  Used by the UI to force re-processing (e.g., reset card index) on every phone response. */
    private val _cardsResponseCount = MutableStateFlow(0)
    val cardsResponseCount: StateFlow<Int> = _cardsResponseCount.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** True when the phone itself reported a problem (not installed, no permission, no
     *  decks). Distinct from a local "phone not connected" — a phone-reported error means
     *  the link is fine but retrying won't help, so the auto-poll loop should stop. */
    private val _phoneReportedError = MutableStateFlow(false)
    val phoneReportedError: StateFlow<Boolean> = _phoneReportedError.asStateFlow()

    private val _isPhoneConnected = MutableStateFlow(false)
    val isPhoneConnected: StateFlow<Boolean> = _isPhoneConnected.asStateFlow()

    /** What the last connection check saw of the phone app; null before the first one. */
    private val _phoneLink = MutableStateFlow<Link.Status?>(null)
    val phoneLink: StateFlow<Link.Status?> = _phoneLink.asStateFlow()

    /** System.currentTimeMillis() of the last decks response we received from the phone,
     *  or null if we haven't gotten one yet this session. The deck list shows this as
     *  "Updated Ns ago" so the user can tell at a glance whether the counts are fresh. */
    private val _decksLastUpdated = MutableStateFlow<Long?>(null)
    val decksLastUpdated: StateFlow<Long?> = _decksLastUpdated.asStateFlow()

    /** Grades given on the watch that the phone hasn't put into AnkiDroid yet. */
    private val _pendingGrades = MutableStateFlow(0)
    val pendingGrades: StateFlow<Int> = _pendingGrades.asStateFlow()

    /**
     * The latest answer, kept back for [HOLD_MS] so Undo can take it back: AnkiDroid has no
     * way to undo a grade once it has it. Sent when the next answer comes, when the hold runs
     * out, or when the review is left.
     */
    class HeldAnswer(
        val noteId: Long,
        val cardOrd: Int,
        val ease: Int,
        val timeTakenMs: Long,
        val deckId: Long,
        val offline: Boolean,
        /** The card as it was shown, to put back on Undo (live review). */
        val card: CardData?
    )

    private val _heldAnswer = MutableStateFlow<HeldAnswer?>(null)
    val heldAnswer: StateFlow<HeldAnswer?> = _heldAnswer.asStateFlow()
    private val holdLock = Mutex()
    private val decksLock = Mutex()

    /** One download stored at a time; [lastPackDigest] is the last one's, so none is stored twice. */
    private val packLock = Mutex()
    private var lastPackDigest: String? = null
    private var decksShownTime = Long.MIN_VALUE
    private var holdJob: Job? = null

    /** The offline download asked for last, and how it went. */
    private val _download = MutableStateFlow<Download>(Download.Idle)

    /** Decks still to download after the one being fetched, in the order asked. */
    private val downloadQueue = ArrayDeque<DeckInfo>()

    /**
     * The decks being downloaded or queued to be, by id. Their downloads on the watch aren't
     * opened meanwhile: grades given there would miss the fresh download replacing it, whose
     * cards the phone picked before them.
     */
    private val _downloading = MutableStateFlow<Set<Long>>(emptySet())
    val downloading: StateFlow<Set<Long>> = _downloading.asStateFlow()

    /** Pictures the phone said it hasn't got, with when it said so ([MediaTopUp]). */
    private val notOnPhone = ConcurrentHashMap<String, Long>()
    private val _picturesNotOnPhone = MutableStateFlow(0)

    /** How many pictures the downloads' cards show that neither the watch nor the phone has. */
    val picturesNotOnPhone: StateFlow<Int> = _picturesNotOnPhone.asStateFlow()
    private val topUpLock = Mutex()

    /** When the last batch of pictures was asked for; 0 once it came. */
    @Volatile
    private var topUpAskedAt = 0L

    private fun publishDownloading(current: Long?) {
        _downloading.value = synchronized(downloadQueue) { listOfNotNull(current) + downloadQueue.map { it.id } }.toSet()
    }
    val download: StateFlow<Download> = _download.asStateFlow()

    /** Goes up whenever the stored downloads change, so screens listing them refresh. */
    private val _offlineVersion = MutableStateFlow(0)
    val offlineVersion: StateFlow<Int> = _offlineVersion.asStateFlow()

    companion object {
        private const val TAG = "DataLayerClient"

        const val PATH_REQUEST_DECKS = Wire.PATH_REQUEST_DECKS
        const val PATH_REQUEST_CARDS = Wire.PATH_REQUEST_CARDS
        const val PATH_RESPONSE_DECKS = Wire.PATH_RESPONSE_DECKS
        const val PATH_RESPONSE_CARDS = Wire.PATH_RESPONSE_CARDS
        const val PATH_STATUS_ERROR = Wire.PATH_STATUS_ERROR
        const val PATH_ANSWER_PREFIX = Wire.PATH_ANSWER_PREFIX

        const val CAPABILITY_PHONE = Wire.CAPABILITY_PHONE

        const val KEY_DECK_ID = Wire.KEY_DECK_ID
        const val KEY_DECK_NAME = Wire.KEY_DECK_NAME
        const val KEY_NEW_COUNT = Wire.KEY_NEW_COUNT
        const val KEY_LEARN_COUNT = Wire.KEY_LEARN_COUNT
        const val KEY_REVIEW_COUNT = Wire.KEY_REVIEW_COUNT
        const val KEY_NOTE_ID = Wire.KEY_NOTE_ID
        const val KEY_CARD_ORD = Wire.KEY_CARD_ORD
        const val KEY_QUESTION = Wire.KEY_QUESTION
        const val KEY_ANSWER = Wire.KEY_ANSWER
        const val KEY_BUTTON_COUNT = Wire.KEY_BUTTON_COUNT
        const val KEY_EASE = Wire.KEY_EASE
        const val KEY_TIME_TAKEN = Wire.KEY_TIME_TAKEN
        const val KEY_DECKS = Wire.KEY_DECKS
        const val KEY_CARDS = Wire.KEY_CARDS
        const val KEY_REMAINING = Wire.KEY_REMAINING
        const val KEY_NEW_REMAINING = Wire.KEY_NEW_REMAINING
        const val KEY_LEARN_REMAINING = Wire.KEY_LEARN_REMAINING
        const val KEY_REVIEW_REMAINING = Wire.KEY_REVIEW_REMAINING
        const val KEY_NEXT_REVIEW_TIMES = Wire.KEY_NEXT_REVIEW_TIMES
        const val KEY_TIMESTAMP = Wire.KEY_TIMESTAMP
        const val KEY_ANSWER_UUID = Wire.KEY_ANSWER_UUID
        const val KEY_ACKED_ANSWER_UUID = Wire.KEY_ACKED_ANSWER_UUID
        const val KEY_CLOZE_CONTENT = Wire.KEY_CLOZE_CONTENT
        const val KEY_CLOZE_NUMBER = Wire.KEY_CLOZE_NUMBER
        const val KEY_EXTRA_LABELS = Wire.KEY_EXTRA_LABELS
        const val KEY_EXTRA_VALUES = Wire.KEY_EXTRA_VALUES
        const val KEY_MODEL_NAME = Wire.KEY_MODEL_NAME

        private const val DECKS_REQUEST_DEBOUNCE_MS = 700L

        /** How long Undo stays possible after an answer, unless the next answer comes first. */
        const val HOLD_MS = 30_000L

        /** Longest wait for the images that came with cards before showing the cards without them. */
        const val MEDIA_TIMEOUT_MS = 15_000L

        /** Longest wait for a batch of pictures ([requestMissingImages]) to arrive whole. */
        const val TOPUP_TIMEOUT_MS = 180_000L

        /** A batch of pictures asked for that never came is asked for again after this. */
        const val TOPUP_WAIT_MS = 4 * 60_000L

        private const val KEY_HOLDER = "holder"

        /** Clients in this process holding an answer: theirs isn't a leftover to recover. */
        private val HOLDERS: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    fun register() {
        dataClient.addListener(this)
        messageClient.addListener(this)
        ioScope.launch {
            // A grade held when the app was last closed goes out first, before any new one.
            recoverHeldAnswer()
            // Listeners only hear of changes while registered: a download that came while the
            // app was paused (a big one takes minutes, the screen goes off meanwhile) is taken now.
            if (offlineStore != null) {
                importArrivedPacks()
                takeArrivedMedia()
                requestMissingImages()
            }
        }
    }

    /** This client, as the holder of an answer kept in [heldFile]. */
    private val holder = UUID.randomUUID().toString()

    /** Writes the held answer to [heldFile], whole or not at all. */
    private fun keepHeld(answer: HeldAnswer) {
        val file = heldFile ?: return
        HOLDERS.add(holder)
        try {
            val bytes = DataMap().apply {
                putString(KEY_HOLDER, holder)
                putLong(KEY_NOTE_ID, answer.noteId)
                putInt(KEY_CARD_ORD, answer.cardOrd)
                putInt(KEY_EASE, answer.ease)
                putLong(KEY_TIME_TAKEN, answer.timeTakenMs)
                putLong(KEY_DECK_ID, answer.deckId)
            }.toByteArray()
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeBytes(bytes)
            if (!temp.renameTo(file)) {
                file.delete()
                if (!temp.renameTo(file)) temp.delete()
            }
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't keep the held answer: ${e.message}")
        }
    }

    /**
     * Sends the answer that was held when the app was last closed (or killed) before it went
     * out. Its card is already done on the watch; without this, AnkiDroid would never hear of
     * it and the card would come back unchanged, a new card as new.
     */
    private suspend fun recoverHeldAnswer() {
        val file = heldFile ?: return
        holdLock.withLock {
            // One held in this run of the app is this run's own, not a leftover.
            if (_heldAnswer.value != null || !file.isFile) return
            val map = try {
                DataMap.fromByteArray(file.readBytes())
            } catch (e: Exception) {
                Log.w(TAG, "Dropping an unreadable held answer: ${e.message}")
                file.delete()
                return
            }
            // Held by another client still running here (the screen made afresh): that one
            // sends it when its hold runs out. Sent from here too, it would count twice.
            if (map.getString(KEY_HOLDER) in HOLDERS) return
            val sent = sendAnswer(
                map.getLong(KEY_NOTE_ID), map.getInt(KEY_CARD_ORD), map.getInt(KEY_EASE, -1),
                map.getLong(KEY_TIME_TAKEN), map.getLong(KEY_DECK_ID), offline = true
            )
            if (sent) {
                file.delete()
                Log.i(TAG, "Sent an answer held when the app was last closed")
            }
        }
    }

    /**
     * Asks the phone for pictures the downloads' cards show but the watch hasn't got: the
     * download had no room for them, the phone hadn't got them yet, or the watch lost them.
     * A batch at a time ([MediaTopUp.batch]); each one that brings something asks for the
     * next ([takeMedia]). Quiet when the phone isn't there: asked again on the next open.
     * [again]: ask for those the phone lately said it hasn't got too (the user has just been
     * told to import them and come back).
     */
    suspend fun requestMissingImages(again: Boolean = false) {
        val store = offlineStore ?: return
        val pictures = images ?: return
        topUpLock.withLock {
            if (again) notOnPhone.clear()
            val now = System.currentTimeMillis()
            val needed = store.neededImages()
            _picturesNotOnPhone.value = MediaTopUp.notOnPhone(needed, pictures::has, notOnPhone, now)
            // One batch on its way at a time; one that never comes is given up after a while.
            if (now - topUpAskedAt < TOPUP_WAIT_MS) return
            val names = MediaTopUp.batch(needed, pictures::has, notOnPhone, now)
            if (names.isEmpty()) return
            val data = DataMap().apply { putStringArray(Wire.KEY_NAMES, names.toTypedArray()) }.toByteArray()
            if (sendQuietly(Wire.PATH_REQUEST_MEDIA, data)) topUpAskedAt = now
        }
    }

    /** Pictures the phone sent while nobody listened. */
    private suspend fun takeArrivedMedia() {
        val items = try {
            val buffer = dataClient.getDataItems(prefixUri(Wire.PATH_MEDIA)).await()
            try {
                buffer.map { it.freeze() }
            } finally {
                buffer.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't look for pictures that arrived meanwhile: ${e.message}")
            return
        }
        items.forEach { takeMedia(it, askForMore = false) }
    }

    /**
     * Keeps the pictures in a reply to [requestMissingImages], notes those the phone hasn't
     * got, and asks for the next batch if this one got anywhere.
     */
    private suspend fun takeMedia(item: DataItem, askForMore: Boolean = true) {
        val map = DataMapItem.fromDataItem(item).dataMap
        val names: Array<String> = map.getStringArray(Wire.KEY_MEDIA_NAMES) ?: arrayOf()
        // A batch is several megabytes over Bluetooth: more time than a cards reply gets.
        val saved = if (names.isEmpty()) 0 else saveMedia(map, names, TOPUP_TIMEOUT_MS)
        val missing = map.getStringArray(Wire.KEY_MEDIA_MISSING).orEmpty()
        val now = System.currentTimeMillis()
        missing.forEach { notOnPhone[it] = now }
        try {
            dataClient.deleteDataItems(item.uri).await()
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't remove the pictures' DataItem: ${e.message}")
        }
        Log.d(TAG, "Pictures from the phone: $saved kept, ${missing.size} not on the phone")
        topUpAskedAt = 0L
        // Only while it gets somewhere: a batch that brought nothing is asked for next time.
        if (askForMore && (saved > 0 || missing.isNotEmpty())) requestMissingImages()
        else offlineStore?.let { store -> images?.let { _picturesNotOnPhone.value = MediaTopUp.notOnPhone(store.neededImages(), it::has, notOnPhone, now) } }
    }

    /** Stores any download waiting in the Data Layer: one that arrived while nobody listened. */
    private suspend fun importArrivedPacks() {
        val items = try {
            val buffer = dataClient.getDataItems(prefixUri(Wire.PATH_OFFLINE_PACK)).await()
            try {
                buffer.map { it.freeze() }
            } finally {
                buffer.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't look for downloads that arrived meanwhile: ${e.message}")
            return
        }
        items.forEach { importPack(it) }
    }

    fun unregister() {
        dataClient.removeListener(this)
        messageClient.removeListener(this)
    }

    /**
     * Hydrates the deck list from the last persisted DataItem so a cold open shows decks
     * immediately instead of waiting for a fresh round trip. DataItems survive on the
     * watch across app restarts and while the listener is unregistered, so the most recent
     * /response/decks is usually already sitting locally (#4).
     */
    suspend fun loadCachedData() {
        val packs = ArrayList<DataItem>()
        try {
            val buffer = dataClient.dataItems.await()
            try {
                var latestDecks: DataMap? = null
                var latestDecksTime = -1L
                for (item in buffer) {
                    if (item.uri.path == Wire.PATH_OFFLINE_PACK) packs.add(item.freeze())
                    if (item.uri.path == PATH_RESPONSE_DECKS) {
                        val map = DataMapItem.fromDataItem(item).dataMap
                        val t = map.getLong(KEY_TIMESTAMP, 0L)
                        if (t >= latestDecksTime) {
                            latestDecksTime = t
                            latestDecks = map
                        }
                    }
                }
                latestDecks?.let {
                    applyDecks(it)
                    Log.d(TAG, "Hydrated decks from cache")
                }
            } finally {
                buffer.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "loadCachedData failed: ${e.message}")
        }
        // A download that arrived while the app was in the background.
        packs.forEach { importPack(it) }
        refreshPendingGrades()
    }

    /**
     * Requests the deck list from the phone. Debounced so rapid callers (poll loop +
     * ON_RESUME) don't each fire a request. Does NOT clear the error state — see clearError.
     */
    suspend fun requestDecks() {
        val now = System.currentTimeMillis()
        if (now - lastDecksRequestAt < DECKS_REQUEST_DEBOUNCE_MS) {
            Log.d(TAG, "requestDecks debounced")
            return
        }
        lastDecksRequestAt = now
        sendMessageToPhone(PATH_REQUEST_DECKS, byteArrayOf())
    }

    /**
     * Requests cards for a specific deck from the phone.
     */
    suspend fun requestCards(deckId: Long) {
        activeDeckId = deckId
        val dataMap = DataMap().apply {
            putLong(KEY_DECK_ID, deckId)
        }
        sendMessageToPhone(PATH_REQUEST_CARDS, dataMap.toByteArray())
    }

    /**
     * Asks the phone for [deck]'s whole due queue, to review without it. The cards come back
     * as a DataItem ([Wire.PATH_OFFLINE_PACK]) and land in the offline store.
     */
    suspend fun requestOfflinePack(deck: DeckInfo) = requestOfflinePacks(listOf(deck))

    /**
     * Downloads [decks] one after another: each is asked for once the one before it has
     * arrived. Every download comes back on the same DataItem path, so two in flight at once
     * could overwrite each other. A failure stops the rest, and says how many that was.
     */
    suspend fun requestOfflinePacks(decks: List<DeckInfo>) {
        val list = decks.distinctBy { it.id }
        if (list.isEmpty()) return
        synchronized(downloadQueue) {
            downloadQueue.clear()
            downloadQueue.addAll(list.drop(1))
        }
        fetchPack(list[0])
    }

    private suspend fun fetchPack(deck: DeckInfo) {
        publishDownloading(deck.id)
        _download.value = Download.Waiting(deck.name, System.currentTimeMillis(), synchronized(downloadQueue) { downloadQueue.size })
        val dataMap = DataMap().apply {
            putLong(KEY_DECK_ID, deck.id)
            putString(KEY_DECK_NAME, deck.name)
        }
        if (!sendMessageToPhone(Wire.PATH_REQUEST_OFFLINE, dataMap.toByteArray())) {
            failDownload(_errorMessage.value ?: "Phone not connected")
        }
    }

    /** The download failed with [message]; the decks queued after it aren't asked for. */
    private fun failDownload(message: String) {
        val left = synchronized(downloadQueue) { downloadQueue.size.also { downloadQueue.clear() } }
        publishDownloading(null)
        _download.value = Download.Failed(if (left == 0) message else "$message (${left} more not downloaded)")
    }

    /** After a download arrived: asks for the next queued deck, if any. */
    private suspend fun fetchNext() {
        val next = synchronized(downloadQueue) { downloadQueue.removeFirstOrNull() } ?: return
        fetchPack(next)
    }

    fun clearDownload() {
        synchronized(downloadQueue) { downloadQueue.clear() }
        publishDownloading(null)
        _download.value = Download.Idle
    }

    /** Re-reads the stored downloads after the app changed them (an answer, a removal). */
    fun offlineChanged() {
        _offlineVersion.value = _offlineVersion.value + 1
    }

    /**
     * Counts the grades still waiting for the phone (each is a DataItem until applied), after
     * clearing the ones the phone has acknowledged.
     */
    suspend fun refreshPendingGrades() {
        gradesLock.withLock { countPendingGrades() }
    }

    private suspend fun countPendingGrades() {
        try {
            clearAcknowledged()
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't clear acknowledged grades: ${e.message}")
        }
        try {
            val buffer = dataClient.getDataItems(prefixUri(PATH_ANSWER_PREFIX), DataClient.FILTER_PREFIX).await()
            try {
                _pendingGrades.value = buffer.count
            } finally {
                buffer.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't count queued grades: ${e.message}")
        }
    }

    /**
     * Deletes the answers the phone has acknowledged, then the acks themselves. The phone
     * deletes the answers as well, but Android can take half an hour to tell the watch, and
     * meanwhile they would count as waiting (and keep new downloads back).
     */
    private suspend fun clearAcknowledged() {
        val acks = ArrayList<Uri>()
        val done = HashSet<String>()
        val ackBuffer = dataClient.getDataItems(prefixUri(Wire.PATH_ANSWER_ACK_PREFIX), DataClient.FILTER_PREFIX).await()
        try {
            for (item in ackBuffer) {
                acks.add(item.uri)
                DataMapItem.fromDataItem(item).dataMap.getStringArray(Wire.KEY_ACKED)?.let { done.addAll(it) }
            }
        } finally {
            ackBuffer.release()
        }
        if (acks.isEmpty()) return
        val answerBuffer = dataClient.getDataItems(prefixUri(PATH_ANSWER_PREFIX), DataClient.FILTER_PREFIX).await()
        val acknowledged = try {
            answerBuffer.mapNotNull { item -> item.uri.takeIf { Wire.answerName(it.path)?.let(done::contains) == true } }
        } finally {
            answerBuffer.release()
        }
        for (uri in acknowledged) {
            dataClient.deleteDataItems(uri).await()
            Wire.answerName(uri.path)?.let { pendingAnswers.remove(it) }
        }
        // Only now: should this stop half-way, the acks are still there to be read again.
        for (uri in acks) dataClient.deleteDataItems(uri).await()
        Log.d(TAG, "Cleared ${acknowledged.size} grades the phone acknowledged")
    }

    private fun prefixUri(path: String): Uri =
        Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(path).build()

    /**
     * Stores a download from the phone and removes its DataItem (the cards can be large). The
     * same one can come twice, as it arrives and again when the app comes back (or starts):
     * it is stored once.
     */
    private suspend fun importPack(item: DataItem) {
        packLock.withLock {
            val store = offlineStore ?: return
            val waited: Boolean
            try {
                val map = DataMapItem.fromDataItem(item).dataMap
                val asset = map.getAsset(Wire.KEY_PACK) ?: throw IOException("the download holds no cards")
                if (asset.digest != null && asset.digest == lastPackDigest) return
                val bytes = dataClient.getFdForAsset(asset).await().inputStream.use { it.readBytes() }
                val summary = store.import(bytes)
                lastPackDigest = asset.digest
                Log.d(TAG, "Stored offline download for ${summary.deckName}: ${summary.total} cards")
                waited = _download.value is Download.Waiting
                if (waited) {
                    publishDownloading(null)
                    _download.value = Download.Ready(summary)
                }
                offlineChanged()
                try {
                    dataClient.deleteDataItems(item.uri).await()
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't remove the download's DataItem: ${e.message}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Offline download failed", e)
                // A damaged download never becomes readable: dropped, rather than read again
                // each time the app comes back (the watch full, it stays, to be tried again).
                if (e is IllegalArgumentException) {
                    try {
                        dataClient.deleteDataItems(item.uri).await()
                    } catch (d: Exception) {
                        Log.w(TAG, "Couldn't remove the damaged download: ${d.message}")
                    }
                }
                // Said only to someone waiting for one: a leftover found in passing (perhaps
                // stored meanwhile by the app's previous screen) is no news to them.
                if (_download.value is Download.Waiting) {
                    failDownload("The download didn't arrive intact (${e.message ?: e.javaClass.simpleName}). Try again.")
                }
                return
            }
            // Its DataItem is gone, so the next download can't be mistaken for this one.
            if (waited) fetchNext()
            // Pictures it had no room for, or the phone lacked, are asked for now.
            ioScope.launch { requestMissingImages() }
        }
    }

    /**
     * Holds [answer] back (see [HeldAnswer]), first sending the one held before it. True when
     * that sent a live answer, whose reply brings the next cards.
     */
    suspend fun holdAnswer(answer: HeldAnswer): Boolean = holdLock.withLock {
        holdJob?.cancel()
        holdJob = null
        val sentLive = sendHeld(noReply = false)
        _heldAnswer.value = answer
        keepHeld(answer)
        holdJob = ioScope.launch {
            delay(holdMs)
            holdLock.withLock { if (_heldAnswer.value === answer) sendHeld(noReply = true) }
        }
        sentLive
    }

    /**
     * [holdAnswer], begun right away on this client's own scope rather than a screen's: a
     * screen left (or closed) the moment after the answer can't cancel it before the answer
     * is held, and so lose the grade. Begun in the caller's order: answers given one after
     * another are held one after another.
     */
    fun holdAnswerNow(answer: HeldAnswer): Deferred<Boolean> =
        ioScope.async(start = CoroutineStart.UNDISPATCHED) { holdAnswer(answer) }

    /**
     * Sends the held answer now. No cards come back for it: the watch already shows the
     * cards after it, and a reply would reset the card on screen.
     */
    suspend fun flushHeldAnswer() {
        holdLock.withLock {
            holdJob?.cancel()
            holdJob = null
            sendHeld(noReply = true)
        }
    }

    /** [flushHeldAnswer] without waiting: leaving the review, the app going to the background. */
    fun flushHeldAnswerSoon() {
        ioScope.launch { flushHeldAnswer() }
    }

    /** Takes the held answer back, unsent; null if there is none (already sent). */
    suspend fun undoHeldAnswer(): HeldAnswer? = holdLock.withLock {
        holdJob?.cancel()
        holdJob = null
        heldFile?.delete()
        HOLDERS.remove(holder)
        _heldAnswer.value.also { _heldAnswer.value = null }
    }

    /** Puts [card] back in front of the cards still to come from [from] on (live Undo). */
    fun restoreCard(card: CardData, from: Int) {
        _cards.value = listOf(card) + _cards.value.drop(from)
    }

    /** True when the held answer went out as a live one. */
    private suspend fun sendHeld(noReply: Boolean): Boolean {
        val held = _heldAnswer.value ?: return false
        _heldAnswer.value = null
        // "Offline" here means only that the phone applies it without sending cards back.
        val quiet = held.offline || noReply
        // Off the disk only once it's in the Data Layer, which delivers it from then on.
        if (sendAnswer(held.noteId, held.cardOrd, held.ease, held.timeTakenMs, held.deckId, offline = quiet)) heldFile?.delete()
        HOLDERS.remove(holder)
        return !quiet
    }

    /**
     * Queues a review answer as a DataItem. Unlike a message, a DataItem is persisted and
     * guaranteed-delivery: an answer tapped while the phone is unreachable is applied once
     * the link returns rather than silently lost. Each answer gets a unique UUID (in both
     * the path and the payload) so the phone can dedupe redeliveries and ack completion.
     */
    suspend fun sendAnswer(
        noteId: Long,
        cardOrd: Int,
        ease: Int,
        timeTakenMs: Long,
        deckId: Long,
        /** Given from an offline download: the phone applies it without sending cards back. */
        offline: Boolean = false
    ): Boolean {
        val uuid = UUID.randomUUID().toString()
        val request = PutDataMapRequest.create("$PATH_ANSWER_PREFIX$uuid").apply {
            dataMap.putBoolean(Wire.KEY_OFFLINE, offline)
            dataMap.putLong(Wire.KEY_SEQ, sequence.next())
            dataMap.putString(KEY_ANSWER_UUID, uuid)
            dataMap.putLong(KEY_NOTE_ID, noteId)
            dataMap.putInt(KEY_CARD_ORD, cardOrd)
            dataMap.putInt(KEY_EASE, ease)
            dataMap.putLong(KEY_TIME_TAKEN, timeTakenMs)
            dataMap.putLong(KEY_DECK_ID, deckId)
            dataMap.putLong(KEY_TIMESTAMP, System.currentTimeMillis())
        }
        request.setUrgent()
        try {
            val item = dataClient.putDataItem(request.asPutDataRequest()).await()
            pendingAnswers[uuid] = item.uri
            Log.d(TAG, "Queued answer $uuid (guaranteed delivery, offline=$offline)")
        } catch (e: Exception) {
            Log.e(TAG, "Error queueing answer", e)
            _errorMessage.value = "Couldn't queue your answer: ${e.message}"
            refreshPendingGrades()
            return false
        }
        refreshPendingGrades()
        return true
    }

    /**
     * Checks phone connection status. Prefers the AnkiWear capability so we can tell
     * "phone paired but app not installed" from "ready", and falls back to the raw node
     * list if the capability lookup is momentarily empty.
     */
    suspend fun checkConnection() {
        val link = phoneLinkStatus()
        _phoneLink.value = link
        // A connected phone without a visible AnkiWatch still gets requests: right after
        // pairing the capability can lag behind. The watch explains APP_MISSING if no answer
        // comes back.
        _isPhoneConnected.value = link.state == Link.State.READY || link.state == Link.State.APP_MISSING
    }

    private suspend fun phoneLinkStatus(): Link.Status {
        var error: String? = null
        val app = try {
            capabilityClient
                .getCapability(CAPABILITY_PHONE, CapabilityClient.FILTER_REACHABLE)
                .await()
                .nodes.map { it.displayName }
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
            null
        }
        val connected = try {
            nodeClient.connectedNodes.await().map { it.displayName }
        } catch (e: Exception) {
            error = error ?: e.message ?: e.javaClass.simpleName
            null
        }
        return Link.classify(app, connected, error)
    }

    fun clearError() {
        _errorMessage.value = null
        _phoneReportedError.value = false
    }

    // --- Data Layer callbacks ---

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        var answersChanged = false
        for (event in dataEvents) {
            val path = event.dataItem.uri.path ?: continue
            // Our own answers: written here, deleted once the phone has applied them.
            if (path.startsWith(PATH_ANSWER_PREFIX)) {
                answersChanged = true
                continue
            }
            // The phone saying which answers it has: cleared by the count below.
            if (path.startsWith(Wire.PATH_ANSWER_ACK_PREFIX)) {
                if (event.type == DataEvent.TYPE_CHANGED) answersChanged = true
                continue
            }
            if (event.type != DataEvent.TYPE_CHANGED) continue
            when (path) {
                // The full list is in an Asset, read off the main thread.
                PATH_RESPONSE_DECKS -> {
                    val map = DataMapItem.fromDataItem(event.dataItem).dataMap
                    ioScope.launch { applyDecks(map) }
                }
                PATH_RESPONSE_CARDS -> {
                    val map = DataMapItem.fromDataItem(event.dataItem).dataMap
                    // The order responses arrive in here is the order they were sent; one
                    // applied later (it waited for its images) must not undo a newer one.
                    val arrival = cardsArrivals.incrementAndGet()
                    val names = map.getStringArray(Wire.KEY_MEDIA_NAMES)
                    if (names.isNullOrEmpty() || images == null) {
                        handleCardsResponse(map, arrival)
                    } else {
                        // The cards' images first (off the main thread), so a card is never
                        // shown before its image is here.
                        ioScope.launch {
                            saveMedia(map, names)
                            handleCardsResponse(map, arrival)
                        }
                    }
                }
                // Read the cards off the main thread; the event's item is only valid until
                // this callback returns, hence the frozen copy.
                Wire.PATH_OFFLINE_PACK -> {
                    val item = event.dataItem.freeze()
                    ioScope.launch { importPack(item) }
                }
                Wire.PATH_MEDIA -> {
                    val item = event.dataItem.freeze()
                    ioScope.launch { takeMedia(item) }
                }
            }
        }
        if (answersChanged) ioScope.launch { refreshPendingGrades() }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        when (messageEvent.path) {
            PATH_STATUS_ERROR -> {
                val errorMsg = String(messageEvent.data)
                Log.e(TAG, "Error from phone: $errorMsg")
                if (_download.value is Download.Waiting) failDownload(errorMsg)
                _errorMessage.value = errorMsg
                _phoneReportedError.value = true
            }
        }
    }

    /**
     * Shows the deck list in [dataMap]: the whole list from its Asset, or, from a phone app
     * before the Asset (or if the Asset can't be read), what fitted in the DataItem itself.
     * A list older than the one already shown is ignored, since two can be read at once.
     */
    private suspend fun applyDecks(dataMap: DataMap) {
        val time = dataMap.getLong(KEY_TIMESTAMP, System.currentTimeMillis())
        val full = dataMap.getAsset(Wire.KEY_DECK_LIST)?.let { asset ->
            try {
                val bytes = dataClient.getFdForAsset(asset).await().inputStream.use { it.readBytes() }
                DeckListCodec.decode(bytes).map { DeckInfo(it.id, it.name, it.newCount, it.learnCount, it.reviewCount) }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't read the full deck list, showing what fitted inline: ${e.message}")
                null
            }
        }
        val deckList = full ?: inlineDecks(dataMap) ?: return
        decksLock.withLock {
            if (time < decksShownTime) return
            decksShownTime = time
            showDecks(deckList, time)
        }
    }

    private fun inlineDecks(dataMap: DataMap): List<DeckInfo>? =
        dataMap.getDataMapArrayList(KEY_DECKS)?.map { map ->
            DeckInfo(
                id = map.getLong(KEY_DECK_ID),
                name = map.getString(KEY_DECK_NAME, ""),
                newCount = map.getInt(KEY_NEW_COUNT),
                learnCount = map.getInt(KEY_LEARN_COUNT),
                reviewCount = map.getInt(KEY_REVIEW_COUNT)
            )
        }

    private fun showDecks(deckList: List<DeckInfo>, time: Long) {
        _decks.value = deckList
        _decksLastUpdated.value = time
        // Fresh decks arriving means the phone is reachable and healthy — clear any stale
        // error (e.g. "Phone not connected" from before Bluetooth came back) so the deck
        // list renders without the user having to tap Retry.
        _phoneReportedError.value = false
        _errorMessage.value = null
        _isPhoneConnected.value = true
        Log.d(TAG, "Received ${deckList.size} decks")
    }

    /**
     * Keeps the images that came with a cards response, all read at once and given
     * [MEDIA_TIMEOUT_MS] together: an image that hasn't arrived by then is left out (the
     * next response brings it again) rather than holding the cards back.
     */
    private suspend fun saveMedia(map: DataMap, names: Array<String>, timeoutMs: Long = MEDIA_TIMEOUT_MS): Int {
        val store = images ?: return 0
        val saved = java.util.concurrent.atomic.AtomicInteger()
        withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                names.mapIndexed { i, name ->
                    async {
                        val asset = map.getAsset(Wire.mediaKey(i)) ?: return@async
                        try {
                            val bytes = dataClient.getFdForAsset(asset).await().inputStream.use { it.readBytes() }
                            store.put(name, bytes)
                            saved.incrementAndGet()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Couldn't read image $name: ${e.message}")
                        }
                    }
                }.awaitAll()
            }
        } ?: Log.w(TAG, "Images still arriving after ${timeoutMs}ms: going on without them")
        return saved.get()
    }

    /** Counts cards responses as they arrive; [lastApplied] is the newest one shown. */
    private val cardsArrivals = AtomicLong(0)
    private var lastApplied = 0L
    private val cardsLock = Any()

    private fun handleCardsResponse(dataMap: DataMap, arrival: Long) = synchronized(cardsLock) {
        if (arrival < lastApplied) {
            Log.d(TAG, "Ignoring cards response $arrival: $lastApplied is newer")
            return@synchronized
        }
        lastApplied = arrival
        applyCards(dataMap)
    }

    private fun applyCards(dataMap: DataMap) {
        // #7: drop responses for a deck the user is no longer viewing.
        val respDeckId = dataMap.getLong(KEY_DECK_ID, -1L)
        val wantDeckId = activeDeckId
        if (respDeckId != -1L && wantDeckId != null && respDeckId != wantDeckId) {
            Log.d(TAG, "Ignoring cards response for deck $respDeckId (viewing $wantDeckId)")
            return
        }

        // Clean up the queued answer DataItem now that the phone has applied it.
        val acked = dataMap.getString(KEY_ACKED_ANSWER_UUID, "")
        if (acked.isNotEmpty()) {
            pendingAnswers.remove(acked)?.let { uri ->
                ioScope.launch {
                    try {
                        dataClient.deleteDataItems(uri).await()
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to delete acked answer $acked: ${e.message}")
                    }
                }
            }
        }

        val cardMaps = dataMap.getDataMapArrayList(KEY_CARDS) ?: return
        val all = cardMaps.map { map -> cardFromDataMap(map) }
        // The phone doesn't know about the held answer yet: its card is still due there.
        val cardList = withoutHeld(all, _heldAnswer.value)
        val remaining = (dataMap.getInt(KEY_REMAINING, all.size) - (all.size - cardList.size)).coerceAtLeast(0)
        _cards.value = cardList
        _cardsRemaining.value = remaining
        _newRemaining.value = dataMap.getInt(KEY_NEW_REMAINING, 0)
        _learnRemaining.value = dataMap.getInt(KEY_LEARN_REMAINING, 0)
        _reviewRemaining.value = dataMap.getInt(KEY_REVIEW_REMAINING, 0)
        _cardsResponseCount.value = _cardsResponseCount.value + 1
        Log.d(TAG, "Received ${cardList.size} cards, remaining=$remaining " +
            "(new=${_newRemaining.value} learn=${_learnRemaining.value} " +
            "review=${_reviewRemaining.value}), firstNoteId=${cardList.firstOrNull()?.noteId}")
    }

    /** Sends [data] to the phone if it's there, without a word on screen either way. */
    private suspend fun sendQuietly(path: String, data: ByteArray): Boolean {
        sendToPhone?.let { return it(path, data) }
        return try {
            val ids = phoneNodeIds()
            for (id in ids) messageClient.sendMessage(id, path, data).await()
            ids.isNotEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't ask the phone ($path): ${e.message}")
            false
        }
    }

    /** Sends [data] to the phone; false (with the reason in [errorMessage]) if it couldn't. */
    private suspend fun sendMessageToPhone(path: String, data: ByteArray): Boolean {
        sendToPhone?.let { return it(path, data) }
        try {
            val nodeIds = phoneNodeIds()
            if (nodeIds.isEmpty()) {
                // Say why: no phone at all, or the Wear OS link itself failing.
                val link = phoneLinkStatus()
                _phoneLink.value = link
                _isPhoneConnected.value = false
                _errorMessage.value = Link.watchMessage(link) ?: "Phone not connected"
                return false
            }
            _isPhoneConnected.value = true
            for (id in nodeIds) {
                messageClient.sendMessage(id, path, data).await()
            }
            Log.d(TAG, "Sent message to phone: $path")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error sending message to phone", e)
            _errorMessage.value = "Communication error: ${e.message}"
            return false
        }
    }

    /**
     * Resolves phone node ids, preferring nodes that advertise the AnkiWear phone
     * capability (proof the companion app is installed), falling back to raw connected
     * nodes if the capability lookup is momentarily empty.
     */
    private suspend fun phoneNodeIds(): Set<String> {
        val capIds = try {
            capabilityClient
                .getCapability(CAPABILITY_PHONE, CapabilityClient.FILTER_REACHABLE)
                .await()
                .nodes.map { it.id }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
        if (capIds.isNotEmpty()) return capIds
        return try {
            nodeClient.connectedNodes.await().map { it.id }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
    }
}

/**
 * [cards] from the phone without the card of a held live answer: the phone doesn't know it
 * was answered, and would otherwise show it again.
 */
internal fun withoutHeld(cards: List<CardData>, held: DataLayerClient.HeldAnswer?): List<CardData> =
    if (held == null || held.offline) cards
    else cards.filterNot { it.noteId == held.noteId && it.cardOrd == held.cardOrd }

/** Reads one card written by the phone's `cardToDataMap`. */
internal fun cardFromDataMap(map: DataMap): CardData {
    val clozeNumber = map.getInt(DataLayerClient.KEY_CLOZE_NUMBER, 0)
    val cloze = if (clozeNumber > 0) {
        val labels = map.getStringArray(DataLayerClient.KEY_EXTRA_LABELS)?.toList().orEmpty()
        val values = map.getStringArray(DataLayerClient.KEY_EXTRA_VALUES)?.toList().orEmpty()
        ClozeCard(
            content = map.getString(DataLayerClient.KEY_CLOZE_CONTENT, ""),
            clozeNumber = clozeNumber,
            extras = labels.zip(values),
            modelName = map.getString(DataLayerClient.KEY_MODEL_NAME, "")
        )
    } else null
    val occlusion = map.getString(Wire.KEY_OCC_IMAGE)?.takeIf { it.isNotEmpty() }?.let { image ->
        val labels = map.getStringArray(Wire.KEY_OCC_EXTRA_LABELS)?.toList().orEmpty()
        val values = map.getStringArray(Wire.KEY_OCC_EXTRA_VALUES)?.toList().orEmpty()
        OcclusionCard(
            image = image,
            shapes = map.getString(Wire.KEY_OCC_SHAPES, ""),
            clozeNumber = map.getInt(Wire.KEY_OCC_CLOZE, 0),
            questionMask = map.getString(Wire.KEY_OCC_QUESTION_MASK),
            answerMask = map.getString(Wire.KEY_OCC_ANSWER_MASK),
            header = map.getString(Wire.KEY_OCC_HEADER, ""),
            extras = labels.zip(values),
            imageWidth = map.getInt(Wire.KEY_OCC_IMAGE_WIDTH, 0),
            imageHeight = map.getInt(Wire.KEY_OCC_IMAGE_HEIGHT, 0)
        )
    }
    return CardData(
        noteId = map.getLong(DataLayerClient.KEY_NOTE_ID),
        cardOrd = map.getInt(DataLayerClient.KEY_CARD_ORD),
        question = map.getString(DataLayerClient.KEY_QUESTION, ""),
        answer = map.getString(DataLayerClient.KEY_ANSWER, ""),
        buttonCount = map.getInt(DataLayerClient.KEY_BUTTON_COUNT),
        nextReviewTimes = map.getStringArray(DataLayerClient.KEY_NEXT_REVIEW_TIMES)?.toList()
            ?: emptyList(),
        cloze = cloze,
        occlusion = occlusion
    )
}
