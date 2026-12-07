package ui.screens.logger

import data.logger.LogSession
import data.logger.LoggerManager
import data.logger.LoggerStatus
import data.logs.ImportResult
import data.logs.ProjectAccess
import data.project.Car
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.IdentityHashMap

/**
 * Watches the loggers of the open cars for as long as the app runs, not for as long as the Logger screen is
 * shown: a recording that ends while another screen is open is still saved, into the revision that was on the
 * car when it started.
 */
internal object LoggerRecorder {
    enum class Phase { IDLE, RECORDING, SAVING }

    /** Where a recording goes: the car as it was and the revision on it when the recording started. */
    data class Target(val car: Car, val revision: Int)

    class Watch internal constructor(val logger: LoggerManager, @Volatile var car: Car) {
        private val _phase = MutableStateFlow(Phase.IDLE)
        val phase: StateFlow<Phase> = _phase.asStateFlow()

        private val _save = MutableStateFlow<RecordingSave>(RecordingSave.None)
        val save: StateFlow<RecordingSave> = _save.asStateFlow()

        private val _target = MutableStateFlow<Target?>(null)

        /** The frozen destination of the running (or last) recording. */
        val target: StateFlow<Target?> = _target.asStateFlow()

        @Volatile private var pending: Target? = null
        @Volatile private var lastRecording: LogSession? = null
        internal var job: Job? = null

        /** Freezes the destination at Start: the revision on the car right now. */
        fun begin(car: Car) {
            this.car = car
            pending = freeze(car)
        }

        /** Saves the last recording again after a failed save, into the same revision. */
        fun retry() {
            val recording = lastRecording ?: return
            if (_phase.value != Phase.IDLE) return
            scope.launch { persist(recording) }
        }

        internal suspend fun onStatus(status: LoggerStatus) {
            if (status == LoggerStatus.LOGGING) {
                if (_phase.value == Phase.IDLE) {
                    _save.value = RecordingSave.None
                    _target.value = pending ?: freeze(car)
                    pending = null
                    _phase.value = Phase.RECORDING
                }
            } else if (_phase.value == Phase.RECORDING) {
                val recording = logger.session.value
                if (recording != null && recording.sampleCount > 0) {
                    lastRecording = recording
                    persist(recording)
                } else {
                    _phase.value = Phase.IDLE
                }
            }
        }

        private suspend fun persist(recording: LogSession) {
            val saving = _target.value
            _phase.value = Phase.SAVING
            _save.value = if (saving == null) {
                RecordingSave.Failed(null, "no revision was on the car when the recording started")
            } else {
                val name = "mxt_log_" + Instant.ofEpochMilli(recording.startTime)
                    .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".csv"
                val result = withContext(Dispatchers.IO) {
                    ProjectAccess.logs().saveRecording(saving.car, saving.revision, recording, name)
                }
                when (result) {
                    is ImportResult.Imported -> RecordingSave.Saved(saving.revision, result.log.name)
                    is ImportResult.AlreadyIn -> RecordingSave.Saved(result.revision, result.log.name)
                    is ImportResult.Refused -> RecordingSave.Failed(saving.revision, result.reason)
                    is ImportResult.Failed -> RecordingSave.Failed(saving.revision, result.reason)
                }
            }
            _phase.value = Phase.IDLE
        }

        /** True while the logger records or the recording is being written. */
        val busy: Boolean get() = _phase.value != Phase.IDLE || logger.status.value == LoggerStatus.LOGGING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val watches = IdentityHashMap<LoggerManager, Watch>()

    private fun freeze(car: Car): Target? {
        val current = ProjectAccess.car()?.takeIf { it.id == car.id } ?: car
        return ProjectAccess.onTheCar(current)?.let { Target(current, it.number) }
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
            if (watch.logger.status.value == LoggerStatus.LOGGING) watch.logger.stopLogging()
            val settled = withTimeoutOrNull(30_000) { watch.phase.first { it == Phase.IDLE } }
            if (settled == null) return "the recording did not finish writing"
            (watch.save.value as? RecordingSave.Failed)?.let { return it.reason }
        }
        return null
    }

    /** Disconnects every logger the app started (ME7Logger.exe and the native ports must not outlive it). */
    suspend fun disconnectAll() {
        val loggers = synchronized(this) { watches.keys.toList() } + LoggerHolder.all()
        for (logger in loggers.distinct()) runCatching { withTimeoutOrNull(5_000) { logger.disconnect() } }
    }

    /** Forgets every watch; the tests start each session clean. */
    @Synchronized
    fun reset() {
        watches.values.forEach { it.job?.cancel() }
        watches.clear()
    }
}
