package data.parser.me7log

import data.contract.Me7LogFileContract
import org.apache.commons.csv.CSVFormat
import java.io.File
import java.io.FileReader

class Me7LogParser {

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
        /**
         * What a tool says when none of [source]'s logs gave it a row: which columns the files lack, else that no
         * file has a data row that can be read. [lacking] is [filesWithoutColumns] of the parse.
         */
        fun noUsableDataReason(source: String, lacking: Map<String, List<Me7LogFileContract.Header>>): String {
            if (lacking.isEmpty()) {
                return "No usable log data in $source: no file there has a data row that can be read."
            }
            val detail = lacking.entries.take(3).joinToString(" ") { (file, missing) ->
                "$file lacks ${missing.joinToString { it.header }}."
            } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
            return "No usable log data in $source. $detail Column names are set in Setup → Log Headers."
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
    private var setpointWordIndex = -1
    private var setpointByteIndex = -1
    private var ecuDefinitionName: String? = null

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
        val numFiles = files.size
        var count = 0

        for (file in files) {
            parse(file, logType, map)
            callback.onProgress(++count, numFiles)
        }

        return map
    }

    fun parseLogFile(logType: LogType, file: File): Map<Me7LogFileContract.Header, List<Double>> {
        val map = generateMap(logType)
        setpointSourceList.clear()
        parse(file, logType, map)
        return map
    }

    private fun parse(file: File, logType: LogType, map: Map<Me7LogFileContract.Header, MutableList<Double>>) {
        resetIndices()
        try {
            FileReader(file).use { reader ->
                var headersFound = false
                val records = CSVFormat.RFC4180.parse(reader)
                val iterator = records.iterator()

                while (iterator.hasNext()) {
                    val record = iterator.next()
                    if (record.size() > 0) {
                        val string = record.get(0)
                        if (string.contains("Used EcuDefinition file:")) {
                            ecuDefinitionName = string.substringAfter("Used EcuDefinition file:").trim().ifEmpty { null }
                        }
                        if (string.contains("Log started at:")) {
                            val split = string.split(" ")
                            val timestamp = split[5]
                            val timeParts = timestamp.split(":")
                            val minuteSeconds = timeParts[1].toDouble() * 60
                            val secondsSeconds = timeParts[2].toDouble()
                            val startTime = minuteSeconds + secondsSeconds
                            map[Me7LogFileContract.Header.START_TIME_HEADER]!!.add(startTime)
                        }
                    }

                    for (i in 0 until record.size()) {
                        val trimmed = record.get(i).trim()
                        when {
                            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER.header == trimmed -> timeColumnIndex = i
                            Me7LogFileContract.Header.RPM_COLUMN_HEADER.header == trimmed -> rpmColumnIndex = i
                            Me7LogFileContract.Header.STFT_COLUMN_HEADER.header == trimmed -> stftColumnIndex = i
                            Me7LogFileContract.Header.LTFT_COLUMN_HEADER.header == trimmed -> ltftColumnIndex = i
                            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER.header == trimmed -> mafVoltageIndex = i
                            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER.header == trimmed -> mafGramsPerSecondIndex = i
                            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.header == trimmed -> throttlePlateAngleIndex = i
                            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER.header == trimmed -> lambdaControlActiveIndex = i
                            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER.header == trimmed -> requestedLambdaIndex = i
                            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER.header == trimmed -> fuelInjectorOnTimeIndex = i
                            Me7LogFileContract.Header.ENGINE_LOAD_HEADER.header == trimmed -> engineLoadIndex = i
                            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER.header == trimmed -> absoluteBoostPressureActualIndex = i
                            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER.header == trimmed -> barometricPressureIndex = i
                            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER.header == trimmed -> wastegateDutyCycleIndex = i
                            Me7LogFileContract.Header.SELECTED_GEAR_HEADER.header == trimmed -> selectedGearIndex = i
                            Me7LogFileContract.Header.WIDE_BAND_O2_HEADER.header == trimmed -> wideBandO2Index = i
                            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER.header == trimmed -> requestedPressureIndex = i
                            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER.header == trimmed -> requestedLoadIndex = i
                            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER.header == trimmed -> actualLoadIndex = i
                            Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER.header == trimmed -> relativeFuelMassIndex = i
                            Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER.header == trimmed -> additiveAdaptationIndex = i
                            Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER.header == trimmed -> canisterPurgeIndex = i
                            Me7LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER.header == trimmed -> fullLoadEnrichmentIndex = i
                            Me7LogFileContract.Header.CATALYST_HEATING_HEADER.header == trimmed -> catalystHeatingIndex = i
                            Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER.header == trimmed -> transientCompensationIndex = i
                            Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER.header == trimmed -> fuelCutIndex = i
                            Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER.header == trimmed -> relativeRequestedPressureIndex = i
                            Me7LogFileContract.SETPOINT_WORD_LABEL == trimmed -> setpointWordIndex = i
                            Me7LogFileContract.SETPOINT_BYTE_LABEL == trimmed -> setpointByteIndex = i
                        }

                        headersFound = headersFound(logType)
                        if (headersFound) {
                            // plsolr_w is optional: it may sit to the right of the last required column.
                            if (relativeRequestedPressureIndex == -1) {
                                relativeRequestedPressureIndex = (0 until record.size()).firstOrNull {
                                    record.get(it).trim() == Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER.header
                                } ?: -1
                            }
                            // The boost setpoint is optional too, and may also sit to the right.
                            for (i in 0 until record.size()) {
                                when (record.get(i).trim()) {
                                    Me7LogFileContract.SETPOINT_WORD_LABEL -> setpointWordIndex = i
                                    Me7LogFileContract.SETPOINT_BYTE_LABEL -> setpointByteIndex = i
                                }
                            }
                            break
                        }
                    }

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
                        unusableFiles[file.name] = needed.filter { it.second == -1 }.map { it.first }
                    }
                }

                if (headersFound) {
                    while (iterator.hasNext()) {
                        val record = iterator.next()
                        try {
                            when (logType) {
                                LogType.CLOSED_LOOP, LogType.OPEN_LOOP -> {
                                    val time = record.get(timeColumnIndex).toDouble()
                                    val rpm = record.get(rpmColumnIndex).toDouble()
                                    val stft = record.get(stftColumnIndex).toDouble()
                                    val ltft = record.get(ltftColumnIndex).toDouble()
                                    val mafVoltage = record.get(mafVoltageIndex).toDouble()
                                    val throttlePlateAngle = record.get(throttlePlateAngleIndex).toDouble()
                                    val lambdaControlActive = record.get(lambdaControlActiveIndex).toDouble()
                                    val engineLoad = record.get(engineLoadIndex).toDouble()
                                    // Optional channels: if the column exists, a row whose value
                                    // does not parse is skipped whole (the throw lands in the
                                    // catch below) so these stay aligned with the required columns.
                                    val relFuelMass = if (relativeFuelMassIndex != -1) record.get(relativeFuelMassIndex).toDouble() else null
                                    val additiveAdaptation = if (additiveAdaptationIndex != -1) record.get(additiveAdaptationIndex).toDouble() else null
                                    val canisterPurge = if (canisterPurgeIndex != -1) record.get(canisterPurgeIndex).toDouble() else null
                                    val fullLoadEnrichment = if (fullLoadEnrichmentIndex != -1) record.get(fullLoadEnrichmentIndex).toDouble() else null
                                    val catalystHeating = if (catalystHeatingIndex != -1) record.get(catalystHeatingIndex).toDouble() else null
                                    val transientCompensation = if (transientCompensationIndex != -1) record.get(transientCompensationIndex).toDouble() else null
                                    val fuelCut = if (fuelCutIndex != -1) record.get(fuelCutIndex).toDouble() else null
                                    // lamsbg_w is required for open loop (below) and optional for
                                    // closed loop, where it feeds the rk_w fuel-chain inversion.
                                    val closedLoopLambdaTarget = if (logType == LogType.CLOSED_LOOP && requestedLambdaIndex != -1) record.get(requestedLambdaIndex).toDouble() else null

                                    if (logType == LogType.OPEN_LOOP) {
                                        val mafGsec = record.get(mafGramsPerSecondIndex).toDouble()
                                        val requestedLambda = record.get(requestedLambdaIndex).toDouble()
                                        val fuelInjectorOnTime = record.get(fuelInjectorOnTimeIndex).toDouble()

                                        map[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]!!.add(mafGsec)
                                        map[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER]!!.add(requestedLambda)
                                        map[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]!!.add(fuelInjectorOnTime)

                                        if (wideBandO2Index != -1) {
                                            val wideBandO2 = record.get(wideBandO2Index).toDouble()
                                            map[Me7LogFileContract.Header.WIDE_BAND_O2_HEADER]!!.add(wideBandO2)
                                        }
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
                                    fuelCut?.let { map[Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER]!!.add(it) }
                                    closedLoopLambdaTarget?.let { map[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER]!!.add(it) }
                                }
                                LogType.LDRPID -> {
                                    // Parse all values first to ensure atomicity
                                    val time = record.get(timeColumnIndex).toDouble()
                                    val rpm = record.get(rpmColumnIndex).toDouble()
                                    val throttle = record.get(throttlePlateAngleIndex).toDouble()
                                    val baro = record.get(barometricPressureIndex).toDouble()
                                    val wgdc = record.get(wastegateDutyCycleIndex).toDouble()
                                    val absBoost = record.get(absoluteBoostPressureActualIndex).toDouble()
                                    val gear = record.get(selectedGearIndex).toDouble()
                                    // Row-aligned boost setpoint (hPa): NaN where the log has no such column.
                                    val setpointIndex = if (setpointWordIndex != -1) setpointWordIndex else setpointByteIndex
                                    val setpoint = if (setpointIndex != -1 && setpointIndex < record.size())
                                        record.get(setpointIndex).trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: Double.NaN
                                    else Double.NaN

                                    map[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER]!!.add(setpoint)
                                    map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.add(time)
                                    map[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.add(rpm)
                                    map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
                                    map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
                                    map[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER]!!.add(wgdc)
                                    map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
                                    map[Me7LogFileContract.Header.SELECTED_GEAR_HEADER]!!.add(gear)
                                }
                                LogType.KFVPDKSD -> {
                                    // Parse all values first to ensure atomicity
                                    val time = record.get(timeColumnIndex).toDouble()
                                    val rpm = record.get(rpmColumnIndex).toDouble()
                                    val throttle = record.get(throttlePlateAngleIndex).toDouble()
                                    val baro = record.get(barometricPressureIndex).toDouble()
                                    val absBoost = record.get(absoluteBoostPressureActualIndex).toDouble()

                                    map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.add(time)
                                    map[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.add(rpm)
                                    map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
                                    map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
                                    map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
                                }
                                LogType.PLSOL -> {
                                    val time = record.get(timeColumnIndex).toDouble()
                                    val engineLoad = record.get(engineLoadIndex).toDouble()
                                    val absBoost = record.get(absoluteBoostPressureActualIndex).toDouble()
                                    val baro = record.get(barometricPressureIndex).toDouble()
                                    val throttle = record.get(throttlePlateAngleIndex).toDouble()

                                    map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!.add(time)
                                    map[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]!!.add(engineLoad)
                                    map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.add(absBoost)
                                    map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!.add(baro)
                                    map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!.add(throttle)
                                }
                                LogType.OPTIMIZER -> {
                                    // Parse all required values first to ensure atomicity
                                    val time = record.get(timeColumnIndex).toDouble()
                                    val rpm = record.get(rpmColumnIndex).toDouble()
                                    val throttle = record.get(throttlePlateAngleIndex).toDouble()
                                    val wgdc = record.get(wastegateDutyCycleIndex).toDouble()
                                    val baro = record.get(barometricPressureIndex).toDouble()
                                    val absBoost = record.get(absoluteBoostPressureActualIndex).toDouble()
                                    val reqPressure = record.get(requestedPressureIndex).toDouble()
                                    val reqLoad = record.get(requestedLoadIndex).toDouble()
                                    val engLoad = record.get(engineLoadIndex).toDouble()
                                    // rl is optional - parse safely so a failure doesn't skip the row
                                    val actLoad = if (actualLoadIndex != -1) {
                                        try { record.get(actualLoadIndex).toDouble() } catch (_: NumberFormatException) { null }
                                    } else null
                                    // Optional: MAF g/s for mechanical limit detection
                                    val mafGs = if (mafGramsPerSecondIndex != -1) {
                                        try { record.get(mafGramsPerSecondIndex).toDouble() } catch (_: NumberFormatException) { null }
                                    } else null
                                    // Optional: Fuel injector on-time for mechanical limit detection
                                    val injOnTime = if (fuelInjectorOnTimeIndex != -1) {
                                        try { record.get(fuelInjectorOnTimeIndex).toDouble() } catch (_: NumberFormatException) { null }
                                    } else null
                                    // Optional: MAF voltage for sensor saturation detection
                                    val mafV = if (mafVoltageIndex != -1) {
                                        try { record.get(mafVoltageIndex).toDouble() } catch (_: NumberFormatException) { null }
                                    } else null

                                    val relativeRequest = if (relativeRequestedPressureIndex != -1) {
                                        record.get(relativeRequestedPressureIndex).toDoubleOrNull()
                                    } else null

                                    // Add all at once after successful parsing
                                    // NaN where the file has no plsolr_w keeps the rows of a directory aligned.
                                    map[Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER]!!.add(relativeRequest ?: Double.NaN)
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
                                }
                            }
                        } catch (_: NumberFormatException) {
                        } catch (_: ArrayIndexOutOfBoundsException) {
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
                    !(logType == LogType.CLOSED_LOOP && key == Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER)) {
                    throw RuntimeException("Data is not square! Got: ${value.size} Expected: $size")
                }
            }
        }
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
        setpointWordIndex = -1
        setpointByteIndex = -1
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
            }
            LogType.KFVPDKSD -> {
                map[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.RPM_COLUMN_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] = mutableListOf()
                map[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] = mutableListOf()
            }
            LogType.OPTIMIZER -> {
                map[Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER] = mutableListOf()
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
