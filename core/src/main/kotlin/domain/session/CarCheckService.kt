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
import domain.model.calibration.MapSlotResolver
import domain.model.carcheck.CarCheckResult
import domain.model.carcheck.MapWriteBack
import domain.model.carcheck.checkCarSteps
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

@ConsistentCopyVisibility
data class CarCheckState internal constructor(
    val missingSteps: Set<CalibrationStepId> = emptySet(),
    val failedSteps: Set<CalibrationStepId> = emptySet(),
    val mapsByStep: Map<CalibrationStepId, List<TableDefinition>> = emptyMap(),
    val missingMapsByStep: Map<CalibrationStepId, List<StepMapName>> = emptyMap(),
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

    fun visibleState(car: Car?, calibration: CalibrationState, state: CarCheckState): CarCheckState =
        state.takeIf {
            val current = car?.checkSource(calibration.firstDraftWrite ?: session.binWriter.lastFirstDraftWrite)
            session.scope.isActive && current != null && it.source?.sameFilePair(current) == true &&
                (it.mapsByStep.isEmpty() || calibration.tables.isNotEmpty())
        } ?: CarCheckState()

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
        val inputs = StepInputs(
            request.car, calibration, request.workspace, null, WriteTarget.Refused("BIN check"),
            session.logs, session, FlowLogSelection { _, _ -> FlowLogs(emptyList()) },
            resolveSlot = { slot -> MapSlotResolver.resolve(slots[slot.storageKey], calibration.tables) },
            selectedMaps = slots,
        )
        val listed = workflow.calibrationGroups.flatMap { it.steps }
        val declared = listed.associateWith { probes[it].orEmpty() }
        val availability = declared.mapValues { (_, owners) -> owners.map { it.inspectMaps(inputs) } }
        val maps = availability.mapValues { (_, entries) -> entries.flatMap { it.maps }.distinct() }
        val mapDependent = declared.filter { (step, owners) ->
            owners.isNotEmpty() && owners.all { it.requiresMap } && availability.getValue(step).none { it.holdsUnusable }
        }.keys
        val offered = maps.filterKeys { workflow.offersStep(it, inputs.tables) }
        val targets = offered.values.toList()
        val previousChecked = (previous?.result as? CarCheckResult.Checked)
            ?.takeIf { it.maps.keys == targets.flatten().toSet() }
        val missingSteps = mapDependent.filterTo(linkedSetOf()) { maps.getValue(it).isEmpty() }
        val beforeCheck = CarCheckState(
            missingSteps = if (previousChecked?.allMapsFailed == true) emptySet() else missingSteps,
            failedSteps = failedSteps(mapDependent, maps, previousChecked),
            mapsByStep = maps,
            missingMapsByStep = missingSteps.filter { it in offered }.associateWith { step ->
                declared.getValue(step).flatMap { it.missingMapNames }.distinct()
            },
            result = previousChecked,
            source = source,
        )
        _state.value = beforeCheck
        val result = previousChecked ?: writeBack(bin, targets, session.binWriter)
        currentCoroutineContext().ensureActive()
        val checked = result as? CarCheckResult.Checked
        _state.value = beforeCheck.copy(
            missingSteps = if (checked == null || checked.allMapsFailed) emptySet() else missingSteps,
            failedSteps = failedSteps(mapDependent, maps, checked),
            result = result,
        )
    }

    private val CarCheckResult.Checked.allMapsFailed: Boolean
        get() = maps.isNotEmpty() && writtenBack == 0

    private fun failedSteps(
        mapDependent: Set<CalibrationStepId>,
        maps: Map<CalibrationStepId, List<TableDefinition>>,
        checked: CarCheckResult.Checked?,
    ): Set<CalibrationStepId> =
        if (checked == null || checked.allMapsFailed) emptySet() else mapDependent.filterTo(linkedSetOf()) { step ->
            val owned = maps.getValue(step)
            owned.isNotEmpty() && owned.all { checked.maps[it] is MapWriteBack.Failed }
        }

    private companion object {
        val logger: Logger = Logger.getLogger(CarCheckService::class.java.name)
    }
}
