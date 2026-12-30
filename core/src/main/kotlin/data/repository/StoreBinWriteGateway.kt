package data.repository

import data.adapter.FileBinWriteGateway
import data.adapter.WriteCommitObservable
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.draft.Draft
import data.project.draft.DraftService
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.me7.Me7Checksum
import domain.model.med17.Med17Checksum
import domain.model.sharedaxis.AxisFamilies
import domain.port.BinCopyRefused
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File

/**
 * Factory creating a store-backed [BinWriteGateway] wired to an instance-scoped [DraftService]
 * with zero references to global `Drafts` or `CurrentProject`.
 */
fun createStoreBinWriteGateway(
    draftService: DraftService,
    activeCar: () -> Car? = { null },
    knownDefinitionsProvider: () -> List<TableDefinition> = { emptyList() },
    isReadingFirstDraft: (Draft) -> Boolean = { false },
    axisFamilies: () -> AxisFamilies = { AxisFamilies.NONE },
    activeCarDirectory: () -> File? = { null },
): BinWriteGateway =
    FileBinWriteGateway(
        writeTargetFlow = draftService.writeTarget,
        resolveTarget = { draftService.resolveWriteTarget() },
        lockedReasonForFile = { file -> draftService.lockedReason(file) },
        activeCar = activeCar,
        knownDefinitionsProvider = knownDefinitionsProvider,
        prepareDraft = draftService::prepareNewDraft,
        writeNewDraft = { asked, write -> draftService.writeIntoNewDraft(asked, write) },
        withDraftLock = { write -> draftService.withDraftWriteLock(write) },
        firstDraftWrite = { draftService.lastFirstDraftWrite },
        isReadingFirstDraft = isReadingFirstDraft,
        axisFamilies = axisFamilies,
        activeCarDirectory = activeCarDirectory,
    )

/**
 * Per-`CarScope` [BinWriteGateway] pinned to [carId] so a retained ViewModel or session from a
 * previously open car refuses draft and file writes after a car switch instead of mutating the
 * newly open car's draft BIN, while forwarding [WriteCommitObservable] listeners to [delegate]
 * so [CarSharedAxisWorkspace] recognizes MxT's own draft commits.
 */
class PinnedBinWriteGateway(
    private val delegate: BinWriteGateway,
    private val controller: AppProjectController,
    private val carId: String,
) : BinWriteGateway, WriteCommitObservable, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val _writeTargetFlow = MutableStateFlow(filterTarget(controller.openCar.value, delegate.writeTargetFlow.value))
    override val writeTargetFlow: StateFlow<WriteTarget> = _writeTargetFlow.asStateFlow()

    override val commitCount: StateFlow<Long> get() = delegate.commitCount
    override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> get() = delegate.lastChecksumStatus
    override val lastFirstDraftWrite: FirstDraftWrite?
        get() = delegate.lastFirstDraftWrite?.takeIf { it.draft.carId == carId && isCurrent(controller.openCar.value) }

    @Volatile
    var isClosed: Boolean = false
        private set

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(controller.openCar, delegate.writeTargetFlow) { open, target ->
                filterTarget(open, target)
            }.collect { _writeTargetFlow.value = it }
        }
    }

    private fun inactiveReason(): WriteTarget.Refused =
        WriteTarget.Refused("Active car changed — reopen this car before writing")

    private fun isCurrent(car: Car?): Boolean =
        !isClosed && car?.id == carId

    private fun filterTarget(car: Car?, target: WriteTarget): WriteTarget {
        if (!isCurrent(car)) return inactiveReason()
        val targetCar = when (target) {
            is WriteTarget.ToDraft -> target.draft.carId
            is WriteTarget.ToNewDraft -> target.carId
            is WriteTarget.Refused -> return target
        }
        if (targetCar != carId) return inactiveReason()
        return target
    }

    override fun resolveWriteTarget(): WriteTarget =
        filterTarget(controller.openCar.value, delegate.resolveWriteTarget())

    override fun prepareNewDraft(asked: WriteTarget.ToNewDraft) {
        if (isCurrent(controller.openCar.value) && asked.carId == carId) delegate.prepareNewDraft(asked)
    }

    override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome =
        writeToDraft(definition, values, asked = resolveWriteTarget())

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome =
        writeBatchToDraft(writes, asked = resolveWriteTarget())

    override fun writeToDraft(definition: TableDefinition, values: Map3d, asked: WriteTarget): BinWriteOutcome =
        writeBatchToDraft(listOf(definition to values), asked = asked)

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>, asked: WriteTarget): BinWriteOutcome {
        val target = resolveWriteTarget()
        if (target is WriteTarget.Refused) return BinWriteOutcome.Error(target.reason)
        return delegate.writeBatchToDraft(writes, asked = asked)
    }

    override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        if (!isCurrent(controller.openCar.value)) {
            throw IllegalStateException(inactiveReason().reason)
        }
        delegate.writeBatchToFile(file, writes)
    }

    override fun writeBatchToCheckCopy(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        if (!isCurrent(controller.openCar.value)) throw BinCopyRefused(inactiveReason().reason)
        if (file.canonicalFile.toPath().startsWith(controller.carDir(carId).canonicalFile.toPath())) {
            throw BinCopyRefused("The BIN check requires a temporary copy outside the car's folder.")
        }
        delegate.writeBatchToCheckCopy(file, writes)
    }

    override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        check(isCurrent(controller.openCar.value)) { inactiveReason().reason }
        delegate.checkBatch(file, writes)
    }

    override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> =
        delegate.changedCellCount(file, definition, values)

    override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? =
        delegate.encodableRange(axis)

    override fun decodeRaw(axis: AxisDefinition, raw: Long): Double =
        delegate.decodeRaw(axis, raw)

    override fun storedValue(axis: AxisDefinition, value: Double): Double =
        delegate.storedValue(axis, value)

    override fun fixMe7ChecksumFile(inputFile: File, outputFile: File): Me7Checksum.Me7ChecksumFixResult {
        if (!isCurrent(controller.openCar.value)) {
            throw IllegalStateException(inactiveReason().reason)
        }
        return delegate.fixMe7ChecksumFile(inputFile, outputFile)
    }

    override fun fixMed17ChecksumFile(
        inputFile: File,
        outputFile: File,
        referenceFile: File?,
    ): Med17Checksum.Med17ChecksumFixResult {
        if (!isCurrent(controller.openCar.value)) {
            throw IllegalStateException(inactiveReason().reason)
        }
        return delegate.fixMed17ChecksumFile(inputFile, outputFile, referenceFile)
    }

    override fun addWriteCommitListener(listener: (FileBinWriteGateway.WriteCommitStamp) -> Unit) {
        (delegate as? WriteCommitObservable)?.addWriteCommitListener(listener)
    }

    override fun removeWriteCommitListener(listener: (FileBinWriteGateway.WriteCommitStamp) -> Unit) {
        (delegate as? WriteCommitObservable)?.removeWriteCommitListener(listener)
    }

    override fun writeCommitListenerCount(): Int =
        (delegate as? WriteCommitObservable)?.writeCommitListenerCount() ?: 0

    override fun close() {
        isClosed = true
        scope.cancel()
    }
}
