package org.pjdv.android

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.ui.platform.LocalConfiguration
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class AppUpdates(app: Application) : AndroidViewModel(app) {
    val installed = app.packageManager.getPackageInfo(app.packageName,0).versionName.orEmpty()
    private val sidecar = app.packageName == "org.pjdv.android.bench"
    private var cached: ReleaseResponse? = null
    private var dismissed: String? = null
    var checking by mutableStateOf(false)
        private set
    var message by mutableIntStateOf(0)
        private set
    var available by mutableStateOf<AndroidRelease?>(null)
        private set
    var showDetails by mutableStateOf(false)
        private set

    fun check(manual: Boolean = false, newLaunch: Boolean = false) {
        if (newLaunch) dismissed = null
        if (checking) return
        checking = true
        message = 0
        viewModelScope.launch {
            try {
                val (response, found) = withContext(Dispatchers.IO) {
                    val response = ReleaseHttp.fetch(RELEASES_FEED,cached)
                    response to ReleaseParser.latest(response.body,installed,sidecar)
                }
                cached = response
                available = found
                showDetails = found != null && (manual || dismissed != found.tag)
                if (found == null && manual) message = R.string.update_current
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (manual) message = R.string.update_unavailable
            } finally {
                checking = false
            }
        }
    }

    fun later() {
        dismissed = available?.tag
        showDetails = false
    }
}

@Composable
internal fun UpdateCheckRow(updates: AppUpdates = viewModel()) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Text("PJDV M39 · " + updates.installed, modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { updates.check(manual = true) }, enabled = !updates.checking,
                modifier = Modifier.testTag("pjdv_check_updates")) {
                Text(stringResource(if (updates.checking) R.string.update_checking else R.string.update_check))
            }
        }
        if (updates.message != 0) Text(stringResource(updates.message),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun UpdatePrompt(updates: AppUpdates = viewModel()) {
    val release = updates.available ?: return
    if (!updates.showDetails) return
    val context = LocalContext.current
    val defaultChinese = LocalConfiguration.current.locales[0].language == "zh"
    var chinese by remember(release, defaultChinese) { mutableStateOf(defaultChinese) }
    val notes = remember(release) { mutableStateMapOf<Boolean,String?>() }
    // A missing README never blocks the download link. No WebView or remote HTML.
    LaunchedEffect(release,chinese) {
        val lang = chinese
        if (!notes.containsKey(lang)) {
            notes[lang] = try {
                withContext(Dispatchers.IO) {
                    ReleaseParser.notes(ReleaseHttp.fetch(release.readme(lang)).body,release.tag)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { null }
        }
    }
    fun open(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
            updates.later()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context,R.string.update_no_browser,Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(context,R.string.update_no_browser,Toast.LENGTH_LONG).show()
        }
    }
    AlertDialog(
        modifier = Modifier.testTag("pjdv_update"),
        onDismissRequest = updates::later,
        title = { Text(stringResource(R.string.update_found,release.tag)) },
        text = {
            key(chinese) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.update_installed,updates.installed),
                        style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = chinese, onClick = { chinese = true }, label = { Text("中文") })
                        FilterChip(selected = !chinese, onClick = { chinese = false }, label = { Text("English") })
                    }
                    if (!notes.containsKey(chinese)) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else Text(notes[chinese] ?: stringResource(R.string.update_notes_failed),
                        style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { open(release.page) }) { Text(stringResource(R.string.update_page)) }
                }
            }
        },
        confirmButton = {
            Button(onClick = { open(release.download) },modifier = Modifier.testTag("pjdv_download_update")) {
                Text(stringResource(R.string.update_download))
            }
        },
        dismissButton = { TextButton(onClick = updates::later) { Text(stringResource(R.string.update_later)) } }
    )
}
