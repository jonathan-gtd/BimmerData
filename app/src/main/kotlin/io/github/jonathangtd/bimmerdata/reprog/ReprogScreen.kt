/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.reprog

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.jonathangtd.bimmerdata.R
import io.github.jonathangtd.bimmerdata.dashboard.ui.PillButton
import io.github.jonathangtd.bimmerdata.dashboard.ui.RoundIconButton
import io.github.jonathangtd.bimmerdata.live.reprog.FlashReader
import io.github.jonathangtd.bimmerdata.ui.BarlowCondensed
import io.github.jonathangtd.bimmerdata.ui.Cockpit
import io.github.jonathangtd.bimmerdata.ui.ConnectionPill
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/** What the Reprog screen can ask for. */
class ReprogActions(
    val onBack: (() -> Unit)? = null,
    val onSelect: (String) -> Unit = {},
    val onRead: (restart: Boolean) -> Unit = {},
    val onCancel: () -> Unit = {},
    val onDevelopmentSession: (Boolean) -> Unit = {},
    val onExport: (FlashReadRecord) -> Unit = {},
    val onDelete: (FlashReadRecord) -> Unit = {},
    val onDismissMessage: () -> Unit = {},
)

/**
 * Reprog, read only for now: reads the flash of the car's DME / DDE (the MINI R50 EMS2000 first),
 * checks it and keeps it on the phone (Android/data/<package>/files/reprog), exportable.
 */
@Composable
fun ReprogScreen(vm: ReprogViewModel = viewModel(), onBack: (() -> Unit)? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    var exporting by remember { mutableStateOf<FlashReadRecord?>(null) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val r = exporting
        if (uri != null && r != null) vm.export(r, uri)
        exporting = null
    }
    LaunchedEffect(Unit) { vm.load() }
    val view = LocalView.current
    DisposableEffect(state.reading) {
        view.keepScreenOn = state.reading
        onDispose { view.keepScreenOn = false }
    }
    ReprogContent(
        state,
        ReprogActions(
            onBack = onBack, onSelect = vm::select, onRead = vm::read, onCancel = vm::cancel,
            onDevelopmentSession = vm::setDevelopmentSession,
            onExport = { r -> exporting = r; create.launch(r.file) },
            onDelete = vm::delete, onDismissMessage = vm::dismissMessage,
        ),
        connectionBar = { ConnectionPill(Modifier.fillMaxWidth()) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReprogContent(state: ReprogUiState, actions: ReprogActions, connectionBar: (@Composable () -> Unit)? = null) {
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    var deleting by remember { mutableStateOf<FlashReadRecord?>(null) }
    deleting?.let { r ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            containerColor = Cockpit.Card,
            title = { Text(stringResource(R.string.reprog_delete_confirm)) },
            text = { Text(r.file) },
            confirmButton = { TextButton(onClick = { deleting = null; actions.onDelete(r) }) { Text(stringResource(R.string.coding_delete), color = Cockpit.Danger) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.coding_cancel)) } },
        )
    }
    val askDelete: (FlashReadRecord) -> Unit = { deleting = it }
    LazyColumn(
        Modifier.fillMaxSize().background(Cockpit.Background).padding(top = insets.calculateTopPadding()),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = insets.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                actions.onBack?.let {
                    RoundIconButton(R.drawable.ic_chevron_left, stringResource(R.string.veh_back), it)
                    Spacer(Modifier.width(10.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.reprog_title), color = Cockpit.Text, fontSize = 24.sp, fontFamily = BarlowCondensed, fontWeight = FontWeight.SemiBold)
                    Text(listOfNotNull(state.carLabel, stringResource(R.string.reprog_read_only)).joinToString(" · "), color = Cockpit.Muted, fontSize = 13.sp)
                }
            }
        }
        connectionBar?.let { bar -> item(key = "connection") { bar() } }
        state.message?.let { m ->
            item(key = "message") {
                Surface(Modifier.fillMaxWidth().clickable(onClick = actions.onDismissMessage), color = Cockpit.Warning.copy(alpha = 0.12f), shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Cockpit.Warning.copy(alpha = 0.5f))) {
                    Text(m, color = Cockpit.Warning, fontSize = 14.sp, modifier = Modifier.padding(12.dp))
                }
            }
        }
        if (!state.loading && state.ecus.isEmpty()) {
            item(key = "none") { Text(stringResource(R.string.reprog_no_ecu), color = Cockpit.Muted, fontSize = 14.sp) }
        }
        if (state.ecus.isNotEmpty()) item(key = "ecus") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.ecus.forEach { e ->
                    val sel = e.sgbd == state.selected
                    Surface(
                        Modifier.clickable(enabled = !state.reading, role = Role.Button) { actions.onSelect(e.sgbd) },
                        color = if (sel) Cockpit.Accent.copy(alpha = 0.14f) else Cockpit.Card, shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, if (sel) Cockpit.Accent else Cockpit.Border),
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(e.name, color = if (e.profile == null) Cockpit.Muted else if (sel) Cockpit.Accent else Cockpit.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Text(e.sgbd.uppercase(), color = Cockpit.Muted, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
        state.selectedEcu?.let { e -> item(key = "ecu") { EcuCard(state, e, actions) } }
        state.last?.let { r -> item(key = "last") { ReadCard(r, actions, askDelete, highlight = true) } }
        if (state.reads.isNotEmpty()) {
            item(key = "history") { Text(stringResource(R.string.reprog_history).uppercase(), color = Cockpit.Muted, fontSize = 12.sp, letterSpacing = 1.2.sp, modifier = Modifier.padding(top = 6.dp)) }
            items(state.reads.filter { it != state.last }, key = { "r" + it.file }) { r -> ReadCard(r, actions, askDelete, highlight = false) }
        }
    }
}

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = Cockpit.Card, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, Cockpit.Border)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

private fun kb(bytes: Long) = if (bytes >= 1024) "${bytes / 1024} Ko" else "$bytes o"

private fun duration(seconds: Long): String = if (seconds >= 3600) "%d h %02d".format(seconds / 3600, seconds % 3600 / 60) else if (seconds >= 60) "${seconds / 60} min %02d s".format(seconds % 60) else "$seconds s"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EcuCard(state: ReprogUiState, e: ReprogEcu, actions: ReprogActions) {
    Card {
        Text("${e.name} · ${e.sgbd.uppercase()}", color = Cockpit.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        val p = e.profile
        if (p == null) {
            Text(stringResource(R.string.reprog_unsupported, e.why ?: ""), color = Cockpit.Warning, fontSize = 13.sp)
            return@Card
        }
        if (p.ecu.isNotBlank()) Text(p.ecu, color = Cockpit.Muted, fontSize = 13.sp)
        Text(
            stringResource(R.string.reprog_range, "%05X".format(p.flashStart), "%05X".format(p.flashEnd), kb(p.flashSize), p.job, p.maxBlock),
            color = Cockpit.Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
        )
        if (!state.reading) {
            Text(stringResource(R.string.reprog_estimate, duration(FlashReader.estimateSeconds(p.flashSize, p.maxBlock))), color = Cockpit.Text, fontSize = 13.sp)
            Text(stringResource(R.string.reprog_before), color = Cockpit.Warning, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.reprog_dev_session), color = Cockpit.Text, fontSize = 14.sp)
                    Text(stringResource(R.string.reprog_dev_session_hint), color = Cockpit.Muted, fontSize = 12.sp)
                }
                Switch(state.developmentSession, actions.onDevelopmentSession)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.resumeDone > 0) {
                    PillButton(stringResource(R.string.reprog_resume, state.resumeDone * 100 / state.resumeTotal.coerceAtLeast(1)), { actions.onRead(false) }, color = Cockpit.Accent, enabled = state.connected, icon = R.drawable.ic_download)
                    PillButton(stringResource(R.string.reprog_restart), { actions.onRead(true) }, enabled = state.connected, bold = false)
                } else {
                    PillButton(stringResource(R.string.reprog_read), { actions.onRead(false) }, color = Cockpit.Accent, enabled = state.connected, icon = R.drawable.ic_download)
                }
            }
            if (!state.connected) Text(stringResource(R.string.reprog_connect), color = Cockpit.Muted, fontSize = 12.sp)
        } else {
            val pr = state.progress
            var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
            if (pr != null) {
                val fraction = pr.done.toFloat() / pr.total.coerceAtLeast(1)
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().height(8.dp), color = Cockpit.Accent, trackColor = Cockpit.Border)
                val elapsed = (now - state.startedAtMs) / 1000
                val left = if (pr.done > 0 && elapsed > 5) (elapsed.toDouble() / pr.done * (pr.total - pr.done)).toLong() else null
                Text(
                    stringResource(R.string.reprog_progress, (fraction * 100).toInt(), pr.done, pr.total, "%06X".format(pr.address)),
                    color = Cockpit.Text, fontSize = 14.sp,
                )
                Text(
                    listOfNotNull(stringResource(R.string.reprog_elapsed, duration(elapsed)), left?.let { stringResource(R.string.reprog_left, duration(it)) }, if (pr.retries > 0) stringResource(R.string.reprog_retries, pr.retries) else null).joinToString(" · "),
                    color = Cockpit.Muted, fontSize = 12.sp,
                )
            }
            Text(stringResource(R.string.reprog_reading_hint), color = Cockpit.Warning, fontSize = 13.sp)
            PillButton(stringResource(R.string.reprog_stop), actions.onCancel, bold = false)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReadCard(r: FlashReadRecord, actions: ReprogActions, onDelete: (FlashReadRecord) -> Unit, highlight: Boolean) {
    val color = when {
        !r.checked -> Cockpit.Border
        r.ok -> Cockpit.Accent
        else -> Cockpit.Danger
    }
    Surface(Modifier.fillMaxWidth(), color = if (highlight) color.copy(alpha = 0.08f) else Cockpit.Card, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, if (highlight) color.copy(alpha = 0.6f) else Cockpit.Border)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (highlight) Text(stringResource(if (!r.checked || r.ok) R.string.reprog_done else R.string.reprog_done_bad), color = if (!r.checked || r.ok) Cockpit.Accent else Cockpit.Danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(r.file, color = Cockpit.Text, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            Text(
                listOf(
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(r.atMs)),
                    "${r.sgbd.uppercase()} %05X-%05X".format(r.start, r.end),
                    kb(r.end - r.start + 1),
                    duration(r.durationMs / 1000),
                ).joinToString(" · "),
                color = Cockpit.Muted, fontSize = 12.sp,
            )
            Text(stringResource(R.string.reprog_double_read, r.retries), color = Cockpit.Muted, fontSize = 12.sp)
            if (r.order != null) Text(stringResource(if (r.order == "modulo") R.string.reprog_order_modulo else R.string.reprog_order_raw), color = Cockpit.Muted, fontSize = 12.sp)
            if (r.checked) {
                r.sums.forEach { s ->
                    if (s.unknownHeader) {
                        Text(
                            "? " + stringResource(R.string.reprog_sum_unknown, stringResource(when (s.name) { "boot" -> R.string.reprog_sum_boot; "program" -> R.string.reprog_sum_program; else -> R.string.reprog_sum_calibration })),
                            color = Cockpit.Warning, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                        )
                        return@forEach
                    }
                    Text(
                        (if (s.ok) "✓ " else "✗ ") + stringResource(R.string.reprog_sum, stringResource(when (s.name) { "boot" -> R.string.reprog_sum_boot; "program" -> R.string.reprog_sum_program; else -> R.string.reprog_sum_calibration }), "%04X".format(s.computed and 0xFFFF), "%04X".format(s.stored)),
                        color = if (s.ok) Cockpit.Text else Cockpit.Danger, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                    )
                }
            } else if (r.sgbd.contains("ems2k", ignoreCase = true)) {
                Text(stringResource(R.string.reprog_no_crc_table), color = Cockpit.Warning, fontSize = 12.sp)
                r.rawFile?.let { Text(it, color = Cockpit.Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
            }
            r.ident.firstOrNull { it.first == "ID_BMW_NR" }?.let { Text("ID_BMW_NR ${it.second}", color = Cockpit.Muted, fontSize = 12.sp) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(stringResource(R.string.reprog_export), { actions.onExport(r) }, icon = R.drawable.ic_share, bold = false)
                PillButton(stringResource(R.string.coding_delete), { onDelete(r) }, icon = R.drawable.ic_delete, bold = false, color = Cockpit.Muted)
            }
        }
    }
}
