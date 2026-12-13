package org.pjdv.android
import kotlin.math.abs
import kotlin.math.roundToLong

fun main() {
    val start = 817234560001L
    val times = LongArray(11400) { start + BENCH_FROM + (it * 1e9 / 60).roundToLong() }
    val metrics = BenchmarkMetrics(times.reversedArray() + longArrayOf(
        start + BENCH_FROM - 1, start + BENCH_FROM, start + BENCH_TO, Long.MAX_VALUE, 0), start)
    check(metrics.complete && metrics.times.size == times.size)
    check(abs(metrics.fps() - 60) < 0.000001)
    check(metrics.percentile(99) == 16.666667 && metrics.percentile(95) == 16.666667)
    check(metrics.longFrames == 0)
    check(!BenchmarkMetrics(longArrayOf(), start).complete)
    val a = start + BENCH_FROM
    val test = BenchmarkMetrics(longArrayOf(a, a + 50_000_000, a + 100_000_001) +
        times.copyOfRange(7, times.size), start)
    check(test.longFrames == 1 && test.percentile(100) == 50.000001)
    println("Kotlin timing checks passed")
}
