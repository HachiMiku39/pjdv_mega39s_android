package org.pjdv.android

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class SelectedXci(val uri: Uri, val name: String, val catalog: XciCatalog, val remembered: Boolean)

class GameFilesModel(application: Application) : AndroidViewModel(application) {
    private var generation = 0L
    private var work: Job? = null
    private val prefs = application.getSharedPreferences("game_files", 0)
    private val resolver = application.contentResolver
    internal var current by mutableStateOf<SelectedXci?>(null)
        private set
    internal var reading by mutableStateOf(false)
        private set
    internal var error by mutableStateOf<Int?>(null)
        private set
    private val coreRoot = EdenGameActivity.root(application)
    internal var keysReady by mutableStateOf(java.io.File(coreRoot, "keys/prod.keys").isFile)
        private set
    internal var importingKeys by mutableStateOf(false)
        private set
    internal var keyError by mutableStateOf(false)
        private set

    internal fun importKeys(uri: Uri) {
        if (importingKeys) return
        importingKeys = true
        keyError = false
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val input = resolver.openInputStream(uri) ?: throw IOException()
                    input.use { source ->
                        EdenDiagnosticRun.acquireOrdinary(coreRoot).use { GameKeyStore.install(coreRoot, source) }
                    }
                }
                keysReady = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                keyError = true
            } finally {
                importingKeys = false
            }
        }
    }

    init {
        prefs.getString("xci", null)?.let { inspect(Uri.parse(it), restoring = true) }
    }

    internal fun inspect(uri: Uri, restoring: Boolean = false) {
        work?.cancel()
        val request = ++generation
        current = null
        reading = true
        error = null
        work = viewModelScope.launch {
            try {
                val (name, catalog) = withContext(Dispatchers.IO) {
                    val descriptor = resolver.openFileDescriptor(uri, "r") ?: throw IOException()
                    val catalog = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
                        XciCatalog.inspect(it.channel)
                    }
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "XCI"
                    name to catalog
                }
                if (request == generation) current = SelectedXci(uri, name, catalog, restoring || remember(uri))
            } catch (e: CancellationException) {
                throw e
            } catch (e: XciCatalog.Invalid) {
                error = R.string.xci_invalid
            } catch (e: Exception) {
                error = R.string.xci_unreadable
            } finally {
                if (request == generation) reading = false
            }
        }
    }

    private fun remember(uri: Uri): Boolean {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        try {
            resolver.takePersistableUriPermission(uri, flags)
        } catch (e: SecurityException) {
            return false
        }
        val old = prefs.getString("xci", null)
        prefs.edit { putString("xci", uri.toString()) }
        if (old != null && old != uri.toString()) {
            try {
                resolver.releasePersistableUriPermission(Uri.parse(old), flags)
            } catch (_: SecurityException) {
                // A disconnected provider may already have revoked the previous document.
            }
        }
        return true
    }
}

@Composable
internal fun GameFilesScreen(request: GameFileRequest?, onOpened: (GameFileRequest) -> Unit,
    session: PreviewSession, guest: GuestLaunchModel, model: GameFilesModel = viewModel(), mods: GameModModel = viewModel()) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) model.inspect(it)
    }
    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) model.importKeys(it)
    }
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) mods.installFont(it)
    }
    val context = LocalContext.current
    val settings = remember(context) { context.getSharedPreferences("play_settings", 0) }
    var renderMode by remember(settings) { mutableStateOf(GameRenderMode.read(settings)) }
    var scopedFont by remember(settings) { mutableStateOf(settings.getBoolean("scoped_font", true)) }
    var autoPlay by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val catalog = remember { BringIntoViewRequester() }
    val movie = remember { BringIntoViewRequester() }
    LaunchedEffect(request) {
        if (request != null) {
            withFrameNanos { }
            when (request.kind) {
                GameFileKind.Xci -> scroll.scrollTo(0)
                GameFileKind.Catalog -> catalog.bringIntoView(Rect(0f, 0f, 1f, 1f))
                GameFileKind.Movie -> movie.bringIntoView()
            }
            onOpened(request)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.game_files), style = MaterialTheme.typography.headlineSmall)
        Button(onClick = { model.current?.let {
            if (autoPlay) EdenGameActivity.startAutoPlay(context, it.uri, renderMode, scopedFont)
            else EdenGameActivity.start(context, it.uri, renderMode, scopedFont)
            autoPlay = false
        } },
            enabled = model.current != null && model.keysReady && !model.reading && !model.importingKeys && !mods.busy,
            modifier = Modifier.testTag("pjdv_play_game")) {
            Text(stringResource(R.string.core_play_game))
        }
        Text(stringResource(R.string.xci_hint))
        Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !model.reading,
            modifier = Modifier.testTag("pjdv_choose_xci")) {
            Text(stringResource(R.string.choose_xci))
        }
        if (model.reading) CircularProgressIndicator()
        model.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        Button(onClick = { keyPicker.launch(arrayOf("*/*")) }, enabled = !model.importingKeys,
            modifier = Modifier.testTag("pjdv_choose_keys")) {
            Text(stringResource(if (model.keysReady) R.string.core_replace_keys else R.string.core_choose_keys))
        }
        if (model.keyError) Text(stringResource(R.string.core_keys_error), color = MaterialTheme.colorScheme.error)
        RenderModePicker(renderMode) { mode ->
            mode.save(settings)
            renderMode = mode
        }
        OutlinedButton(onClick = { VirtualPadEditorActivity.open(context) },
            modifier = Modifier.testTag("pjdv_pad_editor")) {
            Text(stringResource(R.string.pad_edit_layout))
        }
        Text(stringResource(R.string.core_experiments), style = MaterialTheme.typography.titleMedium)
        OutlinedButton(enabled = !mods.busy, onClick = {
            fontPicker.launch(arrayOf("application/zip","application/x-zip-compressed","application/octet-stream"))
        }) { Text(stringResource(R.string.core_font_zip)) }
        mods.fontError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        mods.fontLanguage?.let { Text(stringResource(R.string.core_font_installed, it)) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.core_font), Modifier.weight(1f))
            Switch(checked = scopedFont, onCheckedChange = { value ->
                scopedFont = value
                settings.edit { putBoolean("scoped_font", value) }
            })
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.core_autoplay), Modifier.weight(1f))
            Switch(checked = autoPlay, onCheckedChange = { autoPlay = it })
        }
        if (autoPlay) Text(stringResource(R.string.core_autoplay_hint), style = MaterialTheme.typography.bodySmall)
        model.current?.let { selected ->
            Surface(Modifier.fillMaxWidth().testTag("pjdv_xci_ready"),
                shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(selected.name, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.xci_summary,
                        Formatter.formatFileSize(context, selected.catalog.imageBytes),
                        selected.catalog.directoryBytesRead))
                    selected.catalog.partitions.forEach {
                        Text(stringResource(R.string.xci_partition, it.name, it.files, it.ncas))
                    }
                    if (!selected.remembered) Text(stringResource(R.string.xci_temporary))
                }
            }
        }
        EdenModulePanel()
        Box(Modifier.bringIntoViewRequester(catalog)) { SongLibraryPanel() }
        Box(Modifier.bringIntoViewRequester(movie)) { GameMediaPanel() }
        OutlinedButton(onClick = { diagnostics = !diagnostics }) { Text(stringResource(R.string.core_dev_tools)) }
        if (diagnostics) {
            ShaderProgress(session.diagnostics)
            GuestLaunchPanel(session, guest)
        }
    }
}

@Composable
private fun RenderModePicker(mode: GameRenderMode, onChange: (GameRenderMode) -> Unit) {
    Text(stringResource(R.string.game_resolution), style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (height in listOf(0, 720, 1080)) {
            FilterChip(selected = height == mode.height, onClick = {
                onChange(GameRenderMode.entries.first { it.height == height && it.fps == mode.fps })
            }, modifier = Modifier.testTag("pjdv_resolution_$height"),
                label = { Text(if (height == 0) stringResource(R.string.game_resolution_native) else "${height}p") })
        }
    }
    Text(stringResource(R.string.game_frame_target), style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (fps in listOf(30, 60)) {
            val option = GameRenderMode.entries.first { it.height == mode.height && it.fps == fps }
            FilterChip(selected = option == mode, onClick = { onChange(option) },
                modifier = Modifier.testTag("pjdv_target_$fps"), label = {
                    Text(if (option.experimental) stringResource(R.string.game_fps_experimental, fps) else "$fps FPS")
                })
        }
    }
}
