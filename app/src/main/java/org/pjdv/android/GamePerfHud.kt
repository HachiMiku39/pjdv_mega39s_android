package org.pjdv.android

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.View
import android.widget.TextView
import org.yuzu.yuzu_emu.NativeLibrary
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToInt

/** One reader for Eden's reset-on-read counters. All calls run on the game activity's UI thread. */
internal class GamePerfHud(context: Context) : TextView(context) {
    private var previousBootNs = 0L
    private var previousCpuMs = 0L
    private var previousPresents = 0L
    private var previousMainFrames = 0L
    private var previousExtraNoteFrames = 0L
    private var previousActualPresents = 0L
    private var choreographerActive = false
    private var choreographerTicks = 0L
    private var previousChoreoTicks = 0L
    private var requestedHz = 60

    var enabledForPlayer = false
        set(value) {
            if (field != value) {
                field = value
                visibility = if (value) View.VISIBLE else View.GONE
                if (value) text = "FPS —\nCPU —\nRAM —"
            }
        }

    var diagnosticMode = false
        set(value) {
            if (field != value) {
                field = value
                if (!value) stopChoreographer()
            }
        }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!choreographerActive) return
            choreographerTicks++
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        val density = resources.displayMetrics.density
        val horizontal = (10 * density).roundToInt()
        val vertical = (6 * density).roundToInt()
        setPadding(horizontal, vertical, horizontal, vertical)
        background = GradientDrawable().apply {
            cornerRadius = 10 * density
            setColor(0xc4101618.toInt())
            setStroke((1 * density).roundToInt().coerceAtLeast(1), 0x2effffff)
        }
        setTextColor(0xf2f2f7f6.toInt())
        typeface = Typeface.MONOSPACE
        textSize = 11f
        setLineSpacing(2f * density, 1f)
        includeFontPadding = true
        visibility = View.GONE
    }

    fun setRequestedHz(hz: Int) {
        requestedHz = hz
    }

    fun stopChoreographer() {
        if (choreographerActive) {
            choreographerActive = false
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }
    }

    private fun startChoreographer() {
        if (!choreographerActive) {
            choreographerActive = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    override fun onDetachedFromWindow() {
        stopChoreographer()
        super.onDetachedFromWindow()
    }

    fun resetSample() {
        stopChoreographer()
        previousBootNs = 0L
        previousMainFrames = 0L
        previousExtraNoteFrames = 0L
        previousActualPresents = 0L
        previousChoreoTicks = choreographerTicks
        if (enabledForPlayer) text = "FPS —\nCPU —\nRAM —"
    }

    fun sampleIfDue(active: Boolean, qa: Boolean) {
        val detailed = qa || diagnosticMode
        if (!active || !(qa || diagnosticMode || enabledForPlayer)) {
            if (previousBootNs != 0L || choreographerActive) resetSample()
            return
        }
        if (detailed) startChoreographer() else stopChoreographer()
        val bootNs = SystemClock.elapsedRealtimeNanos()
        val deltaNs = bootNs - previousBootNs
        if (previousBootNs != 0L && deltaNs < 1_000_000_000L) return
        val monoNs = System.nanoTime()
        val cpuMs = Process.getElapsedCpuTime()
        // 100% CPU represents one fully occupied core in this game process.
        val cpuPercent = (cpuMs - previousCpuMs) * 100_000_000.0 / deltaNs
        val priming = previousBootNs == 0L
        previousBootNs = bootNs
        previousCpuMs = cpuMs
        val presents = GameDisplayBackend.presentCount()
        val presentFps = (presents - previousPresents) * 1e9 / deltaNs
        previousPresents = presents
        val counters = runCatching { GameDisplayBackend.timingCounters() }.getOrNull()
        val mainFrames = counters?.getOrNull(0) ?: 0L
        val extraNoteFrames = counters?.getOrNull(1) ?: 0L
        val actualPresentCount = counters?.getOrNull(2) ?: 0L
        val lastPresentNs = counters?.getOrNull(3) ?: 0L
        val swapchainGen = counters?.getOrNull(4) ?: 0L
        val timingAvailable = (counters?.getOrNull(5) ?: 0L) == 1L
        val timingFailed = (counters?.getOrNull(6) ?: 0L) == 1L
        val captureActive = (counters?.getOrNull(7) ?: 0L) != 0L
        val actualPresentDelta = actualPresentCount - previousActualPresents
        val actualPresentReset = actualPresentDelta < 0L
        val mainFps = (mainFrames - previousMainFrames) * 1e9 / deltaNs
        val extraNoteFps = (extraNoteFrames - previousExtraNoteFrames) * 1e9 / deltaNs
        val actualPresentFps = actualPresentDelta * 1e9 / deltaNs
        val choreoHz = (choreographerTicks - previousChoreoTicks) * 1e9 / deltaNs
        previousMainFrames = mainFrames
        previousExtraNoteFrames = extraNoteFrames
        previousActualPresents = actualPresentCount
        previousChoreoTicks = choreographerTicks
        val modeHz = (display?.refreshRate ?: 0f).takeIf { it.isFinite() && it > 0f } ?: 0f
        val droppedMeta = counters?.getOrNull(8) ?: 0L
        val refreshNs = counters?.getOrNull(9) ?: 0L
        val pacedTotal = counters?.getOrNull(10) ?: 0L
        val skippedPaceTotal = counters?.getOrNull(11) ?: 0L
        val nc = runCatching { GameDisplayBackend.noteCounters() }.getOrElse { LongArray(0) }
        val noteLog = if (nc.size >= 10) {
            "note_sig=${nc[0]} note_act=${nc[1]} note_snaps=${nc[2]} note_p=${nc[3]} " +
                "note_ex=${nc[6]} note_drop=${nc[7]} note_q=${nc[8]} note_st=${nc[9]} "
        } else ""
        val values = NativeLibrary.getPerfStats()
        if (priming || values.size != 4) return
        val rssKiB = residentKiB()
        val hasActualTiming = timingAvailable && captureActive && !timingFailed && lastPresentNs > 0L
        if (detailed) {
            Log.i(
                "PJDVFrames",
                "boot_ns=$bootNs mono_ns=$monoNs dt_ns=$deltaNs " +
                    "mode_hz=${String.format(Locale.ROOT, "%.1f", modeHz)} " +
                    "choreo_hz=${String.format(Locale.ROOT, "%.1f", choreoHz)} " +
                    "requested_hz=$requestedHz " +
                    "main_fps=${String.format(Locale.ROOT, "%.2f", mainFps)} main_total=$mainFrames " +
                    "extra_note_fps=${String.format(Locale.ROOT, "%.2f", extraNoteFps)} extra_note_total=$extraNoteFrames " +
                    "actual_present_ok=$hasActualTiming actual_present_reset=$actualPresentReset " +
                    "actual_present_fps=${if (hasActualTiming && !actualPresentReset) String.format(Locale.ROOT, "%.2f", actualPresentFps) else "none"} " +
                    "swapchain_gen=$swapchainGen dropped_meta=$droppedMeta timing_ext=$timingAvailable timing_failed=$timingFailed " +
                    "refresh_ns=$refreshNs paced=$pacedTotal skipped_pace=$skippedPaceTotal " +
                    noteLog +
                    "present_fps=$presentFps vk_presents=$presents " +
                    "system_fps=${values[0]} guest_fps_smoothed=${values[1]} system_frame_s=${values[2]} speed=${values[3]} " +
                    "cpu_percent=$cpuPercent rss_kib=${rssKiB ?: -1}"
            )
        }
        if (enabledForPlayer) {
            val fps = presentFps.takeIf { it.isFinite() && it >= 0 }
                ?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—"
            val ram = rssKiB?.let { "%.0f MiB".format(Locale.ROOT, it / 1024.0) } ?: "—"
            if (detailed) {
                val mainText = mainFps.takeIf { it.isFinite() && it >= 0 }
                    ?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—"
                val extraText = extraNoteFps.takeIf { it.isFinite() && it >= 0 }
                    ?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—"
                val actualText = when {
                    !hasActualTiming -> "无上屏数据"
                    actualPresentReset -> "—"
                    actualPresentFps.isFinite() && actualPresentFps >= 0 ->
                        String.format(Locale.ROOT, "%.1f", actualPresentFps)
                    else -> "—"
                }
                val panelText = if (modeHz > 0f) String.format(Locale.ROOT, "%.1f", modeHz) else "—"
                val cbText = if (choreoHz.isFinite() && choreoHz >= 0) String.format(Locale.ROOT, "%.1f", choreoHz) else "—"
                text = String.format(
                    Locale.ROOT,
                    "Hz %s · Req %d\nCB %s · Main %s\nNote %s · Out %s\nVK %s · CPU %.0f%%\nRAM %s",
                    panelText, requestedHz, cbText, mainText, extraText,
                    if (actualText == "无上屏数据") "N/A" else actualText,
                    fps, cpuPercent, ram
                )
                requestLayout()
            } else {
                text = String.format(Locale.ROOT, "VK submit %s\nCPU %.0f%%\nRAM %s", fps, cpuPercent, ram)
                requestLayout()
            }
        }
    }
}

internal fun residentKiB(): Long? = try {
    File("/proc/self/status").useLines { lines ->
        lines.firstOrNull { it.startsWith("VmRSS:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
    }
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}
