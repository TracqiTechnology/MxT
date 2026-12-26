package data.repository

import data.logger.LogSession
import data.logs.CarLogAnalysisSnapshot
import data.logs.CarLogListing
import data.logs.FuelChangeBoundary
import data.logs.ImportResult
import data.logs.LogChannelCheck
import data.logs.RevisionLogAnalyzer
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.project.Car
import data.project.Revision
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository
import domain.port.DefaultDispatcherProvider
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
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
    }

    private fun key(carId: String, toolKey: String) = "$carId/$toolKey"

    private fun bump() {
        _changes.value = logStore.changes.value + choiceTick.incrementAndGet()
    }

    override fun listCar(car: Car): Map<Int, List<StoredLog>> = logStore.listCar(car)
    override fun listCarCached(car: Car): CarLogListing {
        val listing = logStore.listCarNow(car)
        if (listing.unread.isNotEmpty()) scheduleDiscovery(listing.unread)
        return listing
    }

    private fun scheduleDiscovery(files: List<File>) {
        val fresh = files.filter { discovering.add(it) }
        if (fresh.isEmpty()) return
        analysisScope.launch {
            try {
                logStore.detect(fresh)
            } finally {
                discovering.removeAll(fresh.toSet())
            }
            bump()
        }
    }

    override fun list(carId: String, revision: Int): List<StoredLog> = logStore.list(carId, revision)
    override fun count(carId: String, revision: Int): Int = logStore.count(carId, revision)
    override fun find(carId: String, logId: String): StoredLog? = logStore.find(carId, logId)

    override fun import(car: Car, revision: Int, files: List<File>): List<ImportResult> =
        logStore.import(car, revision, files)

    override fun saveRecording(car: Car, revision: Int, session: LogSession, fileName: String): ImportResult =
        logStore.saveRecording(car, revision, session, fileName)

    override fun moveToRevision(car: Car, logId: String, targetRevision: Int): StoredLog {
        val moved = logStore.moveToRevision(car, logId, targetRevision)
        if (moved.id != logId) {
            val prefix = "${car.id}/"
            var remapped = false
            for ((k, choice) in choices.entries.toList()) {
                if (k.startsWith(prefix) && logId in choice.ids) {
                    choices[k] = choice.copy(ids = (choice.ids - logId) + moved.id)
                    remapped = true
                }
            }
            if (remapped) bump()
        }
        return moved
    }

    override fun analysisSnapshot(car: Car): CarLogAnalysisSnapshot {
        val listing = listCarCached(car)
        val req = buildAnalysisRequest(car, listing.byRevision)
        val snapshot = analyzer.peekSnapshot(req)
        if (!snapshot.ready) {
            scheduleAnalysis(req)
        }
        val reading = calibration?.value?.let { it.isReading && it.binParseError == null } == true
        // A log still to be read may change what agrees.
        return snapshot.copy(ready = snapshot.ready && listing.unread.isEmpty(), definitionsPending = reading)
    }

    private fun buildAnalysisRequest(
        car: Car,
        logsByRev: Map<Int, List<StoredLog>>,
    ): RevisionLogAnalyzer.AnalysisRequest {
        val refRev = onTheCar(car)?.number ?: defaultRevision(car)?.number
        val headerConfig = LogChannelCheck.headerConfigFor(car)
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
        val revBins = if (fuelDefs.isNotEmpty()) {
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
                    val updated = analyzer.computeMissing(next)
                    if (updated) bump()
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
}
