package org.pjdv.android

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun GameFilesScreen(
    request: GameFileRequest?,
    onOpened: (GameFileRequest) -> Unit,
    session: PreviewSession,
    guest: GuestLaunchModel,
    model: GameFilesModel = viewModel(),
    mods: GameModModel = viewModel(),
    style: VisualStyleModel = viewModel()
) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) model.inspect(it)
    }
    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) model.importKeys(it)
    }
    // Keep the document callback stable if a fold changes panes while Files is open.
    val stagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) style.choose(VisualStyleStore.HD, it)
    }
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) mods.installFont(it)
    }
    val context = LocalContext.current
    val settings = remember(context) { context.getSharedPreferences("play_settings", 0) }
    val hapticsPref = remember(context) { VirtualPadHapticsPreference(context.filesDir) }

    var renderMode by remember(settings) { mutableStateOf(GameRenderMode.read(settings)) }
    var note120Hz by remember(settings) { mutableStateOf(GameRenderMode.readNote120Hz(settings)) }
    var scopedFont by remember(settings) { mutableStateOf(settings.getBoolean("scoped_font", true)) }
    var unlockAll by remember(settings) { mutableStateOf(settings.getBoolean("unlock_all", true)) }
    var padHaptics by remember(hapticsPref) { mutableStateOf(hapticsPref.read(true)) }
    var appLanguage by remember(context) { mutableStateOf(AppLanguagePreference.read(context.filesDir)) }
    var autoPlay by remember { mutableStateOf(false) }
    var showTools by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }

    val primaryScroll = rememberScrollState()
    val secondaryScroll = rememberScrollState()
    val catalog = remember { BringIntoViewRequester() }
    val movie = remember { BringIntoViewRequester() }

    LaunchedEffect(request) {
        if (request != null) {
            if (request.kind == GameFileKind.Catalog || request.kind == GameFileKind.Movie) {
                showTools = true
            }
            withFrameNanos { }
            when (request.kind) {
                GameFileKind.Xci -> primaryScroll.scrollTo(0)
                GameFileKind.Catalog -> catalog.bringIntoView(Rect(0f, 0f, 1f, 1f))
                GameFileKind.Movie -> movie.bringIntoView()
            }
            onOpened(request)
        }
    }

    val readyToPlay = !style.busy && model.current != null && model.keysReady && !model.reading && !model.importingKeys && !mods.busy
    val activeModCount = remember(mods.items) { mods.items.count { it.enabled } }
    val resLabel = if (renderMode.height == 0) stringResource(R.string.game_resolution_native) else "${renderMode.height}p"

    val heroAndFilesPane = @Composable {
        // Brand Top Header
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f).padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                BrandMark(Modifier.size(44.dp))
                Column {
                    Text(
                        stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        stringResource(R.string.home_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = if (readyToPlay) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceContainerHighest,
                border = BorderStroke(
                    1.dp,
                    if (readyToPlay) MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                    else MaterialTheme.colorScheme.outlineVariant
                )
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val dot = if (readyToPlay) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                    Canvas(Modifier.size(7.dp)) { drawCircle(dot) }
                    Text(
                        stringResource(if (readyToPlay) R.string.home_status_ready else R.string.home_status_setup),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (readyToPlay) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Hero Launch Card with subtle Miku-teal gradient and crisp hairline border
        val heroPrimary = MaterialTheme.colorScheme.primary
        val heroTop = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        val heroBottom = MaterialTheme.colorScheme.surfaceContainerHigh
        val versionTag = remember(model.current?.name) {
            model.current?.name?.let { Regex("\\[(v\\d+\\.\\d+\\.\\d+)]", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
        }
        val titleIdTag = remember(model.current?.name) {
            model.current?.name?.let { Regex("\\[([0-9A-Fa-f]{16})]").find(it)?.groupValues?.get(1)?.uppercase() }
        }
        val heroTitle = remember(model.current?.name, context) {
            val raw = model.current?.name
            when {
                raw == null -> null
                raw.contains("MEGA39", ignoreCase = true) || raw.contains("Project DIVA", ignoreCase = true) ->
                    context.getString(R.string.home_subtitle)
                else -> raw
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = heroBottom,
            border = BorderStroke(1.dp, heroPrimary.copy(alpha = 0.22f)),
            tonalElevation = 2.dp
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(heroTop, heroBottom)))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        heroTitle ?: stringResource(R.string.xci_hint),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (titleIdTag != null || versionTag != null) {
                        Text(
                            listOfNotNull(titleIdTag, versionTag, "JP").joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StatusBadge(stringResource(styleLabels[style.selected]), highlighted = false)
                        StatusBadge("$resLabel · ${renderMode.fps} FPS", highlighted = true)
                        if (unlockAll) {
                            StatusBadge(stringResource(R.string.home_chip_unlock_on), highlighted = false)
                        }
                        if (activeModCount > 0) {
                            StatusBadge(stringResource(R.string.home_chip_mods_active, activeModCount), highlighted = false)
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            model.current?.let {
                                if (autoPlay) EdenGameActivity.startAutoPlay(context, it.uri, renderMode, scopedFont)
                                else EdenGameActivity.start(context, it.uri, renderMode, scopedFont, unlockAll)
                                autoPlay = false
                            }
                        },
                        enabled = readyToPlay,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .testTag("pjdv_play_game"),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        PlayTriangleIcon(Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.core_play_game),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    OutlinedButton(
                        enabled = readyToPlay,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("pjdv_benchmark"),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(
                            1.dp,
                            if (readyToPlay) heroPrimary.copy(alpha = 0.35f)
                            else MaterialTheme.colorScheme.outlineVariant
                        ),
                        onClick = { model.current?.let { game ->
                            android.app.AlertDialog.Builder(context)
                                .setTitle(R.string.bench_title)
                                .setMessage(context.getString(R.string.bench_guide) + "\n\n" + context.getString(R.string.bench_hardware))
                                .setPositiveButton("720p · 60") { _, _ ->
                                    EdenGameActivity.startBenchmark(context, game.uri, 720)
                                }
                                .setNeutralButton("1080p · 60") { _, _ ->
                                    EdenGameActivity.startBenchmark(context, game.uri, 1080)
                                }
                                .setNegativeButton(android.R.string.cancel, null).show()
                        } }
                    ) {
                        Text(
                            stringResource(R.string.bench_title),
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
                LastBenchmark(renderMode) { selected ->
                    selected.save(settings)
                    renderMode = selected
                }

                // Readiness indicators
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ReadinessPill(
                        label = stringResource(if (model.current != null) R.string.home_chip_xci_ok else R.string.home_chip_xci_missing),
                        ready = model.current != null,
                        modifier = Modifier.weight(1f)
                    )
                    ReadinessPill(
                        label = stringResource(if (model.keysReady) R.string.home_chip_keys_ok else R.string.home_chip_keys_missing),
                        ready = model.keysReady,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Game Files & Keys Card
        SettingsCard(title = stringResource(R.string.home_section_setup)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = { picker.launch(arrayOf("*/*")) },
                    enabled = !model.reading,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("pjdv_choose_xci"),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(stringResource(R.string.choose_xci), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { keyPicker.launch(arrayOf("*/*")) },
                    enabled = !model.importingKeys,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("pjdv_choose_keys"),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        stringResource(if (model.keysReady) R.string.core_replace_keys else R.string.core_choose_keys),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (model.reading || model.importingKeys) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            model.error?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (model.keyError) Text(stringResource(R.string.core_keys_error), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)

            model.current?.let { selected ->
                Surface(
                    Modifier.fillMaxWidth().testTag("pjdv_xci_ready"),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(selected.name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                        Text(
                            stringResource(
                                R.string.xci_summary,
                                Formatter.formatFileSize(context, selected.catalog.imageBytes),
                                selected.catalog.directoryBytesRead
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        selected.catalog.partitions.forEach {
                            Text(
                                stringResource(R.string.xci_partition, it.name, it.files, it.ncas),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!selected.remembered) {
                            Text(
                                stringResource(R.string.xci_temporary),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }

    val settingsPane = @Composable {
        // Display & Performance Card
        SettingsCard(title = stringResource(R.string.home_section_display)) {
            RenderModePicker(renderMode) { mode ->
                mode.save(settings)
                renderMode = mode
            }
            if (renderMode.fps == 60) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                SettingsSwitchRow(
                    title = stringResource(R.string.game_note_120hz_title),
                    subtitle = stringResource(R.string.game_note_120hz_subtitle),
                    checked = note120Hz,
                    modifier = Modifier.testTag("pjdv_note_120hz")
                ) { enabled ->
                    note120Hz = enabled
                    GameRenderMode.saveNote120Hz(settings, enabled)
                }
            }
        }

        SettingsCard(title = stringResource(R.string.visual_title)) {
            VisualStylePicker(style) {
                try { stagePicker.launch(arrayOf("*/*")) }
                catch (_: android.content.ActivityNotFoundException) {
                    android.widget.Toast.makeText(context, R.string.visual_error, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }

        // Controls & Haptics Card
        SettingsCard(title = stringResource(R.string.home_section_controls)) {
            SettingsSwitchRow(
                title = stringResource(R.string.home_haptics_title),
                subtitle = stringResource(R.string.home_haptics_subtitle),
                checked = padHaptics,
                modifier = Modifier.testTag("pjdv_pad_haptics")
            ) { enabled ->
                padHaptics = enabled
                runCatching { hapticsPref.save(enabled) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            FilledTonalButton(
                onClick = { VirtualPadEditorActivity.open(context) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("pjdv_pad_editor"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(stringResource(R.string.pad_edit_layout))
            }
        }

        // Gameplay & Enhancements Card
        SettingsCard(title = stringResource(R.string.home_section_gameplay)) {
            SettingsSwitchRow(
                title = stringResource(R.string.home_unlock_title),
                subtitle = stringResource(R.string.home_unlock_subtitle),
                checked = unlockAll,
                modifier = Modifier.testTag("pjdv_unlock_all")
            ) { enabled ->
                unlockAll = enabled
                settings.edit { putBoolean("unlock_all", enabled) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            SettingsSwitchRow(
                title = stringResource(R.string.core_font),
                subtitle = stringResource(R.string.home_font_subtitle),
                checked = scopedFont
            ) { value ->
                scopedFont = value
                settings.edit { putBoolean("scoped_font", value) }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    enabled = !mods.busy,
                    shape = RoundedCornerShape(12.dp),
                    onClick = {
                        fontPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                    }
                ) {
                    Text(stringResource(R.string.core_font_zip))
                }
                mods.fontLanguage?.let {
                    Text(
                        stringResource(R.string.core_font_installed, it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            mods.fontError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            SettingsSwitchRow(
                title = stringResource(R.string.core_autoplay),
                subtitle = if (autoPlay) stringResource(R.string.core_autoplay_hint) else null,
                checked = autoPlay
            ) { autoPlay = it }
        }

        // App & Game Language Card
        SettingsCard(title = stringResource(R.string.home_section_language)) {
            LanguagePicker(selected = appLanguage) { chosen ->
                if (chosen != appLanguage) {
                    appLanguage = chosen
                    runCatching { AppLanguagePreference.save(context.filesDir, chosen) }
                    (context as? Activity)?.recreate()
                }
            }
        }

        // Collapsible Library & Diagnostics Section
        SettingsCard(title = stringResource(R.string.home_section_tools)) {
            EdenModulePanel()
            TextButton(
                onClick = { showTools = !showTools },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
            ) {
                Text(stringResource(if (showTools) R.string.home_hide_tools else R.string.home_show_tools))
            }
            if (showTools) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Box(Modifier.bringIntoViewRequester(catalog)) { SongLibraryPanel() }
                Box(Modifier.bringIntoViewRequester(movie)) { GameMediaPanel() }
                OutlinedButton(
                    onClick = { diagnostics = !diagnostics },
                    shape = RoundedCornerShape(12.dp)
                ) { Text(stringResource(R.string.core_dev_tools)) }
                if (diagnostics) {
                    ShaderProgress(session.diagnostics)
                    GuestLaunchPanel(session, guest)
                }
            }
        }
    }

    AdaptiveTwoPane(
        fold = session.fold,
        first = { mod ->
            Column(
                mod.verticalScroll(primaryScroll).padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                heroAndFilesPane()
                Spacer(Modifier.height(8.dp))
            }
        },
        second = { mod ->
            Column(
                mod.verticalScroll(secondaryScroll).padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                settingsPane()
                Spacer(Modifier.height(8.dp))
            }
        },
        single = {
            Column(
                Modifier.fillMaxSize().verticalScroll(primaryScroll).padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                heroAndFilesPane()
                settingsPane()
                Spacer(Modifier.height(8.dp))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguagePicker(selected: String, onSelect: (String) -> Unit) {
    val options = listOf(
        AppLanguagePreference.LANG_EN to R.string.lang_en,
        AppLanguagePreference.LANG_ZH_HANS to R.string.lang_zh_hans,
        AppLanguagePreference.LANG_ZH_HANT to R.string.lang_zh_hant,
        AppLanguagePreference.LANG_JA to R.string.lang_ja
    )
    val gameLangLabel = when (AppLanguagePreference.normalize(selected)) {
        AppLanguagePreference.LANG_ZH_HANS -> stringResource(R.string.lang_zh_hans)
        AppLanguagePreference.LANG_ZH_HANT -> stringResource(R.string.lang_zh_hant)
        AppLanguagePreference.LANG_JA -> stringResource(R.string.lang_ja)
        else -> stringResource(R.string.lang_game_ja_fallback)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.lang_title),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium
        )
        Text(
            stringResource(R.string.lang_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, (code, labelRes) ->
                SegmentedButton(
                    selected = selected == code,
                    onClick = { onSelect(code) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                    modifier = Modifier.testTag("pjdv_lang_$code")
                ) {
                    Text(stringResource(labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Text(
            stringResource(R.string.lang_fallback_note, gameLangLabel),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier
            .fillMaxWidth()
            .toggleable(checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun StatusBadge(text: String, highlighted: Boolean) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
        else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.9f),
        border = BorderStroke(
            0.75.dp,
            if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
        )
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ReadinessPill(label: String, ready: Boolean, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = if (ready) MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f)
        else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
        border = BorderStroke(
            0.75.dp,
            if (ready) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
            else MaterialTheme.colorScheme.error.copy(alpha = 0.3f)
        )
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val dotColor = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            Canvas(Modifier.size(8.dp)) { drawCircle(dotColor) }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = if (ready) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PlayTriangleIcon(modifier: Modifier) {
    val ink = LocalContentColor.current
    Canvas(modifier) {
        drawPath(Path().apply {
            moveTo(size.width * 0.22f, size.height * 0.14f)
            lineTo(size.width * 0.86f, size.height * 0.50f)
            lineTo(size.width * 0.22f, size.height * 0.86f)
            close()
        }, ink)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RenderModePicker(mode: GameRenderMode, onChange: (GameRenderMode) -> Unit) {
    val heights = listOf(0, 720, 1080)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.game_resolution),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            heights.forEachIndexed { index, height ->
                SegmentedButton(
                    selected = height == mode.height,
                    onClick = {
                        onChange(GameRenderMode.entries.first { it.height == height && it.fps == mode.fps })
                    },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = heights.size),
                    modifier = Modifier.testTag("pjdv_resolution_$height")
                ) {
                    Text(
                        if (height == 0) stringResource(R.string.game_resolution_native) else "${height}p",
                        maxLines = 1
                    )
                }
            }
        }
    }

    val fpsList = listOf(30, 60)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.game_frame_target),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            fpsList.forEachIndexed { index, fps ->
                val option = GameRenderMode.entries.first { it.height == mode.height && it.fps == fps }
                SegmentedButton(
                    selected = option == mode,
                    onClick = { onChange(option) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = fpsList.size),
                    modifier = Modifier.testTag("pjdv_target_$fps")
                ) {
                    Text(
                        if (option.experimental) stringResource(R.string.game_fps_experimental, fps) else "$fps FPS",
                        maxLines = 1
                    )
                }
            }
        }
    }
}
