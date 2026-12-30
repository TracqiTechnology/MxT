package ecu.med17

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logs.LogKind
import data.logs.optimizerLogLabels
import data.parser.med17log.Med17LogAdapter as LegacyMed17LogAdapter
import data.parser.med17log.Med17LogParser
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.ldrpid.IlimitChannels
import domain.model.ldrpid.LdrpidCalculator
import domain.model.optimizer.LogSummary
import domain.model.optimizer.OptimizerCalculator
import ecu.api.EcuLogAdapter
import ecu.api.EcuLogAdapter.LogConsumer
import java.io.File
import java.lang.ref.WeakReference

/**
 * Log adapter for Bosch MED17 / Dyno Spectrum DS1 CSV logs and MxT Logger CSVs.
 */
object Med17LogAdapter : EcuLogAdapter {

    private val SUPPORTED_CONSUMERS: Set<LogConsumer> = setOf(
        LogConsumer.LDRPID,
        LogConsumer.OPTIMIZER,
        LogConsumer.FUEL_TRIM,
        LogConsumer.PLSOL,
        LogConsumer.DUAL_INJECTION,
        LogConsumer.KFZW_KNOCK,
        LogConsumer.SIMULATOR,
        LogConsumer.INTAKE_TEMP
    )

    private val recentOptimizerIlimit = ArrayDeque<Pair<WeakReference<Map<Med17LogFileContract.Header, List<Double>>>, IlimitChannels>>()

    internal fun ilimitChannelsFor(rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>?): IlimitChannels {
        if (rawMed17Values == null) return IlimitChannels.EMPTY
        synchronized(recentOptimizerIlimit) {
            for ((ref, channels) in recentOptimizerIlimit) {
                if (ref.get() === rawMed17Values) return channels
            }
        }
        return IlimitChannels(
            coolantC = rawMed17Values[Med17LogFileContract.Header.ENGINE_TEMPERATURE_HEADER].orEmpty(),
            batteryVoltage = rawMed17Values[Med17LogFileContract.Header.BATTERY_VOLTAGE_HEADER].orEmpty(),
        )
    }

    private fun rememberOptimizerIlimit(
        rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>,
        channels: IlimitChannels,
    ) {
        synchronized(recentOptimizerIlimit) {
            recentOptimizerIlimit.removeAll { it.first.get() == null }
            if (recentOptimizerIlimit.size >= 8) recentOptimizerIlimit.removeFirst()
            recentOptimizerIlimit.addLast(WeakReference(rawMed17Values) to channels)
        }
    }

    override val acceptedLogKinds: List<LogKind> = listOf(LogKind.DS1_CSV, LogKind.MXT_LOGGER_CSV)

    override fun supportsConsumer(consumer: LogConsumer): Boolean = consumer in SUPPORTED_CONSUMERS

    override fun parseOptimizerLogs(
        files: List<File>,
        label: String,
        minThrottleAngle: Double,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
    ): EcuLogAdapter.ParsedOptimizerLogs {
        var rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>? = null
        var problem: String? = null
        var fatal = false
        var diagnostics: Med17LogParser.ParseDiagnostics? = null

        val mergedValues: Map<Me7LogFileContract.Header, List<Double>> = try {
            val validFiles = mutableListOf<File>()
            val skipped = mutableListOf<Pair<File, String>>()
            for (file in files) {
                try {
                    Med17LogParser(headers.med17).parseLogFile(Med17LogParser.LogType.OPTIMIZER, file)
                    validFiles.add(file)
                } catch (e: Exception) {
                    skipped.add(file to (e.message ?: e::class.simpleName ?: "unreadable"))
                }
            }
            if (validFiles.isEmpty()) {
                fatal = true
                problem = "No usable log data in $label: " +
                    skipped.joinToString("; ") { (file, reason) -> "${file.name}: $reason" }
                emptyMap()
            } else {
                val med17Parser = Med17LogParser(headers.med17)
                val med17Values = med17Parser.parseLogFiles(
                    Med17LogParser.LogType.OPTIMIZER, validFiles, onProgress
                )
                diagnostics = med17Parser.lastDiagnostics
                rawMed17Values = med17Values
                rememberOptimizerIlimit(med17Values, med17Parser.ilimitChannels)
                if (skipped.isNotEmpty()) {
                    val labels = optimizerLogLabels(files)
                    problem = "Skipped ${skipped.size} incomplete log(s): " +
                        skipped.joinToString("; ") { (file, reason) ->
                            "${labels.getValue(file)} (${reason.replace(file.absolutePath, file.name)})"
                        }
                }
                LegacyMed17LogAdapter.toMe7OptimizerFormat(med17Values)
            }
        } catch (e: Exception) {
            fatal = true
            problem = "Could not read log data in $label: ${e.message ?: e::class.simpleName}"
            emptyMap()
        }

        val summaries = mutableListOf<LogSummary>()
        for (logFile in files) {
            try {
                val med17Values = Med17LogParser(headers.med17).parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile)
                val fileValues = LegacyMed17LogAdapter.toMe7OptimizerFormat(med17Values)
                val wotEntries = OptimizerCalculator.filterWotEntries(fileValues, minThrottleAngle)
                if (wotEntries.isNotEmpty()) {
                    val rpmRange = "${wotEntries.minOf { it.rpm }.toInt()} – ${wotEntries.maxOf { it.rpm }.toInt()}"
                    val avgPressureError = wotEntries.map { it.requestedMap - it.actualMap }.average()
                    summaries.add(
                        LogSummary(
                            fileName = logFile.name,
                            wotSampleCount = wotEntries.size,
                            rpmRange = rpmRange,
                            avgPressureError = avgPressureError
                        )
                    )
                }
            } catch (_: Exception) {
                // skip unparseable individual files
            }
        }

        return EcuLogAdapter.ParsedOptimizerLogs(
            me7FormatValues = mergedValues,
            rawMed17Values = rawMed17Values,
            logSummaries = summaries,
            diagnostics = diagnostics,
            warning = if (!fatal) problem else null,
            fatalError = if (fatal) problem else null,
            normalizedFrom5120 = false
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
    ): EcuLogAdapter.ParsedLdrpidLogs {
        require(files.isNotEmpty()) { emptyMessage ?: "No CSV log files to read" }
        val validFiles = mutableListOf<File>()
        val skipped = mutableListOf<Pair<String, String>>()
        val perFileData = mutableListOf<Map<Me7LogFileContract.Header, List<Double>>>()

        files.forEachIndexed { idx, csvFile ->
            try {
                val parser = Med17LogParser(headers.med17)
                val fileData = parser.parseLogFile(Med17LogParser.LogType.LDRPID, csvFile)
                validFiles.add(csvFile)
                perFileData.add(LegacyMed17LogAdapter.toMe7LdrpidFormat(fileData))
            } catch (e: Exception) {
                skipped.add(csvFile.name to (e.message ?: e::class.simpleName ?: "unreadable"))
            }
            onProgress(idx + 1, files.size)
        }

        if (validFiles.isEmpty()) {
            throw IllegalArgumentException(
                "No usable log data in $label: " +
                    skipped.joinToString("; ") { "${it.first}: ${it.second}" }
            )
        }
        val skippedNote = if (skipped.isNotEmpty()) {
            "$label (skipped ${skipped.size} incomplete log(s): " +
                skipped.joinToString("; ") { "${it.first} (${it.second})" } + ")"
        } else null

        val consistencyWarning = LdrpidCalculator.checkLogConsistency(perFileData, minThrottleAngle)
        val med17Parser = Med17LogParser(headers.med17)
        val med17Values = med17Parser.parseLogFiles(Med17LogParser.LogType.LDRPID, validFiles) { _, _ -> }

        return EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = LegacyMed17LogAdapter.toMe7LdrpidFormat(med17Values),
            consistencyWarning = consistencyWarning,
            setpointLine = null,
            skippedNote = skippedNote
        )
    }

    override fun parsePlsolLogs(
        files: List<File>,
        label: String,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
    ): EcuLogAdapter.ParsedPlsolLogs {
        val validFiles = mutableListOf<File>()
        val skipped = mutableListOf<Pair<String, String>>()
        for (file in files) {
            try {
                Med17LogParser(headers.med17).parseLogFile(Med17LogParser.LogType.PLSOL, file)
                validFiles.add(file)
            } catch (e: Exception) {
                skipped.add(file.name to (e.message ?: e::class.simpleName ?: "unreadable"))
            }
        }
        if (validFiles.isEmpty()) {
            return EcuLogAdapter.ParsedPlsolLogs(
                loadValues = emptyList(),
                pressureValues = emptyList(),
                baroValues = emptyList(),
                throttleValues = emptyList(),
                problem = "No usable log data in $label: " +
                    skipped.joinToString("; ") { "${it.first}: ${it.second}" }
            )
        }
        val parser = Med17LogParser(headers.med17)
        val values = parser.parseLogFiles(Med17LogParser.LogType.PLSOL, validFiles, onProgress)
        val warning = if (skipped.isNotEmpty()) {
            "Skipped ${skipped.size} incomplete log(s): " +
                skipped.joinToString("; ") { "${it.first} (${it.second})" }
        } else null

        return EcuLogAdapter.ParsedPlsolLogs(
            loadValues = values[Med17LogFileContract.Header.ENGINE_LOAD_HEADER] ?: emptyList(),
            pressureValues = values[Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: emptyList(),
            baroValues = values[Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: emptyList(),
            throttleValues = values[Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: emptyList(),
            fupsrlsValues = values[Med17LogFileContract.Header.FUPSRLS_HEADER] ?: emptyList(),
            pbrintsValues = values[Med17LogFileContract.Header.PBRINTS_HEADER] ?: emptyList(),
            intakeTempValues = values[Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER] ?: emptyList(),
            pressureScale = 1.0,
            problem = null,
            skippedNote = warning,
            diagnostics = parser.lastDiagnostics
        )
    }

    override fun summarizeKfmiopEnvelope(
        files: List<File>,
        currentKfmiop: Map3d?,
        headers: LogHeaderConfig,
    ): Kfmiop.LoggedEnvelopeSummary? {
        if (files.isEmpty()) return null
        return runCatching {
            val parser = Med17LogParser(headers.med17)
            val parsed = parser.parseLogFiles(Med17LogParser.LogType.PLSOL, files) { _, _ -> }
            Kfmiop.summarizeMed17LogEnvelope(parsed, currentKfmiop)
        }.getOrNull()
    }
}
