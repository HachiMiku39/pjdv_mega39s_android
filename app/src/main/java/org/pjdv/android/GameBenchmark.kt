package org.pjdv.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.AtomicFile
import android.view.SurfaceView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** An opt-in run belongs to one foreground :eden_test session. No key or storage
 * permissions are needed by this observer. The normal save is never opened here. */
internal class GameBenchmark(
    private val activity: Activity,
    private val output: SurfaceView,
    private val mode: GameRenderMode,
    private val fullScreen: () -> Boolean
) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var armed = false
    private var running = false
    private var finishing = false
    private var closed = false
    private var origin = 0L
    private var geometry = ""
    private data class Result(val summary: String, val metrics: BenchmarkMetrics, val samples: JSONArray)
    private var result: Result? = null
    private var report: String? = null
    private var samples = JSONArray() // only accessed on the serial worker
    private var lastSample = -1L
    private var directory: File? = null
    private var markerOK = false
    private var startMainFrames = 0L
    private var startExtraNoteFrames = 0L
    private var startSwapchainGen = 0L
    private var startDisplayModeHz = 0f

    val actionTitle get() = when {
        result != null -> R.string.bench_result
        running || armed -> R.string.bench_cancel
        else -> R.string.bench_arm
    }

    fun menu() {
        if (finishing || closed) return
        if (running || armed) return abort()
        val measured = result
        if (measured != null) {
            AlertDialog.Builder(activity).setTitle(R.string.bench_result)
                .setView(BenchmarkPlot.dialog(activity,measured.summary,measured.metrics,measured.samples))
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.bench_save) { _, _ -> export() }
                .setNegativeButton(R.string.bench_arm) { _, _ -> armDialog() }.show()
        } else armDialog()
    }

    private fun armDialog() {
        AlertDialog.Builder(activity).setTitle(R.string.bench_title).setMessage(R.string.bench_guide)
            .setPositiveButton(R.string.bench_arm) { _, _ ->
                val frame = output.holder.surfaceFrame
                if (!fullScreen() || dimensions().getString("panel") == "unknown" ||
                    frame.width() != 1920 || frame.height() != 1080 || output.display == null ||
                    runCatching { M39AutoPlayLaunch.coreEvidence() }.getOrNull() != 1) {
                    toast(R.string.bench_failed)
                } else {
                    result = null
                    armed = true
                    toast(R.string.bench_next)
                }
            }.setNegativeButton(android.R.string.cancel,null).show()
    }

    private fun dimensions(): JSONObject {
        val display = output.display
        val physical = display?.mode
        val w = physical?.physicalWidth ?: 0
        val h = physical?.physicalHeight ?: 0
        val panel = benchmarkPanel(display)
        val frame = output.holder.surfaceFrame
        return JSONObject().put("panel", panel).put("display_px", JSONArray(listOf(max(w,h),min(w,h))))
            .put("surface_px", JSONArray(listOf(frame.width(), frame.height())))
            .put("viewport_px", JSONArray(listOf(output.width, output.height)))
            .put("display_id",display?.displayId ?: -1).put("rotation",display?.rotation ?: -1)
    }

    // Timestamp a real A-down edge. Defer I/O until after the input dispatch.
    fun confirm() {
        if (!armed || closed) return
        val start = System.nanoTime()
        if (output.display == null || !output.holder.surface.isValid) return abort()
        armed = false
        origin = start
        geometry = dimensions().toString()
        val filterOverride = if (!BuildConfig.DEBUG) null else runCatching {
            File(activity.filesDir, "qa-scaling-filter.txt").takeIf { it.isFile }?.readText()?.trim()?.lowercase()
        }.getOrNull()
        val activeFilter = when {
            mode.height == 720 && filterOverride == "fsr" -> "fsr"
            mode.height == 720 && filterOverride == "bilinear" -> "bilinear"
            mode.height == 720 -> "catmull-rom"
            else -> "bilinear"
        }
        val qaNote120 = if (!BuildConfig.DEBUG) null else runCatching {
            File(activity.filesDir, "qa-note-120hz.txt").takeIf { it.isFile }?.readText()?.trim()?.lowercase()
        }.getOrNull()
        val note120On = mode.fps == 60 && when (qaNote120) {
            "1", "on", "true" -> true
            "0", "off", "false" -> false
            else -> GameRenderMode.readNote120Hz(activity.getSharedPreferences("play_settings", 0))
        }
        val meta = JSONObject(geometry).put("schema",1).put("model",Build.MODEL)
            .put("profile", if (note120On) HIGH_REFRESH_PROFILE else "ghost-rule-extreme-v1")
            .put("selection","operator")
            .put("language","ja").put("scale",1)
            .put("app",activity.packageManager.getPackageInfo(activity.packageName,0).versionName)
            .put("song","Ghost Rule").put("difficulty","EXTREME").put("mode","rhythm")
            .put("autoplay",true).put("mods",false).put("outfit","default").put("target_fps",60)
            .put("notes_target_hz", if (note120On) 120 else 60)
            .put("composition", if (note120On) "independent-note-ui" else "native")
            .put("render_px",JSONArray(listOf(mode.height / 9 * 16,mode.height)))
            .put("filter",activeFilter)
            .put("window_s",JSONArray(listOf(24,214)))
        val header = meta.toString()
        val beforeCounters = runCatching { GameDisplayBackend.timingCounters() }.getOrNull()
        startMainFrames = beforeCounters?.getOrNull(0) ?: 0L
        startExtraNoteFrames = beforeCounters?.getOrNull(1) ?: 0L
        startSwapchainGen = beforeCounters?.getOrNull(4) ?: 0L
        startDisplayModeHz = output.display?.refreshRate ?: 0f
        if (runCatching { GameDisplayBackend.beginTiming() }.isFailure) return toast(R.string.bench_failed)
        running = true
        lastSample = -1L
        io.execute {
            samples = JSONArray()
            directory = activity.getExternalFilesDir(null)?.let { File(it,"benchmarks") }
            markerOK = marker(start,"running",header)
        }
        main.post(object: Runnable {
            override fun run() {
                if (!running || start != origin) return
                if (!fullScreen() || geometry != dimensions().toString() || !output.holder.surface.isValid) return abort()
                val now = System.nanoTime() - start
                if (now >= BENCH_TO + 1_000_000_000L) return finish(header, start)
                val second = now / 1_000_000_000L
                if (now in BENCH_FROM until BENCH_TO && lastSample != second) {
                    lastSample = second
                    io.execute { sample(start) }
                }
                main.postDelayed(this, 250)
            }
        })
    }

    private fun sample(start: Long) {
        val now = System.nanoTime() - start
        if (now !in BENCH_FROM until BENCH_TO) return
        val battery = runCatching {
            activity.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,Int.MIN_VALUE)
            ?.takeIf { it in -400..1200 }?.div(10.0)
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED,-1)?.takeIf { it >= 0 }
        samples.put(JSONObject().put("s",now / 1e9).put("battery_c",temp ?: JSONObject.NULL)
            .put("rss_mib",residentKiB()?.div(1024.0) ?: JSONObject.NULL)
            .put("plugged",plugged?.let { it != 0 } ?: JSONObject.NULL))
    }

    private fun finish(header: String, start: Long) {
        running = false
        finishing = true
        val frames = GameDisplayBackend.endTiming()
        val endCounters = runCatching { GameDisplayBackend.timingCounters() }.getOrNull()
        val endMainFrames = (endCounters?.getOrNull(0) ?: startMainFrames) - startMainFrames
        val endExtraNoteFrames = (endCounters?.getOrNull(1) ?: startExtraNoteFrames) - startExtraNoteFrames
        val endSwapchainGen = endCounters?.getOrNull(4) ?: startSwapchainGen
        val timingExt = (endCounters?.getOrNull(5) ?: 0L) == 1L
        val timingFailed = (endCounters?.getOrNull(6) ?: 0L) == 1L
        val droppedMeta = endCounters?.getOrNull(8) ?: 0L
        val endDisplayModeHz = (output.display?.refreshRate ?: startDisplayModeHz)
            .toDouble().takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val safeStartDisplayModeHz = startDisplayModeHz
            .toDouble().takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        io.execute {
            val metrics = BenchmarkMetrics(frames,start)
            val issues = JSONArray()
            if (!metrics.complete) issues.put("no-complete-vulkan-history")
            val meta = JSONObject(header)
            val panel = meta.getString("panel")
            val profile = listOf("app","profile","display_id","display_px","viewport_px")
                .joinToString("|") { meta.get(it).toString() }
            val isHighRefresh = meta.optString("profile") == HIGH_REFRESH_PROFILE
            val isBaselineFilter = !isHighRefresh &&
                meta.getString("filter") == (if (mode.height == 720) "catmull-rom" else "bilinear")
            val decision = if (isBaselineFilter) {
                PanelAdvice.resolve(mode.height, metrics.suggest(mode.height),
                    System.currentTimeMillis(), BenchSummary.previous720(activity,panel,profile))
            } else PanelAdvice(if (isHighRefresh) null else metrics.suggest(mode.height), 0L)
            val advice = decision.pick
            val summary = BenchSummary(mode.height, if (metrics.complete) metrics.fps() else null,
                if (metrics.complete) metrics.worstFive else null, advice)
            val kept = if (isBaselineFilter) summary.save(activity,panel,profile,decision.passed720At) else true
            val hrJson = if (isHighRefresh && metrics.complete) {
                metrics.assessHighRefresh(
                    mode.height,
                    HighRefreshConfig(
                        sourceTargetFps = 60,
                        requestedHz = mode.fps,
                        displayModeHz = endDisplayModeHz,
                        notesTargetHz = meta.optInt("notes_target_hz", 120),
                        composition = meta.optString("composition", "independent-note-ui"),
                        filter = meta.getString("filter")
                    ),
                    mainFrames = endMainFrames,
                    extraNoteFrames = endExtraNoteFrames
                )?.let { hr ->
                    JSONObject()
                        .put("profile", hr.profile)
                        .put("fps", hr.fps)
                        .put("worst_5s", hr.worstFive)
                        .put("p95_ms", hr.p95)
                        .put("p99_ms", hr.p99)
                        .put("long_frames", hr.longFrames)
                        .put("max_gap_ms", hr.maxGapMs)
                        .put("main_frames", hr.mainFrames)
                        .put("extra_note_frames", hr.extraNoteFrames)
                        .put("main_passes_60", hr.mainPasses60)
                        .put("high_refresh_ready", hr.highRefreshReady)
                        .put("fallback_reason", hr.fallbackReason ?: JSONObject.NULL)
                }
            } else null
            val diagnostics = JSONObject()
                .put("requested_hz", mode.fps)
                .put("display_mode_hz", endDisplayModeHz)
                .put("start_display_mode_hz", safeStartDisplayModeHz)
                .put("main_frames", endMainFrames)
                .put("extra_note_frames", endExtraNoteFrames)
                .put("swapchain_gen_start", startSwapchainGen)
                .put("swapchain_gen_end", endSwapchainGen)
                .put("swapchain_changed", endSwapchainGen != startSwapchainGen)
                .put("timing_ext", timingExt)
                .put("timing_failed", timingFailed)
                .put("dropped_meta_count", droppedMeta)
            val jsonObj = JSONObject(header).put("source","vulkan").put("synthetic",false)
                .put("assessment",summary.json())
                .put("diagnostics",diagnostics)
                .put("times_ns",JSONArray(metrics.times)).put("telemetry",samples)
                .put("problems",issues)
            if (hrJson != null) jsonObj.put("high_refresh", hrJson)
            val json = jsonObj.toString()
            val saved = write("latest.json",json)
            val linked = marker(start,if (saved && markerOK) "done" else "failed",header)
            val stat = if (metrics.complete)
                String.format(Locale.ROOT,"%.2f FPS · P95 %.2f / P99 %.2f ms\n>50 ms × %d · max %.2f ms",
                    metrics.fps(),metrics.percentile(95),metrics.percentile(99),
                    metrics.longFrames,metrics.percentile(100))
            else activity.getString(R.string.bench_no_frames)
            fun values(key: String) = (0 until samples.length()).mapNotNull {
                samples.getJSONObject(it).optDouble(key).takeIf { v -> v.isFinite() }
            }
            val temp = values("battery_c")
            val mem = values("rss_mib")
            val adviceText = if (advice != null) {
                advice.describe(activity) + "\n" +
                    activity.getString(advice.explanation()) +
                    "\n" + activity.getString(R.string.bench_rates,metrics.fps(),metrics.worstFive)
            } else activity.getString(R.string.bench_insufficient)
            fun size(name: String) = meta.getJSONArray(name).let { it.getInt(0).toString()+"×"+it.getInt(1) }
            val line = adviceText + "\n\n" + String.format(Locale.ROOT,"%s · %s · %dp → 1080p\nViewport %s · Display %s\nVulkan · 24–214 s\n%s\n",
                Build.MODEL,meta.getString("panel"),mode.height,size("viewport_px"),size("display_px"),stat) +
                "Battery " + (temp.firstOrNull() ?: "—") + " → " + (temp.lastOrNull() ?: "—") +
                " °C · RSS peak " + (mem.maxOrNull()?.toInt() ?: "—") + " MiB" +
                if (saved && linked && markerOK && kept) "" else "\n" + activity.getString(R.string.bench_io)
            main.post {
                if (!closed) {
                    finishing = false
                    result = Result(line, metrics, samples)
                    report = json
                    if (advice != null) Toast.makeText(activity,advice.describe(activity),Toast.LENGTH_LONG).show()
                    else toast(R.string.bench_done)
                }
            }
        }
    }

    fun abort() {
        if (!running && !armed) return
        armed = false
        if (running) {
            running = false
            GameDisplayBackend.endTiming()
            val start = origin
            io.execute { marker(start,"aborted","{}") }
        }
        toast(R.string.bench_failed)
    }

    fun close() {
        abort()
        closed = true
        main.removeCallbacksAndMessages(null)
        io.shutdown()
    }

    private fun marker(start: Long,state: String,header: String) = write("active.json",
        JSONObject(header).put("start_ns",start).put("pid",Process.myPid()).put("state",state).toString())

    private fun write(name: String, value: String): Boolean = runCatching {
        val dir = checkNotNull(directory)
        check(dir.isDirectory || dir.mkdirs())
        val file = AtomicFile(File(dir,name))
        val stream = file.startWrite()
        try {
            stream.write(value.toByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }.isSuccess

    private fun toast(message: Int) = Toast.makeText(activity,message,Toast.LENGTH_SHORT).show()

    @Suppress("DEPRECATION")
    private fun export() {
        val create = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json").putExtra(Intent.EXTRA_TITLE,"ghost-rule.json")
        runCatching { activity.startActivityForResult(create,EXPORT) }.onFailure { toast(R.string.bench_io) }
    }

    fun save(uri: Uri) {
        val text = report ?: return
        io.execute {
            val ok = runCatching {
                checkNotNull(activity.contentResolver.openOutputStream(uri,"wt")).use { it.write(text.toByteArray()) }
            }.isSuccess
            main.post { if (!closed) toast(if (ok) R.string.bench_saved else R.string.bench_io) }
        }
    }

    companion object { const val EXPORT = 13970 }
}
