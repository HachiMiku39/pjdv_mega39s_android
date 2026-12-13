package org.pjdv.android

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import android.view.Display
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.max
import kotlin.math.min

internal fun benchmarkPanel(display: Display?): String {
    val mode = display?.mode ?: return "unknown"
    if (!Build.MODEL.startsWith("SM-F966",true)) return "single"
    val side = min(mode.physicalWidth,mode.physicalHeight)
    if (side <= 0) return "unknown"
    val ratio = max(mode.physicalWidth,mode.physicalHeight).toDouble() / side
    return when {
        ratio >= 2 -> "cover"
        ratio < 1.6 -> "inner"
        else -> "unknown"
    }
}

internal fun BenchSuggestion.mode() = GameRenderMode.entries.single { it.height == height && it.fps == fps }

internal fun BenchSuggestion.describe(context: Context): String {
    val resolution = if (height == 0) context.getString(R.string.game_resolution_native) else height.toString()+"p"
    val rate = if (mode().experimental) context.getString(R.string.game_fps_experimental,fps) else fps.toString()+" FPS"
    return context.getString(R.string.bench_recommend,resolution,rate)
}

internal fun BenchSuggestion.explanation() = when {
    verified -> R.string.bench_stable
    priorTrial -> R.string.bench_prior
    else -> R.string.bench_retest
}

// Launcher and game run in separate processes. Only the test process writes this
// small, private summary. Player preferences belong to the launcher alone.
internal data class BenchSummary(
    val tested: Int, val measured: Double?, val worst: Double?, val suggestion: BenchSuggestion?
) {
    fun json() = JSONObject().put("tested",tested).put("measured",measured).put("worst_5s",worst)
        .put("suggestion",suggestion?.let {
            JSONObject().put("height",it.height).put("fps",it.fps).put("verified",it.verified)
                .apply { if (it.priorTrial) put("prior_720p_pass",true) }
        })

    fun save(context: Context, panel: String, profile: String, passed720At: Long): Boolean = runCatching {
        val target = file(context,panel)
        val stream = target.startWrite()
        try {
            // Device time and profile context stay private, including on JSON export.
            stream.write(json().put("context",profile).put("passed720At",passed720At)
                .toString().toByteArray())
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }.isSuccess

    companion object {
        private fun file(context: Context, panel: String): AtomicFile {
            require(panel in setOf("cover","inner","single"))
            return AtomicFile(File(context.filesDir,"benchmark-preview10-"+panel+".json"))
        }

        fun previous720(context: Context, panel: String, profile: String): Long = runCatching {
            val obj = JSONObject(file(context,panel).readFully().toString(Charsets.UTF_8))
            if (obj.optString("context") == profile) obj.optLong("passed720At",0L) else 0L
        }.getOrDefault(0L)

        fun read(context: Context, panel: String): BenchSummary? = runCatching {
            val obj = JSONObject(file(context,panel).readFully().toString(Charsets.UTF_8))
            val tested = obj.getInt("tested")
            require(tested == 720 || tested == 1080)
            val pick = obj.optJSONObject("suggestion")?.let {
                BenchSuggestion(it.getInt("height"),it.getInt("fps"),it.getBoolean("verified"),
                    it.optBoolean("prior_720p_pass",false))
                    .also { item -> item.mode() }
            }
            BenchSummary(tested, obj.optDouble("measured").takeIf { it.isFinite() },
                obj.optDouble("worst_5s").takeIf { it.isFinite() }, pick)
        }.getOrNull()
    }
}

@Composable
internal fun LastBenchmark(current: GameRenderMode, apply: (GameRenderMode) -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resume by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val listener = LifecycleEventObserver { _,event ->
            if (event == Lifecycle.Event.ON_RESUME) resume++
        }
        lifecycle.addObserver(listener)
        onDispose { lifecycle.removeObserver(listener) }
    }
    val config = LocalConfiguration.current
    val panel = remember(resume,config.screenWidthDp,config.screenHeightDp) { benchmarkPanel(view.display) }
    key(panel,resume) {
        val report by produceState<BenchSummary?>(null, context) {
            value = withContext(Dispatchers.IO) { BenchSummary.read(context,panel) }
        }
        val last = report
        if (last != null) BenchmarkSummaryCard(last, panel, current, apply)
    }
}

@Composable
private fun BenchmarkSummaryCard(last: BenchSummary, panel: String, current: GameRenderMode,
                                 apply: (GameRenderMode) -> Unit) {
    val context = LocalContext.current
    val choice = last.suggestion
    val screen = when (panel) {
        "inner" -> R.string.bench_inner
        "cover" -> R.string.bench_cover
        else -> R.string.bench_last
    }
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth().testTag("pjdv_bench_summary")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(screen)+" · "+last.tested+"p",style=MaterialTheme.typography.labelMedium)
            if (choice == null) {
                Text(stringResource(R.string.bench_insufficient))
            } else {
                Text(choice.describe(context),style=MaterialTheme.typography.titleMedium)
                if (last.measured != null && last.worst != null) {
                    Text(stringResource(R.string.bench_rates,last.measured,last.worst),
                        style=MaterialTheme.typography.bodySmall)
                }
                Text(stringResource(choice.explanation()),
                    style=MaterialTheme.typography.bodySmall)
                val target = choice.mode()
                if (current == target) {
                    Text(stringResource(R.string.bench_in_use),style=MaterialTheme.typography.labelMedium)
                } else {
                    Button(onClick={ apply(target) }, modifier=Modifier.testTag("pjdv_bench_apply")) {
                        Text(stringResource(R.string.bench_apply))
                    }
                }
            }
        }
    }
}
