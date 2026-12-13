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
    fun trial(rate: Int) = BenchmarkMetrics(LongArray(190 * rate) { a + (it * 1e9 / rate).roundToLong() },start)
    check(metrics.suggest(1080) == BenchSuggestion(1080,60,true))
    check(metrics.suggest(720) == BenchSuggestion(720,60,true))
    check(metrics.worstFive == 60.0)
    val ninety = BenchmarkMetrics(LongArray(11400) {
        a + ((it / 2 * 3 + it % 2) * 1e9 / 90).roundToLong()
    },start)
    check(ninety.suggest(720) == BenchSuggestion(720,60,true))
    check(trial(55).suggest(1080) == BenchSuggestion(720,60,false))
    check(trial(55).suggest(720) == BenchSuggestion(0,60,false))
    check(trial(40).suggest(1080) == BenchSuggestion(720,30,false))
    check(trial(29).suggest(720) == BenchSuggestion(0,30,false))
    check(trial(90).suggest(720) == null && metrics.suggest(540) == null)
    check(BenchmarkMetrics(longArrayOf(), start).suggest(720) == null)
    fun without(drop: (Int) -> Boolean) =
        BenchmarkMetrics(times.filterIndexed { i,_ -> !drop(i) }.toLongArray(),start)
    check(without { it in 300..440 }.suggest(720) == null)
    check(without { it < 30 }.suggest(720) == null)
    val slow = without { it >= 11250 && it % 2 == 1 }
    check(slow.fps() > 59 && slow.worstFive == 45.0 && slow.suggest(720)?.verified == false)
    val jank = without { it in 1000..10003 && it % 1000 in 1..3 }
    check(jank.longFrames == 10 && jank.suggest(1080)?.verified == false)
    val now = 20_000_000L
    val pass = PanelAdvice.resolve(720,metrics.suggest(720),now,0)
    check(pass.passed720At == now)
    val miss = trial(40).suggest(1080)
    val fallback = PanelAdvice.resolve(1080,miss,now+3600000,pass.passed720At)
    check(fallback.pick == BenchSuggestion(720,60,verified = false,priorTrial = true))
    check(fallback.passed720At == now)
    check(PanelAdvice.resolve(1080,miss,now+3600001,now).pick == miss)
    check(PanelAdvice.resolve(1080,miss,now-1,now).pick == miss)
    check(PanelAdvice.resolve(1080,null,now+1,now).pick == null)
    check(PanelAdvice.resolve(1080,metrics.suggest(1080),now+1,now).pick == metrics.suggest(1080))
    check(PanelAdvice.resolve(720,trial(40).suggest(720),now+1,now).passed720At == 0L)
    check(PanelAdvice.resolve(720,null,now+1,now).passed720At == 0L)
    println("Kotlin timing and recommendation checks passed")
}
