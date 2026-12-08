package data.project.draft

import data.preferences.bin.BinFilePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate

/**
 * The car's draft: the one revision that is being written.
 *
 * The draft is numbered live (the car's highest revision + 1). On disk: `<carDir>/draft/draft.json`
 * (`number` as of creation, for the BIN's name and start-up clean-up only; `parent`; `createdAt`) beside
 * `<carDir>/draft/R<n>.bin`, a byte copy of the parent's BIN. The draft
 * exists exactly when `draft.json` does; the BIN copy is written first.
 * Finishing registers the BIN as the next revision, then removes `draft/`; a
 * `draft/` whose BIN equals a revision's BIN with the same parent is a finished
 * leftover and is removed the next time the car is looked at.
 */
object Drafts {
    private const val DRAFT_DIR = "draft"
    private const val DRAFT_JSON = "draft.json"
    private const val DELETE_BUDGET_MS = 1_000L
    private const val DELETE_RETRY_MS = 25L

    @Serializable
    private data class DraftJson(val number: Int, val parent: Int, val createdAt: String)

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private val projects = MutableStateFlow<DraftProjects>(StoreDraftProjects)
    private val tick = MutableStateFlow(0L)

    /** Where the parent revision's logs come from; logs feature binds this. */
    @Volatile
    var parentLogs: ParentLogs = ParentLogs.Unavailable

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        // A revision imported or marked outside the draft workflow changes the draft's number and the bar.
        scope.launch { projects.flatMapLatest { it.changes }.collect { refresh() } }
    }

    fun bind(store: DraftProjects) {
        projects.value = store
        refresh()
    }

    /** Back to the app's own project store (what a test that bound a fake leaves behind). */
    fun unbind() = bind(StoreDraftProjects)

    private fun refresh() {
        tick.value = tick.value + 1
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val currentCarFlow = projects.flatMapLatest { it.currentCar }

    /** The car that is open now (from the bound project store). */
    val car: StateFlow<DraftCar?> =
        currentCarFlow.stateIn(scope, SharingStarted.Eagerly, null)

    /** Raised after every change a view of the draft or of the car's revisions has to follow. */
    val version: StateFlow<Long> = tick

    /** Revision on the car (flashed), or null. */
    fun onTheCar(car: DraftCar): Int? = projects.value.onTheCar(car.id)

    /** The revision a "Mark flashed" would offer: the latest finished one, when it is not on the car. */
    fun markableRevision(car: DraftCar): DraftRevision? =
        latest(car)?.takeIf { it.number != onTheCar(car) }

    /** What the current car's draft folder holds (recomputed when the car, the BIN or the folder changes). */
    val state: StateFlow<DraftState> =
        combine(currentCarFlow, tick) { car, _ -> car?.let { stateOf(it) } ?: DraftState.None }
            .stateIn(scope, SharingStarted.Eagerly, DraftState.None)

    /** Draft of the current car, null if none. */
    val current: StateFlow<Draft?> =
        combine(currentCarFlow, tick) { car, _ -> car?.let { draftOf(it) } }
            .stateIn(scope, SharingStarted.Eagerly, null)

    /** What every write button reads. */
    val writeTarget: StateFlow<WriteTarget> =
        combine(currentCarFlow, BinFilePreferences.file, tick) { car, bin, _ -> resolveWriteTarget(car, bin) }
            .stateIn(scope, SharingStarted.Eagerly, WriteTarget.Refused(NO_CAR))

    /** The target right now, read from disk and the BIN preference; used at click time. */
    fun resolveWriteTarget(): WriteTarget =
        resolveWriteTarget(projects.value.currentCar.value, BinFilePreferences.file.value)

    private fun resolveWriteTarget(car: DraftCar?, bin: File): WriteTarget {
        if (car == null) return WriteTarget.Refused(NO_CAR)
        return when (val s = stateOf(car)) {
            is DraftState.Unreadable -> WriteTarget.Refused(s.reason)
            DraftState.None -> WriteTarget.Refused(
                "Create a draft from R${latest(car)?.number ?: 0} to write"
            )
            is DraftState.Open ->
                if (sameFile(bin, s.draft.binFile)) WriteTarget.ToDraft(s.draft)
                else WriteTarget.Refused("Open the draft R${s.draft.number} to write")
        }
    }

    /** The revision a new draft would start from. */
    fun latest(car: DraftCar): DraftRevision? = projects.value.revisions(car.id).maxByOrNull { it.number }

    fun draftOf(car: DraftCar): Draft? = (stateOf(car) as? DraftState.Open)?.draft

    fun stateOf(car: DraftCar): DraftState {
        val jsonFile = File(File(car.dir, DRAFT_DIR), DRAFT_JSON)
        if (!jsonFile.isFile) return DraftState.None
        val parsed = try {
            json.decodeFromString<DraftJson>(readText(jsonFile))
        } catch (e: Exception) {
            return DraftState.Unreadable("Draft can't be read: ${e.message ?: e.javaClass.simpleName}")
        }
        val createdAt = try {
            Instant.parse(parsed.createdAt)
        } catch (e: Exception) {
            return DraftState.Unreadable("Draft R${parsed.number} can't be read: bad createdAt '${parsed.createdAt}'")
        }
        val bin = File(File(car.dir, DRAFT_DIR), "R${parsed.number}.bin")
        if (bin.isFile) {
            val revisions = projects.value.revisions(car.id)
            // Finish crashed after registering the revision: the folder is a leftover, not a draft.
            if (isRegisteredCopy(revisions, parsed.parent, bin)) return DraftState.None
            // Still there after the list read: the draft as it is. A Finish that removed it since is decided
            // below, from a list read after that.
            if (bin.isFile) {
                // The number is live: the next one after the revisions the car has now.
                val number = (revisions.maxOfOrNull { it.number } ?: -1) + 1
                return DraftState.Open(Draft(car.id, number, parsed.parent, bin, createdAt))
            }
        }
        // The BIN is gone. Finish registers the revision before it deletes anything, so a list read now holds the
        // revision that explains it; one read before the BIN was seen gone may not.
        // draft.json goes first, so a reader that saw it may find the BIN already gone: a leftover, not a lost draft.
        if (isFinishedLeftover(projects.value.revisions(car.id), parsed)) return DraftState.None
        return DraftState.Unreadable("Draft R${parsed.number} can't be read: its BIN is missing")
    }

    /**
     * True when the draft [parsed] describes has been registered: a revision with its parent and a number at
     * or above the draft's (an import can push Finish past the number draft.json recorded at creation).
     */
    private fun isFinishedLeftover(revisions: List<DraftRevision>, parsed: DraftJson): Boolean =
        revisions.any { it.parent == parsed.parent && it.number >= parsed.number }

    /**
     * Reads without blocking a concurrent delete: NIO opens with FILE_SHARE_DELETE on Windows, where
     * `File.readText`/`readBytes` do not, and a reader of draft.json or the draft BIN made Finish's delete fail.
     */
    private fun readText(file: File): String = String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)

    /** True when a revision whose parent is [parent] holds exactly the bytes of [bin]. */
    private fun isRegisteredCopy(revisions: List<DraftRevision>, parent: Int, bin: File): Boolean =
        try {
            revisions.any { r ->
                r.parent == parent && r.binFile.isFile && r.binFile.length() == bin.length() &&
                    Files.readAllBytes(r.binFile.toPath()).contentEquals(Files.readAllBytes(bin.toPath()))
            }
        } catch (e: java.io.IOException) {
            // Finish removes draft/ while the UI recomputes this on another thread: a file that
            // vanishes (or cannot be opened) under the read proves nothing, and the next recompute settles it.
            false
        }

    /** Removes a `draft/` folder left behind by a Finish that registered its revision but did not clean up. */
    fun recover(car: DraftCar) {
        val dir = File(car.dir, DRAFT_DIR)
        val jsonFile = File(dir, DRAFT_JSON)
        if (!jsonFile.isFile) return
        val parsed = runCatching { json.decodeFromString<DraftJson>(readText(jsonFile)) }.getOrNull() ?: return
        val bin = File(dir, "R${parsed.number}.bin")
        if (bin.isFile) {
            val revisions = projects.value.revisions(car.id)
            if (isRegisteredCopy(revisions, parsed.parent, bin)) {
                removeDraftDir(dir)
                refresh()
                return
            }
            if (bin.isFile) return // a live draft
        }
        // The BIN is gone: decide from a list read after seeing that (see stateOf).
        if (isFinishedLeftover(projects.value.revisions(car.id), parsed)) {
            removeDraftDir(dir)
            refresh()
        }
    }

    /** Starts the draft from the latest finished revision. Refused (and nothing changed) if a draft exists. */
    fun create(car: DraftCar): Draft {
        recover(car)
        when (val s = stateOf(car)) {
            is DraftState.Open -> throw DraftRefused("R${s.draft.number} is already the draft of this car; continue it or finish it first")
            is DraftState.Unreadable -> throw DraftRefused(s.reason)
            DraftState.None -> Unit
        }
        val revisions = projects.value.revisions(car.id)
        val parent = revisions.maxByOrNull { it.number }
            ?: throw DraftRefused("This car has no revision to start a draft from")
        if (!parent.binFile.isFile) throw DraftRefused("R${parent.number}'s BIN is missing: ${parent.binFile.name}")
        val number = parent.number + 1
        val dir = File(car.dir, DRAFT_DIR)
        // A folder without draft.json is an unfinished create, not a draft.
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        val bin = File(dir, "R$number.bin")
        val createdAt = Instant.now()
        try {
            // Bytes only: the store keeps revision BINs read-only, and the draft must be writable.
            Files.copy(parent.binFile.toPath(), bin.toPath())
            bin.setWritable(true)
            writeJson(dir, DraftJson(number, parent.number, createdAt.toString()))
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw DraftRefused("Could not create the draft: ${e.message ?: e.javaClass.simpleName}")
        }
        projects.value.setWorkingBin(car.id, bin)
        pointOpenBinAt(car, bin)
        refresh()
        return Draft(car.id, number, parent.number, bin, createdAt)
    }

    /** Continue: makes the draft the BIN that is open. */
    fun open(car: DraftCar): Draft? {
        recover(car)
        val draft = draftOf(car) ?: return null
        projects.value.setWorkingBin(car.id, draft.binFile)
        pointOpenBinAt(car, draft.binFile)
        refresh()
        return draft
    }

    /** Closes the draft into the next revision named [name]. */
    fun finish(car: DraftCar, name: String): DraftRevision {
        if (name.isBlank()) throw DraftRefused("Name the revision to finish it")
        val draft = when (val s = stateOf(car)) {
            is DraftState.Open -> s.draft
            is DraftState.Unreadable -> throw DraftRefused(s.reason)
            DraftState.None -> throw DraftRefused("This car has no draft to finish")
        }
        val registered = projects.value.addRevision(car.id, name.trim(), draft.parent, draft.binFile)
        if (registered.number != draft.number) {
            throw DraftRefused("R${registered.number} was registered but the draft was R${draft.number}; reopen the car")
        }
        // The draft BIN was copied into the revision; move the open file onto it first, so nothing re-reads
        // the draft BIN (a handle on it makes the delete below fail on Windows). View-only now.
        projects.value.setWorkingBin(car.id, registered.binFile)
        pointOpenBinAt(car, registered.binFile)
        removeDraftDir(File(car.dir, DRAFT_DIR))
        projects.value.changed()
        refresh()
        return registered
    }

    /**
     * Removes `draft/`, `draft.json` first: the draft ends when it goes, so a half-done delete never leaves a
     * BIN-less draft.json for a finished draft. On Windows a file another handle holds open cannot be deleted
     * yet; retries for about a second. If the folder is still there after that, it is a finished leftover
     * that [recover] removes the next time the car is looked at.
     */
    private fun removeDraftDir(dir: File) {
        val deadline = System.nanoTime() + DELETE_BUDGET_MS * 1_000_000
        while (true) {
            val jsonGone = !File(dir, DRAFT_JSON).exists() || File(dir, DRAFT_JSON).delete()
            if (jsonGone) dir.deleteRecursively()
            if (!dir.exists() || System.nanoTime() >= deadline) return
            Thread.sleep(DELETE_RETRY_MS)
        }
    }

    /** Sets revision [number] on the car. A draft can't be marked: finish it first. */
    fun markFlashed(car: DraftCar, number: Int, on: LocalDate = LocalDate.now()) {
        val draft = (stateOf(car) as? DraftState.Open)?.draft
        if (draft != null && draft.number == number) {
            throw DraftRefused("R$number is still a draft; finish it before marking it flashed")
        }
        if (projects.value.revisions(car.id).none { it.number == number }) {
            throw DraftRefused("R$number is not a finished revision of this car")
        }
        projects.value.markFlashed(car.id, number, on)
        projects.value.changed()
        refresh()
    }

    /** [markFlashed] by car id, for callers that hold the id only (the Logger's draft row). */
    fun markFlashed(carId: String, number: Int, on: LocalDate = LocalDate.now()) {
        val car = projects.value.car(carId) ?: throw DraftRefused("Open a car to write")
        markFlashed(car, number, on)
    }

    /** Non-null when [file] is a BIN that must never be written: R0 or a finished revision. */
    fun lockedReason(file: File): String? {
        val (_, revision) = projects.value.revisionOwning(file) ?: return null
        return if (revision.number == 0) {
            "R0 is the stock BIN and is locked; MxT writes only into the draft."
        } else {
            "R${revision.number} is finished; MxT writes only into the draft."
        }
    }

    /** The open BIN follows the car's working BIN, for the car that is open only. */
    private fun pointOpenBinAt(car: DraftCar, bin: File) {
        if (projects.value.currentCar.value?.id == car.id && !sameFile(BinFilePreferences.file.value, bin)) {
            BinFilePreferences.setFile(bin)
        }
    }

    private fun writeJson(dir: File, value: DraftJson) {
        val tmp = File(dir, "$DRAFT_JSON.tmp")
        tmp.writeText(json.encodeToString(value))
        Files.move(tmp.toPath(), File(dir, DRAFT_JSON).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun sameFile(a: File, b: File): Boolean =
        a.path.isNotEmpty() && b.path.isNotEmpty() && runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a == b)

    const val NO_CAR = "Open a car to write"
}
