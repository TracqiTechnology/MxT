package data.repository

import data.logger.LogSession
import data.logs.CarLogAnalysisSnapshot
import data.logs.CarLogListing
import data.logs.CorrectionMapGroup
import data.logs.FuelChangeBoundary
import data.logs.ImportResult
import data.logs.LogChannelCheck
import data.logs.LogRange
import data.logs.RevisionLogAnalyzer
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.MapAssignment
import data.project.ProjectPlatforms
import data.project.Revision
import data.project.revLabel
import domain.model.calibration.MapSlotResolver
import domain.model.optimizer.KfprgSolver
import domain.model.optimizer.KfurlSolver
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository
import domain.port.DefaultDispatcherProvider
import domain.port.DispatcherProvider
import domain.port.LogSavedButNotMarked
import domain.session.resolvePidGainMaps
import ecu.api.MapWriteTargetPolicy
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure store-backed [CarLogLibraryRepository] wrapping [RevisionLogStore] and
 * instance-scoped tool log selections (replaces global `ProjectAccess` and `LogChoices`).
 */
class StoreCarLogLibraryRepository(
    private val controller: AppProjectController,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    /** The open car's definitions; asked for on the first analysis, then watched for a later parse. */
    private val calibrationState: () -> StateFlow<CalibrationState>? = { null },
    private val analyzer: RevisionLogAnalyzer = RevisionLogAnalyzer(),
) : CarLogLibraryRepository, Closeable {

    private val logStore: RevisionLogStore get() = controller.logStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val analysisScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    private val choices = ConcurrentHashMap<String, CarLogLibraryRepository.ToolLogChoice>()
    private val reloads = ConcurrentHashMap<String, Int>()
    private val choiceTick = AtomicLong(0L)
    private val _changes = MutableStateFlow(logStore.changes.value)

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val pendingRequests = ConcurrentHashMap<String, RevisionLogAnalyzer.AnalysisRequest>()
    private val discovering = ConcurrentHashMap.newKeySet<File>()

    /** The waiting for another try at a file that could not be read, one per file, for the car that is open. */
    private val retries = ConcurrentHashMap<File, Pair<String, Job>>()
    /** The waiting for another try at a log or BIN whose analysis could not read it, while its car stays open (#549). */
    private val analysisRetries = ConcurrentHashMap<File, Pair<String, Job>>()
    private val lastAnalysisRequests = ConcurrentHashMap<String, RevisionLogAnalyzer.AnalysisRequest>()
    private val resolvingPlatforms = ConcurrentHashMap.newKeySet<String>()
    private val arrivals = ConcurrentHashMap<String, Any>()
    /** Recordings that are stored while their revision's mark is still to be written, by the session itself. */
    private val unmarked: MutableMap<LogSession, StoredLog> = Collections.synchronizedMap(IdentityHashMap())

    override val changes: StateFlow<Long> = _changes.asStateFlow()

    private val calibration: StateFlow<CalibrationState>? by lazy {
        runCatching { calibrationState() }.getOrNull()?.also { states ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                states.map { it.allTableDefinitions to it.isReading }.distinctUntilChanged().drop(1).collect { bump() }
            }
        }
    }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            logStore.changes.collect { storeTick ->
                _changes.value = storeTick + choiceTick.get()
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(controller.userProfiles, controller.profileVersion, ::Pair).drop(1).collect { bump() }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            controller.openCar.map { it?.id }.distinctUntilChanged().collect { open ->
                retries.values.removeIf { (carId, job) -> (carId != open).also { left -> if (left) job.cancel() } }
                analysisRetries.values.removeIf { (carId, job) -> (carId != open).also { left -> if (left) job.cancel() } }
            }
        }
    }

    override fun effectiveSettingsFor(car: Car): ConfigurationProfile? = controller.effectiveSettingsFor(car)

    private fun key(carId: String, toolKey: String) = "$carId/$toolKey"

    private fun bump() {
        _changes.value = logStore.changes.value + choiceTick.incrementAndGet()
    }

    override fun listCar(car: Car): Map<Int, List<StoredLog>> = logStore.listCar(car)
    override fun listCarCached(car: Car): CarLogListing {
        val listing = logStore.listCarNow(car)
        if (listing.unread.isNotEmpty()) scheduleDiscovery(car.id, listing.unread)
        listing.unreadable.forEach { retryWhileOpen(car.id, it) }
        return listing
    }

    private fun scheduleDiscovery(carId: String, files: List<File>) {
        val fresh = files.filter { discovering.add(it) }
        if (fresh.isEmpty()) return
        analysisScope.launch {
            try {
                logStore.detect(fresh, carId)
            } finally {
                discovering.removeAll(fresh.toSet())
            }
            fresh.filter { logStore.isUnreadable(it, carId) }.forEach { retryWhileOpen(carId, it) }
            // Whatever the reads found, a listing called these files unread.
            bump()
        }
    }

    private fun retryWhileOpen(carId: String, file: File) {
        if (controller.openCar.value?.id != carId) return
        retries.compute(file) { _, running ->
            running?.takeIf { it.first == carId && it.second.isActive }
                ?: (carId to analysisScope.launch { retry(carId, file) })
        }
    }

    /** Tries [file] again, after ever longer pauses, while [carId] stays open and the file has no answer. */
    private suspend fun retry(carId: String, file: File) {
        var pause = FIRST_RETRY_MILLIS
        while (true) {
            delay(pause)
            if (controller.openCar.value?.id != carId) return
            pause = (pause * 2).coerceAtMost(LONGEST_RETRY_MILLIS)
            // A file that changed is unread again and may be in discovery's hands.
            if (!discovering.add(file)) continue
            try {
                val forgotten = logStore.forgetFailures(file)
                if (!file.isFile) {
                    if (forgotten) bump()
                    return
                }
                if (forgotten) pause = FIRST_RETRY_MILLIS
                if (logStore.detect(listOf(file), carId)) bump()
                if (logStore.isRead(file, carId)) return
                // It changed while it was being tried: what is there now has not been tried.
                if (!logStore.isUnreadable(file, carId)) pause = FIRST_RETRY_MILLIS
            } finally {
                discovering.remove(file)
            }
        }
    }

    override fun list(carId: String, revision: Int): List<StoredLog> = logStore.list(carId, revision)
    override fun count(carId: String, revision: Int): Int = logStore.count(carId, revision)
    override fun find(carId: String, logId: String): StoredLog? = logStore.find(carId, logId)

    override fun import(car: Car, revision: Int, files: List<File>): List<ImportResult> = arriving(car.id) {
        // Asked before the files are filed: they are what changes the answer.
        val before = controller.store.cars.value.firstOrNull { it.id == car.id } ?: car
        val onTarget = targetNow(before) == revision
        val results = logStore.import(car, revision, files)
        val arrived = results.filterIsInstance<ImportResult.Imported>()
        if (!onTarget || arrived.isEmpty()) return@arriving results
        val first = arrived.mapNotNull { LogRange.dateOf(it.log, ZoneId.systemDefault()) }.minOrNull()
        try {
            markFromLogs(before, revision, first)
            results
        } catch (e: Exception) {
            results + ImportResult.Refused(
                "car.json", "${revLabel(revision)} is not marked on the car: ${e.message ?: e.javaClass.simpleName}",
            )
        }
    }

    override fun saveRecording(car: Car, revision: Int, session: LogSession, fileName: String): ImportResult = arriving(car.id) {
        val kept = unmarked[session]?.takeIf { it.carId == car.id && it.revision == revision && it.file.isFile }
        val result = kept?.let { ImportResult.Imported(fileName, it) }
            ?: logStore.saveRecording(car, revision, session, fileName)
        // [car] is the car as it was at Start, so the revision's right to the mark is the one it had then.
        if (result !is ImportResult.Imported || session.sampleCount == 0 ||
            CarLogLibraryRepository.logTarget(car, CarLogListing(emptyMap()))?.number != revision
        ) {
            return@arriving result
        }
        val started = Instant.ofEpochMilli(session.startTime).atZone(ZoneId.systemDefault()).toLocalDate()
        try {
            markFromLogs(car, revision, started)
        } catch (e: Exception) {
            unmarked[session] = result.log
            throw LogSavedButNotMarked(result.log, e)
        }
        unmarked.remove(session)
        result
    }

    /** One arrival at a time per car: what one of them finds decides what it may mark. */
    private fun <T> arriving(carId: String, block: () -> T): T = synchronized(arrivals.getOrPut(carId) { Any() }, block)

    private fun targetNow(car: Car): Int? {
        var listing = logStore.listCarNow(car)
        if (listing.unread.isNotEmpty() && logStore.detect(listing.unread, car.id)) listing = logStore.listCarNow(car)
        return CarLogLibraryRepository.logTarget(car, listing)?.number
    }

    /**
     * Moves the mark to [number] because logs arrived there, unless the mark was moved since [seen]. A date the
     * revision already has stays; [first] only fills an empty one.
     */
    private fun markFromLogs(seen: Car, number: Int, first: LocalDate?) {
        controller.store.updateCar(seen.id) { now ->
            if (now.mark() != seen.mark() || now.mark().first == number || now.revisions.none { it.number == number }) {
                now
            } else {
                now.copy(
                    revisions = now.revisions.map {
                        if (it.number == number) it.copy(onTheCar = true, flashedOn = it.flashedOn ?: first?.toString())
                        else it.copy(onTheCar = false)
                    }
                )
            }
        }
    }

    private fun Car.mark(): Pair<Int?, Int?> = revisions.firstOrNull { it.onTheCar }?.number to manualMarkThroughRevision

    override fun moveToRevision(car: Car, logId: String, targetRevision: Int): StoredLog {
        val moved = logStore.moveToRevision(car, logId, targetRevision)
        if (moved.id != logId) {
            val prefix = "${car.id}/"
            var remapped = false
            for ((k, choice) in choices.entries.toList()) {
                if (k.startsWith(prefix) && logId in choice.ids) {
                    val targetWasPickedByHand = moved.id in choice.ids && moved.id !in choice.autoImportedIds
                    val keepAutomatic = logId in choice.autoImportedIds && !targetWasPickedByHand
                    val otherAutomaticIds = choice.autoImportedIds - logId - moved.id
                    choices[k] = choice.copy(
                        ids = (choice.ids - logId) + moved.id,
                        autoImportedIds = if (keepAutomatic) otherAutomaticIds + moved.id else otherAutomaticIds,
                    )
                    remapped = true
                }
            }
            if (remapped) bump()
        }
        return moved
    }

    private fun cachedHack5120(car: Car): Map<Int, Boolean> = buildMap {
        for (revision in car.revisions) {
            val file = controller.store.revisionBin(car.id, revision.number)
            ProjectPlatforms.cachedHack5120(car, file, revision)?.let { put(revision.number, it) }
        }
        controller.store.cachedOpenBinHack5120(car)?.let { put(CarLogLibraryRepository.UNASSIGNED_REVISION, it) }
    }

    private fun resolveHack5120(car: Car, cached: Map<Int, Boolean>): Map<Int, Boolean> = buildMap {
        putAll(cached)
        for (revision in car.revisions) {
            if (revision.number !in cached) put(revision.number, controller.store.platformOfRevision(car, revision).hack5120)
        }
        if (CarLogLibraryRepository.UNASSIGNED_REVISION !in cached) {
            put(CarLogLibraryRepository.UNASSIGNED_REVISION, controller.store.platformOfOpenBin(car).hack5120)
        }
    }

    override fun resolvedRevisionHack5120(car: Car): Map<Int, Boolean> {
        val cached = cachedHack5120(car)
        if (cached.size < car.revisions.size + 1 && resolvingPlatforms.add(car.id)) {
            analysisScope.launch {
                try {
                    resolveHack5120(car, cached)
                } finally {
                    resolvingPlatforms.remove(car.id)
                    bump()
                }
            }
        }
        return cached
    }

    override fun analysisSnapshot(car: Car): CarLogAnalysisSnapshot {
        val listing = listCarCached(car)
        val platforms = cachedHack5120(car)
        val req = buildAnalysisRequest(car, listing.byRevision, platforms)
        val needed = listing.byRevision.filterValues { it.isNotEmpty() }.keys + listOfNotNull(defaultRevision(car)?.number)
        if (!platforms.keys.containsAll(needed)) {
            scheduleAnalysis(req)
            return CarLogAnalysisSnapshot.EMPTY
        }
        lastAnalysisRequests[car.id] = req
        val snapshot = analyzer.peekSnapshot(req)
        if (!snapshot.ready) {
            scheduleAnalysis(req)
        }
        analyzer.failedFiles(req).forEach { retryAnalysisWhileOpen(car.id, it) }
        val reading = calibration?.value?.let { it.isReading && it.binParseError == null } == true
        // A log still to be read may change what agrees.
        return snapshot.copy(ready = snapshot.ready && listing.unread.isEmpty(), definitionsPending = reading)
    }

    private fun buildAnalysisRequest(
        car: Car,
        logsByRev: Map<Int, List<StoredLog>>,
        platforms: Map<Int, Boolean>,
    ): RevisionLogAnalyzer.AnalysisRequest {
        val refRev = onTheCar(car)?.number ?: defaultRevision(car)?.number
        val headerConfig = LogChannelCheck.headerConfigFor(effectiveSettingsFor(car))
        // Definitions still being read may be the last car's: say nothing about fuel until they are in.
        val calState = calibration?.value?.takeUnless { it.isReading }
        val assignments = car.definitionFor(refRev)?.maps?.ifEmpty { car.setup.maps } ?: car.setup.maps
        val fuelDefs = if (calState != null && (calState.tables.isNotEmpty() || calState.allTableDefinitions.isNotEmpty())) {
            FuelChangeBoundary.selectFuelDefinitions(
                family = car.family,
                tables = calState.tables,
                assignments = assignments,
                allDefinitions = calState.allTableDefinitions,
            )
        } else {
            emptyList()
        }
        val tables = calState?.tables.orEmpty()
        fun named(name: String) = tables.firstOrNull { it.first.tableName.equals(name, ignoreCase = true) }
            ?.let { MapSlotResolver.liveVariant(it, tables) }
        fun assigned(slot: CalibrationMapSlot) = MapSlotResolver.resolve(car.setup.maps[slot.storageKey], tables)
        val mlhfm = assigned(CalibrationMapSlot.MLHFM) ?: named("MLHFM")
        val module = EcuModules.forPlatform(car.family)
        val ignitionPolicy = module.writeTargetPolicy
        val discoveredIgnition = if (ignitionPolicy.supportsMapSwitching) {
            val catalog = ignitionPolicy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, tables)
            (catalog.gasolineSlots + catalog.ethanolSlots).map { it.definition }
        } else emptyList()
        val configuredSwitches = if (calState?.hasMed17Switches == true) car.setup.kfzwSwitchMaps.mapNotNull { ref ->
            MapSlotResolver.resolve(MapAssignment(ref.tableName, ref.tableDescription, ref.unit), tables)?.first
        } else emptyList()
        val nativeIgnition = listOfNotNull((assigned(CalibrationMapSlot.KFZW) ?: named("KFZW"))?.first, named("KFZW2")?.first)
        val veTables = listOfNotNull(
            KfurlSolver.selectKfurl(tables, assigned(CalibrationMapSlot.KFURL)).table?.first,
            KfprgSolver.selectKfprg(tables, assigned(CalibrationMapSlot.KFPRG)).table?.first,
            assigned(CalibrationMapSlot.KFPBRK)?.first,
        )
        val hack5120 = module.workflow.capabilities.has5120Hack &&
            (calState?.platformAnswer?.takeIf { it.carId == car.id }?.platform?.hack5120 ?: car.hack5120)
        val gainEntries = resolvePidGainMaps(tables, module.mapCatalog, hack5120, ::assigned).first
        val correctionDefinitions = mapOf(
            CorrectionMapGroup.FUELING to (fuelDefs + listOfNotNull(mlhfm?.first)),
            CorrectionMapGroup.IGNITION to (nativeIgnition + configuredSwitches + discoveredIgnition),
            CorrectionMapGroup.VE to veTables,
            CorrectionMapGroup.PID_GAINS to gainEntries.map { it.table.first },
        )
        val revBins = if (fuelDefs.isNotEmpty() || correctionDefinitions.values.any { it.isNotEmpty() }) {
            car.revisions.associate { rev -> rev.number to controller.store.revisionBin(car.id, rev.number) }
        } else {
            emptyMap()
        }
        return RevisionLogAnalyzer.AnalysisRequest(
            car = car,
            referenceRevision = refRev,
            logsByRevision = logsByRev,
            headerConfig = headerConfig,
            fuelDefinitions = fuelDefs,
            revisionBins = revBins,
            revisionHack5120 = platforms,
            correctionDefinitions = correctionDefinitions,
        )
    }

    private fun scheduleAnalysis(request: RevisionLogAnalyzer.AnalysisRequest) {
        val carId = request.car.id
        pendingRequests[carId] = request
        val existing = activeJobs[carId]
        if (existing != null && existing.isActive) return
        val job = analysisScope.launch {
            try {
                while (true) {
                    val next = pendingRequests.remove(carId) ?: break
                    val scales = resolveHack5120(next.car, next.revisionHack5120)
                    val resolved = next.copy(revisionHack5120 = scales)
                    lastAnalysisRequests[carId] = resolved
                    val updated = analyzer.computeMissing(resolved)
                    analyzer.failedFiles(resolved).forEach { retryAnalysisWhileOpen(carId, it) }
                    if (updated || scales != next.revisionHack5120) bump()
                }
            } finally {
                activeJobs.remove(carId)
                // If another request arrived right as we exited, re-trigger.
                if (pendingRequests.containsKey(carId)) {
                    pendingRequests[carId]?.let { scheduleAnalysis(it) }
                }
            }
        }
        activeJobs[carId] = job
    }

    private fun retryAnalysisWhileOpen(carId: String, file: File) {
        if (controller.openCar.value?.id != carId) return
        analysisRetries.compute(file) { _, running ->
            running?.takeIf { it.first == carId && it.second.isActive }
                ?: (carId to analysisScope.launch { retryAnalysis(carId, file) })
        }
    }

    /** Retries analysis of [file] with exponential backoff while [carId] remains open (#549). */
    private suspend fun retryAnalysis(carId: String, file: File) {
        var pause = FIRST_RETRY_MILLIS
        while (true) {
            delay(pause)
            if (controller.openCar.value?.id != carId) return
            pause = (pause * 2).coerceAtMost(LONGEST_RETRY_MILLIS)
            if (!file.isFile) {
                if (analyzer.forgetFailures(file)) bump()
                return
            }
            val req = lastAnalysisRequests[carId] ?: return
            val updated = analyzer.computeMissing(req, retryFiles = setOf(file))
            if (updated) bump()
            if (file !in analyzer.failedFiles(req)) return
        }
    }

    override fun onTheCar(car: Car): Revision? =
        car.revisions.firstOrNull { it.onTheCar }

    override fun defaultRevision(car: Car): Revision? =
        car.resolvedActiveRevision()

    override fun getChoice(carId: String, toolKey: String): CarLogLibraryRepository.ToolLogChoice? =
        choices[key(carId, toolKey)]

    override fun setChoice(carId: String, toolKey: String, choice: CarLogLibraryRepository.ToolLogChoice) {
        choices[key(carId, toolKey)] = choice
        bump()
    }

    override fun resetChoice(carId: String, toolKey: String) {
        choices.remove(key(carId, toolKey))
        bump()
    }

    override fun reloadCount(carId: String, toolKey: String): Int =
        reloads[key(carId, toolKey)] ?: 0

    override fun bumpReload(carId: String, toolKey: String) {
        val k = key(carId, toolKey)
        reloads.merge(k, 1, Int::plus)
        bump()
    }

    override fun clearChoices() {
        choices.clear()
        reloads.clear()
        bump()
    }

    override fun close() {
        analysisScope.cancel()
        scope.cancel()
    }

    private companion object {
        const val FIRST_RETRY_MILLIS = 2_000L
        const val LONGEST_RETRY_MILLIS = 60_000L
    }
}
