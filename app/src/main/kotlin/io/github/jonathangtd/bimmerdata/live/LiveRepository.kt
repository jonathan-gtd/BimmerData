/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.jonathangtd.bimmerdata.bluetooth.BluetoothAccess
import io.github.jonathangtd.bimmerdata.bluetooth.BluetoothSppPort
import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.deepobd.AdapterInfo
import io.github.jonathangtd.bimmerdata.ediabas.deepobd.CanMode
import io.github.jonathangtd.bimmerdata.ediabas.deepobd.DeepObdPort
import io.github.jonathangtd.bimmerdata.ediabas.sim.EcuSimulator
import io.github.jonathangtd.bimmerdata.ediabas.sim.VehicleSimulator
import io.github.jonathangtd.bimmerdata.files.EcuImporter
import io.github.jonathangtd.bimmerdata.live.vehicle.JobRunner
import io.github.jonathangtd.bimmerdata.live.vehicle.SharedJobRunner
import io.github.jonathangtd.bimmerdata.settings.AppSettings
import io.github.jonathangtd.bimmerdata.settings.Settings
import io.github.jonathangtd.bimmerdata.usb.UsbCable
import io.github.jonathangtd.bimmerdata.usb.UsbFtdiSerialPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** How the app reaches the car: K+DCAN cable, Deep OBD Bluetooth adapter, or the simulated car. */
enum class LiveMode { Usb, Bluetooth, Simulation }

/**
 * The one connection of the app (cable or simulated car). While [Connected], the acquisition
 * engine reads what the dashboard / Android Auto / recording need ([LiveDataSource.status] tells
 * how that goes: reading, reconnecting, ECU not answering) and every one-off user of the cable
 * (Tool32, faults, API) goes through [LiveRepository.exclusive].
 */
sealed interface LiveConnection {
    data object Disconnected : LiveConnection
    data class Connecting(val mode: LiveMode) : LiveConnection
    data class Connected(val mode: LiveMode, val label: String) : LiveConnection
    data class Failed(val mode: LiveMode, val message: String) : LiveConnection
}

/** Mode of the connection, null when disconnected. */
val LiveConnection.mode: LiveMode?
    get() = when (this) {
        LiveConnection.Disconnected -> null
        is LiveConnection.Connecting -> mode
        is LiveConnection.Connected -> mode
        is LiveConnection.Failed -> mode
    }

/**
 * Process-wide **cable manager**: the single owner of the K+DCAN cable (or of the simulated car)
 * for the whole app. [liveDataSource], [recorder] and [catalog] are stable objects the UI can keep
 * for the whole app life; [connect]/[disconnect] swap the acquisition engine behind them.
 *
 * - One connection, one [AcquisitionEngine], one interpreter. The dashboard, Android Auto and the
 *   CSV recording read through the engine; Tool32, the vehicle scan / fault memory ([jobRunner])
 *   and the REST API run their jobs with [exclusive]: each job is slipped in between two read
 *   cycles and the reading goes on by itself (a long job leaves a pause line in the CSV). Nobody
 *   waits for another user to "release" the cable.
 * - [exclusive] connects first if needed, in the last mode the user chose (else the default mode).
 * - USB mode: K+DCAN cable through [UsbFtdiSerialPort]; the [AcquisitionService] foreground
 *   service keeps it running with the screen off and shows the ongoing notification.
 * - Simulation mode: a simulated E90 ([VehicleSimulator.e90]: 14 ECUs, MSV70-like engine ECU with
 *   moving values) on a simulated K-line with realistic timing, kept for the app's life (cleared
 *   faults stay cleared); runs in-process without the foreground service (Android 14 only grants
 *   a connectedDevice service with a real device).
 *
 * All methods except [exclusive] are non-blocking and may be called from the main thread.
 */
class LiveRepository private constructor(context: Context) : CableExecutor {

    private val app: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val importer = EcuImporter(app)
    private val settings = AppSettings.get(app)

    private val edCatalog = EdiabasMeasurementCatalog(importer.ecuDir, File(app.cacheDir, "measurement_catalog.tsv"))

    private val sensorCatalog = SensorCatalog(edCatalog, { io.github.jonathangtd.bimmerdata.gps.PhoneSensorTexts.gpsMeasurements(app) }, app.getString(io.github.jonathangtd.bimmerdata.R.string.s3_gps_catalog))

    /** The computed values (formulas) of the active profile, listed with the values of their ECU. */
    private val computedCatalog = ComputedCatalog(
        sensorCatalog,
        { io.github.jonathangtd.bimmerdata.profiles.Computeds.defs(io.github.jonathangtd.bimmerdata.profiles.ProfileStore.state.value?.active?.computed.orEmpty()) },
    )

    /** Measurements of the imported ECU folder, the phone's GPS and the active profile's computed values (call off the main thread: file I/O). */
    val catalog: MeasurementCatalog get() = computedCatalog

    /** The ECU files were changed outside the in-app import (REST API): forget the parsed catalog. */
    fun ecuFilesChanged() = edCatalog.invalidate()

    private val proxy = LiveDataProxy(scope)

    /** Samples and status of the current acquisition; [LiveDataSource.setMeasurements] survives reconnects. */
    val liveDataSource: LiveDataSource get() = proxy

    /** Where the phone's own sensors (GPS) put their samples, next to the ECU ones. */
    val phoneSensors: PhoneSensorInput get() = proxy

    /**
     * What the phone dashboard and Android Auto want read; the engine reads their merge, plus the
     * rest of the active profile ([ReadScope]): the Telegraf export and the CSV recording then get
     * every value of the profile whatever the page shown (the owner's choice over a faster read
     * rate of the page shown; a profile too slow to read is split into several).
     */
    val requests = MeasurementRequests { visible ->
        shown = visible
        applyRequests()
    }

    @Volatile private var shown: List<Measurement>? = null

    @Synchronized
    private fun applyRequests() {
        // nothing asked yet (no screen has started reading): keep it that way
        val visible = shown ?: return
        proxy.setMeasurements(ReadScope.select(ProfileMeasurements.current, visible))
    }

    private val _lastRecording = MutableStateFlow<Uri?>(null)

    /** Content Uri of the last finished CSV file (for [CsvFiles.shareIntent] / [CsvFiles.viewIntent]). */
    val lastRecording: StateFlow<Uri?> = _lastRecording.asStateFlow()

    private val csvRecorder = CsvSessionRecorder(
        source = proxy,
        // what is read now: the whole profile (ReadScope), pinned while recording, so the
        // recording has every value of the profile whatever the page shown
        columns = { ReadScope.select(ProfileMeasurements.current, proxy.requested) },
        output = { name -> RecordingStorage.create(app, name) { uri -> _lastRecording.value = uri } },
        scope = scope,
        pin = proxy::setPinned,
        fileNamer = { t ->
            CsvSessionRecorder.fileName(
                t, prefix = AppSettings.get(app).state.value.recording.filePrefix,
                profile = io.github.jonathangtd.bimmerdata.profiles.ProfileStore.get(app).load().active?.name,
            )
        },
        minRowIntervalMs = { AppSettings.get(app).state.value.recording.rowIntervalMs },
    )

    /** CSV logger of the live values, files in the folder of Settings › Recording ([RecordingStorage]). */
    val recorder: SessionRecorder get() = csvRecorder

    private val _connection = MutableStateFlow<LiveConnection>(LiveConnection.Disconnected)
    val connection: StateFlow<LiveConnection> = _connection.asStateFlow()

    val isConnected: Boolean get() = _connection.value is LiveConnection.Connected

    /** The simulated car keeps its state (cleared faults stay cleared) for the app's life. */
    private val simulator by lazy { VehicleSimulator.e90(EcuSimulator(liveValues = true)) }

    // ---- written under mutex; read without it by disconnect() to let the cable go at once ----
    @Volatile private var engine: AcquisitionEngine? = null

    /**
     * Bumped by every [connect], [disconnect] and connection made by [ensureEngine]: a connection
     * started before a newer one or before a disconnect no longer changes [connection].
     */
    private val generation = AtomicLong()

    /** Bumped by [disconnect] only: an operation waiting for a connection gives up instead of reconnecting. */
    private val disconnects = AtomicLong()

    /** Orders the writes of [connection] by [connectNow] against [disconnect]. */
    private val stateLock = Any()

    /**
     * Every measurement read now, with its label and unit: the whole active profile, not only the
     * page shown ([requests]), so a value read off screen is still named.
     */
    fun measurementsRead(): List<Measurement> = ComputedValues.withInputs(proxy.reading)

    /** Read loop statistics of the current connection (null when not connected). */
    fun readStats(): ReadStats? = engine?.takeIf { it.isRunning }?.readStats()

    init {
        // a changed profile is read whole at once
        scope.launch { ProfileMeasurements.flow.collect { applyRequests() } }
        // one line every 30 s while reading, to find out on the car why cycles are slow
        // (adb logcat -s BimmerData.Read)
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(30_000)
                readStats()?.takeIf { it.cycles > 0 }?.let { Log.i("BimmerData.Read", it.summary()) }
            }
        }
        // the same statistics as points of the pseudo ECU "bimmerdata" every 5 s (Telegraf export,
        // next to the ECU values): timeouts, slow-downs, read interval...
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(ReadStatsPoints.INTERVAL_MS)
                readStats()?.takeIf { it.cycles > 0 }?.let { proxy.putReadings(ReadStatsPoints.samples(it, System.currentTimeMillis())) }
            }
        }
    }
    @Volatile private var connectJob: Job? = null

    /**
     * Connects in [mode] (USB: asks for the USB permission if needed) and starts reading. The
     * connection stays [LiveConnection.Connecting] until the cable or adapter actually answers;
     * after [FirstConnectAttempts] failed tries it ends [LiveConnection.Failed], or quietly
     * [LiveConnection.Disconnected] when [automatic] (connect at app start: the adapter is
     * simply not there).
     */
    fun connect(mode: LiveMode, automatic: Boolean = false) {
        connectJob?.cancel()
        setReadingPaused(false) // a new connection reads
        val gen = generation.incrementAndGet()
        connectJob = scope.launch { connectNow(mode, automatic, gen) }
    }

    /**
     * Stops reading and recording and releases the cable. [connection] is
     * [LiveConnection.Disconnected] as soon as this returns, even while a Bluetooth connect or a
     * long job is still running: they are interrupted ([AcquisitionEngine.abort]), and nothing
     * connects again until the user (or an explicit operation started afterwards) asks for it.
     */
    fun disconnect() {
        val gen = synchronized(stateLock) {
            disconnects.incrementAndGet()
            val g = generation.incrementAndGet()
            _connection.value = LiveConnection.Disconnected
            g
        }
        connectJob?.cancel()
        setReadingPaused(false)
        engine?.abort()
        scope.launch {
            mutex.withLock {
                // a connect made meanwhile shut this engine down itself and owns the state
                if (generation.get() == gen) shutdownEngine()
            }
        }
    }

    /** Sets [connection] for the connection [gen] only; false when a newer connect or a disconnect came meanwhile. */
    private fun publish(gen: Long, state: LiveConnection): Boolean = synchronized(stateLock) {
        if (generation.get() != gen) return false
        _connection.value = state
        true
    }

    private val _paused = MutableStateFlow(false)

    /**
     * Reading stopped by the user while the cable or adapter stays connected: nothing is sent to
     * the car except one-off operations (faults, Tool32, API jobs). Kept across the automatic
     * reconnections, cleared by [connect] and [disconnect].
     */
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    /** Stops ([paused] = true) or restarts the reading without disconnecting. */
    fun setReadingPaused(paused: Boolean) {
        _paused.value = paused
        engine?.setPaused(paused)
    }

    /**
     * A driver event at [timeMs] ([io.github.jonathangtd.bimmerdata.events.EventRuntime]): a reading
     * of `bimmerdata/event` (Telegraf export, labelled [label]) and a marker row in the running
     * CSV recording.
     */
    fun putEvent(timeMs: Long, label: String, csvMarker: String) {
        proxy.putReadings(listOf(io.github.jonathangtd.bimmerdata.live.EventPoints.sample(timeMs, label)))
        if (csvRecorder.state.value.recording) csvRecorder.mark(csvMarker)
    }

    /** Starts or stops the CSV recording (used by the notification action). */
    fun toggleRecording() {
        if (csvRecorder.state.value.recording) csvRecorder.stop() else csvRecorder.start()
    }

    /**
     * Runs a one-off operation on the shared cable between two read cycles (see
     * [AcquisitionEngine.exclusive]). Connects first when needed, in the last mode the user
     * chose ([Settings.lastMode]); fails when no mode was ever chosen.
     *
     * @throws CableUnavailableException with a readable reason when no connection can be made.
     */
    override suspend fun <T> exclusive(reason: String, block: (CableAccess) -> T): T = ensureEngine().exclusive(reason, block)

    /**
     * Jobs of the vehicle scan and fault memory on the shared cable. [connectIfNeeded] false: the
     * jobs only run on the current connection and never start one (checks made by the app on its
     * own, which must not reconnect behind a disconnect).
     */
    fun jobRunner(label: String = "Faults", connectIfNeeded: Boolean = true): JobRunner =
        SharedJobRunner(if (connectIfNeeded) this else connectedOnly, label)

    private val connectedOnly = object : CableExecutor {
        override suspend fun <T> exclusive(reason: String, block: (CableAccess) -> T): T =
            (currentEngine() ?: throw CableUnavailableException(DisconnectedMessage)).exclusive(reason, block)
    }

    /**
     * The running engine, connecting first if needed. An operation that was waiting for a
     * connection when the user disconnected fails instead of connecting again.
     */
    private suspend fun ensureEngine(): AcquisitionEngine {
        val before = disconnects.get()
        connectJob?.join() // a connection in progress
        currentEngine()?.let { return it }
        if (disconnects.get() != before) throw CableUnavailableException(DisconnectedMessage)
        val mode = settings.state.value.lastMode ?: throw CableUnavailableException(NoModeMessage)
        val gen = generation.incrementAndGet()
        val job = scope.launch { connectNow(mode, gen = gen) }
        connectJob = job
        job.join()
        currentEngine()?.let { return it }
        if (disconnects.get() != before) throw CableUnavailableException(DisconnectedMessage)
        throw CableUnavailableException((_connection.value as? LiveConnection.Failed)?.message ?: "Not connected")
    }

    private fun currentEngine(): AcquisitionEngine? =
        if (_connection.value is LiveConnection.Connected) engine?.takeIf { it.isRunning } else null

    private suspend fun connectNow(mode: LiveMode, automatic: Boolean = false, gen: Long) {
        mutex.withLock {
            if (generation.get() != gen) return // a newer connect or a disconnect came first
            shutdownEngine()
            if (!publish(gen, LiveConnection.Connecting(mode))) return
            settings.update { it.copy(lastMode = mode) }
            val (iface, name) = when (mode) {
                LiveMode.Simulation -> EdInterfaceObd(simulator.kLine(realisticTiming = true)) to SimulationLabel
                LiveMode.Usb -> {
                    val usbManager = UsbCable.usbManager(app)
                    val device = UsbCable.findCable(usbManager) ?: run {
                        publish(gen, LiveConnection.Failed(mode, NoCableMessage))
                        return
                    }
                    if (!UsbCable.requestPermission(app, usbManager, device)) {
                        publish(gen, LiveConnection.Failed(mode, UsbDeniedMessage))
                        return
                    }
                    val port = UsbFtdiSerialPort(usbManager, device)
                    EdInterfaceObd(port) to port.name
                }
                LiveMode.Bluetooth -> {
                    val bt = settings.state.value.bluetooth
                    val problem = when {
                        bt.address == null -> NoAdapterMessage
                        !BluetoothAccess.hasConnectPermission(app) -> BtPermissionMessage
                        !BluetoothAccess.isEnabled(app) -> BtOffMessage
                        else -> null
                    }
                    if (problem != null) {
                        publish(gen, LiveConnection.Failed(mode, problem))
                        return
                    }
                    // RFCOMM connect + adapter detection run in the engine's connect step (with retries)
                    val port = DeepObdPort(BluetoothSppPort(app, bt.address!!, bt.label!!))
                    EdInterfaceObd(port) to bt.label!!
                }
            }
            val e = AcquisitionEngine(iface, edCatalog, AcquisitionEngine.Config(firstConnectAttempts = FirstConnectAttempts))
            e.setPaused(_paused.value)
            engine = e
            if (generation.get() != gen) { // disconnect() did not see this engine: let it go here
                shutdownEngine()
                return
            }
            proxy.attach(e)
            e.start()
            // "Connected" only once the cable / adapter answered: an adapter that is not there is
            // not a connection that is "reconnecting"
            if (e.link.first { it != AcquisitionEngine.LinkState.Pending } == AcquisitionEngine.LinkState.Unreachable) {
                val why = e.status.value.message
                shutdownEngine()
                publish(gen, if (automatic) LiveConnection.Disconnected else LiveConnection.Failed(mode, why ?: unreachableMessage(name)))
                return
            }
            if (!publish(gen, LiveConnection.Connected(mode, name))) {
                shutdownEngine() // disconnected while the adapter was answering
                return
            }
            startService() // every mode: the app says it keeps working in the background
        }
    }

    /**
     * Reads the Deep OBD adapter again (voltage, CAN mode) between two read cycles; null when not
     * connected over Bluetooth or when the adapter is not identified yet.
     */
    suspend fun readAdapter(): AdapterInfo? {
        if ((_connection.value as? LiveConnection.Connected)?.mode != LiveMode.Bluetooth) return null
        val info = exclusive("Bluetooth adapter") { a ->
            a.deepObdPort()?.let { p ->
                p.readVoltage()
                p.readCanMode()
                p.info
            }
        }
        _adapterInfo.value = info
        return info
    }

    /** Stores [mode] in the adapter (after the user's confirmation) and returns the new adapter state. */
    suspend fun writeCanMode(mode: CanMode): AdapterInfo? {
        if ((_connection.value as? LiveConnection.Connected)?.mode != LiveMode.Bluetooth) throw CableUnavailableException(NotBluetoothMessage)
        val info = exclusive("Bluetooth adapter: CAN mode") { a ->
            val p = a.deepObdPort() ?: throw CableUnavailableException(NotBluetoothMessage)
            p.writeCanMode(mode)
            p.info
        }
        _adapterInfo.value = info
        return info
    }

    private val _adapterInfo = MutableStateFlow<AdapterInfo?>(null)

    /** Last adapter state read with [readAdapter] / [writeCanMode]; null when not on Bluetooth. */
    val adapterInfo: StateFlow<AdapterInfo?> = _adapterInfo.asStateFlow()

    private fun CableAccess.deepObdPort(): DeepObdPort? = ((iface as? EdInterfaceObd)?.port as? DeepObdPort)?.takeIf { it.isOpen }

    private suspend fun shutdownEngine() {
        _adapterInfo.value = null
        val e = engine ?: return
        engine = null
        if (csvRecorder.state.value.recording) csvRecorder.stop()
        proxy.detach()
        e.stopAndJoin()
        e.close()
    }

    private fun startService() {
        // alert tones of the cards, also when the connection was started by Android Auto or the API
        io.github.jonathangtd.bimmerdata.alerts.AlertMonitor.start(app)
        try {
            ContextCompat.startForegroundService(app, Intent(app, AcquisitionService::class.java))
        } catch (ex: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException: acquisition keeps running in-process
            Log.w(Tag, "Cannot start the acquisition service", ex)
        }
    }

    companion object {
        private const val Tag = "LiveRepository"
        const val SimulationLabel = "Simulation"
        /** Tries before a connection that never answered is given up (Bluetooth: about 10 s each). */
        const val FirstConnectAttempts = 3
        fun unreachableMessage(name: String) = "$name does not answer"
        const val NoCableMessage = "No FTDI cable found (VID 0403). Plug the K+DCAN cable via USB-C OTG."
        const val UsbDeniedMessage = "USB permission denied"
        const val NoAdapterMessage = "No Bluetooth adapter chosen: pick it in Settings › Connection"
        const val BtPermissionMessage = "Bluetooth permission not granted"
        const val BtOffMessage = "Bluetooth is off"
        const val NotBluetoothMessage = "Not connected over Bluetooth"
        const val DisconnectedMessage = "Disconnected"
        const val NoModeMessage = "Not connected: tap Connect and choose the cable, Bluetooth or the simulation"

        // holds only the application context
        @SuppressLint("StaticFieldLeak")
        @Volatile private var instance: LiveRepository? = null

        fun get(context: Context): LiveRepository =
            instance ?: synchronized(this) { instance ?: LiveRepository(context).also { instance = it } }
    }
}

/** Input of the phone's own sensors (GPS) into the live samples. */
interface PhoneSensorInput {
    /** Sensor measurements that are live right now: recorded in the CSV even when no card shows them. */
    fun setSensorMeasurements(measurements: List<Measurement>)

    fun putSensorSamples(fresh: Map<String, Sample>)
}

/**
 * Stable [LiveDataSource] in front of the engine of the current connection: keeps the requested
 * measurements across reconnects and the last samples while disconnected. Phone sensor
 * measurements ([PhoneSensors]) never reach the engine: their samples come through
 * [PhoneSensorInput].
 */
internal class LiveDataProxy(private val scope: CoroutineScope) : LiveDataSource, PhoneSensorInput {
    private val _samples = MutableStateFlow<Map<String, Sample>>(emptyMap())
    override val samples: StateFlow<Map<String, Sample>> = _samples.asStateFlow()

    private val _status = MutableStateFlow(AcquisitionStatus())
    override val status: StateFlow<AcquisitionStatus> = _status.asStateFlow()

    /** Every reading of the engine and of the phone sensors, in order (for the Telegraf export). */
    private val _readings = MutableSharedFlow<List<Pair<String, Sample>>>(extraBufferCapacity = 8192, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val readings: SharedFlow<List<Pair<String, Sample>>> = _readings.asSharedFlow()

    private val _pauses = MutableSharedFlow<AcquisitionPause>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val pauses: SharedFlow<AcquisitionPause> = _pauses.asSharedFlow()

    private val _unavailable = MutableStateFlow<Map<String, String>>(emptyMap())
    override val unavailable: StateFlow<Map<String, String>> = _unavailable.asStateFlow()

    @Volatile private var wanted: List<Measurement> = emptyList()
    @Volatile private var sensors: List<Measurement> = emptyList()

    /** What the dashboard / Android Auto asked for, plus the live phone sensors (CSV columns). */
    val requested: List<Measurement> get() = (wanted + sensors).distinctBy { it.id }
    @Volatile private var pinned: List<Measurement>? = null

    /**
     * Everything that may be read now: [requested] (the whole profile, see [ReadScope]) plus what a
     * recording pinned. The readings of values off the page shown carry their label and unit
     * from here (the Telegraf export, the speed of the test guard).
     */
    val reading: List<Measurement> get() = (requested + pinned.orEmpty()).distinctBy { it.id }
    @Volatile private var engine: AcquisitionEngine? = null
    private var collectors: Job? = null

    override fun setMeasurements(measurements: List<Measurement>) {
        wanted = measurements
        engine?.setMeasurements(ecuOnly(measurements))
    }

    fun setPinned(measurements: List<Measurement>?) {
        pinned = measurements
        engine?.setPinnedMeasurements(measurements?.let(::ecuOnly))
    }

    override fun setSensorMeasurements(measurements: List<Measurement>) {
        sensors = measurements
    }

    override fun putSensorSamples(fresh: Map<String, Sample>) {
        if (fresh.isEmpty()) return
        _samples.update { it + fresh }
        _readings.tryEmit(fresh.entries.map { it.key to it.value })
        compute(fresh)
    }

    /** Computed values wanted now (their inputs are read in their place, see [ComputedValues]). */
    private fun computed(): List<Measurement> = reading.filter(ComputedValues::isComputed)

    /** Samples of the computed values with an input among [fresh] (both into [samples] and [readings]). */
    private fun compute(fresh: Map<String, Sample>) {
        val derived = ComputedValues.update(computed(), fresh, _samples.value)
        if (derived.isEmpty()) return
        _samples.update { it + derived }
        _readings.tryEmit(derived.entries.map { it.key to it.value })
    }

    /** Readings that are not values of the car or of the phone (read statistics): export only. */
    fun putReadings(values: List<Pair<String, Sample>>) {
        if (values.isNotEmpty()) _readings.tryEmit(values)
    }

    /** What the engine reads: computed values replaced by their inputs, phone sensors left out. */
    private fun ecuOnly(list: List<Measurement>) = ComputedValues.expand(list).filterNot(PhoneSensors::isSensor)

    fun attach(e: AcquisitionEngine) {
        collectors?.cancel()
        engine = e
        e.setMeasurements(ecuOnly(wanted))
        e.setPinnedMeasurements(pinned?.let(::ecuOnly))
        collectors = scope.launch {
            launch {
                e.samples.collect { fresh ->
                    if (fresh.isNotEmpty()) {
                        _samples.update { it + fresh }
                        compute(fresh)
                    }
                }
            }
            launch { e.readings.collect { _readings.tryEmit(it) } }
            launch { e.status.collect { _status.value = it } }
            launch { e.pauses.collect { _pauses.emit(it) } }
            launch { e.unavailable.collect { _unavailable.value = it + ComputedValues.unavailable(computed(), it) } }
        }
    }

    fun detach() {
        collectors?.cancel()
        collectors = null
        engine = null
        _unavailable.value = emptyMap()
        _status.value = AcquisitionStatus(AcquisitionState.Stopped)
    }
}
