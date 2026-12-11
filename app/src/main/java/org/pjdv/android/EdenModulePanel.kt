package org.pjdv.android

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

private const val embedded = "0.2.1"
private const val latest = "https://git.eden-emu.dev/api/v1/repos/eden-emu/eden/releases/latest"

private fun stableVersion(value: String): List<Int> {
    val parts = value.removePrefix("v").split(".")
    require(parts.size == 3 && parts.all { p -> p.length in 1..8 && p.all { it in '0'..'9' } })
    return parts.map { it.toInt() }
}

private fun checkModule(): Pair<Boolean, String> {
    val connection = URL(latest).openConnection() as HttpsURLConnection
    try {
        connection.connectTimeout = 6000
        connection.readTimeout = 6000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        check(connection.responseCode == 200)
        val json = connection.inputStream.bufferedReader().use { reader ->
            val result = StringBuilder()
            val buffer = CharArray(4096)
            var n = reader.read(buffer)
            while (n >= 0) {
                check(result.length + n <= 512 * 1024)
                result.append(buffer, 0, n)
                n = reader.read(buffer)
            }
            JSONObject(result.toString())
        }
        check(!json.optBoolean("prerelease") && !json.optBoolean("draft"))
        val tag = json.getString("tag_name")
        val remote = stableVersion(tag)
        val local = stableVersion(embedded)
        val diff = remote.indices.firstOrNull { remote[it] != local[it] }
        return (diff != null && remote[diff] > local[diff]) to tag
    } finally {
        connection.disconnect()
    }
}

@Composable
internal fun EdenModulePanel() {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableIntStateOf(0) }
    var version by remember { mutableStateOf("") }
    Text(stringResource(R.string.core_module_version, embedded), style = MaterialTheme.typography.bodySmall)
    TextButton(enabled = !busy, onClick = {
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { checkModule() }
                version = result.second
                status = if (result.first) R.string.core_module_new else R.string.core_module_current
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = R.string.core_module_offline
            } finally {
                busy = false
            }
        }
    }) { Text(stringResource(R.string.core_module_check)) }
    if (status != 0) Text(stringResource(status, version), style = MaterialTheme.typography.bodySmall)
}
