/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.coding

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.jonathangtd.bimmerdata.R
import io.github.jonathangtd.bimmerdata.dashboard.ui.PillButton
import io.github.jonathangtd.bimmerdata.dashboard.ui.RoundIconButton
import io.github.jonathangtd.bimmerdata.live.coding.BlockKind
import io.github.jonathangtd.bimmerdata.live.coding.CodingModule
import io.github.jonathangtd.bimmerdata.live.coding.CodingParameter
import io.github.jonathangtd.bimmerdata.live.coding.CodingPlan
import io.github.jonathangtd.bimmerdata.ui.BarlowCondensed
import io.github.jonathangtd.bimmerdata.ui.Cockpit
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** What the coding screen can ask for (the [CodingViewModel], or nothing in screenshots). */
class CodingActions(
    val onBack: (() -> Unit)? = null,
    val onImport: () -> Unit = {},
    val onCancelImport: () -> Unit = {},
    val onChassis: (String) -> Unit = {},
    val onEcu: (String) -> Unit = {},
    /** An ECU picked by hand among every codable ECU of the chassis. */
    val onForce: (String) -> Unit = {},
    val onDetect: () -> Unit = {},
    val onRead: () -> Unit = {},
    val onCancel: () -> Unit = {},
    val onEdit: (Int, ByteArray?) -> Unit = { _, _ -> },
    val onClearEdits: () -> Unit = {},
    val plan: () -> Result<CodingPlan> = { Result.failure(IllegalStateException()) },
    val restorePlan: (CodingBackup) -> Result<CodingPlan> = { Result.failure(IllegalStateException()) },
    val onWrite: (CodingPlan) -> Unit = {},
    val onCompare: (CodingBackup?) -> Unit = {},
    val onDeleteBackup: (CodingBackup) -> Unit = {},
    val onDismissMessage: () -> Unit = {},
)

/**
 * Coding of the car's ECUs, the NCS Expert way, with NcsDummy's view: every parameter of an ECU
 * with its name and value, changed by picking another value, written block by block and read
 * back; every read saved as a backup, compared and restored from here.
 */
@Composable
fun CodingScreen(vm: CodingViewModel = viewModel(), initialSgbd: String? = null, onBack: (() -> Unit)? = null) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(initialSgbd) { vm.preselect(initialSgbd) }
    // while writing: the screen stays on and cannot be left (the write goes on anyway)
    val writing = state.phase == CodingPhase.Writing
    BackHandler(enabled = writing) {}
    val view = LocalView.current
    DisposableEffect(writing) {
        view.keepScreenOn = writing
        onDispose { view.keepScreenOn = false }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) vm.importFolder(uri) }
    CodingContent(
        state,
        CodingActions(
            onBack = onBack?.takeIf { !writing }, onImport = { pick.launch(null) }, onCancelImport = vm::cancelImport, onChassis = vm::selectChassis,
            onEcu = { vm.selectEcu(it) }, onForce = { vm.selectEcu(it, forced = true) }, onDetect = vm::detect, onRead = vm::read, onCancel = vm::cancel, onEdit = vm::setEdit, onClearEdits = vm::clearEdits,
            plan = vm::plan, restorePlan = vm::restorePlan, onWrite = vm::write, onCompare = vm::compare,
            onDeleteBackup = vm::deleteBackup, onDismissMessage = vm::dismissMessage,
        ),
        connectionBar = { io.github.jonathangtd.bimmerdata.ui.ConnectionPill(Modifier.fillMaxWidth()) },
    )
}

private enum class CodingTab { Parameters, Backups }

/** The screen without its view model (screenshots and tests give the state). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CodingContent(
    state: CodingUiState,
    actions: CodingActions,
    initialFilter: String = "",
    /** The app's connection (cable / Bluetooth); null in screenshots. */
    connectionBar: (@Composable () -> Unit)? = null,
) {
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    var tab by rememberSaveable { mutableStateOf(CodingTab.Parameters) }
    var filter by rememberSaveable { mutableStateOf(initialFilter) }
    var onlyChanged by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf<Int?>(null) }
    var confirm by remember { mutableStateOf<Pair<CodingPlan?, String?>?>(null) }
    var restoring by remember { mutableStateOf<CodingBackup?>(null) }
    var deleting by remember { mutableStateOf<CodingBackup?>(null) }
    var forcing by remember { mutableStateOf(false) }
    val texts = CodingTexts(state)

    LazyColumn(
        Modifier.fillMaxSize().background(Cockpit.Background).padding(top = insets.calculateTopPadding()),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = insets.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "header") { Header(state, actions, onForce = { forcing = true }) }
        connectionBar?.let { bar -> item(key = "connection") { bar() } }
        state.message?.let { m -> item(key = "message") { Banner(m, Cockpit.Warning, actions.onDismissMessage) } }
        if (state.loading || state.import != null || state.chassisNames.isEmpty()) item(key = "data") { DataCard(state, actions) }
        if (state.chassisNames.isEmpty()) return@LazyColumn
        if (state.chassis == null) {
            item(key = "nochassis") { Text(stringResource(R.string.coding_chassis_none, state.carSeries ?: "?"), color = Cockpit.Warning, fontSize = 14.sp) }
            return@LazyColumn
        }
        if (state.carId == null) item(key = "nocar") { Text(stringResource(R.string.coding_no_car), color = Cockpit.Muted, fontSize = 13.sp) }
        item(key = "ecus") { EcuList(state, actions, onForce = { forcing = true }) }
        val row = state.selectedRow
        if (row == null) {
            if (state.detection?.ecus?.isNotEmpty() == true && state.detecting == null) {
                item(key = "pick") { Text(stringResource(R.string.coding_pick_ecu), color = Cockpit.Muted, fontSize = 14.sp) }
            }
            return@LazyColumn
        }
        item(key = "actions") { EcuActions(state, actions, onWrite = { confirm = actions.plan().fold({ it to null }, { null to (it.message ?: it.javaClass.simpleName) }) }) }
        state.writeResult?.takeIf { it.refused == null }?.let { r ->
            item(key = "result") { WriteResultCard(r, state, texts) }
        }
        item(key = "tabs") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TabChip(stringResource(R.string.coding_tab_params), tab == CodingTab.Parameters) { tab = CodingTab.Parameters }
                TabChip(stringResource(R.string.coding_tab_backups, state.backups.size), tab == CodingTab.Backups) { tab = CodingTab.Backups }
            }
        }
        if (tab == CodingTab.Backups) {
            if (state.backups.isEmpty()) item(key = "nobackup") { Text(stringResource(R.string.coding_no_backup), color = Cockpit.Muted, fontSize = 14.sp) }
            items(state.backups, key = { "bk${it.atMs}${it.reason}" }) { b ->
                BackupRow(b, state.compare == b, state.read != null, actions, onRestore = { restoring = b }, onDelete = { deleting = b })
            }
            return@LazyColumn
        }
        val module = state.module
        val read = state.read
        if (module == null || read == null) return@LazyColumn
        state.compare?.let { c -> item(key = "diff") { DiffCard(state, module, c, texts) } }
        item(key = "filter") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text(stringResource(R.string.coding_filter)) })
                if (state.edits.isNotEmpty()) TabChip(stringResource(R.string.coding_only_changed), onlyChanged) { onlyChanged = !onlyChanged }
            }
        }
        val values = module.decode(read.blocks)
        val q = filter.trim().lowercase(Locale.ROOT)
        module.blocks.forEachIndexed { bi, block ->
            val params = module.parameters.indices.filter { i -> module.parameters[i].location.block == bi }
                .filter { i -> !onlyChanged || i in state.edits }
                .filter { i -> q.isEmpty() || texts.searchText(module, i, values[i]).contains(q) }
            if (params.isEmpty()) return@forEachIndexed
            item(key = "block$bi") {
                Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 6.dp)) {
                    Text(block.name.replace('_', ' '), color = Cockpit.Text, fontSize = 18.sp, fontFamily = BarlowCondensed, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        listOfNotNull(block.number?.let { "#$it" }, "${block.length} B", if (block.kind != BlockKind.Coding) stringResource(R.string.coding_read_only) else null,
                            read.blocks[block.key]?.let { hexShort(it) }).joinToString(" · "),
                        color = Cockpit.Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            items(params, key = { "p$it" }) { i ->
                ParameterRow(module, i, values[i], state.edits[i], block.kind == BlockKind.Coding && state.phase == CodingPhase.Idle, texts) { picking = i }
            }
        }
    }

    picking?.let { i ->
        val module = state.module
        val read = state.read
        if (module != null && read != null) {
            ValueDialog(module, i, module.decode(module.parameters[i], read.blocks), state.edits[i], texts,
                onPick = { v -> actions.onEdit(i, v); picking = null }, onDismiss = { picking = null })
        }
    }
    confirm?.let { (plan, error) ->
        val name = state.selectedRow?.ecu?.let { "${it.family} (${it.dataName})" } ?: ""
        AlertDialog(
            onDismissRequest = { confirm = null },
            containerColor = Cockpit.Card,
            title = { Text(stringResource(R.string.coding_confirm_title, name)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (error != null) Text(error, color = Cockpit.Danger)
                    if (plan != null) {
                        state.edits.forEach { (i, v) ->
                            val m = state.module ?: return@forEach
                            val read = state.read ?: return@forEach
                            Text("${texts.name(m, i)} : ${texts.value(m.decode(m.parameters[i], read.blocks))} → ${texts.newValue(m, i, v)}", color = Cockpit.Text, fontSize = 14.sp)
                        }
                        Text(stringResource(R.string.coding_confirm_blocks, plan.changes.joinToString { it.block.name }), color = Cockpit.Muted, fontSize = 13.sp)
                        Text(stringResource(R.string.coding_confirm_text), color = Cockpit.Warning, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                if (plan != null) TextButton(onClick = { confirm = null; actions.onWrite(plan) }) { Text(stringResource(R.string.coding_write), color = Cockpit.Danger) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.coding_cancel)) } },
        )
    }
    restoring?.let { b ->
        val plan = actions.restorePlan(b)
        AlertDialog(
            onDismissRequest = { restoring = null },
            containerColor = Cockpit.Card,
            title = { Text(stringResource(R.string.coding_restore_title, dateText(b.atMs))) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    plan.exceptionOrNull()?.let { Text(it.message ?: it.javaClass.simpleName, color = Cockpit.Danger) }
                    plan.getOrNull()?.let { p ->
                        if (p.isEmpty) Text(stringResource(R.string.coding_restore_nothing), color = Cockpit.Muted)
                        else {
                            val m = state.module
                            val read = state.read
                            if (m != null && read != null) {
                                val saved = b.bytes()
                                diffs(m, saved, read.blocks).forEach { (i, old, now) ->
                                    Text("${texts.name(m, i)} : ${texts.value(now)} → ${texts.value(old)}", color = Cockpit.Text, fontSize = 14.sp)
                                }
                            }
                            Text(stringResource(R.string.coding_confirm_blocks, p.changes.joinToString { it.block.name }), color = Cockpit.Muted, fontSize = 13.sp)
                            Text(stringResource(R.string.coding_confirm_text), color = Cockpit.Warning, fontSize = 13.sp)
                        }
                    }
                }
            },
            confirmButton = {
                val p = plan.getOrNull()
                if (p != null && !p.isEmpty) TextButton(onClick = { restoring = null; actions.onWrite(p) }) { Text(stringResource(R.string.coding_restore), color = Cockpit.Danger) }
            },
            dismissButton = { TextButton(onClick = { restoring = null }) { Text(stringResource(R.string.coding_cancel)) } },
        )
    }
    if (forcing) ForceDialog(state, actions, onDismiss = { forcing = false })
    deleting?.let { b ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            containerColor = Cockpit.Card,
            title = { Text(stringResource(R.string.coding_delete_confirm)) },
            text = { Text("${dateText(b.atMs)} · ${b.fileName}") },
            confirmButton = { TextButton(onClick = { deleting = null; actions.onDeleteBackup(b) }) { Text(stringResource(R.string.coding_delete), color = Cockpit.Danger) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.coding_cancel)) } },
        )
    }
}

/** Names and values as shown: keyword, NcsDummy translation when there is one. */
internal class CodingTexts(private val state: CodingUiState) {
    /** Parameters the ECU computes itself (checksums): never edited by hand. */
    val computed: Set<Int> get() = state.keywords.computed

    fun keyword(m: CodingModule, i: Int): String = state.keywords.function(m.parameters[i].fswId)
    fun name(m: CodingModule, i: Int): String = keyword(m, i)
    fun translation(m: CodingModule, i: Int): String? = state.translations.of(keyword(m, i))

    fun optionName(pswId: Int): String = state.keywords.value(pswId)
    fun optionTranslation(pswId: Int): String? = state.translations.of(optionName(pswId))

    fun value(v: CodingModule.Value): String = when (v) {
        is CodingModule.Value.Chosen -> v.option?.let { optionName(it.pswId) } ?: "? ${hexShort(v.unpacked)}"
        is CodingModule.Value.Plain -> v.text?.takeIf { it.isNotBlank() } ?: v.number?.let { "$it (0x%X)".format(it) } ?: hexShort(v.unpacked)
        is CodingModule.Value.Missing -> "—"
    }

    fun newValue(m: CodingModule, i: Int, data: ByteArray): String = when (val p = m.parameters[i]) {
        is CodingParameter.Choice -> p.options.firstOrNull { it.data.contentEquals(data) }?.let { optionName(it.pswId) } ?: hexShort(data)
        is CodingParameter.Direct -> {
            var n = 0L
            for (b in data) n = (n shl 8) or (b.toLong() and 0xFF)
            "$n"
        }
    }

    fun searchText(m: CodingModule, i: Int, v: CodingModule.Value): String =
        listOfNotNull(keyword(m, i), translation(m, i), value(v), (v as? CodingModule.Value.Chosen)?.option?.let { optionTranslation(it.pswId) }).joinToString(" ").lowercase(Locale.ROOT)
}

private fun hexShort(b: ByteArray): String = b.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }.let { if (it.length > 47) it.take(47) + "…" else it }

private fun dateText(ms: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))

/** Parameters whose value differs between [a] and [b]: (index, value in a, value in b). */
private fun diffs(m: CodingModule, a: Map<String, ByteArray>, b: Map<String, ByteArray>): List<Triple<Int, CodingModule.Value, CodingModule.Value>> =
    m.parameters.indices.mapNotNull { i ->
        val va = m.decode(m.parameters[i], a)
        val vb = m.decode(m.parameters[i], b)
        if (va is CodingModule.Value.Missing || vb is CodingModule.Value.Missing || va.raw.contentEquals(vb.raw)) null else Triple(i, va, vb)
    }

@Composable
private fun Header(state: CodingUiState, actions: CodingActions, onForce: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        actions.onBack?.let {
            RoundIconButton(R.drawable.ic_chevron_left, stringResource(R.string.veh_back), it)
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.coding_title), color = Cockpit.Text, fontSize = 24.sp, fontFamily = BarlowCondensed, fontWeight = FontWeight.SemiBold)
            Text(listOfNotNull(state.carLabel, state.chassis?.let { "NCS $it" }).joinToString(" · "), color = Cockpit.Muted, fontSize = 13.sp, maxLines = 1)
        }
        if (state.busy) CircularProgressIndicator(Modifier.size(24.dp), color = Cockpit.Accent, strokeWidth = 2.dp)
        Box {
            RoundIconButton(R.drawable.ic_more, stringResource(R.string.coding_menu_more), { menu = true }, modifier = Modifier.padding(start = 6.dp))
            DropdownMenu(menu, { menu = false }, containerColor = Cockpit.Card) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.coding_detect_again)) },
                    onClick = { menu = false; actions.onDetect() },
                    enabled = state.connected && !state.busy && state.chassis != null && state.carId != null,
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.coding_force)) },
                    onClick = { menu = false; onForce() },
                    enabled = !state.busy && state.chassisNames.isNotEmpty(),
                )
                DropdownMenuItem(text = { Text(stringResource(R.string.coding_reimport)) }, onClick = { menu = false; actions.onImport() }, enabled = !state.busy)
            }
        }
    }
}

/** Every codable ECU of a chassis, to pick one by hand (an ECU the detection did not find). */
@Composable
private fun ForceDialog(state: CodingUiState, actions: CodingActions, onDismiss: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Cockpit.Card,
        title = { Text(stringResource(R.string.coding_force)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.coding_force_hint), color = Cockpit.Muted, fontSize = 13.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.coding_chassis), color = Cockpit.Muted, fontSize = 13.sp)
                    Spacer(Modifier.width(10.dp))
                    Box {
                        PillButton(state.chassis ?: "—", { menu = true }, icon = R.drawable.ic_chevron_down)
                        DropdownMenu(menu, { menu = false }, containerColor = Cockpit.Card) {
                            state.chassisNames.forEach { c -> DropdownMenuItem(text = { Text(c) }, onClick = { menu = false; actions.onChassis(c) }) }
                        }
                    }
                }
                state.ecus.forEach { r ->
                    Surface(
                        Modifier.fillMaxWidth().clickable(enabled = r.sgbd != null, role = Role.Button) { actions.onForce(r.ecu.dataName); onDismiss() },
                        color = Color.Transparent, shape = RoundedCornerShape(8.dp), border = BorderStroke(1.dp, Cockpit.Border),
                    ) {
                        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            Text("${r.ecu.family} · ${r.ecu.dataName}", color = if (r.sgbd != null) Cockpit.Text else Cockpit.Muted, fontSize = 14.sp)
                            Text(
                                listOfNotNull(
                                    r.sgbd ?: stringResource(R.string.coding_sgbd_missing, r.ecu.sgbds.joinToString("/")),
                                    state.detected(r.ecu.dataName)?.let { stringResource(R.string.coding_detected) },
                                ).joinToString(" · "),
                                color = if (r.sgbd == null) Cockpit.Warning else Cockpit.Muted, fontSize = 11.sp,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.coding_cancel)) } },
    )
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), color = Cockpit.Card, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, Cockpit.Border)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun Banner(text: String, color: Color, onDismiss: (() -> Unit)?) {
    Surface(Modifier.fillMaxWidth(), color = color.copy(alpha = 0.12f), shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, color.copy(alpha = 0.5f))) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, color = color, fontSize = 14.sp, modifier = Modifier.weight(1f))
            onDismiss?.let { RoundIconButton(R.drawable.ic_close, stringResource(R.string.coding_ok), it, size = 36.dp, background = Color.Transparent) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DataCard(state: CodingUiState, actions: CodingActions) {
    Card {
        val imp = state.import
        when {
            imp != null -> {
                Text(stringResource(R.string.coding_importing, imp.filesDone, imp.filesTotal), color = Cockpit.Text)
                Text(imp.current, color = Cockpit.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                PillButton(stringResource(R.string.coding_cancel), actions.onCancelImport)
            }
            state.loading -> CircularProgressIndicator(Modifier.size(24.dp), color = Cockpit.Accent, strokeWidth = 2.dp)
            state.chassisNames.isEmpty() -> {
                Text(stringResource(R.string.coding_no_data), color = Cockpit.Text, fontSize = 16.sp)
                Text(stringResource(R.string.coding_no_data_hint), color = Cockpit.Muted, fontSize = 13.sp)
                PillButton(stringResource(R.string.coding_import), actions.onImport, icon = R.drawable.ic_download, color = Cockpit.Accent)
            }
            else -> {
                var menu by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.coding_chassis), color = Cockpit.Muted, fontSize = 13.sp)
                    Spacer(Modifier.width(10.dp))
                    Box {
                        PillButton(state.chassis ?: "—", { menu = true }, icon = R.drawable.ic_chevron_down, enabled = !state.busy)
                        DropdownMenu(menu, { menu = false }, containerColor = Cockpit.Card) {
                            state.chassisNames.forEach { c -> DropdownMenuItem(text = { Text(c) }, onClick = { menu = false; actions.onChassis(c) }) }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    PillButton(stringResource(R.string.coding_reimport), actions.onImport, enabled = !state.busy, bold = false)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EcuList(state: CodingUiState, actions: CodingActions, onForce: () -> Unit) {
    val detecting = state.detecting
    if (detecting != null) {
        Card {
            Text(stringResource(R.string.coding_detecting, detecting.done + 1, detecting.total, detecting.current), color = Cockpit.Text, fontSize = 15.sp)
            Text(stringResource(R.string.coding_detect_hint), color = Cockpit.Muted, fontSize = 13.sp)
            PillButton(stringResource(R.string.coding_cancel), actions.onCancel, bold = false)
        }
        return
    }
    if (state.detection == null && !state.forced) {
        Card {
            Text(stringResource(R.string.coding_detect_title), color = Cockpit.Text, fontSize = 16.sp)
            Text(stringResource(if (state.connected) R.string.coding_detect_hint else R.string.coding_detect_connect), color = Cockpit.Muted, fontSize = 13.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(stringResource(R.string.coding_detect), actions.onDetect, color = Cockpit.Accent, enabled = state.connected && !state.busy && state.carId != null)
                PillButton(stringResource(R.string.coding_force), onForce, bold = false, enabled = !state.busy)
            }
        }
        return
    }
    // once an ECU is read, only it is shown (the list folds; "change" opens it again)
    var open by remember(state.selected, state.read != null) { mutableStateOf(state.read == null) }
    val shown = state.shownEcus
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.coding_ecus_car, shown.size).uppercase(Locale.ROOT), color = Cockpit.Muted, fontSize = 12.sp, letterSpacing = 1.2.sp, modifier = Modifier.weight(1f))
            if (!open && shown.size > 1) PillButton(stringResource(R.string.coding_change_ecu), { open = true }, bold = false, enabled = !state.busy)
        }
        if (shown.isEmpty()) Text(stringResource(R.string.coding_detect_none), color = Cockpit.Warning, fontSize = 14.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            shown.filter { open || it.ecu.dataName == state.selected }.forEach { r ->
                val selected = r.ecu.dataName == state.selected
                val d = state.detected(r.ecu.dataName)
                Surface(
                    Modifier.clickable(enabled = !state.busy, role = Role.Button) { actions.onEcu(r.ecu.dataName) },
                    color = if (selected) Cockpit.Accent.copy(alpha = 0.14f) else Cockpit.Card,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (selected) Cockpit.Accent else Cockpit.Border),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(r.ecu.family, color = if (selected) Cockpit.Accent else Cockpit.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.width(6.dp))
                            Text(r.ecu.dataName, color = Cockpit.Muted, fontSize = 11.sp)
                        }
                        Text(
                            listOfNotNull(
                                r.sgbd ?: stringResource(R.string.coding_sgbd_missing, r.ecu.sgbds.joinToString("/")),
                                d?.let { "C%02X".format(it.codingIndex) },
                                if (d == null) stringResource(R.string.coding_forced) else null,
                            ).joinToString(" · "),
                            color = if (r.sgbd == null) Cockpit.Warning else Cockpit.Muted, fontSize = 11.sp,
                        )
                        if (d != null && !d.hasData) Text(stringResource(R.string.coding_no_data_index), color = Cockpit.Warning, fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EcuActions(state: CodingUiState, actions: CodingActions, onWrite: () -> Unit) {
    Card {
        val row = state.selectedRow ?: return@Card
        Text("${row.ecu.family} · ${row.ecu.dataName} · ${row.sgbd ?: row.ecu.sgbds.joinToString("/")}", color = Cockpit.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        state.identity?.codingIndex?.takeIf { state.module != null }?.let { idx ->
            Text(
                stringResource(R.string.coding_identity, "%02X".format(idx), state.module?.fileName ?: "—", state.module?.order?.name ?: ""),
                color = Cockpit.Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
            )
        }
        state.read?.errors?.takeIf { it.isNotEmpty() }?.let { e ->
            Text(stringResource(R.string.coding_block_errors, e.entries.joinToString { (k, v) -> "$k ($v)" }), color = Cockpit.Danger, fontSize = 13.sp)
        }
        when (state.phase) {
            CodingPhase.Idle -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(stringResource(if (state.read == null) R.string.coding_read else R.string.coding_read_again), actions.onRead, color = Cockpit.Accent, enabled = row.sgbd != null)
                if (state.edits.isNotEmpty()) {
                    PillButton(stringResource(R.string.coding_write) + " · " + stringResource(R.string.coding_edits, state.edits.size), onWrite, color = Cockpit.Danger, icon = R.drawable.ic_upload)
                    PillButton(stringResource(R.string.coding_undo), actions.onClearEdits, bold = false)
                }
            }
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), color = Cockpit.Accent, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(
                        when (state.phase) {
                            CodingPhase.Identifying -> R.string.coding_identifying
                            CodingPhase.Writing -> R.string.coding_writing
                            else -> R.string.coding_reading
                        },
                    ),
                    color = Cockpit.Text, modifier = Modifier.weight(1f),
                )
                if (state.phase != CodingPhase.Writing) PillButton(stringResource(R.string.coding_cancel), actions.onCancel, bold = false)
            }
        }
    }
}

/** After a write: each block written, then the verification of the coding read again. */
@Composable
private fun WriteResultCard(r: io.github.jonathangtd.bimmerdata.live.coding.WriteReport, state: CodingUiState, texts: CodingTexts) {
    val v = r.verification
    val color = if (r.ok) Cockpit.Accent else Cockpit.Danger
    Surface(Modifier.fillMaxWidth(), color = color.copy(alpha = 0.10f), shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, color.copy(alpha = 0.6f))) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val failed = r.blocks.firstOrNull { !it.ok }
            Text(
                when {
                    r.ok -> stringResource(R.string.coding_result_ok)
                    failed != null -> stringResource(R.string.coding_result_failed, "${failed.block.name}: ${failed.message}")
                    else -> stringResource(R.string.coding_verify_failed)
                },
                color = color, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
            )
            val m = state.module
            val after = r.after
            if (v != null && m != null && after != null) {
                Text(
                    if (v.ok) stringResource(R.string.coding_verify_summary, v.blocksChecked, v.changed.size)
                    else stringResource(R.string.coding_verify_summary_problems, v.blocksChecked, v.problems.size),
                    color = Cockpit.Text, fontSize = 13.sp,
                )
                v.changed.forEach { p ->
                    val i = m.parameters.indexOf(p)
                    if (i >= 0) Text("✓ ${texts.keyword(m, i)} = ${texts.value(m.decode(p, after.blocks))}", color = Cockpit.Text, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                }
                v.problems.forEach { pb ->
                    val name = pb.parameter?.let { p -> m.parameters.indexOf(p).takeIf { it >= 0 }?.let { texts.keyword(m, it) } } ?: pb.block.name
                    val foundText = pb.found?.let { f -> pb.expected?.let { e -> stringResource(R.string.coding_verify_bytes, hexShort(f), hexShort(e)) } ?: hexShort(f) }
                    val bytes = foundText?.let { " ($it)" } ?: (if (pb.kind == io.github.jonathangtd.bimmerdata.live.coding.CodingVerification.Kind.NotReadAgain) " (" + pb.text.substringAfter('(').substringBeforeLast(')') + ")" else "")
                    val what = stringResource(
                        when (pb.kind) {
                            io.github.jonathangtd.bimmerdata.live.coding.CodingVerification.Kind.NotReadAgain -> R.string.coding_verify_not_read
                            io.github.jonathangtd.bimmerdata.live.coding.CodingVerification.Kind.ParameterDiffers -> R.string.coding_verify_differs
                            io.github.jonathangtd.bimmerdata.live.coding.CodingVerification.Kind.BlockChanged -> R.string.coding_verify_block_changed
                        },
                    )
                    Text("✗ $name : $what$bytes", color = Cockpit.Danger, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                }
                if (v.recomputed.isNotEmpty()) {
                    val names = v.recomputed.joinToString { p -> m.parameters.indexOf(p).let { if (it >= 0) texts.keyword(m, it) else "${p.fswId}" } }
                    Text(stringResource(R.string.coding_verify_recomputed, names), color = Cockpit.Muted, fontSize = 12.sp)
                }
            }
            if (v?.ok != true) Text(stringResource(R.string.coding_verify_advice), color = Cockpit.Warning, fontSize = 13.sp)
        }
    }
}

@Composable
private fun TabChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        Modifier.heightIn(min = 40.dp).clickable(role = Role.Tab, onClick = onClick),
        color = if (selected) Cockpit.Accent.copy(alpha = 0.16f) else Cockpit.Card,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, if (selected) Cockpit.Accent else Cockpit.Border),
    ) {
        Box(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
            Text(text, color = if (selected) Cockpit.Accent else Cockpit.Text, fontSize = 14.sp)
        }
    }
}

@Composable
private fun ParameterRow(m: CodingModule, i: Int, v: CodingModule.Value, edit: ByteArray?, editable: Boolean, texts: CodingTexts, onClick: () -> Unit) {
    val p = m.parameters[i]
    val canEdit = editable && v !is CodingModule.Value.Missing && p.fswId !in texts.computed && when (p) {
        is CodingParameter.Choice -> p.options.size > 1 || (v as? CodingModule.Value.Chosen)?.option == null && p.options.isNotEmpty()
        is CodingParameter.Direct -> (v as? CodingModule.Value.Plain)?.number != null && p.location.length <= 4 && p.unit != 'a'
    }
    Surface(
        Modifier.fillMaxWidth().clickable(enabled = canEdit, role = Role.Button, onClick = onClick),
        color = if (edit != null) Cockpit.Danger.copy(alpha = 0.10f) else Cockpit.Card,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (edit != null) Cockpit.Danger.copy(alpha = 0.6f) else Cockpit.Border),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(texts.keyword(m, i), color = Cockpit.Text, fontSize = 14.sp, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                texts.translation(m, i)?.let { Text(it, color = Cockpit.Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            Spacer(Modifier.width(10.dp))
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.weight(0.8f)) {
                val known = (v as? CodingModule.Value.Chosen)?.let { it.option != null } ?: true
                Text(
                    if (v is CodingModule.Value.Chosen && v.option == null) stringResource(R.string.coding_unknown_value, hexShort(v.unpacked)) else texts.value(v),
                    color = when {
                        edit != null -> Cockpit.Muted
                        !known -> Cockpit.Warning
                        else -> Cockpit.Accent
                    },
                    fontSize = 14.sp, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                (v as? CodingModule.Value.Chosen)?.option?.let { o -> texts.optionTranslation(o.pswId)?.let { Text(it, color = Cockpit.Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
                edit?.let { Text("→ ${texts.newValue(m, i, it)}", color = Cockpit.Danger, fontSize = 14.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@Composable
private fun ValueDialog(m: CodingModule, i: Int, v: CodingModule.Value, edit: ByteArray?, texts: CodingTexts, onPick: (ByteArray?) -> Unit, onDismiss: () -> Unit) {
    val p = m.parameters[i]
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Cockpit.Card,
        title = {
            Column {
                Text(texts.keyword(m, i), fontFamily = FontFamily.Monospace, fontSize = 18.sp)
                texts.translation(m, i)?.let { Text(it, color = Cockpit.Muted, fontSize = 13.sp) }
            }
        },
        text = {
            when (p) {
                is CodingParameter.Choice -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val current = (v as? CodingModule.Value.Chosen)?.option
                    p.options.forEach { o ->
                        val chosen = (edit?.contentEquals(o.data) ?: (o === current))
                        Surface(
                            Modifier.fillMaxWidth().clickable(role = Role.RadioButton) { onPick(if (o === current) null else o.data) },
                            color = if (chosen) Cockpit.Accent.copy(alpha = 0.14f) else Color.Transparent,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                Text(
                                    texts.optionName(o.pswId) + if (o === current) "  (" + stringResource(R.string.coding_current) + ")" else "",
                                    color = if (chosen) Cockpit.Accent else Cockpit.Text, fontFamily = FontFamily.Monospace, fontSize = 14.sp,
                                )
                                texts.optionTranslation(o.pswId)?.let { Text(it, color = Cockpit.Muted, fontSize = 12.sp) }
                                Text(hexShort(o.data), color = Cockpit.Muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
                is CodingParameter.Direct -> {
                    val now = (v as? CodingModule.Value.Plain)?.number
                    var text by remember { mutableStateOf(edit?.let { texts.newValue(m, i, it) } ?: now?.toString() ?: "") }
                    val bytes = text.trim().toLongOrNull()?.let { m.directBytes(p, it) }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(text, { text = it }, singleLine = true, label = { Text(stringResource(R.string.coding_number)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        if (bytes == null && text.isNotBlank()) Text(stringResource(R.string.coding_number_invalid), color = Cockpit.Danger, fontSize = 13.sp)
                        TextButton(onClick = { onPick(bytes) }, enabled = bytes != null) { Text(stringResource(R.string.coding_ok)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.coding_cancel)) } },
    )
}

@Composable
private fun DiffCard(state: CodingUiState, m: CodingModule, backup: CodingBackup, texts: CodingTexts) {
    val read = state.read ?: return
    Card {
        Text(stringResource(R.string.coding_diff_title, dateText(backup.atMs)), color = Cockpit.Text, fontWeight = FontWeight.SemiBold)
        if (backup.fileName != m.fileName) {
            Text("${backup.fileName} ≠ ${m.fileName}", color = Cockpit.Warning, fontSize = 13.sp)
            return@Card
        }
        val list = diffs(m, backup.bytes(), read.blocks)
        if (list.isEmpty()) Text(stringResource(R.string.coding_diff_none), color = Cockpit.Muted, fontSize = 14.sp)
        list.forEach { (i, saved, now) ->
            Text("${texts.keyword(m, i)} : ${texts.value(saved)} → ${texts.value(now)}", color = Cockpit.Text, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupRow(b: CodingBackup, comparing: Boolean, canUse: Boolean, actions: CodingActions, onRestore: () -> Unit, onDelete: () -> Unit) {
    Card {
        Text(dateText(b.atMs), color = Cockpit.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(
            listOf(
                stringResource(
                    when (b.reason) {
                        BackupReason.Read -> R.string.coding_backup_read
                        BackupReason.BeforeWrite -> R.string.coding_backup_before
                        BackupReason.AfterWrite -> R.string.coding_backup_after
                    },
                ),
                b.fileName, "index %02X".format(b.codingIndex), b.sgbd,
            ).joinToString(" · "),
            color = Cockpit.Muted, fontSize = 12.sp,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(stringResource(if (comparing) R.string.coding_compare_stop else R.string.coding_compare), { actions.onCompare(if (comparing) null else b) }, enabled = canUse, bold = false)
            PillButton(stringResource(R.string.coding_restore), onRestore, enabled = canUse, color = Cockpit.Danger, bold = false)
            PillButton(stringResource(R.string.coding_delete), onDelete, bold = false, icon = R.drawable.ic_delete)
        }
    }
}
