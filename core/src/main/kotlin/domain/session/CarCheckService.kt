package domain.session

import data.parser.xdf.TableDefinition
import data.profile.MapDefinitionRef
import data.profile.ProfileCatalog
import data.project.Car
import data.project.CarDefinitions
import data.project.MapAssignment
import data.project.draft.DraftCar
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import domain.model.boostrequest.namesSymbol
import domain.model.calibration.MapSlotResolver
import domain.model.carcheck.CarCheckResult
import domain.model.carcheck.MapWriteBack
import domain.model.carcheck.SetupMapEntry
import domain.model.carcheck.SetupMapInventory
import domain.model.carcheck.SetupRows
import domain.model.carcheck.checkCarSteps
import domain.model.me7settings.Me7Settings
import domain.model.optimizer.KfurlSolver
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

@ConsistentCopyVisibility
data class CarCheckState internal constructor(
    val missingSteps: Set<CalibrationStepId> = emptySet(),
    val failedSteps: Set<CalibrationStepId> = emptySet(),
    val mapsByStep: Map<CalibrationStepId, List<TableDefinition>> = emptyMap(),
    val setupMaps: SetupMapInventory? = null,
    val result: CarCheckResult? = null,
    internal val source: CarCheckSource?,
) {
    constructor() : this(source = null)

    fun failuresFor(step: CalibrationStepId): List<Pair<TableDefinition, String>> {
        val checked = result as? CarCheckResult.Checked ?: return emptyList()
        return mapsByStep[step].orEmpty().mapNotNull { definition ->
            (checked.maps[definition] as? MapWriteBack.Failed)?.let { definition to it.reason }
        }
    }
}

internal data class CarCheckSource(
    val carId: String,
    val bin: File?,
    val definitions: CarDefinitions,
    val library: List<CarDefinitions>,
    val slots: Map<String, MapAssignment>,
    val switchMaps: List<MapDefinitionRef>,
    val profileName: String?,
    val profileSource: String?,
) {
    fun sameFilePair(other: CarCheckSource): Boolean =
        carId == other.carId && bin == other.bin && definitions == other.definitions && library == other.library
}

private fun Car.checkSource(firstDraft: FirstDraftWrite?): CarCheckSource {
    val working = workingBin?.let(::File)?.absoluteFile
    val parent = firstDraft?.takeIf { it.draft.carId == id && it.draft.binFile.absoluteFile == working }?.source
    return CarCheckSource(
        id, parent?.absoluteFile ?: working, definitions, definitionLibrary.map { it.definitions },
        setup.maps, setup.kfzwSwitchMaps, profileName, profileSource,
    )
}

/** Map ownership and copy verification belong to the current car scope. */
class CarCheckService(
    private val session: CarSession,
    private val projects: AppProjectRepository,
    private val history: CarFlowHistory? = null,
    private val writeBack: suspend (File, List<List<TableDefinition>>, BinWriteGateway) -> CarCheckResult =
        { bin, steps, writer -> checkCarSteps(bin, steps, writer) },
) {
    private val workflow = session.ecuModule.workflow
    private val probes = calibrationStepProbes(workflow).groupBy { it.stop.step }
    private val started = AtomicBoolean()
    private var lastKey: Key? = null
    private val _state = MutableStateFlow(CarCheckState())
    val state = _state.asStateFlow()

    fun start() {
        val carId = session.context.carId ?: return
        if (!started.compareAndSet(false, true)) return
        history?.attachCheck(this)
        session.scope.coroutineContext[Job]?.invokeOnCompletion { history?.detachCheck(this) }
        session.scope.launch(session.dispatchers.io) {
            combine(projects.openCar, session.calibration.state, session.workspace.state, ::Inputs)
                .map { input -> input.request(carId) }
                .distinctUntilChangedBy { it?.key }
                .collectLatest { request ->
                    if (request == null) {
                        _state.value = CarCheckState()
                    } else {
                        try {
                            scan(request)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            currentCoroutineContext().ensureActive()
                            logger.log(Level.FINE, "Calibration check could not complete", failure)
                            _state.value = CarCheckState(
                                result = CarCheckResult.Unavailable("The BIN and definition could not be checked."),
                                source = request.key.source,
                            )
                        }
                    }
                }
        }
    }

    fun visibleState(car: Car?, calibration: CalibrationState, state: CarCheckState): CarCheckState {
        val current = car?.checkSource(calibration.firstDraftWrite ?: session.binWriter.lastFirstDraftWrite)
        if (!session.scope.isActive || current == null || state.source?.sameFilePair(current) != true ||
            (state.mapsByStep.isNotEmpty() && calibration.tables.isEmpty())
        ) return CarCheckState()
        // Keep the rail stable while a changed slot is being scanned. Setup's count
        // must belong to the same assignments as its picker rows.
        return if (state.source == current) state else state.copy(setupMaps = null)
    }

    private data class Inputs(val car: Car?, val calibration: CalibrationState, val workspace: ProjectWorkspaceState)

    private data class FileStamp(val file: File, val size: Long, val modified: Long) {
        constructor(file: File) : this(file, file.length(), file.lastModified())
    }

    private data class Key(
        val source: CarCheckSource,
        val files: List<FileStamp>,
        val loading: Boolean,
        val missingBin: Boolean,
        val parseError: Boolean,
        val publishedDefinitions: List<TableDefinition>,
    )

    private data class Request(val key: Key, val car: Car, val calibration: CalibrationState, val workspace: ProjectWorkspaceState)

    private fun Inputs.request(carId: String): Request? {
        val current = car?.takeIf { it.id == carId && workspace.openCarId == carId } ?: return null
        val firstDraft = calibration.firstDraftWrite ?: session.binWriter.lastFirstDraftWrite
        val source = current.checkSource(firstDraft)
        val working = current.workingBin?.let(::File)?.absoluteFile
        val missing = working?.isFile != true
        val firstWriteMove = firstDraft?.draft?.binFile?.absoluteFile == working &&
            firstDraft?.source?.absoluteFile == calibration.binFile?.absoluteFile
        val wrongBin = calibration.binFile?.absoluteFile != working && !firstWriteMove
        val xdf = current.definitions.xdf?.let(::File)?.takeIf { it.isFile }
        val wrongXdf = xdf != null && xdf.absoluteFile != calibration.xdfSource?.absoluteFile &&
            calibration.xdfParseError == null
        // An ordinary draft commit keeps both the definitions and the result visible. The first
        // write's move from parent to draft is also the same input for this check.
        val loading = !missing && (wrongBin || wrongXdf || calibration.tables.isEmpty() && calibration.isReading)
        val files = (listOf(source.definitions) + source.library).flatMap {
            listOfNotNull(it.xdf, it.kp, it.a2l, it.winOlsCsv)
        }.distinct().map { FileStamp(File(it)) }
        val draftCar = DraftCar(carId, projects.carDir(carId))
        val binStamp = source.bin?.takeUnless(draftCar::isDraftBin)
        return Request(
            Key(source, files + listOfNotNull(binStamp?.let(::FileStamp)), loading, missing,
                calibration.binParseError != null, calibration.tableDefinitions),
            current, calibration, workspace,
        )
    }

    private suspend fun scan(request: Request) {
        val key = request.key
        val source = key.source
        val calibration = request.calibration
        if (key.missingBin || key.parseError) {
            val reason = if (key.missingBin) "No readable BIN is loaded." else "The BIN could not be read."
            _state.value = CarCheckState(result = CarCheckResult.Unavailable(reason), source = source)
            return
        }
        if (key.loading || calibration.tables.isEmpty()) {
            _state.value = CarCheckState(source = source)
            return
        }
        val bin = calibration.binFile ?: return
        val previous = _state.value.takeIf { previous ->
            previous.source?.sameFilePair(source) == true &&
                lastKey?.files == key.files && lastKey?.publishedDefinitions == key.publishedDefinitions
        }
        lastKey = key
        val workspace = request.workspace
        val bundled = workspace.defaultProfiles.firstOrNull { it.ecuPlatform == workflow.platform.name }
        val profile = request.car.profileFrom(workspace.defaultProfiles, workspace.userProfiles)
        val fallbackSlots = listOfNotNull(bundled, profile).distinct().fold(emptyMap<String, MapAssignment>()) { maps, next ->
            maps + ProfileCatalog.resolveProfileMaps(next, calibration.definitionsInBin).resolvedMaps
        }
        val slots = fallbackSlots + source.slots.filterValues { it.assigned }
        val inputs = stepInputs(request, calibration, slots)
        val listed = workflow.calibrationGroups.flatMap { it.steps }
        val declared = listed.associateWith { probes[it].orEmpty() }
        val availability = availability(declared, inputs)
        val maps = stepMaps(availability)
        val mapDependent = mapDependent(declared, availability)
        val offered = maps.filterKeys { workflow.offersStep(it, inputs.tables) }
        val owned = offered.values.flatten().distinct()
        // Setup lists the same rows whatever is chosen, so they are read with the bundled profiles' maps alone. A
        // platform's variants name their maps differently; where two find a slot's map, the first profile's is it.
        val bundledSlots = workspace.defaultProfiles.filter { it.ecuPlatform == workflow.platform.name }.asReversed()
            .fold(emptyMap<String, MapAssignment>()) { maps, next ->
                maps + ProfileCatalog.resolveProfileMaps(next, calibration.definitionsInBin).resolvedMaps
            }
        val rows = setupRows(stepInputs(request, calibration, bundledSlots), declared)
        // A map that only a Setup row holds is checked too. It belongs to no step, so it never moves the rail.
        val setupOnly = rows.maps - owned.toSet()
        val targets = offered.values.toList() + listOfNotNull(setupOnly.takeIf { it.isNotEmpty() })
        val previousChecked = (previous?.result as? CarCheckResult.Checked)
            ?.takeIf { it.maps.keys == targets.flatten().toSet() }
        val missingSteps = mapDependent.filterTo(linkedSetOf()) { maps.getValue(it).isEmpty() }
        val unchosen = unchosenCandidates(inputs, rows.picks, declared.filterKeys(offered::containsKey), owned)
        val beforeCheck = CarCheckState(
            missingSteps = missingSteps,
            mapsByStep = maps,
            source = source,
        )
        fun withResult(result: CarCheckResult): CarCheckState {
            val checked = result as? CarCheckResult.Checked
            val allFailed = checked != null && owned.isNotEmpty() &&
                owned.none { checked.maps[it] == MapWriteBack.WrittenBack }
            return beforeCheck.copy(
                missingSteps = if (checked == null || allFailed) emptySet() else missingSteps,
                failedSteps = if (checked == null || allFailed) emptySet()
                else failedSteps(mapDependent, maps, checked, unchosen),
                setupMaps = checked?.let(rows::checked),
                result = result,
            )
        }
        if (previousChecked != null) {
            _state.value = withResult(previousChecked)
            return
        }
        _state.value = beforeCheck
        val result = writeBack(bin, targets, session.binWriter)
        currentCoroutineContext().ensureActive()
        _state.value = withResult(result)
    }

    private fun stepInputs(request: Request, calibration: CalibrationState, slots: Map<String, MapAssignment>) =
        StepInputs(
            request.car, calibration, request.workspace, null, WriteTarget.Refused("BIN check"),
            session.logs, session, FlowLogSelection { _, _ -> FlowLogs(emptyList()) },
            resolveSlot = { slot -> MapSlotResolver.resolve(slots[slot.storageKey], calibration.tables) },
            selectedMaps = slots,
        )

    private fun availability(
        declared: Map<CalibrationStepId, List<StepProbe>>,
        inputs: StepInputs,
    ): Map<CalibrationStepId, List<StepMapAvailability>> =
        declared.mapValues { (_, owners) -> owners.map { it.inspectMaps(inputs) } }

    private fun stepMaps(availability: Map<CalibrationStepId, List<StepMapAvailability>>) =
        availability.mapValues { (_, entries) -> entries.flatMap { it.maps }.distinct() }

    private fun mapDependent(
        declared: Map<CalibrationStepId, List<StepProbe>>,
        availability: Map<CalibrationStepId, List<StepMapAvailability>>,
    ): Set<CalibrationStepId> = declared.filter { (step, owners) ->
        owners.isNotEmpty() && owners.all { it.requiresMap } && availability.getValue(step).none { it.holdsUnusable }
    }.keys

    private fun setupSlots() = session.workspace.setupSlots(workflow.platform).mapNotNull { descriptor ->
        CalibrationMapSlot.fromStorageKey(descriptor.slotId)?.let { it to descriptor }
    }

    /** [bundled] reads the slots from the bundled profiles alone; the picks hold what the car has chosen. */
    private fun setupRows(bundled: StepInputs, declared: Map<CalibrationStepId, List<StepProbe>>): SetupRows {
        val offered = declared.filterKeys { workflow.offersStep(it, bundled.tables) }
        val availability = availability(offered, bundled)
        val maps = stepMaps(availability)
        val missingSteps = mapDependent(offered, availability).filterTo(linkedSetOf()) { maps.getValue(it).isEmpty() }
        val stepMaps = maps.values.flatten().distinct()
        val slots = setupSlots()
        val kfurl = listOf(CalibrationMapSlot.KFURL to "KFURL").takeIf {
            CalibrationStepId.VE_MODEL in offered && KfurlSolver.kfurlCandidates(bundled.tables).size > 1
        }.orEmpty()
        val picks = (slots.map { (slot, descriptor) -> slot to descriptor.title } + kfurl).map { (slot, title) ->
            val chosen = MapSlotResolver.resolve(bundled.car.setup.maps[slot.storageKey], bundled.tables)?.first
            SetupMapEntry(title, slot, chosen)
        }
        // Each picker row stands for one map of the steps', whichever the car has chosen.
        val pageNames = pageNames(offered)
        val claimed = picks.mapNotNullTo(HashSet()) { bundled.map(checkNotNull(it.slot))?.first }
        val recommended = slots.associate { (slot, descriptor) -> slot to descriptor.recommendedPredicate }
        for (pick in picks) {
            val slot = checkNotNull(pick.slot)
            if (bundled.map(slot) != null) continue
            val found = namedFor(slot, pageNames, stepMaps, claimed)
                ?: recommended[slot]?.let { predicate -> stepMaps.firstOrNull { it !in claimed && predicate(it) } }
            found?.let(claimed::add)
        }
        val calibration = bundled.calibration
        val namesOutsidePlate = calibration.withheldDefinitions.map { it.name } +
            workflow.settingsPages.flatMap { page ->
                val found = Me7Settings.resolve(calibration.definitionsInBin, page).keys
                page.names.filterNot(found::contains)
            }
        val pickedSlots = picks.mapTo(HashSet()) { it.slot }
        val knownNames = picks.flatMap { listOf(it.title) + it.slot?.profileKeys.orEmpty() } + namesOutsidePlate
        val missingNames = offered.filterKeys { it in missingSteps }.values.flatten()
            .flatMap { it.missingMapNames }
            .filterNot { name -> name.slot in pickedSlots || knownNames.any { it.equals(name.label, ignoreCase = true) } }
            .map { it.label }
        return SetupRows(picks, missingNames, stepMaps.filterNot(claimed::contains))
    }

    private fun pageNames(offered: Map<CalibrationStepId, List<StepProbe>>) =
        offered.values.flatten().flatMap { it.missingMapNames }.groupBy { it.slot }

    private fun namedFor(
        slot: CalibrationMapSlot,
        pageNames: Map<CalibrationMapSlot?, List<StepMapName>>,
        maps: List<TableDefinition>,
        taken: Set<TableDefinition>,
    ): TableDefinition? = (pageNames[slot].orEmpty().map { it.label } + slot.profileKeys).firstNotNullOfOrNull { name ->
        val symbol = name.uppercase(Locale.ROOT)
        maps.firstOrNull { definition ->
            definition !in taken && (namesSymbol(definition.tableName, symbol) ||
                definition.tableDescription.substringBefore(' ').equals(symbol, ignoreCase = true))
        }
    }

    /**
     * Discovery can keep a step available before the tuner assigns a map. That candidate belongs to its unchosen
     * slot, so a refusal of it takes no step off the rail.
     */
    private fun unchosenCandidates(
        inputs: StepInputs,
        picks: List<SetupMapEntry>,
        offered: Map<CalibrationStepId, List<StepProbe>>,
        owned: List<TableDefinition>,
    ): Set<TableDefinition> {
        val selected = picks.mapNotNullTo(HashSet()) { it.definition }
        val pageNames = pageNames(offered)
        return picks.filter { it.definition == null }.mapNotNullTo(HashSet()) { pick ->
            val slot = checkNotNull(pick.slot)
            (inputs.map(slot)?.first ?: namedFor(slot, pageNames, owned, selected))?.takeUnless { it in selected }
        }
    }

    private fun failedSteps(
        mapDependent: Set<CalibrationStepId>,
        maps: Map<CalibrationStepId, List<TableDefinition>>,
        checked: CarCheckResult.Checked,
        unchosen: Set<TableDefinition>,
    ): Set<CalibrationStepId> = mapDependent.filterTo(linkedSetOf()) { step ->
        val owned = maps.getValue(step)
        owned.isNotEmpty() && owned.all { it !in unchosen && checked.maps[it] is MapWriteBack.Failed }
    }

    private companion object {
        val logger: Logger = Logger.getLogger(CarCheckService::class.java.name)
    }
}
