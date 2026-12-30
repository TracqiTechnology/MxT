package domain.session

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftState
import data.project.draft.WriteTarget
import data.project.draft.changedMaps
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
import domain.port.CarLogLibraryRepository
import domain.port.DraftRepository
import domain.port.LogSessionRepository
import domain.port.CalibrationMapSlot.KFLDRL
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

sealed interface CarFlowClosing {
    val revision: Int
    data class Finish(override val revision: Int) : CarFlowClosing
    data class ImportLogs(override val revision: Int) : CarFlowClosing
}

data class CarFlow(
    val stops: Map<FlowStop, StepStatus> = emptyMap(),
    val settled: Boolean = false,
    internal val source: List<Any?>? = null,
    val closing: CarFlowClosing? = null,
    val card: CarCardState? = null,
    internal val cardMetadata: CarCardMetadata? = null,
    internal val context: CarContext? = null,
) {
    fun status(step: CalibrationStepId): StepStatus = aggregate(stops.filterKeys { it.step == step }.values)

    fun status(steps: Collection<CalibrationStepId>): StepStatus =
        aggregate(stops.filterKeys { it.step in steps }.values)

    companion object {
        fun aggregate(statuses: Collection<StepStatus>): StepStatus = when {
            StepStatus.READY in statuses -> StepStatus.READY
            StepStatus.DONE in statuses -> StepStatus.DONE
            else -> StepStatus.NONE
        }
    }
}

/** A scan belongs to the car session, even while no calibration screen is mounted. */
class CarFlowService(
    private val session: CarSession,
    private val projects: AppProjectRepository,
    private val drafts: DraftRepository,
    private val logLibrary: CarLogLibraryRepository,
    private val logSelection: FlowLogSelection,
    private val scanLogs: LogSessionRepository,
    /** Null takes the catalogue of the car's family. */
    probes: List<StepProbe>? = null,
    /** What was typed on the MAF page and written, which its dot does not offer to overwrite. */
    private val mafTyped: MafTypedCells = MafTypedCells(),
    private val carCheck: CarCheckService? = null,
) {
    private val probesByStep = (probes ?: calibrationStepProbes(session.ecuModule.workflow, mafTyped))
        .groupBy { it.stop.step }
    private val started = AtomicBoolean()
    private val cache = mutableMapOf<FlowStop, CachedReady>()
    private var draftDiff: Pair<DraftDiffKey, Set<String>?>? = null
    private val _state = MutableStateFlow(CarFlow())
    val state: StateFlow<CarFlow> = _state.asStateFlow()

    /** Start after the shell's first frame. Opening a car is independent of the scan. */
    fun start() {
        val id = session.context.carId ?: return
        if (!started.compareAndSet(false, true)) return
        carCheck?.start()
        // collectLatest cancels and joins the previous scan before starting the next one.
        session.scope.launch(session.dispatchers.default) {
            combine(scanTriggers(id)) { Unit }.collectLatest {
                _state.value = CarFlow()
                val car = projects.openCar.value?.takeIf { it.id == id } ?: return@collectLatest
                val flow = scan(car)
                currentCoroutineContext().ensureActive()
                if (projects.openCar.value?.id == id) _state.value = flow
            }
        }
    }

    private fun scanTriggers(id: String): List<Flow<Any?>> = with(session) {
        listOf(
            projects.openCar.map { it?.takeIf { car -> car.id == id }?.flowIdentity() }.distinctUntilChanged(),
            calibration.state,
            workspace.state.map {
                listOf(it.binFile, it.revisions, it.openDraft, it.logHeaders, it.med17LogHeaders)
            }.distinctUntilChanged(),
            binWriter.commitCount, binWriter.writeTargetFlow, drafts.version, logLibrary.changes,
            settings.primaryFuelingSettings, settings.dualInjectionSettings, settings.hardware,
            settings.closedLoopSettings, settings.openLoopSettings, settings.fuelTrimSettings,
            settings.optimizerSettings, settings.kfmiopSettings, settings.plsolSettings,
            settings.plsolModelSettings, settings.feedForward, settings.hack5120,
            settings.wdkugdnLogHeaders, settings.mlhfmHousingByCurve, logs.manualOffsets, mafTyped.record,
        )
    }

    private suspend fun scan(car: Car): CarFlow {
        val calibration = session.calibration.state.value
        if (!calibration.binLoaded || calibration.isReading || calibration.isRereadPending ||
            calibration.binParseError != null || calibration.tables.isEmpty()
        ) return CarFlow()

        val draftCar = DraftCar(car.id, projects.carDir(car.id))
        val draftState = withContext(session.dispatchers.io) { drafts.stateOf(draftCar) }
        val draft = (draftState as? DraftState.Open)?.draft
        val target = session.binWriter.resolveWriteTarget()
        val bin = calibration.binFile ?: return CarFlow()
        if (draft != null && draft.binFile.absoluteFile != bin.absoluteFile) return CarFlow()
        if (target is WriteTarget.ToDraft && target.draft != draft) return CarFlow()
        val inputs = StepInputs(car, calibration, session.workspace.state.value, draft, target, scanLogs, session, logSelection)
        val workflow = session.ecuModule.workflow
        val changedMaps = if (draft == null) emptySet() else changedMaps(draftCar, draft, inputs)
        val loadModelMaps = listOf(CalibrationStepId.VE_MODEL, CalibrationStepId.DISPLACEMENT).flatMap { step ->
            if (workflow.calibrationGroups.any { step in it.steps } && workflow.offersStep(step, inputs.tables)) {
                probesByStep[step].orEmpty().flatMap { it.maps(inputs) }
            } else emptyList()
        }
        val loadModelChanged = loadModelMaps.isNotEmpty() && if (draft != null) {
            loadModelMaps.any { it.tableName in changedMaps.orEmpty() }
        } else {
            finishedLoadModelChanged(inputs, loadModelMaps)
        }
        val byDefinition = inputs.tables.toMap()
        fun ownedTable(definition: TableDefinition) = byDefinition[definition] ?:
            listOfNotNull(definition.xAxis, definition.yAxis).firstNotNullOfOrNull { axis ->
                calibration.axisFamilies.on(axis).maps.firstOrNull { it.definition == definition }?.map
            }
        val stops = linkedMapOf<FlowStop, StepStatus>()
        for (group in workflow.calibrationGroups) {
            for (step in group.steps) {
                if (!workflow.offersStep(step, inputs.tables)) continue
                val probes = probesByStep[step].orEmpty()
                val settingsPage = workflow.settingsPages.firstOrNull { it.step == step }
                if (probes.isEmpty()) stops[FlowStop(step)] = StepStatus.NONE
                for (probe in probes) {
                    currentCoroutineContext().ensureActive()
                    if (!probe.offered(inputs)) continue
                    val maps = probe.maps(inputs)
                    val done = if (settingsPage == null) {
                        maps.any { it.tableName in changedMaps.orEmpty() }
                    } else {
                        changedMaps.orEmpty().any { it.startsWith("${settingsPage.title}: ") }
                    }
                    val canOffer = !workflow.isQuiet(probe.stop) ||
                        (probe.stop.step == CalibrationStepId.ALPHA_N && loadModelChanged)
                    val ready = changedMaps != null && target !is WriteTarget.Refused &&
                        canOffer && isReady(probe, inputs, maps.mapNotNull { def ->
                            ownedTable(def)?.let { def to it }
                        }, byDefinition, bin)
                    stops[probe.stop] = when {
                        ready -> StepStatus.READY
                        done -> StepStatus.DONE
                        else -> StepStatus.NONE
                    }
                }
            }
        }
        val (metadata, run) = if (changedMaps != null && !inputs.waitingForLogs) withContext(session.dispatchers.io) {
            val listing = logLibrary.listCarCached(car)
            if (listing.unread.isNotEmpty()) return@withContext null to null
            val metadata = CarCardMetadata.read(car, draftState, listing)
            val run = if (draft != null) inputs.map(KFLDRL)?.let {
                inputs.boostRevision(inputs.boostRevisionReader(it))
            } else null
            metadata to run
        } else null to null
        val settled = metadata != null
        val closing = if (settled && StepStatus.READY !in stops.values) {
            when {
                draft != null && target is WriteTarget.ToDraft && !changedMaps.isNullOrEmpty() ->
                    CarFlowClosing.Finish(draft.number)
                metadata?.waitingRevision != null -> CarFlowClosing.ImportLogs(metadata.waitingRevision)
                else -> null
            }
        } else null
        val card = metadata?.let { scannedCardState(it, stops.values, changedMaps.orEmpty(), run) }
        return CarFlow(stops, settled, car.flowIdentity(), closing, card, metadata, session.context)
    }

    private suspend fun finishedLoadModelChanged(inputs: StepInputs, definitions: List<TableDefinition>): Boolean {
        val revision = inputs.car.latestRevision ?: return false
        val parent = revision.parent ?: return false
        val current = inputs.revisionBin(revision.number) ?: return false
        val base = inputs.revisionBin(parent) ?: return false
        if (current.absoluteFile != inputs.calibration.binFile?.absoluteFile) return false
        if (inputs.workspace.revisions.any { it.number == parent && !it.hasOpenDefinition }) return false
        return withContext(session.dispatchers.io) {
            try {
                changedMaps(base.readBytes(), current.readBytes(), definitions).isNotEmpty()
            } catch (_: java.io.IOException) {
                false
            }
        }
    }

    private suspend fun changedMaps(car: DraftCar, draft: Draft, inputs: StepInputs): Set<String>? {
        val definitions = inputs.calibration.definitionsInBin
        val key = DraftDiffKey(draft, session.binWriter.commitCount.value, definitions)
        draftDiff?.takeIf { it.first == key }?.let { return it.second }
        val changed = withContext(session.dispatchers.io) { drafts.changedMaps(car, definitions)?.toSet() }
        draftDiff = key to changed
        return changed
    }

    private suspend fun isReady(
        probe: StepProbe,
        inputs: StepInputs,
        owned: List<FlowTable>,
        targetTables: Map<TableDefinition, domain.math.map.Map3d>,
        bin: File,
    ): Boolean = try {
        val (prepared, logFiles) = inputs.withRequestedFiles { probe.prepare(inputs) }
        if (prepared == null || owned.isEmpty()) {
            cache.remove(probe.stop)
            false
        } else {
            val key = ProposalKey(owned, prepared.inputs)
            val cached = cache[probe.stop]
            if (cached?.key == key) cached.ready else holdingOpen(logFiles) { allOpened ->
                fun currentTable(definition: TableDefinition) = targetTables[definition] ?:
                    owned.firstOrNull { it.first == definition }?.second
                val proposal = prepared.calculate().orEmpty()
                val differs = proposal.isNotEmpty() && proposal.all { currentTable(it.first) != null } &&
                    proposal.any { (definition, values) ->
                        changesStoredCells(session.binWriter, definition, checkNotNull(currentTable(definition)), values)
                    }
                // The codec describes round trips and intentionally falls back to the input on overflow.
                // A differing number alone does not prove the writer could accept this batch.
                if (differs) withContext(session.dispatchers.io) { session.binWriter.checkBatch(bin, proposal) }
                currentCoroutineContext().ensureActive()
                // A locked log is left out of the answer, and unlocking it changes nothing the key holds.
                if (allOpened) cache[probe.stop] = CachedReady(key, differs) else cache.remove(probe.stop)
                differs
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (refusal: RuntimeException) {
        logger.log(Level.FINE, "Calibration proposal was refused for ${probe.stop}", refusal)
        false
    } catch (failure: java.io.IOException) {
        logger.log(Level.FINE, "Calibration proposal could not be read for ${probe.stop}", failure)
        false
    }

    private data class DraftDiffKey(val draft: Draft, val commit: Long, val definitions: List<TableDefinition>)
    private data class ProposalKey(val maps: List<FlowTable>, val settingsAndLogs: List<Any?>)
    private data class CachedReady(val key: ProposalKey, val ready: Boolean)

    private companion object {
        val logger: Logger = Logger.getLogger(CarFlowService::class.java.name)
    }
}

internal fun EcuWorkflowDescriptor.isQuiet(stop: FlowStop): Boolean =
    quietStops[stop.step]?.let { it.isEmpty() || stop.view in it } == true ||
        settingsPages.any { it.step == stop.step && it.quiet }

/** The parts of a saved car that can change the calibration or the tool log selection. */
fun Car.flowIdentity(): List<Any?> = listOf(
    family, workingBin, definitions, definitionLibrary, profileName, profileSource, setup, revisions,
    activeRevision, hack5120, draftHack5120, logRange, manualMarkThroughRevision,
)

fun changesStoredCell(writer: BinWriteGateway, axis: AxisDefinition, current: Double, proposed: Double): Boolean =
    writer.storedValue(axis, proposed) != current

fun changesStoredCells(
    writer: BinWriteGateway,
    definition: TableDefinition,
    current: domain.math.map.Map3d,
    proposed: domain.math.map.Map3d,
): Boolean {
    fun changed(axis: AxisDefinition?, before: Array<Double>, after: Array<Double>): Boolean =
        axis != null && after.isNotEmpty() && (before.size != after.size ||
            after.indices.any { changesStoredCell(writer, axis, before[it], after[it]) })

    return (proposed.zAxis.isNotEmpty() && (current.zAxis.size != proposed.zAxis.size ||
        proposed.zAxis.indices.any { changed(definition.zAxis, current.zAxis[it], proposed.zAxis[it]) })) ||
        changed(definition.xAxis?.takeUnless { it.isVirtual }, current.xAxis, proposed.xAxis) ||
        changed(definition.yAxis?.takeUnless { it.isVirtual }, current.yAxis, proposed.yAxis)
}
