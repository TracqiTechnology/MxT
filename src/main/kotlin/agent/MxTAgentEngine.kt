package agent

import agent.AgentJson.errorObj
import agent.AgentJson.num
import agent.AgentJson.okObj
import data.project.dynoProfileInForce
import data.adapter.FileBinWriteGateway
import data.adapter.PlantSimulationGateway
import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.logs.LogChannelCheck
import data.logs.RevisionLogAnalyzer
import data.logs.RevisionLogStore
import data.model.EcuPlatform
import data.parser.csv.WithheldCsvMap
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.profile.ProfileCatalog
import data.project.Car
import data.project.CarDefinitions
import data.project.DefinitionEntry
import data.project.MapAssignment
import data.project.ProjectStore
import data.project.ResolvedProjectPlatform
import data.project.draft.Draft
import data.project.draft.DraftService
import data.project.draft.StoreBackedDraftProjects
import domain.model.sharedaxis.AxisFamilies
import domain.model.sharedaxis.CarAxisFamilies
import domain.model.platform.CalibrationPlatform
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.port.CalibrationMapSlot
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.logplotter.EtRangeSpec
import domain.model.logplotter.LogTable
import domain.model.logplotter.PullFilterConfig
import domain.model.logplotter.VehicleDynoProfile
import domain.model.optimizer.MapDelta
import domain.port.BinWriteGateway
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.Closeable
import java.io.File

/** A Bosch label as a definition names a table by it: capitals, digits and underscores. */
private val BOSCH_SYMBOL = Regex("[A-Z][A-Z0-9_]{3,}")

/**
 * Shared headless stateful tuning & analysis engine backing BOTH:
 *  - [MxTMcpServer] (`MxT --mcp`, zero-dependency stdio JSON-RPC 2.0 MCP server)
 *  - [cli.MxTCli] (`./gradlew cli` / `MxT --cli`, interactive REPL & one-shot `--json` CLI)
 *
 * Fully instance-scoped: owns its own [ProjectStore], [DraftService], [RevisionLogStore], and
 * [BinWriteGateway] without reading or mutating any global singleton (`CurrentProject`, `Drafts`,
 * or `data.preferences.*`).
 *
 * Safety invariant: writes NEVER mutate a flashed/finished revision or original standalone BIN.
 * All BIN writes go strictly to an open Draft BIN via [AgentMapWriteService] (with `dry_run`
 * preview, `SharedAxisWritePlanner` sibling resampling, and `BinWriteGateway` round-trip encode
 * verification).
 */
class MxTAgentEngine(
    private val storeRoot: File = ProjectStore.appDataDir(),
) : Closeable {

    private val lock = Any()

    internal val store: ProjectStore by lazy { ProjectStore(storeRoot) }
    internal val activeCarIdFlow = MutableStateFlow<String?>(null)
    internal val openBinFlow = MutableStateFlow(File(""))
    private val draftProjectsLazy = lazy { StoreBackedDraftProjects(store, activeCarIdFlow, ::useDefinition) }
    internal val draftProjects: StoreBackedDraftProjects by draftProjectsLazy
    private val draftServiceLazy = lazy { DraftService(draftProjects, openBinFlow) }
    internal val draftService: DraftService by draftServiceLazy
    internal val logStore: RevisionLogStore by lazy {
        RevisionLogStore(store, timeNameForCar = { carId ->
            store.cars.value.firstOrNull { it.id == carId }?.let { LogChannelCheck.timeNameFor(it, effectiveSettings(it)) }
        })
    }
    internal val binWriteGateway: BinWriteGateway by lazy {
        FileBinWriteGateway(
            writeTargetFlow = draftService.writeTarget,
            resolveTarget = { draftService.resolveWriteTarget() },
            lockedReasonForFile = { file -> draftService.lockedReason(file) },
            knownDefinitionsProvider = {
                definitionsInBin + excludedDefinitions
            },
            activeCar = { loadedCar() },
            standaloneFamily = { platform },
            axisFamilies = { axisFamilies },
        )
    }

    // ── Active Session State ──────────────────────────────────────────────
    internal var activeCarId: String? = null
        set(value) {
            field = value
            activeCarIdFlow.value = value
        }

    internal fun activeCar(): Car? =
        activeCarId?.let { id -> store.cars.value.firstOrNull { it.id == id } }

    /** A finished revision can use another definition and its own assignments. Drafts use the car's Setup. */
    private fun otherRevisionDefinition(car: Car): DefinitionEntry? =
        activeRevisionNumber?.takeIf { activeDraft == null }?.let(car::definitionFor)
            ?.takeIf { it.definitions.normalized() != car.definitions.normalized() }

    internal fun mapAssignments(): Map<String, MapAssignment> {
        val car = activeCar() ?: return emptyMap()
        return otherRevisionDefinition(car)?.maps ?: car.setup.maps
    }

    internal fun openedDefinitions(car: Car): CarDefinitions =
        otherRevisionDefinition(car)?.definitions ?: car.definitions

    /** The open car with [read], the definition its open BIN was read with, for every question about that BIN. */
    internal fun loadedCar(read: CarDefinitions? = loadedCarDefinitions): Car? =
        activeCar()?.let { car -> read?.let { car.copy(definitions = it) } ?: car }
    internal var activeRevisionNumber: Int? = null
    internal var activeDraft: Draft? = null
    internal var standaloneDraftBin: File? = null
    internal var baseBinFile: File? = null
    internal var activeBinFile: File? = null
        set(value) {
            field = value
            openBinFlow.value = value ?: File("")
        }
    internal var definitionFile: File? = null
    internal var definitionFormat: String? = null
    internal var platform: EcuPlatform = EcuPlatform.ME7
    /** 5120-hack mode of [activeBinFile]: set on its revision or draft, or detected from the BIN. */
    internal var hack5120: Boolean = false

    /**
     * 5120-hack mode of [file], a BIN or a log of the open car: set on its revision or draft, or detected from that BIN.
     * Any other file follows the open BIN.
     */
    internal fun hack5120Of(file: File): Boolean {
        val car = activeCar() ?: return hack5120
        return store.hack5120Of(car, file) ?: hack5120
    }

    internal var binaryPlatform = CalibrationPlatform.CANNOT_TELL
    internal var resolvedModule: ecu.api.EcuModule? = null
    internal var resolvedPlatform: ResolvedProjectPlatform? = null
    internal val ecuModule: ecu.api.EcuModule
        get() = resolvedModule?.takeIf { it.platform == platform } ?: ecu.registry.EcuModules.forPlatform(platform)

    /** The definition in use as it was read, before the open BIN decided which of its tables are shown. */
    internal var definitionTables: List<TableDefinition> = emptyList()
    internal var tableDefs: List<TableDefinition> = emptyList()
    /** [tableDefs] on the axes [mapList] was read from, as in [domain.port.CalibrationState.definitionsInBin]. */
    internal val definitionsInBin: List<TableDefinition> get() = mapList.map { it.first }.ifEmpty { tableDefs }
    internal var excludedDefinitions: Set<TableDefinition> = emptySet()
    /** The car definition [tableDefs] were read from, which is not always the car's current one. */
    internal var loadedCarDefinitions: CarDefinitions? = null
    /** The maps of [mapList] that another definition of the car adds: the switch tables of a DS1 BIN. */
    internal var joinedDefinitions: Set<TableDefinition> = emptySet()
    internal val carFamilies = CarAxisFamilies()
    /** As in [domain.port.CalibrationState.axisFamilies]. */
    internal var axisFamilies: AxisFamilies = AxisFamilies.NONE
    internal var mapList: List<Pair<TableDefinition, Map3d>> = emptyList()
    /** The CSV maps the definitions in use leave out, as no definition gives their temperature offset. */
    internal var withheldMaps: List<WithheldCsvMap> = emptyList()

    /** Loaded log file paths in the current session (reused across Plotter, Calibrators, Optimizer & Plant Sim). */
    internal var loadedLogFiles: MutableList<File> = mutableListOf()
    internal var loadedAfrFiles: MutableList<File> = mutableListOf()
    internal var loadedLogTables: List<LogTable> = emptyList()
    internal var cachedMe7LogMap: Map<Me7LogFileContract.Header, List<Double>>? = null
    internal var cachedMed17LogMap: Map<data.contract.Med17LogFileContract.Header, List<Double>>? = null

    /**
     * The Virtual Dyno profile: with a car open, the one saved with it, else its preset, and setting it saves it
     * to the car. Without a car it lasts for the session.
     */
    internal var dynoProfile: VehicleDynoProfile
        get() = activeCar()?.dynoProfileInForce ?: sessionDynoProfile
        set(value) {
            val car = activeCar()
            if (car == null) sessionDynoProfile = value
            else store.updateCar(car.id) { it.copy(setup = it.setup.copy(dynoProfile = value)) }
        }
    private var sessionDynoProfile: VehicleDynoProfile = VehicleDynoProfile.B5_S4

    /** Reads the store again, for what the app or another session saved since the car was opened. */
    internal fun rereadCar() {
        if (activeCarId != null) store.reload()
    }

    /** Custom ET specs and pull filter (persisted across turns in the session). */
    internal var pullFilter: PullFilterConfig = PullFilterConfig()
    internal var etRanges: MutableList<EtRangeSpec> = EtRangeSpec.DEFAULTS.toMutableList()

    /** Latest computed calibration suggestions staged in memory (e.g. KFMIOP -> KFMIRL chaining). */
    internal val pendingProposals: MutableMap<String, Pair<TableDefinition, Map3d>> = linkedMapOf()
    internal val latestDeltas: MutableMap<String, Pair<TableDefinition, MapDelta>> = linkedMapOf()

    /** As the Simulate page's: it keeps what it has read of the logs from one `mxt_simulate` to the next. */
    internal val simulationGateway = PlantSimulationGateway()
    internal val simulationLogAnalyzer by lazy { RevisionLogAnalyzer() }

    /** The session was told which ECU logs to read, as ticking them on the page does; else a car's own are picked. */
    internal var logsPicked = false

    /** As the app does for a draft: puts [definitionId] in use on car [carId], with its map assignments. */
    private fun useDefinition(carId: String, definitionId: String?) {
        store.updateCar(carId) { car ->
            val entry = car.effectiveLibrary().firstOrNull { it.id == definitionId }
                ?.takeIf { it.definitions.normalized() != car.definitions.normalized() }
                ?: return@updateCar car
            car.copy(
                definitions = entry.definitions,
                setup = car.setup.copy(maps = entry.maps, kfzwSwitchMaps = entry.kfzwSwitchMaps),
            )
        }
    }

    // ── Public Tool Entrypoint (Dispatched by both MCP & CLI) ─────────────

    fun callTool(name: String, args: JsonObject): JsonObject = synchronized(lock) {
        try {
            when (name) {
                "mxt_status" -> status()
                "mxt_project" -> project(args)
                "mxt_load_ecu" -> loadEcu(args)
                "mxt_inspect_map" -> inspectMap(args)
                "mxt_logs" -> logs(args)
                "mxt_dyno" -> dyno(args)
                "mxt_aggregate_sets" -> aggregateSets(args)
                "mxt_calibrate_me7" -> MxTAgentCalibrators.calibrateMe7(this, args)
                "mxt_calibrate_med17" -> MxTAgentCalibrators.calibrateMed17(this, args)
                "mxt_optimize" -> MxTAgentCalibrators.optimize(this, args)
                "mxt_simulate" -> simulate(args)
                "mxt_write_map" -> writeMap(args)
                "mxt_checksum" -> checksum(args)
                "mxt_export" -> export(args)
                else -> errorObj("Unknown tool: $name", code = "unknown_tool")
            }
        } catch (e: Exception) {
            errorObj(e.message ?: e.javaClass.simpleName, code = e.javaClass.simpleName)
        }
    }

    fun status(): JsonObject = okObj {
        rereadCar()
        val car = activeCarId?.let { id -> store.cars.value.firstOrNull { it.id == id } }
        put("platform", platform.name)
        put("hack_5120", hack5120)
        put("store_dir", storeRoot.absolutePath)
        if (car != null) {
            putJsonObject("car") {
                put("id", car.id)
                put("name", car.name)
                put("family", car.family.name)
                put("part_number", car.partNumber)
                put("active_revision", activeRevisionNumber)
                put("revisions_count", car.revisions.size)
            }
        } else {
            put("car", JsonNull)
        }
        put("base_bin", baseBinFile?.absolutePath)
        put("active_bin", activeBinFile?.absolutePath)
        put("is_draft_open", writableDraftBin() != null)
        put("draft_bin", writableDraftBin()?.absolutePath)
        activeDraft?.let { d ->
            putJsonObject("draft") {
                put("number", d.number)
                put("parent", d.parent)
                put("bin_path", d.binFile.absolutePath)
            }
        }
        put("definition_file", definitionFile?.absolutePath)
        put("definition_format", definitionFormat)
        put("maps_loaded", mapList.size)
        put("logs_loaded", loadedLogFiles.size)
        put("afr_logs_loaded", loadedAfrFiles.size)
        put("pending_proposals", JsonArray(pendingProposals.keys.map { JsonPrimitive(it) }))
        putJsonObject("dyno_profile") {
            put("name", dynoProfile.name)
            put("curb_weight_lb", num(dynoProfile.curbWeightLb, 1))
            put("occupant_lb", num(dynoProfile.occupantCargoLb, 1))
            put("drag_cd", num(dynoProfile.dragCoefficientCd, 3))
            put("frontal_area_m2", num(dynoProfile.frontalAreaM2, 3))
            put("tire_size", dynoProfile.tireSizeSpec)
            put("tire_diameter_mm", num(dynoProfile.tireDiameterMm, 1))
            put("final_drive", num(dynoProfile.finalDriveRatio, 3))
            put("drivetrain_loss_pct", num(dynoProfile.drivetrainLossPct, 1))
            put("correction_standard", dynoProfile.correctionStandard.name)
            put("require_logged_data_for_sae", dynoProfile.requireLoggedDataForSae)
        }
    }

    // ── Service Delegates ─────────────────────────────────────────────────

    fun listCarsResource(): JsonObject = AgentProjectService.listCarsResource(this)
    fun project(args: JsonObject): JsonObject = AgentProjectService.project(this, args)
    internal fun diffDraft(): JsonObject = AgentProjectService.diffDraft(this)
    fun loadEcu(args: JsonObject): JsonObject = AgentProjectService.loadEcu(this, args)
    fun inspectMap(args: JsonObject): JsonObject = AgentMapWriteService.inspectMap(this, args)
    fun writeMap(args: JsonObject): JsonObject = AgentMapWriteService.writeMap(this, args)
    fun logs(args: JsonObject): JsonObject = AgentLogAndDynoService.logs(this, args)
    fun dyno(args: JsonObject): JsonObject = AgentLogAndDynoService.dyno(this, args)
    fun aggregateSets(args: JsonObject): JsonObject = AgentLogAndDynoService.aggregateSets(this, args)
    fun simulate(args: JsonObject): JsonObject = AgentSimulationAndExportService.simulate(this, args)
    fun export(args: JsonObject): JsonObject = AgentSimulationAndExportService.export(this, args)
    fun checksum(args: JsonObject): JsonObject = AgentChecksumService.checksum(this, args)

    internal fun commitOrPreviewBatch(
        primary: Pair<TableDefinition, Map3d>,
        currentPrimary: Map3d?,
        dryRun: Boolean,
        confirmSharedAxes: Boolean = true,
        postProcessSibling: ((TableDefinition, Map3d, Map3d) -> Map3d)? = null,
        complete: (List<Pair<TableDefinition, Map3d>>) -> List<Pair<TableDefinition, Map3d>> = { it },
    ): JsonObject = AgentMapWriteService.commitOrPreviewBatch(this, primary, currentPrimary, dryRun, confirmSharedAxes, postProcessSibling, complete)

    internal fun commitMultiTableBatch(
        writes: List<Pair<TableDefinition, Map3d>>,
        dryRun: Boolean,
        postProcessSibling: ((TableDefinition, Map3d, Map3d) -> Map3d)? = null,
    ): JsonObject = AgentMapWriteService.commitMultiTableBatch(this, writes, dryRun, postProcessSibling)

    internal fun summarizeMapDelta(before: Map3d?, after: Map3d): AgentMapWriteService.CellDeltaSummary =
        AgentMapWriteService.summarizeMapDelta(before, after)

    // ── Internal Shared Helpers ───────────────────────────────────────────

    internal fun writableDraftBin(): File? =
        activeDraft?.binFile?.takeIf { it.isFile }
            ?: standaloneDraftBin?.takeIf { it.isFile }

    internal fun findMap(name: String, addressHex: String? = null): Pair<TableDefinition, Map3d>? {
        fun isAxisView(def: TableDefinition): Boolean {
            val n = def.tableName.trim().lowercase(java.util.Locale.ROOT)
            val d = def.tableDescription.trim().lowercase(java.util.Locale.ROOT)
            return d == "x axis" || d == "y axis" ||
                n.startsWith("axis:") || n.endsWith(" axis") || n.contains(" addr")
        }
        // FZWWLRLN's description mentions KFZWWLNM: a map named by one symbol never answers for another.
        fun isOtherSymbol(tableName: String, query: String) =
            BOSCH_SYMBOL.matches(query.trim()) && BOSCH_SYMBOL.matches(tableName.trim()) &&
                !tableName.trim().equals(query.trim(), ignoreCase = true)
        val queryWantsAlias = queryWantsDisplayAlias(name)
        fun pickPreferred(candidates: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? {
            if (candidates.size <= 1 || queryWantsAlias) return candidates.firstOrNull()
            return candidates.firstOrNull { !isDisplayAlias(it.first) } ?: candidates.firstOrNull()
        }

        val primary = mapList.filterNot { isAxisView(it.first) }
        if (!addressHex.isNullOrBlank()) {
            val parsedAddr = addressHex.trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16)
                ?: throw IllegalArgumentException("Invalid address_hex: '$addressHex'")
            val atAddr = primary.filter { it.first.zAxis.address == parsedAddr }
                .ifEmpty { mapList.filter { it.first.zAxis.address == parsedAddr } }
            val byNameAtAddr = atAddr.filter { it.first.tableName.equals(name, ignoreCase = true) }.ifEmpty { atAddr }
            return pickPreferred(byNameAtAddr)
        }

        ecu.registry.EcuModules.forPlatform(platform).mapCatalog.resolveCanonicalMap(
            name = name,
            mapList = mapList,
            hack5120 = hack5120
        )?.let { return it }

        pickPreferred(primary.filter { it.first.tableName == name })
            ?.let { return it }
        pickPreferred(primary.filter { it.first.tableName.equals(name, ignoreCase = true) })
            ?.let { return it }
        pickPreferred(primary.filter { it.first.tableDescription.trim().equals(name, ignoreCase = true) })
            ?.let { return it }

        // A name left out of a CSV is answered only by a map that carries it, never by one that merely contains it.
        withheldMap(name)?.let { withheld ->
            val symbol = Regex.escape(withheld.name)
            val label = Regex("""^\s*$symbol\s*($|[(\[:]|-\s)""", RegexOption.IGNORE_CASE)
            val inParentheses = Regex("""\(\s*$symbol\s*\)""", RegexOption.IGNORE_CASE)
            return pickPreferred(primary.filter { (d, _) ->
                label.containsMatchIn(d.tableName) || inParentheses.containsMatchIn(d.tableName) ||
                    label.containsMatchIn(d.tableDescription)
            })
        }

        return pickPreferred(primary.filter {
                val desc = it.first.tableDescription.trimStart()
                desc.startsWith(name, ignoreCase = true) &&
                    (desc.length == name.length || (!desc[name.length].isLetterOrDigit() && desc[name.length] != '_'))
            })
            ?: pickPreferred(primary.filter { it.first.tableName.contains(name, ignoreCase = true) })
            ?: pickPreferred(primary.filter {
                it.first.tableDescription.contains(name, ignoreCase = true) && !isOtherSymbol(it.first.tableName, name)
            })
            ?: pickPreferred(mapList.filter { it.first.tableName == name })
            ?: pickPreferred(mapList.filter { it.first.tableName.equals(name, ignoreCase = true) })
    }

    internal fun hasMapAssignment(slot: CalibrationMapSlot): Boolean =
        mapAssignments()[slot.storageKey]?.assigned == true

    internal fun resolveMap(
        slot: CalibrationMapSlot?,
        explicitName: String? = null,
        addressHex: String? = null,
        vararg fallbackSymbols: String,
        reportUnavailable: Boolean = false,
    ): Pair<TableDefinition, Map3d>? {
        if (!explicitName.isNullOrBlank() || !addressHex.isNullOrBlank()) {
            return findMap(explicitName.orEmpty(), addressHex)
        }
        val assignment = slot?.let { mapAssignments()[it.storageKey] }
        if (assignment?.assigned != true) return fallbackSymbols.firstNotNullOfOrNull { findMap(it) }

        MapSlotResolver.resolve(assignment, mapList)?.let { return it }
        if (reportUnavailable) assignment.title?.let(::unavailableMap)?.let { throw it }
        return null
    }

    private fun unavailableMap(name: String): RuntimeException? {
        val excluded = excludedDefinitions.firstOrNull { name.equals(it.tableName, ignoreCase = true) }
        if (excluded != null) {
            val binary = resolvedPlatform?.effectiveMed17Binary ?: binaryPlatform
            ecuModule.calibrationStrategies?.platformWriteRefusal(binary, definitionTables, listOf(excluded))
                ?.let { return IllegalStateException(it) }
        }
        return withheldMap(name)?.let { mapNotFound(name) }
    }

    /** Null when the ignition page would open in single-map mode. */
    internal fun defaultKfzwSwitchMaps(kfmiop: Map3d?): List<Pair<TableDefinition, Map3d>>? {
        val caps = ecuModule.workflow.capabilities
        val car = activeCar()
        val refs = car?.let { otherRevisionDefinition(it)?.kfzwSwitchMaps ?: it.setup.kfzwSwitchMaps }.orEmpty()
        val scalar = kfmiop != null && kfmiop.xAxis.isEmpty() && kfmiop.yAxis.isEmpty()
        val useMultiSwitch = (caps.hasDs1FlexMapSwitch && scalar) ||
            (caps.hasMultiSwitchKfzw && !scalar && refs.isNotEmpty() && caps.defaultForceMultiSwitchKfzw)
        if (!useMultiSwitch) return null
        return refs.mapNotNull { ref ->
            MapSlotResolver.resolve(MapAssignment(ref.tableName, ref.tableDescription, ref.unit), mapList)
        }
    }

    internal fun missingMap(slot: CalibrationMapSlot, explicitTarget: String? = null): RuntimeException {
        val assignment = mapAssignments()[slot.storageKey]
        val name = explicitTarget?.takeUnless { it.isBlank() }
            ?: assignment?.title?.takeUnless { it.isBlank() }
            ?: assignment?.description?.takeUnless { it.isBlank() }
            ?: slot.name
        return unavailableMap(name) ?: mapNotFound(name)
    }

    /** Maps were read, or all of them were left out and a lookup can still say why. */
    internal val hasDefinitionsLoaded get() = mapList.isNotEmpty() || withheldMaps.isNotEmpty()

    private fun withheldMap(name: String) = withheldMaps.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    /** The answer for a map [findMap] does not find, with the reason if it was left out of a CSV. */
    internal fun mapNotFound(name: String): IllegalArgumentException {
        val withheld = withheldMap(name)
        val what = withheld?.let { "${it.name} (${it.reason})" } ?: name
        return IllegalArgumentException("Map not found: $what")
    }

    internal fun effectiveSettings(car: Car? = activeCar()): ConfigurationProfile? =
        car?.let { ProfileCatalog.effectiveSettingsFor(it, bundledProfiles, store.loadUserProfiles()) }

    internal fun currentLogHeaderConfig(): LogHeaderConfig = LogChannelCheck.headerConfigFor(effectiveSettings())

    internal fun ensureMe7LogMap(type: Me7LogParser.LogType): Map<Me7LogFileContract.Header, List<Double>> {
        if (type == Me7LogParser.LogType.OPTIMIZER && cachedMe7LogMap != null) return cachedMe7LogMap!!
        require(loadedLogFiles.isNotEmpty()) { "No ME7 log files loaded." }
        val parsed = Me7LogParser(currentLogHeaderConfig().me7).parseLogFiles(type, loadedLogFiles) { _, _ -> }
        if (type == Me7LogParser.LogType.OPTIMIZER) cachedMe7LogMap = parsed
        return parsed
    }

    /** Each loaded ME7 log on its own: Open Loop pairs every one with the wideband log recorded with it. */
    internal fun openLoopMe7Logs(): List<OpenLoopMe7Log> {
        require(loadedLogFiles.isNotEmpty()) { "No ME7 log files loaded." }
        return loadedLogFiles.map {
            OpenLoopMe7Log(it.path, it.name, Me7LogParser(currentLogHeaderConfig().me7).parseLogFile(Me7LogParser.LogType.OPEN_LOOP, it))
        }
    }

    internal fun ensureMed17LogMap(type: Med17LogParser.LogType): Map<data.contract.Med17LogFileContract.Header, List<Double>> {
        require(loadedLogFiles.isNotEmpty()) { "No MED17/DS1 log files loaded." }
        return Med17LogParser(currentLogHeaderConfig().med17).parseLogFiles(type, loadedLogFiles) { _, _ -> }
    }

    internal fun resetSessionState() {
        activeRevisionNumber = null
        activeDraft = null
        standaloneDraftBin = null
        baseBinFile = null
        activeBinFile = null
        definitionFile = null
        definitionFormat = null
        binaryPlatform = CalibrationPlatform.CANNOT_TELL
        resolvedModule = null
        resolvedPlatform = null
        definitionTables = emptyList()
        tableDefs = emptyList()
        excludedDefinitions = emptySet()
        loadedCarDefinitions = null
        joinedDefinitions = emptySet()
        axisFamilies = AxisFamilies.NONE
        mapList = emptyList()
        withheldMaps = emptyList()
        loadedLogFiles.clear()
        loadedAfrFiles.clear()
        logsPicked = false
        loadedLogTables = emptyList()
        cachedMe7LogMap = null
        cachedMed17LogMap = null
        pendingProposals.clear()
        latestDeltas.clear()
    }

    override fun close() {
        if (draftServiceLazy.isInitialized()) runCatching { draftService.close() }
        if (draftProjectsLazy.isInitialized()) runCatching { draftProjects.close() }
    }

    companion object {
        internal val bundledProfiles get() = ProfileCatalog.bundledProfiles

        private val DISPLAY_ALIAS_REGEX = Regex(
            """(?<![a-z])(psi|afr|bar|mbar|g/sec|g/s|cc/min)(?![a-z])""",
            RegexOption.IGNORE_CASE
        )

        internal fun isDisplayAlias(def: TableDefinition): Boolean =
            DISPLAY_ALIAS_REGEX.containsMatchIn("${def.tableName} ${def.tableDescription} ${def.zAxis.unit}")

        internal fun queryWantsDisplayAlias(query: String): Boolean =
            DISPLAY_ALIAS_REGEX.containsMatchIn(query)
    }
}
