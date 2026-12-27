package data.project.draft

import data.project.revLabel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.Instant
import java.time.LocalDate

/** The current car as the draft workflow sees it: an id and the folder that holds its files. */
data class DraftCar(val id: String, val dir: File) {
    /** Whether [bin] is where this car's draft keeps its BIN, also once that file is gone. */
    fun isDraftBin(bin: File): Boolean = bin.absoluteFile.parentFile == File(dir, DraftService.DRAFT_DIR).absoluteFile
}

/** One registered revision of a car (R0 is the stock BIN). */
data class DraftRevision(val number: Int, val name: String?, val parent: Int?, val binFile: File)

/**
 * The only operations the draft workflow needs from the project store.
 *
 * Contract with the store:
 * - `<carDir>/draft/` belongs to the draft workflow alone; the store never reads, writes, lists
 *   or deletes it (migration and clean-up included).
 * - The car's working BIN changes only through the store's own update of the car record;
 *   opening a car applies it to the preferences.
 * - Revisions are numbered by the store; an orphan revision BIN that is not in the car record is
 *   overwritten and never read as a revision.
 *
 * The store itself (customers, cars, revisions on disk) belongs to the projects
 * feature; it is bound here with [Drafts.bind]. Nothing in this package knows
 * how a car or a revision is stored.
 */
interface DraftProjects {
    /** The car that is open now, or null. */
    val currentCar: StateFlow<DraftCar?>

    /** The car with [carId] (open or not), or null. */
    fun car(carId: String): DraftCar?

    /** Registered revisions of the car, R0 included, in any order. */
    fun revisions(carId: String): List<DraftRevision>

    /** The revision that is on the car (flashed), or null when none was marked. */
    fun onTheCar(carId: String): Int?

    /** The revision currently active for viewing/drafting, or null to fall back to the latest revision. */
    fun activeRevision(carId: String): Int? = null

    /** Updates the car's active revision after finishing a draft. */
    fun setActiveRevision(carId: String, number: Int?) {}

    /**
     * Registers a copy of [bin] as the car's next revision with [parent] (the store numbers it:
     * highest + 1, and writes the parent in the same record update). The copy is atomic and
     * verified; [bin] itself is left where it is, so the caller removes it afterwards.
     */
    fun addRevision(carId: String, name: String, parent: Int, bin: File): DraftRevision

    /** [addRevision] for a draft whose draft.json names [definitionId]. */
    fun addRevision(carId: String, name: String, parent: Int, bin: File, definitionId: String?): DraftRevision =
        addRevision(carId, name, parent, bin)

    /** Records that revision [number] was flashed on [on] and is on the car now. */
    fun markFlashed(carId: String, number: Int, on: LocalDate)

    /** Called before a draft is made from revision [parent], so what belongs to the BIN starts as the parent has it. */
    fun draftStarting(carId: String, parent: Int) {}

    /** Clears any draft-scoped 5120-hack override when an unreadable draft is discarded. */
    fun clearDraftHack5120(carId: String) {}

    /** Points the car's working BIN (the one Calibration writes to) at [bin]. */
    fun setWorkingBin(carId: String, bin: File)

    /** The revision (of any car) whose BIN is [file], or null when it is no revision's BIN. */
    fun revisionOwning(file: File): Pair<String, DraftRevision>?

    /** The definition library entry ID assigned to revision [revisionNumber], or null. */
    fun definitionIdForRevision(carId: String, revisionNumber: Int): String? = null

    /** The definition library entry ID currently active on [carId], or null. */
    fun activeDefinitionId(carId: String): String? = null

    /** Applies [definitionId] from [carId]'s definition library when creating or reopening a draft. */
    fun applyDefinition(carId: String, definitionId: String?) {}

    /** Emits when the store's revisions of the open car changed outside the draft workflow (an import, a mark). */
    val changes: kotlinx.coroutines.flow.Flow<Unit> get() = kotlinx.coroutines.flow.emptyFlow()

    /** Called when a revision was added or the draft changed, so views of the store can refresh. */
    fun changed() {}
}

/** The seam through which the parent revision's logs reach the draft. */
interface ParentLogs {
    /** The logs stored with [revision] of [car], or null when they cannot be read (no count is shown then). */
    fun logsOf(car: DraftCar, revision: Int): List<File>?

    object Unavailable : ParentLogs {
        override fun logsOf(car: DraftCar, revision: Int): List<File>? = null
    }
}

class DraftRefused(val reason: String) : IllegalStateException(reason)

data class Draft(
    val carId: String,
    val number: Int,
    val parent: Int,
    val binFile: File,
    val createdAt: Instant,
    val definitionId: String? = null
)

/** A draft published by a successful first batch from the BIN that was open. */
data class FirstDraftWrite(val source: File, val draft: Draft) {
    fun moves(from: File?, to: File?): Boolean =
        from != null && to != null && source.canonicalFile == from.canonicalFile && draft.binFile.canonicalFile == to.canonicalFile
}

sealed interface WriteTarget {
    companion object {
        const val DRAFT_CHANGED = "The draft changed while the question was open. Nothing was written."
    }

    /** Every write goes to this draft's BIN. */
    data class ToDraft(val draft: Draft) : WriteTarget {
        val label: String get() = revLabel(draft.number)
    }

    /** First write to a new revision whose parent is the BIN currently open. */
    data class ToNewDraft(val carId: String, val number: Int, val parent: Int) : WriteTarget {
        val label: String get() = revLabel(number)
    }

    /** Writing is not possible; [reason] says why and what to do. */
    data class Refused(val reason: String) : WriteTarget
}

/** What the car's draft folder holds. */
sealed interface DraftState {
    data object None : DraftState
    data class Open(val draft: Draft) : DraftState
    /** `draft.json` exists but cannot be read; it is never deleted or rewritten. */
    data class Unreadable(val reason: String) : DraftState
    /**
     * A draft whose BIN went missing outside the app, while a revision with its parent and a number at or above
     * its own exists (an import after it was created) and Finish left no marker: not a finished draft. Creating
     * a draft removes it; [reason] says so.
     */
    data class Lost(val reason: String) : DraftState
}
