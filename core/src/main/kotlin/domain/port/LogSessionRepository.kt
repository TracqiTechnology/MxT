package domain.port

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.LogLoadProgress
import domain.math.map.Map3d
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.model.intaketemp.IntakeTempRow
import domain.model.kfmiop.Kfmiop
import domain.model.kfzw.KfzwKnockOverlays
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Domain outcome of loading ME7/Motronic closed-loop log files.
 */
sealed interface ClosedLoopLogOutcome {
    data class Loaded(val data: Map<Me7LogFileContract.Header, List<Double>>) : ClosedLoopLogOutcome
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

/**
 * Domain outcome of loading an ME7 open-loop log file.
 */
sealed interface OpenLoopLogOutcome {
    data class Loaded(val data: Map<Me7LogFileContract.Header, List<Double>>) : OpenLoopLogOutcome
    data class Empty(val reason: String) : OpenLoopLogOutcome
}

/**
 * Domain outcome of loading an external wideband (Zeitronix) AFR log file.
 */
sealed interface AfrLogOutcome {
    data class Loaded(val data: Map<String, List<Double>>) : AfrLogOutcome
    data class Empty(val reason: String) : AfrLogOutcome
}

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

    val openLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>>
    val externalAfrLogs: StateFlow<Map<String, List<Double>>>

    val kfvpdksdLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>?>

    suspend fun loadClosedLoopFiles(
        files: List<File>,
        label: String,
        holder: String = "it"
    ): ClosedLoopLogOutcome

    fun clearClosedLoopLogs()

    suspend fun loadOpenLoopFile(file: File): OpenLoopLogOutcome
    fun clearOpenLoopLogs()

    suspend fun loadAfrFile(file: File): AfrLogOutcome
    fun clearAfrLogs()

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

    suspend fun parseOptimizerLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        minThrottleAngle: Double
    ): EcuLogAdapter.ParsedOptimizerLogs
}
