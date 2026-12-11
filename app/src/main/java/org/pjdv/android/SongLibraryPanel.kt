package org.pjdv.android

import android.app.Application
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.*
import java.io.IOException

private data class CatalogFile(val uri: Uri, val display: String)
private data class Entry(val id: String, val name: String, val directory: Boolean)
internal data class SongLibrary(val source: String, val songs: List<DivaSongCatalog.Song>)

private fun ContentResolver.nameOf(uri: Uri, signal: CancellationSignal): String =
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: "pv_db.txt"

// Traverse only the game's fixed directory layout, including its optional wrapper folders.
// Some providers use opaque document IDs; every child lookup uses the provider's returned ID.
private fun ContentResolver.gameCatalog(tree: Uri, signal: CancellationSignal): CatalogFile {
    val rootId = DocumentsContract.getTreeDocumentId(tree)
    val root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
    fun children(id: String): List<Entry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return query(uri, projection, null, null, null, signal)?.use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    signal.throwIfCanceled()
                    if (size >= 4096) throw IOException()
                    add(Entry(rows.getString(0), rows.getString(1) ?: "", rows.getString(2) == Document.MIME_TYPE_DIR))
                }
            }
        } ?: throw IOException()
    }
    fun locate(id: String, path: String, depth: Int): CatalogFile? {
        val entries = children(id)
        val file = entries.singleOrNull { !it.directory && it.name.equals("pv_db.txt", true) }
        if (file != null) return CatalogFile(DocumentsContract.buildDocumentUriUsingTree(tree, file.id), "$path/${file.name}")
        if (depth >= 4) return null
        val dirs = entries.filter { it.directory }
        for (name in listOf("rom_switch", "rom", "romfs", "GameResources")) {
            val dir = dirs.singleOrNull { it.name.equals(name, true) } ?: continue
            locate(dir.id, "$path/${dir.name}", depth + 1)?.let { return it }
        }
        val versions = dirs.filter { it.name.startsWith("MEGA39", true) }
        val version = versions.singleOrNull() ?: return null
        return locate(version.id, "$path/${version.name}", depth + 1)
    }
    return locate(rootId, nameOf(root, signal), 0) ?: throw IOException()
}

internal class SongLibraryModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("song_library", 0)
    private val resolver = application.contentResolver
    private var work: Job? = null
    private var signal: CancellationSignal? = null
    var library by mutableStateOf<SongLibrary?>(null)
        private set
    var reading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    init {
        prefs.getString("uri", null)?.let { load(Uri.parse(it), prefs.getBoolean("tree", false), restoring = true) }
    }

    fun cancel() {
        work?.cancel()
        signal?.cancel()
        signal = null
        reading = false
    }

    fun load(uri: Uri, tree: Boolean, restoring: Boolean = false) {
        cancel()
        val cancellation = CancellationSignal()
        signal = cancellation
        reading = true
        failed = false
        work = viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) {
                    val file = if (tree) resolver.gameCatalog(uri, cancellation)
                        else CatalogFile(uri, resolver.nameOf(uri, cancellation))
                    val descriptor = resolver.openAssetFileDescriptor(file.uri, "r", cancellation) ?: throw IOException()
                    val songs = descriptor.use { asset ->
                        if (asset.length > 32L * 1024 * 1024) throw IOException()
                        asset.createInputStream().use { stream -> DivaSongCatalog.read(stream) { cancellation.isCanceled } }
                    }
                    SongLibrary(file.display, songs)
                }
                if (!restoring) remember(uri, tree)
                library = next
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (!cancellation.isCanceled) failed = true
            } finally {
                if (signal === cancellation) {
                    signal = null
                    reading = false
                }
            }
        }
    }

    private fun remember(uri: Uri, tree: Boolean) {
        val previous = prefs.getString("uri", null)
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val persistent = try {
            resolver.takePersistableUriPermission(uri, flags)
            true
        } catch (_: SecurityException) { false }
        AndroidRomFsMount.setActiveTree(if (tree) uri else null)
        prefs.edit { putString("uri", if (persistent) uri.toString() else null); putBoolean("tree", tree) }
        if (previous != null && previous != uri.toString()) {
            try { resolver.releasePersistableUriPermission(Uri.parse(previous), flags) } catch (_: SecurityException) {}
        }
    }

    override fun onCleared() {
        cancel()
        super.onCleared()
    }
}

private const val PAGE_SIZE = 6

@Composable
internal fun SongLibraryPanel(model: SongLibraryModel = viewModel()) {
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.load(uri, tree = true)
    }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.load(uri, tree = false)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.songs_heading), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.songs_hint), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = { folder.launch(null) }, modifier = Modifier.testTag("pjdv_songs_folder")) {
            Text(stringResource(R.string.songs_folder))
        }
        TextButton(onClick = { file.launch(arrayOf("*/*")) }, modifier = Modifier.testTag("pjdv_songs_file")) {
            Text(stringResource(R.string.songs_file))
        }
        if (model.reading) TextButton(onClick = model::cancel) { Text(stringResource(R.string.songs_cancel)) }
        if (model.failed) Text(stringResource(R.string.songs_error), color = MaterialTheme.colorScheme.error)
        val catalog = model.library ?: return@Column
        Text(stringResource(R.string.songs_source, catalog.songs.size, catalog.source),
            modifier = Modifier.testTag("pjdv_songs_count"))
        var search by rememberSaveable(catalog.source) { mutableStateOf("") }
        var page by rememberSaveable(catalog.source, search) { mutableIntStateOf(0) }
        val songs = remember(catalog, search) {
            val term = search.trim()
            catalog.songs.filter { it.id.contains(term, true) || it.japanese.contains(term, true) || it.english.contains(term, true) }
        }
        OutlinedTextField(search, { search = it }, label = { Text(stringResource(R.string.songs_search)) },
            singleLine = true, modifier = Modifier.fillMaxWidth().testTag("pjdv_songs_search"))
        if (songs.isEmpty()) Text(stringResource(R.string.songs_empty))
        else {
            val last = (songs.size - 1) / PAGE_SIZE
            val current = page.coerceIn(0, last)
            val english = LocalConfiguration.current.locales[0].language == "en"
            val first = current * PAGE_SIZE
            songs.subList(first, minOf(first + PAGE_SIZE, songs.size)).forEach { song ->
                val names = if (english) listOf(song.english, song.japanese) else listOf(song.japanese, song.english)
                Text(song.id + "   " + names.filter { it.isNotBlank() }.distinct().joinToString(" / "))
            }
            if (last > 0) Row {
                TextButton(onClick = { page = current - 1 }, enabled = current > 0) { Text(stringResource(R.string.songs_prev)) }
                TextButton(onClick = { page = current + 1 }, enabled = current < last) { Text(stringResource(R.string.songs_next)) }
            }
        }
    }
}
