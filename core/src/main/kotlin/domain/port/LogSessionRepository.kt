package domain.port

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.LogLoadProgress
import domain.math.map.Map3d
import domain.model.drivetrain.GearRow
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.model.intaketemp.IntakeTempRow
import domain.model.kfmiop.Kfmiop
import domain.model.kfzw.KfzwKnockOverlays
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Domain outcome of loading ME7/Motronic closed-loop log files.
 */
sealed interface ClosedLoopLogOutcome {
    data class Loaded(
        val data: Map<Me7LogFileContract.Header, List<Double>>,
        /** Names the files left out for lacking columns, and what each lacks; null when every file had them. */
        val skippedNote: String? = null,
    ) : ClosedLoopLogOutcome
    data class Empty(val reason: String) : ClosedLoopLogOutcome
}

/**
 * Domain outcome of loading and aligning MED17 DS1 fuel-trim log files.
 */
sealed interface FuelTrimLogOutcome {
    data class Loaded(
        val mergedData: Map<Med17LogFileContract.Header, List<Double>>,
        val loadedCount: Int,
        val skipped: List<Pair<String, String>>
    ) : FuelTrimLogOutcome

    data class Failed(val message: String) : FuelTrimLogOutcome
}

/** The ME7 logs of Open Loop that were read, and why each of the others was not. */
data class OpenLoopLogsOutcome(val logs: List<OpenLoopMe7Log>, val problems: List<String> = emptyList())

/** The external wideband (Zeitronix) logs that were read, and why each of the others was not. */
data class WidebandLogsOutcome(val logs: List<OpenLoopWidebandLog>, val problems: List<String> = emptyList())

/**
 * Domain outcome of loading ME7 KFVPDKSD log files.
 */
sealed interface KfvpdksdLogOutcome {
    data class Loaded(val data: Map<Me7LogFileContract.Header, List<Double>>) : KfvpdksdLogOutcome
    data class Empty(val reason: String) : KfvpdksdLogOutcome
}

/** Parser-decoupled WDKUGDN cam-angle sample (rpm, throttle angle %, intake cam °KW). */
data class WdkugdnCamSample(val rpm: Double, val throttle: Double, val cam: Double)

/** Parser-decoupled WDKUGDN log containing usable cam-angle samples. */
data class WdkugdnCamLog(val name: String, val samples: List<WdkugdnCamSample>)

/** Parser-decoupled outcome of reading WDKUGDN cam-angle logs. */
data class ParsedWdkugdnLogs(
    val logs: List<WdkugdnCamLog> = emptyList(),
    val refusal: String? = null,
    val excludedNote: String? = null
)

/**
 * Domain port for loading and streaming calibration logs inside a car session, replacing
 * direct access to global `*LogParser` singletons in presentation code.
 */
interface LogSessionRepository {
    val closedLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>>
    val closedLoopProgress: StateFlow<LogLoadProgress?>

    val openLoopLogs: StateFlow<List<OpenLoopMe7Log>>
    val widebandLogs: StateFlow<List<OpenLoopWidebandLog>>

    val kfvpdksdLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>?>

    suspend fun loadClosedLoopFiles(
        files: List<File>,
        label: String,
        holder: String = "it"
    ): ClosedLoopLogOutcome

    fun clearClosedLoopLogs()

    /** Reads each of [files] as a log of its own: Open Loop pairs every one with the wideband log recorded with it. */
    suspend fun loadOpenLoopFiles(files: List<File>): OpenLoopLogsOutcome
    fun clearOpenLoopLogs()

    /** The pairs the user aligned by hand, wideband time minus ME7 time in seconds. They last as long as the car is open. */
    val manualOffsets: StateFlow<Map<LogPairKey, Double>>

    /** Sets the offset of [pair]; null goes back to the automatic alignment. */
    fun setManualOffset(pair: LogPairKey, offsetSeconds: Double?)

    suspend fun loadWidebandFiles(files: List<File>): WidebandLogsOutcome
    fun clearWidebandLogs()

    fun extractEmbeddedAfr(
        me7Log: Map<Me7LogFileContract.Header, List<Double>>,
        stoichAfr: Double
    ): Map<String, List<Double>>

    suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome

    suspend fun summarizeKfmiopEnvelope(
        ecuModule: EcuModule,
        files: List<File>,
        normalizedKfmiop: Map3d?
    ): Kfmiop.LoggedEnvelopeSummary?

    suspend fun parsePlsolLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        hack5120: (File) -> Boolean,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): EcuLogAdapter.ParsedPlsolLogs

    suspend fun loadKfvpdksdFiles(
        files: List<File>,
        label: String,
        holder: String = "it",
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): KfvpdksdLogOutcome

    fun clearKfvpdksdLogs()

    suspend fun analyzeKfzwKnockFiles(
        files: List<File>,
        platform: EcuPlatform,
        target: Map3d,
        switchedTarget: Map3d?,
        safetyMarginFactor: Double
    ): KfzwKnockOverlays?

    suspend fun analyzeFkkvsFiles(
        files: List<File>,
        baseFkkvs: Map3d,
        minSamplesPerCell: Int,
        trimThresholdPercent: Double,
        dampingFactor: Double
    ): FkkvsAnalysisResult

    /** The samples of ME7 [files] the intake temperature calibration reads; see [domain.model.intaketemp.IntakeTempLogs]. */
    suspend fun loadIntakeTempRows(files: List<File>, hack5120: (File) -> Boolean): List<IntakeTempRow>

    /** Aligned positive finite `(rpm, speedKmh)` rows of an ME7 log for gear-band detection. */
    suspend fun loadGearRows(file: File): Result<List<GearRow>>

    suspend fun parsePfiSplitFile(file: File): Map<Med17LogFileContract.Header, List<Double>>

    suspend fun parseWdkugdnLogs(
        files: List<File>,
        camColumn: String
    ): ParsedWdkugdnLogs

    suspend fun parseAlphaNLogs(files: List<File>): Map<Me7LogFileContract.Header, List<Double>>

    suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String? = null,
        kfldimxXSlope: Double? = null,
        carIs5120: Boolean = false,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): EcuLogAdapter.ParsedLdrpidLogs

    suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String? = null,
        kfldimxXSlope: Double? = null,
        carIs5120: Boolean = false,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        minThrottleAngle: Double,
    ): EcuLogAdapter.ParsedLdrpidLogs = parseLdrpidLogs(
        ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress
    )

    suspend fun parseOptimizerLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        minThrottleAngle: Double
    ): EcuLogAdapter.ParsedOptimizerLogs
}
