package data.parser.med17log

import data.contract.Med17LogFileContract
import data.contract.Med17LogFileContract.Header as H
import data.logger.LoggedFlagColumn
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.ldrpid.IlimitChannels
import domain.model.med17.rows.Med17RowChannels
import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVRecord
import java.io.File
import java.io.FileReader
import java.io.IOException

/**
 * Parser for Dyno Spectrum (DS1) MED17 CSV log files.
 *
 * Dyno Spectrum CSV format:
 *   Line 1: Metadata — `DS1 firmware:...,WUAZZZFFXJ...,MED17_1_62,...`
 *   Line 2: Headers — `Time(s),Description(signal_name) (unit),...`
 *   Line 3+: Numeric data rows
 *
 * Signal names are extracted from the parenthetical group in each header column.
 * For example, `Eng spd(nmot_w) (1/min)` → signal name = `nmot_w`.
 *
 * This parser produces `Map<Med17LogFileContract.Header, List<Double>>` which is
 * then adapted by [Med17LogAdapter] to feed into the platform-generic optimizer
 * and LDRPID calculators.
 */
class Med17LogParser(
    private val headers: Map<Med17LogFileContract.Header, String> = Med17LogFileContract.DEFAULT_HEADERS,
) {

    private fun col(header: Med17LogFileContract.Header): String =
        headers[header] ?: header.defaultHeader

    enum class LogType {
        LDRPID,
        OPTIMIZER,
        FUEL_TRIM,
        PFI_SPLIT,
        PLSOL
    }

    data class ParseDiagnostics(
        val matchedHeaders: Set<String>,
        val missingHeaders: Set<String>,
        val attemptedRows: Int,
        val acceptedRows: Int,
        val rejectedRows: Int,
        val errors: List<String> = emptyList()
    ) {
        /** Backward-compatible name retained for existing diagnostics consumers. */
        val totalRows: Int
            get() = attemptedRows
    }

    fun interface ProgressCallback {
        fun onProgress(value: Int, max: Int)
    }

    companion object {
        /** What a row ran on: the flex blends and the stock base-ignition mix. NaN where the log lacks them. */
        private val ROW_MIX_HEADERS = listOf(
            H.FUEL_BLEND_HEADER,
            H.IGNITION_BLEND_HEADER,
            H.LOAD_BLEND_HEADER,
            H.INTAKE_CAM_FACTOR_HEADER,
            H.EXHAUST_CAM_FACTOR_HEADER,
            H.FLAP_FACTOR_HEADER,
            H.VALVE_LIFT_STATE_HEADER
        )

        /** Read as a row channel: a cell that is not a finite number is unknown and never costs the row. */
        private val ROW_CHANNEL_HEADERS = Med17RowChannels.HELD.map { it.first }.toSet()

        /**
         * Bug #6: optional fuel-trim channels — additive idle adaptation
         * (rka_w), the DS1 map-switch index, and every contamination filter
         * bit/value the analyzer may apply.
         */
        val FUEL_TRIM_OPTIONAL_HEADERS: List<Med17LogFileContract.Header> = listOf(
            H.ADDITIVE_ADAPTATION_HEADER,
            H.MAP_SWITCH_HEADER,
            H.ETHANOL_CONTENT_HEADER,
            H.ENGINE_TEMPERATURE_HEADER,
            H.LAMBDA_CONTROL_CONTINUOUS_HEADER,
            H.FUEL_CUT_HEADER,
            H.PURGE_ACTIVE_HEADER,
            H.PURGE_RATE_HEADER,
            H.PURGE_FUEL_SHARE_HEADER,
            H.FULL_LOAD_ENRICHMENT_HEADER,
            H.CATALYST_HEATING_HEADER,
            H.TRANSIENT_COMP_ACTIVE_HEADER,
            H.TRANSIENT_COMP_MASS_HEADER,
            H.CONTROLLER_HELD_MIN_HEADER,
            H.CONTROLLER_HELD_STRATEGY_HEADER,
            H.WIDE_BAND_O2_HEADER,
            H.PFI_SPLIT_FACTOR_HEADER,
            H.FUEL_PRESSURE_DIRECT_HEADER,
            H.FUEL_PRESSURE_PORT_HEADER
        ) + ROW_MIX_HEADERS

        fun extractSignalName(header: String): String {
            val groups = Regex("\\(([^)]+)\\)").findAll(header).toList()
            return when {
                groups.size >= 2 -> groups[groups.size - 2].groupValues[1]
                groups.size == 1 -> groups[0].groupValues[1]
                else -> header.trim()
            }
        }
    }

    // Column indices resolved from header line
    private var columnIndices = mutableMapOf<Med17LogFileContract.Header, Int>()
    private var ilimitRefIndex: Int = -1
    private var ilimitCorrIndex: Int = -1
    private var ilimitIndex: Int = -1
    private var baseBoostPressureIndex: Int = -1
    private val ilimitCoolant = mutableListOf<Double>()
    private val ilimitBattery = mutableListOf<Double>()
    private val ilimitRef = mutableListOf<Double>()
    private val ilimitCorr = mutableListOf<Double>()
    private val ilimitLimit = mutableListOf<Double>()
    private val ilimitBaseBoost = mutableListOf<Double>()

    /** Row-aligned optional coolant, battery voltage, and I-limit channels from the last LDRPID/OPTIMIZER parse. */
    val ilimitChannels: IlimitChannels
        get() = if (ilimitCoolant.isEmpty() && ilimitBattery.isEmpty() &&
            ilimitRef.isEmpty() && ilimitCorr.isEmpty() && ilimitLimit.isEmpty() && ilimitBaseBoost.isEmpty()
        ) IlimitChannels.EMPTY
        else IlimitChannels(
            coolantC = ilimitCoolant.toList(),
            batteryVoltage = ilimitBattery.toList(),
            iLimitRef = ilimitRef.toList(),
            iLimitCorr = ilimitCorr.toList(),
            iLimit = ilimitLimit.toList(),
            baseBoostPressure = ilimitBaseBoost.toList(),
        )

    private fun clearIlimitChannels() {
        ilimitCoolant.clear()
        ilimitBattery.clear()
        ilimitRef.clear()
        ilimitCorr.clear()
        ilimitLimit.clear()
        ilimitBaseBoost.clear()
    }

    /** Populated after each parse attempt with header match diagnostics. */
    var lastDiagnostics: ParseDiagnostics? = null
        private set

    fun parseLogDirectory(
        logType: LogType,
        directory: File,
        callback: ProgressCallback
    ): Map<Med17LogFileContract.Header, List<Double>> {
        val files = directory.listFiles()?.filter {
            it.isFile && it.name.endsWith(".csv", ignoreCase = true)
        } ?: return generateMap(logType)
        return parseLogFiles(logType, files, callback)
    }

    /** Parses exactly [files] (a revision's chosen logs), in order. */
    fun parseLogFiles(
        logType: LogType,
        files: List<File>,
        callback: ProgressCallback
    ): Map<Med17LogFileContract.Header, List<Double>> {
        clearIlimitChannels()
        if (files.size > 1 && (logType == LogType.FUEL_TRIM || logType == LogType.PFI_SPLIT)) {
            val perFile = mutableListOf<Map<H, List<Double>>>()
            val numFiles = files.size
            var count = 0
            for (file in files) {
                val single = generateMap(logType)
                parse(file, logType, single)
                perFile.add(single)
                callback.onProgress(++count, numFiles)
            }
            return if (logType == LogType.FUEL_TRIM) {
                FuelTrimAnalyzer.mergeAlignedLogs(perFile)
            } else {
                mergePfiSplitFilesAligned(perFile)
            }
        }
        val map = generateMap(logType)
        val numFiles = files.size
        var count = 0
        // Which file each optimizer row came from, so a held channel never crosses from one log into the next.
        val sourceFiles = mutableListOf<Double>()

        for ((fileIndex, file) in files.withIndex()) {
            val rowsBefore = primaryRowCount(logType, map)
            parse(file, logType, map)
            repeat(primaryRowCount(logType, map) - rowsBefore) { sourceFiles.add(fileIndex.toDouble()) }
            callback.onProgress(++count, numFiles)
        }

        return if (logType == LogType.OPTIMIZER && files.size > 1) map + (H.SOURCE_FILE_INDEX_HEADER to sourceFiles) else map
    }

    private fun mergePfiSplitFilesAligned(
        logs: List<Map<H, List<Double>>>
    ): Map<H, List<Double>> {
        val output = generateMap(LogType.PFI_SPLIT)
        val presentOptional = output.keys.filter { h ->
            h != H.START_TIME_HEADER &&
                h != H.TIME_STAMP_COLUMN_HEADER &&
                h != H.RPM_COLUMN_HEADER &&
                h != H.PFI_SPLIT_FACTOR_HEADER &&
                logs.any { !it[h].isNullOrEmpty() }
        }
        val sourceFiles = mutableListOf<Double>()
        for ((fileIndex, log) in logs.withIndex()) {
            val rpm = log[H.RPM_COLUMN_HEADER].orEmpty()
            val pfi = log[H.PFI_SPLIT_FACTOR_HEADER].orEmpty()
            val rowCount = minOf(rpm.size, pfi.size)
            if (rowCount == 0) continue
            val time = log[H.TIME_STAMP_COLUMN_HEADER].orEmpty()
            for (i in 0 until rowCount) {
                output.getValue(H.TIME_STAMP_COLUMN_HEADER).add(time.getOrNull(i) ?: Double.NaN)
                output.getValue(H.RPM_COLUMN_HEADER).add(rpm[i])
                output.getValue(H.PFI_SPLIT_FACTOR_HEADER).add(pfi[i])
                for (header in presentOptional) {
                    output.getValue(header).add(log[header]?.getOrNull(i) ?: Double.NaN)
                }
                sourceFiles.add(fileIndex.toDouble())
            }
        }
        return output + (H.SOURCE_FILE_INDEX_HEADER to sourceFiles)
    }

    fun parseLogFile(
        logType: LogType,
        file: File
    ): Map<Med17LogFileContract.Header, List<Double>> {
        clearIlimitChannels()
        val map = generateMap(logType)
        parse(file, logType, map)
        return map
    }

    private var currentDelimiter: Char = ','

    private fun parse(
        file: File,
        logType: LogType,
        map: Map<Med17LogFileContract.Header, MutableList<Double>>
    ) {
        columnIndices.clear()
        currentDelimiter = detectCsvDelimiter(file)
        var attemptedRows = 0
        var acceptedRows = 0
        var rejectedRows = 0
        val errors = mutableListOf<String>()
        var headersFound = false
        var closestHeader = emptyMap<H, Int>()
        var fewestMissing = Int.MAX_VALUE
        var isLoggerExport = false
        val timeColumn = map[H.TIME_STAMP_COLUMN_HEADER]
        val firstRow = timeColumn?.size ?: 0
        val rawTimes = mutableListOf<Double>()
        // What each row channel reads at the tick being parsed. This file's own: nothing comes from an earlier one.
        val rowValues = mutableMapOf<H, Double>()
        val liftFlag = LoggedFlagColumn()
        val lambdaControlFlag = LoggedFlagColumn()
        val lambdaContinuousFlag = LoggedFlagColumn()
        val fuelCutFlag = LoggedFlagColumn()
        val lambdaControlStart = map[H.LAMBDA_CONTROL_ACTIVE_HEADER]?.size ?: 0
        val lambdaContinuousStart = map[H.LAMBDA_CONTROL_CONTINUOUS_HEADER]?.size ?: 0
        val fuelCutStart = map[H.FUEL_CUT_HEADER]?.size ?: 0

        try {
            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                val records = CSVFormat.RFC4180.withDelimiter(currentDelimiter).parse(reader)
                val iterator = records.iterator()
                var isFirstLine = true

                while (iterator.hasNext()) {
                    val record = iterator.next()

                    // Line 1: metadata line (DS1 firmware info) — skip
                    if (isFirstLine) {
                        isFirstLine = false
                        // Check if this is a Dyno Spectrum metadata line
                        if (record.size() > 0) {
                            val first = record.get(0).removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF")
                            isLoggerExport = first.startsWith("; MxT Logger Export")
                            if (first.contains("firmware") || first.contains("DS1") || first.contains("MED17")) {
                                continue
                            }
                        }
                    }

                    // Try to parse as header line
                    if (!headersFound) {
                        columnIndices.clear()
                        ilimitRefIndex = -1
                        ilimitCorrIndex = -1
                        ilimitIndex = -1
                        baseBoostPressureIndex = -1
                        for (i in 0 until record.size()) {
                            val raw = record.get(i).trim()
                                .removePrefix("\uFEFF")
                                .removePrefix("\u00EF\u00BB\u00BF")
                                .removeSurrounding("\"")
                                .trim()
                            val signalName = extractSignalName(raw)

                            // Match against all MED17 headers by their configured column name
                            for (header in Med17LogFileContract.Header.entries) {
                                val expectedName = col(header)
                                if (expectedName == signalName || expectedName == raw) {
                                    columnIndices[header] = i
                                }
                            }

                            // Real DS1 fuel-rail pressure aliases (prroh_w/prdr_w [MPa] for HPFP, pbkist_w [kPa] for LPFP)
                            if (H.FUEL_PRESSURE_DIRECT_HEADER !in columnIndices &&
                                (signalName == "prroh_w" || signalName == "prdr_w")
                            ) {
                                columnIndices[H.FUEL_PRESSURE_DIRECT_HEADER] = i
                            }
                            if (H.FUEL_PRESSURE_PORT_HEADER !in columnIndices && signalName == "pbkist_w") {
                                columnIndices[H.FUEL_PRESSURE_PORT_HEADER] = i
                            }
                            // Real DS1/MED17 VE factor alias (fupsrl_w alongside fupsrls_w)
                            if (H.FUPSRLS_HEADER !in columnIndices && signalName == "fupsrl_w") {
                                columnIndices[H.FUPSRLS_HEADER] = i
                            }
                            // Standard UDS 0x22 / ME7Logger barometric pressure alias (pus_w alongside pu_w)
                            if (H.BAROMETRIC_PRESSURE_HEADER !in columnIndices && signalName == "pus_w") {
                                columnIndices[H.BAROMETRIC_PRESSURE_HEADER] = i
                            }
                            // VAG Bosch MED17 UDS 0x22 0x149E linearized intake air temperature alias (tanslin alongside tans)
                            if (H.INTAKE_TEMPERATURE_HEADER !in columnIndices && signalName == "tanslin") {
                                columnIndices[H.INTAKE_TEMPERATURE_HEADER] = i
                            }

                            // The stock definitions name the 16-bit flap factor flb_w; some logs carry the byte flb.
                            if (H.FLAP_FACTOR_HEADER !in columnIndices && signalName == "flb") {
                                columnIndices[H.FLAP_FACTOR_HEADER] = i
                            }
                            if (H.ENGINE_TEMPERATURE_HEADER !in columnIndices && signalName == "tmotlin") {
                                columnIndices[H.ENGINE_TEMPERATURE_HEADER] = i
                            }
                            if (H.BATTERY_VOLTAGE_HEADER !in columnIndices &&
                                (signalName == "wub" || signalName == "ub" || signalName == "ubatt")
                            ) {
                                columnIndices[H.BATTERY_VOLTAGE_HEADER] = i
                            }
                            if (ilimitRefIndex == -1 && (signalName == Med17LogFileContract.ILIMIT_REF_LABEL || raw == Med17LogFileContract.ILIMIT_REF_LABEL)) {
                                ilimitRefIndex = i
                            }
                            if (ilimitCorrIndex == -1 && (signalName == Med17LogFileContract.ILIMIT_CORR_LABEL || raw == Med17LogFileContract.ILIMIT_CORR_LABEL)) {
                                ilimitCorrIndex = i
                            }
                            if (ilimitIndex == -1 && (signalName == Med17LogFileContract.ILIMIT_LABEL || raw == Med17LogFileContract.ILIMIT_LABEL)) {
                                ilimitIndex = i
                            }
                            if (baseBoostPressureIndex == -1 && (signalName == Med17LogFileContract.BASE_BOOST_PRESSURE_LABEL || raw == Med17LogFileContract.BASE_BOOST_PRESSURE_LABEL)) {
                                baseBoostPressureIndex = i
                            }

                            // Special case: Time column is "Time(s)" / "Time" / "TIME" / "TimeStamp"
                            if (H.TIME_STAMP_COLUMN_HEADER !in columnIndices &&
                                (raw.startsWith("Time(", ignoreCase = true) ||
                                    raw.equals("Time", ignoreCase = true) ||
                                    raw.equals("TimeStamp", ignoreCase = true))
                            ) {
                                columnIndices[H.TIME_STAMP_COLUMN_HEADER] = i
                            }
                        }

                        headersFound = headersFound(logType)
                        if (!headersFound && columnIndices.isNotEmpty()) {
                            val missing = missingHeaders(logType).size
                            if (missing < fewestMissing) {
                                closestHeader = columnIndices.toMap()
                                fewestMissing = missing
                            }
                        }
                        continue
                    }

                    // MxT CsvExporter / ME7Logger CSVs emit two metadata lines immediately after the
                    // signal-name header row before numeric samples begin: units ("sec.ms, ...") and
                    // quoted aliases ("\"TIME\", ..."). Skip only those two preamble rows before data starts.
                    if (attemptedRows == 0) {
                        val timeIdx = columnIndices[H.TIME_STAMP_COLUMN_HEADER]
                        if (timeIdx != null && timeIdx < record.size()) {
                            val timeToken = record.get(timeIdx).trim().removeSurrounding("\"").trim()
                            if (
                                timeToken.equals("sec.ms", ignoreCase = true) ||
                                timeToken.equals("TIME", ignoreCase = true) ||
                                timeToken.equals("TimeStamp", ignoreCase = true)
                            ) {
                                continue
                            }
                        }
                    }

                    val rawTime = getOptionalDouble(record, H.TIME_STAMP_COLUMN_HEADER)
                    // The Logger writes a units row and an alias row between the names and the first sample.
                    if (isLoggerExport && attemptedRows == 0 && rawTime.isNaN()) {
                        val timeIdx = columnIndices[H.TIME_STAMP_COLUMN_HEADER]
                        val timeToken = timeIdx?.takeIf { it < record.size() }
                            ?.let { record.get(it).trim().removeSurrounding("\"").trim() }
                            .orEmpty()
                        if (timeToken.isNotEmpty()) continue
                    }
                    rawTimes.add(rawTime)
                    // Before the row is chosen: a channel sampled on a tick that is dropped still counts.
                    takeRowChannels(record, rowValues)
                    rowValues[H.VALVE_LIFT_STATE_HEADER]?.let(liftFlag::sample)
                    lambdaControlFlag.sample(getOptionalDouble(record, H.LAMBDA_CONTROL_ACTIVE_HEADER))
                    lambdaContinuousFlag.sample(getOptionalDouble(record, H.LAMBDA_CONTROL_CONTINUOUS_HEADER))
                    fuelCutFlag.sample(getOptionalDouble(record, H.FUEL_CUT_HEADER))

                    // Parse data rows
                    attemptedRows++
                    try {
                        val before = primaryRowCount(logType, map)
                        when (logType) {
                            LogType.LDRPID -> parseLdrpidRow(record, map)
                            LogType.OPTIMIZER -> parseOptimizerRow(record, map)
                            LogType.FUEL_TRIM -> parseFuelTrimRow(record, map)
                            LogType.PFI_SPLIT -> parsePfiSplitRow(record, map)
                            LogType.PLSOL -> parsePlsolRow(record, map)
                        }
                        if (primaryRowCount(logType, map) > before) {
                            for ((logged, ran) in Med17RowChannels.HELD) map[ran]?.add(rowValues[logged] ?: Double.NaN)
                            acceptedRows++
                        } else {
                            rejectedRows++
                        }
                    } catch (e: RuntimeException) {
                        rejectedRows++
                        errors += "row ${attemptedRows + 2}: ${e.message ?: e::class.simpleName}"
                    }
                }
            }
        } catch (e: Exception) {
            if (e !is IOException && e !is IllegalStateException) throw e
            val matched = columnIndices.keys.map { col(it) }.toSet()
            lastDiagnostics = ParseDiagnostics(
                matchedHeaders = matched,
                missingHeaders = missingHeaders(logType),
                attemptedRows = attemptedRows,
                acceptedRows = acceptedRows,
                rejectedRows = rejectedRows,
                errors = listOf(e.message ?: "CSV read error")
            )
            throw IllegalArgumentException("Could not read log file '${file.name}'", e)
        }

        // A one-bit flag has at most one nonzero value. An unmasked byte cannot tell us which lift ran.
        if (liftFlag.isWholeByte) {
            for (header in listOf(H.VALVE_LIFT_STATE_HEADER, H.ROW_VALVE_LIFT_STATE_HEADER)) {
                val column = map[header] ?: continue
                for (i in firstRow until column.size) column[i] = Double.NaN
            }
        }
        if (lambdaControlFlag.isWholeByte) {
            map[H.LAMBDA_CONTROL_ACTIVE_HEADER]?.let { column ->
                for (i in lambdaControlStart until column.size) column[i] = Double.NaN
            }
        }
        if (lambdaContinuousFlag.isWholeByte) {
            map[H.LAMBDA_CONTROL_CONTINUOUS_HEADER]?.let { column ->
                for (i in lambdaContinuousStart until column.size) column[i] = Double.NaN
            }
        }
        if (fuelCutFlag.isWholeByte) {
            map[H.FUEL_CUT_HEADER]?.let { column ->
                for (i in fuelCutStart until column.size) column[i] = Double.NaN
            }
        }

        val secondsPerUnit = Ds1TimeColumn.secondsPerUnit(rawTimes)
        if (secondsPerUnit != 1.0 && timeColumn != null) {
            for (i in firstRow until timeColumn.size) timeColumn[i] = timeColumn[i] * secondsPerUnit
        }

        // Later data rows can have no recognizable headers. Diagnose the closest header we saw.
        if (!headersFound && closestHeader.isNotEmpty()) {
            columnIndices.clear()
            columnIndices.putAll(closestHeader)
        }
        val matched = columnIndices.keys.map { col(it) }.toSet()
        val missing = missingHeaders(logType)
        lastDiagnostics = ParseDiagnostics(
            matchedHeaders = matched,
            missingHeaders = missing,
            attemptedRows = attemptedRows,
            acceptedRows = acceptedRows,
            rejectedRows = rejectedRows,
            errors = errors
        )

        require(headersFound) {
            "Required ${logType.name.lowercase(java.util.Locale.ROOT).replace('_', ' ')} headers were not found: " +
                missing.joinToString()
        }
        require(errors.isEmpty()) {
            "Malformed rows in '${file.name}': ${errors.take(3).joinToString()}"
        }
    }

    /**
     * Extract signal name from Dyno Spectrum (DS1) column header format.
     *
     * Format: `Description text(signal_name) (unit)`
     * We need the content of the LAST parenthetical group that is NOT the trailing unit.
     *
     * Examples:
     *   `Eng spd(nmot_w) (1/min)` → `nmot_w`
     *   `Load rel(rl_w) (%)` → `rl_w`
     *   `WGDC(tvldste_w) (%)` → `tvldste_w`
     *   `Tgt dist fac prop port fuel inj(InjSys_facPrtnPfiTar) (-)` → `InjSys_facPrtnPfiTar`
     *   `Time(s)` → `s` (special case handled elsewhere)
     */
    private fun extractSignalName(header: String): String = Companion.extractSignalName(header)

    private fun parseLdrpidRow(
        record: CSVRecord,
        map: Map<Med17LogFileContract.Header, MutableList<Double>>
    ) {
        val time = getDouble(record, H.TIME_STAMP_COLUMN_HEADER) ?: return
        val rpm = getDouble(record, H.RPM_COLUMN_HEADER) ?: return
        val throttle = getDouble(record, H.THROTTLE_PLATE_ANGLE_HEADER) ?: return
        val baro = getDouble(record, H.BAROMETRIC_PRESSURE_HEADER) ?: return
        // KFLDRL is calibrated from pvd_w = f(ldtvm) (FR MED17 LDRPID 5.3.0, APP 1.): the pressure
        // before the throttle (pvdg1_w) over the controller's duty ldtvm_w. psrg_w (manifold, behind
        // the throttle) and tvldste_w (ldtvm_w one sample later) only stand in for a log without them.
        val wgdc = getDouble(record, dutyHeader()) ?: return
        val absBoost = getDouble(record, actualBoostHeader()) ?: return
        val gear = getDouble(record, H.SELECTED_GEAR_HEADER) ?: 0.0
        val requestedPressure = getDouble(record, H.REQUESTED_PRESSURE_HEADER)

        map[H.TIME_STAMP_COLUMN_HEADER]!!.add(time)
        map[H.RPM_COLUMN_HEADER]!!.add(rpm)
        map[H.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
        map[H.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
        map[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.add(wgdc)
        map[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
        map[H.SELECTED_GEAR_HEADER]!!.add(gear)
        // Keep optional diagnostics row-aligned with the required LDRPID signals.
        map[H.REQUESTED_PRESSURE_HEADER]!!.add(requestedPressure ?: Double.NaN)
        // Boost Control corrects boost with tans and bins the feed-forward proposal on plsolr_w, where logged.
        map[H.INTAKE_TEMPERATURE_HEADER]!!.add(getOptionalDouble(record, H.INTAKE_TEMPERATURE_HEADER))
        map[H.RELATIVE_REQUESTED_PRESSURE_HEADER]!!.add(getOptionalDouble(record, H.RELATIVE_REQUESTED_PRESSURE_HEADER))
        appendIlimitRow(record)
    }

    private fun appendIlimitRow(record: CSVRecord) {
        ilimitCoolant.add(getOptionalDouble(record, H.ENGINE_TEMPERATURE_HEADER))
        ilimitBattery.add(getOptionalDouble(record, H.BATTERY_VOLTAGE_HEADER))
        ilimitRef.add(getOptionalDoubleAt(record, ilimitRefIndex))
        ilimitCorr.add(getOptionalDoubleAt(record, ilimitCorrIndex))
        ilimitLimit.add(getOptionalDoubleAt(record, ilimitIndex))
        ilimitBaseBoost.add(getOptionalDoubleAt(record, baseBoostPressureIndex))
    }

    private fun getOptionalDoubleAt(record: CSVRecord, idx: Int): Double {
        if (idx < 0 || idx >= record.size()) return Double.NaN
        return parseLogDouble(record.get(idx).trim(), currentDelimiter) ?: Double.NaN
    }

    /** A blank cell leaves a row channel as it was; one that is not a finite number leaves it unknown. */
    private fun takeRowChannels(record: CSVRecord, values: MutableMap<H, Double>) {
        for ((logged, _) in Med17RowChannels.HELD) {
            val index = columnIndices[logged] ?: continue
            if (index >= record.size()) continue
            val cell = record.get(index).trim().removeSurrounding("\"").trim()
            if (cell.isNotEmpty()) values[logged] = parseLogDouble(cell, currentDelimiter) ?: Double.NaN
        }
    }

    /** NaN where the log lacks the column or the cell is not a number: an optional channel never costs a row. */
    private fun getOptionalDouble(record: CSVRecord, header: Med17LogFileContract.Header): Double {
        val idx = columnIndices[header] ?: return Double.NaN
        if (idx >= record.size()) return Double.NaN
        return parseLogDouble(record.get(idx).trim(), currentDelimiter) ?: Double.NaN
    }

    /** ldtvm_w, the duty KFLDRL puts out; tvldste_w (one sample later) only for a log without it. */
    private fun dutyHeader(): H =
        if (H.LDR_DUTY_CYCLE_HEADER in columnIndices) H.LDR_DUTY_CYCLE_HEADER
        else H.WASTEGATE_DUTY_CYCLE_HEADER

    /** The measured pressure before the throttle; the manifold pressure only for a log without it. */
    private fun actualBoostHeader(): H =
        if (H.PRE_THROTTLE_PRESSURE_HEADER in columnIndices) H.PRE_THROTTLE_PRESSURE_HEADER
        else H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER

    private fun parseOptimizerRow(
        record: CSVRecord,
        map: Map<Med17LogFileContract.Header, MutableList<Double>>
    ) {
        val time = getDouble(record, H.TIME_STAMP_COLUMN_HEADER) ?: return
        val rpm = getDouble(record, H.RPM_COLUMN_HEADER) ?: return
        val throttle = getDouble(record, H.THROTTLE_PLATE_ANGLE_HEADER) ?: return
        val wgdc = getDouble(record, dutyHeader()) ?: return
        val baro = getDouble(record, H.BAROMETRIC_PRESSURE_HEADER) ?: return
        // The setpoint pvds_w is the pressure before the throttle, so the actual boost is pvdg1_w.
        val absBoost = getDouble(record, actualBoostHeader()) ?: return
        val reqPressure = getDouble(record, H.REQUESTED_PRESSURE_HEADER) ?: return
        val reqLoad = getDouble(record, H.REQUESTED_LOAD_HEADER)
            ?: getDouble(record, H.REQUESTED_LOAD_ALT_HEADER) ?: return
        val engLoad = getDouble(record, H.ENGINE_LOAD_HEADER) ?: return

        map[H.TIME_STAMP_COLUMN_HEADER]!!.add(time)
        map[H.RPM_COLUMN_HEADER]!!.add(rpm)
        map[H.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
        map[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.add(wgdc)
        map[H.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
        map[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
        map[H.REQUESTED_PRESSURE_HEADER]!!.add(reqPressure)
        map[H.REQUESTED_LOAD_HEADER]!!.add(reqLoad)
        map[H.ENGINE_LOAD_HEADER]!!.add(engLoad)
        // Optional: plsolr_w, gangi, tans, pvdxs_w, lamsoni_w — NaN where absent so rows stay aligned.
        map[H.RELATIVE_REQUESTED_PRESSURE_HEADER]!!.add(getDouble(record, H.RELATIVE_REQUESTED_PRESSURE_HEADER) ?: Double.NaN)
        map[H.SELECTED_GEAR_HEADER]!!.add(getDouble(record, H.SELECTED_GEAR_HEADER) ?: Double.NaN)
        map[H.INTAKE_TEMPERATURE_HEADER]!!.add(getDouble(record, H.INTAKE_TEMPERATURE_HEADER) ?: Double.NaN)
        map[H.REQUESTED_PRESSURE_MAX_HEADER]!!.add(getDouble(record, H.REQUESTED_PRESSURE_MAX_HEADER) ?: Double.NaN)
        map[H.WIDE_BAND_O2_HEADER]!!.add(getDouble(record, H.WIDE_BAND_O2_HEADER) ?: Double.NaN)

        // Optional: fupsrls_w and pbrints_w (live VE factor + residual gas offset — row-aligned with NaN when absent)
        map[H.FUPSRLS_HEADER]!!.add(getDouble(record, H.FUPSRLS_HEADER) ?: Double.NaN)
        map[H.PBRINTS_HEADER]!!.add(getDouble(record, H.PBRINTS_HEADER) ?: Double.NaN)
        // Optional MED17 fueling / PFI / flex-fuel health channels (strictly NaN-aligned, never drops rows)
        val diTime = getDouble(record, H.FUEL_INJECTOR_ON_TIME_HEADER)
            ?: getDouble(record, H.FUEL_INJECTOR_ON_TIME_DIRECT_HEADER)
            ?: getDouble(record, H.FUEL_INJECTOR_FIRST_PULSE_HEADER)
        map[H.FUEL_INJECTOR_ON_TIME_HEADER]!!.add(diTime ?: Double.NaN)
        val pfiSplit = getDouble(record, H.PFI_SPLIT_FACTOR_HEADER)
            ?: getDouble(record, H.PFI_SPLIT_FACTOR_UNLIM_HEADER)
        map[H.PFI_SPLIT_FACTOR_HEADER]!!.add(pfiSplit ?: Double.NaN)
        val stft = getDouble(record, H.STFT_MIXED_COLUMN_HEADER)
            ?: getDouble(record, H.STFT_COLUMN_HEADER)
        map[H.STFT_MIXED_COLUMN_HEADER]!!.add(stft ?: Double.NaN)
        map[H.REQUESTED_LAMBDA_HEADER]!!.add(getDouble(record, H.REQUESTED_LAMBDA_HEADER) ?: Double.NaN)
        map[H.ETHANOL_CONTENT_HEADER]!!.add(getOptionalDouble(record, H.ETHANOL_CONTENT_HEADER))
        map[H.MAP_SWITCH_HEADER]!!.add(getOptionalDouble(record, H.MAP_SWITCH_HEADER))
        map[H.FUEL_PRESSURE_DIRECT_HEADER]!!.add(getDouble(record, H.FUEL_PRESSURE_DIRECT_HEADER) ?: Double.NaN)
        map[H.FUEL_PRESSURE_PORT_HEADER]!!.add(getDouble(record, H.FUEL_PRESSURE_PORT_HEADER) ?: Double.NaN)
        for (header in ROW_MIX_HEADERS) {
            map[header]!!.add(getOptionalDouble(record, header))
        }
        map[H.ENGINE_TEMPERATURE_HEADER]!!.add(getOptionalDouble(record, H.ENGINE_TEMPERATURE_HEADER))
        map[H.BATTERY_VOLTAGE_HEADER]!!.add(getOptionalDouble(record, H.BATTERY_VOLTAGE_HEADER))
        appendIlimitRow(record)
    }

    private fun parseFuelTrimRow(
        record: CSVRecord,
        map: Map<Med17LogFileContract.Header, MutableList<Double>>
    ) {
        val time = getDouble(record, H.TIME_STAMP_COLUMN_HEADER) ?: return
        val rpm = getDouble(record, H.RPM_COLUMN_HEADER) ?: return
        val load = getDouble(record, H.ENGINE_LOAD_HEADER) ?: return

        // The Logger's OBD trims are in percent. They stand in only for a log without the factor columns, and are
        // stored as factors: stft_pct as fr_w, ltft_pct as longft1_w, which is likewise the whole adaptation.
        val stftIsPercent = H.STFT_MIXED_COLUMN_HEADER !in columnIndices && H.STFT_COLUMN_HEADER !in columnIndices &&
            H.STFT_PERCENT_HEADER in columnIndices
        val ltftIsPercent = H.LTFT_COLUMN_HEADER !in columnIndices && H.LONG_TERM_FT_HEADER !in columnIndices &&
            H.LTFT_PERCENT_HEADER in columnIndices

        // STFT: prefer frm_w, fall back to fr_w
        val stft = getDouble(record, H.STFT_MIXED_COLUMN_HEADER)
            ?: getDouble(record, H.STFT_COLUMN_HEADER)
            ?: if (stftIsPercent) getDouble(record, H.STFT_PERCENT_HEADER)?.let { 1.0 + it / 100.0 } else null
        // LTFT: prefer fra_w, fall back to longft1_w
        val ltft = getDouble(record, H.LTFT_COLUMN_HEADER)
            ?: getDouble(record, H.LONG_TERM_FT_HEADER)
            ?: if (ltftIsPercent) getDouble(record, H.LTFT_PERCENT_HEADER)?.let { 1.0 + it / 100.0 } else null

        // Require at least one fuel trim signal
        if (stft == null && ltft == null) return

        map[H.TIME_STAMP_COLUMN_HEADER]!!.add(time)
        map[H.RPM_COLUMN_HEADER]!!.add(rpm)
        map[H.ENGINE_LOAD_HEADER]!!.add(load)

        // Preserve row alignment for optional trim channels. Missing values use
        // NaN and are ignored by the analyzer rather than compressing the list.
        val stftHeader = when {
            H.STFT_MIXED_COLUMN_HEADER in columnIndices -> H.STFT_MIXED_COLUMN_HEADER
            H.STFT_COLUMN_HEADER in columnIndices || stftIsPercent -> H.STFT_COLUMN_HEADER
            else -> null
        }
        stftHeader?.let { map[it]!!.add(stft ?: Double.NaN) }

        val ltftHeader = when {
            H.LTFT_COLUMN_HEADER in columnIndices -> H.LTFT_COLUMN_HEADER
            H.LONG_TERM_FT_HEADER in columnIndices || ltftIsPercent -> H.LONG_TERM_FT_HEADER
            else -> null
        }
        ltftHeader?.let { map[it]!!.add(ltft ?: Double.NaN) }

        // Optional signals (avoid double-adding longft1_w if already stored as ltft above)
        if (ltft == null || (H.LTFT_COLUMN_HEADER in columnIndices)) {
            // Only add longft1_w separately if it wasn't used as the ltft fallback
            if (H.LONG_TERM_FT_HEADER in columnIndices && ltftHeader != H.LONG_TERM_FT_HEADER) {
                map[H.LONG_TERM_FT_HEADER]?.add(
                    getDouble(record, H.LONG_TERM_FT_HEADER) ?: Double.NaN
                )
            }
        }
        if (H.FUEL_MASS_REL_HEADER in columnIndices) {
            map[H.FUEL_MASS_REL_HEADER]?.add(getDouble(record, H.FUEL_MASS_REL_HEADER) ?: Double.NaN)
        }
        if (H.LAMBDA_CONTROL_ACTIVE_HEADER in columnIndices) {
            map[H.LAMBDA_CONTROL_ACTIVE_HEADER]?.add(
                getDouble(record, H.LAMBDA_CONTROL_ACTIVE_HEADER) ?: Double.NaN
            )
        }
        if (H.REQUESTED_LAMBDA_HEADER in columnIndices) {
            map[H.REQUESTED_LAMBDA_HEADER]?.add(
                getDouble(record, H.REQUESTED_LAMBDA_HEADER) ?: Double.NaN
            )
        }
        if (H.STFT_BANK1_HEADER in columnIndices) {
            map[H.STFT_BANK1_HEADER]?.add(
                getDouble(record, H.STFT_BANK1_HEADER) ?: Double.NaN
            )
        }
        if (H.STFT_BANK2_HEADER in columnIndices) {
            map[H.STFT_BANK2_HEADER]?.add(
                getDouble(record, H.STFT_BANK2_HEADER) ?: Double.NaN
            )
        }
        // Bug #6: additive adaptation, map switch, and contamination filter
        // channels. All NaN-aligned optional — a missing value never drops a row.
        for (header in FUEL_TRIM_OPTIONAL_HEADERS) {
            if (header == H.PFI_SPLIT_FACTOR_HEADER) {
                if (H.PFI_SPLIT_FACTOR_HEADER in columnIndices || H.PFI_SPLIT_FACTOR_UNLIM_HEADER in columnIndices) {
                    val pfiVal = getDouble(record, H.PFI_SPLIT_FACTOR_HEADER)
                        ?: getDouble(record, H.PFI_SPLIT_FACTOR_UNLIM_HEADER)
                        ?: Double.NaN
                    map[header]?.add(pfiVal)
                }
            } else if (header in columnIndices) {
                map[header]?.add(
                    if (header in ROW_CHANNEL_HEADERS) getOptionalDouble(record, header)
                    else getDouble(record, header) ?: Double.NaN
                )
            }
        }
    }

    private fun parsePlsolRow(
        record: CSVRecord,
        map: Map<Med17LogFileContract.Header, MutableList<Double>>
    ) {
        val time = getDouble(record, H.TIME_STAMP_COLUMN_HEADER) ?: return
        val load = getDouble(record, H.ENGINE_LOAD_HEADER) ?: return
        val pressure = getDouble(record, H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER) ?: return
        val baro = getDouble(record, H.BAROMETRIC_PRESSURE_HEADER) ?: return
        val throttle = getDouble(record, H.THROTTLE_PLATE_ANGLE_HEADER) ?: return

        map[H.TIME_STAMP_COLUMN_HEADER]!!.add(time)
        map[H.ENGINE_LOAD_HEADER]!!.add(load)
        map[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(pressure)
        map[H.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
        map[H.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)

        // Always emit one value per row (NaN when missing) for optional PLSOL channels so multi-file logs
        // stay row-aligned with ENGINE_LOAD_HEADER and never shift another file's values.
        map[H.FUPSRLS_HEADER]?.add(getDouble(record, H.FUPSRLS_HEADER) ?: Double.NaN)
        // pbrints_w (target residual-gas partial pressure, psrs_w's offset): optional. One entry per row, NaN when
        // the cell or the whole column is missing, so a log without it cannot shift another log's values.
        map[H.PBRINTS_HEADER]?.add(getDouble(record, H.PBRINTS_HEADER) ?: Double.NaN)
        map[H.INTAKE_TEMPERATURE_HEADER]?.add(getDouble(record, H.INTAKE_TEMPERATURE_HEADER) ?: Double.NaN)
        map[H.RPM_COLUMN_HEADER]?.add(getDouble(record, H.RPM_COLUMN_HEADER) ?: Double.NaN)
    }

    private fun parsePfiSplitRow(
        record: CSVRecord,
        map: Map<Med17LogFileContract.Header, MutableList<Double>>
    ) {
        val time = getDouble(record, H.TIME_STAMP_COLUMN_HEADER) ?: return
        val rpm = getDouble(record, H.RPM_COLUMN_HEADER) ?: return
        val pfi = getDouble(record, H.PFI_SPLIT_FACTOR_HEADER)
            ?: getDouble(record, H.PFI_SPLIT_FACTOR_UNLIM_HEADER) ?: return

        map[H.TIME_STAMP_COLUMN_HEADER]!!.add(time)
        map[H.RPM_COLUMN_HEADER]!!.add(rpm)
        map[H.PFI_SPLIT_FACTOR_HEADER]!!.add(pfi)
        if (H.PFI_SPLIT_FACTOR_UNLIM_HEADER in columnIndices) {
            map[H.PFI_SPLIT_FACTOR_UNLIM_HEADER]?.add(
                getDouble(record, H.PFI_SPLIT_FACTOR_UNLIM_HEADER) ?: Double.NaN
            )
        }
        if (H.ENGINE_LOAD_HEADER in columnIndices) {
            map[H.ENGINE_LOAD_HEADER]?.add(
                getDouble(record, H.ENGINE_LOAD_HEADER) ?: Double.NaN
            )
        }
        if (H.FUEL_PRESSURE_DIRECT_HEADER in columnIndices) {
            map[H.FUEL_PRESSURE_DIRECT_HEADER]?.add(
                getDouble(record, H.FUEL_PRESSURE_DIRECT_HEADER) ?: Double.NaN
            )
        }
        if (H.FUEL_PRESSURE_PORT_HEADER in columnIndices) {
            map[H.FUEL_PRESSURE_PORT_HEADER]?.add(
                getDouble(record, H.FUEL_PRESSURE_PORT_HEADER) ?: Double.NaN
            )
        }
        if (H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER in columnIndices) {
            map[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]?.add(
                getDouble(record, H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER) ?: Double.NaN
            )
        }
        if (H.BAROMETRIC_PRESSURE_HEADER in columnIndices) {
            map[H.BAROMETRIC_PRESSURE_HEADER]?.add(
                getDouble(record, H.BAROMETRIC_PRESSURE_HEADER) ?: Double.NaN
            )
        }
        if (H.THROTTLE_PLATE_ANGLE_HEADER in columnIndices) {
            map[H.THROTTLE_PLATE_ANGLE_HEADER]?.add(
                getDouble(record, H.THROTTLE_PLATE_ANGLE_HEADER) ?: Double.NaN
            )
        }
        if (H.FUEL_CUT_HEADER in columnIndices) {
            map[H.FUEL_CUT_HEADER]?.add(
                getDouble(record, H.FUEL_CUT_HEADER) ?: Double.NaN
            )
        }
        val hasDiTime = H.FUEL_INJECTOR_ON_TIME_HEADER in columnIndices ||
            H.FUEL_INJECTOR_ON_TIME_DIRECT_HEADER in columnIndices ||
            H.FUEL_INJECTOR_FIRST_PULSE_HEADER in columnIndices
        if (hasDiTime) {
            val diTime = getDouble(record, H.FUEL_INJECTOR_ON_TIME_HEADER)
                ?: getDouble(record, H.FUEL_INJECTOR_ON_TIME_DIRECT_HEADER)
                ?: getDouble(record, H.FUEL_INJECTOR_FIRST_PULSE_HEADER)
                ?: Double.NaN
            map[H.FUEL_INJECTOR_ON_TIME_HEADER]?.add(diTime)
        }
        val hasPfiTime = H.PFI_INJECTION_TIME_HEADER in columnIndices ||
            H.FUEL_INJECTOR_ON_TIME_PORT_HEADER in columnIndices
        if (hasPfiTime) {
            val pfiTime = getDouble(record, H.PFI_INJECTION_TIME_HEADER)
                ?: getDouble(record, H.FUEL_INJECTOR_ON_TIME_PORT_HEADER)
                ?: Double.NaN
            map[H.PFI_INJECTION_TIME_HEADER]?.add(pfiTime)
        }
        if (H.ETHANOL_CONTENT_HEADER in columnIndices) {
            map[H.ETHANOL_CONTENT_HEADER]?.add(getOptionalDouble(record, H.ETHANOL_CONTENT_HEADER))
        }
        if (H.MAP_SWITCH_HEADER in columnIndices) {
            map[H.MAP_SWITCH_HEADER]?.add(getOptionalDouble(record, H.MAP_SWITCH_HEADER))
        }
        if (H.REQUESTED_LAMBDA_HEADER in columnIndices) {
            map[H.REQUESTED_LAMBDA_HEADER]?.add(
                getDouble(record, H.REQUESTED_LAMBDA_HEADER) ?: Double.NaN
            )
        }
        for (header in ROW_MIX_HEADERS) {
            if (header in columnIndices) map[header]?.add(getOptionalDouble(record, header))
        }
    }

    private fun getDouble(
        record: CSVRecord,
        header: Med17LogFileContract.Header
    ): Double? {
        val idx = columnIndices[header] ?: return null
        if (idx >= record.size()) return null
        val raw = record.get(idx).trim()
        if (raw.isEmpty()) return null
        return parseLogDouble(raw, currentDelimiter)
            ?: throw IllegalArgumentException(
                "column '${col(header)}' contains non-numeric or non-finite value '$raw'"
            )
    }

    private fun headersFound(logType: LogType): Boolean {
        val hasTime = H.TIME_STAMP_COLUMN_HEADER in columnIndices
        val hasRpm = H.RPM_COLUMN_HEADER in columnIndices
        val hasThrottle = H.THROTTLE_PLATE_ANGLE_HEADER in columnIndices
        val hasBaro = H.BAROMETRIC_PRESSURE_HEADER in columnIndices
        val hasBoost = H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER in columnIndices
        val hasWgdc = H.WASTEGATE_DUTY_CYCLE_HEADER in columnIndices ||
                      H.LDR_DUTY_CYCLE_HEADER in columnIndices

        return when (logType) {
            LogType.LDRPID -> hasTime && hasRpm && hasThrottle && hasBaro &&
                    (hasBoost || H.PRE_THROTTLE_PRESSURE_HEADER in columnIndices) && hasWgdc
            LogType.OPTIMIZER -> hasTime && hasRpm && hasThrottle && hasBaro &&
                    (hasBoost || H.PRE_THROTTLE_PRESSURE_HEADER in columnIndices) &&
                    hasWgdc &&
                    H.REQUESTED_PRESSURE_HEADER in columnIndices &&
                    (H.REQUESTED_LOAD_HEADER in columnIndices ||
                     H.REQUESTED_LOAD_ALT_HEADER in columnIndices) &&
                    H.ENGINE_LOAD_HEADER in columnIndices
            LogType.FUEL_TRIM -> {
                val hasStft = H.STFT_COLUMN_HEADER in columnIndices ||
                              H.STFT_MIXED_COLUMN_HEADER in columnIndices ||
                              H.STFT_PERCENT_HEADER in columnIndices
                val hasLtft = H.LTFT_COLUMN_HEADER in columnIndices ||
                              H.LONG_TERM_FT_HEADER in columnIndices ||
                              H.LTFT_PERCENT_HEADER in columnIndices
                val hasLoad = H.ENGINE_LOAD_HEADER in columnIndices
                hasTime && hasRpm && hasLoad && (hasStft || hasLtft)
            }
            LogType.PFI_SPLIT -> {
                val hasPfi = H.PFI_SPLIT_FACTOR_HEADER in columnIndices ||
                             H.PFI_SPLIT_FACTOR_UNLIM_HEADER in columnIndices
                hasTime && hasRpm && hasPfi
            }
            LogType.PLSOL -> {
                val hasLoad = H.ENGINE_LOAD_HEADER in columnIndices
                hasTime && hasLoad && hasBoost && hasBaro && hasThrottle
            }
        }
    }

    private fun missingHeaders(logType: LogType): Set<String> {
        val missing = linkedSetOf<String>()

        fun require(header: H) {
            if (header !in columnIndices) missing += col(header)
        }

        fun requireAny(label: String, vararg headers: H) {
            if (headers.none { it in columnIndices }) missing += label
        }

        require(H.TIME_STAMP_COLUMN_HEADER)
        when (logType) {
            LogType.LDRPID -> {
                require(H.RPM_COLUMN_HEADER)
                require(H.THROTTLE_PLATE_ANGLE_HEADER)
                require(H.BAROMETRIC_PRESSURE_HEADER)
                requireAny(
                    "${col(H.PRE_THROTTLE_PRESSURE_HEADER)} or ${col(H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)}",
                    H.PRE_THROTTLE_PRESSURE_HEADER,
                    H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
                )
                requireAny(
                    "${col(H.WASTEGATE_DUTY_CYCLE_HEADER)} or ${col(H.LDR_DUTY_CYCLE_HEADER)}",
                    H.WASTEGATE_DUTY_CYCLE_HEADER,
                    H.LDR_DUTY_CYCLE_HEADER
                )
            }
            LogType.OPTIMIZER -> {
                require(H.RPM_COLUMN_HEADER)
                require(H.THROTTLE_PLATE_ANGLE_HEADER)
                require(H.BAROMETRIC_PRESSURE_HEADER)
                requireAny(
                    "${col(H.PRE_THROTTLE_PRESSURE_HEADER)} or ${col(H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)}",
                    H.PRE_THROTTLE_PRESSURE_HEADER,
                    H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
                )
                require(H.REQUESTED_PRESSURE_HEADER)
                require(H.ENGINE_LOAD_HEADER)
                requireAny(
                    "${col(H.WASTEGATE_DUTY_CYCLE_HEADER)} or ${col(H.LDR_DUTY_CYCLE_HEADER)}",
                    H.WASTEGATE_DUTY_CYCLE_HEADER,
                    H.LDR_DUTY_CYCLE_HEADER
                )
                requireAny(
                    "${col(H.REQUESTED_LOAD_HEADER)} or ${col(H.REQUESTED_LOAD_ALT_HEADER)}",
                    H.REQUESTED_LOAD_HEADER,
                    H.REQUESTED_LOAD_ALT_HEADER
                )
            }
            LogType.FUEL_TRIM -> {
                require(H.RPM_COLUMN_HEADER)
                require(H.ENGINE_LOAD_HEADER)
                requireAny(
                    "${col(H.STFT_COLUMN_HEADER)} or ${col(H.STFT_MIXED_COLUMN_HEADER)} or " +
                        "${col(H.LTFT_COLUMN_HEADER)} or ${col(H.LONG_TERM_FT_HEADER)} or " +
                        "${col(H.STFT_PERCENT_HEADER)} or ${col(H.LTFT_PERCENT_HEADER)}",
                    H.STFT_COLUMN_HEADER,
                    H.STFT_MIXED_COLUMN_HEADER,
                    H.LTFT_COLUMN_HEADER,
                    H.LONG_TERM_FT_HEADER,
                    H.STFT_PERCENT_HEADER,
                    H.LTFT_PERCENT_HEADER
                )
            }
            LogType.PFI_SPLIT -> {
                require(H.RPM_COLUMN_HEADER)
                requireAny(
                    "${col(H.PFI_SPLIT_FACTOR_HEADER)} or ${col(H.PFI_SPLIT_FACTOR_UNLIM_HEADER)}",
                    H.PFI_SPLIT_FACTOR_HEADER,
                    H.PFI_SPLIT_FACTOR_UNLIM_HEADER
                )
            }
            LogType.PLSOL -> {
                require(H.ENGINE_LOAD_HEADER)
                require(H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)
                require(H.BAROMETRIC_PRESSURE_HEADER)
                require(H.THROTTLE_PLATE_ANGLE_HEADER)
            }
        }
        return missing
    }

    private fun primaryRowCount(
        logType: LogType,
        map: Map<Med17LogFileContract.Header, MutableList<Double>>
    ): Int = when (logType) {
        LogType.LDRPID,
        LogType.OPTIMIZER,
        LogType.FUEL_TRIM,
        LogType.PFI_SPLIT -> map[H.RPM_COLUMN_HEADER]?.size ?: 0
        LogType.PLSOL -> map[H.ENGINE_LOAD_HEADER]?.size ?: 0
    }

    private fun generateMap(logType: LogType): Map<Med17LogFileContract.Header, MutableList<Double>> {
        val map = mutableMapOf<Med17LogFileContract.Header, MutableList<Double>>()

        map[H.START_TIME_HEADER] = mutableListOf()

        when (logType) {
            LogType.LDRPID -> {
                map[H.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[H.RPM_COLUMN_HEADER] = mutableListOf()
                map[H.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[H.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[H.WASTEGATE_DUTY_CYCLE_HEADER] = mutableListOf()
                map[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
                map[H.SELECTED_GEAR_HEADER] = mutableListOf()
                map[H.REQUESTED_PRESSURE_HEADER] = mutableListOf()
                map[H.INTAKE_TEMPERATURE_HEADER] = mutableListOf()
                map[H.RELATIVE_REQUESTED_PRESSURE_HEADER] = mutableListOf()
            }
            LogType.OPTIMIZER -> {
                map[H.RELATIVE_REQUESTED_PRESSURE_HEADER] = mutableListOf()
                map[H.SELECTED_GEAR_HEADER] = mutableListOf()
                map[H.INTAKE_TEMPERATURE_HEADER] = mutableListOf()
                map[H.REQUESTED_PRESSURE_MAX_HEADER] = mutableListOf()
                map[H.WIDE_BAND_O2_HEADER] = mutableListOf()
                map[H.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[H.RPM_COLUMN_HEADER] = mutableListOf()
                map[H.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[H.WASTEGATE_DUTY_CYCLE_HEADER] = mutableListOf()
                map[H.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
                map[H.REQUESTED_PRESSURE_HEADER] = mutableListOf()
                map[H.REQUESTED_LOAD_HEADER] = mutableListOf()
                map[H.ENGINE_LOAD_HEADER] = mutableListOf()
                map[H.FUPSRLS_HEADER] = mutableListOf()
                map[H.PBRINTS_HEADER] = mutableListOf()
                map[H.FUEL_INJECTOR_ON_TIME_HEADER] = mutableListOf()
                map[H.PFI_SPLIT_FACTOR_HEADER] = mutableListOf()
                map[H.STFT_MIXED_COLUMN_HEADER] = mutableListOf()
                map[H.REQUESTED_LAMBDA_HEADER] = mutableListOf()
                map[H.ETHANOL_CONTENT_HEADER] = mutableListOf()
                map[H.MAP_SWITCH_HEADER] = mutableListOf()
                map[H.FUEL_PRESSURE_DIRECT_HEADER] = mutableListOf()
                map[H.FUEL_PRESSURE_PORT_HEADER] = mutableListOf()
                for (header in ROW_MIX_HEADERS) {
                    map[header] = mutableListOf()
                }
                map[H.ENGINE_TEMPERATURE_HEADER] = mutableListOf()
                map[H.BATTERY_VOLTAGE_HEADER] = mutableListOf()
            }
            LogType.FUEL_TRIM -> {
                map[H.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[H.RPM_COLUMN_HEADER] = mutableListOf()
                map[H.ENGINE_LOAD_HEADER] = mutableListOf()
                map[H.STFT_COLUMN_HEADER] = mutableListOf()
                map[H.STFT_MIXED_COLUMN_HEADER] = mutableListOf()
                map[H.LTFT_COLUMN_HEADER] = mutableListOf()
                map[H.LONG_TERM_FT_HEADER] = mutableListOf()
                map[H.FUEL_MASS_REL_HEADER] = mutableListOf()
                map[H.LAMBDA_CONTROL_ACTIVE_HEADER] = mutableListOf()
                map[H.REQUESTED_LAMBDA_HEADER] = mutableListOf()
                map[H.STFT_BANK1_HEADER] = mutableListOf()
                map[H.STFT_BANK2_HEADER] = mutableListOf()
                for (header in FUEL_TRIM_OPTIONAL_HEADERS) {
                    map[header] = mutableListOf()
                }
            }
            LogType.PFI_SPLIT -> {
                map[H.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[H.RPM_COLUMN_HEADER] = mutableListOf()
                map[H.PFI_SPLIT_FACTOR_HEADER] = mutableListOf()
                map[H.PFI_SPLIT_FACTOR_UNLIM_HEADER] = mutableListOf()
                map[H.ENGINE_LOAD_HEADER] = mutableListOf()
                map[H.FUEL_PRESSURE_DIRECT_HEADER] = mutableListOf()
                map[H.FUEL_PRESSURE_PORT_HEADER] = mutableListOf()
                map[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
                map[H.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[H.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[H.FUEL_CUT_HEADER] = mutableListOf()
                map[H.FUEL_INJECTOR_ON_TIME_HEADER] = mutableListOf()
                map[H.PFI_INJECTION_TIME_HEADER] = mutableListOf()
                map[H.ETHANOL_CONTENT_HEADER] = mutableListOf()
                map[H.MAP_SWITCH_HEADER] = mutableListOf()
                map[H.REQUESTED_LAMBDA_HEADER] = mutableListOf()
                for (header in ROW_MIX_HEADERS) {
                    map[header] = mutableListOf()
                }
            }
            LogType.PLSOL -> {
                map[H.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[H.ENGINE_LOAD_HEADER] = mutableListOf()
                map[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
                map[H.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[H.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[H.FUPSRLS_HEADER] = mutableListOf()
                map[H.PBRINTS_HEADER] = mutableListOf()
                map[H.INTAKE_TEMPERATURE_HEADER] = mutableListOf()
                map[H.RPM_COLUMN_HEADER] = mutableListOf()
            }
        }

        if (logType == LogType.OPTIMIZER || logType == LogType.FUEL_TRIM || logType == LogType.PFI_SPLIT) {
            for ((_, ran) in Med17RowChannels.HELD) map[ran] = mutableListOf()
        }

        return map
    }
}
