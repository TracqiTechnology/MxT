package data.project.draft

import data.preferences.bin.BinFilePreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The car's draft: the one revision that is being written.
 *
 * The draft is numbered live (the car's highest revision + 1). On disk: `<carDir>/draft/draft.json`
 * (`number` as of creation, for the BIN's name and start-up clean-up only; `parent`; `createdAt`) beside
 * `<carDir>/draft/R<n>.bin`, a byte copy of the parent's BIN. The draft
 * exists exactly when `draft.json` does; the BIN copy is written first.
 * Finishing registers the BIN as the next revision, writes the `finished` marker into `draft/`, then removes
 * `draft/`; a `draft/` with the marker, or whose BIN equals a revision's BIN with the same parent, is a finished
 * leftover and is removed the next time the car is looked at. A draft.json whose BIN is gone and that has no
 * marker is a lost draft, never a finished one.
 */
object Drafts {
    private const val DRAFT_DIR = "draft"
    private const val DRAFT_JSON = "draft.json"
    private const val DELETE_BUDGET_MS = 1_000L
    private const val DELETE_RETRY_MS = 25L

    /** Written by Finish once the revision is registered; the last thing [removeDraftDir] deletes. */
    private const val FINISHED_MARKER = "finished"

    const val STILL_IN_USE = "The previous draft's files are still in use; try again in a moment"

    /**
     * Every change to what is inside `draft/` (create, the marker, a delete attempt) holds this, so a background
     * delete retry never runs in the middle of another one. Held per attempt, never across a delay.
     */
    private val folderLock = ReentrantLock()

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
            is DraftState.Lost -> WriteTarget.Refused(s.reason)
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
        val text = try {
            readText(jsonFile)
        } catch (e: java.nio.file.NoSuchFileException) {
            return DraftState.None // removed under the read: the draft ended
        } catch (e: Exception) {
            return DraftState.Unreadable("Draft can't be read: ${e.message ?: e.javaClass.simpleName}")
        }
        val parsed = try {
            json.decodeFromString<DraftJson>(text)
        } catch (e: Exception) {
            return DraftState.Unreadable("Draft can't be read: ${e.message ?: e.javaClass.simpleName}")
        }
        val createdAt = try {
            Instant.parse(parsed.createdAt)
        } catch (e: Exception) {
            return DraftState.Unreadable("Draft R${parsed.number} can't be read: bad createdAt '${parsed.createdAt}'")
        }
        return when (val c = classify(car, jsonFile, text, parsed)) {
            Found.Finished, Found.Ended -> DraftState.None
            is Found.Live -> DraftState.Open(Draft(car.id, c.number, parsed.parent, c.bin, createdAt))
            Found.Lost -> DraftState.Lost(
                "Draft R${parsed.number} was lost: its BIN is missing. Creating a draft removes it."
            )
            Found.BinMissing -> DraftState.Unreadable("Draft R${parsed.number} can't be read: its BIN is missing")
        }
    }

    /** What a draft.json that was read and parsed stands for. */
    private sealed interface Found {
        /** Finish registered its revision: the folder is a leftover. */
        data object Finished : Found

        /** The draft this read saw has ended under it (a Finish removed it). */
        data object Ended : Found

        /** The draft as it is; [number] is live (the next one after the car's revisions). */
        data class Live(val number: Int, val bin: File) : Found

        /** The BIN is gone, nothing finished the draft, and a revision with its parent has taken its number. */
        data object Lost : Found

        /** The BIN is gone and nothing explains it; never deleted. */
        data object BinMissing : Found
    }

    /** The one rule [stateOf] and [recover] share. [text] is what [jsonFile] held when it was parsed to [parsed]. */
    private fun classify(car: DraftCar, jsonFile: File, text: String, parsed: DraftJson): Found {
        val dir = jsonFile.parentFile
        // Finish writes the marker once the revision is registered, before it deletes anything.
        if (File(dir, FINISHED_MARKER).isFile) return Found.Finished
        val bin = File(dir, "R${parsed.number}.bin")
        if (bin.isFile) {
            val revisions = projects.value.revisions(car.id)
            // Finish crashed after registering the revision: the folder is a leftover, not a draft.
            if (isRegisteredCopy(revisions, parsed.parent, bin)) return Found.Finished
            // Still there after the list read: the draft as it is. A Finish that removed it since is decided
            // below, from draft.json.
            if (bin.isFile) {
                // The number is live: the next one after the revisions the car has now.
                return Found.Live((revisions.maxOfOrNull { it.number } ?: -1) + 1, bin)
            }
        }
        // The BIN is gone. A Finish removes draft.json before the BIN, so draft.json that is gone or no longer the
        // one this read parsed means the draft ended under the read, not that it was lost.
        val again = try {
            if (jsonFile.isFile) readText(jsonFile) else null
        } catch (e: java.io.IOException) {
            null
        }
        if (again != text) return Found.Ended
        if (File(dir, FINISHED_MARKER).isFile) return Found.Finished
        // A revision with the draft's parent at or above its number could be what Finish made of it, but without
        // the marker it may as well be an import that took the number: a lost draft, which the tuner is told.
        return if (projects.value.revisions(car.id).any { it.parent == parsed.parent && it.number >= parsed.number }) {
            Found.Lost
        } else {
            Found.BinMissing
        }
    }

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

    /**
     * Removes a `draft/` folder left behind by a Finish that registered its revision but did not clean up, and a
     * lost draft's folder (the bar has said so: see [DraftState.Lost]).
     */
    fun recover(car: DraftCar) {
        val dir = File(car.dir, DRAFT_DIR)
        val jsonFile = File(dir, DRAFT_JSON)
        if (!jsonFile.isFile) return
        val text = try {
            readText(jsonFile)
        } catch (e: java.io.IOException) {
            return
        }
        val parsed = runCatching { json.decodeFromString<DraftJson>(text) }.getOrNull() ?: return
        when (classify(car, jsonFile, text, parsed)) {
            Found.Finished, Found.Lost -> {
                removeDraftDir(dir)
                refresh()
            }
            is Found.Live, Found.Ended, Found.BinMissing -> Unit
        }
    }

    /** Starts the draft from the latest finished revision. Refused (and nothing changed) if a draft exists. */
    fun create(car: DraftCar): Draft {
        recover(car)
        when (val s = stateOf(car)) {
            is DraftState.Open -> throw DraftRefused("R${s.draft.number} is already the draft of this car; continue it or finish it first")
            is DraftState.Unreadable -> throw DraftRefused(s.reason)
            is DraftState.Lost, DraftState.None -> Unit
        }
        val revisions = projects.value.revisions(car.id)
        val parent = revisions.maxByOrNull { it.number }
            ?: throw DraftRefused("This car has no revision to start a draft from")
        if (!parent.binFile.isFile) throw DraftRefused("R${parent.number}'s BIN is missing: ${parent.binFile.name}")
        val number = parent.number + 1
        val dir = File(car.dir, DRAFT_DIR)
        val bin = File(dir, "R$number.bin")
        val createdAt = Instant.now()
        folderLock.withLock {
            // A draft.json still here is a previous draft whose removal is waiting for a handle to close: its
            // files stay where they are (its BIN and marker too), and the tuner tries again.
            if (File(dir, DRAFT_JSON).exists()) throw DraftRefused(STILL_IN_USE)
            // A folder without draft.json is an unfinished create, not a draft.
            if (dir.exists()) dir.deleteRecursively()
            // A marker that survived would make this draft read as finished.
            if (File(dir, FINISHED_MARKER).exists()) throw DraftRefused(STILL_IN_USE)
            dir.mkdirs()
            try {
                // Bytes only: the store keeps revision BINs read-only, and the draft must be writable.
                Files.copy(parent.binFile.toPath(), bin.toPath())
                bin.setWritable(true)
                writeJson(dir, DraftJson(number, parent.number, createdAt.toString()))
            } catch (e: Exception) {
                dir.deleteRecursively()
                throw DraftRefused("Could not create the draft: ${e.message ?: e.javaClass.simpleName}")
            }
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
            is DraftState.Lost -> throw DraftRefused(s.reason)
            DraftState.None -> throw DraftRefused("This car has no draft to finish")
        }
        val registered = projects.value.addRevision(car.id, name.trim(), draft.parent, draft.binFile)
        // From here the draft is finished, whatever happens to its folder: a BIN that goes missing after this is
        // not a lost draft. Best effort: without it the BIN, still there, says the same until the folder is removed.
        folderLock.withLock {
            runCatching { File(File(car.dir, DRAFT_DIR), FINISHED_MARKER).writeText(registered.number.toString()) }
        }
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
     * BIN-less draft.json for a finished draft. The marker goes last of the rest. One attempt runs on the
     * caller; on Windows a file another handle holds open cannot be deleted yet, and the retries (for about a
     * second) run in the background, never on the caller (the UI thread). If the folder is still there after
     * that, it is a finished leftover that [recover] removes the next time the car is looked at.
     */
    private fun removeDraftDir(dir: File) {
        val expected = folderLock.withLock { jsonTextOf(dir) }
        if (removeAttempt(dir, expected)) return
        scope.launch(Dispatchers.IO) {
            val deadline = System.nanoTime() + DELETE_BUDGET_MS * 1_000_000
            while (System.nanoTime() < deadline) {
                delay(DELETE_RETRY_MS)
                if (removeAttempt(dir, expected)) {
                    refresh()
                    return@launch
                }
            }
        }
    }

    private fun jsonTextOf(dir: File): String? =
        File(dir, DRAFT_JSON).takeIf { it.isFile }?.let { runCatching { readText(it) }.getOrNull() }

    /**
     * One try at removing the draft whose draft.json held [expected] (null: none was readable). True when
     * there is nothing more to try: the folder is gone, or it now holds a draft.json that is not the one asked
     * to be removed (a draft created since), which stays untouched.
     */
    private fun removeAttempt(dir: File, expected: String?): Boolean = folderLock.withLock {
        if (!dir.exists()) return@withLock true
        val jsonFile = File(dir, DRAFT_JSON)
        if (jsonFile.exists()) {
            if (expected == null || jsonTextOf(dir) != expected) return@withLock true
            if (!jsonFile.delete()) return@withLock false
        }
        dir.listFiles()?.filter { it.name != FINISHED_MARKER }?.forEach { it.deleteRecursively() }
        File(dir, FINISHED_MARKER).delete()
        dir.delete()
        !dir.exists()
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
