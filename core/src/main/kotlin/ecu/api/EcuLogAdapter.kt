package ecu.api

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logs.LogKind
import data.parser.med17log.Med17LogParser
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.optimizer.LogSummary
import java.io.File

/**
 * Encapsulates ECU-family-specific log formats, CSV parsers, header normalization
 * (e.g. ME7 5120 half-pressure scaling vs MED17 DS1 adaptation), and log-kind routing.
 */
interface EcuLogAdapter {

    /** Logical tools that consume logs from a car's revision log store. */
    enum class LogConsumer {
        OPTIMIZER,
        LDRPID,
        PLSOL,
        CLOSED_LOOP,
        OPEN_LOOP,
        OPEN_LOOP_AFR,
        FUEL_TRIM,
        DUAL_INJECTION,
        KFVPDKSD,
        WDKUGDN,
        FKKVS,
        KFZW_KNOCK,
        INTAKE_TEMP,
        GEARS,
        SIMULATOR
    }

    /** Result of parsing one or more log files for the Optimizer. */
    data class ParsedOptimizerLogs(
        val me7FormatValues: Map<Me7LogFileContract.Header, List<Double>>,
        val rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>? = null,
        val logSummaries: List<LogSummary> = emptyList(),
        val boostChannel: String? = null,
        val diagnostics: Med17LogParser.ParseDiagnostics? = null,
        val warning: String? = null,
        val fatalError: String? = null,
        val normalizedFrom5120: Boolean = false
    )

    /** Result of parsing one or more log files for LDRPID. */
    data class ParsedLdrpidLogs(
        val me7FormatValues: Map<Me7LogFileContract.Header, List<Double>>,
        val consistencyWarning: String? = null,
        val setpointLine: String? = null,
        val skippedNote: String? = null
    )

    /** Result of parsing one or more log files for PLSOL overlay + auto-fill. */
    data class ParsedPlsolLogs(
        val loadValues: List<Double>,
        val pressureValues: List<Double>,
        val baroValues: List<Double>,
        val throttleValues: List<Double>,
        val fupsrlsValues: List<Double> = emptyList(),
        val pbrintsValues: List<Double> = emptyList(),
        val intakeTempValues: List<Double> = emptyList(),
        val pressureScale: Double = 1.0,
        val problem: String? = null,
        val skippedNote: String? = null,
        val diagnostics: Med17LogParser.ParseDiagnostics? = null
    )

    /** Ordered list of all log kinds accepted for a car of this ECU family (`LogPolicy.accepted`). */
    val acceptedLogKinds: List<LogKind>

    /** Primary native log kinds produced by this ECU family (excluding companion wideband CSV). */
    val nativeLogKinds: Set<LogKind>
        get() = acceptedLogKinds.filter { it != LogKind.WIDEBAND_CSV }.toSet()

    /** True when [consumer] applies to this ECU family. */
    fun supportsConsumer(consumer: LogConsumer): Boolean

    /** Supported log kinds for [consumer] on this ECU family. */
    fun supportedLogKinds(consumer: LogConsumer): Set<LogKind> = when (consumer) {
        LogConsumer.OPEN_LOOP_AFR -> acceptedLogKinds.filter { it == LogKind.WIDEBAND_CSV }.toSet()
        // The simulator reads full-throttle lambda from the wideband log recorded with an ECU log.
        LogConsumer.SIMULATOR -> acceptedLogKinds.toSet()
        else -> nativeLogKinds
    }

    /** Parse & normalize log files for the Optimizer (including per-log summaries and 5120 handling). */
    fun parseOptimizerLogs(
        files: List<File>,
        label: String,
        minThrottleAngle: Double,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
    ): ParsedOptimizerLogs

    /** Parse & normalize log files for LDRPID (including MED17 consistency checks or ME7 setpoint/5120 handling). */
    fun parseLdrpidLogs(
        files: List<File>,
        label: String,
        emptyMessage: String? = null,
        kfldimxXSlope: Double? = null,
        carIs5120: Boolean = false,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
    ): ParsedLdrpidLogs

    /** Parse & normalize log files for PLSOL overlay. */
    fun parsePlsolLogs(
        files: List<File>,
        label: String,
        carIs5120: Boolean = false,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
    ): ParsedPlsolLogs

    /** Optional WOT operating envelope summary for KFLMIOP sizing (populated on MED17). */
    fun summarizeKfmiopEnvelope(
        files: List<File>,
        currentKfmiop: Map3d?,
        headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
    ): Kfmiop.LoggedEnvelopeSummary? = null
}
