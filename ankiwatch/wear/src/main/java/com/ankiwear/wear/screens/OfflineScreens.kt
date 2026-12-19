package com.ankiwear.wear.screens

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.ListHeader
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.ankiwatch.core.DeckPath
import com.ankiwatch.core.OfflineQueue
import com.ankiwatch.core.PackCard
import com.ankiwear.wear.offline.Download
import com.ankiwear.wear.offline.OfflineStore
import com.ankiwear.wear.offline.toCardData
import kotlinx.coroutines.launch

/** Test tags for the offline screens. */
object OfflineTags {
    const val LIST = "offline-list"
    const val SYNC = "offline-sync"
    const val DOWNLOAD = "offline-download"
    const val VOICE = "offline-voice"
    const val DOWNLOAD_STATUS = "offline-download-status"
    const val WAIT = "offline-wait"
    const val SHOW_NOW = "offline-show-now"
    const val DONE = "offline-done"
    fun pack(deckId: Long) = "offline-pack-$deckId"
    fun remove(deckId: Long) = "offline-remove-$deckId"
    fun refresh(deckId: Long) = "offline-refresh-$deckId"
    const val REFRESH_ALL = "offline-refresh-all"
    const val DECK = "offline-deck"
    const val PICTURES = "offline-pictures"
    /** The line naming the decks a downloaded deck sits in. */
    fun parents(deckId: Long) = "offline-parents-$deckId"
}

/**
 * Decks downloaded for reviewing without the phone, whether the grades given from them have
 * reached the phone yet, and the way to download another deck.
 */
@Composable
fun OfflineScreen(
    packs: List<OfflineStore.Summary>,
    pendingGrades: Int,
    download: Download,
    phoneReachable: Boolean,
    now: Long,
    onReview: (OfflineStore.Summary) -> Unit,
    onDownload: () -> Unit,
    onRemove: (OfflineStore.Summary) -> Unit,
    onDismissDownload: () -> Unit,
    /** Download by saying the deck's name; null hides it. */
    onVoice: (() -> Unit)? = null,
    /** Downloads these decks again, fresh from AnkiDroid; null hides Refresh. */
    onRefresh: ((List<OfflineStore.Summary>) -> Unit)? = null,
    /** Decks being downloaded again or queued to be: not opened until the fresh one is in. */
    busy: Set<Long> = emptySet(),
    /** Pictures the downloads show that neither the watch nor the phone has. */
    picturesNotOnPhone: Int = 0
) {
    val listState = rememberScalingLazyListState()
    var confirmRemove by remember { mutableStateOf<Long?>(null) }
    // Each deck's own name, and above it the decks it sits in: enough of them to tell apart
    // subdecks that share a name ("00 Covered" under several topics).
    val parents = remember(packs) {
        packs.map { it.deckId }.zip(DeckPath.parentLabels(packs.map { it.deckName })).toMap()
    }
    // As a deck list shows them, so the subdecks of one topic sit together.
    val sorted = remember(packs) { packs.sortedWith(compareBy(DeckPath.order) { it.deckName }) }
    val canDownload = phoneReachable && pendingGrades == 0 && download !is Download.Waiting
    ScalingLazyColumn(modifier = Modifier.fillMaxSize().testTag(OfflineTags.LIST), state = listState) {
        item {
            ListHeader { Text("Offline", style = MaterialTheme.typography.title3) }
        }
        item {
            val text = when {
                pendingGrades > 0 -> "${grades(pendingGrades)} waiting for your phone"
                packs.any { it.answers > 0 } -> "All grades are in AnkiDroid"
                else -> "Review a downloaded deck without your phone"
            }
            Text(
                text = text,
                fontSize = 12.sp,
                color = if (pendingGrades > 0) MaterialTheme.colors.secondary else MaterialTheme.colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp)
                    .testTag(OfflineTags.SYNC)
            )
        }
        if (picturesNotOnPhone > 0) item {
            Text(
                text = "${if (picturesNotOnPhone == 1) "1 picture isn't" else "$picturesNotOnPhone pictures aren't"} on the phone. " +
                    "Import a new export in the phone app, then open this screen again.",
                fontSize = 11.sp,
                color = MaterialTheme.colors.secondary,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp)
                    .testTag(OfflineTags.PICTURES)
            )
        }
        if (download !is Download.Idle) {
            item { DownloadStatus(download, now, onDismissDownload) }
        }
        items(sorted, key = { it.deckId }) { pack ->
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                val refreshing = pack.deckId in busy
                Chip(
                    onClick = { onReview(pack) },
                    enabled = !refreshing,
                    colors = ChipDefaults.primaryChipColors(),
                    label = { Text(DeckPath.leaf(pack.deckName), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = {
                        Column {
                            parents[pack.deckId]?.let { above ->
                                // Two lines: cut at the end, one would lose the nearest deck, the one that tells it apart.
                                Text(above, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag(OfflineTags.parents(pack.deckId)))
                            }
                            Text(
                                when {
                                    refreshing -> "Refreshing…"
                                    pack.remaining == 0 -> "done · ${age(now - pack.createdAt)}"
                                    else -> "${pack.remaining} left · ${age(now - pack.createdAt)}"
                                },
                                maxLines = 1
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(OfflineTags.pack(pack.deckId))
                )
                ChipRow {
                    if (onRefresh != null) {
                        // Today's due cards in place of these, once the grades given here are in AnkiDroid.
                        CompactChip(
                            onClick = { onRefresh(listOf(pack)) },
                            enabled = canDownload,
                            colors = ChipDefaults.secondaryChipColors(),
                            label = { Text("Refresh", fontSize = 11.sp, maxLines = 1) },
                            modifier = Modifier.testTag(OfflineTags.refresh(pack.deckId))
                        )
                    }
                    CompactChip(
                        onClick = {
                            if (confirmRemove == pack.deckId) {
                                confirmRemove = null
                                onRemove(pack)
                            } else {
                                confirmRemove = pack.deckId
                            }
                        },
                        colors = ChipDefaults.secondaryChipColors(),
                        label = {
                            Text(if (confirmRemove == pack.deckId) "Tap again to remove" else "Remove", fontSize = 11.sp, maxLines = 1)
                        },
                        modifier = Modifier.testTag(OfflineTags.remove(pack.deckId))
                    )
                }
            }
        }
        if (onRefresh != null && packs.size >= 2) item {
            Chip(
                onClick = { onRefresh(sorted) },
                enabled = canDownload,
                colors = ChipDefaults.secondaryChipColors(),
                label = { Text("Refresh all ${packs.size}", maxLines = 1) },
                secondaryLabel = { Text("Today's cards for each", maxLines = 1) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .testTag(OfflineTags.REFRESH_ALL)
            )
        }
        if (onVoice != null) item {
            Chip(
                onClick = onVoice,
                enabled = canDownload,
                colors = ChipDefaults.primaryChipColors(),
                label = { Text("\uD83C\uDFA4 Say a deck", maxLines = 1) },
                secondaryLabel = { Text("Like \u201cprelims DPSP\u201d", maxLines = 1) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .testTag(OfflineTags.VOICE)
            )
        }
        item {
            Chip(
                onClick = onDownload,
                enabled = canDownload,
                colors = ChipDefaults.secondaryChipColors(),
                label = { Text("Download a deck", maxLines = 1) },
                secondaryLabel = {
                    Text(
                        text = when {
                            !phoneReachable -> "Needs your phone nearby"
                            pendingGrades > 0 -> "Once your grades reach the phone"
                            else -> "While your phone is near"
                        },
                        maxLines = 2
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .testTag(OfflineTags.DOWNLOAD)
            )
        }
        item {
            Text(
                text = "Download a deck while your phone is near, then review it anywhere. " +
                    "Your grades go into AnkiDroid when the phone is back.",
                fontSize = 10.sp,
                color = MaterialTheme.colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
            )
        }
    }
}

@Composable
private fun DownloadStatus(download: Download, now: Long, onDismiss: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .testTag(OfflineTags.DOWNLOAD_STATUS)
    ) {
        when (download) {
            is Download.Waiting -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    val more = if (download.queued > 0) " (${download.queued} more after it)" else ""
                    Text("Getting ${DeckPath.short(download.deckName)}…$more", fontSize = 12.sp, maxLines = 3)
                }
                if (now - download.since > SLOW_DOWNLOAD_MS) {
                    Text(
                        "Still waiting. Keep the phone close.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colors.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    CompactChip(onClick = onDismiss, label = { Text("Stop waiting", fontSize = 11.sp) })
                }
            }
            is Download.Ready -> Text(
                "${DeckPath.short(download.summary.deckName)}: ${cards(download.summary.total)} ready",
                fontSize = 12.sp,
                color = MaterialTheme.colors.primary,
                textAlign = TextAlign.Center
            )
            is Download.Failed -> {
                Text(download.message, fontSize = 11.sp, color = MaterialTheme.colors.error, textAlign = TextAlign.Center)
                CompactChip(onClick = onDismiss, label = { Text("OK", fontSize = 11.sp) })
            }
            Download.Idle -> Unit
        }
    }
}

/**
 * Reviews a downloaded deck without the phone, in the order [OfflineQueue] decides. Each
 * answer goes to [onAnswered] after the queue has taken it, to be stored and sent.
 * [clock] (epoch millis) and [tickMs], how often a waiting screen looks at it again, are
 * there for tests.
 */
@Composable
fun OfflineReviewScreen(
    queue: OfflineQueue,
    pendingGrades: Int = 0,
    focusMode: Boolean = true,
    onFocusModeChange: (Boolean) -> Unit = {},
    clock: () -> Long = { System.currentTimeMillis() },
    tickMs: Long = 15_000,
    /** The last answer here is still held, so it can be taken back. */
    canUndo: Boolean = false,
    /** Takes the held answer back; false if it had already gone out. */
    onUndo: suspend () -> Boolean = { false },
    /** The review went back one answer: store where it now stands. */
    onUndone: () -> Unit = {},
    onAnswered: (card: PackCard, ease: Int, timeTakenMs: Long) -> Unit,
    onExit: () -> Unit
) {
    var answers by remember(queue) { mutableIntStateOf(queue.state.answers) }
    var now by remember(queue) { mutableLongStateOf(clock()) }
    var early by remember(queue) { mutableStateOf<OfflineQueue.Next.Show?>(null) }
    val next = remember(queue, answers, now, early) { early ?: queue.next(now) }
    // Where the review stood before the last answer, for Undo.
    var before by remember(queue) { mutableStateOf<OfflineQueue.State?>(null) }
    // And the card it was on: Undo brings exactly that one back, whatever has come due since.
    var beforeShown by remember(queue) { mutableStateOf<OfflineQueue.Next.Show?>(null) }
    val scope = rememberCoroutineScope()
    val undo: (() -> Unit)? = if (canUndo && before != null) {
        {
            scope.launch {
                val previous = before ?: return@launch
                val shown = beforeShown
                if (onUndo()) {
                    queue.restore(previous)
                    before = null
                    beforeShown = null
                    early = shown
                    now = clock()
                    answers = queue.state.answers
                    onUndone()
                }
            }
            Unit
        }
    } else null

    when (next) {
        is OfflineQueue.Next.Show -> {
            val card = next.card
            ReviewScreen(
                card = remember(card, answers) { card.toCardData(queue.labels(card.key)) },
                // The count first: on a round screen the end of a long deck name is what gets cut.
                header = "${queue.remaining} left · ${DeckPath.short(queue.pack.deckName)}",
                revisionKey = "offline:$answers",
                focusMode = focusMode,
                onFocusModeChange = onFocusModeChange,
                onUndo = undo,
                onAnswer = { _, _, ease, timeTaken ->
                    val at = clock()
                    before = queue.state
                    beforeShown = next
                    queue.answer(card.key, ease, at)
                    onAnswered(card, ease, timeTaken)
                    early = null
                    now = at
                    answers++
                },
                onFinished = onExit
            )
        }
        is OfflineQueue.Next.Wait -> {
            Ticker(tickMs) { now = clock() }
            OfflineWaitScreen(
                deckName = queue.pack.deckName,
                waitMs = next.until - now,
                waiting = next.count,
                onShowNow = { early = queue.showNow() },
                onBack = onExit
            )
        }
        OfflineQueue.Next.Finished -> OfflineDoneScreen(pendingGrades = pendingGrades, onBack = onExit, onUndo = undo, deckName = queue.pack.deckName)
    }
}

/**
 * Calls [onTick] every [periodMs] while on screen. A main-thread Handler rather than a
 * coroutine loop: it never keeps a UI test from going idle.
 */
@Composable
private fun Ticker(periodMs: Long, onTick: () -> Unit) {
    val current by rememberUpdatedState(onTick)
    DisposableEffect(periodMs) {
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                current()
                handler.postDelayed(this, periodMs)
            }
        }
        handler.postDelayed(tick, periodMs)
        onDispose { handler.removeCallbacks(tick) }
    }
}

/** Which deck a review screen is about: "Geography › 00 Covered". */
@Composable
private fun DeckLine(deckName: String) {
    Text(
        DeckPath.short(deckName),
        fontSize = 12.sp,
        color = MaterialTheme.colors.onSurfaceVariant,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(bottom = 4.dp).testTag(OfflineTags.DECK)
    )
}

/** Only cards in a learning step are left, none due yet. */
@Composable
fun OfflineWaitScreen(waitMs: Long, waiting: Int, onShowNow: () -> Unit, onBack: () -> Unit, deckName: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .testTag(OfflineTags.WAIT),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        deckName?.let { DeckLine(it) }
        Text("Next card in ${minutes(waitMs)}", style = MaterialTheme.typography.title3, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(
            "${cards(waiting)} still learning",
            fontSize = 12.sp,
            color = MaterialTheme.colors.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(10.dp))
        Chip(
            onClick = onShowNow,
            colors = ChipDefaults.primaryChipColors(),
            label = { Text("Show it now", maxLines = 1) },
            modifier = Modifier.testTag(OfflineTags.SHOW_NOW)
        )
        Spacer(Modifier.height(4.dp))
        CompactChip(onClick = onBack, label = { Text("Back", fontSize = 11.sp) })
    }
}

@Composable
fun OfflineDoneScreen(pendingGrades: Int, onBack: () -> Unit, onUndo: (() -> Unit)? = null, deckName: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .testTag(OfflineTags.DONE),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        deckName?.let { DeckLine(it) }
        Text("Done!", style = MaterialTheme.typography.title2, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(
            if (pendingGrades > 0) "${grades(pendingGrades)} go into AnkiDroid when your phone is back."
            else "All downloaded cards are done.",
            fontSize = 12.sp,
            color = MaterialTheme.colors.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        Chip(onClick = onBack, colors = ChipDefaults.primaryChipColors(), label = { Text("Back", maxLines = 1) })
        if (onUndo != null) {
            Spacer(Modifier.height(6.dp))
            CompactChip(
                onClick = onUndo,
                colors = ChipDefaults.secondaryChipColors(),
                label = { Text("↶ Undo last answer", fontSize = 11.sp, maxLines = 1) },
                modifier = Modifier.testTag(ReviewTags.UNDO)
            )
        }
    }
}

private const val SLOW_DOWNLOAD_MS = 60_000L

private fun cards(n: Int) = if (n == 1) "1 card" else "$n cards"
private fun grades(n: Int) = if (n == 1) "1 grade" else "$n grades"

/** "under a minute", "8 min", "1 h 20 min". */
internal fun minutes(ms: Long): String {
    val min = (ms + 59_999) / 60_000
    return when {
        min <= 1 -> "under a minute"
        min < 60 -> "$min min"
        min % 60 == 0L -> "${min / 60} h"
        else -> "${min / 60} h ${min % 60} min"
    }
}

/** How long ago a download was made: "just now", "12 min ago", "3 h ago", "2 days ago". */
internal fun age(ms: Long): String {
    val min = ms / 60_000
    return when {
        min < 1 -> "just now"
        min < 60 -> "$min min ago"
        min < 48 * 60 -> "${min / 60} h ago"
        else -> "${min / (24 * 60)} days ago"
    }
}
