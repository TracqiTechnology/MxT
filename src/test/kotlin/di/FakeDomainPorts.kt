package di

import data.contract.LogHeaderConfig
import data.logs.LogDateRange
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logger.uds.CanAdapterType
import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.UdsDidScanProgress
import data.logger.uds.UdsDidScanResult
import data.logger.uds.UdsProbeResult
import data.logs.ImportResult
import data.logs.StoredLog
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.model.EcuPlatform
import data.parser.afrlog.AfrLogParser
import data.parser.ecu.EcuFile
import data.parser.me7log.LogLoadProgress
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.preferences.InMemoryUiPreferencesStore
import data.preferences.UiPreferencesStore
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import data.project.CarHardware
import data.project.CarSetup
import data.project.Customer
import data.project.DefinitionEntry
import data.project.Detection
import data.project.FoundDefinitions
import data.project.MapAssignment
import data.project.Revision
import data.project.UnreadableCar
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.drivetrain.GearRow
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.fueltrim.FuelTrimSettings
import domain.model.intaketemp.IntakeTempRow
import domain.model.kfmiop.Kfmiop
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.model.kfzw.KfzwKnockOverlays
import domain.model.logplotter.LogTable
import domain.model.openloopfueling.align.LogPairKey
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.replay.ReplayReport
import data.adapter.DefaultA2lToolsGateway
import data.adapter.DefaultCalibrationExportGateway
import data.adapter.DefaultRamSnifferGateway
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import domain.port.A2lToolsGateway
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationExportGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository
import domain.model.logplotter.VehicleDynoProfile
import domain.port.CarSettingsRepository
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import domain.port.DispatcherProvider
import domain.port.DualInjectionSettings
import domain.port.FuelTrimLogOutcome
import domain.port.KfmiopSettings
import domain.port.KfvpdksdLogOutcome
import domain.port.LogPlotterRepository
import domain.port.LogSessionRepository
import domain.port.LoggerGateway
import domain.port.OpenLoopFilterSettings
import domain.port.OpenLoopLogsOutcome
import domain.port.OptimizerSettings
import domain.port.ParsedWdkugdnLogs
import domain.port.PlsolModelSettings
import domain.port.PlsolSettings
import domain.port.PrimaryFuelingSettings
import domain.port.ProjectWorkspaceRepository
import domain.port.ProjectWorkspaceState
import domain.port.RamSnifferGateway
import domain.port.RecordingCoordinator
import domain.port.SetupMapSlotDescriptor
import domain.port.SharedAxisWorkspace
import domain.port.SimulationGateway
import domain.port.SimulationRunRequest
import domain.port.WdkugdnLogHeaders
import domain.port.WidebandLogsOutcome
import domain.session.CarSession
import ecu.api.CalibrationStrategy
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import ecu.registry.EcuModules
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.koin.dsl.onClose
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.torquetiming.pedal.PedalViewModel
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueling.FuelingViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.intaketemp.IntakeTempViewModel
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.lambdatarget.LambdaTargetViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.ldrpid.PidGainsViewModel
import ui.screens.logger.LoggerConnections
import ui.screens.logger.LoggerDesk
import ui.screens.logger.LoggerViewModel
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.mlhfm.MlhfmViewModel
import ui.screens.fueling.MlhfmWrites
import ui.screens.maf.MafViewModel
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plsol.PlsolSessionState
import ui.screens.plsol.PlsolViewModel
import ui.screens.simulator.SimulatorViewModel
import ui.screens.vemodel.VeModelViewModel
import ui.screens.vemodel.VeModelWrites
import ui.screens.wdkugdn.WdkugdnViewModel
import java.io.File

/** Deterministic [DispatcherProvider] backed by a single test dispatcher. */
class TestDispatcherProvider(private val dispatcher: CoroutineDispatcher) : DispatcherProvider {
    override val main: CoroutineDispatcher get() = dispatcher
    override val io: CoroutineDispatcher get() = dispatcher
    override val default: CoroutineDispatcher get() = dispatcher
}

/** Pure in-memory [CalibrationRepository] fake (zero disk, zero `BinParser`, zero prefs). */
class FakeCalibrationRepository(
    initialState: CalibrationState = CalibrationState()
) : CalibrationRepository {

    private val _state = MutableStateFlow(initialState)
    /** Allows a test to pause delivery to collectors after a new snapshot becomes visible to readers. */
    var pendingDelivery: CalibrationState? = null
    override val state: StateFlow<CalibrationState> = object : StateFlow<CalibrationState> by _state {
        override val value: CalibrationState get() = pendingDelivery ?: _state.value
    }

    override fun supportsCalibrationStrategies(family: EcuPlatform) =
        EcuModules.forPlatform(family).calibrationStrategies != null
    override suspend fun recommendStrategy(family: EcuPlatform, definitions: CarDefinitions): CalibrationStrategy? = null

    var portInjectionPreview: Boolean? = null

    override suspend fun previewPortInjection(
        family: data.model.EcuPlatform,
        definitions: data.project.CarDefinitions,
        bin: java.io.File,
        strategy: ecu.api.CalibrationStrategy?,
        hasPortInjection: (List<Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>>) -> Boolean,
    ): Boolean? = portInjectionPreview

    val slotMaps = mutableMapOf<CalibrationMapSlot, Pair<TableDefinition, Map3d>>()
    override fun selectedMapAssignments(): Map<String, MapAssignment> = slotMaps.entries.associate { (slot, map) ->
        slot.storageKey to MapAssignment(map.first.tableName, map.first.tableDescription, map.first.zAxis.unit)
    }

    val switchMapSlots = mutableListOf<TableDefinition>()
    val binTables = mutableMapOf<File, List<Pair<TableDefinition, Map3d>>>()
    val revisionBins = mutableMapOf<Pair<String, Int>, File>()
    var beforeReadTablesFromBin: ((File) -> Unit)? = null

    fun updateState(transform: (CalibrationState) -> CalibrationState) {
        _state.update(transform)
    }

    fun assignSlot(slot: CalibrationMapSlot, pair: Pair<TableDefinition, Map3d>?) {
        if (pair == null) slotMaps.remove(slot) else slotMaps[slot] = pair
        _state.update { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
    }

    /** A read of the BIN after a write: the slot's table and the counters change in one publication. */
    fun publishReread(slot: CalibrationMapSlot, pair: Pair<TableDefinition, Map3d>) {
        slotMaps[slot] = pair
        _state.update {
            it.copy(tables = listOf(pair), readCommit = it.readCommit + 1, writeCommit = it.writeCommit + 1)
        }
    }

    /** Test seam for a calibration publication between resolving a map and using it. */
    var afterMapLookup: (() -> Unit)? = null

    override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
        slotMaps[slot].also { afterMapLookup?.invoke() }

    override fun findMapByStorageKey(
        storageKey: String,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): Pair<TableDefinition, Map3d>? {
        val resolved = domain.model.calibration.MapSlotResolver.resolve(selectedMapAssignments()[storageKey], tables)
        val assigned = CalibrationMapSlot.fromStorageKey(storageKey)?.let(slotMaps::get)
        val result = if (resolved != null && assigned != null && resolved.first == assigned.first) assigned else resolved
        return result.also { afterMapLookup?.invoke() }
    }

    override fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
        val found = _state.value.tables.firstOrNull {
            it.first.tableName == definition.tableName &&
                it.first.tableDescription == definition.tableDescription
        }
        if (found != null) {
            slotMaps[slot] = found
        }
        _state.update { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
    }

    override fun kfzwSwitchMapCount(): Int = switchMapSlots.size

    override fun kfzwSwitchMaps(): List<Pair<Int, Pair<TableDefinition, Map3d>?>> {
        val tables = _state.value.tables
        return switchMapSlots.mapIndexed { idx, def ->
            val resolved = tables.firstOrNull {
                it.first.tableName == def.tableName &&
                    it.first.tableDescription == def.tableDescription &&
                    it.first.zAxis.unit == def.zAxis.unit
            }
            idx to resolved
        }
    }

    override fun addKfzwSwitchMap(definition: TableDefinition) {
        switchMapSlots += definition
        _state.update { it.copy(switchMapsVersion = it.switchMapsVersion + 1) }
    }

    override fun removeKfzwSwitchMap(index: Int) {
        if (index in switchMapSlots.indices) {
            switchMapSlots.removeAt(index)
            _state.update { it.copy(switchMapsVersion = it.switchMapsVersion + 1) }
        }
    }

    override fun replaceAllKfzwSwitchMaps(definitions: List<TableDefinition>) {
        switchMapSlots.clear()
        switchMapSlots.addAll(definitions)
        _state.update { it.copy(switchMapsVersion = it.switchMapsVersion + 1) }
    }

    override fun readTablesFromBin(
        binFile: File,
        definitions: List<TableDefinition>
    ): Result<List<Pair<TableDefinition, Map3d>>> = runCatching {
        beforeReadTablesFromBin?.invoke(binFile)
        val available = binTables[binFile] ?: error("No fake BIN tables registered for ${binFile.name}")
        definitions.map { def ->
            available.firstOrNull { it.first.tableName == def.tableName }
                ?: (def to Map3d())
        }
    }

    override fun findRevisionBin(carId: String, revisionNumber: Int): File? =
        revisionBins[carId to revisionNumber]
}

/** Pure in-memory [BinWriteGateway] fake recording every write & supporting failure injection. */
class FakeBinWriteGateway(
    initialWriteTarget: WriteTarget = WriteTarget.Refused("No draft open")
) : BinWriteGateway {

    private val _writeTargetFlow = MutableStateFlow(initialWriteTarget)
    override val writeTargetFlow: StateFlow<WriteTarget> = _writeTargetFlow.asStateFlow()

    var writeTarget: WriteTarget
        get() = _writeTargetFlow.value
        set(value) { _writeTargetFlow.value = value }

    private val _commitCount = MutableStateFlow(0L)
    override val commitCount: StateFlow<Long> = _commitCount.asStateFlow()

    private val _lastChecksumStatus = MutableStateFlow<BinWriter.ChecksumWriteStatus?>(null)
    override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> = _lastChecksumStatus.asStateFlow()

    val writtenSingles = mutableListOf<Pair<TableDefinition, Map3d>>()
    val writtenBatches = mutableListOf<Pair<File?, List<Pair<TableDefinition, Map3d>>>>()

    var nextSingleOutcome: BinWriteOutcome? = null
    var nextBatchOutcome: BinWriteOutcome.Error? = null
    var beforeWriteBatchToDraft: (() -> Unit)? = null
    var afterSingleWrite: (() -> Unit)? = null
    var failBatchWith: Exception? = null
    val failingTableNames = mutableSetOf<String>()
    var changedCellOverride: Int? = null
    var encodableRangeResolver: (AxisDefinition) -> ClosedFloatingPointRange<Double>? = { axis ->
        when (axis.unit) {
            "%" -> 0.0..99.99847412109375
            "Nm" -> 0.0..2550.0
            else -> 0.0..65535.0
        }
    }
    var decodeRawResolver: (AxisDefinition, Long) -> Double = { axis, raw ->
        BinWriter.decodeRaw(axis, raw)
    }
    var storedValueResolver: (AxisDefinition, Double) -> Double = { _, value -> value }

    override fun resolveWriteTarget(): WriteTarget = writeTarget

    override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome {
        nextSingleOutcome?.let { return it }
        if (writeTarget is WriteTarget.Refused) return BinWriteOutcome.Error((writeTarget as WriteTarget.Refused).reason)
        writtenSingles += definition to values
        _commitCount.update { it + 1 }
        afterSingleWrite?.invoke()
        return BinWriteOutcome.Success
    }

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome {
        if (writeTarget is WriteTarget.Refused) return BinWriteOutcome.Error((writeTarget as WriteTarget.Refused).reason)
        beforeWriteBatchToDraft?.invoke()
        nextBatchOutcome?.let { return it }
        failBatchWith?.let { return BinWriteOutcome.Error(it.message ?: it.javaClass.simpleName) }
        val bad = writes.firstOrNull { it.first.tableName in failingTableNames }
        if (bad != null) return BinWriteOutcome.Error("Out of range on ${bad.first.tableName}")
        writtenBatches += null to writes
        _commitCount.update { it + 1 }
        return BinWriteOutcome.Success
    }

    override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        failBatchWith?.let { throw it }
        val bad = writes.firstOrNull { it.first.tableName in failingTableNames }
        if (bad != null) throw IllegalArgumentException("Out of range on ${bad.first.tableName}")
        writtenBatches += file to writes
        _commitCount.update { it + 1 }
    }

    override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        failBatchWith?.let { throw it }
        val bad = writes.firstOrNull { it.first.tableName in failingTableNames }
        if (bad != null) throw IllegalArgumentException("Out of range on ${bad.first.tableName}")
    }

    override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> =
        Result.success(changedCellOverride ?: values.zAxis.sumOf { it.size })

    override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? =
        encodableRangeResolver(axis)

    override fun decodeRaw(axis: AxisDefinition, raw: Long): Double =
        decodeRawResolver(axis, raw)

    override fun storedValue(axis: AxisDefinition, value: Double): Double =
        storedValueResolver(axis, value)

    override fun fixMe7ChecksumFile(inputFile: File, outputFile: File): domain.model.me7.Me7Checksum.Me7ChecksumFixResult =
        domain.model.me7.Me7Checksum.fixFile(inputFile, outputFile).also { _commitCount.update { c -> c + 1 } }

    override fun fixMed17ChecksumFile(
        inputFile: File,
        outputFile: File,
        referenceFile: File?,
    ): domain.model.med17.Med17Checksum.Med17ChecksumFixResult =
        data.writer.BinWriter.fixMed17ChecksumFile(inputFile, outputFile, referenceFile).also {
            _commitCount.update { c -> c + 1 }
        }
}

/** Pure in-memory [CarSettingsRepository] fake (zero `java.util.prefs`). */
class FakeCarSettingsRepository(
    initialClosedLoop: ClosedLoopFilterSettings = ClosedLoopFilterSettings(),
    initialOpenLoop: OpenLoopFilterSettings = OpenLoopFilterSettings(),
    initialFuelTrim: FuelTrimSettings = FuelTrimSettings(),
    initialKfmiop: KfmiopSettings = KfmiopSettings(),
    initialPlsol: PlsolModelSettings = PlsolModelSettings(),
    initialPlsolFull: PlsolSettings = PlsolSettings(kfurl = initialPlsol.kfurl, pbrints = initialPlsol.pbrints),
    initialPrimaryFueling: PrimaryFuelingSettings = PrimaryFuelingSettings(),
    initialDualInjection: DualInjectionSettings = DualInjectionSettings(),
    initialOptimizer: OptimizerSettings = OptimizerSettings(),
    initialHack5120: Boolean = false,
    initialWdkugdnHeaders: WdkugdnLogHeaders = WdkugdnLogHeaders(),
    initialFeedForward: Boolean = false,
    initialHardware: CarHardware = CarHardware(),
) : CarSettingsRepository {

    private val _dynoProfile = MutableStateFlow<VehicleDynoProfile?>(null)
    override val dynoProfile: StateFlow<VehicleDynoProfile?> = _dynoProfile.asStateFlow()
    override fun saveDynoProfile(profile: VehicleDynoProfile) {
        _dynoProfile.value = profile
    }

    private val _hardware = MutableStateFlow(initialHardware)
    override val hardware: StateFlow<CarHardware> = _hardware.asStateFlow()
    /** Set to make saving the parts on the car fail, as a car.json that cannot be written does. */
    var hardwareSaveFailure: Throwable? = null
    override fun updateHardware(change: (CarHardware) -> CarHardware) {
        hardwareSaveFailure?.let { throw it }
        val next = change(_hardware.value).validated()
        _hardware.value = next
        next.injectorCcMin?.let { size ->
            _primaryFuelingSettings.value = _primaryFuelingSettings.value.copy(fuelInjectorSize = size)
            _openLoopSettings.value = _openLoopSettings.value.copy(fuelInjectorSize = size)
        }
        next.portCcMinAt3Bar?.let { _dualInjectionSettings.value = _dualInjectionSettings.value.copy(portInjectorFlowRateCcMin = it) }
        next.directCcMinAt100Bar?.let { _dualInjectionSettings.value = _dualInjectionSettings.value.copy(directInjectorFlowRateCcMin = it) }
    }

    private val _mlhfmHousingByCurve = MutableStateFlow<Map<String, Double>>(emptyMap())
    override val mlhfmHousingByCurve: StateFlow<Map<String, Double>> = _mlhfmHousingByCurve.asStateFlow()
    /** Set to make saving which housing a curve was made for fail. */
    var housingRecordFailure: Throwable? = null
    override fun recordMlhfmHousing(curveKey: String, diameterMm: Double) {
        housingRecordFailure?.let { throw it }
        _mlhfmHousingByCurve.value += curveKey to diameterMm
    }

    private val _feedForward = MutableStateFlow(initialFeedForward)
    override val feedForward: StateFlow<Boolean> = _feedForward.asStateFlow()
    override fun setFeedForward(enabled: Boolean) { _feedForward.value = enabled }

    private val _profileVersion = MutableStateFlow(0)
    override val profileVersion: StateFlow<Int> = _profileVersion.asStateFlow()

    /** Throttle Handoff's window of the open file, as written; null when none was. */
    var handoffWindowSeconds: Double? = null
    override fun loadHandoffWindowSeconds(): Double? = handoffWindowSeconds
    override fun keepsHandoffWindow(): Boolean = true
    override fun saveHandoffWindowSeconds(seconds: Double) { handoffWindowSeconds = seconds }

    private val _hack5120 = MutableStateFlow(initialHack5120)
    override val hack5120: StateFlow<Boolean> = _hack5120.asStateFlow()

    private val _wdkugdnLogHeaders = MutableStateFlow(initialWdkugdnHeaders)
    override val wdkugdnLogHeaders: StateFlow<WdkugdnLogHeaders> = _wdkugdnLogHeaders.asStateFlow()

    private val _closedLoopSettings = MutableStateFlow(initialClosedLoop)
    override val closedLoopSettings: StateFlow<ClosedLoopFilterSettings> = _closedLoopSettings.asStateFlow()

    private val _openLoopSettings = MutableStateFlow(initialOpenLoop)
    override val openLoopSettings: StateFlow<OpenLoopFilterSettings> = _openLoopSettings.asStateFlow()

    private val _fuelTrimSettings = MutableStateFlow(initialFuelTrim)
    override val fuelTrimSettings: StateFlow<FuelTrimSettings> = _fuelTrimSettings.asStateFlow()

    private val _kfmiopSettings = MutableStateFlow(initialKfmiop)
    override val kfmiopSettings: StateFlow<KfmiopSettings> = _kfmiopSettings.asStateFlow()

    private val _plsolModelSettings = MutableStateFlow(initialPlsol)
    override val plsolModelSettings: StateFlow<PlsolModelSettings> = _plsolModelSettings.asStateFlow()

    private val _plsolSettings = MutableStateFlow(initialPlsolFull)
    override val plsolSettings: StateFlow<PlsolSettings> = _plsolSettings.asStateFlow()

    private val _primaryFuelingSettings = MutableStateFlow(initialPrimaryFueling)
    override val primaryFuelingSettings: StateFlow<PrimaryFuelingSettings> = _primaryFuelingSettings.asStateFlow()

    private val _dualInjectionSettings = MutableStateFlow(initialDualInjection)
    override val dualInjectionSettings: StateFlow<DualInjectionSettings> = _dualInjectionSettings.asStateFlow()

    private val _optimizerSettings = MutableStateFlow(initialOptimizer)
    override val optimizerSettings: StateFlow<OptimizerSettings> = _optimizerSettings.asStateFlow()

    override fun loadClosedLoopSettings(): ClosedLoopFilterSettings = _closedLoopSettings.value
    override fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings) {
        _closedLoopSettings.value = settings
    }

    override fun loadOpenLoopSettings(): OpenLoopFilterSettings = _openLoopSettings.value
    override fun saveOpenLoopSettings(settings: OpenLoopFilterSettings, hardwareChange: (CarHardware) -> CarHardware) {
        val next = hardwareChange(_hardware.value)
        if (next != _hardware.value) updateHardware { next }
        _openLoopSettings.value = settings
    }

    override fun loadFuelTrimSettings(): FuelTrimSettings = _fuelTrimSettings.value
    override fun saveFuelTrimSettings(settings: FuelTrimSettings) {
        _fuelTrimSettings.value = settings
    }

    override fun loadKfmiopSettings(): KfmiopSettings = _kfmiopSettings.value
    override fun saveKfmiopSettings(settings: KfmiopSettings) {
        _kfmiopSettings.value = settings
    }

    override fun loadPlsolModelSettings(): PlsolModelSettings = _plsolModelSettings.value
    override fun savePlsolModelSettings(settings: PlsolModelSettings) {
        _plsolModelSettings.value = settings
        _plsolSettings.value = _plsolSettings.value.copy(kfurl = settings.kfurl, pbrints = settings.pbrints)
    }

    override fun loadPlsolSettings(): PlsolSettings = _plsolSettings.value
    override fun savePlsolSettings(settings: PlsolSettings) {
        _plsolSettings.value = settings
        _plsolModelSettings.value = PlsolModelSettings(kfurl = settings.kfurl, pbrints = settings.pbrints)
    }

    override fun loadPrimaryFuelingSettings(): PrimaryFuelingSettings = _primaryFuelingSettings.value
    override fun savePrimaryFuelingSettings(settings: PrimaryFuelingSettings) {
        _primaryFuelingSettings.value = settings
    }

    override fun loadDualInjectionSettings(): DualInjectionSettings = _dualInjectionSettings.value
    override fun saveDualInjectionSettings(settings: DualInjectionSettings) {
        _dualInjectionSettings.value = settings
    }

    override fun loadOptimizerSettings(): OptimizerSettings = _optimizerSettings.value
    override fun saveOptimizerSettings(settings: OptimizerSettings) {
        _optimizerSettings.value = settings
    }

    override fun setHack5120(enabled: Boolean) {
        _hack5120.value = enabled
    }

    override fun loadWdkugdnLogHeaders(): WdkugdnLogHeaders = _wdkugdnLogHeaders.value

    fun setWdkugdnLogHeaders(headers: WdkugdnLogHeaders) {
        _wdkugdnLogHeaders.value = headers
    }

    fun bumpProfileVersion() {
        _profileVersion.update { it + 1 }
    }
}

/** Pure in-memory [SharedAxisWorkspace] fake supporting cross-screen sync. */
class FakeSharedAxisWorkspace : SharedAxisWorkspace {
    private val _kfmiopEditedYAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmiopEditedYAxis: Flow<Array<Double>?> = _kfmiopEditedYAxis.asStateFlow()

    private val _kfmiopEditedXAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmiopEditedXAxis: Flow<Array<Double>?> = _kfmiopEditedXAxis.asStateFlow()

    val currentKfmiopYAxis: Array<Double>? get() = _kfmiopEditedYAxis.value
    val currentKfmiopXAxis: Array<Double>? get() = _kfmiopEditedXAxis.value

    override fun setKfmiopEditedYAxis(axis: Array<Double>?) {
        _kfmiopEditedYAxis.value = axis?.copyOf()
    }

    override fun setKfmiopEditedXAxis(axis: Array<Double>?) {
        _kfmiopEditedXAxis.value = axis?.copyOf()
    }

    private var exportedKfldrl: Map3d? = null
    private var exportedKfldimx: Map3d? = null

    override fun exportLdrpidKfldrl(map: Map3d) { exportedKfldrl = Map3d(map) }
    override fun exportLdrpidKfldimx(map: Map3d) { exportedKfldimx = Map3d(map) }
    override fun importLdrpidKfldrl(): Map3d? = exportedKfldrl?.let { Map3d(it) }
    override fun peekLdrpidKfldrl(): Map3d? = exportedKfldrl?.let { Map3d(it) }
    override fun importLdrpidKfldimx(): Map3d? = exportedKfldimx?.let { Map3d(it) }
    override fun peekLdrpidKfldimx(): Map3d? = exportedKfldimx?.let { Map3d(it) }
    override fun clearLdrpidTransfer() { exportedKfldrl = null; exportedKfldimx = null }
}

/** Pure in-memory [LogSessionRepository] fake with optional suspend gate for race/cancellation tests. */
class FakeLogSessionRepository : LogSessionRepository {

    private val _closedLoopLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>>(emptyMap())
    override val closedLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>> = _closedLoopLogs.asStateFlow()

    private val _closedLoopProgress = MutableStateFlow<LogLoadProgress?>(null)
    override val closedLoopProgress: StateFlow<LogLoadProgress?> = _closedLoopProgress.asStateFlow()

    private val _openLoopLogs = MutableStateFlow<List<OpenLoopMe7Log>>(emptyList())
    override val openLoopLogs: StateFlow<List<OpenLoopMe7Log>> = _openLoopLogs.asStateFlow()

    private val _widebandLogs = MutableStateFlow<List<OpenLoopWidebandLog>>(emptyList())
    override val widebandLogs: StateFlow<List<OpenLoopWidebandLog>> = _widebandLogs.asStateFlow()

    private val _kfvpdksdLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>?>(null)
    override val kfvpdksdLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>?> = _kfvpdksdLogs.asStateFlow()

    var nextClosedLoopOutcome: ClosedLoopLogOutcome = ClosedLoopLogOutcome.Empty("No logs")
    var nextOpenLoopOutcome = OpenLoopLogsOutcome(emptyList(), listOf("No ME7 logs"))
    var nextWidebandOutcome = WidebandLogsOutcome(emptyList(), listOf("No AFR logs"))
    var nextFuelTrimOutcome: FuelTrimLogOutcome = FuelTrimLogOutcome.Failed("No logs")
    var fuelTrimLoadError: Exception? = null
    var nextKfmiopEnvelope: Kfmiop.LoggedEnvelopeSummary? = null
    var nextPlsolLogs: EcuLogAdapter.ParsedPlsolLogs = EcuLogAdapter.ParsedPlsolLogs(
        loadValues = emptyList(),
        pressureValues = emptyList(),
        baroValues = emptyList(),
        throttleValues = emptyList()
    )
    var nextKfvpdksdOutcome: KfvpdksdLogOutcome = KfvpdksdLogOutcome.Empty("No KFVPDKSD logs")
    var nextKfzwKnockOverlay: KfzwKnockOverlayResult? = null
    var nextFkkvsResult: FkkvsAnalysisResult? = null
    var nextPfiSplitLogData: Map<Med17LogFileContract.Header, List<Double>> = emptyMap()
    var nextWdkugdnLogs: ParsedWdkugdnLogs = ParsedWdkugdnLogs()
    var nextAlphaNLogs: Map<Me7LogFileContract.Header, List<Double>> = emptyMap()
    var ldrpidFailure: Exception? = null
    var nextLdrpidLogs: EcuLogAdapter.ParsedLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
        me7FormatValues = emptyMap()
    )
    var nextOptimizerLogs: EcuLogAdapter.ParsedOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(
        me7FormatValues = emptyMap()
    )

    var suspendGate: CompletableDeferred<Unit>? = null
    var closedLoopLoadCalls = 0
    var closedLoopClearCalls = 0
    var openLoopLoadCalls = 0
    var openLoopClearCalls = 0
    var afrLoadCalls = 0
    var afrClearCalls = 0
    var fuelTrimLoadCalls = 0
    var envelopeCalls = 0
    var plsolLoadCalls = 0
    var kfvpdksdLoadCalls = 0
    var kfvpdksdClearCalls = 0
    var kfzwKnockCalls = 0
    var fkkvsAnalyzeCalls = 0
    var pfiSplitParseCalls = 0
    var wdkugdnParseCalls = 0
    var alphaNParseCalls = 0
    var ldrpidParseCalls = 0
    /** The car's 5120 hPa flag as the last [parseLdrpidLogs] was given it. */
    var ldrpidCarIs5120: Boolean? = null
    /** The file list passed to the last [parseLdrpidLogs] call. */
    var lastLdrpidFiles: List<File>? = null
    /** Answers per file list, where a test checks which logs were analysed. */
    var ldrpidLogsFor: (suspend (List<File>) -> EcuLogAdapter.ParsedLdrpidLogs)? = null
    var optimizerParseCalls = 0

    override suspend fun loadClosedLoopFiles(
        files: List<File>,
        label: String,
        holder: String
    ): ClosedLoopLogOutcome {
        closedLoopLoadCalls++
        _closedLoopProgress.value = LogLoadProgress(0, files.size)
        try {
            suspendGate?.await()
            val out = nextClosedLoopOutcome
            _closedLoopLogs.value = (out as? ClosedLoopLogOutcome.Loaded)?.data ?: emptyMap()
            return out
        } finally {
            _closedLoopProgress.value = null
        }
    }

    override fun clearClosedLoopLogs() {
        closedLoopClearCalls++
        _closedLoopLogs.value = emptyMap()
        _closedLoopProgress.value = null
    }

    override suspend fun loadOpenLoopFiles(files: List<File>): OpenLoopLogsOutcome {
        openLoopLoadCalls++
        suspendGate?.await()
        val out = nextOpenLoopOutcome
        _openLoopLogs.value = out.logs
        return out
    }

    override fun clearOpenLoopLogs() {
        openLoopClearCalls++
        _openLoopLogs.value = emptyList()
    }

    private val _manualOffsets = MutableStateFlow<Map<LogPairKey, Double>>(emptyMap())
    override val manualOffsets: StateFlow<Map<LogPairKey, Double>> = _manualOffsets.asStateFlow()

    override fun setManualOffset(pair: LogPairKey, offsetSeconds: Double?) {
        _manualOffsets.update { if (offsetSeconds == null) it - pair else it + (pair to offsetSeconds) }
    }

    override suspend fun loadWidebandFiles(files: List<File>): WidebandLogsOutcome {
        afrLoadCalls++
        suspendGate?.await()
        val out = nextWidebandOutcome
        _widebandLogs.value = out.logs
        return out
    }

    override fun clearWidebandLogs() {
        afrClearCalls++
        _widebandLogs.value = emptyList()
    }

    override fun extractEmbeddedAfr(
        me7Log: Map<Me7LogFileContract.Header, List<Double>>,
        stoichAfr: Double
    ): Map<String, List<Double>> = AfrLogParser.parseMe7Log(me7Log, stoichAfr)

    override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome {
        fuelTrimLoadCalls++
        suspendGate?.await()
        fuelTrimLoadError?.let { throw it }
        return nextFuelTrimOutcome
    }

    override suspend fun summarizeKfmiopEnvelope(
        ecuModule: EcuModule,
        files: List<File>,
        normalizedKfmiop: Map3d?
    ): Kfmiop.LoggedEnvelopeSummary? {
        envelopeCalls++
        suspendGate?.await()
        return nextKfmiopEnvelope
    }

    override suspend fun parsePlsolLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        hack5120: (File) -> Boolean,
        onProgress: (Int, Int) -> Unit
    ): EcuLogAdapter.ParsedPlsolLogs {
        plsolLoadCalls++
        plsolReadAs5120 = files.associateWith(hack5120)
        onProgress(0, files.size.coerceAtLeast(1))
        suspendGate?.await()
        onProgress(files.size.coerceAtLeast(1), files.size.coerceAtLeast(1))
        return nextPlsolLogs
    }

    override suspend fun loadKfvpdksdFiles(
        files: List<File>,
        label: String,
        holder: String,
        onProgress: (Int, Int) -> Unit
    ): KfvpdksdLogOutcome {
        kfvpdksdLoadCalls++
        onProgress(0, files.size.coerceAtLeast(1))
        suspendGate?.await()
        onProgress(files.size.coerceAtLeast(1), files.size.coerceAtLeast(1))
        val out = nextKfvpdksdOutcome
        _kfvpdksdLogs.value = (out as? KfvpdksdLogOutcome.Loaded)?.data
        return out
    }

    override fun clearKfvpdksdLogs() {
        kfvpdksdClearCalls++
        _kfvpdksdLogs.value = null
    }

    override suspend fun analyzeKfzwKnockFiles(
        files: List<File>,
        platform: EcuPlatform,
        target: Map3d,
        switchedTarget: Map3d?,
        safetyMarginFactor: Double
    ): KfzwKnockOverlays? {
        kfzwKnockCalls++
        suspendGate?.await()
        return nextKfzwKnockOverlay?.let { KfzwKnockOverlays(it, null) }
    }

    override suspend fun analyzeFkkvsFiles(
        files: List<File>,
        baseFkkvs: Map3d,
        minSamplesPerCell: Int,
        trimThresholdPercent: Double,
        dampingFactor: Double,
        headers: LogHeaderConfig,
    ): FkkvsAnalysisResult {
        fkkvsAnalyzeCalls++
        suspendGate?.await()
        return nextFkkvsResult ?: FkkvsAnalyzer.analyze(
            samples = emptyList(),
            baseFkkvs = baseFkkvs,
            minSamplesPerCell = minSamplesPerCell,
            trimThresholdPercent = trimThresholdPercent,
            dampingFactor = dampingFactor
        )
    }

    var nextIntakeTempRows: List<IntakeTempRow> = emptyList()

    /** The 5120-hack mode the PLSOL logs were read with, and each intake-temperature log. */
    var plsolReadAs5120: Map<File, Boolean> = emptyMap()
    var intakeTempReadAs5120: Map<File, Boolean> = emptyMap()

    override suspend fun loadIntakeTempRows(files: List<File>, family: EcuPlatform, hack5120: (File) -> Boolean): List<IntakeTempRow> {
        intakeTempReadAs5120 = files.associateWith(hack5120)
        suspendGate?.await()
        return nextIntakeTempRows
    }

    var nextGearRows: (File) -> Result<List<GearRow>> = { Result.success(emptyList()) }

    override suspend fun loadGearRows(file: File): Result<List<GearRow>> {
        suspendGate?.await()
        return nextGearRows(file)
    }

    override suspend fun parsePfiSplitFile(file: File): Map<Med17LogFileContract.Header, List<Double>> {
        pfiSplitParseCalls++
        suspendGate?.await()
        return nextPfiSplitLogData
    }

    override suspend fun parseWdkugdnLogs(files: List<File>, camColumn: String): ParsedWdkugdnLogs {
        wdkugdnParseCalls++
        suspendGate?.await()
        return nextWdkugdnLogs
    }

    override suspend fun parseAlphaNLogs(files: List<File>): Map<Me7LogFileContract.Header, List<Double>> {
        alphaNParseCalls++
        suspendGate?.await()
        return nextAlphaNLogs
    }

    override suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        minThrottleAngle: Double,
    ): EcuLogAdapter.ParsedLdrpidLogs {
        ldrpidParseCalls++
        ldrpidCarIs5120 = carIs5120
        lastLdrpidFiles = files
        ldrpidFailure?.let { throw it }
        onProgress(0, files.size.coerceAtLeast(1))
        suspendGate?.await()
        onProgress(files.size.coerceAtLeast(1), files.size.coerceAtLeast(1))
        return ldrpidLogsFor?.invoke(files) ?: nextLdrpidLogs
    }

    /** Answers per selection, where a test holds one read and not the next. */
    var optimizerLogsFor: (suspend (String) -> EcuLogAdapter.ParsedOptimizerLogs)? = null

    override suspend fun parseOptimizerLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        minThrottleAngle: Double
    ): EcuLogAdapter.ParsedOptimizerLogs {
        optimizerParseCalls++
        suspendGate?.await()
        return optimizerLogsFor?.invoke(label) ?: nextOptimizerLogs
    }
}

class FakeProjectWorkspaceRepository(
    initial: ProjectWorkspaceState = ProjectWorkspaceState()
) : ProjectWorkspaceRepository {
    private val _state = MutableStateFlow(initial)
    override val state: StateFlow<ProjectWorkspaceState> = _state.asStateFlow()

    var lastXdfDir: String = ""
    var lastBinDir: String = ""
    var lastKpDir: String = ""
    val selectedXdfFiles = mutableListOf<File>()
    val selectedBinFiles = mutableListOf<File>()
    val selectedA2lFiles = mutableListOf<File>()
    val selectedKpFiles = mutableListOf<File>()
    val appliedProfiles = mutableListOf<ConfigurationProfile>()
    val autoAppliedProfiles = mutableListOf<ConfigurationProfile>()
    val addedUserProfiles = mutableListOf<ConfigurationProfile>()
    val savedProfiles = mutableListOf<Pair<ConfigurationProfile, File>>()
    var nextApplyRefusal: String? = null
    var nextLoadedProfile: Result<ConfigurationProfile>? = null
    var nextExportedProfile: ConfigurationProfile? = null
    var nextSaveResult: Result<Unit> = Result.success(Unit)
    val customSetupSlots = mutableMapOf<EcuPlatform, List<SetupMapSlotDescriptor>>()
    val assignedSetupMaps = mutableMapOf<String, TableDefinition>()

    fun setState(next: ProjectWorkspaceState) {
        _state.value = next
    }

    fun updateState(transform: (ProjectWorkspaceState) -> ProjectWorkspaceState) {
        _state.value = transform(_state.value)
    }

    override fun lastXdfDirectory(): String = lastXdfDir
    override fun lastBinDirectory(): String = lastBinDir
    override fun lastKpDirectory(): String = lastKpDir

    override fun selectXdfFile(file: File) {
        selectedXdfFiles += file
        lastXdfDir = file.parent.orEmpty()
        updateState { it.copy(xdfFile = file) }
    }

    override fun selectBinFile(file: File) {
        selectedBinFiles += file
        lastBinDir = file.parent.orEmpty()
        updateState { it.copy(binFile = file) }
    }

    override fun selectA2lFile(file: File) {
        selectedA2lFiles += file
        lastXdfDir = file.parent.orEmpty()
        updateState { it.copy(a2lFile = file) }
    }

    override fun selectKpFile(file: File) {
        selectedKpFiles += file
        lastKpDir = file.parent.orEmpty()
        updateState { it.copy(kpFile = file) }
    }

    override fun setVin(vin: String) {
        updateState { it.copy(openCarVin = vin.trim().uppercase()) }
    }

    override fun setHack5120(enabled: Boolean) {
        updateState { it.copy(openCarHack5120 = enabled) }
    }

    /** Logs from a revision whose 5120-hack mode is not the open BIN's. */
    val logs5120 = mutableMapOf<File, Boolean>()
    override fun hack5120Of(log: File): Boolean = logs5120[log] ?: super.hack5120Of(log)

    /** The revision the user's own open file was copied into. */
    var openedAs: Int? = null
    override fun openBinRevision(): Int? = openedAs ?: super.openBinRevision()

    override fun setupSlots(platform: EcuPlatform): List<SetupMapSlotDescriptor> =
        customSetupSlots[platform] ?: EcuModules.forPlatform(platform).mapCatalog.setupSlots.map { slot ->
            SetupMapSlotDescriptor(
                slotId = slot.slot.storageKey,
                title = slot.title,
                isKfzwPrimary = slot.title == "KFZW",
                recommendedPredicate = slot.recommendedPredicate
            )
        }

    override fun selectedSetupMap(
        slotId: String,
        tables: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? {
        val def = assignedSetupMaps[slotId] ?: return null
        return tables.firstOrNull { it.first.tableName == def.tableName }
    }

    override fun selectSetupMap(slotId: String, definition: TableDefinition) {
        assignedSetupMaps[slotId] = definition
    }

    override fun configuredMapCount(tables: List<Pair<TableDefinition, Map3d>>): Int =
        assignedSetupMaps.keys.count { selectedSetupMap(it, tables) != null }

    override fun resolveMapRef(
        ref: MapDefinitionRef,
        definitions: List<TableDefinition>
    ): TableDefinition? = definitions.firstOrNull { it.tableName == ref.tableName }

    override fun applyProfileToCar(profile: ConfigurationProfile): String? {
        appliedProfiles += profile
        return nextApplyRefusal
    }

    override fun autoApplyProfile(profile: ConfigurationProfile) {
        autoAppliedProfiles += profile
    }

    override fun loadProfileFromFile(file: File): Result<ConfigurationProfile> =
        nextLoadedProfile ?: Result.failure(IllegalStateException("No fake profile configured"))

    override fun addUserProfile(profile: ConfigurationProfile) {
        addedUserProfiles += profile
        updateState { it.copy(userProfiles = it.userProfiles + profile) }
    }

    override fun exportCurrentProfile(name: String): ConfigurationProfile =
        nextExportedProfile ?: ConfigurationProfile(name = name, ecuPlatform = _state.value.openCarFamily?.name ?: "ME7")

    override fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit> {
        savedProfiles += profile to file
        return nextSaveResult
    }

    override fun setLogHeader(header: Me7LogFileContract.Header, value: String) {
        updateState { it.copy(logHeaders = it.logHeaders + (header to value)) }
    }
}

class FakeSimulationGateway(
    var runner: (SimulationRunRequest) -> BinComparisonResult = { req -> defaultComparison(req) },
    var accuracy: (SimulationRunRequest) -> HeldOutAccuracy? = { null }
) : SimulationGateway {
    val requests = mutableListOf<SimulationRunRequest>()
    var nextFailure: Throwable? = null

    override fun runComparison(request: SimulationRunRequest): BinComparisonResult {
        requests += request
        nextFailure?.let { throw it }
        return runner(request)
    }

    override fun heldOutAccuracy(request: SimulationRunRequest): HeldOutAccuracy? = accuracy(request)

    /** The two replay halves a check finds; none unless a test sets them. */
    var replayErrors: Pair<Map<String, Double>, Map<String, Double>> = emptyMap<String, Double>() to emptyMap()

    override fun replayReport(request: SimulationRunRequest) =
        ReplayReport(heldOutAccuracy(request), ecu = replayErrors.first, engine = replayErrors.second)

    companion object {
        fun defaultComparison(request: SimulationRunRequest): BinComparisonResult {
            val baseSnap = EcuCalibrationSnapshot(
                label = request.baseChoice?.label ?: "Base BIN",
                platform = request.platform
            )
            val candSnap = EcuCalibrationSnapshot(
                label = request.candidateChoice?.label ?: "Candidate BIN",
                platform = request.platform
            )
            val plant = EnginePlantCalibrator.calibrate(emptyList(), baseSnap)
            val cond = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(
                gear = request.gear,
                hardwareInjectorFlowRatio = request.injectorFlowRatio,
                baroMbar = request.baroOverrideMbar ?: 1013.0,
                iatC = request.iatOverrideC ?: 25.0,
                targetLoadOverridePct = request.targetLoadOverridePct
            )
            return ClosedLoopEngineSimulator.compareBins(plant, baseSnap, candSnap, cond)
        }
    }
}

/** Pure in-memory [LogPlotterRepository] fake (zero disk, zero `CurrentProject`/`ProjectAccess`). */
class FakeLogPlotterRepository : LogPlotterRepository {
    private val _changes = MutableStateFlow(0L)
    override val changes: StateFlow<Long> = _changes.asStateFlow()

    val cars = mutableListOf<Car>()
    val carLogs = mutableMapOf<String, MutableMap<Int, List<StoredLog>>>()
    val tablesByPath = mutableMapOf<String, LogTable>()
    val folderFiles = mutableMapOf<String, List<File>>()
    val loadCalls = mutableListOf<String>()
    /** The 5120-hack mode each log was last read with, by file name. */
    val readAs5120 = mutableMapOf<String, Boolean>()

    fun bumpChanges() {
        _changes.update { it + 1 }
    }

    override fun allCars(): List<Car> = cars.toList()

    override fun listCarLogs(car: Car): Map<Int, List<StoredLog>> =
        carLogs[car.id]?.toMap() ?: emptyMap()

    override fun listRevisionLogs(carId: String, revision: Int): List<StoredLog> =
        carLogs[carId]?.get(revision).orEmpty()

    override fun loadLogTable(
        file: File,
        id: String,
        label: String,
        revision: Int?,
        hack5120: Boolean,
        carId: String?
    ): LogTable? {
        loadCalls += file.absolutePath
        readAs5120[file.name] = hack5120
        val template = tablesByPath[file.absolutePath] ?: tablesByPath[file.name] ?: return null
        return template.copy(id = id, label = label, revision = revision)
    }

    override fun scanLogFilesInFolder(folder: File): List<File> =
        folderFiles[folder.absolutePath] ?: emptyList()
}

/** Pure in-memory [LoggerManager] fake for deterministic LoggerViewModel tests. */
class FakeLoggerManager : LoggerManager {
    private val _status = MutableStateFlow(LoggerStatus.DISCONNECTED)
    override val status: StateFlow<LoggerStatus> = _status.asStateFlow()

    private val _statusMessage = MutableStateFlow("")
    override val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _samples = MutableSharedFlow<LogSample>(extraBufferCapacity = 2048)
    override val samples: SharedFlow<LogSample> = _samples.asSharedFlow()

    private val _variables = MutableStateFlow<List<LogVariable>>(emptyList())
    override val variables: StateFlow<List<LogVariable>> = _variables.asStateFlow()

    private val _session = MutableStateFlow<LogSession?>(null)
    override val session: StateFlow<LogSession?> = _session.asStateFlow()

    val connectConfigs = mutableListOf<LoggerConfig>()
    var startCount = 0
    var stopCount = 0
    var disconnectCount = 0

    /** Makes the next Connect fail, as an ECU that does not answer does. */
    var refuseConnect = false

    override suspend fun connect(config: LoggerConfig) {
        connectConfigs += config
        if (refuseConnect) {
            _status.value = LoggerStatus.ERROR
            return
        }
        _status.value = LoggerStatus.CONNECTED
        _statusMessage.value = "Connected (${config.loggerMode.name})"
    }

    override suspend fun startLogging() {
        startCount++
        if (_session.value == null) {
            _session.value = LogSession(variables = _variables.value)
        }
        _status.value = LoggerStatus.LOGGING
        _statusMessage.value = "Logging..."
    }

    override suspend fun stopLogging() {
        stopCount++
        if (_status.value == LoggerStatus.LOGGING) {
            _status.value = LoggerStatus.CONNECTED
            _statusMessage.value = "Stopped"
        }
    }

    override suspend fun disconnect() {
        disconnectCount++
        _status.value = LoggerStatus.DISCONNECTED
        _statusMessage.value = ""
        _variables.value = emptyList()
        _session.value = null
    }

    fun setVariables(vars: List<LogVariable>) {
        _variables.value = vars
    }

    fun beginSession(vars: List<LogVariable>): LogSession {
        _variables.value = vars
        val s = LogSession(variables = vars)
        _session.value = s
        return s
    }

    suspend fun emitSample(sample: LogSample) {
        _session.value?.samples?.add(sample)
        _samples.emit(sample)
    }

    fun setStatus(status: LoggerStatus, message: String = "") {
        _status.value = status
        _statusMessage.value = message
    }
}

/** Pure in-memory [LoggerGateway] fake (zero serial/CAN hardware, zero disk/prefs). */
class FakeLoggerGateway(
    initialCar: Car? = null,
    var pcanAvailable: Boolean = false
) : LoggerGateway {
    private val _openCar = MutableStateFlow(initialCar)
    override val openCar: StateFlow<Car?> = _openCar.asStateFlow()

    var canStartResolver: (Car?) -> Boolean = { true }
    var pcanEnv: PcanEnvironmentStatus = PcanEnvironmentStatus(
        driverLoaded = false,
        libraryName = null,
        channels = emptyList(),
        hintMessage = "No PCAN driver in fake"
    )
    var ports: List<String> = emptyList()
    var nextProbeResult: UdsProbeResult = UdsProbeResult(
        success = true,
        summary = "OK: MED17.1.1",
        vin = "WAUF2AFC5GN000001"
    )
    val ecuFiles = mutableMapOf<String, EcuFile>()
    val cfgVariables = mutableMapOf<String, Set<String>>()
    val parsedLogs = mutableMapOf<String, LogSession>()
    var basicPresets: Set<String> = setOf("nmot", "rl_w", "pvdks_w")
    var ldrpidPresets: Set<String> = setOf("nmot", "pvdks_w", "plsol_w", "ldtvm")

    val createdLoggers = mutableListOf<Triple<LoggerMode, CanAdapterType, FakeLoggerManager>>()
    val probeCalls = mutableListOf<Pair<CanAdapterType, LoggerConfig>>()
    val writtenCfgs = mutableListOf<Triple<File, String, List<Triple<String, String, String>>>>()
    val exportedCsvs = mutableListOf<Pair<LogSession, File>>()
    var inspectPcanCalls = 0
    var listPortsCalls = 0

    fun setOpenCar(car: Car?) {
        _openCar.value = car
    }

    override fun canStartLogging(car: Car?): Boolean = canStartResolver(car)
    override fun isPcanAvailable(): Boolean = pcanAvailable

    override fun inspectPcanEnvironment(): PcanEnvironmentStatus {
        inspectPcanCalls++
        return pcanEnv
    }

    override fun listSerialPorts(): List<String> {
        listPortsCalls++
        return ports
    }

    override fun createLogger(mode: LoggerMode, adapterType: CanAdapterType): LoggerManager {
        val mgr = FakeLoggerManager()
        createdLoggers += Triple(mode, adapterType, mgr)
        return mgr
    }

    override suspend fun probeUdsEcu(
        activeLogger: LoggerManager?,
        adapterType: CanAdapterType,
        config: LoggerConfig
    ): UdsProbeResult {
        probeCalls += adapterType to config
        return nextProbeResult
    }

    val didScanCalls = mutableListOf<Triple<CanAdapterType, LoggerConfig, File>>()
    var nextDidScanResult: UdsDidScanResult = UdsDidScanResult(
        success = true,
        summary = "Saved 0 supported UDS 0x22 DIDs",
        foundCount = 0,
    )
    var didScanHandler: (suspend (CanAdapterType, LoggerConfig, File, (UdsDidScanProgress) -> Unit) -> UdsDidScanResult)? = null

    override suspend fun scanUdsDidsToCsv(
        activeLogger: LoggerManager?,
        adapterType: CanAdapterType,
        config: LoggerConfig,
        outputFile: File,
        onProgress: (UdsDidScanProgress) -> Unit,
    ): UdsDidScanResult {
        didScanCalls += Triple(adapterType, config, outputFile)
        didScanHandler?.let { return it(adapterType, config, outputFile, onProgress) }
        return nextDidScanResult
    }

    override fun parseEcuFile(file: File): EcuFile? =
        ecuFiles[file.absolutePath] ?: ecuFiles[file.name]

    override fun parseCfgVariables(file: File): Set<String>? =
        cfgVariables[file.absolutePath] ?: cfgVariables[file.name]

    override fun writeCfgFile(
        outputFile: File,
        ecuFilename: String,
        variables: List<Triple<String, String, String>>,
        description: String
    ) {
        writtenCfgs += Triple(outputFile, ecuFilename, variables)
    }

    override fun basicPresetVariableNames(): Set<String> = basicPresets
    override fun ldrpidPresetVariableNames(): Set<String> = ldrpidPresets

    override fun parseLogFile(file: File): LogSession =
        parsedLogs[file.absolutePath] ?: parsedLogs[file.name] ?: LogSession(variables = emptyList())

    override fun exportCsv(session: LogSession, outputFile: File) {
        exportedCsvs += session to outputFile
    }
}

/** Minimal in-memory [AppProjectRepository] fake for isolated ViewModel/coordinator tests. */
class FakeAppProjectRepository(initialCar: Car? = null) : AppProjectRepository {
    private val _customers = MutableStateFlow<List<Customer>>(emptyList())
    override val customers: StateFlow<List<Customer>> = _customers.asStateFlow()
    private val _cars = MutableStateFlow<List<Car>>(listOfNotNull(initialCar))
    override val cars: StateFlow<List<Car>> = _cars.asStateFlow()
    private val _unreadable = MutableStateFlow<List<UnreadableCar>>(emptyList())
    override val unreadableCars: StateFlow<List<UnreadableCar>> = _unreadable.asStateFlow()
    private val _openCustomer = MutableStateFlow<Customer?>(null)
    override val openCustomer: StateFlow<Customer?> = _openCustomer.asStateFlow()
    private val _openCar = MutableStateFlow(initialCar)
    override val openCar: StateFlow<Car?> = _openCar.asStateFlow()
    private val _openEcuFamily = MutableStateFlow(initialCar?.family)
    override val openEcuFamily: StateFlow<EcuPlatform?> = _openEcuFamily.asStateFlow()
    private val _migrationError = MutableStateFlow<String?>(null)
    override val migrationError: StateFlow<String?> = _migrationError.asStateFlow()
    private val _defaultProfiles = MutableStateFlow<List<ConfigurationProfile>>(emptyList())
    override val defaultProfiles: StateFlow<List<ConfigurationProfile>> = _defaultProfiles.asStateFlow()
    private val _userProfiles = MutableStateFlow<List<ConfigurationProfile>>(emptyList())
    override val userProfiles: StateFlow<List<ConfigurationProfile>> = _userProfiles.asStateFlow()

    override fun addCustomer(name: String, email: String?): Customer = Customer("c-${name.hashCode()}", name, email, createdAt = "2026-01-01T00:00:00Z")
    override fun openCustomer(id: String) {}
    override fun closeCustomer() { _openCustomer.value = null }
    override fun createCar(customerId: String, name: String, family: EcuPlatform, stockBin: File, definitions: CarDefinitions, profileName: String?, partNumber: String?, workingBin: File, r0Name: String, setup: CarSetup, profileSource: String?): Car =
        Car("car-${name.hashCode()}", customerId, name, family, createdAt = "2026-01-01T00:00:00Z")
    override fun createCarWithoutBin(customerId: String, name: String, family: EcuPlatform, workingBin: String?, definitions: CarDefinitions, profileName: String?, partNumber: String?, setup: CarSetup, profileSource: String?): Car =
        Car("car-${name.hashCode()}", customerId, name, family, createdAt = "2026-01-01T00:00:00Z")
    override fun openCar(id: String) { _openCar.value = _cars.value.firstOrNull { it.id == id } }
    override fun closeCar() { _openCar.value = null }
    override fun openRevision(revisionNumber: Int) {}
    override fun markRevisionOnTheCar(revisionNumber: Int) {}
    override fun importRevision(carId: String, bin: File, name: String, flashedOn: java.time.LocalDate?, onTheCar: Boolean, parent: Int?, definitionId: String?): Revision =
        Revision(0, name, binFileName = bin.name, sourceFileName = bin.name, createdAt = "2026-01-01T00:00:00Z")
    override fun addDefinition(carId: String, definitions: CarDefinitions): DefinitionEntry = DefinitionEntry("def-1", "def", definitions)
    override fun selectRevisionDefinition(revisionNumber: Int, definitionId: String) {}
    override fun selectActiveDefinition(definitionId: String) {}
    override fun useDefinition(definitionId: String) {}
    override fun switchDefinitionFile(xdf: File?, kp: File?, a2l: File?, winOlsCsv: File?, clearMapsOnNew: Boolean) {}
    override fun clearKpFile() {}
    override fun clearWinOlsCsvFile() {}
    override fun setWorkingBin(file: File) {}
    override fun setCarName(name: String) {
        val car = _openCar.value ?: return
        if (name.isBlank()) return
        _openCar.value = car.copy(name = name.trim())
    }
    override fun setLogRange(carId: String, range: LogDateRange?) {
        _cars.value = _cars.value.map { if (it.id == carId) it.copy(logRange = range) else it }
        if (_openCar.value?.id == carId) _openCar.value = _openCar.value?.copy(logRange = range)
    }
    override fun setVin(raw: String?) {}
    override fun setHack5120(enabled: Boolean) {}
    override fun setProfileName(name: String?) {}
    override fun applyProfile(profile: ConfigurationProfile, tableDefinitions: List<TableDefinition>): String? = null
    override fun addUserProfile(profile: ConfigurationProfile) {}
    override fun loadProfileFromFile(file: File): Result<ConfigurationProfile> = Result.failure(UnsupportedOperationException())
    override fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit> = Result.success(Unit)
    override fun exportOpenCarProfile(name: String, tables: List<Pair<TableDefinition, Map3d>>): ConfigurationProfile =
        ConfigurationProfile(name = name, ecuPlatform = (openEcuFamily.value ?: EcuPlatform.ME7).name)
    override fun setCalibrationStrategy(carId: String, strategy: CalibrationStrategy) {
        val car = _openCar.value?.takeIf { it.id == carId } ?: return
        _openCar.value = car.copy(setup = car.setup.copy(calibrationStrategy = strategy))
    }
    override fun detectEcuForBin(bin: File): Detection =
        Detection(emptyList(), emptyList(), null, FoundDefinitions(emptyList(), emptyList(), emptyList()), emptyList())
    override fun revisionBin(carId: String, revisionNumber: Int): File = File("")
    override fun carDir(carId: String): File = File("")
    override fun resetActiveWorkspace() {}
}

// Keeps shared test doubles usable when the production port is rewound for the bug-fix gate.
interface LogSettingsStub {
    fun effectiveSettingsFor(car: Car): ConfigurationProfile?
}

/** Minimal in-memory [CarLogLibraryRepository] fake for isolated tests. */
class FakeCarLogLibraryRepository : CarLogLibraryRepository, LogSettingsStub {
    override fun effectiveSettingsFor(car: Car): ConfigurationProfile? = car.setup.settings

    private val _changes = MutableStateFlow(0L)
    override val changes: StateFlow<Long> = _changes.asStateFlow()
    private val choices = mutableMapOf<String, CarLogLibraryRepository.ToolLogChoice>()
    private val reloads = mutableMapOf<String, Int>()
    val logsByCar: MutableMap<String, MutableMap<Int, MutableList<StoredLog>>> = mutableMapOf()
    var snapshotProvider: (Car) -> data.logs.CarLogAnalysisSnapshot = { data.logs.CarLogAnalysisSnapshot.EMPTY }
    var onMoveToRevision: ((Car, String, Int) -> StoredLog)? = null

    fun putLogs(carId: String, revision: Int, logs: List<StoredLog>) {
        logsByCar.getOrPut(carId) { mutableMapOf() }[revision] = logs.toMutableList()
        _changes.value += 1
    }

    override fun listCar(car: Car): Map<Int, List<StoredLog>> {
        val byRev = logsByCar[car.id] ?: return emptyMap()
        return car.revisions.associate { rev -> rev.number to byRev[rev.number].orEmpty().toList() }
    }

    override fun list(carId: String, revision: Int): List<StoredLog> =
        logsByCar[carId]?.get(revision).orEmpty().toList()

    override fun count(carId: String, revision: Int): Int = list(carId, revision).size

    override fun find(carId: String, logId: String): StoredLog? =
        logsByCar[carId]?.values?.flatten()?.firstOrNull { it.id == logId }

    override fun import(car: Car, revision: Int, files: List<File>): List<ImportResult> = emptyList()
    override fun saveRecording(car: Car, revision: Int, session: LogSession, fileName: String): ImportResult =
        ImportResult.Failed(fileName, "fake")

    override fun moveToRevision(car: Car, logId: String, targetRevision: Int): StoredLog {
        onMoveToRevision?.let { return it(car, logId, targetRevision) }
        val existing = find(car.id, logId) ?: error("Log not found: $logId")
        val moved = existing.copy(revision = targetRevision)
        logsByCar[car.id]?.get(existing.revision)?.removeAll { it.id == logId }
        logsByCar.getOrPut(car.id) { mutableMapOf() }.getOrPut(targetRevision) { mutableListOf() }.add(moved)
        _changes.value += 1
        return moved
    }

    override fun analysisSnapshot(car: Car): data.logs.CarLogAnalysisSnapshot = snapshotProvider(car)

    override fun onTheCar(car: Car): Revision? = car.revisions.firstOrNull { it.onTheCar }
    override fun defaultRevision(car: Car): Revision? = car.resolvedActiveRevision()
    override fun getChoice(carId: String, toolKey: String): CarLogLibraryRepository.ToolLogChoice? = choices["$carId/$toolKey"]
    override fun setChoice(carId: String, toolKey: String, choice: CarLogLibraryRepository.ToolLogChoice) {
        choices["$carId/$toolKey"] = choice; _changes.value += 1
    }
    override fun resetChoice(carId: String, toolKey: String) {
        choices.remove("$carId/$toolKey"); _changes.value += 1
    }
    override fun reloadCount(carId: String, toolKey: String): Int = reloads["$carId/$toolKey"] ?: 0
    override fun bumpReload(carId: String, toolKey: String) {
        reloads["$carId/$toolKey"] = reloadCount(carId, toolKey) + 1; _changes.value += 1
    }
    override fun clearChoices() { choices.clear(); reloads.clear(); _changes.value += 1 }
}

/** Pure in-memory [CalibrationExportGateway] fake recording XDF patch and HTML report exports. */
class FakeCalibrationExportGateway : CalibrationExportGateway {
    val writtenXdfPatches = mutableListOf<Pair<File, List<Pair<TableDefinition, MapDelta>>>>()
    val exportedReports = mutableListOf<Pair<File, OptimizerCalculator.OptimizerResult>>()
    var nextError: Exception? = null

    override fun writeXdfPatch(target: File, corrections: List<Pair<TableDefinition, MapDelta>>) {
        nextError?.let { throw it }
        writtenXdfPatches += target to corrections
    }

    override fun exportOptimizerHtmlReport(
        outputFile: File,
        result: OptimizerCalculator.OptimizerResult,
    ) {
        nextError?.let { throw it }
        exportedReports += outputFile to result
    }
}

/** Builds an isolated Koin module wiring pure in-memory fakes for fast, zero-IO ViewModel tests. */
fun fakeMxTModule(
    dispatchers: DispatcherProvider,
    calibration: FakeCalibrationRepository = FakeCalibrationRepository(),
    binWriter: FakeBinWriteGateway = FakeBinWriteGateway(),
    settings: FakeCarSettingsRepository = FakeCarSettingsRepository(),
    sharedAxes: FakeSharedAxisWorkspace = FakeSharedAxisWorkspace(),
    workspace: FakeProjectWorkspaceRepository = FakeProjectWorkspaceRepository(),
    simulator: domain.port.SimulationGateway = FakeSimulationGateway(),
    plotter: FakeLogPlotterRepository = FakeLogPlotterRepository(),
    loggerGateway: FakeLoggerGateway = FakeLoggerGateway(),
    exporter: CalibrationExportGateway = FakeCalibrationExportGateway(),
    projects: AppProjectRepository = FakeAppProjectRepository(),
    logLibrary: CarLogLibraryRepository = FakeCarLogLibraryRepository(),
    uiPreferences: UiPreferencesStore = InMemoryUiPreferencesStore(),
    logsFactory: () -> FakeLogSessionRepository = { FakeLogSessionRepository() }
): Module = module {
    single<DispatcherProvider> { dispatchers }
    single<UiPreferencesStore> { uiPreferences }
    single<AppProjectRepository> { projects }
    single<CarLogLibraryRepository> { logLibrary }
    single<RecordingCoordinator> {
        RecordingCoordinator(projects = get(), logs = get(), dispatchers = get())
    }
    single<A2lToolsGateway> { DefaultA2lToolsGateway() }
    single<RamSnifferGateway> { DefaultRamSnifferGateway() }
    single<CalibrationExportGateway> { exporter }
    single<CalibrationRepository> { calibration }
    single<BinWriteGateway> { binWriter }
    single<CarSettingsRepository> { settings }
    single<SharedAxisWorkspace> { sharedAxes }
    single<ProjectWorkspaceRepository> { workspace }
    single<SimulationGateway> { simulator }
    single<LogPlotterRepository> { plotter }
    single<LoggerGateway> { loggerGateway }
    single { LoggerConnections() }

    scope<CarScopeOwner> {
        scoped<LogSessionRepository> { logsFactory() }
        scoped { (carContext: CarContext) ->
            CarSession(
                context = carContext,
                calibration = get(),
                binWriter = get(),
                settings = get(),
                logs = get(),
                sharedAxes = get(),
                workspace = get(),
                simulator = get(),
                plotter = get(),
                loggerGateway = get(),
                exporter = get(),
                dispatchers = get()
            )
        }
        // A written MLHFM waits for its reread with the open car, not with the page that wrote it.
        scoped { (_: CarContext) -> MlhfmWrites() }
        factory { (carContext: CarContext) ->
            MafViewModel(session = get { parametersOf(carContext) }, writes = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            FuelTrimViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfmiopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfzwopViewModel(session = get { parametersOf(carContext) })
        }
        scoped { (carContext: CarContext) ->
            val session = get<CarSession> { parametersOf(carContext) }
            TorqueTimingViewModel(
                session = session,
                kfmiop = KfmiopViewModel(session = session),
                kfzwop = KfzwopViewModel(session = session),
                kfzw = KfzwViewModel(session = session),
                ownsChildren = true,
            )
        } onClose { it?.close() }
        scoped { (carContext: CarContext) ->
            PedalViewModel(session = get { parametersOf(carContext) }, projects = get(), logs = get())
        } onClose { it?.close() }
        factory { (carContext: CarContext) ->
            MlhfmViewModel(session = get { parametersOf(carContext) })
        }
        scoped { PlsolSessionState() }
        factory { (carContext: CarContext) ->
            PlsolViewModel(
                session = get { parametersOf(carContext) },
                sessionState = get()
            )
        }
        factory { (carContext: CarContext) ->
            KfvpdksdViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfzwViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KrkteViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            FuelingViewModel(session = get { parametersOf(carContext) })
        }
        scoped { (carContext: CarContext) ->
            LambdaTargetViewModel(session = get { parametersOf(carContext) })
        } onClose { it?.close() }
        factory { (carContext: CarContext) ->
            DualInjectionViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            Me7ProtectionViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            WdkugdnViewModel(session = get { parametersOf(carContext) })
        }
        // What VE Model has written stays with the open car: leaving the page must not offer it again.
        scoped { (_: CarContext) -> VeModelWrites() }
        factory { (carContext: CarContext) ->
            VeModelViewModel(session = get { parametersOf(carContext) }, writes = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            LdrpidViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            PidGainsViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            IntakeTempViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            ConfigurationViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            SimulatorViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            LogPlotterViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            LoggerViewModel(
                session = get { parametersOf(carContext) },
                recordingCoordinator = get(),
                desk = get { parametersOf(carContext) },
            )
        }
        scoped { (carContext: CarContext) ->
            LoggerDesk(
                session = get { parametersOf(carContext) },
                sniffer = get(), a2lTools = get(), projects = get(), connections = get(), logLibrary = get(),
            )
        } onClose { it?.close() }
    }
}

/** A picked ME7 log of revision [revision], as the tool-logs bar hands it to a page. */
internal fun pickedLog(file: File, revision: Int = 0, carId: String = "car-1") = StoredLog(
    carId, revision, file, LogOrigin.IMPORTED, file.name, null, file.name, LogFacts(LogKind.ME7LOGGER_CSV)
)

internal fun fakeTableDef(
    name: String,
    description: String = name,
    unit: String = "kg/h",
    rows: Int = 4,
    cols: Int = 1,
    xAddress: Int = 0,
    yAddress: Int = 0,
    zAddress: Int = 0,
    xUnit: String = unit,
    yUnit: String = "1/min",
    kpAddressNote: Boolean = false
): TableDefinition {
    fun axis(id: String, count: Int, addr: Int, u: String) = AxisDefinition(
        id = id,
        type = 0,
        address = addr,
        indexCount = count,
        sizeBits = 16,
        rowCount = if (id == "z") rows else 1,
        columnCount = if (id == "z") cols else count,
        unit = u,
        equation = "X",
        varId = "X",
        axisValues = emptyList()
    )
    return TableDefinition(
        tableName = name,
        tableDescription = description,
        xAxis = axis("x", cols, xAddress, xUnit),
        yAxis = axis("y", rows, yAddress, yUnit),
        zAxis = axis("z", rows * cols, zAddress, unit),
        kpAddressNote = kpAddressNote
    )
}
