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
}
