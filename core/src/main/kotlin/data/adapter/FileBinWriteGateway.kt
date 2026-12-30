package data.adapter

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.ProjectPlatforms
import data.project.draft.Draft
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import data.project.revLabel
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.me7.Me7Checksum
import domain.model.med17.Med17Checksum
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import domain.model.platform.PlatformPair
import domain.model.sharedaxis.AxisFamilies
import domain.model.carcheck.CAR_CHECK_TEMP_PREFIX
import domain.port.BinCopyRefused
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import ecu.registry.EcuModules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Optional write-commit listener hook implemented by [FileBinWriteGateway] and delegating wrappers
 * (such as `PinnedBinWriteGateway`) so `CarSharedAxisWorkspace` distinguishes MxT's own draft
 * writes from external edits.
 */
interface WriteCommitObservable {
    fun addWriteCommitListener(listener: (FileBinWriteGateway.WriteCommitStamp) -> Unit)
    fun removeWriteCommitListener(listener: (FileBinWriteGateway.WriteCommitStamp) -> Unit)
    fun writeCommitListenerCount(): Int
}

/**
 * Standalone, instance-scoped [BinWriteGateway] implementation with zero dependency on global
 * `Drafts` or `CurrentProject`. Used by headless `MxTAgentEngine` / CLI sessions and as the base
 * for store-backed `CarScope` write gateways.
 */
class FileBinWriteGateway(
    override val writeTargetFlow: StateFlow<WriteTarget> = MutableStateFlow(WriteTarget.Refused("No draft open")),
    private val resolveTarget: () -> WriteTarget = { writeTargetFlow.value },
    private val lockedReasonForFile: (File) -> String? = { null },
    private val knownDefinitionsProvider: () -> List<TableDefinition> = { emptyList() },
    private val activeCar: () -> Car? = { null },
    private val onCommitted: (File) -> Unit = {},
    private val prepareDraft: (WriteTarget.ToNewDraft) -> Unit = {},
    private val writeNewDraft: ((WriteTarget.ToNewDraft, (File) -> Unit) -> Draft)? = null,
    private val withDraftLock: (() -> BinWriteOutcome) -> BinWriteOutcome = { it() },
    private val firstDraftWrite: () -> FirstDraftWrite? = { null },
    private val isReadingFirstDraft: (Draft) -> Boolean = { false },
    private val standaloneFamily: () -> EcuPlatform? = { null },
    private val axisFamilies: () -> AxisFamilies = { AxisFamilies.NONE },
    private val activeCarDirectory: () -> File? = { null },
) : BinWriteGateway, WriteCommitObservable {

    /** Pre/post file freshness stamp captured synchronously around each committed BIN write. */
    data class WriteCommitStamp(
        val file: File,
        val preLength: Long,
        val preModified: Long,
        val postLength: Long,
        val postModified: Long,
    )

    private val writeCommitListeners = CopyOnWriteArrayList<(WriteCommitStamp) -> Unit>()

    override fun addWriteCommitListener(listener: (WriteCommitStamp) -> Unit) {
        writeCommitListeners += listener
    }

    override fun removeWriteCommitListener(listener: (WriteCommitStamp) -> Unit) {
        writeCommitListeners -= listener
    }

    override fun writeCommitListenerCount(): Int = writeCommitListeners.size

    private val _commitCount = MutableStateFlow(0L)
    override val commitCount: StateFlow<Long> = _commitCount.asStateFlow()

    private val _lastChecksumStatus = MutableStateFlow<BinWriter.ChecksumWriteStatus?>(null)
    override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> = _lastChecksumStatus.asStateFlow()
    override val lastFirstDraftWrite: FirstDraftWrite? get() = firstDraftWrite()

    override fun resolveWriteTarget(): WriteTarget = resolveTarget()

    override fun prepareNewDraft(asked: WriteTarget.ToNewDraft) = prepareDraft(asked)

    override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome =
        writeToDraft(definition, values, asked = resolveWriteTarget())

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome =
        writeBatchToDraft(writes, asked = resolveWriteTarget())

    override fun writeToDraft(definition: TableDefinition, values: Map3d, asked: WriteTarget): BinWriteOutcome =
        writeBatchToDraft(listOf(definition to values), asked = asked)

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>, asked: WriteTarget): BinWriteOutcome =
        withDraftLock { writeAskedBatch(writes, asked) }

    private fun writeAskedBatch(writes: List<Pair<TableDefinition, Map3d>>, asked: WriteTarget): BinWriteOutcome {
        val target = resolveWriteTarget()
        if (target !is WriteTarget.Refused && target != asked) return BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
        return try {
            when (target) {
                is WriteTarget.Refused -> return BinWriteOutcome.Error(target.reason)
                is WriteTarget.ToDraft -> {
                    if (isReadingFirstDraft(target.draft)) {
                        return BinWriteOutcome.Error("Waiting for the BIN to re-read. Nothing was written.")
                    }
                    writeBatchToFile(target.draft.binFile, writes)
                }
                is WriteTarget.ToNewDraft -> {
                    val publish = writeNewDraft
                        ?: return BinWriteOutcome.Error("Create a draft from ${revLabel(target.parent)} to write")
                    var committed: CommittedWrite? = null
                    val draft = publish(target) { file -> committed = commitBatch(file, writes) }
                    val write = checkNotNull(committed)
                    // Written before the BIN had the draft's name.
                    announceCommit(write.copy(stamp = write.stamp.copy(file = draft.binFile.absoluteFile)))
                }
            }
            BinWriteOutcome.Success
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Validate at the write boundary as well as in previews, including headless and retained callers. */
    private fun definitionsForWrite(file: File, writes: List<Pair<TableDefinition, Map3d>>): List<TableDefinition> {
        val definitions = knownDefinitionsProvider()
        val car = activeCar()
        val family = car?.family ?: standaloneFamily()
        if (family != EcuPlatform.MED17) return definitions
        val policy = EcuModules.forPlatform(family).calibrationStrategies ?: return definitions
        val platform = if (car == null || !car.definitions.hasDefinitionSource) {
            val pair = PlatformPair(
                CalibrationPlatformService.definition(family, definitions),
                CalibrationPlatformService.binary(family, file, definitions),
            )
            CalibrationPlatformService.effectiveMed17Binary(pair, car?.setup?.calibrationStrategy)
        } else ProjectPlatforms.resolve(car, file).effectiveMed17Binary
        val ds1Car = car?.takeIf { platform == CalibrationPlatform.MED17_DS1 }
        val foreign = ds1Car?.let { ProjectPlatforms.foreignSwitchDefinitions(it, file) }.orEmpty()
        val known = when (platform) {
            CalibrationPlatform.MED17_DS1 ->
                (definitions - foreign + ds1Car?.let { ProjectPlatforms.librarySwitchDefinitions(it, file) }.orEmpty()).distinct()
            CalibrationPlatform.STOCK -> definitions.filterNot(policy::isSwitchDefinition)
            else -> definitions
        }
        val targets = writes.map { it.first }
        val refusal = policy.platformWriteRefusal(platform, known + followers(targets, known), targets)
            ?: "Its definition does not fit this BIN.".takeIf { targets.any { it in foreign } }
        if (refusal != null) throw BinCopyRefused("Refusing to write '${writes.firstOrNull()?.first?.tableName}'. $refusal")
        return known
    }

    /** The maps that go with an axis of a listed map in [targets], where [targets] has any [known] does not list. */
    private fun followers(targets: List<TableDefinition>, known: List<TableDefinition>): List<TableDefinition> {
        val (listed, outside) = targets.partition { it in known }
        if (outside.isEmpty()) return emptyList()
        val families = axisFamilies()
        return listed.flatMap { listOfNotNull(it.xAxis, it.yAxis) }.filter { it.address != 0 }
            .flatMap { axis -> families.on(axis).maps.map { it.definition } }
    }

    override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        announceCommit(commitBatch(file, writes))
    }

    override fun writeBatchToCheckCopy(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        val copy = file.canonicalFile
        lockedReasonForFile(copy)?.let { throw BinCopyRefused(it) }
        val carDir = activeCarDirectory()?.canonicalFile?.toPath()
        val activeBin = activeCar()?.workingBin?.let(::File)?.canonicalFile
        if (copy == activeBin || targetsOpenDraftBin(copy) || carDir?.let(copy.toPath()::startsWith) == true ||
            copy.parentFile != File(System.getProperty("java.io.tmpdir")).canonicalFile ||
            !copy.name.startsWith(CAR_CHECK_TEMP_PREFIX) || Files.isSymbolicLink(file.toPath())
        ) {
            throw BinCopyRefused("The BIN check requires a temporary copy outside the car's folder.")
        }
        commitBatch(copy, writes)
    }

    private data class CommittedWrite(val stamp: WriteCommitStamp, val checksumStatus: BinWriter.ChecksumWriteStatus?)

    private fun commitBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>): CommittedWrite {
        lockedReasonForFile(file)?.let { throw IllegalStateException(it) }
        val preLen = if (file.isFile) file.length() else 0L
        val preMod = if (file.isFile) file.lastModified() else 0L
        val checksumStatus = BinWriter.writeBatch(file, writes, knownDefinitions = definitionsForWrite(file, writes))
        val postLen = if (file.isFile) file.length() else 0L
        val postMod = if (file.isFile) file.lastModified() else 0L
        val stamp = WriteCommitStamp(file.absoluteFile, preLen, preMod, postLen, postMod)
        return CommittedWrite(stamp, checksumStatus)
    }

    private fun announceCommit(write: CommittedWrite) {
        writeCommitListeners.forEach { it(write.stamp) }
        _lastChecksumStatus.value = write.checksumStatus
        _commitCount.update { it + 1 }
        onCommitted(write.stamp.file)
    }

    override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        BinWriter.checkBatch(file, writes, knownDefinitions = definitionsForWrite(file, writes))
    }

    override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> =
        runCatching { BinWriter.changedCellCount(file, definition, values) }

    override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? =
        runCatching { BinWriter.encodableRange(axis) }.getOrNull()

    override fun decodeRaw(axis: AxisDefinition, raw: Long): Double =
        BinWriter.decodeRaw(axis, raw)

    override fun storedValue(axis: AxisDefinition, value: Double): Double =
        BinWriter.storedValue(axis, value)

    private class ValueBox<T>(val value: T)

    private fun <T> runUnderDraftLock(block: () -> T): T {
        var box: ValueBox<T>? = null
        var failure: Throwable? = null
        withDraftLock {
            try {
                box = ValueBox(block())
                BinWriteOutcome.Success
            } catch (t: Throwable) {
                failure = t
                BinWriteOutcome.Error(t.message ?: t.javaClass.simpleName)
            }
        }
        failure?.let { throw it }
        return checkNotNull(box).value
    }

    private fun targetsOpenDraftBin(outputFile: File): Boolean {
        val target = resolveWriteTarget() as? WriteTarget.ToDraft ?: return false
        return runCatching {
            outputFile.canonicalFile == target.draft.binFile.canonicalFile
        }.getOrDefault(outputFile.absolutePath == target.draft.binFile.absolutePath)
    }

    override fun fixMe7ChecksumFile(inputFile: File, outputFile: File): Me7Checksum.Me7ChecksumFixResult =
        runUnderDraftLock {
            lockedReasonForFile(outputFile)?.let { throw IllegalStateException(it) }
            val targetsDraft = targetsOpenDraftBin(outputFile)
            val preLen = if (outputFile.isFile) outputFile.length() else 0L
            val preMod = if (outputFile.isFile) outputFile.lastModified() else 0L
            val res = Me7Checksum.fixFile(inputFile, outputFile)
            if (targetsDraft && res.bytesModified > 0) {
                val postLen = if (outputFile.isFile) outputFile.length() else 0L
                val postMod = if (outputFile.isFile) outputFile.lastModified() else 0L
                val stamp = WriteCommitStamp(outputFile.absoluteFile, preLen, preMod, postLen, postMod)
                val status = BinWriter.ChecksumWriteStatus.Updated(
                    totalBlocks = res.after.totalBlocks,
                    fixedBlocks = res.fixedBlocks,
                    bytesModified = res.bytesModified,
                )
                announceCommit(CommittedWrite(stamp, status))
            }
            res
        }

    override fun fixMed17ChecksumFile(
        inputFile: File,
        outputFile: File,
        referenceFile: File?,
    ): Med17Checksum.Med17ChecksumFixResult =
        runUnderDraftLock {
            lockedReasonForFile(outputFile)?.let { throw IllegalStateException(it) }
            val targetsDraft = targetsOpenDraftBin(outputFile)
            val preLen = if (outputFile.isFile) outputFile.length() else 0L
            val preMod = if (outputFile.isFile) outputFile.lastModified() else 0L
            val res = BinWriter.fixMed17ChecksumFile(
                inputFile = inputFile,
                outputFile = outputFile,
                referenceFile = referenceFile,
                knownDefinitions = if (targetsDraft) knownDefinitionsProvider() else emptyList(),
            )
            if (targetsDraft && res.bytesModified > 0) {
                val postLen = if (outputFile.isFile) outputFile.length() else 0L
                val postMod = if (outputFile.isFile) outputFile.lastModified() else 0L
                val stamp = WriteCommitStamp(outputFile.absoluteFile, preLen, preMod, postLen, postMod)
                val status = BinWriter.ChecksumWriteStatus.Updated(
                    totalBlocks = res.after.totalBlocks,
                    fixedBlocks = res.fixedBlocks,
                    bytesModified = res.bytesModified,
                )
                announceCommit(CommittedWrite(stamp, status))
            }
            res
        }
}
