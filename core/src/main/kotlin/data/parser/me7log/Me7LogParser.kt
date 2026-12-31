package data.parser.me7log

import data.contract.Me7LogFileContract
import data.logger.LoggedFlagColumn
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import domain.model.ldrpid.IlimitChannels
import org.apache.commons.csv.CSVFormat
import java.io.File
import java.io.FileReader

data class LogLoadProgress(val loaded: Int, val total: Int)

class Me7LogParser(
    private val headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
) {

    private fun col(header: Me7LogFileContract.Header): String =
        headers[header] ?: header.defaultHeader

    enum class LogType {
        OPEN_LOOP,
        CLOSED_LOOP,
        LDRPID,
        KFVPDKSD,
        OPTIMIZER,
        PLSOL
    }

    fun interface ProgressCallback {
        fun onProgress(value: Int, max: Int)
    }

    private val unusableFiles = linkedMapOf<String, List<Me7LogFileContract.Header>>()

    /** Files read for a log of any type that lack a column it needs, each with the headers it lacks. */
    val filesWithoutColumns: Map<String, List<Me7LogFileContract.Header>> get() = unusableFiles

    companion object {
        private val startTimeClockRegex = Regex("""\b\d{1,2}:(\d{2}):(\d{2}(?:\.\d+)?)\b""")

        /** The start time in ME7Logger's "Log started at:" [line], in seconds past the hour; null in any other line. */
        private fun startClockIn(line: String): Double? {
            if (!line.contains("Log started at:")) return null
            val (minutes, seconds) = startTimeClockRegex.find(line.substringAfter("Log started at:"))?.destructured ?: return null
            return minutes.toDouble() * 60 + seconds.toDouble()
        }

        /** When the log in [file] started, in seconds past the hour; null when it does not say. */
        fun startClock(file: File): Double? =
            file.bufferedReader(Charsets.ISO_8859_1).useLines { lines -> lines.take(40).firstNotNullOfOrNull(::startClockIn) }

        /**
         * What a tool says when none of [source]'s logs gave it a row: which columns the files lack, else that no
         * file has a data row that can be read. [lacking] is [filesWithoutColumns] of the parse.
         */
        fun noUsableDataReason(
            source: String,
            lacking: Map<String, List<Me7LogFileContract.Header>>,
            headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
        ): String {
            if (lacking.isEmpty()) {
                return "No usable log data in $source: no file there has a data row that can be read."
            }
            val detail = lacking.entries.take(3).joinToString(" ") { (file, missing) ->
                "$file lacks ${missing.joinToString { headers[it] ?: it.defaultHeader }}."
            } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
            return "No usable log data in $source. $detail Column names are set in Setup → Log Headers."
        }

        /** pssol_w of a KFVPDKSD row that has none: an absolute pressure is never negative, and parsed values are finite. */
        const val NO_REQUEST = -1.0

        /**
         * The KFVPDKSD request column also shows where each log begins in the joined columns: a file's first row holds
         * its pssol_w below [NO_REQUEST]. [requestOf] reads the value back, also of any other row.
         */
        fun asFirstRequest(request: Double): Double = if (request < 0) NO_REQUEST else NO_REQUEST - 1.0 - request

        fun isFirstRequest(stored: Double): Boolean = stored < NO_REQUEST

        fun requestOf(stored: Double): Double = if (isFirstRequest(stored)) NO_REQUEST - 1.0 - stored else stored

        /**
         * Short note for a load that other files fed (#307): names each skipped file and the configured
         * columns it lacks, or null when every file had all required columns.
         */
        fun skippedFilesNote(
            lacking: Map<String, List<Me7LogFileContract.Header>>,
            headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
        ): String? = skippedFilesNote(lacking.toList(), headers, limit = 3)

        internal fun skippedFilesNote(
            lacking: List<Pair<String, List<Me7LogFileContract.Header>>>,
            headers: Map<Me7LogFileContract.Header, String>,
            limit: Int,
        ): String? {
            if (lacking.isEmpty()) return null
            val detail = lacking.take(limit).joinToString(" ") { (file, missing) ->
                "Skipped $file: lacks ${missing.joinToString { headers[it] ?: it.defaultHeader }}."
            } + if (lacking.size > limit) " ${lacking.size - limit} more files lack columns." else ""
            return "$detail Column names are set in Setup → Log Headers."
        }
    }

    private var timeColumnIndex = -1
    private var rpmColumnIndex = -1
    private var stftColumnIndex = -1
    private var ltftColumnIndex = -1
    private var mafVoltageIndex = -1
    private var mafGramsPerSecondIndex = -1
    private var throttlePlateAngleIndex = -1
    private var lambdaControlActiveIndex = -1
    private var requestedLambdaIndex = -1
    private var fuelInjectorOnTimeIndex = -1
    private var engineLoadIndex = -1
    private var wastegateDutyCycleIndex = -1
    private var barometricPressureIndex = -1
    private var absoluteBoostPressureActualIndex = -1
    private var selectedGearIndex = -1
    private var wideBandO2Index = -1
    private var requestedPressureIndex = -1
    private var requestedLoadIndex = -1
    private var actualLoadIndex = -1
    private var relativeFuelMassIndex = -1
    private var additiveAdaptationIndex = -1
    private var canisterPurgeIndex = -1
    private var fullLoadEnrichmentIndex = -1
    private var catalystHeatingIndex = -1
    private var transientCompensationIndex = -1
    private var fuelCutIndex = -1
    private var relativeRequestedPressureIndex = -1
    private var intakeTemperatureIndex = -1
    private var requestedPressureMaxIndex = -1
    private var setpointWordIndex = -1
    private var setpointByteIndex = -1
    private var coolantIndex = -1
    private var batteryVoltageIndex = -1
    private var ilimitRefIndex = -1
    private var ilimitCorrIndex = -1
    private var ilimitIndex = -1
    private var baseBoostPressureIndex = -1
    private var ecuDefinitionName: String? = null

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

    private val setpointSourceList = mutableListOf<SetpointSource>()

    /**
     * Where each LDRPID log read by the last [parseLogFiles] / [parseLogFile] call took its boost setpoint from, in
     * file order. The setpoint is plsol_w, else plsol (ME7 FR: plsol = pssol / vpsspls_w, me7-raw.txt ~:142841; the
     * LDRPID's lde is plsol - pvdkds, ~:144350); never pssol_w. A log with neither column has a null [SetpointSource.column].
     */
    val setpointSources: List<SetpointSource> get() = setpointSourceList.toList()

    fun parseLogDirectory(logType: LogType, directory: File, callback: ProgressCallback): Map<Me7LogFileContract.Header, List<Double>> {
        val files = directory.listFiles() ?: return generateMap(logType)
        return parseLogFiles(logType, files.toList(), callback)
    }

    /** Parses exactly [files] (a revision's chosen logs), in order. */
    fun parseLogFiles(logType: LogType, files: List<File>, callback: ProgressCallback): Map<Me7LogFileContract.Header, List<Double>> {
        val map = generateMap(logType)
        setpointSourceList.clear()
        clearIlimitChannels()
        val numFiles = files.size
        var count = 0

        for (file in files) {
            parse(file, logType, map)
            callback.onProgress(++count, numFiles)
        }

        clearUnusableFuelCut(map)
        return map
    }

    fun parseLogFile(
        logType: LogType,
        file: File,
        requireLambdaControl: Boolean = true,
    ): Map<Me7LogFileContract.Header, List<Double>> =
        parseLogFile(logType, file, requireLambdaControl) {}

    /** Report this file's missing columns before the basename-keyed summary can combine different files. */
    internal fun parseLogFile(
        logType: LogType,
        file: File,
        requireLambdaControl: Boolean = true,
        onMissingColumns: (List<Me7LogFileContract.Header>) -> Unit,
    ): Map<Me7LogFileContract.Header, List<Double>> {
        val map = generateMap(logType)
        setpointSourceList.clear()
        clearIlimitChannels()
        parse(file, logType, map, requireLambdaControl, onMissingColumns)
        clearUnusableFuelCut(map)
        return map
    }

    private fun clearUnusableFuelCut(map: Map<Me7LogFileContract.Header, MutableList<Double>>) {
        map[Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER]?.let { list ->
            if (list.none { it.isFinite() }) list.clear()
        }
    }

    private var currentDelimiter: Char = ','

    private fun parse(
        file: File,
        logType: LogType,
        map: Map<Me7LogFileContract.Header, MutableList<Double>>,
        requireLambdaControl: Boolean = true,
        onMissingColumns: (List<Me7LogFileContract.Header>) -> Unit = {},
    ) {
        resetIndices()
        currentDelimiter = detectCsvDelimiter(file)
        try {
            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                var headersFound = false
                val records = CSVFormat.RFC4180.withDelimiter(currentDelimiter).parse(reader)
                val iterator = records.iterator()

                while (iterator.hasNext()) {
                    val record = iterator.next()
                    if (record.size() > 0) {
                        val string = record.get(0).removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF")
                        if (string.contains("Used EcuDefinition file:")) {
                            ecuDefinitionName = string.substringAfter("Used EcuDefinition file:").trim().ifEmpty { null }
                        }
                        startClockIn(string)?.let { map[Me7LogFileContract.Header.START_TIME_HEADER]!!.add(it) }
                    }

                    for (i in 0 until record.size()) {
                        val trimmed = record.get(i).trim()
                            .removePrefix("\uFEFF")
                            .removePrefix("\u00EF\u00BB\u00BF")
                            .removeSurrounding("\"")
                            .trim()
                        when {
                            col(Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER) == trimmed -> timeColumnIndex = i
                            col(Me7LogFileContract.Header.RPM_COLUMN_HEADER) == trimmed -> rpmColumnIndex = i
                            col(Me7LogFileContract.Header.STFT_COLUMN_HEADER) == trimmed -> stftColumnIndex = i
                            col(Me7LogFileContract.Header.LTFT_COLUMN_HEADER) == trimmed -> ltftColumnIndex = i
                            col(Me7LogFileContract.Header.MAF_VOLTAGE_HEADER) == trimmed -> mafVoltageIndex = i
                            col(Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER) == trimmed -> mafGramsPerSecondIndex = i
                            col(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER) == trimmed -> throttlePlateAngleIndex = i
                            col(Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER) == trimmed -> lambdaControlActiveIndex = i
                            col(Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER) == trimmed -> requestedLambdaIndex = i
                            col(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER) == trimmed -> fuelInjectorOnTimeIndex = i
                            col(Me7LogFileContract.Header.ENGINE_LOAD_HEADER) == trimmed -> engineLoadIndex = i
                            col(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER) == trimmed -> absoluteBoostPressureActualIndex = i
                            col(Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER) == trimmed -> barometricPressureIndex = i
                            col(Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER) == trimmed -> wastegateDutyCycleIndex = i
                            col(Me7LogFileContract.Header.SELECTED_GEAR_HEADER) == trimmed -> selectedGearIndex = i
                            col(Me7LogFileContract.Header.WIDE_BAND_O2_HEADER) == trimmed -> wideBandO2Index = i
                            col(Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER) == trimmed -> requestedPressureIndex = i
                            col(Me7LogFileContract.Header.REQUESTED_LOAD_HEADER) == trimmed -> requestedLoadIndex = i
                            col(Me7LogFileContract.Header.ACTUAL_LOAD_HEADER) == trimmed -> actualLoadIndex = i
                            col(Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER) == trimmed -> relativeFuelMassIndex = i
                            col(Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER) == trimmed -> additiveAdaptationIndex = i
                            col(Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER) == trimmed -> canisterPurgeIndex = i
                            col(Me7LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER) == trimmed -> fullLoadEnrichmentIndex = i
                            col(Me7LogFileContract.Header.CATALYST_HEATING_HEADER) == trimmed -> catalystHeatingIndex = i
                            col(Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER) == trimmed -> transientCompensationIndex = i
                            col(Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER) == trimmed -> fuelCutIndex = i
                            col(Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER) == trimmed -> relativeRequestedPressureIndex = i
                            col(Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER) == trimmed -> intakeTemperatureIndex = i
                            col(Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER) == trimmed -> requestedPressureMaxIndex = i
                            Me7LogFileContract.SETPOINT_WORD_LABEL == trimmed -> setpointWordIndex = i
                            Me7LogFileContract.SETPOINT_BYTE_LABEL == trimmed -> setpointByteIndex = i
                            Me7LogFileContract.ENGINE_TEMPERATURE_LABEL == trimmed || trimmed == "tmotlin" -> if (coolantIndex == -1) coolantIndex = i
                            Me7LogFileContract.BATTERY_VOLTAGE_LABEL == trimmed ||
                                Me7LogFileContract.BATTERY_VOLTAGE_ALT_LABEL == trimmed ||
                                trimmed == "ub" || trimmed == "ubatt" -> if (batteryVoltageIndex == -1) batteryVoltageIndex = i
                            Me7LogFileContract.ILIMIT_REF_LABEL == trimmed -> ilimitRefIndex = i
                            Me7LogFileContract.ILIMIT_CORR_LABEL == trimmed -> ilimitCorrIndex = i
                            Me7LogFileContract.ILIMIT_LABEL == trimmed -> ilimitIndex = i
                            Me7LogFileContract.BASE_BOOST_PRESSURE_LABEL == trimmed -> baseBoostPressureIndex = i
                        }
                    }

                    headersFound = headersFound(logType)
                    if (headersFound) break
                }
                if (headersFound && logType == LogType.LDRPID) {
                    setpointSourceList += SetpointSource(
                        file = file.name,
                        column = when {
                            setpointWordIndex != -1 -> Me7LogFileContract.SETPOINT_WORD_LABEL
                            setpointByteIndex != -1 -> Me7LogFileContract.SETPOINT_BYTE_LABEL
                            else -> null
                        },
                        ecuDefinition = ecuDefinitionName
                    )
                }

                if (!headersFound) {
                    val needed = when (logType) {
                        LogType.OPEN_LOOP -> openLoopColumns()
                        LogType.CLOSED_LOOP -> closedLoopColumns()
                        LogType.KFVPDKSD -> kfvpdksdColumns()
                        LogType.LDRPID -> ldrpidColumns()
                        LogType.OPTIMIZER -> optimizerColumns()
                        LogType.PLSOL -> plsolColumns()
                    }
                    if (needed.isNotEmpty()) {
                        val missing = needed.filter { it.second == -1 }.map { it.first }
                        onMissingColumns(missing)
                        unusableFiles[file.name] = missing
                    }
                }

                if (headersFound) {
                    // Where this file's rows start in the joined columns (KFVPDKSD's tip-ins never run across it).
                    val firstRow = map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]?.size ?: 0
                    val sizesBefore = if (logType == LogType.CLOSED_LOOP || logType == LogType.OPEN_LOOP) {
                        map.filterKeys { it != Me7LogFileContract.Header.START_TIME_HEADER }
                            .mapValues { it.value.size }
                    } else emptyMap()
                    val lambdaControlFlag = LoggedFlagColumn()
                    val fuelCutFlag = LoggedFlagColumn()
                    var dataStarted = false
                    while (iterator.hasNext()) {
                        val record = iterator.next()
                        try {
                            when (logType) {
                                LogType.CLOSED_LOOP, LogType.OPEN_LOOP -> {
                                    if (record.size() == 0 || (0 until record.size()).all { record.get(it).isBlank() }) continue
                                    val timeVal = parseOptionalFiniteDouble(record, timeColumnIndex)
                                    if (!dataStarted && timeVal == null && isMe7PreambleRow(record)) {
                                        continue
                                    }
                                    dataStarted = true
                                    // Sample flag columns on every data row before any required cell
                                    // (including timestamp) can drop the row.
                                    parseOptionalFiniteDouble(record, lambdaControlActiveIndex)?.let(lambdaControlFlag::sample)
                                    if (fuelCutIndex != -1) {
                                        parseOptionalFiniteDouble(record, fuelCutIndex)?.let(fuelCutFlag::sample)
                                    }
                                    val time = timeVal ?: throw NumberFormatException("Non-finite or invalid timestamp")
                                    val rpm = parseFiniteDouble(record, rpmColumnIndex)
                                    val stft = parseFiniteDouble(record, stftColumnIndex)
                                    val ltft = parseFiniteDouble(record, ltftColumnIndex)
                                    val mafVoltage = parseFiniteDouble(record, mafVoltageIndex)
                                    val throttlePlateAngle = parseFiniteDouble(record, throttlePlateAngleIndex)
                                    val lambdaControlActive = parseFiniteDouble(record, lambdaControlActiveIndex)
                                    val engineLoad = parseFiniteDouble(record, engineLoadIndex)
                                    // Optional channels: if the column exists, a row whose value
                                    // does not parse is skipped whole (the throw lands in the
                                    // catch below) so these stay aligned with the required columns.
                                    // B_sa is NaN-aligned instead, so blank/unusable cells never drop rows.
                                    val relFuelMass = if (relativeFuelMassIndex != -1) parseFiniteDouble(record, relativeFuelMassIndex) else null
                                    val additiveAdaptation = if (additiveAdaptationIndex != -1) parseFiniteDouble(record, additiveAdaptationIndex) else null
                                    val canisterPurge = if (canisterPurgeIndex != -1) parseFiniteDouble(record, canisterPurgeIndex) else null
                                    val fullLoadEnrichment = if (fullLoadEnrichmentIndex != -1) parseFiniteDouble(record, fullLoadEnrichmentIndex) else null
                                    val catalystHeating = if (catalystHeatingIndex != -1) parseFiniteDouble(record, catalystHeatingIndex) else null
                                    val transientCompensation = if (transientCompensationIndex != -1) parseFiniteDouble(record, transientCompensationIndex) else null
                                    val fuelCut = if (fuelCutIndex != -1) parseOptionalFiniteDouble(record, fuelCutIndex) else null
                                    // lamsbg_w is required for open loop (below) and optional for
                                    // closed loop, where it feeds the rk_w fuel-chain inversion.
                                    val closedLoopLambdaTarget = if (logType == LogType.CLOSED_LOOP && requestedLambdaIndex != -1) parseFiniteDouble(record, requestedLambdaIndex) else null

                                    // Parse ALL open-loop fields before mutating any list so a bad
                                    // wideband/MAF/lambda/injector cell never desynchronizes column lengths.
                                    val mafGsec = if (logType == LogType.OPEN_LOOP) parseFiniteDouble(record, mafGramsPerSecondIndex) else null
                                    val requestedLambda = if (logType == LogType.OPEN_LOOP) parseFiniteDouble(record, requestedLambdaIndex) else null
                                    val fuelInjectorOnTime = if (logType == LogType.OPEN_LOOP) parseFiniteDouble(record, fuelInjectorOnTimeIndex) else null
                                    val wideBandO2 = if (logType == LogType.OPEN_LOOP && wideBandO2Index != -1) parseFiniteDouble(record, wideBandO2Index) else null

                                    if (logType == LogType.OPEN_LOOP) {
                                        map[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]!!.add(mafGsec!!)
                                        map[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER]!!.add(requestedLambda!!)
                                        map[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]!!.add(fuelInjectorOnTime!!)
                                        wideBandO2?.let { map[Me7LogFileContract.Header.WIDE_BAND_O2_HEADER]!!.add(it) }
                                    }

                                    map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.add(time)
                                    map[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.add(rpm)
                                    map[Me7LogFileContract.Header.STFT_COLUMN_HEADER]!!.add(stft)
                                    map[Me7LogFileContract.Header.LTFT_COLUMN_HEADER]!!.add(ltft)
                                    map[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER]!!.add(mafVoltage)
                                    map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttlePlateAngle)
                                    map[Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER]!!.add(lambdaControlActive)
                                    map[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]!!.add(engineLoad)
                                    relFuelMass?.let { map[Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER]!!.add(it) }
                                    additiveAdaptation?.let { map[Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER]!!.add(it) }
                                    canisterPurge?.let { map[Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER]!!.add(it) }
                                    fullLoadEnrichment?.let { map[Me7LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER]!!.add(it) }
                                    catalystHeating?.let { map[Me7LogFileContract.Header.CATALYST_HEATING_HEADER]!!.add(it) }
                                    transientCompensation?.let { map[Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER]!!.add(it) }
                                    map[Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER]!!.add(fuelCut ?: Double.NaN)
                                    closedLoopLambdaTarget?.let { map[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER]!!.add(it) }
                                }
                                LogType.LDRPID -> {
                                    // Parse all values first to ensure atomicity
                                    val time = parseFiniteDouble(record, timeColumnIndex)
                                    val rpm = parseFiniteDouble(record, rpmColumnIndex)
                                    val throttle = parseFiniteDouble(record, throttlePlateAngleIndex)
                                    val baro = parseFiniteDouble(record, barometricPressureIndex)
                                    val wgdc = parseFiniteDouble(record, wastegateDutyCycleIndex)
                                    val absBoost = parseFiniteDouble(record, absoluteBoostPressureActualIndex)
                                    val gear = parseFiniteDouble(record, selectedGearIndex)
                                    // Row-aligned boost setpoint (hPa): NaN where the log has no such column.
                                    val setpointIndex = if (setpointWordIndex != -1) setpointWordIndex else setpointByteIndex
                                    val setpoint = if (setpointIndex != -1 && setpointIndex < record.size())
                                        parseLogDouble(record.get(setpointIndex), currentDelimiter) ?: Double.NaN
                                    else Double.NaN

                                    // Optional, row-aligned like the setpoint: a log without them stays readable.
                                    fun optional(index: Int) = if (index != -1 && index < record.size())
                                        parseLogDouble(record.get(index), currentDelimiter) ?: Double.NaN
                                    else Double.NaN
                                    map[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER]!!.add(optional(intakeTemperatureIndex))
                                    map[Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER]!!.add(optional(relativeRequestedPressureIndex))
                                    map[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER]!!.add(setpoint)
                                    map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.add(time)
                                    map[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.add(rpm)
                                    map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
                                    map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
                                    map[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER]!!.add(wgdc)
                                    map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
                                    map[Me7LogFileContract.Header.SELECTED_GEAR_HEADER]!!.add(gear)
                                    ilimitCoolant.add(optional(coolantIndex))
                                    ilimitBattery.add(optional(batteryVoltageIndex))
                                    ilimitRef.add(optional(ilimitRefIndex))
                                    ilimitCorr.add(optional(ilimitCorrIndex))
                                    ilimitLimit.add(optional(ilimitIndex))
                                    ilimitBaseBoost.add(optional(baseBoostPressureIndex))
                                }
                                LogType.KFVPDKSD -> {
                                    // Parse all values first to ensure atomicity
                                    val time = parseFiniteDouble(record, timeColumnIndex)
                                    val rpm = parseFiniteDouble(record, rpmColumnIndex)
                                    val throttle = parseFiniteDouble(record, throttlePlateAngleIndex)
                                    val baro = parseFiniteDouble(record, barometricPressureIndex)
                                    val absBoost = parseFiniteDouble(record, absoluteBoostPressureActualIndex)
                                    // Row-aligned optional WGDC (ldtvm) for KFVPDKSD base-spring safety validation
                                    val wgdc = if (wastegateDutyCycleIndex != -1 && wastegateDutyCycleIndex < record.size()) {
                                        parseLogDouble(record.get(wastegateDutyCycleIndex), currentDelimiter) ?: Double.NaN
                                    } else Double.NaN
                                    // Optional, row-aligned pssol_w for the tip-ins: [NO_REQUEST] where the log has none. A
                                    // file's first row is marked as one, see [asFirstRequest].
                                    val logged = if (requestedPressureIndex != -1 && requestedPressureIndex < record.size()) {
                                        parseLogDouble(record.get(requestedPressureIndex), currentDelimiter)
                                            ?.takeIf { it.isFinite() && it >= 0 } ?: NO_REQUEST
                                    } else NO_REQUEST
                                    val rows = map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.size
                                    val request = if (rows == firstRow) asFirstRequest(logged) else logged

                                    map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.add(time)
                                    map[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.add(rpm)
                                    map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
                                    map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
                                    map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
                                    map[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER]!!.add(wgdc)
                                    map[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER]!!.add(request)
                                }
                                LogType.PLSOL -> {
                                    val time = parseFiniteDouble(record, timeColumnIndex)
                                    val engineLoad = parseFiniteDouble(record, engineLoadIndex)
                                    val absBoost = parseFiniteDouble(record, absoluteBoostPressureActualIndex)
                                    val baro = parseFiniteDouble(record, barometricPressureIndex)
                                    val throttle = parseFiniteDouble(record, throttlePlateAngleIndex)

                                    map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.add(time)
                                    map[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]!!.add(engineLoad)
                                    map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
                                    map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
                                    map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
                                }
                                LogType.OPTIMIZER -> {
                                    // Parse all required values first to ensure atomicity
                                    val time = parseFiniteDouble(record, timeColumnIndex)
                                    val rpm = parseFiniteDouble(record, rpmColumnIndex)
                                    val throttle = parseFiniteDouble(record, throttlePlateAngleIndex)
                                    val wgdc = parseFiniteDouble(record, wastegateDutyCycleIndex)
                                    val baro = parseFiniteDouble(record, barometricPressureIndex)
                                    val absBoost = parseFiniteDouble(record, absoluteBoostPressureActualIndex)
                                    val reqPressure = parseFiniteDouble(record, requestedPressureIndex)
                                    val reqLoad = parseFiniteDouble(record, requestedLoadIndex)
                                    val engLoad = parseFiniteDouble(record, engineLoadIndex)
                                    // rl is optional - parse safely so a failure doesn't skip the row
                                    val actLoad = if (actualLoadIndex != -1) {
                                        try { parseFiniteDouble(record, actualLoadIndex) } catch (_: NumberFormatException) { null }
                                    } else null
                                    // Optional: MAF g/s for mechanical limit detection
                                    val mafGs = if (mafGramsPerSecondIndex != -1) {
                                        try { parseFiniteDouble(record, mafGramsPerSecondIndex) } catch (_: NumberFormatException) { null }
                                    } else null
                                    // Optional: Fuel injector on-time for mechanical limit detection
                                    val injOnTime = if (fuelInjectorOnTimeIndex != -1) {
                                        try { parseFiniteDouble(record, fuelInjectorOnTimeIndex) } catch (_: NumberFormatException) { null }
                                    } else null
                                    // Optional: MAF voltage for sensor saturation detection
                                    val mafV = if (mafVoltageIndex != -1) {
                                        try { parseFiniteDouble(record, mafVoltageIndex) } catch (_: NumberFormatException) { null }
                                    } else null

                                    val relativeRequest = if (relativeRequestedPressureIndex != -1 && relativeRequestedPressureIndex < record.size()) {
                                        parseLogDouble(record.get(relativeRequestedPressureIndex), currentDelimiter)
                                    } else null
                                    val iatC = if (intakeTemperatureIndex != -1 && intakeTemperatureIndex < record.size()) {
                                        parseLogDouble(record.get(intakeTemperatureIndex), currentDelimiter)
                                    } else null
                                    val maxReqPressure = if (requestedPressureMaxIndex != -1 && requestedPressureMaxIndex < record.size()) {
                                        parseLogDouble(record.get(requestedPressureMaxIndex), currentDelimiter)
                                    } else null
                                    val gear = if (selectedGearIndex != -1 && selectedGearIndex < record.size()) {
                                        parseLogDouble(record.get(selectedGearIndex), currentDelimiter)
                                    } else null

                                    // Add all at once after successful parsing
                                    // NaN where the file lacks optional enrichment keeps multi-file rows aligned.
                                    map[Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER]!!.add(relativeRequest ?: Double.NaN)
                                    map[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER]!!.add(iatC ?: Double.NaN)
                                    map[Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER]!!.add(maxReqPressure ?: Double.NaN)
                                    map[Me7LogFileContract.Header.SELECTED_GEAR_HEADER]!!.add(gear ?: Double.NaN)
                                    map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.add(time)
                                    map[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.add(rpm)
                                    map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
                                    map[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER]!!.add(wgdc)
                                    map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
                                    map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
                                    map[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER]!!.add(reqPressure)
                                    map[Me7LogFileContract.Header.REQUESTED_LOAD_HEADER]!!.add(reqLoad)
                                    map[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]!!.add(engLoad)
                                    if (actLoad != null) {
                                        map[Me7LogFileContract.Header.ACTUAL_LOAD_HEADER]!!.add(actLoad)
                                    }
                                    if (mafGs != null) {
                                        map[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]!!.add(mafGs)
                                    }
                                    if (injOnTime != null) {
                                        map[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]!!.add(injOnTime)
                                    }
                                    if (mafV != null) {
                                        map[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER]!!.add(mafV)
                                    }
                                    fun optionalOpt(index: Int) = if (index != -1 && index < record.size())
                                        parseLogDouble(record.get(index), currentDelimiter) ?: Double.NaN
                                    else Double.NaN
                                    ilimitCoolant.add(optionalOpt(coolantIndex))
                                    ilimitBattery.add(optionalOpt(batteryVoltageIndex))
                                    ilimitRef.add(optionalOpt(ilimitRefIndex))
                                    ilimitCorr.add(optionalOpt(ilimitCorrIndex))
                                    ilimitLimit.add(optionalOpt(ilimitIndex))
                                    ilimitBaseBoost.add(optionalOpt(baseBoostPressureIndex))
                                }
                            }
                        } catch (_: NumberFormatException) {
                        } catch (_: ArrayIndexOutOfBoundsException) {
                        }
                    }
                    if (logType == LogType.CLOSED_LOOP || logType == LogType.OPEN_LOOP) {
                        if (lambdaControlFlag.isWholeByte && requireLambdaControl) {
                            for ((header, before) in sizesBefore) {
                                val list = map[header] ?: continue
                                while (list.size > before) list.removeAt(list.lastIndex)
                            }
                            val missing = listOf(Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER)
                            onMissingColumns(missing)
                            unusableFiles[file.name] = missing
                        } else {
                            if (lambdaControlFlag.isWholeByte) {
                                val lambdaList = map[Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER]
                                val lambdaStart = sizesBefore[Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER] ?: firstRow
                                if (lambdaList != null) {
                                    for (i in lambdaStart until lambdaList.size) lambdaList[i] = Double.NaN
                                }
                            }
                            if (fuelCutFlag.isWholeByte) {
                                val fuelCutList = map[Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER]
                                val fuelCutStart = sizesBefore[Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER] ?: firstRow
                                if (fuelCutList != null) {
                                    for (i in fuelCutStart until fuelCutList.size) fuelCutList[i] = Double.NaN
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Validate data is square
        var size = -1
        for ((key, value) in map) {
            if (key != Me7LogFileContract.Header.START_TIME_HEADER && size == -1) {
                size = value.size
            }
            if (key != Me7LogFileContract.Header.START_TIME_HEADER && value.size != size) {
                // Wideband, actual load (rl), MAF, and injector on-time are optional
                if (key != Me7LogFileContract.Header.WIDE_BAND_O2_HEADER &&
                    key != Me7LogFileContract.Header.ACTUAL_LOAD_HEADER &&
                    key != Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER &&
                    key != Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER &&
                    key != Me7LogFileContract.Header.MAF_VOLTAGE_HEADER &&
                    key != Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER &&
                    key != Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER &&
                    key != Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER &&
                    key != Me7LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER &&
                    key != Me7LogFileContract.Header.CATALYST_HEATING_HEADER &&
                    key != Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER &&
                    key != Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER &&
                    key != Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER &&
                    key != Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER &&
                    key != Me7LogFileContract.Header.SELECTED_GEAR_HEADER &&
                    !(logType == LogType.CLOSED_LOOP && key == Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER)) {
                    throw RuntimeException("Data is not square! Got: ${value.size} Expected: $size")
                }
            }
        }
    }

    private fun parseFiniteDouble(record: org.apache.commons.csv.CSVRecord, index: Int): Double {
        return parseLogDouble(record.get(index), currentDelimiter)
            ?: throw NumberFormatException("Non-finite or invalid number '${record.get(index)}'")
    }

    private fun parseOptionalFiniteDouble(record: org.apache.commons.csv.CSVRecord, index: Int): Double? {
        if (index < 0 || index >= record.size()) return null
        return parseLogDouble(record.get(index), currentDelimiter)?.takeIf { it.isFinite() }
    }

    private fun isMe7PreambleRow(record: org.apache.commons.csv.CSVRecord): Boolean {
        val timeToken = if (timeColumnIndex in 0 until record.size()) {
            record.get(timeColumnIndex).trim().removeSurrounding("\"").trim()
        } else ""
        if (timeToken.isEmpty()) return false
        return parseOptionalFiniteDouble(record, rpmColumnIndex) == null &&
            parseOptionalFiniteDouble(record, stftColumnIndex) == null &&
            parseOptionalFiniteDouble(record, ltftColumnIndex) == null &&
            parseOptionalFiniteDouble(record, mafVoltageIndex) == null &&
            parseOptionalFiniteDouble(record, throttlePlateAngleIndex) == null &&
            parseOptionalFiniteDouble(record, engineLoadIndex) == null
    }

    private fun resetIndices() {
        timeColumnIndex = -1
        rpmColumnIndex = -1
        stftColumnIndex = -1
        ltftColumnIndex = -1
        mafVoltageIndex = -1
        mafGramsPerSecondIndex = -1
        throttlePlateAngleIndex = -1
        lambdaControlActiveIndex = -1
        requestedLambdaIndex = -1
        fuelInjectorOnTimeIndex = -1
        engineLoadIndex = -1
        wastegateDutyCycleIndex = -1
        barometricPressureIndex = -1
        absoluteBoostPressureActualIndex = -1
        selectedGearIndex = -1
        wideBandO2Index = -1
        requestedPressureIndex = -1
        requestedLoadIndex = -1
        actualLoadIndex = -1
        relativeFuelMassIndex = -1
        additiveAdaptationIndex = -1
        canisterPurgeIndex = -1
        fullLoadEnrichmentIndex = -1
        catalystHeatingIndex = -1
        transientCompensationIndex = -1
        fuelCutIndex = -1
        relativeRequestedPressureIndex = -1
        intakeTemperatureIndex = -1
        requestedPressureMaxIndex = -1
        setpointWordIndex = -1
        setpointByteIndex = -1
        coolantIndex = -1
        batteryVoltageIndex = -1
        ilimitRefIndex = -1
        ilimitCorrIndex = -1
        ilimitIndex = -1
        baseBoostPressureIndex = -1
        ecuDefinitionName = null
    }

    private fun kfvpdksdColumns() = listOf(
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to timeColumnIndex,
        Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpmColumnIndex,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to throttlePlateAngleIndex,
        Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to barometricPressureIndex,
        Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to absoluteBoostPressureActualIndex
    )

    private fun openLoopColumns() = listOf(
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to timeColumnIndex,
        Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpmColumnIndex,
        Me7LogFileContract.Header.STFT_COLUMN_HEADER to stftColumnIndex,
        Me7LogFileContract.Header.LTFT_COLUMN_HEADER to ltftColumnIndex,
        Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to mafVoltageIndex,
        Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to mafGramsPerSecondIndex,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to throttlePlateAngleIndex,
        Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to lambdaControlActiveIndex,
        Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to requestedLambdaIndex,
        Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to fuelInjectorOnTimeIndex,
        Me7LogFileContract.Header.ENGINE_LOAD_HEADER to engineLoadIndex
    )

    private fun closedLoopColumns() = listOf(
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to timeColumnIndex,
        Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpmColumnIndex,
        Me7LogFileContract.Header.STFT_COLUMN_HEADER to stftColumnIndex,
        Me7LogFileContract.Header.LTFT_COLUMN_HEADER to ltftColumnIndex,
        Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to mafVoltageIndex,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to throttlePlateAngleIndex,
        Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to lambdaControlActiveIndex,
        Me7LogFileContract.Header.ENGINE_LOAD_HEADER to engineLoadIndex
    )

    private fun ldrpidColumns() = listOf(
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to timeColumnIndex,
        Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpmColumnIndex,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to throttlePlateAngleIndex,
        Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to wastegateDutyCycleIndex,
        Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to barometricPressureIndex,
        Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to absoluteBoostPressureActualIndex,
        Me7LogFileContract.Header.SELECTED_GEAR_HEADER to selectedGearIndex
    )

    private fun optimizerColumns() = listOf(
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to timeColumnIndex,
        Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpmColumnIndex,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to throttlePlateAngleIndex,
        Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to wastegateDutyCycleIndex,
        Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to barometricPressureIndex,
        Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to absoluteBoostPressureActualIndex,
        Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to requestedPressureIndex,
        Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to requestedLoadIndex,
        Me7LogFileContract.Header.ENGINE_LOAD_HEADER to engineLoadIndex
    )

    private fun plsolColumns() = listOf(
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to timeColumnIndex,
        Me7LogFileContract.Header.ENGINE_LOAD_HEADER to engineLoadIndex,
        Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to absoluteBoostPressureActualIndex,
        Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to barometricPressureIndex,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to throttlePlateAngleIndex
    )

    private fun headersFound(logType: LogType): Boolean = when (logType) {
        LogType.OPEN_LOOP -> openLoopColumns().all { it.second != -1 }
        LogType.CLOSED_LOOP -> closedLoopColumns().all { it.second != -1 }
        LogType.LDRPID -> ldrpidColumns().all { it.second != -1 }
        LogType.KFVPDKSD -> kfvpdksdColumns().all { it.second != -1 }
        LogType.OPTIMIZER -> optimizerColumns().all { it.second != -1 }
        LogType.PLSOL -> plsolColumns().all { it.second != -1 }
    }

    private fun generateMap(logType: LogType): Map<Me7LogFileContract.Header, MutableList<Double>> {
        val map = mutableMapOf<Me7LogFileContract.Header, MutableList<Double>>()
        map[Me7LogFileContract.Header.START_TIME_HEADER] = mutableListOf()

        when (logType) {
            LogType.CLOSED_LOOP, LogType.OPEN_LOOP -> {
                map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.RPM_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.STFT_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.LTFT_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ENGINE_LOAD_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.CATALYST_HEATING_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER] = mutableListOf()

                map[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER] = mutableListOf()

                if (logType == LogType.OPEN_LOOP) {
                    map[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER] = mutableListOf()
                    map[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER] = mutableListOf()
                    map[Me7LogFileContract.Header.WIDE_BAND_O2_HEADER] = mutableListOf()
                }
            }
            LogType.LDRPID -> {
                map[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.RPM_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.SELECTED_GEAR_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER] = mutableListOf()
            }
            LogType.KFVPDKSD -> {
                map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.RPM_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER] = mutableListOf()
            }
            LogType.OPTIMIZER -> {
                map[Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.SELECTED_GEAR_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.RPM_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.REQUESTED_LOAD_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ENGINE_LOAD_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ACTUAL_LOAD_HEADER] = mutableListOf()
                // Optional headers for mechanical limit detection
                map[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER] = mutableListOf()
            }
            LogType.PLSOL -> {
                map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ENGINE_LOAD_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
            }
        }

        return map
    }
}
