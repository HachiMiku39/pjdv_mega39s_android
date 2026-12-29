package org.pjdv.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.yuzu.yuzu_emu.NativeLibrary
import org.yuzu.yuzu_emu.applets.keyboard.SoftwareKeyboard.KeyboardConfig
import org.yuzu.yuzu_emu.applets.keyboard.SoftwareKeyboard.KeyboardData
import org.yuzu.yuzu_emu.utils.GameMetadata
import org.yuzu.yuzu_emu.utils.NativeConfig
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Single-title frontend. The core and the Vulkan Surface run inside PJDV's own process. */
open class EdenGameActivity : Activity(), SurfaceHolder.Callback {
    companion object {
        private const val titleId = 0x0100F3100DA46000L
        private val sessionActive = AtomicBoolean()
        @Volatile private var nativeInitialized = false
        fun root(context: Context): File = context.filesDir.toPath().toRealPath().resolve("eden").toFile()
        fun start(context: Context, uri: Uri, outputHeight: Int = 720, scopedFont: Boolean = true, unlockAll: Boolean = true) =
            start(context, uri, GameRenderMode.legacy(outputHeight), scopedFont, unlockAll)
        fun startAutoPlay(context: Context, uri: Uri, outputHeight: Int = 720, scopedFont: Boolean = true) =
            startAutoPlay(context, uri, GameRenderMode.legacy(outputHeight), scopedFont)
        fun start(context: Context, uri: Uri, mode: GameRenderMode, scopedFont: Boolean = true, unlockAll: Boolean = true) =
            launch(context, uri, mode, scopedFont, unlockAll, EdenGameActivity::class.java)
        fun startAutoPlay(context: Context, uri: Uri, mode: GameRenderMode, scopedFont: Boolean = true) =
            launch(context, uri, mode, scopedFont, false, EdenTestActivity::class.java)
        internal fun startBenchmark(context: Context, uri: Uri, height: Int) =
            launch(context, uri, GameRenderMode.legacy(height), false, false, EdenTestActivity::class.java, true)
        private fun launch(context: Context, uri: Uri, mode: GameRenderMode, scopedFont: Boolean,
                           unlockAll: Boolean, activity: Class<out EdenGameActivity>, benchmark: Boolean = false) {
            require(uri.scheme == "content")
            context.startActivity(Intent(context, activity).setData(uri)
                .putExtra(GameRenderMode.KEY, mode.name).putExtra("scoped_font", scopedFont)
                .putExtra("unlock_all", unlockAll).putExtra("benchmark", benchmark)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguagePreference.wrapContext(newBase))
    }

    protected var profileLease: java.io.Closeable? = null
    internal open fun prepareRoot(uri: Uri): File {
        val profile = root(this)
        profileLease = EdenDiagnosticRun.acquireOrdinary(profile)
        return profile
    }

    private val handler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val benchmarking get() = this is EdenTestActivity && intent.getBooleanExtra("benchmark",false)
    private var benchmark: GameBenchmark? = null
    private val input = EdenPad()
    private lateinit var frame: FrameLayout
    private lateinit var pad: GuestPadView
    private lateinit var label: TextView
    private lateinit var perfHud: GamePerfHud
    private lateinit var output: SurfaceView
    private lateinit var content: FrameLayout
    private lateinit var uri: Uri
    private var foldFeature: FoldingFeature? = null
    private var owner = false
    private var fontSession = false
    private var styleSession = false
    private var styleRequest = 0
    private var styleReported = false
    private var profileRetired = false
    private var preparing = true
    private var prepared = false
    private var runningCall = false
    private var foreground = false
    private var stopping = false
    private var coreStarted = false
    private val frameQa by lazy { BuildConfig.DEBUG && java.io.File(filesDir,"qa-game-fps.enable").isFile }
    private var renderMode = GameRenderMode.P720_60
    private val outputHeight: Int get() = renderMode.outputHeight
    private var surface: Surface? = null
    private var boundSurface: Surface? = null
    private var requestedBufferHeight = 0
    private var surfaceHeight = 0
    private var boundHeight = 0
    private var coreError = 0
    private var diagnosticRejected = false
    private var popup: AlertDialog? = null
    private var keyboard: CompletableFuture<KeyboardData>? = null

    private fun applyFoldableViewportLayout(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || !::content.isInitialized || !::pad.isInitialized) return
        val feature = foldFeature
        val isTabletop = feature != null &&
            feature.orientation == FoldingFeature.Orientation.HORIZONTAL &&
            (feature.state == FoldingFeature.State.HALF_OPENED || feature.isSeparating)

        if (isTabletop) {
            // Tabletop / Flex Mode: 16:9 game viewport above the hinge, virtual controller below the hinge.
            val hingeTop = feature!!.bounds.top.coerceIn(0, h)
            val hingeBottom = feature.bounds.bottom.coerceIn(hingeTop, h)
            val topH = hingeTop.coerceAtLeast(1)
            val bottomH = (h - hingeBottom).coerceAtLeast(1)

            val targetW = minOf(w, topH * 16 / 9)
            val targetH = (targetW * 9.0 / 16).roundToInt()
            val topMargin = ((topH - targetH) / 2).coerceAtLeast(0)
            val lp = FrameLayout.LayoutParams(targetW, targetH, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                this.topMargin = topMargin
            }
            updateLayoutParamsIfChanged(content, lp)

            reparentPad(frame)
            val padLp = FrameLayout.LayoutParams(w, bottomH, Gravity.TOP or Gravity.START).apply {
                this.topMargin = hingeBottom
            }
            updateLayoutParamsIfChanged(pad, padLp)
            return
        }

        val isSquareFoldable = w.toFloat() / h.toFloat() < 1.45f
        val targetW = minOf(w, h * 16 / 9)
        val targetH = (targetW * 9.0 / 16).roundToInt()

        if (isSquareFoldable) {
            // Unfolded large foldable (flat): align 16:9 stage cleanly near top and span controller over full window
            // so thumb buttons rest ergonomically in the lower area without obstructing rhythm notes.
            val topMargin = ((h - targetH) / 6).coerceAtLeast(0)
            val lp = FrameLayout.LayoutParams(targetW, targetH, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                this.topMargin = topMargin
            }
            updateLayoutParamsIfChanged(content, lp)

            reparentPad(frame)
            val padLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            updateLayoutParamsIfChanged(pad, padLp)
        } else {
            // Standard wide phone: centered 16:9 stage with virtual controller overlaid inside content.
            val lp = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
            updateLayoutParamsIfChanged(content, lp)

            reparentPad(content)
            val padLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            updateLayoutParamsIfChanged(pad, padLp)
        }
    }

    private fun reparentPad(targetParent: ViewGroup) {
        if (pad.parent === targetParent) return
        (pad.parent as? ViewGroup)?.removeView(pad)
        if (targetParent === frame) {
            // Keep pad above content but below status label and overlay menu.
            val contentIndex = frame.indexOfChild(content)
            frame.addView(pad, if (contentIndex >= 0) contentIndex + 1 else frame.childCount)
        } else {
            targetParent.addView(pad)
        }
    }

    private fun updateLayoutParamsIfChanged(view: View, next: FrameLayout.LayoutParams) {
        val cur = view.layoutParams as? FrameLayout.LayoutParams
        if (cur == null || cur.width != next.width || cur.height != next.height ||
            cur.gravity != next.gravity || cur.topMargin != next.topMargin || cur.leftMargin != next.leftMargin) {
            view.layoutParams = next
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val selected = intent.data
        if (selected?.scheme != "content" || !sessionActive.compareAndSet(false, true)) {
            finish(); return
        }
        owner = true
        uri = selected
        renderMode = GameRenderMode.entries.firstOrNull { it.name == intent.getStringExtra(GameRenderMode.KEY) }
            ?: GameRenderMode.legacy(intent.getIntExtra("output_height", 720))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        content = FrameLayout(this)
        frame.addView(content, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        output = SurfaceView(this)
        requestedBufferHeight = outputHeight
        output.holder.setFixedSize(outputHeight / 9 * 16, outputHeight)
        content.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val w = right - left
            val h = bottom - top
            if (w > 1 && h > 1) {
                val next = if (benchmarking) 1080 else renderMode.presentationHeight(w, h)
                if (next != requestedBufferHeight) {
                    requestedBufferHeight = next
                    output.holder.setFixedSize(next / 9 * 16, next)
                }
            }
        }
        output.holder.addCallback(this)
        content.addView(output)
        input.outputHeight=outputHeight
        pad = GuestPadView(this, input).also { it.gameViewport = output }
        content.addView(pad)
        frame.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            applyFoldableViewportLayout(r - l, b - t)
        }
        label = TextView(this).apply {
            setTextColor(Color.WHITE); setBackgroundColor(0xa6222222.toInt())
            setPadding(16, 8, 16, 8); setText(R.string.eden_checking)
        }
        frame.addView(label, FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        perfHud = GamePerfHud(this).also {
            it.setRequestedHz(renderMode.fps)
            it.diagnosticMode = frameQa || benchmarking
        }
        if (benchmarking) {
            val capture = GameBenchmark(this, output, renderMode) {
                foldFeature?.state != FoldingFeature.State.HALF_OPENED && !isInMultiWindowMode
            }
            benchmark = capture
            input.onConfirm = capture::confirm
        }
        val styleStore = VisualStyleStore(noBackupFilesDir)
        styleRequest = if (benchmarking) 0 else styleStore.read()
        attachGameOverlayMenu(this, frame, pad, perfHud, benchmark, styleRequest, uiScope)
        setContentView(frame)

        // Track foldable hinge state for automatic Tabletop Mode & unfolded layout optimization.
        uiScope.launch {
            runCatching {
                WindowInfoTracker.getOrCreate(this@EdenGameActivity)
                    .windowLayoutInfo(this@EdenGameActivity)
                    .collect { info ->
                        val nextFold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
                        if (foldFeature?.state != nextFold?.state) benchmark?.abort()
                        foldFeature = nextFold
                        applyFoldableViewportLayout(frame.width, frame.height)
                    }
            }
        }

        Thread({
            try {
                check(root(this).let { it.isDirectory || it.mkdirs() })
                val profileRoot = try { prepareRoot(uri) } catch (e: java.io.IOException) {
                    if (this is EdenTestActivity) throw StartFailure(R.string.eden_test_profile_failed)
                    else throw StartFailure(R.string.eden_profile_busy)
                }
                val appLanguage = AppLanguagePreference.read(filesDir)
                val gameLanguage = if (benchmarking) AppLanguagePreference.LANG_JA
                    else AppLanguagePreference.gameLanguage(appLanguage)
                val languageIndex = AppLanguagePreference.switchLanguageIndex(gameLanguage)
                NativeLibrary.bind(this, uri)
                System.loadLibrary("yuzu-android")
                GameDisplayBackend.takeOfflineNotice() // Clear an unconsumed notice from a prior session.
                VisualStyleBackend.configure(0, "")
                styleSession = true
                if (this is EdenTestActivity && M39AutoPlayLaunch.coreEvidence() != 0)
                    throw StartFailure(R.string.eden_test_profile_failed)
                val songProfile = if (this is EdenTestActivity) null else
                    M39SongProfiles.plan(profileRoot.toPath()).also { it.prepare() }
                if (!nativeInitialized) {
                    NativeLibrary.setAppDirectory(profileRoot.canonicalPath)
                    NativeConfig.initializeGlobalConfig()
                    NativeLibrary.initializeSystem(false)
                    NativeLibrary.initializeGpuDriver(applicationInfo.nativeLibraryDir + "/", "", "", "")
                    nativeInitialized = true
                }
                // Attach AFTER initializeGlobalConfig()/initializeSystem() so empty save_directory
                // in config.ini cannot overwrite EdenPath::SaveDir back to the stock nand folder.
                if (songProfile != null && !M39SongProfiles.attach(songProfile.domain)) {
                    throw StartFailure(R.string.eden_test_profile_failed)
                }
                if (!NativeLibrary.reloadKeys()) throw StartFailure(R.string.eden_no_keys)
                GameMetadata.resetMetadata()
                if (GameMetadata.getProgramId(uri.toString()).toLongOrNull() != titleId)
                    throw StartFailure(R.string.eden_wrong_title)
                if (this is EdenTestActivity) {
                    if (benchmarking) {
                        M39SaveUnlock.prepareSave(profileRoot, NativeLibrary.getSavePath(titleId.toString()), assets, true)
                    } else QaSongSeed.install(this, profileRoot, titleId)
                } else {
                    val ordinary = requireNotNull(songProfile)
                    val path = NativeLibrary.getSavePath(titleId.toString())
                    ordinary.seed(profileRoot.toPath(), path)
                    val unlock = intent.getBooleanExtra("unlock_all", true)
                    if (unlock) M39SaveUnlock.prepareSave(ordinary.root.toFile(), path, assets, true)
                    if (!ordinary.configure(path, unlock)) throw StartFailure(R.string.eden_test_profile_failed)
                }
                // A candidate can activate only after the core checks the actual winning game files.
                VisualStyleBackend.configure(styleRequest, styleStore.archive.absolutePath)
                EdenEffectiveFonts.configure(profileRoot, gameLanguage,intent.getBooleanExtra("scoped_font",true),assets)
                fontSession = true
                NativeConfig.setInt("language_index", languageIndex)
                // Native/720p use handheld 1×; 1080p uses native docked 1× to avoid 1.5× D32_FLOAT scaling failures on Adreno.
                if (!GameDisplayBackend.configure(renderMode.height, renderMode.fps))
                    throw StartFailure(R.string.eden_resolution_failed)
                val qaNote120 = if (!BuildConfig.DEBUG) null else runCatching {
                    File(filesDir, "qa-note-120hz.txt").takeIf { it.isFile }?.readText()?.trim()?.lowercase()
                }.getOrNull()
                val note120On = renderMode.fps == 60 && when (qaNote120) {
                    "1", "on", "true" -> true
                    "0", "off", "false" -> false
                    else -> GameRenderMode.readNote120Hz(getSharedPreferences("play_settings", 0))
                }
                val pacingOn = note120On || (BuildConfig.DEBUG && runCatching {
                    File(filesDir, "qa-frame-pacing.txt").takeIf { it.isFile }?.readText()?.trim()?.lowercase() in setOf("1", "on", "true")
                }.getOrDefault(false))
                runCatching { GameDisplayBackend.setFramePacing(pacingOn) }
                runCatching { GameDisplayBackend.setNote120Hz(note120On) }
                val modeHz = output.display?.refreshRate ?: 0f
                runCatching { GameDisplayBackend.setPhysicalRefreshHz(modeHz) }
                Log.i("PJDVDisplay", "frame_pacing=$pacingOn note_120hz=$note120On target_fps=${renderMode.fps} mode_hz=$modeHz")
                val docked = if (outputHeight == 1080) 1 else 0
                val scale = 3
                NativeConfig.setInt("backend", 1)
                NativeConfig.setInt("use_docked_mode", docked)
                NativeConfig.setInt("resolution_setup", scale)
                // Eden ScalingFilter: Bilinear = 1, Catmull-Rom bicubic = 2, Fsr = 6.
                val filterOverride = if (!BuildConfig.DEBUG) null else runCatching {
                    File(filesDir, "qa-scaling-filter.txt").takeIf { it.isFile }?.readText()?.trim()?.lowercase()
                }.getOrNull()
                val scalingFilter = when {
                    renderMode.height == 720 && filterOverride == "fsr" -> 6
                    renderMode.height == 720 && filterOverride == "bilinear" -> 1
                    renderMode.height == 720 -> 2
                    else -> 1
                }
                NativeConfig.setInt("scaling_filter", scalingFilter)
                NativeConfig.setBoolean("use_speed_limit", true)
                NativeConfig.setShort("speed_limit", 100)
                if (NativeConfig.getInt("backend", false) != 1 ||
                    NativeConfig.getInt("use_docked_mode", false) != docked ||
                    NativeConfig.getInt("language_index", false) != languageIndex ||
                    NativeConfig.getInt("resolution_setup", false) != scale ||
                    (benchmarking && NativeConfig.getInt("scaling_filter", false) != scalingFilter) ||
                    !NativeConfig.getBoolean("use_speed_limit", false) ||
                    NativeConfig.getShort("speed_limit", false).toInt() != 100)
                    throw StartFailure(R.string.eden_resolution_failed)
                runOnUiThread {
                    preparing = false
                    prepared = true
                    if (stopping || isDestroyed) releaseOwner() else reconcile()
                }
            } catch (e: Throwable) {
                if (e is VirtualMachineError || e is ThreadDeath) throw e
                Log.w("PJDVEden","prepare failed: " + e.javaClass.simpleName)
                val reason = when (e) {
                    is LinkageError -> R.string.eden_core_missing
                    is StartFailure -> e.messageId
                    else -> R.string.eden_document_failed
                }
                runOnUiThread {
                    preparing=false
                    if (!isDestroyed && !stopping) showFailure(getString(reason)) else releaseOwner()
                }
            }
        }, "PJDV-Eden-prepare").start()
    }

    private class StartFailure(val messageId: Int) : Exception()
    private fun releaseOwner() {
        if (!owner) return
        owner=false
        if (::perfHud.isInitialized) perfHud.resetSample()
        NativeLibrary.release(this)
        handler.removeCallbacks(poll)
        val lease=profileLease
        profileLease=null
        Thread({
            try {
                if (styleSession) VisualStyleBackend.configure(0, "")
                if (fontSession) EdenEffectiveFonts.clear()
            } finally {
                try { lease?.close() } catch (_: java.io.IOException) {
                    Log.w("PJDVEden","Unable to retire the isolated session completely")
                }
            }
            runOnUiThread {
                profileRetired=true
                // Eden captures SaveDir in its VFS at initialization. The next
                // profile must use a new core, even after a failed boot.
                retireTestProcessIfFinished()
            }
        }, "PJDV-Eden-release").start()
    }
    private fun retireTestProcessIfFinished() {
        val suffix = if (this is EdenTestActivity) ":eden_test" else ":eden"
        if (profileRetired && isDestroyed &&
            android.app.Application.getProcessName() == packageName + suffix)
            android.os.Process.killProcess(android.os.Process.myPid())
    }
    private fun showFailure(reason: String) {
        label.text = reason
        label.visibility = View.VISIBLE
        AlertDialog.Builder(this).setMessage(reason).setPositiveButton(android.R.string.ok) { _,_ -> leave() }
            .setOnCancelListener { leave() }.show()
    }
    private val poll = object : Runnable {
        override fun run() {
            if (!runningCall) return
            reconcile()
            if (coreStarted && foreground && !stopping && owner &&
                GameDisplayBackend.takeOfflineNotice()) {
                android.widget.Toast.makeText(this@EdenGameActivity, R.string.eden_service_unavailable,
                    android.widget.Toast.LENGTH_LONG).show()
            }
            if (!styleReported && styleRequest != 0 && coreStarted && foreground && !stopping) {
                // Eden signals core start before mounting the program filesystem.
                val result = VisualStyleBackend.status()
                if (result != 0) {
                    styleReported = true
                    if (result != styleRequest)
                        android.widget.Toast.makeText(this@EdenGameActivity, activeStyleLabel(styleRequest, result),
                            android.widget.Toast.LENGTH_LONG).show()
                }
            }
            val active = (frameQa || perfHud.enabledForPlayer) && coreStarted && foreground &&
                    !stopping && NativeLibrary.isRunning() && !NativeLibrary.isPaused()
            if (BuildConfig.DEBUG && active && foreground) {
                val trigger = File(filesDir, "qa-draw-probe.trigger")
                if (trigger.isFile && trigger.delete()) {
                    runCatching { GameDisplayBackend.armDrawProbe() }
                }
                val noteTrigger = File(filesDir, "qa-note-probe.trigger")
                if (noteTrigger.isFile && noteTrigger.delete()) {
                    runCatching { GameDisplayBackend.armNoteProbe() }
                }
            }
            perfHud.sampleIfDue(active, frameQa)
            if (runningCall) handler.postDelayed(this, 150)
        }
    }
    private fun reconcile() {
        if (!owner || !prepared) return
        val valid = surface?.takeIf { it.isValid }
        if (stopping || !foreground || valid == null) {
            input.enabled = false
            if (runningCall && NativeLibrary.isRunning()) {
                if (stopping) NativeLibrary.stopEmulation()
                else if (!NativeLibrary.isPaused()) NativeLibrary.pauseEmulation()
            }
            return
        }
        if (boundSurface !== valid) {
            if (boundSurface != null) NativeLibrary.surfaceDestroyed()
            NativeLibrary.surfaceChanged(valid)
            boundSurface=valid
            boundHeight=surfaceHeight
        } else if (boundHeight != surfaceHeight) {
            GameDisplayBackend.refreshWindowSize()
            boundHeight=surfaceHeight
        }
        if (!runningCall) {
            runningCall=true
            label.setText(R.string.eden_loading)
            Thread({
                try { NativeLibrary.run(uri.toString(),0,true) }
                finally {
                    runOnUiThread {
                        runningCall=false
                        input.enabled=false
                        if (boundSurface != null) { NativeLibrary.surfaceDestroyed(); boundSurface=null }
                        releaseOwner()
                        if (!isDestroyed && !isFinishing) {
                            if (diagnosticRejected || (this is EdenTestActivity && M39AutoPlayLaunch.coreEvidence()<0))
                                showFailure(getString(R.string.eden_autoplay_rejected))
                            else if (coreError != 0) showFailure(getString(R.string.eden_core_error,coreError))
                            else finish()
                        }
                    }
                }
            }, "PJDV-Eden-game").start()
            handler.post(poll)
        } else if (NativeLibrary.isRunning()) {
            if (NativeLibrary.isPaused()) NativeLibrary.unpauseEmulation()
            input.enabled=coreStarted
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (benchmarking && (width != 1920 || height != 1080)) benchmark?.abort()
        surfaceHeight=height
        input.outputHeight=height
        surface=holder.surface
        if (prepared) runCatching { GameDisplayBackend.setPhysicalRefreshHz(output.display?.refreshRate ?: 0f) }
        reconcile()
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        benchmark?.abort()
        surface=null
        reconcile()
        if (boundSurface != null) { NativeLibrary.surfaceDestroyed();boundSurface=null }
    }
    override fun onResume() { super.onResume();foreground=true;reconcile() }
    @Deprecated("Activity result for the system document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode == GameBenchmark.EXPORT && resultCode == RESULT_OK)
            data?.data?.let { benchmark?.save(it) }
    }
    override fun onPause() {
        benchmark?.abort()
        foreground=false
        if (::perfHud.isInitialized) perfHud.resetSample()
        reconcile()
        super.onPause()
    }
    @Deprecated("Also dispatched through legacy back on Android 13+ via manifest")
    override fun onBackPressed() { leave() }
    private fun leave() {
        stopping=true; closeKeyboard(); reconcile()
        if (!runningCall) finish()
    }
    override fun onDestroy() {
        benchmark?.close()
        uiScope.cancel()
        stopping=true;closeKeyboard();reconcile()
        if (!runningCall && !preparing) releaseOwner()
        super.onDestroy()
        handler.post { retireTestProcessIfFinished() }
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        if (::pad.isInitialized && input.enabled && pad.forwardKey(event)) true else super.dispatchKeyEvent(event)
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        if (::pad.isInitialized && input.enabled && pad.forwardMotion(event)) true else super.dispatchGenericMotionEvent(event)

    fun onCoreStarted() = runOnUiThread {
        if (!owner || stopping) return@runOnUiThread
        if (coreStarted) return@runOnUiThread
        if (this is EdenTestActivity && M39AutoPlayLaunch.coreEvidence() != 1) {
            diagnosticRejected = true
            leave()
            return@runOnUiThread
        }
        coreStarted=true;label.visibility=View.GONE
        Log.i("PJDVStyle", "started request=$styleRequest")
        Log.i("PJDVEden","event=core_started title=0100F3100DA46000")
        reconcile()
    }
    fun onCoreExit(code: Int) { if (code != 0) runOnUiThread { coreError=code } }
    fun onProgramChange(index: Int) { if (index != 0) runOnUiThread { coreError=-1;leave() } }
    fun onShaderProgress(stage: Int, done: Int, total: Int) = runOnUiThread {
        if (owner && !coreStarted && stage == 1 && total>0)
            label.text=getString(R.string.eden_shader_progress,done,total)
    }
    private fun closeKeyboard() {
        keyboard?.complete(KeyboardData(1,""));keyboard=null
        popup?.dismiss();popup=null
    }
    fun requestText(config: KeyboardConfig): KeyboardData {
        if (Looper.myLooper() == Looper.getMainLooper()) return KeyboardData(1,"")
        val result = CompletableFuture<KeyboardData>()
        runOnUiThread {
            if (stopping || isDestroyed || isFinishing) { result.complete(KeyboardData(1,""));return@runOnUiThread }
            closeKeyboard();keyboard=result
            val entry=EditText(this).apply {
                setSingleLine(!config.enable_return_button);hint=config.guide_text;setText(config.initial_text)
                if (config.max_text_length>0) filters=arrayOf(InputFilter.LengthFilter(config.max_text_length))
                if (config.password_mode!=0) transformationMethod=android.text.method.PasswordTransformationMethod.getInstance()
            }
            val builder=AlertDialog.Builder(this).setTitle(config.header_text).setMessage(config.sub_text).setView(entry)
                .setCancelable(!config.disable_cancel_button).setPositiveButton(config.ok_text?.takeIf { it.isNotBlank() } ?: getString(android.R.string.ok),null)
            if (!config.disable_cancel_button) builder.setNegativeButton(android.R.string.cancel) { _,_ -> result.complete(KeyboardData(1,"")) }
            val dialog=builder.create(); popup=dialog
            dialog.setOnDismissListener { result.complete(KeyboardData(1,""));if (popup===dialog) {popup=null;keyboard=null} }
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (entry.length() >= config.min_text_length) {
                    result.complete(KeyboardData(0,entry.text.toString()));dialog.dismiss()
                }
            }
        }
        return try { result.get() } catch (_: InterruptedException) {Thread.currentThread().interrupt();KeyboardData(1,"")}
    }
}


/** Separate app-private process. It can only run after a verified temporary profile is prepared. */
class EdenTestActivity : EdenGameActivity() {
    override fun prepareRoot(uri: Uri): File {
        check(android.app.Application.getProcessName()==packageName + ":eden_test")
        val run = M39AutoPlayLaunch.prepareForActivity(this,root(this),uri,!benchmarking)
        profileLease=run
        return run.root
    }
}
