package org.pjdv.android

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal class ShaderPreferences(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("shader_cache", 0)
    private val tier1 = ShaderContentCache(File(app.cacheDir, "pjdv-shaders/tier1"), ShaderContentCache.DEFAULT_BUDGET)
    var translations by mutableStateOf<ShaderContentCache.Snapshot?>(null)
        private set
    private var checkedThisSession = false
    private var queued = false
    private var lastErrorSerial = 0L
    private val version = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
    var auto by mutableStateOf(prefs.getBoolean("auto_manage", true))
        private set
    var afterUpdate by mutableStateOf(prefs.getBoolean("after_update", true))
        private set
    var beforeSong by mutableStateOf(prefs.getBoolean("before_song", true))
        private set
    var exportResult by mutableStateOf<Int?>(null)
        private set

    fun automatic(value: Boolean, session: PreviewSession) {
        auto = value
        prefs.edit { putBoolean("auto_manage", value) }
        session.setPipelineAutoManage(value)
    }

    fun updatePreparation(value: Boolean) {
        afterUpdate = value
        prefs.edit { putBoolean("after_update", value) }
    }

    fun songPreparation(value: Boolean) {
        beforeSong = value
        prefs.edit { putBoolean("before_song", value) }
    }

    fun onLaunch(session: PreviewSession) {
        val completed = prefs.getLong("last_build", -1)
        if (checkedThisSession || !auto) return
        if (completed >= 0 && completed != version && !afterUpdate) return
        // A GPU driver can update independently of both Android and this APK.
        // Probe its live Vulkan identity once per host session, even on a warm launch.
        checkedThisSession = true
        queued = true
        session.preparePipelineCache()
    }

    fun observe(d: Diagnostics) {
        if (d.pipelineErrorSerial > lastErrorSerial) {
            lastErrorSerial = d.pipelineErrorSerial
            record(d.pipelineErrorStep, d.pipelineErrorCode)
        }
        if (queued && d.pipelineWarmupTotal > 0 && d.pipelineWarmupDone == d.pipelineWarmupTotal &&
            d.pipelineCacheBytes > 0 && d.pipelineCacheState in setOf("cold", "restored", "rebuilt")) {
            prefs.edit { putLong("last_build", version) }
            queued = false
        }
    }

    private val allowedSteps = setOf("shader_module", "pipeline_cache", "graphics_pipeline", "device",
        "surface", "swapchain", "queue", "present", "other", "translation_cache_read", "translation_cache_clear")

    private fun previousErrors(): JSONArray {
        val raw = try { JSONArray(prefs.getString("errors", "[]") ?: "[]") } catch (_: org.json.JSONException) { JSONArray() }
        val safe = JSONArray()
        for (i in maxOf(raw.length() - 16, 0) until raw.length()) {
            val row = raw.optJSONObject(i) ?: continue
            val step = row.optString("step")
            if (step !in allowedSteps) continue
            safe.put(JSONObject().apply {
                put("timeMs", row.optLong("timeMs"))
                put("step", step)
                if (!row.isNull("vkResult")) put("vkResult", row.optInt("vkResult"))
            })
        }
        return safe
    }

    private fun record(rawStep: String, vkResult: Int?) {
        val errors = previousErrors()
        if (errors.length() == 16) errors.remove(0)
        errors.put(JSONObject().apply {
            put("timeMs", System.currentTimeMillis())
            put("step", rawStep.takeIf { it in allowedSteps } ?: "other")
            if (vkResult != null) put("vkResult", vkResult)
        })
        prefs.edit { putString("errors", errors.toString()) }
    }

    fun refreshTranslations(clear: Boolean = false) {
        viewModelScope.launch {
            try {
                translations = withContext(Dispatchers.IO) {
                    if (clear) tier1.clear()
                    tier1.snapshot()
                }
            } catch (e: IOException) {
                translations = null
                record(if (clear) "translation_cache_clear" else "translation_cache_read", null)
            }
        }
    }

    fun clear(session: PreviewSession) {
        session.clearPipelineCache()
        refreshTranslations(clear = true)
    }

    fun export(uri: Uri, d: Diagnostics) {
        val report = JSONObject().apply {
            put("kind", "pjdv-android-preview-pipeline-cache")
            put("appVersionCode", version)
            put("androidApi", Build.VERSION.SDK_INT)
            put("graphicsApi", "Vulkan")
            put("apiVersion", d.api)
            put("gpu", d.gpu)
            put("driverVersion", d.driver)
            put("internalWidth", 1280)
            put("internalHeight", 720)
            put("cacheState", d.pipelineCacheState)
            put("pipelinesComplete", d.pipelineWarmupDone)
            put("pipelinesTotal", d.pipelineWarmupTotal)
            put("cacheBytes", d.pipelineCacheBytes)
            translations?.let {
                put("translationEntries", it.entries)
                put("translationBytes", it.bytes)
                put("translationBudgetBytes", it.budgetBytes)
            }
            put("recentErrors", previousErrors())
            put("autoManage", auto)
            put("afterUpdate", afterUpdate)
            put("beforeSong", beforeSong)
        }.toString(2)
        exportResult = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException()
                    stream.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
                }
                exportResult = R.string.shader_exported
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { exportResult = R.string.shader_export_error }
        }
    }
}

@Composable
internal fun ShaderPreferenceBinding(session: PreviewSession, settings: ShaderPreferences = viewModel()) {
    LaunchedEffect(session, settings.auto, settings.afterUpdate) { settings.onLaunch(session) }
    val d = session.diagnostics
    LaunchedEffect(d.pipelineErrorSerial, d.pipelineCacheState, d.pipelineWarmupDone,
        d.pipelineWarmupTotal, d.pipelineCacheBytes) { settings.observe(d) }
}

@Composable
internal fun ShaderProgress(d: Diagnostics) {
    val total = d.pipelineWarmupTotal
    val done = d.pipelineWarmupDone.coerceAtLeast(0)
    if (!d.pipelineWarmupBusy || total <= 0 || done >= total) return
    val fraction = done.toFloat() / total
    val percent = (done.toLong() * 100 / total).toInt()
    Card(Modifier.fillMaxWidth().testTag("pjdv_shader_progress_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.shader_progress, done, total), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.shader_percent, percent), style = MaterialTheme.typography.titleSmall)
            }
            LinearProgressIndicator(progress = { fraction },
                modifier = Modifier.fillMaxWidth().testTag("pjdv_shader_progress"))
            val api = if (d.api.isBlank()) "Vulkan" else "Vulkan ${d.api}"
            Text(listOf(d.gpu, api, "1280 × 720").filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.labelMedium)
            Text(stringResource(R.string.shader_prepare_reason), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CacheSwitch(title: Int, checked: Boolean, tag: String, toggle: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
        .toggleable(checked, role = Role.Switch, onValueChange = toggle), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(title), Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun ShaderSettings(session: PreviewSession, showPreview: () -> Unit, settings: ShaderPreferences = viewModel()) {
    val d = session.diagnostics
    LaunchedEffect(settings) { settings.refreshTranslations() }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        if (it != null) settings.export(it, session.diagnostics)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.shader_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.shader_scope), style = MaterialTheme.typography.bodySmall)
        val gpu = d.gpu.ifBlank { stringResource(R.string.unknown) }
        Text("Vulkan · $gpu · 1280 × 720")
        val status = when (d.pipelineCacheState) {
            "cold" -> R.string.shader_cold
            "restored" -> R.string.shader_restored
            "corrupt" -> R.string.shader_corrupt
            "mismatch" -> R.string.shader_mismatch
            "rebuilt" -> R.string.shader_rebuilt
            "cleared" -> R.string.shader_cleared
            "unavailable" -> R.string.shader_unavailable
            else -> R.string.shader_waiting
        }
        Text(stringResource(status), modifier = Modifier.testTag("pjdv_cache_state"))
        if (d.pipelineWarmupTotal > 0) {
            Text(stringResource(R.string.shader_count, d.pipelineWarmupDone, d.pipelineWarmupTotal, d.pipelineCacheBytes))
        }
        settings.translations?.let {
            Text(stringResource(R.string.shader_translations, it.entries, it.bytes))
        }
        ShaderProgress(d)
        CacheSwitch(R.string.shader_auto, settings.auto, "pjdv_cache_auto") { settings.automatic(it, session) }
        CacheSwitch(R.string.shader_update, settings.afterUpdate, "pjdv_cache_update", settings::updatePreparation)
        CacheSwitch(R.string.shader_song, settings.beforeSong, "pjdv_cache_song", settings::songPreparation)
        Text(stringResource(R.string.shader_song_scope), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { session.rebuildPipelineCache(); showPreview() },
            modifier = Modifier.testTag("pjdv_cache_rebuild")) { Text(stringResource(R.string.shader_rebuild)) }
        TextButton(onClick = { settings.clear(session) }, modifier = Modifier.testTag("pjdv_cache_clear")) {
            Text(stringResource(R.string.shader_clear))
        }
        TextButton(onClick = { export.launch("PJDV-shader-diagnostics.json") },
            modifier = Modifier.testTag("pjdv_cache_export")) { Text(stringResource(R.string.shader_export)) }
        settings.exportResult?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
    }
}
