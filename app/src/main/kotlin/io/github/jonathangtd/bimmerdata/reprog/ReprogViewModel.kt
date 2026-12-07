/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.reprog

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.jonathangtd.bimmerdata.files.EcuImporter
import io.github.jonathangtd.bimmerdata.live.LiveConnection
import io.github.jonathangtd.bimmerdata.live.LiveRepository
import io.github.jonathangtd.bimmerdata.live.SgbdDescription
import io.github.jonathangtd.bimmerdata.live.reprog.Ems2000Image
import io.github.jonathangtd.bimmerdata.live.reprog.FlashReadEnd
import io.github.jonathangtd.bimmerdata.live.reprog.FlashReadProgress
import io.github.jonathangtd.bimmerdata.live.reprog.FlashReader
import io.github.jonathangtd.bimmerdata.live.reprog.MemoryReadProfile
import io.github.jonathangtd.bimmerdata.vehicle.VehicleRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** One ECU of the car on the Reprog screen: [profile] null when its flash cannot be read yet ([why]). */
data class ReprogEcu(val name: String, val sgbd: String, val profile: MemoryReadProfile?, val why: String? = null)

data class ReprogUiState(
    val loading: Boolean = true,
    val carId: String? = null,
    val carLabel: String? = null,
    val ecus: List<ReprogEcu> = emptyList(),
    val selected: String? = null,
    /** Blocks already read of the selected ECU (a read cut short): resumes there. */
    val resumeDone: Int = 0,
    val resumeTotal: Int = 0,
    /** What was done after a refusal of the memory read (null: nothing). */
    val accessStep: FlashReader.AccessStep? = null,
    val reading: Boolean = false,
    val progress: FlashReadProgress? = null,
    val startedAtMs: Long = 0,
    val last: FlashReadRecord? = null,
    val reads: List<FlashReadRecord> = emptyList(),
    val message: String? = null,
    val connected: Boolean = false,
) {
    val selectedEcu: ReprogEcu? get() = ecus.firstOrNull { it.sgbd == selected }
}

/**
 * The Reprog mode, read only for now: reads the flash of the car's DME / DDE with its own SGBD
 * ([FlashReader]), each block twice, the live reading paused meanwhile, resumable, then checks the
 * image (EMS2000: order and sums) and saves it in the app's folder.
 */
class ReprogViewModel(application: Application) : AndroidViewModel(application) {
    private val live = LiveRepository.get(application)
    private val vehicles = VehicleRepository.get(application)
    private val ecuDir = EcuImporter(application).ecuDir
    private val reader = FlashReader(live)
    val store = ReprogStore(File(application.getExternalFilesDir(null) ?: application.filesDir, "reprog"))

    private val _state = MutableStateFlow(ReprogUiState())
    val state: StateFlow<ReprogUiState> = _state.asStateFlow()
    private var job: Job? = null

    init {
        load()
        viewModelScope.launch {
            live.connection.collect { c -> _state.update { it.copy(connected = c is LiveConnection.Connected) } }
        }
    }

    fun load() {
        viewModelScope.launch {
            val car = vehicles.state.value.current
            val ecus = withContext(Dispatchers.IO) {
                car?.ecus.orEmpty().mapNotNull { e ->
                    val sgbd = e.sgbd?.substringBeforeLast('.')?.lowercase(Locale.ROOT) ?: return@mapNotNull null
                    val file = File(ecuDir, "$sgbd.prg")
                    val desc = if (file.isFile) SgbdDescription.read(file) else null
                    val profile = desc?.let { MemoryReadProfile.of(sgbd, it) }
                    val engine = Regex("DME|DDE|EMS|^MS|MSV|MSD|MSS|MEV|ME9|D\\d\\dM|MOTOR|ENGINE", RegexOption.IGNORE_CASE)
                    when {
                        profile != null -> ReprogEcu(e.name, sgbd, profile)
                        engine.containsMatchIn(e.name) || engine.containsMatchIn(sgbd) || e.address == 0x12 ->
                            ReprogEcu(e.name, sgbd, null, if (desc == null) "no ECU file $sgbd.prg" else "no memory read job known for $sgbd")
                        else -> null
                    }
                }.sortedByDescending { it.profile != null }
            }
            val reads = withContext(Dispatchers.IO) { store.reads() }
            _state.update {
                it.copy(loading = false, carId = car?.id, carLabel = car?.label, ecus = ecus, reads = reads)
            }
            (ecus.firstOrNull { it.profile != null } ?: ecus.firstOrNull())?.let { select(it.sgbd) }
        }
    }

    fun select(sgbd: String) {
        if (_state.value.reading) return
        _state.update { it.copy(selected = sgbd, last = null, message = null) }
        refreshResume()
    }

    private fun refreshResume() {
        val s = _state.value
        val p = s.selectedEcu?.profile ?: return _state.update { it.copy(resumeDone = 0, resumeTotal = 0) }
        val carId = s.carId ?: return
        viewModelScope.launch {
            val (st, _) = withContext(Dispatchers.IO) { store.partial(p.sgbd, carId, p.flashStart, p.flashEnd, p.maxBlock) }
            _state.update { it.copy(resumeDone = st.done.cardinality(), resumeTotal = st.blocks) }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** Reads the flash of the selected ECU (resumes a read cut short unless [restart]). */
    fun read(restart: Boolean = false) {
        val s = _state.value
        val ecu = s.selectedEcu ?: return
        val p = ecu.profile ?: return
        val carId = s.carId ?: return _state.update { it.copy(message = "No car: add or pick a car first") }
        if (job?.isActive == true) return
        job = viewModelScope.launch {
            val wasPaused = live.paused.value
            // nothing else on the line while the flash is read: the live reading waits
            live.setReadingPaused(true)
            var saveState: (() -> Unit)? = null
            try {
                if (restart) withContext(Dispatchers.IO) { store.dropPartial(p.sgbd, carId, p.flashStart, p.flashEnd) }
                val (state, started) = withContext(Dispatchers.IO) { store.partial(p.sgbd, carId, p.flashStart, p.flashEnd, p.maxBlock) }
                val startedAt = started ?: System.currentTimeMillis()
                _state.update { it.copy(reading = true, accessStep = null, message = null, last = null, startedAtMs = System.currentTimeMillis(), progress = FlashReadProgress(state.done.cardinality(), state.blocks, 0, p.flashStart)) }
                val ident = reader.ident(p.sgbd)
                saveState = { store.savePartial(p.sgbd, carId, state, startedAt) }
                var sinceSave = 0
                val end = reader.readWithAccess(p, state, onStep = { step -> _state.update { it.copy(accessStep = step) } }) { progress ->
                    _state.update { it.copy(progress = progress) }
                    if (++sinceSave >= 32) {
                        sinceSave = 0
                        runCatching { saveState?.invoke() }
                    }
                }
                when (end) {
                    FlashReadEnd.Complete -> {
                        val record = withContext(Dispatchers.IO) { finish(p, carId, s.carLabel ?: carId, ident, state.data, startedAt, _state.value.progress?.retries ?: 0) }
                        store.dropPartial(p.sgbd, carId, p.flashStart, p.flashEnd)
                        saveState = null
                        _state.update { it.copy(reading = false, last = record, reads = store.reads(), resumeDone = 0) }
                    }
                    FlashReadEnd.Cancelled -> _state.update { it.copy(reading = false, message = "Read stopped: it resumes where it stopped") }
                    is FlashReadEnd.Refused -> _state.update {
                        it.copy(
                            reading = false,
                            message = if (end.keyRefused) {
                                "The DME refused the security access (%s). Not tried again: wrong keys can lock it for a while. It may want the programming session (0x85) first, which is not opened.".format(end.status)
                            } else {
                                "The ECU refuses to give its memory at %06X (%s), even in development session.".format(end.address, end.status)
                            },
                        )
                    }
                    is FlashReadEnd.Failed -> _state.update {
                        it.copy(reading = false, message = "Read stopped at %06X: %s. Check the cable and the ignition, then resume.".format(end.address, end.reason))
                    }
                }
            } catch (e: Exception) {
                _state.update { it.copy(reading = false, message = e.message ?: e.javaClass.simpleName) }
            } finally {
                withContext(NonCancellable) {
                    saveState?.let { s2 -> withContext(Dispatchers.IO) { runCatching { s2() } } }
                    if (!wasPaused) live.setReadingPaused(false)
                    _state.update { it.copy(reading = false) }
                    refreshResume()
                }
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    private fun finish(p: MemoryReadProfile, carId: String, carLabel: String, ident: List<Pair<String, String>>, data: ByteArray, startedAt: Long, retries: Int): FlashReadRecord {
        val now = System.currentTimeMillis()
        val check = if (p.isEms2000 && data.size == Ems2000Image.Size) Ems2000Image.check(data) else null
        val file = ReprogStore.fileName(now, carLabel, p.sgbd, ident)
        // EMS2000 without CRC table in either order: both orders are kept, none is chosen
        val modulo = if (check != null && check.image == null) Ems2000Image.moduloOrder(data) else null
        val main = check?.image ?: data
        val second = when {
            check?.image != null && check.order != "raw" -> data
            modulo != null -> modulo
            else -> null
        }
        val raw = when {
            check?.image != null && check.order != "raw" -> ReprogStore.fileName(now, carLabel, p.sgbd, ident, "_raw")
            modulo != null -> ReprogStore.fileName(now, carLabel, p.sgbd, ident, "_mod80000")
            else -> null
        }
        val record = FlashReadRecord(
            carId, carLabel, p.sgbd, p.ecu, p.flashStart, p.flashEnd, now, now - startedAt, ident, file, raw,
            check?.order, check?.sums?.map { SumRecord(it.name, it.computed, it.stored) }.orEmpty(), retries,
        )
        return store.saveRead(record, main, second)
    }

    /** Copies a read to a document the user picked (ACTION_CREATE_DOCUMENT). */
    fun export(record: FlashReadRecord, uri: Uri) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out -> store.file(record.file).inputStream().use { it.copyTo(out) } } ?: error("cannot open")
                }.isSuccess
            }
            _state.update { it.copy(message = if (ok) "${record.file} exported" else "Export of ${record.file} failed") }
        }
    }

    fun delete(record: FlashReadRecord) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.delete(record) }
            _state.update { it.copy(reads = store.reads(), last = it.last?.takeIf { l -> l != record }) }
        }
    }
}
