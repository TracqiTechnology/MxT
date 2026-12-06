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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant

/**
 * The car's draft: the one revision that is being written.
 *
 * On disk: `<carDir>/draft/draft.json` (`number`, `parent`, `createdAt`) beside
 * `<carDir>/draft/<R0 BIN file name>`, a byte copy of the parent's BIN. The draft
 * exists exactly when `draft.json` does; the BIN copy is written first.
 * Finishing registers the BIN as the next revision, then removes `draft/`; a
 * `draft/` whose number is already registered is a finished leftover and is
 * removed the next time the car is looked at.
 */
object Drafts {
    private const val DRAFT_DIR = "draft"
    private const val DRAFT_JSON = "draft.json"

    @Serializable
    private data class DraftJson(val number: Int, val parent: Int, val createdAt: String)

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private val projects = MutableStateFlow<DraftProjects>(NoProjects)
    private val tick = MutableStateFlow(0L)

    /** Where the parent revision's logs come from; logs feature binds this. */
    @Volatile
    var parentLogs: ParentLogs = ParentLogs.Unavailable

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun bind(store: DraftProjects) {
        projects.value = store
        refresh()
    }

    /** Test hook: back to "no project store". */
    fun unbind() = bind(NoProjects)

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
            json.decodeFromString<DraftJson>(jsonFile.readText())
        } catch (e: Exception) {
            return DraftState.Unreadable("Draft can't be read: ${e.message ?: e.javaClass.simpleName}")
        }
        val createdAt = try {
            Instant.parse(parsed.createdAt)
        } catch (e: Exception) {
            return DraftState.Unreadable("Draft R${parsed.number} can't be read: bad createdAt '${parsed.createdAt}'")
        }
        val revisions = projects.value.revisions(car.id)
        // Registered already: Finish crashed after registering; the folder is a leftover.
        if (revisions.any { it.number == parsed.number }) return DraftState.None
        val r0 = revisions.firstOrNull { it.number == 0 }
        val binName = r0?.binFile?.name ?: findBin(File(car.dir, DRAFT_DIR))?.name
        val bin = binName?.let { File(File(car.dir, DRAFT_DIR), it) }
        if (bin == null || !bin.isFile) {
            return DraftState.Unreadable("Draft R${parsed.number} can't be read: its BIN is missing")
        }
        return DraftState.Open(Draft(car.id, parsed.number, parsed.parent, bin, createdAt))
    }

    private fun findBin(dir: File): File? = dir.listFiles { f -> f.isFile && f.name != DRAFT_JSON && !f.name.endsWith(".tmp") }?.firstOrNull()

    /** Removes a `draft/` folder left behind by a Finish that registered its revision but did not clean up. */
    fun recover(car: DraftCar) {
        val dir = File(car.dir, DRAFT_DIR)
        val jsonFile = File(dir, DRAFT_JSON)
        if (!jsonFile.isFile) return
        val number = runCatching { json.decodeFromString<DraftJson>(jsonFile.readText()).number }.getOrNull() ?: return
        if (projects.value.revisions(car.id).any { it.number == number }) {
            dir.deleteRecursively()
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
        val r0 = revisions.firstOrNull { it.number == 0 } ?: parent
        if (!parent.binFile.isFile) throw DraftRefused("R${parent.number}'s BIN is missing: ${parent.binFile.name}")
        val number = parent.number + 1
        val dir = File(car.dir, DRAFT_DIR)
        // A folder without draft.json is an unfinished create, not a draft.
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        val bin = File(dir, r0.binFile.name)
        val createdAt = Instant.now()
        try {
            Files.copy(parent.binFile.toPath(), bin.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
            writeJson(dir, DraftJson(number, parent.number, createdAt.toString()))
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw DraftRefused("Could not create the draft: ${e.message ?: e.javaClass.simpleName}")
        }
        refresh()
        return Draft(car.id, number, parent.number, bin, createdAt)
    }

    /** Continue: makes the draft the BIN that is open. */
    fun open(car: DraftCar): Draft? {
        recover(car)
        val draft = draftOf(car) ?: return null
        if (!sameFile(BinFilePreferences.file.value, draft.binFile)) BinFilePreferences.setFile(draft.binFile)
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
        val wasOpen = sameFile(BinFilePreferences.file.value, draft.binFile)
        val registered = projects.value.addRevision(car.id, draft.number, name.trim(), draft.parent, draft.binFile)
        File(car.dir, DRAFT_DIR).deleteRecursively()
        // The draft BIN was moved into the revision; keep the open file valid (view-only now).
        if (wasOpen) BinFilePreferences.setFile(registered.binFile)
        projects.value.changed()
        refresh()
        return registered
    }

    /** Sets revision [number] on the car. A draft can't be marked: finish it first. */
    fun markFlashed(car: DraftCar, number: Int, at: Instant = Instant.now()) {
        val draft = (stateOf(car) as? DraftState.Open)?.draft
        if (draft != null && draft.number == number) {
            throw DraftRefused("R$number is still a draft; finish it before marking it flashed")
        }
        if (projects.value.revisions(car.id).none { it.number == number }) {
            throw DraftRefused("R$number is not a finished revision of this car")
        }
        projects.value.setOnTheCar(car.id, number, at)
        projects.value.changed()
        refresh()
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

    private fun writeJson(dir: File, value: DraftJson) {
        val tmp = File(dir, "$DRAFT_JSON.tmp")
        tmp.writeText(json.encodeToString(value))
        Files.move(tmp.toPath(), File(dir, DRAFT_JSON).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun sameFile(a: File, b: File): Boolean =
        a.path.isNotEmpty() && b.path.isNotEmpty() && runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a == b)

    const val NO_CAR = "Open a car to write"
}
