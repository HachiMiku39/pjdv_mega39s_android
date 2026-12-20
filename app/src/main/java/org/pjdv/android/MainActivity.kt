package org.pjdv.android

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguagePreference.wrapContext(newBase))
    }
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        (::guest.isInitialized && guest.showingGame &&
            window.decorView.findViewWithTag<GuestPadView>(GuestPadView.gameTag)?.forwardMotion(event)==true) ||
            super.dispatchGenericMotionEvent(event)
    private lateinit var session: PreviewSession
    private lateinit var guest: GuestLaunchModel
    private var fileRequest by mutableStateOf<GameFileRequest?>(null)
    private var nextOpen = 0L
    private var handlingOpen: Job? = null

    private fun openExternalFile(incoming: Intent) {
        if (incoming.action != Intent.ACTION_VIEW) return
        handlingOpen?.cancel()
        handlingOpen = lifecycleScope.launch {
            val opened = try {
                withContext(Dispatchers.IO) { externalGameFile(incoming) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { null }
            if (opened == null) {
                Toast.makeText(this@MainActivity, R.string.external_unreadable, Toast.LENGTH_LONG).show()
                return@launch
            }
            session.pause()
            fileRequest = GameFileRequest(opened.kind, ++nextOpen)
            val models = ViewModelProvider(this@MainActivity)
            when (opened.kind) {
                GameFileKind.Xci -> models[GameFilesModel::class.java].inspect(opened.uri)
                GameFileKind.Catalog -> models[SongLibraryModel::class.java].load(opened.uri, tree = false)
                GameFileKind.Movie -> models[GameMediaSession::class.java].choose(opened.uri)
            }
            Log.i("PJDVOpen", "event=opened kind=${opened.kind}")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_MAIN)
            ViewModelProvider(this)[AppUpdates::class.java].check(newLaunch = true)
        openExternalFile(intent)
    }

    private var displayKey: Pair<Int, Int>? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = checkDisplay()
        override fun onDisplayRemoved(displayId: Int) = checkDisplay()
        override fun onDisplayChanged(displayId: Int) = checkDisplay()
    }

    private fun checkDisplay() {
        // A 180° rotation or a move to a different display can leave width and height unchanged.
        val display = window.decorView.display ?: return
        val next = display.displayId to display.rotation
        if (displayKey != null && displayKey != next) session.pause()
        displayKey = next
    }

    override fun onStart() {
        super.onStart()
        // Return from an external activity can revalidate the ETag without repeating a dismissed prompt.
        ViewModelProvider(this)[AppUpdates::class.java].check()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)
        checkDisplay()
    }

    override fun onStop() {
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        session = ViewModelProvider(this)[PreviewSession::class.java]
        guest = ViewModelProvider(this)[GuestLaunchModel::class.java]
        lifecycleScope.launch {
            snapshotFlow { session.playing || guest.showingGame }.collect { playing ->
                if (playing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    WindowInfoTracker.getOrCreate(this@MainActivity).windowLayoutInfo(this@MainActivity).collect { info ->
                        val feature = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
                        session.posture(feature?.let {
                            val b = it.bounds
                            FoldGeometry(b.left, b.top, b.right, b.bottom,
                                it.orientation == FoldingFeature.Orientation.HORIZONTAL,
                                it.isSeparating || it.occlusionType == FoldingFeature.OcclusionType.FULL,
                                it.state == FoldingFeature.State.HALF_OPENED)
                        })
                    }
                }
                while (true) {
                    session.updateInformation()
                    delay(500)
                }
            }
        }
        setContent { PreviewApp(session, guest, fileRequest) { handled -> if (fileRequest == handled) fileRequest = null } }
        if (savedInstanceState == null) openExternalFile(intent)
    }

    override fun onResume() {
        super.onResume()
        guest.setForeground(true)
        session.onForeground(true)
    }

    override fun onPause() {
        guest.setForeground(false)
        session.onForeground(false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        session.pause()
        super.onConfigurationChanged(newConfig)
    }
}

private enum class Page(val label: Int) { Library(R.string.game_files), Mods(R.string.mod_library), Preview(R.string.preview), Device(R.string.device) }

@Composable
private fun PreviewApp(session: PreviewSession, guest: GuestLaunchModel, request: GameFileRequest?, onOpened: (GameFileRequest) -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("appearance", 0) }
    var dynamic by remember { mutableStateOf(prefs.getBoolean("dynamic", Build.VERSION.SDK_INT >= 31)) }
    val dark = isSystemInDarkTheme()
    val scheme = when {
        dynamic && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme(
            primary = Color(0xff5ce6cf),
            onPrimary = Color(0xff00372e),
            primaryContainer = Color(0xff005245),
            onPrimaryContainer = Color(0xff97f7e4),
            secondary = Color(0xff89d5ff),
            onSecondary = Color(0xff00334d),
            secondaryContainer = Color(0xff13465c),
            onSecondaryContainer = Color(0xffcdeeff),
            tertiary = Color(0xffffb5c5),
            tertiaryContainer = Color(0xff5c2838),
            surface = Color(0xff0a1012),
            surfaceContainerLowest = Color(0xff060a0c),
            surfaceContainerLow = Color(0xff11191b),
            surfaceContainer = Color(0xff162023),
            surfaceContainerHigh = Color(0xff1f2b2f),
            surfaceContainerHighest = Color(0xff29373c),
            outlineVariant = Color(0xff35464b)
        )
        else -> lightColorScheme(
            primary = Color(0xff006b57),
            onPrimary = Color(0xffffffff),
            primaryContainer = Color(0xff93f5de),
            onPrimaryContainer = Color(0xff002019),
            secondary = Color(0xff4a635c),
            onSecondary = Color(0xffffffff),
            secondaryContainer = Color(0xffcde8e0),
            onSecondaryContainer = Color(0xff06201a),
            tertiary = Color(0xff416277),
            tertiaryContainer = Color(0xffc5e7ff),
            surface = Color(0xfff5fbf8),
            surfaceContainerLowest = Color(0xffffffff),
            surfaceContainerLow = Color(0xffeff5f2),
            surfaceContainer = Color(0xffe9efec),
            surfaceContainerHigh = Color(0xffe3eae6),
            surfaceContainerHighest = Color(0xffdde4e1),
            outlineVariant = Color(0xffbfc9c5)
        )
    }
    ShaderPreferenceBinding(session)
    MaterialTheme(colorScheme = scheme) {
        var page by rememberSaveable { mutableStateOf(Page.Library) }
        LaunchedEffect(request) { if (request != null) page = Page.Library }
        if (guest.showingGame) {
            val rootView = LocalView.current.rootView
            BackHandler(onBack = guest::exitGame)
            Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }
                .onPreviewKeyEvent { key -> rootView.findViewWithTag<GuestPadView>(GuestPadView.gameTag)
                    ?.forwardKey(key.nativeKeyEvent) == true }
                .background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
                Viewport(session, Modifier.fillMaxSize(), guest = true, input = guest.inputControl)
                TextButton(onClick = guest::exitGame, modifier = Modifier.align(Alignment.TopEnd).testTag("pjdv_guest_exit")) {
                    Text(stringResource(R.string.guest_back), color = Color.White)
                }
            }
            return@MaterialTheme
        }
        if (request == null && !session.playing && (page == Page.Library || page == Page.Device))
            UpdatePrompt()
        val select: (Page) -> Unit = {
            if (page != it) {
                session.pause()
                page = it
            }
        }
        Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }, color = scheme.surface) {
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                val rail = maxWidth >= 720.dp || maxWidth >= 520.dp && maxWidth > maxHeight
                val body = @Composable {
                    when (page) {
                        Page.Mods -> GameModPanel(androidx.lifecycle.viewmodel.compose.viewModel(), session.fold)
                        Page.Preview -> PreviewScreen(session)
                        Page.Library -> GameFilesScreen(request, onOpened, session, guest)
                        Page.Device -> DeviceScreen(session, dynamic, showPreview = { select(Page.Preview) }) {
                            dynamic = it
                            prefs.edit { putBoolean("dynamic", it) }
                        }
                    }
                }
                if (rail) {
                    Row(Modifier.fillMaxSize()) {
                        NavigationRail(windowInsets = WindowInsets(0), header = {
                            BrandMark(Modifier.padding(vertical = 12.dp).size(36.dp))
                        }) {
                            Page.entries.forEach { item ->
                                NavigationRailItem(selected = page == item, onClick = { select(item) },
                                    modifier = if (item == Page.Library) Modifier.testTag("pjdv_library_tab") else Modifier,
                                    icon = { PageIcon(item) }, label = { Text(stringResource(item.label)) })
                            }
                        }
                        Box(Modifier.weight(1f)) { body() }
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f)) { body() }
                        NavigationBar(windowInsets = WindowInsets(0)) {
                            Page.entries.forEach { item ->
                                NavigationBarItem(selected = page == item, onClick = { select(item) },
                                    modifier = if (item == Page.Library) Modifier.testTag("pjdv_library_tab") else Modifier,
                                    icon = { PageIcon(item) }, label = { Text(stringResource(item.label)) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BrandMark(modifier: Modifier) {
    androidx.compose.foundation.Image(
        painter = androidx.compose.ui.res.painterResource(R.drawable.pjdv_icon),
        contentDescription = null,
        modifier = modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(23))
    )
}

@Composable
private fun PageIcon(page: Page) {
    val ink = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(1.7.dp.toPx())
        if (page == Page.Mods) {
            val layer = Path().apply {
                moveTo(w * .5f, h * .12f); lineTo(w * .91f, h * .34f)
                lineTo(w * .5f, h * .56f); lineTo(w * .09f, h * .34f); close()
            }
            drawPath(layer, ink, style = stroke)
            for (y in listOf(.52f, .70f)) {
                drawLine(ink, Offset(w * .09f, h * y), Offset(w * .5f, h * (y + .22f)), stroke.width)
                drawLine(ink, Offset(w * .5f, h * (y + .22f)), Offset(w * .91f, h * y), stroke.width)
            }
        } else if (page == Page.Preview) {
            drawRoundRect(ink, Offset(w * .06f, h * .16f), Size(w * .88f, h * .68f),
                CornerRadius(3.dp.toPx()), style = stroke)
            drawPath(Path().apply {
                moveTo(w * .43f, h * .34f); lineTo(w * .64f, h * .5f)
                lineTo(w * .43f, h * .66f); close()
            }, ink)
        } else if (page == Page.Library) {
            drawPath(Path().apply {
                moveTo(w * .14f, h * .31f)
                lineTo(w * .14f, h * .77f)
                lineTo(w * .86f, h * .77f)
                lineTo(w * .86f, h * .32f)
                lineTo(w * .52f, h * .32f)
                lineTo(w * .43f, h * .23f)
                lineTo(w * .14f, h * .23f)
                close()
            }, ink, style = stroke)
        } else {
            drawRoundRect(ink, Offset(w * .23f, h * .05f), Size(w * .54f, h * .88f),
                CornerRadius(3.dp.toPx()), style = stroke)
            drawCircle(ink, 1.2.dp.toPx(), Offset(w * .5f, h * .77f))
        }
    }
}

@Composable
private fun PreviewScreen(session: PreviewSession) {
    AdaptivePanes(session.fold,
        first = { Viewport(session, it) },
        second = { PreviewControls(session, it) },
        single = {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val previewHeight = minOf(maxWidth * (9f / 16f), maxHeight * .55f)
                Column(Modifier.fillMaxSize()) {
                    Viewport(session, Modifier.fillMaxWidth().height(previewHeight))
                    PreviewControls(session, Modifier.weight(1f).fillMaxWidth())
                }
            }
        })
}

@Composable
private fun AdaptivePanes(
    fold: FoldGeometry?,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
    single: @Composable () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        var origin by remember { mutableStateOf(IntOffset.Zero) }
        val split = fold?.takeIf { it.separating || it.halfOpen }
        val width = maxWidth
        val height = maxHeight
        val horizontal = split?.horizontal == true
        val limit = if (horizontal) height else width
        val firstEnd = split?.let {
            with(density) { (if (horizontal) it.top - origin.y else it.left - origin.x).toDp() }
        }
        val secondStart = split?.let {
            with(density) { (if (horizontal) it.bottom - origin.y else it.right - origin.x).toDp() }
        }
        val hasSplit = firstEnd != null && secondStart != null && firstEnd > 0.dp && secondStart < limit
        Box(Modifier.fillMaxSize().onGloballyPositioned {
            val p = it.positionInWindow()
            origin = IntOffset(p.x.roundToInt(), p.y.roundToInt())
        }) {
            when {
                hasSplit && horizontal -> Column(Modifier.fillMaxSize()) {
                    first(Modifier.fillMaxWidth().height(firstEnd!!))
                    Spacer(Modifier.height((secondStart!! - firstEnd).coerceAtLeast(0.dp)))
                    second(Modifier.weight(1f).fillMaxWidth())
                }
                hasSplit -> Row(Modifier.fillMaxSize()) {
                    first(Modifier.fillMaxHeight().width(firstEnd!!))
                    Spacer(Modifier.width((secondStart!! - firstEnd).coerceAtLeast(0.dp)))
                    second(Modifier.weight(1f).fillMaxHeight())
                }
                width > height && width >= 540.dp -> Row(Modifier.fillMaxSize()) {
                    first(Modifier.weight(1f).fillMaxHeight())
                    second(Modifier.width((width * .32f).coerceIn(204.dp, 328.dp)).fillMaxHeight())
                }
                else -> single()
            }
        }
    }
}

/** Balanced two-pane adaptive layout for unfolded foldables, book mode, and tabletop mode. */
@Composable
internal fun AdaptiveTwoPane(
    fold: FoldGeometry?,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
    single: @Composable () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        var origin by remember { mutableStateOf(IntOffset.Zero) }
        val split = fold?.takeIf { it.separating || it.halfOpen }
        val width = maxWidth
        val height = maxHeight
        val horizontal = split?.horizontal == true
        val limit = if (horizontal) height else width
        val firstEnd = split?.let {
            with(density) { (if (horizontal) it.top - origin.y else it.left - origin.x).toDp() }
        }
        val secondStart = split?.let {
            with(density) { (if (horizontal) it.bottom - origin.y else it.right - origin.x).toDp() }
        }
        val hasSplit = firstEnd != null && secondStart != null && firstEnd > 0.dp && secondStart < limit
        Box(Modifier.fillMaxSize().onGloballyPositioned {
            val p = it.positionInWindow()
            origin = IntOffset(p.x.roundToInt(), p.y.roundToInt())
        }) {
            when {
                hasSplit && horizontal -> Column(Modifier.fillMaxSize()) {
                    first(Modifier.fillMaxWidth().height(firstEnd!!))
                    Spacer(Modifier.height((secondStart!! - firstEnd).coerceAtLeast(0.dp)))
                    second(Modifier.weight(1f).fillMaxWidth())
                }
                hasSplit -> Row(Modifier.fillMaxSize()) {
                    first(Modifier.fillMaxHeight().width(firstEnd!!))
                    Spacer(Modifier.width((secondStart!! - firstEnd).coerceAtLeast(0.dp)))
                    second(Modifier.weight(1f).fillMaxHeight())
                }
                width >= 600.dp -> Row(Modifier.fillMaxSize()) {
                    first(Modifier.weight(0.46f).fillMaxHeight())
                    second(Modifier.weight(0.54f).fillMaxHeight())
                }
                else -> single()
            }
        }
    }
}

@Composable
private fun PreviewControls(session: PreviewSession, modifier: Modifier) {
    val diag = session.diagnostics
    Column(modifier.verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BrandMark(Modifier.size(26.dp))
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary)
        }
        Text(stringResource(R.string.native_preview), style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Text(stringResource(if (session.everStarted && !session.playing) R.string.paused_note else R.string.preview_note),
            style = MaterialTheme.typography.bodyMedium)
        val label = when {
            session.playing -> R.string.pause
            session.everStarted -> R.string.resume
            else -> R.string.start
        }
        Button(onClick = { if (session.playing) session.pause() else session.play() },
            enabled = session.hasSurface && diag.state != "unsupported",
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pjdv_preview_toggle")) {
            Text(stringResource(label))
        }
        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                InfoRow(stringResource(R.string.preview_status), stringResource(when {
                    diag.state == "unsupported" -> R.string.unsupported
                    diag.state == "recovering" -> R.string.recovering
                    !session.hasSurface -> R.string.waiting
                    session.playing && diag.state == "rendering" -> R.string.running
                    session.playing -> R.string.waiting
                    session.everStarted -> R.string.paused
                    else -> R.string.ready
                }))
                InfoRow(stringResource(R.string.render_size), "1280 × 720")
                ShaderProgress(diag)
                val touch = session.contacts.ifEmpty { listOfNotNull(session.lastTap) }
                if (session.playing) {
                    InfoRow(stringResource(R.string.touch), if (touch.isEmpty()) stringResource(R.string.touch_idle)
                        else touch.joinToString("\n") { "#${it.id}  ${it.x.roundToInt()}, ${it.y.roundToInt()}" })
                }
                if ((diag.state == "unsupported" || diag.state == "recovering") && diag.message.isNotBlank())
                    Text(diag.message, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun DeviceScreen(session: PreviewSession, dynamic: Boolean, showPreview: () -> Unit, chooseColors: (Boolean) -> Unit) {
    val diag = session.diagnostics
    val unknown = stringResource(R.string.unknown)
    val deviceBlock = @Composable {
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 1.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeading(R.string.device_details)
                UpdateCheckRow()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                InfoRow(stringResource(R.string.model), "${Build.MANUFACTURER} ${Build.MODEL}")
                InfoRow(stringResource(R.string.system), "Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
                if (Build.VERSION.SDK_INT >= 31)
                    InfoRow(stringResource(R.string.soc), "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
                val fold = session.fold
                InfoRow(stringResource(R.string.posture), stringResource(when {
                    fold == null -> R.string.single
                    !fold.halfOpen -> R.string.flat
                    fold.horizontal -> R.string.tabletop
                    else -> R.string.book
                }))
                if (Build.VERSION.SDK_INT >= 31) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = dynamic,
                        role = Role.Switch, onValueChange = chooseColors), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.color_theme), style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        Switch(checked = dynamic, onCheckedChange = null)
                    }
                }
            }
        }
    }
    val graphicsBlock = @Composable {
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 1.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeading(R.string.graphics)
                InfoRow(stringResource(R.string.gpu), diag.gpu.ifBlank { unknown })
                InfoRow(stringResource(R.string.driver), if (diag.gpu.isEmpty()) unknown else diag.driver.toString())
                InfoRow(stringResource(R.string.api), diag.api.ifBlank { unknown })
                InfoRow(stringResource(R.string.validation), stringResource(
                    if (diag.gpu.isEmpty()) R.string.unknown else if (diag.validation) R.string.enabled else R.string.inactive))
                InfoRow(stringResource(R.string.output_size), if (diag.width > 0) "${diag.width} × ${diag.height}" else unknown)
                InfoRow(stringResource(R.string.frames), diag.frames.toString())
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ShaderSettings(session, showPreview)
            }
        }
    }
    // The same pane calculation as the preview keeps text and controls away from a hinge.
    AdaptivePanes(session.fold,
        first = { m -> Column(m.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) { deviceBlock() } },
        second = { m -> Column(m.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) { graphicsBlock() } },
        single = {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.device), style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                deviceBlock()
                graphicsBlock()
            }
        })
}

@Composable
private fun SectionHeading(title: Int) {
    Text(stringResource(title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary, modifier = Modifier.semantics { heading() })
}
