package domain.session

import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.MapAssignment
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.LogSessionRepository
import domain.port.ProjectWorkspaceState
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import java.io.File

data class FlowStop(val step: CalibrationStepId, val view: String? = null)

enum class StepStatus { NONE, READY, DONE }

typealias FlowTable = Pair<TableDefinition, Map3d>

data class FlowLog(val id: String, val revision: Int, val file: File) {
    fun cacheKey(): List<Any> = listOf(id, revision, file, file.lastModified(), file.length())
}

data class FlowLogs(
    val logs: List<FlowLog>,
    val referenceRevision: Int? = null,
    val sameFuelRevisions: Set<Int> = emptySet(),
    val pending: Boolean = false,
    val availableRevisions: Set<Int> = emptySet(),
    val matchingCorrectionParent: Int? = null,
    val pidOptimizerBlocked: Boolean = false,
    /** The user ticked these logs by hand, so the page calculates from them whatever revision they are of. */
    val customised: Boolean = false,
)

fun interface FlowLogSelection {
    fun select(car: Car, tool: String): FlowLogs
}

/** Settings, log identities and additional input maps used by this specific calculation. */
class StepProposal(
    val inputs: List<Any?>,
    val calculate: suspend () -> List<FlowTable>?,
)

/** A read-only view of one scan. The selection resolver is shared with the pages at wiring time. */
class StepInputs internal constructor(
    val car: Car,
    val calibration: CalibrationState,
    val workspace: ProjectWorkspaceState,
    val draft: Draft?,
    val target: WriteTarget,
    val logReader: LogSessionRepository,
    internal val session: CarSession,
    private val logSelection: FlowLogSelection,
    private val resolveSlot: ((CalibrationMapSlot) -> FlowTable?)? = null,
    val selectedMaps: Map<String, MapAssignment> = session.calibration.selectedMapAssignments(),
) {
    private val selections = mutableMapOf<String, FlowLogs>()
    internal val boostReaders = mutableMapOf<FlowTable, BoostRevisionReader>()
    val tables: List<FlowTable> get() = calibration.tables
    internal val waitingForLogs: Boolean get() = selections.values.any { it.pending }

    fun map(slot: CalibrationMapSlot): FlowTable? =
        if (resolveSlot == null) session.calibration.findMapByStorageKey(slot.storageKey, tables)
        else resolveSlot.invoke(slot)

    private var requested: MutableSet<File>? = null

    fun logs(tool: String): FlowLogs = selections.getOrPut(tool) { logSelection.select(car, tool) }
        .also { selection -> requested?.addAll(selection.logs.map { it.file }) }

    /** [block]'s result, and the files of every log it asked for. */
    internal fun <T> withRequestedFiles(block: () -> T): Pair<T, List<File>> {
        val files = linkedSetOf<File>()
        requested = files
        return try {
            block() to files.toList()
        } finally {
            requested = null
        }
    }

    fun revisionBin(revision: Int): File? = session.calibration.findRevisionBin(car.id, revision)
}

/** The maps a page can use, and whether it also names a map it cannot use. */
data class StepMapAvailability(val maps: List<TableDefinition>, val holdsUnusable: Boolean = false)

data class StepMapName(val label: String, val slot: CalibrationMapSlot? = null)

/**
 * One stop's owned maps and its calculation. The preparation reads inputs and constructs the
 * cache key. The calculation runs only on a cache miss and must not publish shared page state.
 */
data class StepProbe(
    val stop: FlowStop,
    val maps: (StepInputs) -> List<TableDefinition>,
    val prepare: (StepInputs) -> StepProposal? = { null },
    val offered: (StepInputs) -> Boolean = { true },
    /** False for probes that do not establish whether the step needs a definition map. */
    val requiresMap: Boolean = false,
    val inspectMaps: (StepInputs) -> StepMapAvailability = { StepMapAvailability(maps(it)) },
    /** Page names for the maps when the whole step is absent from the definition. */
    val missingMapNames: List<StepMapName> = emptyList(),
)
