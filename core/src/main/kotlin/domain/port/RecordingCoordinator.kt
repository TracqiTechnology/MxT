package domain.port

import data.logger.LogSession
import data.logger.LoggerManager
import data.logger.LoggerStatus
import data.logs.ImportResult
import data.project.Car
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** What happened to the last recording: nothing yet, saved into a revision, or not saved. */
sealed interface RecordingSaveStatus {
    data object None : RecordingSaveStatus
    data class Saved(val revision: Int, val fileName: String) : RecordingSaveStatus
    /** [savedAs] is the log's name when it is stored and only the revision's mark is not. */
    data class Failed(val revision: Int?, val reason: String, val savedAs: String? = null) : RecordingSaveStatus
}

/**
 * App-scoped coordinator that owns:
 * 1. Per-car persistent [LoggerManager] instances (so leaving the Logger screen does not drop
 *    an active connection or recording).
 * 2. Background recording watches that freeze the destination revision when logging starts and
 *    persist the completed recording through [CarLogLibraryRepository] even after the user
 *    navigates away from Logger.
 * 3. The recording guard preventing app quit or car/customer switching while a recording is active.
 *
 * Replaces the global `LoggerHolder`, `LoggerRecorder`, and `RecordingGuard` singletons.
 */
class RecordingCoordinator(
    private val projects: AppProjectRepository,
    private val logs: CarLogLibraryRepository,
    private val dispatchers: DispatcherProvider,
) : Closeable {

    enum class Phase { IDLE, RECORDING, SAVING }

    enum class Reason { QUIT, SWITCH }

    /** Where a recording goes: the car as it was, and the revision new logs went to, when the recording started. */
    data class Target(val car: Car, val revision: Int)

    class Pending(val reason: Reason, val action: () -> Unit)

    inner class Watch internal constructor(
        val logger: LoggerManager,
        @Volatile var car: Car,
    ) {
        private val _phase = MutableStateFlow(Phase.IDLE)
        val phase: StateFlow<Phase> = _phase.asStateFlow()

        private val _save = MutableStateFlow<RecordingSaveStatus>(RecordingSaveStatus.None)
        val save: StateFlow<RecordingSaveStatus> = _save.asStateFlow()

        private val _target = MutableStateFlow<Target?>(null)
        val target: StateFlow<Target?> = _target.asStateFlow()

        @Volatile private var pendingTarget: Target? = null
        @Volatile private var lastRecording: LogSession? = null
        @Volatile private var loggingStartedWhileSaving: Boolean = false
        private val stateMutex = Mutex()
        internal var job: Job? = null

        /** Freezes the destination at Start: where new logs go right now. */
        fun begin(car: Car) {
            this.car = car
            pendingTarget = freeze(car)
        }

        /** Forgets the last save's outcome, for the next log. Does nothing while a recording runs or is written. */
        fun dismissSaved() {
            if (_phase.value == Phase.IDLE) _save.value = RecordingSaveStatus.None
        }

        /** Saves the last recording again after a failed save, into the same revision. */
        fun retry() {
            val recording = lastRecording ?: return
            if (!_phase.compareAndSet(Phase.IDLE, Phase.SAVING)) return
            scope.launch { persistAfterEnteringSaving(recording) }
        }

        internal suspend fun onStatus(status: LoggerStatus) {
            val recordingToSave: LogSession? = stateMutex.withLock {
                if (status == LoggerStatus.LOGGING) {
                    when (_phase.value) {
                        Phase.IDLE -> {
                            _save.value = RecordingSaveStatus.None
                            _target.value = pendingTarget ?: freeze(car)
                            pendingTarget = null
                            _phase.value = Phase.RECORDING
                        }
                        Phase.SAVING -> {
                            loggingStartedWhileSaving = true
                        }
                        Phase.RECORDING -> Unit
                    }
                    null
                } else if (_phase.value == Phase.RECORDING) {
                    val recording = logger.session.value
                    if (recording != null && recording.sampleCount > 0) {
                        lastRecording = recording
                        _phase.value = Phase.SAVING
                        recording
                    } else {
                        _phase.value = Phase.IDLE
                        null
                    }
                } else {
                    null
                }
            }
            if (recordingToSave != null) {
                persistAfterEnteringSaving(recordingToSave)
            }
        }

        internal suspend fun ensureStoppedAndSaved() {
            if (logger.status.value == LoggerStatus.LOGGING) {
                onStatus(LoggerStatus.LOGGING)
                logger.stopLogging()
                // Drive the post-stop transition directly so a conflated CONNECTED->LOGGING->CONNECTED
                // round-trip on StateFlow can never skip saving or leave phase wedged at RECORDING.
                onStatus(logger.status.value)
            }
        }

        private suspend fun persistAfterEnteringSaving(initialRecording: LogSession) {
            var currentRecording: LogSession? = initialRecording
            while (currentRecording != null) {
                val saving = _target.value
                val recording = currentRecording
                checkNotNull(saving) { "a recording has a destination from its start" }
                val name = "mxt_log_" + Instant.ofEpochMilli(recording.startTime)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)) + ".csv"
                _save.value = try {
                    val result = withContext(dispatchers.io) {
                        logs.saveRecording(saving.car, saving.revision, recording, name)
                    }
                    when (result) {
                        is ImportResult.Imported -> RecordingSaveStatus.Saved(saving.revision, result.log.name)
                        is ImportResult.AlreadyIn -> RecordingSaveStatus.Saved(result.revision, result.log.name)
                        is ImportResult.Refused -> RecordingSaveStatus.Failed(saving.revision, result.reason)
                        is ImportResult.Failed -> RecordingSaveStatus.Failed(saving.revision, result.reason)
                    }
                } catch (e: LogSavedButNotMarked) {
                    RecordingSaveStatus.Failed(saving.revision, e.message.orEmpty(), savedAs = e.log.name)
                }
                currentRecording = stateMutex.withLock {
                    val startedDuringSave = loggingStartedWhileSaving
                    loggingStartedWhileSaving = false
                    if (logger.status.value == LoggerStatus.LOGGING) {
                        _save.value = RecordingSaveStatus.None
                        _target.value = pendingTarget ?: freeze(car)
                        pendingTarget = null
                        _phase.value = Phase.RECORDING
                        null
                    } else if (startedDuringSave) {
                        val nextRec = logger.session.value
                        if (nextRec != null && nextRec !== recording && nextRec.sampleCount > 0) {
                            _target.value = pendingTarget ?: freeze(car)
                            pendingTarget = null
                            lastRecording = nextRec
                            nextRec
                        } else {
                            _phase.value = Phase.IDLE
                            null
                        }
                    } else {
                        _phase.value = Phase.IDLE
                        null
                    }
                }
            }
        }

        /** True while the logger records or the recording is being written. */
        val busy: Boolean get() = _phase.value != Phase.IDLE || logger.status.value == LoggerStatus.LOGGING
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val managers = mutableMapOf<String, LoggerManager>()
    private val watches = IdentityHashMap<LoggerManager, Watch>()
    private val quitInProgress = AtomicBoolean(false)

    private val _pending = MutableStateFlow<Pending?>(null)
    val pending: StateFlow<Pending?> = _pending.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    @Synchronized
    fun getOrCreateLogger(key: String, create: () -> LoggerManager): LoggerManager =
        managers.getOrPut(key, create)

    @Synchronized
    fun allLoggers(): List<LoggerManager> = managers.values.toList()

    @Synchronized
    fun clearLoggers() {
        managers.clear()
    }

    private fun freeze(car: Car): Target {
        val current = projects.openCar.value?.takeIf { it.id == car.id } ?: car
        val target = CarLogLibraryRepository.logTarget(current, logs.listCarCached(current))
        return Target(current, target?.number ?: CarLogLibraryRepository.UNASSIGNED_REVISION)
    }

    /** The watch of [logger] for [car]; started on first use and kept after the screen that asked is gone. */
    @Synchronized
    fun watch(logger: LoggerManager, car: Car): Watch {
        val existing = watches[logger]
        if (existing != null) {
            existing.car = car
            return existing
        }
        val watch = Watch(logger, car)
        watches[logger] = watch
        watch.job = scope.launch { logger.status.collect { watch.onStatus(it) } }
        return watch
    }

    /** The loggers that record or are saving a recording now. */
    @Synchronized
    fun active(): List<Watch> = watches.values.filter { it.busy }

    /**
     * Stops every recording and waits until each is written. Null when everything is saved, else the
     * reason one is not (the recording stays in memory, its Retry is on the Logger screen).
     */
    suspend fun stopAndSaveAll(): String? {
        for (watch in active()) {
            watch.ensureStoppedAndSaved()
            val settled = withTimeoutOrNull(30_000) { watch.phase.first { it == Phase.IDLE } }
            if (settled == null) return "the recording did not finish writing"
            (watch.save.value as? RecordingSaveStatus.Failed)?.let { return it.reason }
        }
        return null
    }

    /** Disconnects every logger this coordinator started so native ports / ME7Logger.exe do not outlive it. */
    suspend fun disconnectAll(skipBusy: Boolean = false) {
        val loggers = synchronized(this) { watches.keys.toList() + managers.values.toList() }
        for (logger in loggers.distinct()) {
            if (skipBusy) {
                val watch = synchronized(this) { watches[logger] }
                if (watch != null && watch.busy) continue
            }
            runCatching { withTimeoutOrNull(5_000) { logger.disconnect() } }
        }
    }

    @Synchronized
    private fun hasLoggers(): Boolean = watches.isNotEmpty() || managers.isNotEmpty()

    /**
     * Runs [action] when nothing records, else opens the guard dialog first.
     *
     * On [Reason.QUIT], when any logger instances exist, disconnects them asynchronously on the
     * coordinator's background scope (never blocking the Swing EDT via `runBlocking`) and then
     * invokes [action] on [DispatcherProvider.main].
     */
    fun request(reason: Reason, action: () -> Unit) {
        // Ignore re-entrant quit or switch requests while async QUIT teardown is already running.
        if (quitInProgress.get()) return
        if (active().isEmpty()) {
            if (reason == Reason.QUIT && hasLoggers()) {
                if (!quitInProgress.compareAndSet(false, true)) return
                scope.launch {
                    try {
                        // Save any recording started while another logger was disconnecting,
                        // and keep quitInProgress held until action() finishes on dispatchers.main.
                        var attempts = 0
                        while (attempts < 3) {
                            attempts++
                            if (active().isNotEmpty()) {
                                val failure = stopAndSaveAll()
                                if (failure != null) {
                                    _error.value = failure
                                    _pending.value = Pending(reason, action)
                                    return@launch
                                }
                            }
                            disconnectAll(skipBusy = true)
                            if (active().isEmpty()) break
                        }
                        if (active().isNotEmpty()) {
                            // Keep error null so RecordingGuardDialog still offers "Stop and save".
                            _error.value = null
                            _pending.value = Pending(reason, action)
                            return@launch
                        }
                        withContext(dispatchers.main) { action() }
                    } finally {
                        quitInProgress.set(false)
                    }
                }
            } else {
                action()
            }
        } else {
            _error.value = null
            _pending.value = Pending(reason, action)
        }
    }

    suspend fun stopAndSave(pending: Pending) {
        val failure = stopAndSaveAll()
        if (failure != null) {
            _error.value = failure
            return
        }
        leave(pending)
    }

    suspend fun leave(pending: Pending) {
        disconnectAll()
        _pending.value = null
        _error.value = null
        withContext(dispatchers.main) { pending.action() }
    }

    fun keepRecording() {
        _pending.value = null
        _error.value = null
    }

    /** Forgets every watch and cached logger; tests start each session clean. */
    @Synchronized
    fun reset() {
        watches.values.forEach { it.job?.cancel() }
        watches.clear()
        managers.clear()
        _pending.value = null
        _error.value = null
    }

    override fun close() {
        reset()
        scope.cancel()
    }
}
