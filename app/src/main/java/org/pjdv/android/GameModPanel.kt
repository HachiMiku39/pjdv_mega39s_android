package org.pjdv.android

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.webkit.CookieManager
import android.webkit.URLUtil
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

internal enum class ModDownloadState {
    DOWNLOADING,
    INSTALLING,
    COMPLETED,
    COMPLETED_DISABLED,
    FAILED,
    CANCELLED
}

internal data class ModDownloadTask(
    val id: Long,
    val fileName: String,
    val url: String,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val state: ModDownloadState = ModDownloadState.DOWNLOADING,
    val installedName: String? = null,
    val error: String? = null
)

internal class GameModModel(app: Application) : AndroidViewModel(app) {
    private val root = EdenGameActivity.root(app)
    private val store = GameModStore(root.toPath())
    private val resolver = app.contentResolver
    private val sessionMutex = Mutex()
    private val nextDownloadId = AtomicLong(1L)
    private val downloadJobs = mutableMapOf<Long, Job>()

    var items by mutableStateOf(emptyList<GameModStore.Item>())
        private set
    var downloads by mutableStateOf(emptyList<ModDownloadTask>())
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var fontLanguage by mutableStateOf<String?>(null)
        private set
    var fontError by mutableStateOf<String?>(null)
        private set
    var enabledOnImport by mutableStateOf<String?>(null)
        private set
    var consoleState by mutableStateOf(ModConsoleState())
        private set
    private val nextLogId = AtomicLong(1L)

    init { refreshSilently() }

    private fun formatElapsed(startMs: Long): String {
        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        return String.format(java.util.Locale.ROOT, "%02d.%02d", elapsed / 1000L, (elapsed % 1000L) / 10L)
    }

    private fun appendConsoleLine(startMs: Long, level: String, text: String) {
        val line = ConsoleLine(nextLogId.getAndIncrement(), level, text, formatElapsed(startMs))
        viewModelScope.launch(Dispatchers.Main.immediate) {
            val current = consoleState.lines
            val trimmed = if (current.size >= 400) current.drop(current.size - 399) else current
            consoleState = consoleState.copy(lines = trimmed + line)
        }
    }

    fun reopenConsole() {
        if (consoleState.lines.isNotEmpty()) {
            consoleState = consoleState.copy(visible = true)
        }
    }

    fun dismissConsole() {
        if (consoleState.status != ConsoleStatus.RUNNING) {
            consoleState = consoleState.copy(visible = false)
        }
    }

    private fun refreshSilently() {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                items = sessionMutex.withLock {
                    withContext(Dispatchers.IO) {
                        EdenDiagnosticRun.acquireOrdinary(root).use { store.list() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = archiveMessage(e)
            } finally {
                busy = false
            }
        }
    }

    private fun change(titleRes: Int, operation: () -> String?) {
        if (busy) {
            notice = getApplication<Application>().getString(R.string.mod_busy_wait)
            return
        }
        busy = true
        error = null
        notice = null
        enabledOnImport = null
        val startMs = System.currentTimeMillis()
        val app = getApplication<Application>()
        val title = app.getString(titleRes)
        consoleState = ModConsoleState(
            visible = true,
            title = title,
            status = ConsoleStatus.RUNNING,
            summary = null,
            lines = listOf(ConsoleLine(nextLogId.getAndIncrement(), "STEP", title, "00.00"))
        )
        viewModelScope.launch {
            try {
                val (updated, outcome) = sessionMutex.withLock {
                    withContext(Dispatchers.IO) {
                        var result: Result<String?> = Result.success(null)
                        val list = EdenDiagnosticRun.acquireOrdinary(root).use {
                            GameModStore.withLogSink({ lvl, msg -> appendConsoleLine(startMs, lvl, msg) }) {
                                result = try {
                                    Result.success(operation())
                                } catch (e: IOException) {
                                    Result.failure(e)
                                }
                            }
                            store.list()
                        }
                        list to result
                    }
                }
                items = updated
                val msg = outcome.getOrThrow()
                if (msg != null) {
                    if (msg.startsWith("IMPORT:")) {
                        val imported = msg.removePrefix("IMPORT:")
                        enabledOnImport = imported
                        val summary = app.getString(R.string.mod_enabled_next, imported)
                        appendConsoleLine(startMs, "OK", summary)
                        consoleState = consoleState.copy(status = ConsoleStatus.SUCCESS, summary = summary)
                    } else {
                        notice = msg
                        appendConsoleLine(startMs, "OK", msg)
                        consoleState = consoleState.copy(status = ConsoleStatus.SUCCESS, summary = msg)
                    }
                } else {
                    consoleState = consoleState.copy(status = ConsoleStatus.SUCCESS, summary = app.getString(R.string.mod_console_done))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GameModAnalysis.Problem) {
                val msg = problemMessage(e)
                error = msg
                appendConsoleLine(startMs, "ERR", msg)
                consoleState = consoleState.copy(status = ConsoleStatus.ERROR, summary = msg)
            } catch (e: Exception) {
                val msg = archiveMessage(e)
                error = msg
                appendConsoleLine(startMs, "ERR", msg)
                consoleState = consoleState.copy(status = ConsoleStatus.ERROR, summary = msg)
            } finally {
                busy = false
            }
        }
    }

    private fun archiveMessage(e: Exception): String = when (e) {
        is GameModArchive.UnknownFormat -> getApplication<Application>().getString(R.string.mod_dl_unsupported_archive)
        is GameModArchive.InvalidRar -> getApplication<Application>().getString(R.string.mod_rar_invalid)
        else -> e.localizedMessage ?: e.javaClass.simpleName
    }

    private fun problemMessage(e: GameModAnalysis.Problem): String {
        val messageId = when (e.kind.name) {
            "NEEDS_CONVERSION" -> R.string.mod_needs_conversion
            "WINDOWS_ONLY" -> R.string.mod_windows_only
            "WRONG_TITLE" -> R.string.mod_wrong_title
            "UNSUPPORTED" -> R.string.mod_unsupported
            else -> null
        }
        return messageId?.let { getApplication<Application>().getString(it) } ?: (e.localizedMessage ?: e.javaClass.simpleName)
    }

    fun install(uri: Uri, folder: Boolean) = change(R.string.mod_console_title_install) {
        val name = if (folder) {
            GameModDocuments.install(store, getApplication<Application>(), uri)
        } else {
            val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: throw IOException("Cannot read package name")
            GameModDocuments.installArchive(store, getApplication<Application>(), uri, displayName)
        }
        store.enable(name, true)
        "IMPORT:$name"
    }

    fun toggle(item: GameModStore.Item) = change(R.string.mod_console_title_toggle) {
        store.enable(item.name, !item.enabled)
        null
    }

    fun remove(item: GameModStore.Item) = change(R.string.mod_console_title_delete) {
        store.delete(item.name)
        getApplication<Application>().getString(R.string.mod_deleted, item.name)
    }

    fun disableAll() = change(R.string.mod_console_title_disable_all) {
        val count = store.disableAll()
        if (count > 0) getApplication<Application>().getString(R.string.mod_disabled_all, count) else null
    }

    fun verifyAll() = change(R.string.mod_console_title_verify) {
        val report = store.verifyAll()
        val app = getApplication<Application>()
        if (report.ok()) app.getString(R.string.mod_verify_ok, report.total)
        else throw IOException(app.getString(R.string.mod_verify_issues, report.issues.size, report.issues.first()))
    }

    private fun updateTask(id: Long, transform: (ModDownloadTask) -> ModDownloadTask) {
        downloads = downloads.map { if (it.id == id) transform(it) else it }
    }

    fun enqueueBrowserDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long
    ): String {
        val id = nextDownloadId.getAndIncrement()
        val initialName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            .ifBlank { "mod_$id.zip" }
        val task = ModDownloadTask(
            id = id,
            fileName = initialName,
            url = url,
            downloadedBytes = 0L,
            totalBytes = contentLength,
            state = ModDownloadState.DOWNLOADING
        )
        downloads = listOf(task) + downloads

        val job = viewModelScope.launch(Dispatchers.IO) {
            val cacheDir = File(getApplication<Application>().cacheDir, "mod_downloads").apply { mkdirs() }
            val tempFile = File(cacheDir, "dl_$id.tmp")
            try {
                var currentUrl = url
                var connection: HttpURLConnection? = null
                var redirects = 0
                while (redirects < 6) {
                    val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 20_000
                        readTimeout = 30_000
                        requestMethod = "GET"
                        if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                        val cookie = runCatching { CookieManager.getInstance().getCookie(currentUrl) }.getOrNull()
                        if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                        setRequestProperty("Referer", GAMEBANANA_M39_URL)
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val location = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (location.isNullOrBlank()) throw IOException("Redirect without Location (HTTP $code)")
                        currentUrl = URL(URL(currentUrl), location).toString()
                        redirects++
                    } else {
                        connection = conn
                        break
                    }
                }
                val conn = connection ?: throw IOException("Too many redirects")
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) throw IOException("HTTP $code")

                    val resolvedDisp = conn.getHeaderField("Content-Disposition") ?: contentDisposition
                    val resolvedMime = conn.contentType ?: mimeType
                    val resolvedName = URLUtil.guessFileName(currentUrl, resolvedDisp, resolvedMime)
                        .ifBlank { initialName }
                    val expected = conn.contentLengthLong
                    val total = expected.takeIf { it > 0L } ?: contentLength

                    withContext(Dispatchers.Main) {
                        updateTask(id) { it.copy(fileName = resolvedName, totalBytes = total) }
                    }

                    conn.inputStream.use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var copied = 0L
                            var lastReport = 0L
                            while (true) {
                                ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                copied += read
                                val now = System.currentTimeMillis()
                                if (now - lastReport >= 100L) {
                                    lastReport = now
                                    val bytesNow = copied
                                    withContext(Dispatchers.Main) {
                                        updateTask(id) { it.copy(downloadedBytes = bytesNow) }
                                    }
                                }
                            }
                            if (expected >= 0 && expected != copied) throw IOException("Incomplete Mod download")
                            val finalBytes = copied
                            withContext(Dispatchers.Main) {
                                updateTask(id) {
                                    it.copy(
                                        downloadedBytes = finalBytes,
                                        totalBytes = if (total > 0L) total else finalBytes,
                                        state = ModDownloadState.INSTALLING
                                    )
                                }
                            }
                        }
                    }

                    ensureActive()
                    var installedName: String? = null
                    var activated = false
                    var conflictMsg: String? = null
                    val dlStartMs = System.currentTimeMillis()
                    val dlTitle = getApplication<Application>().getString(R.string.mod_console_title_install)
                    withContext(Dispatchers.Main) {
                        consoleState = ModConsoleState(
                            visible = true,
                            title = dlTitle,
                            status = ConsoleStatus.RUNNING,
                            summary = null,
                            lines = listOf(ConsoleLine(nextLogId.getAndIncrement(), "STEP", "Downloaded: $resolvedName", "00.00"))
                        )
                    }
                    val updatedList = sessionMutex.withLock {
                        EdenDiagnosticRun.acquireOrdinary(root).use {
                            GameModStore.withLogSink({ lvl, msg -> appendConsoleLine(dlStartMs, lvl, msg) }) {
                                installedName = store.installArchive(resolvedName, tempFile)
                                try {
                                    store.enable(installedName!!, true)
                                    activated = true
                                } catch (e: IOException) {
                                    // Leave installed but disabled if it conflicts with an active mod.
                                    activated = false
                                    conflictMsg = e.localizedMessage ?: e.javaClass.simpleName
                                    GameModStore.log("ERR", conflictMsg!!)
                                }
                            }
                            store.list()
                        }
                    }
                    withContext(Dispatchers.Main) {
                        items = updatedList
                        consoleState = consoleState.copy(
                            status = if (activated) ConsoleStatus.SUCCESS else ConsoleStatus.ERROR,
                            summary = if (activated) getApplication<Application>().getString(R.string.mod_enabled_next, installedName ?: resolvedName)
                            else conflictMsg
                        )
                        updateTask(id) {
                            it.copy(
                                installedName = installedName,
                                state = if (activated) ModDownloadState.COMPLETED else ModDownloadState.COMPLETED_DISABLED
                            )
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable + Dispatchers.Main) {
                    updateTask(id) { it.copy(state = ModDownloadState.CANCELLED) }
                }
            } catch (e: GameModAnalysis.Problem) {
                val msg = problemMessage(e)
                withContext(Dispatchers.Main) {
                    updateTask(id) { it.copy(state = ModDownloadState.FAILED, error = msg) }
                }
            } catch (e: Exception) {
                val msg = archiveMessage(e)
                withContext(Dispatchers.Main) {
                    updateTask(id) { it.copy(state = ModDownloadState.FAILED, error = msg) }
                }
            } finally {
                tempFile.delete()
                withContext(NonCancellable + Dispatchers.Main) {
                    downloadJobs.remove(id)
                }
            }
        }
        downloadJobs[id] = job
        return initialName
    }

    fun cancelDownload(id: Long) {
        downloadJobs[id]?.cancel()
    }

    fun dismissDownload(id: Long) {
        downloadJobs[id]?.cancel()
        downloadJobs.remove(id)
        downloads = downloads.filterNot { it.id == id }
    }

    fun clearFinishedDownloads() {
        downloads = downloads.filter {
            it.state == ModDownloadState.DOWNLOADING || it.state == ModDownloadState.INSTALLING
        }
    }

    fun installFont(uri: Uri) {
        if (busy) {
            fontError = getApplication<Application>().getString(R.string.mod_busy_wait)
            return
        }
        busy = true
        fontError = null
        viewModelScope.launch {
            try {
                fontLanguage = sessionMutex.withLock {
                    withContext(Dispatchers.IO) {
                        EdenDiagnosticRun.acquireOrdinary(root).use {
                            resolver.openInputStream(uri)?.use { EdenFontArchive.install(root, it) }
                                ?: throw IOException("Cannot read ZIP")
                        }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GameModPanel(model: GameModModel, fold: FoldGeometry? = null) {
    val context = LocalContext.current
    val archive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) model.install(it, folder = false)
    }
    val directory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) model.install(it, folder = true)
    }
    var pendingDelete by remember { mutableStateOf<GameModStore.Item?>(null) }
    var showBrowser by remember { mutableStateOf(false) }

    val activeItems = remember(model.items) { model.items.filter { it.enabled } }
    val disabledItems = remember(model.items) { model.items.filterNot { it.enabled } }
    val totalBytes = remember(model.items) { model.items.sumOf { it.totalBytes } }
    val activeDownloadCount = remember(model.downloads) {
        model.downloads.count { it.state == ModDownloadState.DOWNLOADING || it.state == ModDownloadState.INSTALLING }
    }
    val hasFinishedDownloads = remember(model.downloads) {
        model.downloads.any { it.state != ModDownloadState.DOWNLOADING && it.state != ModDownloadState.INSTALLING }
    }

    if (showBrowser) {
        GameBananaBrowserDialog(
            initialUrl = GAMEBANANA_M39_URL,
            activeDownloadCount = activeDownloadCount,
            onClose = { showBrowser = false },
            onStartDownload = { url, ua, disp, mime, len ->
                model.enqueueBrowserDownload(url, ua, disp, mime, len)
            }
        )
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.mod_delete_title)) },
            text = { Text(stringResource(R.string.mod_delete_message, target.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        model.remove(target)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text(stringResource(R.string.mod_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    val controlsAndDownloads = @Composable {
        // Header
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.mod_center_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                stringResource(R.string.mod_import_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Import & Summary Card
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
        ) {
            Column(
                Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.mod_summary_count, activeItems.size, model.items.size),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (totalBytes > 0L) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                Formatter.formatShortFileSize(context, totalBytes),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }

                // Built-in GameBanana Browser primary entry
                Button(
                    onClick = { showBrowser = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pjdv_mod_browser"),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        stringResource(R.string.mod_browse_gamebanana),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilledTonalButton(
                        enabled = !model.busy,
                        modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("pjdv_mod_zip"),
                        shape = RoundedCornerShape(14.dp),
                        onClick = { archive.launch(arrayOf("*/*")) }
                    ) {
                        Text(stringResource(R.string.mod_choose_zip), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    FilledTonalButton(
                        enabled = !model.busy,
                        modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("pjdv_mod_folder"),
                        shape = RoundedCornerShape(14.dp),
                        onClick = { directory.launch(null) }
                    ) {
                        Text(stringResource(R.string.mod_choose_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                // Secondary utility actions (Verify, Disable All)
                if (model.items.isNotEmpty()) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            enabled = !model.busy,
                            onClick = { model.verifyAll() },
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text(stringResource(R.string.mod_verify), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }
                        if (activeItems.isNotEmpty()) {
                            TextButton(
                                enabled = !model.busy,
                                onClick = { model.disableAll() },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(stringResource(R.string.mod_stock_mode), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                            }
                        }
                        if (model.consoleState.lines.isNotEmpty()) {
                            TextButton(
                                onClick = { model.reopenConsole() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Text(stringResource(R.string.mod_console_view_log), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                            }
                        }
                    }
                }

                if (model.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }

        ModInstallConsoleDialog(
            state = model.consoleState,
            onDismiss = { model.dismissConsole() }
        )

        // Status / Error banners
        model.error?.let { err ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.errorContainer
            ) {
                Text(
                    stringResource(R.string.core_mod_error, err),
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
        model.enabledOnImport?.let { imported ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Text(
                    stringResource(R.string.mod_enabled_next, imported),
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
        model.notice?.let { msg ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    msg,
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }

        // Live Download Queue Section
        if (model.downloads.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                ModSectionHeader(stringResource(R.string.mod_section_downloads), model.downloads.size)
                if (hasFinishedDownloads) {
                    TextButton(
                        onClick = { model.clearFinishedDownloads() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(stringResource(R.string.mod_dl_clear_finished), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                model.downloads.forEach { task ->
                    ModDownloadCard(
                        task = task,
                        onCancel = { model.cancelDownload(task.id) },
                        onDismiss = { model.dismissDownload(task.id) }
                    )
                }
            }
        }
    }

    val installedModsList = @Composable {
        if (model.items.isEmpty() && !model.busy) {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        stringResource(R.string.mod_empty_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        stringResource(R.string.mod_empty_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (activeItems.isNotEmpty()) {
            ModSectionHeader(stringResource(R.string.mod_section_active), activeItems.size)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                activeItems.forEach { item ->
                    ModItemCard(
                        item = item,
                        busy = model.busy,
                        onToggle = { model.toggle(item) },
                        onDelete = { pendingDelete = item }
                    )
                }
            }
        }

        if (disabledItems.isNotEmpty()) {
            ModSectionHeader(stringResource(R.string.mod_section_disabled), disabledItems.size)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                disabledItems.forEach { item ->
                    ModItemCard(
                        item = item,
                        busy = model.busy,
                        onToggle = { model.toggle(item) },
                        onDelete = { pendingDelete = item }
                    )
                }
            }
        }
    }

    AdaptiveTwoPane(
        fold = fold,
        first = { mod ->
            Column(
                mod.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                controlsAndDownloads()
                Spacer(Modifier.height(8.dp))
            }
        },
        second = { mod ->
            Column(
                mod.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                installedModsList()
                Spacer(Modifier.height(8.dp))
            }
        },
        single = {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                controlsAndDownloads()
                installedModsList()
                Spacer(Modifier.height(8.dp))
            }
        }
    )
}

@Composable
private fun ModDownloadCard(
    task: ModDownloadTask,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val statusText = when (task.state) {
        ModDownloadState.DOWNLOADING -> stringResource(R.string.mod_dl_downloading)
        ModDownloadState.INSTALLING -> stringResource(R.string.mod_dl_installing)
        ModDownloadState.COMPLETED -> stringResource(R.string.mod_dl_completed)
        ModDownloadState.COMPLETED_DISABLED -> stringResource(R.string.mod_dl_completed_disabled)
        ModDownloadState.FAILED -> stringResource(R.string.mod_dl_failed)
        ModDownloadState.CANCELLED -> stringResource(R.string.mod_dl_cancelled)
    }
    val containerColor = when (task.state) {
        ModDownloadState.FAILED -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
        ModDownloadState.COMPLETED -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val inProgress = task.state == ModDownloadState.DOWNLOADING || task.state == ModDownloadState.INSTALLING

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = containerColor
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        task.installedName ?: task.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val progressDetail = if (task.state == ModDownloadState.DOWNLOADING) {
                        val done = Formatter.formatShortFileSize(context, task.downloadedBytes)
                        if (task.totalBytes > 0L) {
                            val total = Formatter.formatShortFileSize(context, task.totalBytes)
                            val pct = ((task.downloadedBytes * 100L) / task.totalBytes).coerceIn(0L, 100L)
                            "$statusText · $done / $total ($pct%)"
                        } else {
                            "$statusText · $done"
                        }
                    } else {
                        statusText
                    }
                    Text(
                        progressDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (task.state == ModDownloadState.FAILED) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (inProgress) {
                    TextButton(
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(stringResource(R.string.cancel), style = MaterialTheme.typography.labelLarge)
                    }
                } else {
                    TextButton(
                        onClick = onDismiss,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(stringResource(R.string.mod_dl_dismiss), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            if (task.state == ModDownloadState.DOWNLOADING) {
                if (task.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { (task.downloadedBytes.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            } else if (task.state == ModDownloadState.INSTALLING) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            task.error?.let { err ->
                Text(
                    err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@Composable
private fun ModSectionHeader(title: String, count: Int) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.primaryContainer
        ) {
            Text(
                count.toString(),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

@Composable
private fun ModItemCard(
    item: GameModStore.Item,
    busy: Boolean,
    onToggle: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val categoryRes = when (item.category) {
        "song" -> R.string.mod_cat_song
        "module" -> R.string.mod_cat_module
        "font" -> R.string.mod_cat_font
        "ui" -> R.string.mod_cat_ui
        else -> R.string.mod_cat_pack
    }
    val containerColor = if (item.enabled) MaterialTheme.colorScheme.surfaceContainerHigh
    else MaterialTheme.colorScheme.surfaceContainerLow

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = containerColor
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(item.enabled, enabled = !busy, role = Role.Switch, onValueChange = { onToggle() })
                    .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        item.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (item.enabled) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            Text(
                                stringResource(categoryRes),
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (item.enabled) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            stringResource(
                                R.string.mod_meta,
                                item.fileCount,
                                Formatter.formatShortFileSize(context, item.totalBytes)
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Switch(checked = item.enabled, enabled = !busy, onCheckedChange = null)
            }
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    enabled = !busy,
                    onClick = onDelete,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.mod_delete), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
