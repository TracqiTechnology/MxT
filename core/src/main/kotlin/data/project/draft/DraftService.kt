package data.project.draft

import data.project.Car
import data.project.ProjectStore
import data.project.Revision
import data.project.revLabel
import domain.port.DefaultDispatcherProvider
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Instance-scoped [DraftProjects] implementation backed directly by a [ProjectStore] with zero
 * references to global singletons (`CurrentProject` or `BinFilePreferences`).
 */
class StoreBackedDraftProjects(
    private val store: ProjectStore,
    private val activeCarIdFlow: StateFlow<String?> = MutableStateFlow(null),
    private val onApplyDefinition: (String, String?) -> Unit = { _, _ -> },
) : DraftProjects {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    override val currentCar: StateFlow<DraftCar?> =
        combine(activeCarIdFlow, store.cars) { id, cars ->
            val car = id?.let { target -> cars.firstOrNull { it.id == target } } ?: return@combine null
            DraftCar(car.id, store.carDir(car.id))
        }.stateIn(scope, SharingStarted.Eagerly, activeCarIdFlow.value?.let { car(it) })

    override val changes: Flow<Unit> = store.cars.map { Unit }

    private fun carOrNull(carId: String): Car? = store.cars.value.firstOrNull { it.id == carId }

    private fun revision(carId: String, r: Revision): DraftRevision =
        DraftRevision(r.number, r.name, r.parent, store.revisionBin(carId, r.number))

    override fun car(carId: String): DraftCar? =
        if (carOrNull(carId) != null) DraftCar(carId, store.carDir(carId)) else null

    override fun revisions(carId: String): List<DraftRevision> =
        carOrNull(carId)?.revisions?.map { revision(carId, it) } ?: emptyList()

    override fun onTheCar(carId: String): Int? =
        carOrNull(carId)?.revisions?.firstOrNull { it.onTheCar }?.number

    override fun activeRevision(carId: String): Int? =
        carOrNull(carId)?.activeRevision

    override fun setActiveRevision(carId: String, number: Int?) {
        store.setActiveRevision(carId, number)
    }

    override fun addRevision(carId: String, name: String, parent: Int, bin: File): DraftRevision =
        addRevision(carId, name, parent, bin, definitionId = null)

    override fun addRevision(carId: String, name: String, parent: Int, bin: File, definitionId: String?): DraftRevision {
        val car = carOrNull(carId)
        // With the draft open the definition in use is its own, and what the tuner sees (a draft from before choices
        // were recorded included). Otherwise the one in use is the viewed revision's, and draft.json has the draft's.
        val draftIsOpen = car?.workingBin?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { File(it).canonicalFile == bin.canonicalFile }.getOrDefault(false) } ?: false
        val drafted = car?.effectiveLibrary().orEmpty().firstOrNull { it.id == definitionId }?.takeUnless { draftIsOpen }
        val activeNorm = car?.definitions?.normalized()
        val activeDefId = if (car != null && activeNorm != null && activeNorm.hasDefinitionSource) {
            car.effectiveLibrary().firstOrNull { it.definitions.normalized() == activeNorm }?.id
                ?: car.revisions.firstOrNull { it.number == parent }?.definitionId
        } else {
            car?.revisions?.firstOrNull { it.number == parent }?.definitionId
        }
        val added = store.importRevision(
            carId = carId,
            bin = bin,
            name = name,
            flashedOn = null,
            onTheCar = false,
            parent = parent,
            definitionId = drafted?.id ?: activeDefId,
        )
        // The new revision is about to be the open BIN, so its definition is the one in use. Done on the store,
        // because the headless agent has no screen to apply it through.
        if (drafted != null) {
            store.updateCar(carId) {
                it.copy(
                    definitions = drafted.definitions,
                    setup = it.setup.copy(maps = drafted.maps, kfzwSwitchMaps = drafted.kfzwSwitchMaps),
                )
            }
        }
        return revision(carId, added)
    }

    override fun markFlashed(carId: String, number: Int, on: LocalDate) {
        store.setFlashedOn(carId, number, on)
        store.setOnTheCar(carId, number)
    }

    override fun draftStarting(carId: String, parent: Int) {
        store.startDraftHack5120(carId, parent)
    }

    override fun clearDraftHack5120(carId: String) {
        store.updateCar(carId) { it.copy(draftHack5120 = null, draftHandoffWindowSeconds = null) }
    }

    override fun setWorkingBin(carId: String, bin: File) {
        store.updateCar(carId) { it.copy(workingBin = bin.absolutePath) }
    }

    override fun definitionIdForRevision(carId: String, revisionNumber: Int): String? =
        carOrNull(carId)?.definitionFor(revisionNumber)?.id

    override fun activeDefinitionId(carId: String): String? {
        val car = carOrNull(carId) ?: return null
        val norm = car.definitions.normalized()
        if (!norm.hasDefinitionSource) return null
        return car.effectiveLibrary().firstOrNull { it.definitions.normalized() == norm }?.id
    }

    override fun applyDefinition(carId: String, definitionId: String?) {
        onApplyDefinition(carId, definitionId)
    }

    override fun revisionOwning(file: File): Pair<String, DraftRevision>? {
        if (file.path.isEmpty()) return null
        val target = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)
        for (car in store.cars.value) for (r in car.revisions) {
            val bin = store.revisionBin(car.id, r.number)
            val same = runCatching { bin.canonicalFile == target }.getOrDefault(false)
            if (same) return car.id to revision(car.id, r)
        }
        return null
    }

    fun close() {
        scope.cancel()
    }
}

/**
 * Instance-scoped draft lifecycle engine.
 *
 * Manages `<carDir>/draft/{draft.json, R<n>.bin, finished}` atomically under an instance-owned
 * [folderLock] without coupling to global `CurrentProject`, `Drafts`, or `BinFilePreferences`.
 * `first-write.bin` beside them is a write that was asked about and not confirmed; an `R<n>.bin`
 * without a draft.json may be a draft the tuner lost, so only a new draft replaces it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DraftService(
    initialProjects: DraftProjects,
    private val openBinFlow: StateFlow<File> = MutableStateFlow(File("")),
    private val onPointOpenBin: (DraftCar, File) -> Unit = { _, _ -> },
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val copyBin: (File, File) -> Unit = ProjectStore::copyVerified,
) : Closeable {

    companion object {
        internal const val DRAFT_DIR = "draft"
        private const val DRAFT_JSON = "draft.json"
        private const val DELETE_BUDGET_MS = 1_000L
        private const val DELETE_RETRY_MS = 25L
        private const val FINISHED_MARKER = "finished"

        /** The BIN a first write copied from its parent, until the write is confirmed and it becomes `R<n>.bin`. */
        private const val FIRST_WRITE_BIN = "first-write.bin"
        const val STILL_IN_USE = "The previous draft's files are still in use; try again in a moment"
        const val NO_CAR = "Open a car to write"
        private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    }

    private val folderLock = ReentrantLock()
    private val firstWriteLock = ReentrantLock()
    private val folderGenerations = mutableMapOf<File, Long>()

    internal fun <T> withDraftWriteLock(write: () -> T): T = firstWriteLock.withLock(write)

    private data class FileStamp(val length: Long, val modified: FileTime)

    private data class ViewedBinCheck(
        val viewed: File,
        val received: FileStamp,
        val registered: File,
        val stored: FileStamp,
    )

    @Volatile
    private var lastViewedBinCheck: Pair<ViewedBinCheck, Boolean>? = null

    private data class PreparedDraft(
        val target: WriteTarget.ToNewDraft,
        val parentBin: File,
        val bin: File,
        val parentStamp: FileStamp,
        val draftStamp: FileStamp,
    ) {
        fun isCurrent(stamp: (File) -> FileStamp?): Boolean =
            stamp(parentBin) == parentStamp && stamp(bin) == draftStamp
    }

    private var preparedDraft: PreparedDraft? = null
    private var copyFailure: Pair<WriteTarget.ToNewDraft, DraftRefused>? = null

    @Volatile
    var lastFirstDraftWrite: FirstDraftWrite? = null
        private set

    private fun File.stamp(): FileStamp? = try {
        val attributes = Files.readAttributes(toPath(), BasicFileAttributes::class.java)
        FileStamp(attributes.size(), attributes.lastModifiedTime()).takeIf { attributes.isRegularFile }
    } catch (_: java.io.IOException) {
        null
    }

    @Serializable
    private data class DraftJson(
        val number: Int,
        val parent: Int,
        val createdAt: String,
        val definitionId: String? = null,
    )

    private val projects = MutableStateFlow(initialProjects)
    private val tick = MutableStateFlow(0L)

    @Volatile
    var parentLogs: ParentLogs = ParentLogs.Unavailable

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)

    init {
        scope.launch { projects.flatMapLatest { it.changes }.collect { refresh() } }
    }

    fun bind(store: DraftProjects) {
        projects.value = store
        lastFirstDraftWrite = null
        refresh()
    }

    internal fun refresh() {
        tick.value = tick.value + 1
    }

    private val currentCarFlow = projects.flatMapLatest { it.currentCar }

    val car: StateFlow<DraftCar?> =
        currentCarFlow.stateIn(scope, SharingStarted.Eagerly, null)

    val version: StateFlow<Long> = tick

    fun onTheCar(car: DraftCar): Int? = projects.value.onTheCar(car.id)

    fun markableRevision(car: DraftCar): DraftRevision? =
        latest(car)?.takeIf { it.number != onTheCar(car) }

    val state: StateFlow<DraftState> =
        combine(currentCarFlow, tick) { car, _ -> car?.let { stateOf(it) } ?: DraftState.None }
            .stateIn(scope, SharingStarted.Eagerly, DraftState.None)

    val current: StateFlow<Draft?> =
        combine(currentCarFlow, tick) { car, _ -> car?.let { draftOf(it) } }
            .stateIn(scope, SharingStarted.Eagerly, null)

    val writeTarget: StateFlow<WriteTarget> =
        combine(currentCarFlow, openBinFlow, tick) { car, bin, _ -> resolveWriteTarget(car, bin) }
            .stateIn(scope, SharingStarted.Eagerly, WriteTarget.Refused(NO_CAR))

    fun resolveWriteTarget(): WriteTarget =
        resolveWriteTarget(projects.value.currentCar.value, openBinFlow.value)

    private fun resolveWriteTarget(car: DraftCar?, bin: File): WriteTarget {
        if (car == null) return WriteTarget.Refused(NO_CAR)
        return when (val s = stateOf(car)) {
            is DraftState.Unreadable -> WriteTarget.Refused(s.reason)
            is DraftState.Lost -> WriteTarget.Refused(s.reason)
            DraftState.None -> newDraftTarget(car, bin)
            is DraftState.Open ->
                if (sameFile(bin, s.draft.binFile)) WriteTarget.ToDraft(s.draft)
                else WriteTarget.Refused("Open the draft ${revLabel(s.draft.number)} to write")
        }
    }

    private fun newDraftTarget(car: DraftCar, bin: File): WriteTarget {
        val revisions = projects.value.revisions(car.id)
        val latest = revisions.maxByOrNull { it.number }
            ?: return WriteTarget.Refused("This car has no revision to start a draft from")
        val base = baseRevision(car) ?: latest
        val parent = revisions.firstOrNull { sameFile(bin, it.binFile) }
            ?: base.takeIf { sameViewedBytes(bin, it.binFile) }
            ?: return WriteTarget.Refused("Create a draft from ${revLabel(base.number)} to write")
        if (!parent.binFile.isFile) return WriteTarget.Refused(missingParent(parent))
        return WriteTarget.ToNewDraft(car.id, latest.number + 1, parent.number)
    }

    /**
     * Some cars still display the original file picked at setup. It can name the registered base
     * only while their bytes agree. The registered file is always the source of the draft copy.
     */
    private fun sameViewedBytes(viewed: File, registered: File): Boolean {
        if (viewed.path.isEmpty()) return false
        val received = viewed.stamp() ?: return false
        val stored = registered.stamp() ?: return false
        if (received.length != stored.length) return false
        val check = ViewedBinCheck(viewed.absoluteFile, received, registered.absoluteFile, stored)
        lastViewedBinCheck?.takeIf { it.first == check }?.let { return it.second }
        val match = try {
            Files.mismatch(viewed.toPath(), registered.toPath()) == -1L && viewed.stamp() == received && registered.stamp() == stored
        } catch (_: java.io.IOException) {
            false
        }
        lastViewedBinCheck = check to match
        return match
    }

    private fun missingParent(parent: DraftRevision): String =
        "${revLabel(parent.number)}'s BIN is missing: ${parent.binFile.name}"

    internal fun revision(car: DraftCar, number: Int): DraftRevision? =
        projects.value.revisions(car.id).firstOrNull { it.number == number }

    fun latest(car: DraftCar): DraftRevision? = projects.value.revisions(car.id).maxByOrNull { it.number }

    fun baseRevision(car: DraftCar): DraftRevision? {
        val revisions = projects.value.revisions(car.id)
        val active = projects.value.activeRevision(car.id)
        return active?.let { n -> revisions.firstOrNull { it.number == n } } ?: revisions.maxByOrNull { it.number }
    }

    fun draftOf(car: DraftCar): Draft? = (stateOf(car) as? DraftState.Open)?.draft

    fun stateOf(car: DraftCar): DraftState {
        val jsonFile = File(File(car.dir, DRAFT_DIR), DRAFT_JSON)
        if (!jsonFile.isFile) return DraftState.None
        val text = try {
            readText(jsonFile)
        } catch (_: java.nio.file.NoSuchFileException) {
            return DraftState.None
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
        } catch (_: Exception) {
            return DraftState.Unreadable("Draft ${revLabel(parsed.number)} can't be read: bad createdAt '${parsed.createdAt}'")
        }
        return when (val c = classify(car, jsonFile, text, parsed)) {
            Found.Finished, Found.Ended -> DraftState.None
            is Found.Live -> DraftState.Open(Draft(car.id, c.number, parsed.parent, c.bin, createdAt, parsed.definitionId))
            Found.Lost -> DraftState.Lost(
                "Draft ${revLabel(parsed.number)} was lost: its BIN is missing. Creating a draft removes it."
            )
            Found.BinMissing -> DraftState.Unreadable("Draft ${revLabel(parsed.number)} can't be read: its BIN is missing")
        }
    }

    private sealed interface Found {
        data object Finished : Found
        data object Ended : Found
        data class Live(val number: Int, val bin: File) : Found
        data object Lost : Found
        data object BinMissing : Found
    }

    private fun classify(car: DraftCar, jsonFile: File, text: String, parsed: DraftJson): Found {
        val dir = jsonFile.parentFile
        if (File(dir, FINISHED_MARKER).isFile) return Found.Finished
        val bin = File(dir, draftBinName(parsed.number))
        if (bin.isFile) {
            val revisions = projects.value.revisions(car.id)
            if (isRegisteredCopy(revisions, parsed.parent, parsed.number, bin)) return Found.Finished
            if (bin.isFile) {
                return Found.Live((revisions.maxOfOrNull { it.number } ?: -1) + 1, bin)
            }
        }
        val again = try {
            if (jsonFile.isFile) readText(jsonFile) else null
        } catch (_: java.io.IOException) {
            null
        }
        if (again != text) return Found.Ended
        if (File(dir, FINISHED_MARKER).isFile) return Found.Finished
        return if (projects.value.revisions(car.id).any { it.parent == parsed.parent && it.number >= parsed.number }) {
            Found.Lost
        } else {
            Found.BinMissing
        }
    }

    private fun readText(file: File): String = String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)

    private fun isRegisteredCopy(revisions: List<DraftRevision>, parent: Int, minNumber: Int, bin: File): Boolean =
        try {
            revisions.any { r ->
                r.number >= minNumber && r.parent == parent && r.binFile.isFile && r.binFile.length() == bin.length() &&
                    Files.readAllBytes(r.binFile.toPath()).contentEquals(Files.readAllBytes(bin.toPath()))
            }
        } catch (_: java.io.IOException) {
            false
        }

    fun recover(car: DraftCar) {
        val dir = File(car.dir, DRAFT_DIR)
        val jsonFile = File(dir, DRAFT_JSON)
        if (!jsonFile.isFile) return
        val text = try {
            readText(jsonFile)
        } catch (_: java.io.IOException) {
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

    fun prepareNewDraft(asked: WriteTarget.ToNewDraft) {
        firstWriteLock.withLock {
            if (resolveWriteTarget() != asked) return
            copyFailure = null
            try {
                preparedFor(asked)
                // The car can close while its BIN is copied; its clean-up has run by then.
                if (resolveWriteTarget() != asked) forgetPrepared()
            } catch (e: DraftRefused) {
                copyFailure = asked to e
            } catch (e: Exception) {
                copyFailure = asked to DraftRefused("Could not create the draft: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Keeps draft.json absent until the batch has committed. A staged copy from a prior process
     * cannot be reused because its identity and file stamps exist only in this service.
     * [write] gets that copy; the draft returned has it under its own name.
     */
    fun writeIntoNewDraft(asked: WriteTarget.ToNewDraft, write: (File) -> Unit): Draft = firstWriteLock.withLock {
        requireNewDraftTarget(asked)
        val failure = copyFailure
        copyFailure = null
        if (failure?.first == asked) throw failure.second
        val car = projects.value.car(asked.carId) ?: throw DraftRefused(NO_CAR)
        val stage = preparedFor(asked)
        try {
            write(stage.bin)
            requireNewDraftTarget(asked)
            publishDraft(car, asked.number, asked.parent, stage.bin, firstWrite = true)
        } catch (e: Exception) {
            forgetPrepared()
            throw e
        } finally {
            preparedDraft = null
        }
    }

    private fun requireNewDraftTarget(asked: WriteTarget.ToNewDraft) {
        when (val current = resolveWriteTarget()) {
            is WriteTarget.Refused -> throw DraftRefused(current.reason)
            else -> if (current != asked) throw DraftRefused(WriteTarget.DRAFT_CHANGED)
        }
    }

    private fun preparedFor(asked: WriteTarget.ToNewDraft): PreparedDraft {
        preparedDraft?.takeIf { it.target == asked && it.isCurrent { file -> file.stamp() } }?.let { return it }
        forgetPrepared()
        val car = projects.value.car(asked.carId) ?: throw DraftRefused(NO_CAR)
        val parent = projects.value.revisions(car.id).firstOrNull { it.number == asked.parent }
            ?: throw DraftRefused(WriteTarget.DRAFT_CHANGED)
        val parentStamp = parent.binFile.stamp() ?: throw DraftRefused(missingParent(parent))
        recover(car)
        val bin = copyFirstWriteBin(car, parent)
        val staged = PreparedDraft(asked, parent.binFile, bin, parentStamp, checkNotNull(bin.stamp()))
        preparedDraft = staged
        if (!staged.isCurrent { it.stamp() }) {
            forgetPrepared()
            throw DraftRefused(WriteTarget.DRAFT_CHANGED)
        }
        return staged
    }

    private fun forgetPrepared() {
        val stage = preparedDraft ?: return
        preparedDraft = null
        removeFirstWriteBin(stage.bin.parentFile)
    }

    /**
     * Removes the BIN that a first write copied for [car] and nobody confirmed, and no other file. A question that is
     * still open copies it again. Takes no lock, so closing a car does not wait for a copy that is being made.
     */
    fun removeUnconfirmedWrite(car: DraftCar) = removeFirstWriteBin(File(car.dir, DRAFT_DIR))

    private fun removeFirstWriteBin(dir: File) {
        if (File(dir, FIRST_WRITE_BIN).delete()) dir.delete() // Only an empty folder goes.
    }

    private fun removeUnpublished(dir: File) = folderLock.withLock {
        if (!File(dir, DRAFT_JSON).exists() && !File(dir, FINISHED_MARKER).exists()) {
            dir.deleteRecursively()
        }
    }

    fun create(car: DraftCar, fromParent: Int? = null): Draft = firstWriteLock.withLock {
        forgetPrepared()
        copyFailure = null
        recover(car)
        when (val s = stateOf(car)) {
            is DraftState.Open -> throw DraftRefused("${revLabel(s.draft.number)} is already the draft of this car; continue it or finish it first")
            is DraftState.Unreadable -> throw DraftRefused(s.reason)
            is DraftState.Lost, DraftState.None -> Unit
        }
        val revisions = projects.value.revisions(car.id)
        val parent = (if (fromParent != null) revisions.firstOrNull { it.number == fromParent } else baseRevision(car))
            ?: throw DraftRefused("This car has no revision to start a draft from")
        if (!parent.binFile.isFile) throw DraftRefused(missingParent(parent))
        val number = (revisions.maxOfOrNull { it.number } ?: -1) + 1
        val bin = copyDraftBin(car, number, parent)
        try {
            publishDraft(car, number, parent.number, bin)
        } catch (e: Exception) {
            removeUnpublished(bin.parentFile)
            throw e
        }
    }

    private fun copyDraftBin(car: DraftCar, number: Int, parent: DraftRevision): File = folderLock.withLock {
        val dir = File(car.dir, DRAFT_DIR)
        if (File(dir, DRAFT_JSON).exists()) throw DraftRefused(STILL_IN_USE)
        if (dir.exists() && !dir.deleteRecursively()) throw DraftRefused(STILL_IN_USE)
        copyInto(dir, draftBinName(number), parent, ::removeUnpublished)
    }

    /** Nothing is confirmed yet, so only what a finished draft left behind makes room for the copy. */
    private fun copyFirstWriteBin(car: DraftCar, parent: DraftRevision): File = folderLock.withLock {
        val dir = File(car.dir, DRAFT_DIR)
        if (File(dir, DRAFT_JSON).exists()) throw DraftRefused(STILL_IN_USE)
        if (File(dir, FINISHED_MARKER).exists() && !dir.deleteRecursively()) throw DraftRefused(STILL_IN_USE)
        copyInto(dir, FIRST_WRITE_BIN, parent, ::removeFirstWriteBin)
    }

    private fun copyInto(dir: File, name: String, parent: DraftRevision, undo: (File) -> Unit): File {
        folderGenerations[dir] = (folderGenerations[dir] ?: 0L) + 1
        val bin = File(dir, name)
        try {
            copyBin(parent.binFile, bin)
            check(bin.isFile && (bin.canWrite() || bin.setWritable(true))) { "Could not make ${bin.name} writable" }
            return bin
        } catch (e: Exception) {
            undo(dir)
            throw DraftRefused("Could not create the draft: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun draftBinName(number: Int) = "R$number.bin"

    /** The confirmed copy becomes the draft's BIN, in place of anything that lies in the folder without a draft.json. */
    private fun nameFirstWriteBin(copy: File, bin: File) {
        val others = bin.parentFile.listFiles().orEmpty().filter { it != copy }
        if (!others.all { it.deleteRecursively() }) throw DraftRefused(STILL_IN_USE)
        ProjectStore.moveOver(copy, bin)
    }

    private fun publishDraft(car: DraftCar, number: Int, parent: Int, copy: File, firstWrite: Boolean = false): Draft {
        val bin = File(copy.parentFile, draftBinName(number))
        val store = projects.value
        val previousDefinition = store.activeDefinitionId(car.id)
        val previousBin = openBinFlow.value.takeIf { store.currentCar.value?.id == car.id && it.path.isNotEmpty() }
        val definitionId = store.definitionIdForRevision(car.id, parent) ?: previousDefinition
        val createdAt = Instant.now()
        val draft = Draft(car.id, number, parent, bin, createdAt, definitionId)
        var published = false
        try {
            store.draftStarting(car.id, parent)
            folderLock.withLock {
                if (File(bin.parentFile, DRAFT_JSON).exists()) throw DraftRefused(STILL_IN_USE)
                if (firstWrite) nameFirstWriteBin(copy, bin)
                try {
                    writeJson(bin.parentFile, DraftJson(number, parent, createdAt.toString(), definitionId))
                } catch (e: Exception) {
                    if (firstWrite && bin.delete()) bin.parentFile.delete()
                    throw e
                }
                published = true
            }
            store.applyDefinition(car.id, definitionId)
            if (firstWrite && previousBin != null) lastFirstDraftWrite = FirstDraftWrite(previousBin, draft)
            store.setWorkingBin(car.id, bin)
            pointOpenBinAt(car, bin)
        } catch (e: Exception) {
            if (lastFirstDraftWrite?.draft == draft) lastFirstDraftWrite = null
            if (published) {
                removeDraftDir(bin.parentFile)
                runCatching { store.applyDefinition(car.id, previousDefinition) }.exceptionOrNull()?.let(e::addSuppressed)
                if (previousBin != null) {
                    runCatching {
                        store.setWorkingBin(car.id, previousBin)
                        pointOpenBinAt(car, previousBin)
                    }.exceptionOrNull()?.let(e::addSuppressed)
                }
            }
            runCatching { store.clearDraftHack5120(car.id) }.exceptionOrNull()?.let(e::addSuppressed)
            refresh()
            throw DraftRefused("Could not create the draft: ${e.message ?: e.javaClass.simpleName}").apply { initCause(e) }
        }
        refresh()
        return draft
    }

    fun open(car: DraftCar): Draft? {
        recover(car)
        val draft = draftOf(car) ?: return null
        val targetDefId = draft.definitionId ?: projects.value.definitionIdForRevision(car.id, draft.parent)
        projects.value.applyDefinition(car.id, targetDefId)
        projects.value.setWorkingBin(car.id, draft.binFile)
        pointOpenBinAt(car, draft.binFile)
        refresh()
        return draft
    }

    /**
     * Records [definitionId] as the open draft's definition, so reopening or finishing it keeps it. Writes nothing and
     * returns false unless the draft is Open: [removeAttempt] knows the folder it is removing by draft.json's text.
     * The caller refreshes.
     */
    internal fun recordDefinition(car: DraftCar, definitionId: String?): Boolean = folderLock.withLock {
        if (stateOf(car) !is DraftState.Open) return false
        val dir = File(car.dir, DRAFT_DIR)
        val draft = json.decodeFromString<DraftJson>(readText(File(dir, DRAFT_JSON)))
        writeJson(dir, draft.copy(definitionId = definitionId))
        true
    }

    fun finish(car: DraftCar, name: String): DraftRevision = firstWriteLock.withLock {
        if (name.isBlank()) throw DraftRefused("Name the revision to finish it")
        val draft = when (val s = stateOf(car)) {
            is DraftState.Open -> s.draft
            is DraftState.Unreadable -> throw DraftRefused(s.reason)
            is DraftState.Lost -> throw DraftRefused(s.reason)
            DraftState.None -> throw DraftRefused("This car has no draft to finish")
        }
        val registered = projects.value.addRevision(car.id, name.trim(), draft.parent, draft.binFile, draft.definitionId)
        folderLock.withLock {
            runCatching { File(File(car.dir, DRAFT_DIR), FINISHED_MARKER).writeText(registered.number.toString()) }
        }
        if (registered.number != draft.number) {
            throw DraftRefused("${revLabel(registered.number)} was registered but the draft was ${revLabel(draft.number)}; reopen the car")
        }
        projects.value.setWorkingBin(car.id, registered.binFile)
        projects.value.setActiveRevision(car.id, registered.number)
        pointOpenBinAt(car, registered.binFile)
        removeDraftDir(File(car.dir, DRAFT_DIR))
        projects.value.changed()
        refresh()
        return registered
    }

    /**
     * Atomically discards the active draft under [folderLock], deleting `draft.json` first and
     * pointing the working BIN back at the parent (or latest) revision.
     */
    fun discard(car: DraftCar, expected: Draft? = null): Draft? = firstWriteLock.withLock {
        val draft = draftOf(car) ?: return null
        if (expected != null && draft != expected) return null
        val fallback = revision(car, draft.parent) ?: latest(car)
        val dir = File(car.dir, DRAFT_DIR)
        folderLock.withLock {
            if (!File(dir, DRAFT_JSON).delete()) throw DraftRefused(STILL_IN_USE)
        }
        removeDraftDir(dir)
        projects.value.clearDraftHack5120(car.id)
        if (fallback != null) {
            projects.value.applyDefinition(car.id, projects.value.definitionIdForRevision(car.id, fallback.number))
            projects.value.setWorkingBin(car.id, fallback.binFile)
            pointOpenBinAt(car, fallback.binFile)
        }
        projects.value.changed()
        refresh()
        return draft
    }

    /**
     * Explicitly discards an unreadable/corrupt draft folder (`DraftState.Unreadable`) after user
     * confirmation (#271). Clears read-only flags on any files in `<carDir>/draft/`, removes the
     * folder, clears `draftHack5120`, restores the working BIN to the car's active/on-car/latest
     * revision, and refreshes draft state. Returns `false` if the car is not in `Unreadable` state.
     */
    fun discardUnreadable(car: DraftCar): Boolean {
        if (stateOf(car) !is DraftState.Unreadable) return false
        val dir = File(car.dir, DRAFT_DIR)
        if (!forceRemoveDraftDir(dir)) return false
        projects.value.clearDraftHack5120(car.id)
        val fallback = resolvedActiveRevision(car)
        if (fallback != null) {
            val targetDefId = projects.value.definitionIdForRevision(car.id, fallback.number)
            projects.value.applyDefinition(car.id, targetDefId)
            projects.value.setWorkingBin(car.id, fallback.binFile)
            pointOpenBinAt(car, fallback.binFile)
        }
        projects.value.changed()
        refresh()
        return true
    }

    fun discardUnreadable(carId: String): Boolean =
        projects.value.car(carId)?.let(::discardUnreadable) ?: false

    private fun resolvedActiveRevision(car: DraftCar): DraftRevision? {
        val revisions = projects.value.revisions(car.id)
        val active = projects.value.activeRevision(car.id)
        val onCar = projects.value.onTheCar(car.id)
        return active?.let { n -> revisions.firstOrNull { it.number == n } }
            ?: onCar?.let { n -> revisions.firstOrNull { it.number == n } }
            ?: revisions.maxByOrNull { it.number }
    }

    private fun forceRemoveDraftDir(dir: File): Boolean = folderLock.withLock {
        if (!dir.exists()) return@withLock true
        val jsonFile = File(dir, DRAFT_JSON)
        if (jsonFile.exists()) {
            jsonFile.setWritable(true)
            if (!jsonFile.delete()) return@withLock false
        }
        dir.walkBottomUp()
            .filter { it != dir }
            .forEach { f ->
                f.setWritable(true)
                f.delete()
            }
        dir.setWritable(true)
        dir.delete()
        !jsonFile.exists()
    }

    private fun removeDraftDir(dir: File) {
        val (expected, generation) = folderLock.withLock { jsonTextOf(dir) to folderGenerations[dir] }
        if (removeAttempt(dir, expected, generation)) return
        scope.launch(dispatchers.io) {
            val deadline = System.nanoTime() + DELETE_BUDGET_MS * 1_000_000
            while (System.nanoTime() < deadline) {
                delay(DELETE_RETRY_MS)
                if (removeAttempt(dir, expected, generation)) {
                    refresh()
                    return@launch
                }
            }
        }
    }

    private fun jsonTextOf(dir: File): String? =
        File(dir, DRAFT_JSON).takeIf { it.isFile }?.let { runCatching { readText(it) }.getOrNull() }

    private fun removeAttempt(dir: File, expected: String?, generation: Long?): Boolean = folderLock.withLock {
        // A previous finish can still be retrying deletion after another write stages this path.
        if (generation != folderGenerations[dir] || !dir.exists()) return@withLock true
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

    fun markFlashed(car: DraftCar, number: Int, on: LocalDate = LocalDate.now()) {
        val draft = (stateOf(car) as? DraftState.Open)?.draft
        if (draft != null && draft.number == number) {
            throw DraftRefused("${revLabel(number)} is still a draft; finish it before marking it flashed")
        }
        if (projects.value.revisions(car.id).none { it.number == number }) {
            throw DraftRefused("${revLabel(number)} is not a finished revision of this car")
        }
        projects.value.markFlashed(car.id, number, on)
        projects.value.changed()
        refresh()
    }

    fun markFlashed(carId: String, number: Int, on: LocalDate = LocalDate.now()) {
        val car = projects.value.car(carId) ?: throw DraftRefused(NO_CAR)
        markFlashed(car, number, on)
    }

    fun lockedReason(file: File): String? {
        val (_, revision) = projects.value.revisionOwning(file) ?: return null
        return if (revision.number == 0) {
            "Rev. 0 is the stock BIN and is locked; MxT writes only into the draft."
        } else {
            "${revLabel(revision.number)} is finished; MxT writes only into the draft."
        }
    }

    private fun pointOpenBinAt(car: DraftCar, bin: File) {
        if (projects.value.currentCar.value?.id == car.id && !sameFile(openBinFlow.value, bin)) {
            onPointOpenBin(car, bin)
        }
    }

    private fun writeJson(dir: File, value: DraftJson) {
        val tmp = File(dir, "$DRAFT_JSON.tmp")
        try {
            tmp.writeText(json.encodeToString(value), Charsets.UTF_8)
            ProjectStore.moveOver(tmp, File(dir, DRAFT_JSON))
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun sameFile(a: File, b: File): Boolean =
        a.path.isNotEmpty() && b.path.isNotEmpty() && runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a == b)

    override fun close() {
        scope.cancel()
    }
}
