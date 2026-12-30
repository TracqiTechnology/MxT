package domain.port

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.me7.Me7Checksum
import domain.model.med17.Med17Checksum
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Domain-level outcome of writing calibration tables into the active draft BIN.
 */
sealed interface BinWriteOutcome {
    data object Success : BinWriteOutcome
    data class Error(val message: String) : BinWriteOutcome
}

/**
 * Domain port abstracting BIN writes, dry-run batch validation, and changed-cell diffing so
 * presentation ViewModels never invoke `BinWriter` or `Drafts` statics directly.
 */
interface BinWriteGateway {
    val commitCount: StateFlow<Long>

    /** Reactive write target (draft vs refusal reason) observed by write UI controls. */
    val writeTargetFlow: StateFlow<WriteTarget>

    /** Checksum update status from the most recent write. */
    val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?>

    /** The last draft made by a first batch, available before the working BIN is switched. */
    val lastFirstDraftWrite: FirstDraftWrite? get() = null

    /** Resolve whether writes are currently permitted and which draft BIN they target. */
    fun resolveWriteTarget(): WriteTarget

    /** Prepares the checked copy without publishing a draft. Call from an IO dispatcher. */
    fun prepareNewDraft(asked: WriteTarget.ToNewDraft) {}

    /** Atomically write a single [definition]/[values] pair into the active draft BIN. */
    fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome

    /** Writes a single pair to the target shown to the caller. */
    fun writeToDraft(definition: TableDefinition, values: Map3d, asked: WriteTarget): BinWriteOutcome =
        askedTargetError(asked) ?: writeToDraft(definition, values)

    /** Atomically write a batch of [writes] into the active draft BIN. */
    fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome

    /** Writes a batch to the target shown to the caller. */
    fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>, asked: WriteTarget): BinWriteOutcome =
        askedTargetError(asked) ?: writeBatchToDraft(writes)

    private fun askedTargetError(asked: WriteTarget): BinWriteOutcome.Error? = when (val current = resolveWriteTarget()) {
        is WriteTarget.Refused -> BinWriteOutcome.Error(current.reason)
        else -> if (asked == current) null else BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
    }

    /** Atomically write [writes] directly to [file] (throws on validation/IO failure). */
    fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>)

    /**
     * Verify a write on an isolated temporary BIN copy. The gateway publishes no commit,
     * checksum status or listener events. The lower-level writer's own counters still move.
     */
    fun writeBatchToCheckCopy(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        throw BinCopyRefused("This gateway cannot write a BIN check copy.")
    }

    /** Validate [writes] against [file] in memory without modifying disk (throws on failure). */
    fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>)

    /** Count how many cells in [values] differ from what is currently encoded in [file]. */
    fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int>

    /** Physical range that [axis] can encode in the binary, or `null` if unconstrained/unparsable. */
    fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>?

    /** Decode a raw integer count [raw] through [axis]'s equation into engineering units. */
    fun decodeRaw(axis: AxisDefinition, raw: Long): Double

    /** Value that [axis] reads back once [value] is encoded and written to binary storage. */
    fun storedValue(axis: AxisDefinition, value: Double): Double

    /** Atomically repair ME7 native flash checksums from [inputFile] to [outputFile]. */
    fun fixMe7ChecksumFile(inputFile: File, outputFile: File = inputFile): Me7Checksum.Me7ChecksumFixResult

    /** Atomically repair MED17 full-flash checksums (and optional Mode 09 CVN from [referenceFile]) from [inputFile] to [outputFile]. */
    fun fixMed17ChecksumFile(
        inputFile: File,
        outputFile: File = inputFile,
        referenceFile: File? = null,
    ): Med17Checksum.Med17ChecksumFixResult
}

/** The BIN or its definition set cannot be used for this check. */
class BinCopyRefused(message: String) : IllegalStateException(message)
