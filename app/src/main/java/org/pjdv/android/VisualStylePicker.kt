package org.pjdv.android

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.io.IOException

internal val styleLabels = listOf(R.string.visual_original, R.string.visual_future, R.string.visual_hd)
private val descriptions = listOf(R.string.visual_stock_desc, R.string.visual_future_desc, R.string.visual_hd_desc)

internal class VisualStyleModel(app: Application) : AndroidViewModel(app) {
    private val store = VisualStyleStore(app.noBackupFilesDir)
    var selected by mutableIntStateOf(store.read())
        private set
    var installed by mutableStateOf(store.installed())
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableIntStateOf(0)
        private set

    fun refresh() {
        selected = store.read()
        installed = store.installed()
    }

    fun choose(mode: Int, stage: Uri? = null) {
        if (busy) return
        busy = true
        error = 0
        viewModelScope.launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    if (stage != null) {
                        val resolver = getApplication<Application>().contentResolver
                        store.installAndSelect { resolver.openInputStream(stage) }
                    } else store.select(mode)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: VisualStyleStore.Busy) {
                error = R.string.visual_busy
            } catch (_: VisualStyleStore.InvalidStage) {
                error = R.string.visual_invalid
            } catch (_: Exception) {
                error = R.string.visual_error
            } finally {
                refresh()
                busy = false
            }
        }
    }
}

@Composable
internal fun VisualStylePicker(model: VisualStyleModel, pickStage: () -> Unit) {
    LifecycleResumeEffect(model) {
        model.refresh()
        onPauseOrDispose {}
    }
    Column(Modifier.selectableGroup()) {
        styleLabels.forEachIndexed { index, label ->
            val selected = model.selected == index
            Row(
                Modifier.fillMaxWidth().heightIn(min = 58.dp).testTag("pjdv_style_$index")
                    .selectable(selected, enabled = !model.busy, role = Role.RadioButton) {
                        if (index == VisualStyleStore.HD && !model.installed) pickStage()
                        else model.choose(index)
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected, onClick = null, enabled = !model.busy)
                Column(Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp)) {
                    Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(descriptions[index]), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (model.busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(stringResource(R.string.visual_checking))
    } else {
        OutlinedButton(onClick = { pickStage() }) {
            Text(stringResource(if (model.installed) R.string.visual_replace else R.string.visual_import))
        }
    }
    if (model.error != 0) Text(stringResource(model.error), color = MaterialTheme.colorScheme.error)
}

// Matches PjdvStyle::Result. A queued preference is never presented as a running mode.
internal fun activeStyleLabel(request: Int, result: Int): Int = when (result) {
    0 -> if (request == 0) R.string.visual_original else R.string.visual_pending
    1 -> R.string.visual_future
    2 -> R.string.visual_hd
    3 -> R.string.visual_mod
    4 -> R.string.visual_base
    5 -> R.string.visual_missing
    6 -> R.string.visual_args
    else -> R.string.visual_failed
}

internal fun showStyleDialog(activity: Activity, scope: CoroutineScope) {
    val store = VisualStyleStore(activity.noBackupFilesDir)
    AlertDialog.Builder(activity)
        .setTitle(R.string.visual_next)
        .setSingleChoiceItems(styleLabels.map { activity.getString(it) }.toTypedArray(), store.read()) { dialog, mode ->
            val list = (dialog as AlertDialog).listView
            if (!list.isEnabled) return@setSingleChoiceItems
            list.isEnabled = false
            scope.launch {
                val text = withContext(Dispatchers.IO) {
                    try {
                        if (mode == VisualStyleStore.HD && !store.installed()) activity.getString(R.string.visual_required)
                        else {
                            store.select(mode)
                            activity.getString(R.string.visual_queued, activity.getString(styleLabels[mode]))
                        }
                    } catch (_: VisualStyleStore.Busy) {
                        activity.getString(R.string.visual_busy)
                    } catch (_: IOException) {
                        activity.getString(R.string.visual_error)
                    }
                }
                if (!activity.isFinishing && !activity.isDestroyed) {
                    Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
                    dialog.dismiss()
                }
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
