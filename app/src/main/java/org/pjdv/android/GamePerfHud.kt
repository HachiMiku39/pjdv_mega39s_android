package org.pjdv.android

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Process
import android.os.SystemClock
import android.util.Log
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
    var enabledForPlayer = false
        set(value) {
            if (field != value) {
                field = value
                visibility = if (value) View.VISIBLE else View.GONE
                if (value) text = "FPS —\nCPU —\nRAM —"
            }
        }

    init {
        val density = resources.displayMetrics.density
        val horizontal = (8 * density).roundToInt()
        val vertical = (4 * density).roundToInt()
        setPadding(horizontal, vertical, horizontal, vertical)
        background = GradientDrawable().apply {
            cornerRadius = 6 * density
            setColor(0xb8000000.toInt())
        }
        setTextColor(Color.WHITE)
        typeface = Typeface.MONOSPACE
        textSize = 12f
        includeFontPadding = false
        visibility = View.GONE
    }

    fun resetSample() {
        previousBootNs = 0L
        if (enabledForPlayer) text = "FPS —\nCPU —\nRAM —"
    }

    fun sampleIfDue(active: Boolean, qa: Boolean) {
        if (!active || !(qa || enabledForPlayer)) {
            if (previousBootNs != 0L) resetSample()
            return
        }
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
        val values = NativeLibrary.getPerfStats()
        if (priming || values.size != 4) return
        val rssKiB = residentKiB()
        if (qa) {
            Log.i("PJDVFrames", "boot_ns=$bootNs mono_ns=$monoNs dt_ns=$deltaNs present_fps=$presentFps vk_presents=$presents system_fps=${values[0]} guest_fps_smoothed=${values[1]} system_frame_s=${values[2]} speed=${values[3]} cpu_percent=$cpuPercent rss_kib=${rssKiB ?: -1}")
        }
        if (enabledForPlayer) {
            val fps = presentFps.takeIf { it.isFinite() && it >= 0 }
                ?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—"
            val ram = rssKiB?.let { "%.0f MiB".format(Locale.ROOT, it / 1024.0) } ?: "—"
            text = String.format(Locale.ROOT, "FPS %s\nCPU %.0f%%\nRAM %s", fps, cpuPercent, ram)
        }
    }

    private fun residentKiB(): Long? = try {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
