package com.ankiwear.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ankiwatch.core.Link
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Phone companion screen: shows whether everything the watch needs is in place (AnkiDroid,
 * its permission, a connected watch) and the decks the watch will see. Reviewing itself
 * happens on the watch, via [WearListenerService].
 */
class MainActivity : ComponentActivity() {

    private lateinit var ankiHelper: AnkiDroidHelper
    private lateinit var dataLayerManager: DataLayerManager
    private lateinit var exchangeLog: ExchangeLog
    private lateinit var answerSync: AnswerSync

    // Answers seen queued on the previous check. One still queued a check later means the
    // listener service didn't get to it (Android may keep it asleep): apply it from here.
    private var lastQueued = emptySet<String>()
    @Volatile
    private var syncing = false

    private var uiState by mutableStateOf(PhoneUiState())

    private lateinit var mediaLibrary: MediaLibrary

    /** Picks an Anki export (.apkg/.colpkg) to take the images from. */
    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importImages(uri)
    }

    /** Picks AnkiDroid's folder (when it is in shared storage) to read images from live. */
    private val folderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) linkFolder(uri)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        uiState = uiState.copy(permissionGranted = granted)
        if (granted) refreshDecks()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ankiHelper = AnkiDroidHelper(this)
        dataLayerManager = DataLayerManager(this)
        exchangeLog = ExchangeLog(this)
        answerSync = AnswerSync(ankiHelper, dataLayerManager, AnswerDedupeStore(this), exchangeLog)
        mediaLibrary = MediaLibrary(this)
        refreshImages()

        setContent {
            MaterialTheme {
                PhoneScreen(
                    state = uiState,
                    currentVersion = BuildConfig.VERSION_NAME,
                    images = ImageActions(
                        onImport = { importLauncher.launch(arrayOf("*/*")) },
                        onLinkFolder = { folderLauncher.launch(null) },
                        onUnlinkFolder = { unlinkFolder() },
                        onClear = { clearImages() }
                    )
                )
            }
        }

        // The image import belongs to the app, not to this screen: show it running, then how it went.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ImageImports.running.collect { running ->
                        uiState = uiState.copy(importing = running)
                        if (running) uiState = uiState.copy(imagesMessage = "Taking the images out of the export…")
                    }
                }
                launch {
                    ImageImports.finished.collect { done ->
                        if (done != null && ImageImports.consume(done)) refreshImages(done.message)
                    }
                }
            }
        }

        // Keep the watch row live while this screen is open, so installing or opening the
        // watch app (or reconnecting Bluetooth) shows up without reopening the phone app.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    // Query first, then copy the state as it is now: copying before the
                    // suspending call could write back a deck list replaced meanwhile.
                    val link = dataLayerManager.watchLink()
                    val queued = try {
                        dataLayerManager.pendingAnswers().map { it.first.toString() }.toSet()
                    } catch (e: Exception) {
                        emptySet()
                    }
                    if (!syncing && queued.any { it in lastQueued }) {
                        syncing = true
                        launch(Dispatchers.IO) {
                            try {
                                answerSync.run()
                            } finally {
                                syncing = false
                            }
                        }
                    }
                    lastQueued = queued
                    uiState = uiState.copy(
                        watchLink = link,
                        lastExchange = exchangeLog.summary(),
                        gradeHistory = exchangeLog.gradeLines().take(5),
                        queuedGrades = queued.size
                    )
                    delay(WATCH_CHECK_INTERVAL_MS)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checkStateAndRefresh()
    }

    private fun checkStateAndRefresh() {
        val installed = ankiHelper.isAnkiDroidInstalled()
        val hasPermission = ankiHelper.hasPermission()

        uiState = uiState.copy(
            ankiDroidInstalled = installed,
            permissionGranted = hasPermission
        )

        if (!installed) return

        if (!hasPermission) {
            permissionLauncher.launch(AnkiDroidHelper.READ_WRITE_PERMISSION)
            return
        }

        refreshDecks()
    }

    private fun refreshDecks() {
        lifecycleScope.launch {
            val decks = withContext(Dispatchers.IO) { ankiHelper.getDecks() }
            uiState = uiState.copy(decks = decks)
        }
    }

    private fun refreshImages(message: String? = uiState.imagesMessage) {
        val folder = mediaLibrary.linkedFolder
        uiState = uiState.copy(
            linkedFolder = folder?.let { uri ->
                runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri).substringAfter(':') }.getOrNull() ?: "linked"
            },
            imagesMessage = message
        )
        // Counting thousands of files is slow: off the main thread.
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) { mediaLibrary.importedCount() }
            uiState = uiState.copy(importedImages = count)
        }
    }

    private fun importImages(uri: android.net.Uri) {
        // The app's context, not this screen's: the import outlives a screen turned meanwhile.
        val app = applicationContext
        val started = ImageImports.start {
            val library = MediaLibrary(app)
            val report = MediaImport(library.importedDir).run {
                app.contentResolver.openInputStream(uri) ?: throw java.io.IOException("The file can't be opened.")
            }
            // Prepared copies may be of older versions of these files.
            library.clearPrepared()
            val mb = report.bytes / (1024 * 1024)
            "Imported ${report.images} image${if (report.images == 1) "" else "s"} ($mb MB)" +
                if (report.skipped > 0) "; ${report.skipped} skipped (not images, or too large)." else "."
        }
        if (!started) refreshImages("An import is already running.")
    }

    private fun linkFolder(uri: android.net.Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            refreshImages("That folder can't be kept: pick it again.")
            return
        }
        mediaLibrary.linkedFolder?.let { old ->
            if (old != uri) runCatching { contentResolver.releasePersistableUriPermission(old, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        mediaLibrary.linkedFolder = uri
        mediaLibrary.clearPrepared()
        refreshImages("Linked. Cards' images are read from this folder's collection.media.")
    }

    private fun unlinkFolder() {
        mediaLibrary.linkedFolder?.let { old ->
            runCatching { contentResolver.releasePersistableUriPermission(old, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        mediaLibrary.linkedFolder = null
        mediaLibrary.clearPrepared()
        refreshImages("Folder unlinked.")
    }

    private fun clearImages() {
        if (ImageImports.running.value) return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { mediaLibrary.clearImported() }
            refreshImages("Imported images removed.")
        }
    }

    private companion object {
        const val WATCH_CHECK_INTERVAL_MS = 3_000L
    }
}

data class PhoneUiState(
    val ankiDroidInstalled: Boolean = false,
    val permissionGranted: Boolean = false,
    /** Null until the first check has finished. */
    val watchLink: Link.Status? = null,
    /** The watch's last request and what the phone did with it; null if it never asked. */
    val lastExchange: String? = null,
    /** Grades from the watch waiting to go into AnkiDroid. */
    val queuedGrades: Int = 0,
    /** How the latest batches of grades from the watch went, newest first. */
    val gradeHistory: List<String> = emptyList(),
    val decks: List<DeckData> = emptyList(),
    /** Images imported from an Anki export. */
    val importedImages: Int = 0,
    /** The linked AnkiDroid folder's path, if one is linked. */
    val linkedFolder: String? = null,
    val imagesMessage: String? = null,
    val importing: Boolean = false
)

/** What the Images section's buttons do. */
class ImageActions(
    val onImport: () -> Unit = {},
    val onLinkFolder: () -> Unit = {},
    val onUnlinkFolder: () -> Unit = {},
    val onClear: () -> Unit = {}
)

/** Where the watch's images come from, and the buttons to set that up. */
@Composable
fun ImagesSection(state: PhoneUiState, actions: ImageActions) {
    Card(modifier = Modifier.fillMaxWidth(), elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("Images for the watch", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(4.dp))
            val sources = buildList {
                if (state.importedImages > 0) add("${state.importedImages} imported")
                state.linkedFolder?.let { add("folder: $it") }
            }
            Text(
                text = if (sources.isEmpty()) {
                    "None yet. AnkiDroid keeps its images where other apps can't read them, so give " +
                        "AnkiWatch a copy: in AnkiDroid, export your decks with \"Include media\" and " +
                        "\"Support older Anki versions\" ticked, then tap Import below."
                } else "Images from: " + sources.joinToString(" · ") +
                    // A linked folder is read live; imported images are only those of that export.
                    if (state.linkedFolder == null) ". Images of cards you add later come with your next import." else "",
                style = MaterialTheme.typography.bodySmall
            )
            state.imagesMessage?.let {
                Spacer(modifier = Modifier.height(4.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions.onImport, enabled = !state.importing) {
                    Text(if (state.importing) "Importing…" else "Import export file")
                }
                if (state.linkedFolder == null) {
                    OutlinedButton(onClick = actions.onLinkFolder, enabled = !state.importing) { Text("Link folder") }
                } else {
                    OutlinedButton(onClick = actions.onUnlinkFolder, enabled = !state.importing) { Text("Unlink folder") }
                }
            }
            if (state.importedImages > 0) {
                TextButton(onClick = actions.onClear, enabled = !state.importing) { Text("Remove imported images") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneScreen(state: PhoneUiState, currentVersion: String = "", images: ImageActions = ImageActions()) {
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("AnkiWatch Phone") })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
        ) {
            StatusRow(
                label = "AnkiDroid",
                ok = state.ankiDroidInstalled,
                detail = if (state.ankiDroidInstalled) "Installed" else "Not installed"
            )
            StatusRow(
                label = "Permission",
                ok = state.permissionGranted,
                detail = if (state.permissionGranted) "Granted" else "Not granted"
            )
            StatusRow(
                label = "Watch",
                ok = state.watchLink?.state == Link.State.READY,
                detail = Link.phoneRow(state.watchLink)
            )
            if (currentVersion.isNotEmpty()) {
                StatusRow(label = "Version", ok = true, detail = currentVersion)
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = Link.phoneHint(state.watchLink),
                style = MaterialTheme.typography.bodySmall,
                color = if (state.watchLink == null || state.watchLink.state == Link.State.READY) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
            Spacer(modifier = Modifier.height(8.dp))
            // Shows whether the watch's requests reach this phone, and how they ended.
            Text(
                text = "Last watch request: " + (state.lastExchange ?: "none yet (the watch hasn't asked this phone for anything)"),
                style = MaterialTheme.typography.bodySmall
            )
            if (state.gradeHistory.isNotEmpty()) {
                // So the user can see each session's grades went in (or why some didn't).
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = "Grades from the watch", style = MaterialTheme.typography.labelLarge)
                for (line in state.gradeHistory) {
                    Text(text = line, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (state.queuedGrades > 0) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Grades from the watch going into AnkiDroid: ${state.queuedGrades}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            ImagesSection(state, images)
            Spacer(modifier = Modifier.height(16.dp))

            if (state.decks.isNotEmpty()) {
                Text(
                    text = "Decks",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn {
                    items(state.decks) { deck ->
                        DeckCard(deck)
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
            } else if (state.permissionGranted) {
                Text(
                    text = "No decks found. Make sure AnkiDroid has decks with due cards.",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

@Composable
fun StatusRow(label: String, ok: Boolean, detail: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = detail,
            style = MaterialTheme.typography.bodyMedium,
            color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )
    }
}

@Composable
fun DeckCard(deck: DeckData) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = deck.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("New: ${deck.newCount}", style = MaterialTheme.typography.bodySmall)
                Text("Learn: ${deck.learnCount}", style = MaterialTheme.typography.bodySmall)
                Text("Review: ${deck.reviewCount}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
