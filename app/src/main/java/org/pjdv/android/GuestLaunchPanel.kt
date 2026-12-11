package org.pjdv.android

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.io.InputStream

private typealias ProgramFiles = Map<String, () -> InputStream>

internal class GuestLaunchModel(app: Application) : AndroidViewModel(app) {
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences("guest_program", 0)
    private val imported = File(app.filesDir, "GameProgram/ExeFS")
    private val readFlag = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private var tree = prefs.getString("tree", null)?.let(Uri::parse)

    var configured by mutableStateOf(tree != null || imported.isDirectory)
        private set
    var message by mutableIntStateOf(0)
        private set
    var running by mutableStateOf(false)
        private set
    var outcome by mutableStateOf<GuestBootstrap.Result?>(null)
        private set

    private var foreground = true
    private var control: GuestBootstrap.SessionControl? = null
    var showingGame by mutableStateOf(false)
        private set
    val inputControl get()=control.takeIf { showingGame }

    fun setForeground(active: Boolean) {
        foreground = active
        control?.setForeground(active)
    }

    private var keepLastFrame = false

    fun exitGame() {
        keepLastFrame = false
        if (control == null) showingGame = false else control?.cancel()
    }

    override fun onCleared() {
        exitGame()
        super.onCleared()
    }

    private fun files(uri: Uri?): ProgramFiles {
        if (uri == null) return programFiles.mapNotNull { name ->
            val file = File(imported, name)
            if (file.isFile) name to { file.inputStream() } else null
        }.toMap()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        val members = mutableMapOf<String, Uri>()
        resolver.query(children, projection, null, null, null)?.use { cursor ->
            var count = 0
            while (cursor.moveToNext()) {
                if (++count > 1024) throw IOException("Too many ExeFS entries")
                val name = cursor.getString(1) ?: continue
                if (name !in programFiles || cursor.getString(2) == Document.MIME_TYPE_DIR) continue
                val doc = DocumentsContract.buildDocumentUriUsingTree(uri, cursor.getString(0))
                if (members.put(name, doc) != null) throw IOException("Duplicate ExeFS entry")
            }
        } ?: throw IOException("Directory unavailable")
        return members.mapValues { (_, doc) ->
            { resolver.openInputStream(doc) ?: throw IOException("Unreadable ExeFS entry") }
        }
    }

    private fun ProgramFiles.open(name: String): InputStream =
        this[name]?.invoke() ?: throw IOException("Missing ExeFS entry")

    private fun validate(files: ProgramFiles): ProgramIdentity {
        val identity = files.open("main.npdm").use(ProgramIdentity::read)
        if (identity.titleId != ProgramIdentity.MEGA39_JP)
            throw IOException("Unsupported game")
        for (module in listOf("main", "rtld")) {
            files.open(module).use {
                val header = ByteArray(4)
                java.io.DataInputStream(it).readFully(header)
                if (!header.contentEquals(byteArrayOf(0x4e, 0x53, 0x4f, 0x30))) throw IOException("Invalid NSO")
            }
        }
        return identity
    }

    fun select(uri: Uri) {
        if (running) return
        startWork {
            withContext(Dispatchers.IO) { validate(files(uri)) }
            val previous = prefs.getString("tree", null)?.let(Uri::parse)
            val persistent = try {
                resolver.takePersistableUriPermission(uri, readFlag)
                true
            } catch (_: SecurityException) { false }
            tree = uri
            prefs.edit { if (persistent) putString("tree", uri.toString()) else remove("tree") }
            if (previous != null && previous != uri) {
                try { resolver.releasePersistableUriPermission(previous, readFlag) } catch (_: SecurityException) { }
            }
            configured = true
            message = if (persistent) R.string.guest_selected else R.string.guest_temporary
        }
    }

    @JvmOverloads
    fun launch(session: PreviewSession, diagnostic: Boolean = false) {
        if (running || !configured) return
        val playback = GuestBootstrap.SessionControl().also { it.setForeground(foreground) }
        startWork {
            control = playback
            keepLastFrame = false
            showingGame = !diagnostic
            session.pause()
            session.preparePipelineCache()
            val ready = withTimeoutOrNull(15_000) {
                do {
                    if (playback.state() == 2) return@withTimeoutOrNull false
                    session.updateInformation()
                    val diagnostics = session.diagnostics
                    if (diagnostics.state == "unsupported") return@withTimeoutOrNull false
                    if (diagnostics.pipelineWarmupTotal > 0 &&
                        diagnostics.pipelineWarmupDone == diagnostics.pipelineWarmupTotal) break
                    delay(60)
                } while (true)
                true
            }
            if (playback.state() == 2) return@startWork
            if (ready != true) {
                message = R.string.guest_gpu_unavailable
                return@startWork
            }
            val shaderMask = withContext(Dispatchers.IO) {
                GuestSpriteShaderStore.preload(getApplication<Application>().cacheDir, NativePreview::cacheGuestShaderPair)
            }
            val selected = tree
            val result = withContext(Dispatchers.IO) {
                val files = files(selected)
                val identity = validate(files)
                val names = moduleOrder.filter { it in files }
                val previousUser=prefs.getString("offline_player_uuid",null)
                val user=previousUser?.let { java.util.UUID.fromString(it) } ?: java.util.UUID.randomUUID().also {
                    if (!prefs.edit().putString("offline_player_uuid",it.toString()).commit())
                        throw java.io.IOException("Could not save the local player profile")
                }
                val streams = mutableListOf<InputStream>()
                try {
                    names.forEach { streams += files.open(it) }
                    val raw=android.system.Os.open(getApplication<Application>().filesDir.absolutePath,
                        android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NOFOLLOW or
                            android.system.OsConstants.O_CLOEXEC,0)
                    val saveRoot=try { android.os.ParcelFileDescriptor.dup(raw) } finally { android.system.Os.close(raw) }
                    saveRoot.use { dir ->
                        val data=AndroidRomFsMount.openSelected(getApplication())
                        data.use {
                            GuestBootstrap.runModules(names.toTypedArray(),streams.toTypedArray(),identity,
                                data?.fd ?: -1,session.guestOutputHandle,if (diagnostic) null else playback,
                                user,dir.fd,diagnostic)
                        }
                    }
                } finally {
                    streams.forEach { stream -> try { stream.close() } catch (_: IOException) { } }
                }
            }
            session.updateInformation()
            if (result.stopReason != "stopped_by_player") {
                outcome = result
                keepLastFrame = !diagnostic && session.diagnostics.gameFrames > 0
            }
            Log.i("PJDVGuest", "entry=rtld modules=${result.moduleCount} stop=${result.stopReason} " +
                "instructions=${result.instructions} pc=0x${result.pc.toString(16)} " +
                "at=${result.module}+0x${result.moduleOffset.toString(16)} " +
                "lastSvc=${result.svc} handled=${result.handledServices} " +
                "queryMemory=${result.queryMemoryCalls} debugString=${result.debugStringCalls} " +
                "getInfo=${result.infoCalls} lastInfoId=${result.lastInfoId} " +
                "ipc=${result.ipcCalls} ipcCommand=${result.lastIpcCommand} service=${result.requestedService.ifEmpty { "-" }} " +
                "logPackets=${result.loggerPackets} bulkZeroBytes=${result.bulkZeroBytes} " +
                "watchedEntries=${result.watchedEntries} nnMain=${result.mainEntries} nvnBootstrap=${result.nvnBootstrapCalls} " +
                "nvnResolved=${result.nvnProcedures} nvnWindows=${result.nvnWindows} " +
                "nvnSubmits=${result.nvnSubmits} nvnPresent=${result.nvnPresentCalls} nvnMatched=${result.nvnMatchedPresents} " +
                "threads=${result.guestThreadCount} files=${result.openedFiles} reads=${result.storageReads} readBytes=${result.storageBytes} " +
                "exitResult=${result.guestTerminateResult} breakReason=${result.guestBreakReason} " +
                "ipcType=${result.ipcType} descriptors=${result.ipcDescriptors} kind=${result.ipcKind} wireCmd=${result.wireCommand} shaderPairMask=$shaderMask gameFrames=${session.diagnostics.gameFrames}")
        }
    }

    private fun startWork(block: suspend () -> Unit) {
        running = true
        message = 0
        outcome = null
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: SecurityException) { message = R.string.guest_input_error }
            catch (_: IOException) { message = R.string.guest_input_error }
            catch (_: IllegalArgumentException) { message = R.string.guest_input_error }
            catch (_: UnsatisfiedLinkError) { message = R.string.guest_engine_error }
            finally { control = null; showingGame = keepLastFrame; running = false }
        }
    }

    private companion object {
        val moduleOrder = listOf("rtld", "main") + (0..9).map { "subsdk$it" } + "sdk"
        val programFiles = moduleOrder.toSet() + "main.npdm"
    }
}

@Composable
internal fun GuestLaunchPanel(session: PreviewSession, model: GuestLaunchModel = viewModel()) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.select(uri)
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.guest_section), style = MaterialTheme.typography.titleLarge)
        if (!model.configured) Text(stringResource(R.string.guest_choose_hint))
        OutlinedButton(onClick = { pick.launch(null) }, enabled = !model.running) { Text(stringResource(R.string.guest_choose)) }
        if (model.configured) {
            Button(onClick = { model.launch(session) }, enabled = !model.running,
                modifier = Modifier.testTag("pjdv_guest_start")) { Text(stringResource(R.string.guest_start)) }
        }
        if (model.running) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (model.message != 0) Text(stringResource(model.message))
        model.outcome?.let { result ->
            val detail = when {
                result.stopReason == "ipc_service_unavailable" && result.requestedService.isNotEmpty() ->
                    stringResource(R.string.guest_service_name, result.requestedService)
                result.stopReason == "unsupported_service" -> stringResource(R.string.guest_missing_service, result.svc)
                result.stopReason in setOf("time_budget", "instruction_budget") -> stringResource(R.string.guest_boot_limit)
                result.stopReason == "unresolved_entry" -> stringResource(R.string.guest_link_error)
                else -> result.stopReason
            }
            Text(stringResource(R.string.guest_result, result.instructions, detail,
                java.lang.Long.toHexString(result.pc), result.handledServices),
                modifier = Modifier.testTag("pjdv_guest_result"))
        }
    }
}
