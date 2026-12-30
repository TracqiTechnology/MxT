package ecu.shared

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract.Header
import data.logs.LogKind
import data.logs.optimizerLogLabels
import data.parser.me7log.Me7LogParser
import data.parser.me7log.SetpointSource
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.LogSummary
import domain.model.optimizer.OptimizerCalculator
import ecu.api.EcuLogAdapter
import ecu.api.EcuLogAdapter.LogConsumer
import java.io.File

/**
 * Reusable ME7-format CSV log adapter (`ME7Logger`, `MxT Logger`, `Zeitronix`) shared by
 * `:ecu-me7`, `:ecu-med9`, and `:ecu-motronic` with platform-specific [supportedConsumers]
 * and 5120 scaling flags.
 */
open class Me7StyleLogAdapter(
    private val supportedConsumers: Set<LogConsumer> = DEFAULT_ME7_CONSUMERS,
    private val support5120Scaling: Boolean = true,
) : EcuLogAdapter {

    override val acceptedLogKinds: List<LogKind> =
        listOf(LogKind.ME7LOGGER_CSV, LogKind.MXT_LOGGER_CSV, LogKind.WIDEBAND_CSV)

    override fun supportsConsumer(consumer: LogConsumer): Boolean = consumer in supportedConsumers

    override fun parseOptimizerLogs(
        files: List<File>,
        label: String,
        minThrottleAngle: Double,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
    ): EcuLogAdapter.ParsedOptimizerLogs =
        parseOptimizerLogs(files, label, minThrottleAngle, onProgress, headers) { false }

    fun parseOptimizerLogs(
        files: List<File>,
        label: String,
        minThrottleAngle: Double,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
        hack5120: (File) -> Boolean,
    ): EcuLogAdapter.ParsedOptimizerLogs {
        val parser = Me7LogParser(headers.me7)
        val summaries = mutableListOf<LogSummary>()
        val skipped = linkedMapOf<File, List<Header>>()
        var problem: String? = null
        var normalizedFrom5120 = false
        val type = Me7LogParser.LogType.OPTIMIZER
        val values = try {
            merge(parser, type, files, onProgress, onMissingColumns = { file, missing ->
                skipped[file] = missing
            }) { file, columns ->
                val halfScale = isHalfScale(file, columns, hack5120)
                val normalized = scalePressures(columns, if (halfScale) 2.0 else 1.0)
                normalizedFrom5120 = normalizedFrom5120 || (halfScale && !columns[Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty())
                val wot = OptimizerCalculator.filterWotEntries(normalized, minThrottleAngle)
                if (wot.isNotEmpty()) {
                    val rpmRange = "${wot.minOf { it.rpm }.toInt()} – ${wot.maxOf { it.rpm }.toInt()}"
                    summaries += LogSummary(file.name, wot.size, rpmRange, wot.map { it.requestedMap - it.actualMap }.average())
                }
                normalized
            }.also {
                if (it[Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                    problem = Me7LogParser.noUsableDataReason(label, parser.filesWithoutColumns, headers.me7)
                }
            }
        } catch (e: Exception) {
            problem = "Could not read log data in $label: ${e.message ?: e::class.simpleName}"
            emptyMap()
        }
        val warning = if (problem == null && skipped.isNotEmpty()) {
            val labels = optimizerLogLabels(files)
            val missingByLabel = skipped.map { (file, missing) -> labels.getValue(file) to missing }
            Me7LogParser.skippedFilesNote(missingByLabel, headers.me7, limit = skipped.size)
        } else null
        return EcuLogAdapter.ParsedOptimizerLogs(
            me7FormatValues = values,
            rawMed17Values = null,
            logSummaries = summaries,
            diagnostics = null,
            warning = warning,
            fatalError = problem,
            normalizedFrom5120 = normalizedFrom5120,
        )
    }

    override fun parseLdrpidLogs(
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
        minThrottleAngle: Double,
    ): EcuLogAdapter.ParsedLdrpidLogs =
        parseLdrpidLogs(files, label, kfldimxXSlope, carIs5120, onProgress, headers) { carIs5120 }

    fun parseLdrpidLogs(
        files: List<File>,
        label: String,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
        hack5120: (File) -> Boolean,
    ): EcuLogAdapter.ParsedLdrpidLogs {
        val parser = Me7LogParser(headers.me7)
        val sources = mutableListOf<SetpointSource>()
        val targetHalfScale = support5120Scaling && carIs5120 && kfldimxXSlope != null && kfldimxXSlope < 0.055
        val values = merge(parser, Me7LogParser.LogType.LDRPID, files, onProgress) { file, columns ->
            sources += parser.setpointSources
            val halfScale = isHalfScale(file, columns, hack5120)
            val scale = when {
                halfScale == targetHalfScale -> 1.0
                halfScale -> 2.0
                else -> 0.5
            }
            scalePressures(columns, scale)
        }
        require(!values[Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
            Me7LogParser.noUsableDataReason(label, parser.filesWithoutColumns, headers.me7)
        }
        val folders = files.associate { it.name to it.parentFile }
        return EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = values,
            consistencyWarning = null,
            setpointLine = SetpointSource.describe(sources) { folders[it.file] },
            skippedNote = Me7LogParser.skippedFilesNote(parser.filesWithoutColumns, headers.me7),
        )
    }

    override fun parsePlsolLogs(
        files: List<File>,
        label: String,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
    ): EcuLogAdapter.ParsedPlsolLogs = parsePlsolLogs(files, label, onProgress, headers) { carIs5120 }

    fun parsePlsolLogs(
        files: List<File>,
        label: String,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
        hack5120: (File) -> Boolean,
    ): EcuLogAdapter.ParsedPlsolLogs {
        val parser = Me7LogParser(headers.me7)
        val values = merge(parser, Me7LogParser.LogType.PLSOL, files, onProgress) { file, columns ->
            scalePressures(columns, if (isHalfScale(file, columns, hack5120)) 2.0 else 1.0)
        }
        val problem = if (values[Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
            Me7LogParser.noUsableDataReason(label, parser.filesWithoutColumns, headers.me7)
        } else null
        return EcuLogAdapter.ParsedPlsolLogs(
            loadValues = values[Header.ENGINE_LOAD_HEADER].orEmpty(),
            pressureValues = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty(),
            baroValues = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty(),
            throttleValues = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty(),
            problem = problem,
            skippedNote = if (problem == null) Me7LogParser.skippedFilesNote(parser.filesWithoutColumns, headers.me7) else null,
        )
    }

    private fun isHalfScale(file: File, columns: Map<Header, List<Double>>, fallback: (File) -> Boolean): Boolean =
        support5120Scaling && (Hack5120Mode.halfScaleFromBaro(columns[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()) ?: fallback(file))

    private fun scalePressures(columns: Map<Header, List<Double>>, factor: Double): Map<Header, List<Double>> =
        if (factor == 1.0) columns else columns.mapValues { (header, values) ->
            if (header in PRESSURE_HEADERS) values.map { if (it.isFinite()) it * factor else it } else values
        }

    private fun merge(
        parser: Me7LogParser,
        type: Me7LogParser.LogType,
        files: List<File>,
        onProgress: (Int, Int) -> Unit,
        onMissingColumns: (File, List<Header>) -> Unit = { _, _ -> },
        prepare: (File, Map<Header, List<Double>>) -> Map<Header, List<Double>>,
    ): Map<Header, List<Double>> {
        val columns = parser.parseLogFiles(type, emptyList()) { _, _ -> }.mapValues { ArrayList<Double>() }
        files.forEachIndexed { index, file ->
            val parsed = parser.parseLogFile(type, file) { onMissingColumns(file, it) }
            val prepared = prepare(file, parsed)
            prepared.forEach { (header, values) -> columns.getValue(header).addAll(values) }
            onProgress(index + 1, files.size)
        }
        return columns
    }

    companion object {
        val DEFAULT_ME7_CONSUMERS: Set<LogConsumer> = setOf(
            LogConsumer.LDRPID,
            LogConsumer.OPTIMIZER,
            LogConsumer.PLSOL,
            LogConsumer.CLOSED_LOOP,
            LogConsumer.OPEN_LOOP,
            LogConsumer.OPEN_LOOP_AFR,
            LogConsumer.KFVPDKSD,
            LogConsumer.WDKUGDN,
            LogConsumer.FKKVS,
            LogConsumer.KFZW_KNOCK,
            LogConsumer.SIMULATOR,
        )

        private val PRESSURE_HEADERS = setOf(
            Header.BAROMETRIC_PRESSURE_HEADER,
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER,
            Header.REQUESTED_PRESSURE_HEADER,
            Header.REQUESTED_PRESSURE_MAX_HEADER,
            Header.RELATIVE_REQUESTED_PRESSURE_HEADER,
        )
    }
}
