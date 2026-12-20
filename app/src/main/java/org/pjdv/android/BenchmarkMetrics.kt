package org.pjdv.android

internal const val BENCH_FROM = 24_000_000_000L
internal const val BENCH_TO = 214_000_000_000L

/** Same half-open device-clock window and nearest-rank definition as the ADB tool. */
internal class BenchmarkMetrics(raw: LongArray, origin: Long) {
    val times = raw.asSequence().filter { it > origin && it < Long.MAX_VALUE }
        .map { it - origin }.filter { it in BENCH_FROM until BENCH_TO }.distinct().sorted().toList()
    val complete = times.size >= 2 && times.first() - BENCH_FROM <= 250_000_000L &&
        BENCH_TO - times.last() <= 250_000_000L
    private val gaps = times.zipWithNext { a,b -> b - a }.sorted()
    val longFrames = gaps.count { it > 50_000_000L }
    fun percentile(p: Int) = gaps[(gaps.size * p + 99) / 100 - 1] / 1e6
    fun fps() = gaps.size * 1e9 / (times.last() - times.first())

    // Sample each five-second window on a one-second grid, including the last one.
    val worstFive: Double by lazy {
        val bins = IntArray(190)
        for (time in times) bins[((time - BENCH_FROM) / 1_000_000_000L).toInt()]++
        (0..bins.size-5).minOf { i -> (i until i+5).sumOf { bins[it] } } / 5.0
    }

    // 60 FPS on a 90 Hz panel can alternate between one and two refresh intervals.
    // Relax P95 only if that pattern is present in the actual timestamps.
    private fun cadence90(): Boolean {
        val one = gaps.count { it in 10_461_111L..11_761_111L }
        val two = gaps.count { it in 21_572_222L..22_872_222L }
        return (one + two) * 100 >= gaps.size * 95 && minOf(one,two) * 100 >= gaps.size * 35
    }

    fun suggest(height: Int): BenchSuggestion? {
        if (!complete || height !in setOf(720,1080) || fps() !in 10.0..75.0 ||
            gaps.last() > 2_000_000_000L) return null
        val stable = fps() >= 58.5 && worstFive >= 54 && longFrames <= 9 &&
            percentile(99) <= 33.4 && (percentile(95) <= 18 ||
                (percentile(95) <= 22.88 && cadence90()))
        // A 60 FPS trial can establish stability only for the profile actually run.
        // A lower target is a suggestion for the next trial, never a measured result.
        return when {
            stable -> BenchSuggestion(height,60,true)
            fps() < 32 || worstFive < 26 -> BenchSuggestion(0,30,false)
            height == 1080 && fps() >= 48 && worstFive >= 40 -> BenchSuggestion(720,60,false)
            height == 720 && fps() >= 52 && worstFive >= 45 -> BenchSuggestion(0,60,false)
            else -> BenchSuggestion(720,30,false)
        }
    }

    /** Separate evaluator for high-refresh experiments; never alters the 60 FPS baseline cache. */
    fun assessHighRefresh(
        height: Int,
        config: HighRefreshConfig,
        mainFrames: Long,
        extraNoteFrames: Long,
        swapchainChanged: Boolean = false
    ): HighRefreshAssessment? {
        if (swapchainChanged) {
            return HighRefreshAssessment(
                profile = HIGH_REFRESH_PROFILE,
                fps = 0.0,
                worstFive = 0.0,
                p95 = 0.0,
                p99 = 0.0,
                longFrames = 0,
                maxGapMs = 0.0,
                mainFrames = mainFrames,
                extraNoteFrames = extraNoteFrames,
                mainPasses60 = false,
                highRefreshReady = false,
                fallbackReason = "swapchain-or-panel-changed"
            )
        }
        if (!complete || height !in setOf(720, 1080) || fps() !in 10.0..260.0 ||
            gaps.last() > 2_000_000_000L) return null
        val measuredFps = fps()
        val p95 = percentile(95)
        val p99 = percentile(99)
        val maxMs = percentile(100)
        val mainPasses60 = measuredFps >= 58.5 && worstFive >= 54 && longFrames <= 9 &&
            p99 <= 33.4 && (p95 <= 18.0 || (p95 <= 22.88 && cadence90()))
        val fallbackReason = when {
            config.fallbackReason != null -> config.fallbackReason
            config.notesTargetHz > 60 && extraNoteFrames == 0L && measuredFps > 75.0 ->
                "no-independent-note-frames"
            config.displayModeHz >= 100.0 && config.notesTargetHz > 60 && measuredFps < 75.0 ->
                "panel-high-hz-output-60"
            config.displayModeHz in 85.0..95.0 && config.notesTargetHz >= 120 ->
                "panel-90hz-cap"
            config.notesTargetHz > 60 && extraNoteFrames == 0L ->
                "no-independent-note-frames"
            !mainPasses60 -> "main-cadence-below-60-target"
            else -> null
        }
        val highRefreshReady = fallbackReason == null && config.notesTargetHz > 60 &&
            extraNoteFrames > 0L && measuredFps >= 108.0 && p99 <= 16.7
        return HighRefreshAssessment(
            profile = HIGH_REFRESH_PROFILE,
            fps = measuredFps,
            worstFive = worstFive,
            p95 = p95,
            p99 = p99,
            longFrames = longFrames,
            maxGapMs = maxMs,
            mainFrames = mainFrames,
            extraNoteFrames = extraNoteFrames,
            mainPasses60 = mainPasses60,
            highRefreshReady = highRefreshReady,
            fallbackReason = fallbackReason
        )
    }
}

internal const val HIGH_REFRESH_PROFILE = "ghost-rule-extreme-hr-v1"

internal data class HighRefreshConfig(
    val sourceTargetFps: Int = 60,
    val requestedHz: Int,
    val displayModeHz: Double,
    val notesTargetHz: Int = 120,
    val composition: String = "native",
    val filter: String = "catmull-rom",
    val actualScenePx: Pair<Int, Int>? = null,
    val samplingSource: String = "vulkan",
    val fallbackReason: String? = null
)

internal data class HighRefreshAssessment(
    val profile: String,
    val fps: Double,
    val worstFive: Double,
    val p95: Double,
    val p99: Double,
    val longFrames: Int,
    val maxGapMs: Double,
    val mainFrames: Long,
    val extraNoteFrames: Long,
    val mainPasses60: Boolean,
    val highRefreshReady: Boolean,
    val fallbackReason: String?
)

internal data class BenchSuggestion(
    val height: Int, val fps: Int, val verified: Boolean, val priorTrial: Boolean = false
)

// Keep the latest successful 720p test for the same panel and build. An inconclusive
// 1080p run must not receive a grade, even when a lower profile was measured earlier.
internal data class PanelAdvice(val pick: BenchSuggestion?, val passed720At: Long) {
    companion object {
        fun resolve(height: Int, trial: BenchSuggestion?, now: Long, previous720: Long): PanelAdvice {
            val recent = previous720 > 0 && previous720 <= now && now - previous720 <= 3_600_000L
            if (height == 720) return PanelAdvice(trial, if (trial?.verified == true) now else 0L)
            if (height != 1080 || !recent) return PanelAdvice(trial, 0L)
            val pick = if (trial == null || trial.verified) trial
                       else BenchSuggestion(720, 60, verified = false, priorTrial = true)
            return PanelAdvice(pick, previous720)
        }
    }
}
