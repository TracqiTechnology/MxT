package data.adapter

import data.contract.AfrLogFileContract
import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.afrlog.AfrLogParser
import data.parser.me7log.AlphaNLogParser
import data.parser.me7log.GearLogParser
import data.parser.me7log.LogLoadProgress
import data.parser.me7log.Me7LogParser
import data.parser.me7log.WdkugdnLogParser
import data.parser.med17log.Med17LogParser
import domain.math.map.Map3d
import domain.model.drivetrain.GearRow
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.intaketemp.IntakeTempLogs
import domain.model.intaketemp.IntakeTempRow
import domain.model.kfmiop.Kfmiop
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.kfzw.KfzwKnockOverlays
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.port.ClosedLoopLogOutcome
import domain.port.DispatcherProvider
import domain.port.FuelTrimLogOutcome
import domain.port.KfvpdksdLogOutcome
import domain.port.LogSessionRepository
import domain.port.OpenLoopLogsOutcome
import domain.port.WidebandLogsOutcome
import domain.port.ParsedWdkugdnLogs
import domain.port.WdkugdnCamLog
import domain.port.WdkugdnCamSample
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import ecu.shared.Me7StyleLogAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-car [LogSessionRepository] implementation wrapping stateless [Me7LogParser], [AfrLogParser],
 * and [Med17LogParser] calls with structured coroutine cancellation and generation guards.
 *
 * Strictly isolated per `CarScope` — never collects or mutates global log-parser singletons.
 */
class ParserLogSessionRepository(
    private val dispatchers: DispatcherProvider,
    private val headersProvider: () -> LogHeaderConfig = { LogHeaderConfig.DEFAULT },
    private val revisionHack5120: ((File) -> Boolean)? = null,
) : LogSessionRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val closedLoopGeneration = AtomicLong(0L)
    private val openLoopGeneration = AtomicLong(0L)
    private val widebandGeneration = AtomicLong(0L)
    private val kfvpdksdGeneration = AtomicLong(0L)

    private val _closedLoopLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>>(emptyMap())
    override val closedLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>> = _closedLoopLogs.asStateFlow()

    private val _closedLoopProgress = MutableStateFlow<LogLoadProgress?>(null)
    override val closedLoopProgress: StateFlow<LogLoadProgress?> = _closedLoopProgress.asStateFlow()

    private val _openLoopLogs = MutableStateFlow<List<OpenLoopMe7Log>>(emptyList())
    override val openLoopLogs: StateFlow<List<OpenLoopMe7Log>> = _openLoopLogs.asStateFlow()

    private val _widebandLogs = MutableStateFlow<List<OpenLoopWidebandLog>>(emptyList())
    override val widebandLogs: StateFlow<List<OpenLoopWidebandLog>> = _widebandLogs.asStateFlow()

    private val _kfvpdksdLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>?>(null)
    override val kfvpdksdLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>?> = _kfvpdksdLogs.asStateFlow()

    override suspend fun loadClosedLoopFiles(
        files: List<File>,
        label: String,
        holder: String
    ): ClosedLoopLogOutcome {
        val gen = closedLoopGeneration.incrementAndGet()
        _closedLoopProgress.value = LogLoadProgress(0, 0)
        return try {
            withContext(dispatchers.io) {
                val me7Headers = headersProvider().me7
                val parser = Me7LogParser(me7Headers)
                val logMap = parser.parseLogFiles(Me7LogParser.LogType.CLOSED_LOOP, files) { loaded, total ->
                    if (gen == closedLoopGeneration.get()) {
                        _closedLoopProgress.value = LogLoadProgress(loaded, total)
                    }
                }
                if (gen != closedLoopGeneration.get()) {
                    throw CancellationException("Superseded closed-loop log load")
                }
                if (logMap[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                    _closedLoopLogs.value = emptyMap()
                    ClosedLoopLogOutcome.Empty(
                        noClosedLoopDataReason(label, holder, files.isEmpty(), parser.filesWithoutColumns, me7Headers)
                    )
                } else {
                    _closedLoopLogs.value = logMap
                    ClosedLoopLogOutcome.Loaded(logMap, skippedFilesNote(parser.filesWithoutColumns, me7Headers))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (gen == closedLoopGeneration.get()) {
                _closedLoopLogs.value = emptyMap()
            }
            ClosedLoopLogOutcome.Empty("No usable log data in $label: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (gen == closedLoopGeneration.get()) {
                _closedLoopProgress.value = null
            }
        }
    }

    override fun clearClosedLoopLogs() {
        closedLoopGeneration.incrementAndGet()
        _closedLoopProgress.value = null
        _closedLoopLogs.value = emptyMap()
    }

    override suspend fun loadOpenLoopFiles(files: List<File>): OpenLoopLogsOutcome {
        val gen = openLoopGeneration.incrementAndGet()
        return withContext(dispatchers.io) {
            val me7Headers = headersProvider().me7
            val problems = mutableListOf<String>()
            val logs = files.mapNotNull { file ->
                if (gen != openLoopGeneration.get()) throw CancellationException("Superseded open-loop log load")
                try {
                    val parser = Me7LogParser(me7Headers)
                    val logMap = parser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, file)
                    if (logMap[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                        problems += noOpenLoopDataReason(file, parser.filesWithoutColumns[file.name], me7Headers)
                        null
                    } else {
                        OpenLoopMe7Log(file.path, file.name, logMap)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problems += "No usable log data in ${file.name}: ${e.message ?: e.javaClass.simpleName}"
                    null
                }
            }
            if (gen != openLoopGeneration.get()) throw CancellationException("Superseded open-loop log load")
            _openLoopLogs.value = logs
            OpenLoopLogsOutcome(logs, problems)
        }
    }

    override fun clearOpenLoopLogs() {
        openLoopGeneration.incrementAndGet()
        _openLoopLogs.value = emptyList()
    }

    private val _manualOffsets = MutableStateFlow<Map<LogPairKey, Double>>(emptyMap())
    override val manualOffsets: StateFlow<Map<LogPairKey, Double>> = _manualOffsets.asStateFlow()

    override fun setManualOffset(pair: LogPairKey, offsetSeconds: Double?) {
        _manualOffsets.update { if (offsetSeconds == null) it - pair else it + (pair to offsetSeconds) }
    }

    override suspend fun loadWidebandFiles(files: List<File>): WidebandLogsOutcome {
        val gen = widebandGeneration.incrementAndGet()
        return withContext(dispatchers.io) {
            val problems = mutableListOf<String>()
            val logs = files.mapNotNull { file ->
                if (gen != widebandGeneration.get()) throw CancellationException("Superseded AFR log load")
                // One unreadable export is named; the others are still read.
                val logMap = runCatching { AfrLogParser.parseFile(file) }.getOrElse { if (it is Exception) emptyMap() else throw it }
                if (logMap[AfrLogFileContract.TIMESTAMP].isNullOrEmpty()) {
                    problems += noAfrDataReason(file)
                    null
                } else {
                    OpenLoopWidebandLog(file.path, file.name, logMap)
                }
            }
            if (gen != widebandGeneration.get()) throw CancellationException("Superseded AFR log load")
            _widebandLogs.value = logs
            WidebandLogsOutcome(logs, problems)
        }
    }

    override fun clearWidebandLogs() {
        widebandGeneration.incrementAndGet()
        _widebandLogs.value = emptyList()
    }

    override fun extractEmbeddedAfr(
        me7Log: Map<Me7LogFileContract.Header, List<Double>>,
        stoichAfr: Double
    ): Map<String, List<Double>> = AfrLogParser.parseMe7Log(me7Log, stoichAfr)

    override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome =
        withContext(dispatchers.io) {
            try {
                val parser = Med17LogParser(headersProvider().med17)
                val parsedLogs = mutableListOf<Map<Med17LogFileContract.Header, List<Double>>>()
                val skipped = mutableListOf<Pair<String, String>>()
                for (file in files) {
                    try {
                        parsedLogs.add(parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, file))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        skipped.add(file.name to (e.message ?: e::class.simpleName ?: "unreadable"))
                    }
                }
                if (parsedLogs.isEmpty()) {
                    val reason = skipped.joinToString("; ") { "${it.first}: ${it.second}" }
                        .ifEmpty { "No log files to read" }
                    FuelTrimLogOutcome.Failed(reason)
                } else {
                    val merged = FuelTrimAnalyzer.mergeAlignedLogs(parsedLogs)
                    FuelTrimLogOutcome.Loaded(
                        mergedData = merged,
                        loadedCount = parsedLogs.size,
                        skipped = skipped
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FuelTrimLogOutcome.Failed(e.message ?: e.javaClass.simpleName)
            }
        }

    override suspend fun summarizeKfmiopEnvelope(
        ecuModule: EcuModule,
        files: List<File>,
        normalizedKfmiop: Map3d?
    ): Kfmiop.LoggedEnvelopeSummary? = withContext(dispatchers.io) {
        ecuModule.logs.summarizeKfmiopEnvelope(files, normalizedKfmiop, headers = headersProvider())
    }

    override suspend fun parsePlsolLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        hack5120: (File) -> Boolean,
        onProgress: (Int, Int) -> Unit
    ): EcuLogAdapter.ParsedPlsolLogs = withContext(dispatchers.io) {
        val headers = headersProvider()
        val adapter = ecuModule.logs
        if (adapter is Me7StyleLogAdapter) {
            return@withContext adapter.parsePlsolLogs(files, label, onProgress, headers, hack5120)
        }
        val byMode = files.groupBy(hack5120)
        if (byMode.size < 2) {
            ecuModule.logs.parsePlsolLogs(files, label, byMode.keys.singleOrNull() ?: false, onProgress, headers)
        } else {
            var done = 0
            byMode.map { (halved, logs) ->
                ecuModule.logs.parsePlsolLogs(logs, label, halved, { value, _ -> onProgress(done + value, files.size) }, headers)
                    .also { done += logs.size }
            }.inOnePressureScale()
        }
    }

    /** Logs read at different pressure scales as one, in physical hPa. A row without a value a log lacks has NaN. */
    private fun List<EcuLogAdapter.ParsedPlsolLogs>.inOnePressureScale(): EcuLogAdapter.ParsedPlsolLogs {
        fun column(pressure: Boolean = false, of: (EcuLogAdapter.ParsedPlsolLogs) -> List<Double>) = flatMap { logs ->
            val values = of(logs)
            val scale = if (pressure) logs.pressureScale else 1.0
            logs.loadValues.indices.map { (values.getOrNull(it) ?: Double.NaN) * scale }
        }
        return EcuLogAdapter.ParsedPlsolLogs(
            loadValues = column { it.loadValues },
            pressureValues = column(pressure = true) { it.pressureValues },
            baroValues = column(pressure = true) { it.baroValues },
            throttleValues = column { it.throttleValues },
            fupsrlsValues = column { it.fupsrlsValues },
            pbrintsValues = column { it.pbrintsValues },
            intakeTempValues = column { it.intakeTempValues },
            problem = if (all { it.problem != null }) first().problem else null,
            diagnostics = firstNotNullOfOrNull { it.diagnostics },
        )
    }

    override suspend fun loadKfvpdksdFiles(
        files: List<File>,
        label: String,
        holder: String,
        onProgress: (Int, Int) -> Unit
    ): KfvpdksdLogOutcome {
        val gen = kfvpdksdGeneration.incrementAndGet()
        return try {
            withContext(dispatchers.io) {
                val me7Headers = headersProvider().me7
                val parser = Me7LogParser(me7Headers)
                val logMap = parser.parseLogFiles(Me7LogParser.LogType.KFVPDKSD, files) { loaded, total ->
                    if (gen == kfvpdksdGeneration.get()) {
                        onProgress(loaded, total)
                    }
                }
                if (gen != kfvpdksdGeneration.get()) {
                    throw CancellationException("Superseded KFVPDKSD log load")
                }
                if (logMap[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                    _kfvpdksdLogs.value = null
                    KfvpdksdLogOutcome.Empty(
                        noKfvpdksdDataReason(label, holder, files.isEmpty(), parser.filesWithoutColumns, me7Headers)
                    )
                } else {
                    _kfvpdksdLogs.value = logMap
                    KfvpdksdLogOutcome.Loaded(logMap)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (gen == kfvpdksdGeneration.get()) {
                _kfvpdksdLogs.value = null
            }
            KfvpdksdLogOutcome.Empty("No usable log data in $label: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun clearKfvpdksdLogs() {
        kfvpdksdGeneration.incrementAndGet()
        _kfvpdksdLogs.value = null
    }

    override suspend fun analyzeKfzwKnockFiles(
        files: List<File>,
        platform: EcuPlatform,
        target: Map3d,
        switchedTarget: Map3d?,
        safetyMarginFactor: Double
    ): KfzwKnockOverlays? = withContext(dispatchers.io) {
        KfzwKnockOverlay.analyzeFiles(files, platform, target, switchedTarget, safetyMarginFactor)
    }

    override suspend fun analyzeFkkvsFiles(
        files: List<File>,
        baseFkkvs: Map3d,
        minSamplesPerCell: Int,
        trimThresholdPercent: Double,
        dampingFactor: Double
    ): FkkvsAnalysisResult = withContext(dispatchers.io) {
        val samples = FkkvsAnalyzer.loadMe7Files(files)
        FkkvsAnalyzer.analyze(
            samples = samples,
            baseFkkvs = baseFkkvs,
            minSamplesPerCell = minSamplesPerCell,
            trimThresholdPercent = trimThresholdPercent,
            dampingFactor = dampingFactor
        )
    }

    override suspend fun loadIntakeTempRows(files: List<File>, hack5120: (File) -> Boolean): List<IntakeTempRow> =
        withContext(dispatchers.io) { IntakeTempLogs.load(files, hack5120) }

    override suspend fun loadGearRows(file: File): Result<List<GearRow>> =
        withContext(dispatchers.io) {
            try {
                Result.success(GearLogParser.parse(file, headersProvider().me7))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }

    override suspend fun parsePfiSplitFile(file: File): Map<Med17LogFileContract.Header, List<Double>> =
        withContext(dispatchers.io) {
            Med17LogParser(headersProvider().med17).parseLogFile(Med17LogParser.LogType.PFI_SPLIT, file)
        }

    override suspend fun parseWdkugdnLogs(
        files: List<File>,
        camColumn: String
    ): ParsedWdkugdnLogs = withContext(dispatchers.io) {
        val parsed = WdkugdnLogParser.parse(files, headersProvider().me7)
        ParsedWdkugdnLogs(
            logs = parsed.logs.map { log ->
                WdkugdnCamLog(
                    name = log.name,
                    samples = log.samples.map { s -> WdkugdnCamSample(s.rpm, s.throttle, s.cam) }
                )
            },
            refusal = parsed.refusal,
            excludedNote = parsed.excludedNote(camColumn)
        )
    }

    override suspend fun parseAlphaNLogs(files: List<File>): Map<Me7LogFileContract.Header, List<Double>> =
        withContext(dispatchers.io) {
            AlphaNLogParser.parseLogFiles(files, headersProvider().me7)
        }

    override suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
    ): EcuLogAdapter.ParsedLdrpidLogs = parseLdrpidLogs(
        ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress, minThrottleAngle = 80.0,
    )

    override suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        minThrottleAngle: Double,
    ): EcuLogAdapter.ParsedLdrpidLogs = withContext(dispatchers.io) {
        val adapter = ecuModule.logs
        if (adapter is Me7StyleLogAdapter) {
            return@withContext adapter.parseLdrpidLogs(
                files, label, kfldimxXSlope, carIs5120, onProgress, headersProvider(),
                revisionHack5120 ?: { carIs5120 },
            )
        }
        adapter.parseLdrpidLogs(
            files = files,
            label = label,
            emptyMessage = emptyMessage,
            kfldimxXSlope = kfldimxXSlope,
            carIs5120 = carIs5120,
            onProgress = onProgress,
            headers = headersProvider(),
            minThrottleAngle = minThrottleAngle,
        )
    }

    override suspend fun parseOptimizerLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        minThrottleAngle: Double
    ): EcuLogAdapter.ParsedOptimizerLogs = withContext(dispatchers.io) {
        val adapter = ecuModule.logs
        if (adapter is Me7StyleLogAdapter) {
            return@withContext adapter.parseOptimizerLogs(
                files, label, minThrottleAngle, { _, _ -> }, headersProvider(), revisionHack5120 ?: { false },
            )
        }
        adapter.parseOptimizerLogs(
            files = files,
            label = label,
            minThrottleAngle = minThrottleAngle,
            headers = headersProvider(),
        )
    }

    override fun close() {
        closedLoopGeneration.incrementAndGet()
        openLoopGeneration.incrementAndGet()
        widebandGeneration.incrementAndGet()
        kfvpdksdGeneration.incrementAndGet()
        scope.cancel()
    }

    private fun noClosedLoopDataReason(
        source: String,
        holder: String,
        noFiles: Boolean,
        lacking: Map<String, List<Me7LogFileContract.Header>>,
        headers: Map<Me7LogFileContract.Header, String>,
    ): String {
        if (noFiles) return "No usable log data in $source: $holder holds no files."
        if (lacking.isEmpty()) return "No usable log data in $source: no file there has a data row that can be read."
        val detail = lacking.entries.take(3).joinToString(" ") { (file, missing) ->
            "$file lacks ${missing.joinToString { headers[it] ?: it.defaultHeader }}."
        } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
        return "No usable log data in $source. $detail Column names are set in Setup → Log Headers."
    }

    /** For a load that other files fed: each file it left out, with the columns that file lacks. */
    private fun skippedFilesNote(
        lacking: Map<String, List<Me7LogFileContract.Header>>,
        headers: Map<Me7LogFileContract.Header, String>,
    ): String? = Me7LogParser.skippedFilesNote(lacking, headers)

    private fun noOpenLoopDataReason(
        file: File,
        missing: List<Me7LogFileContract.Header>?,
        headers: Map<Me7LogFileContract.Header, String>,
    ): String =
        if (missing == null) {
            "No usable log data in ${file.name}: no data row can be read."
        } else {
            "No usable log data in ${file.name}: it lacks ${missing.joinToString { headers[it] ?: it.defaultHeader }}. " +
                "Column names are set in Setup → Log Headers."
        }

    private fun noAfrDataReason(file: File): String =
        "No usable AFR data in ${file.name}. A Zeitronix export needs the columns " +
            "${AfrLogFileContract.TIMESTAMP}, ${AfrLogFileContract.RPM_HEADER}, ${AfrLogFileContract.TPS_HEADER}, " +
            "${AfrLogFileContract.AFR_HEADER} and ${AfrLogFileContract.BOOST_HEADER}, and data rows that can be read."

    private fun noKfvpdksdDataReason(
        source: String,
        holder: String,
        noFiles: Boolean,
        lacking: Map<String, List<Me7LogFileContract.Header>>,
        headers: Map<Me7LogFileContract.Header, String>,
    ): String {
        val names = listOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER,
            Me7LogFileContract.Header.RPM_COLUMN_HEADER,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER,
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER,
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
        ).map { headers[it] ?: it.defaultHeader }
        val needs = "KFVPDKSD needs a log with the columns ${names.dropLast(1).joinToString()} and ${names.last()}."
        if (noFiles) {
            return "No usable log data in $source: $holder holds no files. $needs"
        }
        val detail = if (lacking.isEmpty()) {
            "No file there has a data row that can be read."
        } else {
            lacking.entries.take(3).joinToString(" ") { (file, missing) ->
                "$file lacks ${missing.joinToString { headers[it] ?: it.defaultHeader }}."
            } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
        }
        return "No usable log data in $source. $needs $detail"
    }
}
