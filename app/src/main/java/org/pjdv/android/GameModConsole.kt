package org.pjdv.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal enum class ConsoleStatus { RUNNING, SUCCESS, ERROR }

internal data class ConsoleLine(
    val id: Long,
    val level: String,
    val text: String,
    val timeMs: String
)

internal data class ModConsoleState(
    val visible: Boolean = false,
    val title: String = "",
    val status: ConsoleStatus = ConsoleStatus.RUNNING,
    val summary: String? = null,
    val lines: List<ConsoleLine> = emptyList()
)

private val TerminalBg = Color(0xFF0D1117)
private val TerminalBorder = Color(0xFF30363D)
private val TermOk = Color(0xFF7EE787)
private val TermStep = Color(0xFF79C0FF)
private val TermWarn = Color(0xFFF2CC60)
private val TermErr = Color(0xFFFF7B72)
private val TermMuted = Color(0xFF8B949E)
private val TermBody = Color(0xFFE6EDF3)

@Composable
internal fun ModInstallConsoleDialog(
    state: ModConsoleState,
    onDismiss: () -> Unit
) {
    if (!state.visible) return
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(state.lines.size) {
        if (state.lines.isNotEmpty()) {
            listState.animateScrollToItem(state.lines.lastIndex)
        }
    }

    val statusColor = when (state.status) {
        ConsoleStatus.RUNNING -> TermStep
        ConsoleStatus.SUCCESS -> TermOk
        ConsoleStatus.ERROR -> TermErr
    }
    val statusLabel = when (state.status) {
        ConsoleStatus.RUNNING -> stringResource(R.string.mod_console_running)
        ConsoleStatus.SUCCESS -> stringResource(R.string.mod_console_done)
        ConsoleStatus.ERROR -> stringResource(R.string.mod_console_error)
    }

    Dialog(
        onDismissRequest = { if (state.status != ConsoleStatus.RUNNING) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = state.status != ConsoleStatus.RUNNING,
            dismissOnClickOutside = false
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.84f),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF161B22),
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .border(1.dp, TerminalBorder, RoundedCornerShape(24.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Header (Magisk-style title + live status pill)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            state.title,
                            color = TermBody,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "PJDV Mod Installer · LayeredFS Composer",
                            color = TermMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = statusColor.copy(alpha = 0.16f),
                        modifier = Modifier.border(1.dp, statusColor.copy(alpha = 0.5f), RoundedCornerShape(50))
                    ) {
                        Text(
                            statusLabel,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            color = statusColor,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Slim progress bar
                if (state.status == ConsoleStatus.RUNNING) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = TermStep,
                        trackColor = TerminalBorder
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(statusColor)
                    )
                }

                // Monospace terminal output
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(TerminalBg)
                        .border(1.dp, TerminalBorder, RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        items(state.lines, key = { it.id }) { line ->
                            val color = when (line.level) {
                                "OK" -> TermOk
                                "STEP" -> TermStep
                                "WARN" -> TermWarn
                                "ERR" -> TermErr
                                else -> TermBody
                            }
                            val prefix = when (line.level) {
                                "OK" -> "[+] "
                                "STEP" -> "[*] "
                                "WARN" -> "[!] "
                                "ERR" -> "[-] "
                                else -> " ·  "
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                Text(
                                    line.timeMs + " ",
                                    color = TermMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 15.sp
                                )
                                Text(
                                    prefix + line.text,
                                    color = color,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.5.sp,
                                    lineHeight = 15.sp,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                // Optional summary banner (error / rollback / success hint)
                if (!state.summary.isNullOrBlank()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = statusColor.copy(alpha = 0.12f)
                    ) {
                        Text(
                            state.summary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            color = statusColor,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Footer actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            val dump = buildString {
                                appendLine("=== ${state.title} ($statusLabel) ===")
                                for (l in state.lines) {
                                    appendLine("${l.timeMs} [${l.level}] ${l.text}")
                                }
                                if (!state.summary.isNullOrBlank()) appendLine(">> ${state.summary}")
                            }
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("PJDV Mod Log", dump))
                            copied = true
                        },
                        enabled = state.lines.isNotEmpty(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TermBody)
                    ) {
                        Text(
                            if (copied) stringResource(R.string.mod_console_copied)
                            else stringResource(R.string.mod_console_copy),
                            fontSize = 13.sp
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = onDismiss,
                        enabled = state.status != ConsoleStatus.RUNNING,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = statusColor,
                            contentColor = TerminalBg
                        )
                    ) {
                        Text(
                            stringResource(R.string.mod_console_close),
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }
    }
}
