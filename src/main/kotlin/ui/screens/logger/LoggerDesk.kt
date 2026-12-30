package ui.screens.logger

import data.logger.ConnectionType
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerMode
import data.logger.UdsLoggingMethod
import data.logger.uds.CanAdapterType
import data.parser.a2l.EcuEntry
import data.parser.ecu.EcuFile
import data.project.Car
import data.project.revLabel
import data.sniffer.SignatureDatabase
import data.sniffer.SniffResult
import data.sniffer.SnifferState
import domain.port.A2lToolsGateway
import domain.port.AppProjectRepository
import domain.port.CarLogLibraryRepository
import domain.port.RamSnifferGateway
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

private const val NO_A2L_ADDRESSES = "No addresses MxT can read"

/** The A2L has MEASUREMENTs, and not one address among them could be read. */
private val A2lToolsGateway.A2lEcuBuildResult.hasNoReadableAddress: Boolean
    get() = measurementCount == 0 && measurementsWithoutAddress > 0

/** The pages the Variables tab shows: the table, or one of the two ways of making an `.ecu` file. */
enum class VariablesPage { TABLE, A2L, SNIFFER }

/** What the Logger's fields and place were when it was last on screen. */
data class LoggerForm(
    val loggerMode: LoggerMode,
    val canAdapterType: CanAdapterType,
    val pcanChannel: String,
    val udsLoggingMethod: UdsLoggingMethod,
    val me7loggerPath: String,
    val comPort: String,
    val ecuFile: String,
    val cfgFile: String,
    val cfgLoading: Boolean,
    val parsedEcuFile: EcuFile?,
    val connectionType: ConnectionType,
    val ftdiMode: String,
    val ftdiValue: String,
    val overrideSps: Boolean,
    val samplesPerSecond: String,
    val overrideBaud: Boolean,
    val baudRate: String,
    val syncTimestamp: Boolean,
    val absoluteTimestamps: Boolean,
    val millisecondTimestamps: Boolean,
    val outputLogFile: String,
    val realTimeWrite: Boolean,
    val canBitrate: String,
    val canTxId: String,
    val canRxId: String,
    val selectedVariableNames: Set<String>,
    val selectedStandardDidNames: Set<String>,
    val showFrame: Boolean,
    val selectedTab: Int,
    val variablesPage: VariablesPage,
    val ecuSelectionEdited: Boolean = false,
    val standardSelectionEdited: Boolean = false,
    val udsMethodEdited: Boolean = false,
)

/** An `.ecu` file a sub-page saved, waiting for the Logger to take it. */
data class EcuHandoff(val ecu: File)

/** "Make from an A2L". A null header field has not been typed, so the page shows its default. */
data class A2lMakerState(
    val source: File? = null,
    /** The car's A2L as last read here, so that a car given another one has that one read. */
    val carSource: File? = null,
    val parsing: Boolean = false,
    val entries: List<EcuEntry> = emptyList(),
    val compuMethodCount: Int = 0,
    val measurementCount: Int = 0,
    val filter: String = "",
    val partNumber: String? = null,
    val swNumber: String? = null,
    val engineId: String? = null,
    val saving: Boolean = false,
    val error: String? = null,
)

/** The lowest confidence a sniffed address is kept at. */
enum class SnifferConfidence(val threshold: Double, val label: String, val tag: String) {
    ALL(0.0, "All", "all"),
    OVER_60(0.6, "Over 60 %", "60"),
    OVER_90(0.9, "Over 90 %", "90"),
}

/** "Find addresses in a BIN". A null header field has not been typed, so the page shows its default. */
data class SnifferWorkState(
    val reference: File? = null,
    val referenceBin: File? = null,
    /** The revision chosen to be scanned; null follows the one on the car. */
    val target: Int? = null,
    /** The revision whose BIN the last scan was of. */
    val scanned: Int? = null,
    val database: SignatureDatabase? = null,
    val building: Boolean = false,
    val scanning: Boolean = false,
    /** Null until a scan of [target] with [database] has finished. */
    val results: List<SniffResult>? = null,
    val confidence: SnifferConfidence = SnifferConfidence.OVER_90,
    val filter: String = "",
    val partNumber: String? = null,
    val swNumber: String? = null,
    val engineId: String? = null,
    val saving: Boolean = false,
    val error: String? = null,
) {
    /** The results at or above the chosen confidence: the ones counted and saved. */
    val kept: List<SniffResult> get() = results.orEmpty().filter { it.confidence >= confidence.threshold }
}

/**
 * What each logger was last connected with. A logger stays connected after its car's page is closed, or while
 * another mode is chosen, and records that setup until it is connected again. So this lives as long as the loggers.
 */
class LoggerConnections {
    private val setups = Collections.synchronizedMap(WeakHashMap<LoggerManager, LoggerConfig>())

    fun connected(logger: LoggerManager, config: LoggerConfig) {
        setups[logger] = config.asRead()
    }

    /** False for a logger that was not connected here, which has no setup to compare. */
    fun isStale(logger: LoggerManager, config: LoggerConfig): Boolean =
        setups[logger]?.let { it != config.asRead() } ?: false

    /** The names in one order; with a `.cfg`, ME7Logger.exe reads them from it and not from the selection. */
    private fun LoggerConfig.asRead(): LoggerConfig {
        val namesAreRead = loggerMode != LoggerMode.ME7LOGGER_EXE || cfgFile.isEmpty()
        return copy(selectedVariableNames = if (namesAreRead) selectedVariableNames.sorted() else emptyList())
    }
}

/**
 * What outlives the Logger's page while its car is open: the form and the place the user left, and the work of the
 * two `.ecu` makers. One per car scope; closing the car cancels its jobs.
 *
 * Every parse, build and scan carries a generation: a result that is no longer the newest is dropped.
 */
class LoggerDesk(
    private val session: CarSession,
    private val sniffer: RamSnifferGateway,
    private val a2lTools: A2lToolsGateway,
    private val projects: AppProjectRepository,
    val connections: LoggerConnections,
    private val logLibrary: CarLogLibraryRepository,
) : Closeable {

    private val scope = CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.main)

    /** Written by the view model on every change and read by the next one. */
    @Volatile
    var form: LoggerForm? = null

    private val _handoff = MutableStateFlow<EcuHandoff?>(null)
    val handoff: StateFlow<EcuHandoff?> = _handoff.asStateFlow()

    fun handoffTaken(taken: EcuHandoff) {
        _handoff.compareAndSet(taken, null)
    }

    // ── Make from an A2L ───────────────────────────────────────────────────────────────────

    private val _a2l = MutableStateFlow(A2lMakerState())
    val a2l: StateFlow<A2lMakerState> = _a2l.asStateFlow()
    private var a2lGeneration = 0

    fun editA2l(change: (A2lMakerState) -> A2lMakerState) = _a2l.update(change)

    /** Reads the car's A2L when it is new to this page. A file the user chose stays until the car's changes. */
    fun followCarA2l(file: File) {
        if (file == _a2l.value.carSource) return
        _a2l.update { it.copy(carSource = file) }
        chooseA2l(file)
    }

    fun chooseA2l(file: File) {
        val generation = ++a2lGeneration
        _a2l.update {
            it.copy(source = file, parsing = true, entries = emptyList(), compuMethodCount = 0, measurementCount = 0, error = null)
        }
        scope.launch {
            try {
                val built = withContext(session.dispatchers.io) { a2lTools.parseA2lForEcu(file) }
                if (generation != a2lGeneration) return@launch
                _a2l.update {
                    it.copy(
                        parsing = false,
                        entries = built.entries,
                        compuMethodCount = built.compuMethodCount,
                        measurementCount = built.measurementCount,
                        error = NO_A2L_ADDRESSES.takeIf { built.hasNoReadableAddress },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == a2lGeneration) _a2l.update { it.copy(parsing = false, error = e.message ?: "Could not read ${file.name}") }
            }
        }
    }

    fun saveA2l(ecu: File, partNumber: String, swNumber: String, engineId: String) {
        val current = _a2l.value
        if (current.entries.isEmpty() || current.saving) return
        _a2l.update { it.copy(saving = true, error = null) }
        scope.launch {
            try {
                withContext(session.dispatchers.io) {
                    a2lTools.writeEcuAndDefaultCfgs(current.entries, ecu, partNumber, swNumber, engineId)
                }
                _a2l.update { it.copy(saving = false) }
                _handoff.value = EcuHandoff(ecu)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _a2l.update { it.copy(saving = false, error = "Could not save: ${e.message}") }
            }
        }
    }

    // ── Find addresses in a BIN ────────────────────────────────────────────────────────────

    private val _sniffer = MutableStateFlow(SnifferWorkState())
    val snifferWork: StateFlow<SnifferWorkState> = _sniffer.asStateFlow()

    /** The engine's own progress, for the line shown while signatures build or a BIN is scanned. */
    val snifferProgress: StateFlow<SnifferState> get() = sniffer.state

    private var buildGeneration = 0
    private var scanGeneration = 0

    fun editSniffer(change: (SnifferWorkState) -> SnifferWorkState) = _sniffer.update(change)

    fun chooseReference(file: File) {
        _sniffer.update { it.copy(reference = file) }
        build()
    }

    fun chooseReferenceBin(file: File) {
        _sniffer.update { it.copy(referenceBin = file) }
        build()
    }

    fun chooseTarget(revision: Int) {
        _sniffer.update { it.copy(target = revision) }
        scan()
    }

    /** Scans again when another revision has become the target since the last scan. */
    fun followCar() {
        val current = _sniffer.value
        if (current.database == null) return
        val number = current.target ?: car()?.logTargetNumber() ?: return
        if (number != current.scanned) scan()
    }

    private fun Car.logTargetNumber(): Int? =
        CarLogLibraryRepository.logTarget(this, logLibrary.listCarCached(this))?.number

    /** The open car as it is now, or as it was when this scope opened. */
    private fun car(): Car? {
        val opened = session.context.car ?: return null
        return projects.openCar.value?.takeIf { it.id == opened.id } ?: opened
    }

    /** Signatures of the reference and its BIN, once both are chosen; what an earlier pair built is dropped. */
    private fun build() {
        val generation = ++buildGeneration
        scanGeneration++
        _sniffer.update { it.copy(database = null, results = null, scanned = null, building = false, scanning = false, error = null) }
        val reference = _sniffer.value.reference ?: return
        val bin = _sniffer.value.referenceBin ?: return
        val extension = reference.extension.lowercase(Locale.ROOT)
        val builder: suspend () -> SignatureDatabase = when (extension) {
            "dam" -> { { sniffer.buildFromDamos(reference, bin, session.context.family) } }
            "ecu" -> { { sniffer.buildFromEcu(reference, bin, session.context.family) } }
            "a2l" -> { { sniffer.buildFromA2l(reference, bin, session.context.family) } }
            else -> {
                _sniffer.update { it.copy(error = "Unsupported reference format: .$extension") }
                return
            }
        }
        _sniffer.update { it.copy(building = true) }
        scope.launch {
            try {
                val unreadable = extension == "a2l" &&
                    withContext(session.dispatchers.io) { a2lTools.parseA2lForEcu(reference) }.hasNoReadableAddress
                if (generation != buildGeneration) return@launch
                if (unreadable) {
                    _sniffer.update { it.copy(building = false, error = NO_A2L_ADDRESSES) }
                    return@launch
                }
                val database = builder()
                if (generation != buildGeneration) return@launch
                _sniffer.update { it.copy(database = database, building = false) }
                scan()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == buildGeneration) _sniffer.update { it.copy(building = false, error = "Build failed: ${e.message}") }
            }
        }
    }

    /** Scans the target revision's BIN (the one logs go to unless another is chosen) once signatures exist. */
    private fun scan() {
        val generation = ++scanGeneration
        _sniffer.update { it.copy(results = null, scanning = false, error = if (it.database == null) it.error else null) }
        val database = _sniffer.value.database ?: return
        val car = car() ?: return
        val number = _sniffer.value.target ?: car.logTargetNumber() ?: return
        val bin = runCatching { projects.revisionBin(car.id, number) }.getOrNull()
        if (bin == null || !bin.isFile) {
            _sniffer.update { it.copy(scanned = number, error = "The BIN of ${revLabel(number)} is missing") }
            return
        }
        _sniffer.update { it.copy(scanned = number, scanning = true) }
        scope.launch {
            try {
                val results = sniffer.sniff(bin, database)
                if (generation == scanGeneration) _sniffer.update { it.copy(results = results, scanning = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == scanGeneration) _sniffer.update { it.copy(scanning = false, error = "Scan failed: ${e.message}") }
            }
        }
    }

    fun saveSniffed(ecu: File, partNumber: String, swNumber: String, engineId: String) {
        val current = _sniffer.value
        val database = current.database ?: return
        val kept = current.kept
        if (kept.isEmpty() || current.saving) return
        _sniffer.update { it.copy(saving = true, error = null) }
        scope.launch {
            try {
                withContext(session.dispatchers.io) {
                    sniffer.exportToEcuAndCfg(kept, database, ecu, partNumber, swNumber, engineId)
                }
                _sniffer.update { it.copy(saving = false) }
                _handoff.value = EcuHandoff(ecu)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sniffer.update { it.copy(saving = false, error = "Export failed: ${e.message}") }
            }
        }
    }

    override fun close() {
        scope.cancel()
    }
}
