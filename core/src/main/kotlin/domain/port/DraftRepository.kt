package domain.port

import data.parser.xdf.TableDefinition
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftRevision
import data.project.draft.DraftState
import data.project.draft.WriteTarget
import domain.model.me7.Me7Checksum
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.LocalDate

/**
 * App-scoped domain port for draft revision lifecycle (`create`, `open`, `finish`, `discard`,
 * `markFlashed`, checksum verification/fix on the draft BIN, and parent log summary).
 *
 * Replaces direct UI calls to the global `Drafts` singleton.
 */
interface DraftRepository {
    val car: StateFlow<DraftCar?>
    val version: StateFlow<Long>
    val state: StateFlow<DraftState>
    val current: StateFlow<Draft?>
    val writeTarget: StateFlow<WriteTarget>

    fun stateOf(car: DraftCar): DraftState
    fun draftOf(car: DraftCar): Draft?
    fun baseRevision(car: DraftCar): DraftRevision?
    fun latest(car: DraftCar): DraftRevision?
    fun markableRevision(car: DraftCar): DraftRevision?
    fun onTheCar(car: DraftCar): Int?
    fun resolveWriteTarget(): WriteTarget

    fun create(car: DraftCar, fromParent: Int? = null): Draft
    fun open(car: DraftCar): Draft?
    fun finish(car: DraftCar, name: String): DraftRevision
    fun discard(car: DraftCar): Draft?
    fun discard(car: DraftCar, expected: Draft): Draft? = if (draftOf(car) == expected) discard(car) else null
    fun discardUnreadable(carId: String): Boolean = false
    fun markFlashed(car: DraftCar, number: Int, on: LocalDate = LocalDate.now())
    fun lockedReason(file: File): String?

    /** Map names differing from the draft's parent; null if either BIN is unavailable. */
    fun changedMaps(car: DraftCar, definitions: List<TableDefinition>): List<String>? = null

    fun parentLogsOf(car: DraftCar, parentRevision: Int): List<File>?

    fun verifyMe7Checksum(binFile: File): Me7Checksum.Me7ChecksumReport? =
        if (binFile.isFile) runCatching { Me7Checksum.verifyFile(binFile) }.getOrNull() else null

    fun fixMe7Checksum(binFile: File) {
        Me7Checksum.fixFile(binFile)
    }
}
