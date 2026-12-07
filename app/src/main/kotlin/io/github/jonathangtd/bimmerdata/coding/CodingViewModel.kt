/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.coding

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.jonathangtd.bimmerdata.files.EcuImporter
import io.github.jonathangtd.bimmerdata.live.CableExecutor
import io.github.jonathangtd.bimmerdata.live.CableUnavailableException
import io.github.jonathangtd.bimmerdata.live.LiveRepository
import io.github.jonathangtd.bimmerdata.live.coding.CodableEcu
import io.github.jonathangtd.bimmerdata.live.coding.CodingIdentity
import io.github.jonathangtd.bimmerdata.live.coding.CodingModule
import io.github.jonathangtd.bimmerdata.live.coding.CodingPlan
import io.github.jonathangtd.bimmerdata.live.coding.CodingRead
import io.github.jonathangtd.bimmerdata.live.coding.CodingRefused
import io.github.jonathangtd.bimmerdata.live.coding.CodingService
import io.github.jonathangtd.bimmerdata.live.coding.WriteReport
import io.github.jonathangtd.bimmerdata.live.coding.NcsChassis
import io.github.jonathangtd.bimmerdata.live.coding.NcsData
import io.github.jonathangtd.bimmerdata.live.coding.NcsKeywords
import io.github.jonathangtd.bimmerdata.live.coding.NcsTranslations
import io.github.jonathangtd.bimmerdata.live.vehicle.UserConfirmation
import io.github.jonathangtd.bimmerdata.live.vehicle.Vehicle
import io.github.jonathangtd.bimmerdata.vehicle.VehicleRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** One codable ECU of the chassis shown, with what the screen needs to know about it. */
data class CodingEcuRow(
    val ecu: CodableEcu,
    /** The car's ECU list has it (same SGBD). */
    val inCar: Boolean,
    /** The SGBD the coding jobs will run on, null when none of [CodableEcu.sgbds] is imported. */
    val sgbd: String?,
)

enum class CodingPhase { Idle, Identifying, Detecting, Reading, Writing }

data class CodingImportUi(val filesDone: Int, val filesTotal: Int, val current: String)

/** Detection in progress: [done] of [total] codable ECUs asked, [current] the family being asked. */
data class CodingDetectUi(val done: Int, val total: Int, val current: String)

data class CodingUiState(
    val loading: Boolean = true,
    /** Chassis names of the imported NCS data (empty: nothing imported). */
    val chassisNames: List<String> = emptyList(),
    val import: CodingImportUi? = null,
    val carId: String? = null,
    val carLabel: String? = null,
    val carSeries: String? = null,
    val chassis: String? = null,
    val ecus: List<CodingEcuRow> = emptyList(),
    val selected: String? = null,
    val phase: CodingPhase = CodingPhase.Idle,
    val identity: CodingIdentity? = null,
    val module: CodingModule? = null,
    val read: CodingRead? = null,
    val keywords: NcsKeywords = NcsKeywords(emptyMap(), emptyMap()),
    val translations: NcsTranslations = NcsTranslations.Empty,
    /** Pending changes: parameter index in [CodingModule.parameters] -> new value (unpacked bytes). */
    val edits: Map<Int, ByteArray> = emptyMap(),
    val backups: List<CodingBackup> = emptyList(),
    /** Backup compared with the data read, null: none. */
    val compare: CodingBackup? = null,
    val writeResult: WriteReport? = null,
    val message: String? = null,
    /** Last detection of the car's codable ECUs (null: none yet for this car and chassis). */
    val detection: CodingDetection? = null,
    val detecting: CodingDetectUi? = null,
    /** The selected ECU was picked by hand among every codable ECU of the chassis ("force"). */
    val forced: Boolean = false,
    val connected: Boolean = false,
) {
    val selectedRow: CodingEcuRow? get() = ecus.firstOrNull { it.ecu.dataName == selected }

    /** The ECUs shown: those detected in the car (and the one forced, if any). */
    val shownEcus: List<CodingEcuRow>
        get() {
            val found = detection?.ecus?.map { it.dataName }?.toSet().orEmpty()
            return ecus.filter { it.ecu.dataName in found || (forced && it.ecu.dataName == selected) }
        }

    fun detected(dataName: String): DetectedCodingEcu? = detection?.ecus?.firstOrNull { it.dataName == dataName }
    val busy: Boolean get() = phase != CodingPhase.Idle || import != null
}

/**
 * The coding screen: imported NCS data, codable ECUs of the car's chassis, read / change / write
 * of one ECU's coding, backups. Every read is saved as a backup; a write is only proposed from a
 * complete read, re-checked by [CodingPlan] and [CodingService] (coding index, data unchanged,
 * read back).
 */
class CodingViewModel(application: Application) : AndroidViewModel(application) {

    private val importer = NcsImporter(application)
    private val ecuDir = EcuImporter(application).ecuDir
    private val vehicles = VehicleRepository.get(application)
    private val cable: CableExecutor = LiveRepository.get(application)
    private val service = CodingService(cable)
    private val backups = CodingBackupStore(File(application.filesDir, "coding-backups"))
    private val detections = CodingDetectionStore(File(application.filesDir, "coding-detection"))
    private val live = LiveRepository.get(application)

    private val _state = MutableStateFlow(CodingUiState())
    val state: StateFlow<CodingUiState> = _state.asStateFlow()

    private var data: NcsData? = null
    private var chassis: NcsChassis? = null
    private var importJob: Job? = null
    private var runJob: Job? = null
    private var preselectSgbd: String? = null

    init {
        viewModelScope.launch {
            // NCS data pushed to the app's folder (adb push): imported once, again when it changes
            try {
                val n = importer.importDeviceFolderIfNew { p -> _state.update { it.copy(import = CodingImportUi(p.filesDone, p.filesTotal, p.current)) } }
                if (n != null) _state.update { it.copy(message = "$n NCS files imported from ${NcsImporter.DEVICE_FOLDER}") }
            } catch (e: Exception) {
                _state.update { it.copy(message = "${NcsImporter.DEVICE_FOLDER}: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                _state.update { it.copy(import = null) }
            }
            reload()
        }
        // another car shown: its chassis, detection and backups
        viewModelScope.launch {
            var last = vehicles.state.value.current?.id
            vehicles.state.collect { v ->
                val id = v.current?.id
                if (id != last) {
                    last = id
                    if (!_state.value.busy) reload()
                }
            }
        }
        // connected and the car never detected for this chassis: detect its codable ECUs at once
        viewModelScope.launch {
            live.connection.collect { c ->
                val connected = c is io.github.jonathangtd.bimmerdata.live.LiveConnection.Connected
                _state.update { it.copy(connected = connected) }
                if (connected) autoDetect()
            }
        }
    }

    private fun autoDetect() {
        val s = _state.value
        if (!s.loading && s.connected && s.detection == null && s.chassis != null && s.carId != null && !s.busy) detect()
    }

    /** Opens the screen on the codable ECU that runs on [sgbd] (from an ECU's detail). */
    fun preselect(sgbd: String?) {
        preselectSgbd = sgbd
        if (!_state.value.loading) applyPreselect()
    }

    private fun applyPreselect() {
        val s = preselectSgbd ?: return
        val c = chassis ?: return
        val candidates = c.ecusForSgbd(s)
        val found = _state.value.detection?.ecus?.map { it.dataName }.orEmpty()
        (candidates.firstOrNull { it.dataName in found } ?: candidates.firstOrNull())?.let { selectEcu(it.dataName, forced = it.dataName !in found) }
        preselectSgbd = null
    }

    private fun reload(chassisName: String? = null) {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            val car = vehicles.state.value.current
            val loaded = withContext(Dispatchers.IO) {
                val d = NcsData(importer.ncsDir)
                val c = chassisName?.let { n -> d.chassis.firstOrNull { it.name == n } } ?: defaultChassis(d, car)
                Loaded(d, c, c?.let { runCatching { it.keywords() }.getOrNull() }, d.translations, rows(c, car), if (c != null && car != null) detections.load(car.id, c.name) else null)
            }
            data = loaded.data
            chassis = loaded.chassis
            _state.update {
                it.copy(
                    loading = false,
                    chassisNames = loaded.data.chassis.map { c -> c.name },
                    carId = car?.id, carLabel = car?.label, carSeries = car?.series,
                    chassis = loaded.chassis?.name,
                    ecus = loaded.rows,
                    keywords = loaded.keywords ?: NcsKeywords(emptyMap(), emptyMap()),
                    translations = loaded.translations,
                    selected = null, identity = null, module = null, read = null, edits = emptyMap(), backups = emptyList(), compare = null, writeResult = null,
                    detection = loaded.detection, forced = false,
                )
            }
            selectFirstDetected()
            applyPreselect()
            autoDetect()
        }
    }

    private class Loaded(
        val data: NcsData,
        val chassis: NcsChassis?,
        val keywords: NcsKeywords?,
        val translations: NcsTranslations,
        val rows: List<CodingEcuRow>,
        val detection: CodingDetection?,
    )

    /** Selects the first detected ECU (the car's own ECUs with coding data first) when none is selected. */
    private fun selectFirstDetected() {
        val s = _state.value
        if (s.selected != null) return
        val shown = s.shownEcus
        val first = shown.firstOrNull { s.detected(it.ecu.dataName)?.hasData == true && it.inCar }
            ?: shown.firstOrNull { s.detected(it.ecu.dataName)?.hasData == true } ?: shown.firstOrNull()
        first?.let { selectEcu(it.ecu.dataName) }
    }

    /**
     * Asks every codable ECU of the chassis for its coding index (C_CI_LESEN / IDENT, read only,
     * one cable operation each): those that answer are the car's codable ECUs. Saved per car.
     */
    fun detect() {
        val s = _state.value
        val c = chassis ?: return
        val carId = s.carId ?: run {
            _state.update { it.copy(message = "No car: add or detect a car first") }
            return
        }
        if (s.busy || runJob?.isActive == true) return
        val rows = s.ecus.filter { it.sgbd != null }
        runJob = viewModelScope.launch {
            val found = ArrayList<DetectedCodingEcu>()
            try {
                _state.update { it.copy(phase = CodingPhase.Detecting, message = null, detecting = CodingDetectUi(0, rows.size, "")) }
                rows.forEachIndexed { i, row ->
                    _state.update { it.copy(detecting = CodingDetectUi(i, rows.size, row.ecu.family)) }
                    val ident = service.identify(row.sgbd!!)
                    ident.codingIndex?.let { idx -> found += DetectedCodingEcu(row.ecu.family, row.ecu.dataName, row.sgbd, idx, idx in row.ecu.indexes) }
                }
                val d = CodingDetection(carId, c.name, System.currentTimeMillis(), CodingDetectionStore.keep(found))
                runCatching { detections.save(d) }
                _state.update { it.copy(phase = CodingPhase.Idle, detecting = null, detection = d, selected = if (it.forced) it.selected else null, forced = it.forced && it.selected != null) }
                selectFirstDetected()
                if (d.ecus.isEmpty()) _state.update { it.copy(message = "No codable ECU answered (ignition on? right chassis ${c.name}?)") }
            } catch (e: CancellationException) {
                _state.update { it.copy(phase = CodingPhase.Idle, detecting = null) }
                throw e
            } catch (e: CableUnavailableException) {
                _state.update { it.copy(phase = CodingPhase.Idle, detecting = null, message = e.message) }
            } catch (e: Exception) {
                _state.update { it.copy(phase = CodingPhase.Idle, detecting = null, message = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun defaultChassis(d: NcsData, car: Vehicle?): NcsChassis? {
        d.chassisFor(car?.series)?.let { return it }
        // series unknown: the chassis whose codable ECUs the car has the most of
        val sgbds = car?.ecus?.mapNotNull { it.sgbd }.orEmpty()
        return d.chassis.maxByOrNull { c -> sgbds.count { s -> c.ecusForSgbd(s).isNotEmpty() } }?.takeIf { c -> sgbds.any { s -> c.ecusForSgbd(s).isNotEmpty() } }
    }

    private fun rows(c: NcsChassis?, car: Vehicle?): List<CodingEcuRow> {
        if (c == null) return emptyList()
        val carSgbds = car?.ecus?.mapNotNull { it.sgbd?.substringBeforeLast('.')?.uppercase(Locale.ROOT) }.orEmpty().toSet()
        val files = ecuDir.listFiles()?.map { it.name.lowercase(Locale.ROOT) }.orEmpty().toSet()
        return c.ecus().map { e ->
            CodingEcuRow(e, e.sgbds.any { it in carSgbds }, e.sgbds.firstOrNull { "${it.lowercase(Locale.ROOT)}.prg" in files })
        }.sortedWith(compareByDescending<CodingEcuRow> { it.inCar }.thenBy { it.ecu.family })
    }

    fun selectChassis(name: String) = reload(name)

    /** Selects a codable ECU; [forced]: picked by hand among every ECU of the chassis, not detected. */
    fun selectEcu(dataName: String, forced: Boolean = false) {
        if (_state.value.busy) return
        val carId = _state.value.carId
        _state.update {
            it.copy(
                selected = dataName, forced = forced, identity = null, module = null, read = null, edits = emptyMap(), compare = null, writeResult = null,
                backups = carId?.let { id -> backups.list(id, dataName) }.orEmpty(),
            )
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    // ---------------------------------------------------------------- import

    fun importFolder(uri: Uri) {
        if (importJob?.isActive == true) return
        importJob = viewModelScope.launch {
            _state.update { it.copy(import = CodingImportUi(0, 0, ""), message = null) }
            try {
                val n = importer.import(uri) { p -> _state.update { it.copy(import = CodingImportUi(p.filesDone, p.filesTotal, p.current)) } }
                _state.update { it.copy(import = null, message = "$n NCS files imported") }
                reload()
            } catch (e: CancellationException) {
                _state.update { it.copy(import = null) }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(import = null, message = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    fun cancelImport() {
        importJob?.cancel()
    }

    // ---------------------------------------------------------------- read

    fun read() {
        val row = _state.value.selectedRow ?: return
        val c = chassis ?: return
        val sgbd = row.sgbd ?: run {
            _state.update { it.copy(message = "SGBD ${row.ecu.sgbds.joinToString(" / ")} missing: import an EDIABAS Ecu folder that has it (Tool32)") }
            return
        }
        if (runJob?.isActive == true) return
        runJob = viewModelScope.launch {
            try {
                _state.update { it.copy(phase = CodingPhase.Reading, message = null, writeResult = null, identity = null, module = null, read = null, edits = emptyMap()) }
                // IDENT and every block in one operation on the cable (the live reading waits)
                val r = service.identifyAndRead(sgbd) { index -> c.module(row.ecu, index) }
                val index = r.identity.codingIndex
                val module = r.module
                val read = r.read
                when {
                    r.problem != null -> _state.update { it.copy(phase = CodingPhase.Idle, identity = r.identity, message = r.problem) }
                    module == null || read == null || index == null -> {
                        val have = row.ecu.indexes.joinToString { "C%02X".format(it) }
                        _state.update { it.copy(phase = CodingPhase.Idle, identity = r.identity, message = "Coding index %02X: no ${row.ecu.dataName}.C%02X in the NCS data (has $have). Import newer SP-Daten.".format(index ?: 0, index ?: 0)) }
                    }
                    else -> {
                        saveBackup(row, sgbd, module, index, read.blocks, BackupReason.Read)
                        _state.update { it.copy(phase = CodingPhase.Idle, identity = r.identity, module = module, read = read, edits = emptyMap()) }
                    }
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(phase = CodingPhase.Idle) }
                throw e
            } catch (e: CableUnavailableException) {
                _state.update { it.copy(phase = CodingPhase.Idle, message = e.message) }
            } catch (e: Exception) {
                _state.update { it.copy(phase = CodingPhase.Idle, message = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    fun cancel() {
        runJob?.cancel()
    }

    private fun saveBackup(row: CodingEcuRow, sgbd: String, m: CodingModule, index: Int, blocks: Map<String, ByteArray>, reason: BackupReason) {
        val s = _state.value
        val carId = s.carId ?: return
        if (blocks.isEmpty()) return
        runCatching {
            backups.save(CodingBackup(carId, s.carLabel ?: carId, chassis?.name ?: "", row.ecu.dataName, m.fileName, index, sgbd, System.currentTimeMillis(), reason, CodingBackup.hex(blocks)))
        }
        _state.update { it.copy(backups = backups.list(carId, row.ecu.dataName)) }
    }

    // ---------------------------------------------------------------- changes

    /** Sets the new value of parameter [index] (null: back to the value read). */
    fun setEdit(index: Int, value: ByteArray?) {
        val s = _state.value
        val read = s.read ?: return
        val m = s.module ?: return
        val current = m.decode(m.parameters[index], read.blocks)
        val same = value == null || when (current) {
            is CodingModule.Value.Chosen -> current.unpacked.contentEquals(value)
            is CodingModule.Value.Plain -> current.unpacked.contentEquals(value)
            is CodingModule.Value.Missing -> false
        }
        _state.update { it.copy(edits = if (same) it.edits - index else it.edits + (index to value!!), writeResult = null) }
    }

    fun clearEdits() = _state.update { it.copy(edits = emptyMap()) }

    /** The blocks with the pending changes applied, or the reason they cannot be written. */
    fun plan(): Result<CodingPlan> = runCatching {
        val s = _state.value
        val m = s.module ?: throw CodingRefused("nothing read")
        val read = s.read ?: throw CodingRefused("nothing read")
        if (!read.complete) throw CodingRefused("the last read is incomplete: read again")
        var after: Map<String, ByteArray> = read.blocks
        for ((i, v) in s.edits) after = m.encode(after, m.parameters[i], v)
        CodingPlan.of(m, read.blocks, after, computedFsw = s.keywords.computed)
    }

    /** The write of [backup] over the data read (restore), or the reason it is not possible. */
    fun restorePlan(backup: CodingBackup): Result<CodingPlan> = runCatching {
        val s = _state.value
        val m = s.module ?: throw CodingRefused("read the ECU first")
        val read = s.read ?: throw CodingRefused("read the ECU first")
        if (!read.complete) throw CodingRefused("the last read is incomplete: read again")
        if (backup.fileName != m.fileName || backup.codingIndex != s.identity?.codingIndex) {
            throw CodingRefused("backup of ${backup.fileName}, the ECU is ${m.fileName}")
        }
        CodingPlan.of(m, read.blocks, backup.bytes().filterKeys { it in read.blocks }, restore = true, computedFsw = s.keywords.computed)
    }

    /** Writes [plan] (the user confirmed it in a dialog), then reads everything again. */
    fun write(plan: CodingPlan) {
        val s = _state.value
        val row = s.selectedRow ?: return
        val sgbd = row.sgbd ?: return
        val index = s.identity?.codingIndex ?: return
        val read = s.read ?: return
        if (runJob?.isActive == true || plan.isEmpty) return
        runJob = viewModelScope.launch {
            try {
                _state.update { it.copy(phase = CodingPhase.Writing, message = null, writeResult = null) }
                saveBackup(row, sgbd, plan.module, index, read.blocks, BackupReason.BeforeWrite)
                // checks, write, read back and the final read: one operation that cannot be cancelled
                val report = service.write(sgbd, plan, UserConfirmation("coding ${row.ecu.dataName}"), index)
                report.after?.let { saveBackup(row, sgbd, plan.module, index, it.blocks, BackupReason.AfterWrite) }
                _state.update {
                    it.copy(
                        phase = CodingPhase.Idle, writeResult = report,
                        read = report.after ?: it.read,
                        edits = if (report.ok) emptyMap() else it.edits,
                        message = report.refused,
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(phase = CodingPhase.Idle, message = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    // ---------------------------------------------------------------- backups

    fun compare(backup: CodingBackup?) = _state.update { it.copy(compare = backup) }

    fun deleteBackup(backup: CodingBackup) {
        backups.delete(backup)
        val s = _state.value
        _state.update { it.copy(backups = s.carId?.let { id -> backups.list(id, backup.dataName) }.orEmpty(), compare = it.compare?.takeIf { c -> c != backup }) }
    }
}
