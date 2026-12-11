package org.pjdv.android

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.io.IOException

internal class GameModModel(app: Application) : AndroidViewModel(app) {
    private val root = EdenGameActivity.root(app)
    private val store = GameModStore(root.toPath())
    private val resolver = app.contentResolver
    var items by mutableStateOf(emptyList<GameModStore.Item>())
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var fontLanguage by mutableStateOf<String?>(null)
        private set

    var fontError by mutableStateOf<String?>(null)
        private set
    var enabledOnImport by mutableStateOf<String?>(null)
        private set

    init { change { null } }

    private fun change(operation: () -> String?) {
        if (busy) return
        busy = true
        error = null
        enabledOnImport = null
        viewModelScope.launch {
            try {
                val (updated, outcome) = withContext(Dispatchers.IO) {
                    EdenDiagnosticRun.acquireOrdinary(root).use {
                        // An activation conflict leaves the imported package installed and disabled.
                        val result = try { Result.success(operation()) }
                            catch (e: IOException) { Result.failure(e) }
                        store.list() to result
                    }
                }
                items = updated
                enabledOnImport = outcome.getOrThrow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GameModAnalysis.Problem) {
                val messageId = when (e.kind.name) {
                    "NEEDS_CONVERSION" -> R.string.mod_needs_conversion
                    "WINDOWS_ONLY" -> R.string.mod_windows_only
                    "WRONG_TITLE" -> R.string.mod_wrong_title
                    "UNSUPPORTED" -> R.string.mod_unsupported
                    else -> null
                }
                error = messageId?.let { getApplication<Application>().getString(it) } ?: e.localizedMessage
            } catch (e: Exception) {
                error = e.localizedMessage ?: e.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }

    fun install(uri: Uri, folder: Boolean) = change {
        val name = if (folder) {
            GameModDocuments.install(store, getApplication<Application>(), uri)
        } else {
            val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: throw IOException("Cannot read package name")
            GameModDocuments.installZip(store, getApplication<Application>(), uri, displayName)
        }
        store.enable(name, true)
        name
    }

    fun toggle(item: GameModStore.Item) = change {
        store.enable(item.name, !item.enabled)
        null
    }

    fun installFont(uri: Uri) {
        if (busy) return
        busy = true
        fontError = null
        viewModelScope.launch {
            try {
                fontLanguage = withContext(Dispatchers.IO) {
                    EdenDiagnosticRun.acquireOrdinary(root).use {
                        resolver.openInputStream(uri)?.use { EdenFontArchive.install(root, it) }
                            ?: throw IOException("Cannot read ZIP")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fontError = e.localizedMessage ?: e.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun GameModPanel(model: GameModModel) {
    val archive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) model.install(it, folder = false)
    }
    val directory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) model.install(it, folder = true)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.mod_library), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.mod_import_hint), style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !model.busy, modifier = Modifier.testTag("pjdv_mod_zip"),
                onClick = { archive.launch(arrayOf("*/*")) }) {
                Text(stringResource(R.string.mod_choose_zip))
            }
            OutlinedButton(enabled = !model.busy, modifier = Modifier.testTag("pjdv_mod_folder"),
                onClick = { directory.launch(null) }) { Text(stringResource(R.string.mod_choose_folder)) }
        }
        if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        model.error?.let { Text(stringResource(R.string.core_mod_error, it), color = MaterialTheme.colorScheme.error) }
        model.enabledOnImport?.let { Text(stringResource(R.string.mod_enabled_next, it)) }
        if (model.items.isNotEmpty()) {
            Text(stringResource(R.string.mod_installed), style = MaterialTheme.typography.titleMedium)
        }
        model.items.forEach { item ->
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(Modifier.fillMaxWidth().toggleable(item.enabled, enabled = !model.busy, role = Role.Switch,
                    onValueChange = { model.toggle(item) }).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(item.name, Modifier.weight(1f))
                    Switch(checked = item.enabled, enabled = !model.busy, onCheckedChange = null)
                }
            }
        }
    }
}
