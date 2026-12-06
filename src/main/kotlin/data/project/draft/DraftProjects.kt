package data.project.draft

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.Instant
import java.time.LocalDate

/** The current car as the draft workflow sees it: an id and the folder that holds its files. */
data class DraftCar(val id: String, val dir: File)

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

    /**
     * Registers a copy of [bin] as the car's next revision with [parent] (the store numbers it:
     * highest + 1, and writes the parent in the same record update). The copy is atomic and
     * verified; [bin] itself is left where it is, so the caller removes it afterwards.
     */
    fun addRevision(carId: String, name: String, parent: Int, bin: File): DraftRevision

    /** Records that revision [number] was flashed on [on] and is on the car now. */
    fun markFlashed(carId: String, number: Int, on: LocalDate)

    /** Points the car's working BIN (the one Calibration writes to) at [bin]. */
    fun setWorkingBin(carId: String, bin: File)

    /** The revision (of any car) whose BIN is [file], or null when it is no revision's BIN. */
    fun revisionOwning(file: File): Pair<String, DraftRevision>?

    /** Called when a revision was added or the draft changed, so views of the store can refresh. */
    fun changed() {}
}

/** Binding used until a project store is bound: no car is open, so nothing is writable. */
object NoProjects : DraftProjects {
    override val currentCar: StateFlow<DraftCar?> = MutableStateFlow(null)
    override fun car(carId: String): DraftCar? = null
    override fun revisions(carId: String): List<DraftRevision> = emptyList()
    override fun onTheCar(carId: String): Int? = null
    override fun addRevision(carId: String, name: String, parent: Int, bin: File): DraftRevision =
        throw DraftRefused("Open a car to write")
    override fun markFlashed(carId: String, number: Int, on: LocalDate) =
        throw DraftRefused("Open a car to write")
    override fun setWorkingBin(carId: String, bin: File) = Unit
    override fun revisionOwning(file: File): Pair<String, DraftRevision>? = null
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
    val createdAt: Instant
)

sealed interface WriteTarget {
    /** Every write goes to this draft's BIN. */
    data class ToDraft(val draft: Draft) : WriteTarget {
        val label: String get() = "R${draft.number}"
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
}
