package data.project.draft

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.Instant

/** The current car as the draft workflow sees it: an id and the folder that holds its files. */
data class DraftCar(val id: String, val dir: File)

/** One registered revision of a car (R0 is the stock BIN). */
data class DraftRevision(val number: Int, val name: String?, val parent: Int?, val binFile: File)

/**
 * The only operations the draft workflow needs from the project store.
 *
 * The store itself (customers, cars, revisions on disk) belongs to the projects
 * feature; it is bound here with [Drafts.bind]. Nothing in this package knows
 * how a car or a revision is stored.
 */
interface DraftProjects {
    /** The car that is open now, or null. */
    val currentCar: StateFlow<DraftCar?>

    /** Registered revisions of the car, R0 included, in any order. */
    fun revisions(carId: String): List<DraftRevision>

    /** The revision that is on the car (flashed), or null when none was marked. */
    fun onTheCar(carId: String): Int?

    /**
     * Registers [bin] as revision [number], moving it into the revision's folder
     * atomically; the file is owned by the store afterwards.
     */
    fun addRevision(carId: String, number: Int, name: String, parent: Int, bin: File): DraftRevision

    /** Records that revision [number] is on the car. */
    fun setOnTheCar(carId: String, number: Int, at: Instant)

    /** The revision (of any car) whose BIN is [file], or null when it is no revision's BIN. */
    fun revisionOwning(file: File): Pair<String, DraftRevision>?

    /** Called when a revision was added or the draft changed, so views of the store can refresh. */
    fun changed() {}
}

/** Binding used until a project store is bound: no car is open, so nothing is writable. */
object NoProjects : DraftProjects {
    override val currentCar: StateFlow<DraftCar?> = MutableStateFlow(null)
    override fun revisions(carId: String): List<DraftRevision> = emptyList()
    override fun onTheCar(carId: String): Int? = null
    override fun addRevision(carId: String, number: Int, name: String, parent: Int, bin: File): DraftRevision =
        throw DraftRefused("Open a car to write")
    override fun setOnTheCar(carId: String, number: Int, at: Instant) =
        throw DraftRefused("Open a car to write")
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
