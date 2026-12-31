package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.parser.xdf.TableDefinition
import domain.math.Index
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteGateway

/**
 * The one proposal for KFLDRL and KFLDIMX, chosen by the boost strategy the file runs. Boost Control shows it, and
 * anything else that suggests these two maps is meant to come here.
 *
 * All maps are RPM on the y axis (KFLDRL x: controller duty, KFLDIMX x: relative boost request); a caller whose file
 * stores them turned round transposes before and after.
 *
 * | Strategy | Options | KFLDRL | KFLDIMX |
 * |---|---|---|---|
 * | feed-forward (KFLDIMX the same at every rpm) | read neither | duty of the pulls on target, stepped off target | the file's |
 * | Bosch PID | neither | linearization of the measured boost over duty | the linear boost lines, on the logs' load axis |
 * | Bosch PID | KFLDIMX from steady duty | the file's | steady duty on target |
 * | Bosch PID | inverted through KFLDRL | the file's | steady duty on target, taken back through the file's KFLDRL |
 *
 * The linearization has nothing to write when no rpm row can be linearized; the two steady-duty proposals have nothing
 * without duty, or without enough rows on their boost request.
 *
 * When the definition holds the ECU's integrator-limit offset maps (`KFLDIOPU`, `LDIATA`, `KFLDIWL`, `KFLDIBS`) or
 * the logs carry `ldimxr_w` / `ldimxrk_w`, those additive controller-domain terms are subtracted from duty before
 * solving `KFLDIMX` so the map stores the base limit alone.
 */
object BoostControlProposal {

    fun heldRun(kfldrl: Map3d, duty: Double): Map3d =
        Map3d(kfldrl.xAxis, kfldrl.yAxis, Array(kfldrl.zAxis.size) { row -> Array(kfldrl.zAxis[row].size) { duty } })

    data class Options(
        val mode: BoostControlMode = BoostControlMode.AUTO,
        /**
         * Take the file's KFLDRL as the linearization and solve only KFLDIMX upstream of it (Bosch PID only). It
         * already starts from the steady duty, so [kfldimxFromSteadyDuty] changes nothing beside it.
         */
        val invertThroughKfldrl: Boolean = false,
        val correctTo20C: Boolean = true,
        val wastegateSpringPsi: Double? = null,
        val filterTransients: Boolean = false,
        val allowExpandPastNative: Boolean = false,
        val maxEncodableX: Double? = null,
        val toleranceMbar: Double = 30.0,
        val overheadPercent: Double = 8.0,
        val minThrottleAngle: Double = 80.0,
        /** Take KFLDIMX from the steady duty on target and leave KFLDRL as the file has it (Bosch PID only). */
        val kfldimxFromSteadyDuty: Boolean = false
    )

    data class Proposal(
        val strategy: BoostControlMode,
        /** The measured tables (psi over ambient) and what the linearization makes of them. */
        val measured: LdrpidCalculator.LdrpidResult,
        val kfldrl: Map3d,
        val kfldimx: Map3d,
        /** False where the file's map is kept as it is. */
        val proposesKfldrl: Boolean,
        val proposesKfldimx: Boolean,
        val kfldrlNote: String?,
        val kfldimxNote: String?,
        val kfldrlSampleCounts: Array<IntArray>,
        val kfldimxSampleCounts: Array<IntArray>,
        val rowsWithoutTans: Int,
        val correctedTo20C: Boolean,
        /** Feed-forward is refused whole: the logs need a duty that cannot be stored. [kfldrlNote] says where. */
        val kfldrlRefused: Boolean = false,
        val sweepCurve: FixedDutyMeasurements.Curve? = null,
        /** ECU pressure units per physical hPa. Measured curves retain the ECU units used for fitting. */
        val pressureUnit: Double = 1.0,
        /** WOT rows where `KFLDIOPU + KFLDIWL` was skipped because coolant was missing or cold. */
        val rowsWithoutWarmCoolant: Int = 0,
        /** WOT rows where `KFLDIBS` was skipped because battery voltage was missing. */
        val rowsWithoutBatteryVoltage: Int = 0,
        /** Non-blocking warnings about missing I-limit maps or non-zero `CWLDIMX`. */
        val ilimitWarnings: List<String> = emptyList(),
        /** Per-RPM controller-domain I-limit offset subtracted from linearized `KFLDIMX` (reused by [repropose]). */
        val linearizedIlimitOffsetByRpm: List<Double> = emptyList(),
        /** Maximum relative boost requested by the open file (reused by [repropose]). */
        val maxFileRequestMbar: Double? = null,
        /** Per-RPM `(base boost - ambient)` shift applied to linearized `KFLDIMX` when `CWLDIMX > 0` (reused by [repropose]). */
        val baseBoostOverAmbientByRpm: List<Double>? = null,
        /** One stored duty count of `KFLDIMX`'s Z axis (%) (reused by [repropose]). */
        val storedDutyStep: Double = LdrpidCalculator.DEFAULT_KFLDIMX_DUTY_STEP,
    ) {
        fun kfldrlToWrite(typed: Map3d?, original: Map3d, binHoldsRun: Boolean): Map3d? =
            typed ?: kfldrl.takeIf { proposesKfldrl } ?: original.takeIf { binHoldsRun }

        /** Neither map has anything the logs support. */
        val nothingToWrite: Boolean get() = !proposesKfldrl && !proposesKfldimx
    }

    /** What one proposal reads. Both maps are RPM on the y axis, scaled as the file scales them. */
    data class Inputs(
        /** The rows of the Boost Control log parse (`parseLdrpidLogs`), on KFLDIMX's own pressure scale. */
        val values: Map<Header, List<Double>>,
        val kfldrl: Map3d,
        val kfldimx: Map3d,
        val options: Options = Options(),
        val storedLoad: (Double) -> Double = { it },
        /** What the file calls one hPa of the rows' pressures: see [pressureUnitOf]. */
        val pressureUnit: Double = pressureUnitOf(values),
        val sweepLogs: List<FixedDutyMeasurements.LogGroup> = emptyList(),
        val ilimitMaps: IlimitMaps = IlimitMaps.EMPTY,
        val ilimitChannels: IlimitChannels = IlimitChannels.EMPTY,
        /** Per-row `KFLDIMX` from the revision that ran that log (RPM on Y), or null when unavailable. Never the draft. */
        val runFileKfldimxByRow: List<Map3d?> = emptyList(),
        /** Maximum relative boost requested by the open calibration (in KFLDIMX pressure units), or null when unknown. */
        val maxFileRequestMbar: Double? = null,
        /** One stored duty count of `KFLDIMX`'s Z axis (%). */
        val storedDutyStep: Double = LdrpidCalculator.DEFAULT_KFLDIMX_DUTY_STEP,
    )

    /**
     * What a car calls one hPa in [values]: a half where it counts its pressures in halves for a 5120 hPa sensor,
     * which its ambient pressure shows. The tolerances and the feed-forward step are hPa of real pressure.
     */
    fun pressureUnitOf(values: Map<Header, List<Double>>): Double =
        if (Hack5120Mode.detectHintFromBaro(values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()) != null) 0.5 else 1.0

    /** How the definition scales KFLDIMX's load axis, which decides how a 5120 car's logs are read. */
    fun loadAxisSlope(kfldimx: Pair<TableDefinition, Map3d>): Double? = Hack5120Mode.linearSlope(
        if (EcuCalibrationSnapshot.isRpmOnXAxis(kfldimx.second)) kfldimx.first.yAxis else kfldimx.first.xAxis
    )

    /** [Inputs] from the two maps as the file has them: turned to RPM on the y axis, with what the file can store. */
    fun inputs(
        values: Map<Header, List<Double>>,
        kfldrl: Map3d,
        kfldimx: Pair<TableDefinition, Map3d>,
        gateway: BinWriteGateway,
        options: Options = Options(),
        ilimitMaps: IlimitMaps = IlimitMaps.EMPTY,
        ilimitChannels: IlimitChannels = IlimitChannels.EMPTY,
        runFileKfldimxByRow: List<Map3d?> = emptyList(),
        maxFileRequestMbar: Double? = null,
    ): Inputs {
        val imxRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfldimx.second)
        val loadAxis = if (imxRpmOnX) kfldimx.first.yAxis else kfldimx.first.xAxis
        val zAxis = kfldimx.first.zAxis
        val storedDutyStep = if (zAxis.address != 0 && zAxis.sizeBits > 0) {
            runCatching { kotlin.math.abs(gateway.decodeRaw(zAxis, 1L) - gateway.decodeRaw(zAxis, 0L)) }
                .getOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?: LdrpidCalculator.DEFAULT_KFLDIMX_DUTY_STEP
        } else {
            LdrpidCalculator.DEFAULT_KFLDIMX_DUTY_STEP
        }
        return Inputs(
            values = values,
            kfldrl = if (EcuCalibrationSnapshot.isRpmOnXAxis(kfldrl)) Map3d.transpose(kfldrl) else kfldrl,
            kfldimx = if (imxRpmOnX) Map3d.transpose(kfldimx.second) else kfldimx.second,
            options = options.copy(maxEncodableX = loadAxis?.let { gateway.encodableRange(it)?.endInclusive }),
            storedLoad = { value ->
                if (loadAxis != null && loadAxis.address != 0 && loadAxis.sizeBits > 0) {
                    runCatching { gateway.storedValue(loadAxis, value) }.getOrNull()?.takeIf { it.isFinite() } ?: value
                } else value
            },
            ilimitMaps = ilimitMaps,
            ilimitChannels = ilimitChannels,
            runFileKfldimxByRow = runFileKfldimxByRow,
            maxFileRequestMbar = maxFileRequestMbar,
            storedDutyStep = storedDutyStep,
        )
    }

    fun propose(inputs: Inputs): Proposal =
        propose(
            values = inputs.values,
            kfldrl = inputs.kfldrl,
            kfldimx = inputs.kfldimx,
            options = inputs.options,
            storedLoad = inputs.storedLoad,
            pressureUnit = inputs.pressureUnit,
            sweepLogs = inputs.sweepLogs,
            ilimitMaps = inputs.ilimitMaps,
            ilimitChannels = inputs.ilimitChannels,
            runFileKfldimxByRow = inputs.runFileKfldimxByRow,
            maxFileRequestMbar = inputs.maxFileRequestMbar,
            storedDutyStep = inputs.storedDutyStep,
        )

    fun propose(
        values: Map<Header, List<Double>>,
        kfldrl: Map3d,
        kfldimx: Map3d,
        options: Options = Options(),
        storedLoad: (Double) -> Double = { it },
        pressureUnit: Double = pressureUnitOf(values),
        sweepLogs: List<FixedDutyMeasurements.LogGroup> = emptyList(),
        ilimitMaps: IlimitMaps = IlimitMaps.EMPTY,
        ilimitChannels: IlimitChannels = IlimitChannels.EMPTY,
        runFileKfldimxByRow: List<Map3d?> = emptyList(),
        maxFileRequestMbar: Double? = null,
        storedDutyStep: Double = LdrpidCalculator.DEFAULT_KFLDIMX_DUTY_STEP,
    ): Proposal {
        val pooled = pooledValues(values, options)
        val sweep = sweepLogs.takeIf { it.isNotEmpty() }?.let {
            FixedDutyMeasurements.prepare(
                it,
                LdrpidCalculator.deriveRpmAxis(pooled.values, kfldrl.yAxis, minThrottleAngle = options.minThrottleAngle),
                LdrpidCalculator.deriveDutyAxis(kfldrl.xAxis),
                options.correctTo20C && pooled.correctedTo20C,
                options.minThrottleAngle,
                options.filterTransients
            )
        }
        val rpmAxis = sweep?.curve?.rpm
            ?: LdrpidCalculator.deriveRpmAxis(pooled.values, kfldrl.yAxis, minThrottleAngle = options.minThrottleAngle)
        val baseBoostShift = if (ilimitMaps.cwldimxAboveZero) {
            baseBoostOverAmbient(
                values = values,
                rpmAxis = rpmAxis,
                minThrottleAngle = options.minThrottleAngle,
                ilimitChannels = ilimitChannels,
            )
        } else {
            BaseBoostShift.NONE
        }
        val effectiveMaxRequestMbar = if (baseBoostShift.minShift != null) {
            maxFileRequestMbar?.let { (it - baseBoostShift.minShift).coerceAtLeast(0.0) }
        } else {
            maxFileRequestMbar
        }
        val strategy = OptimizerCalculator.resolveBoostControlMode(options.mode, kfldimx, kfldrl)
        val linearizedSummary = if (strategy != BoostControlMode.FEED_FORWARD_PRECONTROL &&
            !options.invertThroughKfldrl && !options.kfldimxFromSteadyDuty
        ) {
            linearizedIlimitSummary(
                values = values,
                rpmAxis = rpmAxis,
                pressureUnit = pressureUnit,
                minThrottleAngle = options.minThrottleAngle,
                use20CForLdiata = options.correctTo20C && pooled.correctedTo20C,
                ilimitMaps = ilimitMaps,
                ilimitChannels = ilimitChannels,
                runFileKfldimxByRow = runFileKfldimxByRow,
            )
        } else null
        val directSamples = sweep?.directSamples
        val measured = LdrpidCalculator.calculateWithCounts(
            values = directSamples ?: pooled.values,
            kfldrlMap = kfldrl,
            kfldimxMap = kfldimx,
            storedLoad = storedLoad,
            wastegateSpringPsi = options.wastegateSpringPsi?.times(pressureUnit),
            filterTransients = directSamples == null && options.filterTransients,
            allowExpandPastNative = options.allowExpandPastNative,
            maxEncodableX = options.maxEncodableX,
            sweepCurve = sweep?.curve?.takeIf { directSamples != null },
            maxRequestMbar = effectiveMaxRequestMbar,
            baseBoostOverAmbientByRpm = baseBoostShift.byRpm,
            ilimitOffsetByRpm = linearizedSummary?.offsetByRpm.orEmpty(),
            dutyStep = storedDutyStep,
            minThrottleAngle = options.minThrottleAngle,
        ).let {
            // Tracking figures are about what the car did, so they read the log as it was recorded.
            it.copy(
                logDiagnostics = LdrpidCalculator.analyzeLogDiagnostics(
                    values, it.nonLinearOutput.yAxis, it.nonLinearSampleCounts, pressureUnit, options.minThrottleAngle
                )
            )
        }
        return choose(
            values = values,
            pooled = pooled,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            measured = measured,
            options = options,
            pressureUnit = pressureUnit,
            ilimitMaps = ilimitMaps,
            ilimitChannels = ilimitChannels,
            runFileKfldimxByRow = runFileKfldimxByRow,
            hasBaseBoost = baseBoostShift.hasBaseBoost,
            linearizedSummary = linearizedSummary,
        ).copy(
            sweepCurve = sweep?.curve,
            pressureUnit = pressureUnit,
            maxFileRequestMbar = effectiveMaxRequestMbar,
            baseBoostOverAmbientByRpm = baseBoostShift.byRpm,
            storedDutyStep = storedDutyStep,
        )
    }

    /**
     * The proposal after the measured boost was edited from what [previous] shows to [edited]. Only the Bosch
     * linearization reads that table, so the feed-forward and inverted proposals stay as they were.
     */
    fun repropose(
        previous: Proposal,
        edited: Map3d,
        kfldrl: Map3d,
        kfldimx: Map3d,
        options: Options = Options(),
        storedLoad: (Double) -> Double = { it }
    ): Proposal {
        val measured = LdrpidCalculator.recompute(
            previous = previous.measured.nonLinearOutput,
            edited = edited,
            counts = previous.measured.nonLinearSampleCounts,
            kfldrlMap = kfldrl,
            kfldimxMap = kfldimx,
            storedLoad = storedLoad,
            wastegateSpringPsi = options.wastegateSpringPsi?.times(previous.pressureUnit),
            allowExpandPastNative = options.allowExpandPastNative,
            maxEncodableX = options.maxEncodableX,
            maxRequestMbar = previous.maxFileRequestMbar,
            baseBoostOverAmbientByRpm = previous.baseBoostOverAmbientByRpm,
            ilimitOffsetByRpm = previous.linearizedIlimitOffsetByRpm,
            dutyStep = previous.storedDutyStep,
        ).copy(
            logDiagnostics = previous.measured.logDiagnostics,
            nonLinearAmbient = previous.measured.nonLinearAmbient
        )
        if (previous.strategy == BoostControlMode.FEED_FORWARD_PRECONTROL ||
            options.invertThroughKfldrl || options.kfldimxFromSteadyDuty
        ) {
            return previous.copy(measured = measured)
        }
        return linearized(
            measured = measured,
            rowsWithoutTans = previous.rowsWithoutTans,
            correctedTo20C = previous.correctedTo20C,
            ilimitOffsetByRpm = previous.linearizedIlimitOffsetByRpm,
            rowsWithoutWarmCoolant = previous.rowsWithoutWarmCoolant,
            rowsWithoutBatteryVoltage = previous.rowsWithoutBatteryVoltage,
            ilimitWarnings = previous.ilimitWarnings,
        ).copy(
            sweepCurve = previous.sweepCurve,
            pressureUnit = previous.pressureUnit,
            maxFileRequestMbar = previous.maxFileRequestMbar,
            baseBoostOverAmbientByRpm = previous.baseBoostOverAmbientByRpm,
            storedDutyStep = previous.storedDutyStep,
        )
    }

    private fun pooledValues(values: Map<Header, List<Double>>, options: Options): LdrpidTansCorrection.Result =
        if (options.correctTo20C) LdrpidTansCorrection.apply(values, options.minThrottleAngle)
        else LdrpidTansCorrection.Result(values, 0, false)

    private fun choose(
        values: Map<Header, List<Double>>,
        pooled: LdrpidTansCorrection.Result,
        kfldrl: Map3d,
        kfldimx: Map3d,
        measured: LdrpidCalculator.LdrpidResult,
        options: Options,
        pressureUnit: Double,
        ilimitMaps: IlimitMaps,
        ilimitChannels: IlimitChannels,
        runFileKfldimxByRow: List<Map3d?>,
        hasBaseBoost: Boolean,
        linearizedSummary: LinearizedIlimitSummary? = null,
    ): Proposal {
        val (_, rowsWithoutTans, correctedTo20C) = pooled
        val strategy = OptimizerCalculator.resolveBoostControlMode(options.mode, kfldimx, kfldrl)
        fun kept(map: Map3d) = Array(map.yAxis.size) { IntArray(map.xAxis.size) }
        if (strategy == BoostControlMode.FEED_FORWARD_PRECONTROL) {
            val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(
                wotEntries(pooled.values, options.minThrottleAngle).entries, kfldrl, kfldimx, options.toleranceMbar * pressureUnit, pressureUnit
            )
            val supported = delta.refusal == null && delta.sampleCounts.any { row -> row.any { it > 0 } }
            return Proposal(
                strategy, measured,
                kfldrl = if (supported) delta.suggested else kfldrl,
                kfldimx = kfldimx,
                proposesKfldrl = supported,
                proposesKfldimx = false,
                kfldrlNote = delta.refusal ?: delta.note,
                kfldimxNote = OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE,
                kfldrlSampleCounts = delta.sampleCounts,
                kfldimxSampleCounts = kept(kfldimx),
                rowsWithoutTans = rowsWithoutTans,
                correctedTo20C = correctedTo20C,
                kfldrlRefused = delta.refusal != null
            )
        }
        val warnings = ilimitMaps.warnings(hasBaseBoost = hasBaseBoost)
        if (!options.invertThroughKfldrl && !options.kfldimxFromSteadyDuty) {
            val summary = linearizedSummary ?: linearizedIlimitSummary(
                values = values,
                rpmAxis = measured.kfldimx.yAxis,
                pressureUnit = pressureUnit,
                minThrottleAngle = options.minThrottleAngle,
                use20CForLdiata = options.correctTo20C && correctedTo20C,
                ilimitMaps = ilimitMaps,
                ilimitChannels = ilimitChannels,
                runFileKfldimxByRow = runFileKfldimxByRow,
            )
            return linearized(
                measured = measured,
                rowsWithoutTans = rowsWithoutTans,
                correctedTo20C = correctedTo20C,
                ilimitOffsetByRpm = summary.offsetByRpm,
                rowsWithoutWarmCoolant = summary.rowsWithoutWarmCoolant,
                rowsWithoutBatteryVoltage = summary.rowsWithoutBatteryVoltage,
                ilimitWarnings = warnings,
            )
        }
        val inverted = options.invertThroughKfldrl
        // Steady-duty KFLDIMX compares actual vs requested pressure as the ECU controller saw them (#525):
        // LdrpidTansCorrection shifts only actual boost to 20 °C, which would push on-target cold/hot pulls
        // outside the tracking tolerance and drop them. Measured Boost above still uses pooled.values at 20 °C.
        // The ECU's additive I-limit terms come out of the duty first.
        val wot = wotEntries(
            values = values,
            minThrottleAngle = options.minThrottleAngle,
            pressureUnit = pressureUnit,
            ilimitMaps = ilimitMaps,
            ilimitChannels = ilimitChannels,
            runFileKfldimxByRow = runFileKfldimxByRow,
        )
        val entries = wot.entries
        // Check zero-duty on the logged duty before subtracting I-limit terms so a low-duty log
        // whose adjusted duty reaches 0 % is not misclassified as a 0 % wastegate log.
        val zeroDuty = OptimizerCalculator.isZeroWgdcCondition(entries)
        val adjustedEntries = if (inverted) entries else entries.map { entry ->
            if (entry.ilimitOffsetPct == 0.0) entry
            else entry.copy(
                wgdc = subtractControllerTermsThroughKfldrl(kfldrl, entry.rpm, entry.wgdc, entry.ilimitOffsetPct),
                ilimitOffsetPct = 0.0,
            )
        }
        val delta = if (zeroDuty || adjustedEntries.isEmpty()) null else OptimizerCalculator.suggestKfldimxDelta(
            adjustedEntries, null, kfldimx, options.overheadPercent,
            trackingToleranceMbar = options.toleranceMbar * pressureUnit,
            currentKfldrl = kfldrl.takeIf { inverted }, invertThroughKfldrl = inverted,
            pressureUnit = pressureUnit,
        )
        val supported = delta?.sampleCounts?.any { row -> row.any { it > 0 } } == true
        return Proposal(
            strategy, measured,
            kfldrl = kfldrl,
            kfldimx = if (supported) delta!!.suggested else kfldimx,
            proposesKfldrl = false,
            proposesKfldimx = supported,
            kfldrlNote = OptimizerCalculator.KFLDRL_DUTY_AXIS_REFUSAL,
            kfldimxNote = OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE.takeIf { zeroDuty },
            kfldrlSampleCounts = kept(kfldrl),
            kfldimxSampleCounts = if (supported) delta!!.sampleCounts else kept(kfldimx),
            rowsWithoutTans = rowsWithoutTans,
            correctedTo20C = correctedTo20C,
            rowsWithoutWarmCoolant = wot.rowsWithoutWarmCoolant,
            rowsWithoutBatteryVoltage = wot.rowsWithoutBatteryVoltage,
            ilimitWarnings = warnings,
        )
    }

    private fun linearized(
        measured: LdrpidCalculator.LdrpidResult,
        rowsWithoutTans: Int,
        correctedTo20C: Boolean,
        ilimitOffsetByRpm: List<Double> = emptyList(),
        rowsWithoutWarmCoolant: Int = 0,
        rowsWithoutBatteryVoltage: Int = 0,
        ilimitWarnings: List<String> = emptyList(),
    ): Proposal {
        val supported = measured.rowOutcomes.any { !it.isKept }
        return Proposal(
            BoostControlMode.BOSCH_LINEARIZED_PID, measured,
            kfldrl = measured.kfldrl,
            kfldimx = measured.kfldimx,
            proposesKfldrl = supported,
            proposesKfldimx = supported,
            kfldrlNote = null,
            kfldimxNote = null,
            kfldrlSampleCounts = measured.kfldrlSampleCounts,
            kfldimxSampleCounts = measured.kfldimxSampleCounts,
            rowsWithoutTans = rowsWithoutTans,
            correctedTo20C = correctedTo20C,
            rowsWithoutWarmCoolant = rowsWithoutWarmCoolant,
            rowsWithoutBatteryVoltage = rowsWithoutBatteryVoltage,
            ilimitWarnings = ilimitWarnings,
            linearizedIlimitOffsetByRpm = ilimitOffsetByRpm,
        )
    }

    private class LinearizedIlimitSummary(
        val offsetByRpm: List<Double>,
        val rowsWithoutWarmCoolant: Int,
        val rowsWithoutBatteryVoltage: Int,
    )

    private fun linearizedIlimitSummary(
        values: Map<Header, List<Double>>,
        rpmAxis: Array<Double>,
        pressureUnit: Double,
        minThrottleAngle: Double,
        use20CForLdiata: Boolean,
        ilimitMaps: IlimitMaps,
        ilimitChannels: IlimitChannels,
        runFileKfldimxByRow: List<Map3d?>,
    ): LinearizedIlimitSummary {
        if (rpmAxis.isEmpty() || (ilimitMaps == IlimitMaps.EMPTY && ilimitChannels.isEmpty())) {
            return LinearizedIlimitSummary(emptyList(), 0, 0)
        }
        val rpm = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val actual = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val ambient = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val rows = listOf(rpm, throttle, actual, ambient).minOf { it.size }
        val sums = DoubleArray(rpmAxis.size)
        val counts = IntArray(rpmAxis.size)
        var missingWarmCoolant = 0
        var missingBatteryVoltage = 0

        for (row in 0 until rows) {
            val r = rpm[row]
            val t = throttle[row]
            val a = actual[row]
            val b = ambient[row]
            if (!r.isFinite() || !t.isFinite() || !a.isFinite() || !b.isFinite()) continue
            if (t < minThrottleAngle || a <= b) continue
            val terms = computeRowTerms(
                values = values,
                row = row,
                pressureUnit = pressureUnit,
                ilimitMaps = ilimitMaps,
                ilimitChannels = ilimitChannels,
                runFileKfldimx = runFileKfldimxByRow.getOrNull(row),
                use20CForLdiata = use20CForLdiata,
            )
            if (terms.missingWarmCoolant) missingWarmCoolant++
            if (terms.missingBatteryVoltage) missingBatteryVoltage++
            val idx = Index.getInsertIndex(rpmAxis.toList(), r)
            sums[idx] += terms.total
            counts[idx]++
        }

        val measured = counts.indices.filter { counts[it] > 0 }
        if (measured.isEmpty()) {
            return LinearizedIlimitSummary(emptyList(), missingWarmCoolant, missingBatteryVoltage)
        }
        val means = DoubleArray(rpmAxis.size) { i -> if (counts[i] > 0) sums[i] / counts[i] else Double.NaN }
        val offsets = List(rpmAxis.size) { i ->
            if (counts[i] > 0) {
                means[i]
            } else {
                val lo = measured.lastOrNull { it < i }
                val hi = measured.firstOrNull { it > i }
                when {
                    lo != null && hi != null -> {
                        val span = rpmAxis[hi] - rpmAxis[lo]
                        val frac = if (span == 0.0) 0.0 else (rpmAxis[i] - rpmAxis[lo]) / span
                        means[lo] + frac * (means[hi] - means[lo])
                    }
                    lo != null -> means[lo]
                    hi != null -> means[hi]
                    else -> 0.0
                }
            }
        }
        return LinearizedIlimitSummary(offsets, missingWarmCoolant, missingBatteryVoltage)
    }

    private class BaseBoostShift(
        val byRpm: List<Double>?,
        val minShift: Double?,
        val hasBaseBoost: Boolean,
    ) {
        companion object {
            val NONE = BaseBoostShift(byRpm = null, minShift = null, hasBaseBoost = false)
        }
    }

    private fun baseBoostOverAmbient(
        values: Map<Header, List<Double>>,
        rpmAxis: Array<Double>,
        minThrottleAngle: Double,
        ilimitChannels: IlimitChannels,
    ): BaseBoostShift {
        if (rpmAxis.isEmpty()) return BaseBoostShift.NONE
        val rpm = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val ambient = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val requested = values[Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val relative = values[Header.RELATIVE_REQUESTED_PRESSURE_HEADER].orEmpty()
        val rows = listOf(rpm, throttle, ambient).minOf { it.size }
        val sums = DoubleArray(rpmAxis.size)
        val counts = IntArray(rpmAxis.size)
        var totalCount = 0

        for (row in 0 until rows) {
            val r = rpm[row]
            val t = throttle[row]
            val b = ambient[row]
            if (!r.isFinite() || !t.isFinite() || !b.isFinite() || t < minThrottleAngle) continue
            val baseBoost = IlimitTerms.rowBaseBoost(
                loggedBaseBoost = ilimitChannels.baseBoostPressure.getOrNull(row) ?: Double.NaN,
                requestedPressure = requested.getOrNull(row) ?: Double.NaN,
                relativeRequestedPressure = relative.getOrNull(row) ?: Double.NaN,
            )
            if (!baseBoost.isFinite()) continue
            val shift = baseBoost - b
            val idx = Index.getInsertIndex(rpmAxis.toList(), r)
            sums[idx] += shift
            counts[idx]++
            totalCount++
        }

        if (totalCount == 0) return BaseBoostShift.NONE
        val measured = counts.indices.filter { counts[it] > 0 }
        val means = DoubleArray(rpmAxis.size) { i -> if (counts[i] > 0) sums[i] / counts[i] else Double.NaN }
        val byRpm = List(rpmAxis.size) { i ->
            if (counts[i] > 0) {
                means[i]
            } else {
                val lo = measured.lastOrNull { it < i }
                val hi = measured.firstOrNull { it > i }
                when {
                    lo != null && hi != null -> {
                        val span = rpmAxis[hi] - rpmAxis[lo]
                        val frac = if (span == 0.0) 0.0 else (rpmAxis[i] - rpmAxis[lo]) / span
                        means[lo] + frac * (means[hi] - means[lo])
                    }
                    lo != null -> means[lo]
                    hi != null -> means[hi]
                    else -> 0.0
                }
            }
        }
        return BaseBoostShift(byRpm = byRpm, minShift = byRpm.minOrNull(), hasBaseBoost = true)
    }

    private fun computeRowTerms(
        values: Map<Header, List<Double>>,
        row: Int,
        pressureUnit: Double,
        ilimitMaps: IlimitMaps,
        ilimitChannels: IlimitChannels,
        runFileKfldimx: Map3d?,
        use20CForLdiata: Boolean,
    ): IlimitTerms.RowTerms {
        if (ilimitMaps == IlimitMaps.EMPTY && ilimitChannels.isEmpty()) {
            return IlimitTerms.RowTerms(staticTerms = 0.0, adaptation = 0.0)
        }
        val rpm = values[Header.RPM_COLUMN_HEADER]?.getOrNull(row) ?: Double.NaN
        val baroRaw = values[Header.BAROMETRIC_PRESSURE_HEADER]?.getOrNull(row) ?: Double.NaN
        val baroPhysicalHpa = if (baroRaw.isFinite() && pressureUnit > 0.0) baroRaw / pressureUnit else Double.NaN
        val relReq = IlimitTerms.kfldimxInputRequest(
            cwldimxAboveZero = ilimitMaps.cwldimxAboveZero,
            loggedRelativeRequest = values[Header.RELATIVE_REQUESTED_PRESSURE_HEADER]?.getOrNull(row) ?: Double.NaN,
            requestedPressure = values[Header.REQUESTED_PRESSURE_HEADER]?.getOrNull(row) ?: Double.NaN,
            ambientPressure = baroRaw,
            loggedBaseBoost = ilimitChannels.baseBoostPressure.getOrNull(row) ?: Double.NaN,
        )
        val rawTans = values[Header.INTAKE_TEMPERATURE_HEADER]?.getOrNull(row) ?: Double.NaN
        val tansForLookup = if (use20CForLdiata) 20.0 else rawTans
        val input = IlimitTerms.RowInput(
            rpm = rpm,
            relReqInMapUnits = relReq,
            baroPhysicalHpa = baroPhysicalHpa,
            tansC = tansForLookup,
            coolantC = ilimitChannels.coolantC.getOrNull(row) ?: Double.NaN,
            batteryVoltage = ilimitChannels.batteryVoltage.getOrNull(row) ?: Double.NaN,
            loggedIlimitRef = ilimitChannels.iLimitRef.getOrNull(row) ?: Double.NaN,
            loggedIlimitCorr = ilimitChannels.iLimitCorr.getOrNull(row) ?: Double.NaN,
            loggedIlimit = ilimitChannels.iLimit.getOrNull(row) ?: Double.NaN,
        )
        val raw = IlimitTerms.rowTerms(input, ilimitMaps, runFileKfldimx)
        if (raw.usedLoggedRef && use20CForLdiata && ilimitMaps.ldiata != null && rawTans.isFinite()) {
            // LdrpidTansCorrection already normalized boost to 20 °C; strip only the raw-vs-20 °C IAT delta
            // from ldimxr_w so cold or hot intake air is not corrected twice.
            val iatDelta = ilimitMaps.lookupLdiata(rawTans) - ilimitMaps.lookupLdiata(20.0)
            val adjustedStatic = raw.staticTerms - iatDelta
            return raw.copy(staticTerms = adjustedStatic, total = adjustedStatic + raw.adaptation)
        }
        return raw
    }

    private class WotExtraction(
        val entries: List<OptimizerCalculator.WotLogEntry>,
        val rowsWithoutWarmCoolant: Int,
        val rowsWithoutBatteryVoltage: Int,
    )

    /**
     * The full-throttle rows the steady-duty suggestions read. Boost Control's logs have no load channels, so these
     * carry none; the two suggestions used here do not read load.
     */
    private fun wotEntries(
        values: Map<Header, List<Double>>,
        minThrottleAngle: Double,
        pressureUnit: Double = 1.0,
        ilimitMaps: IlimitMaps = IlimitMaps.EMPTY,
        ilimitChannels: IlimitChannels = IlimitChannels.EMPTY,
        runFileKfldimxByRow: List<Map3d?> = emptyList(),
    ): WotExtraction {
        val rpm = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val actual = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val requested = values[Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val ambient = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val duty = values[Header.WASTEGATE_DUTY_CYCLE_HEADER].orEmpty()
        val relative = values[Header.RELATIVE_REQUESTED_PRESSURE_HEADER].orEmpty()
        val tans = values[Header.INTAKE_TEMPERATURE_HEADER].orEmpty()
        val times = values[Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
        val gears = values[Header.SELECTED_GEAR_HEADER].orEmpty()
        val rows = listOf(rpm, throttle, actual, requested, ambient, duty).minOf { it.size }
        var missingWarmCoolant = 0
        var missingBatteryVoltage = 0
        var lifted = false
        val entries = (0 until rows).mapNotNull { row ->
            if (throttle[row] < minThrottleAngle) lifted = true
            val inUse = listOf(rpm[row], actual[row], requested[row], ambient[row], duty[row]).all { it.isFinite() }
            if (!inUse || !(throttle[row] >= minThrottleAngle) || requested[row] <= 0.0) return@mapNotNull null
            val terms = computeRowTerms(
                values = values,
                row = row,
                pressureUnit = pressureUnit,
                ilimitMaps = ilimitMaps,
                ilimitChannels = ilimitChannels,
                runFileKfldimx = runFileKfldimxByRow.getOrNull(row),
                use20CForLdiata = false,
            )
            if (terms.missingWarmCoolant) missingWarmCoolant++
            if (terms.missingBatteryVoltage) missingBatteryVoltage++
            val rowTans = tans.getOrNull(row)?.takeIf { it.isFinite() }
            val loggedRel = relative.getOrNull(row)?.takeIf { it.isFinite() }
                ?: if (ilimitMaps.cwldimxAboveZero) {
                    ilimitChannels.baseBoostPressure.getOrNull(row)?.takeIf { it.isFinite() }?.let { requested[row] - it }
                } else null
            OptimizerCalculator.WotLogEntry(
                rpm = rpm[row],
                requestedLoad = 0.0,
                actualLoad = 0.0,
                requestedMap = requested[row],
                actualMap = actual[row],
                barometricPressure = ambient[row],
                wgdc = duty[row],
                throttleAngle = throttle[row],
                intakeAirTemp = rowTans ?: 20.0,
                loggedRelativeRequest = loggedRel,
                loggedIntakeTemp = rowTans,
                ilimitOffsetPct = terms.total,
                gear = gears.getOrNull(row)?.takeIf { it.isFinite() && it > 0 }?.toInt(),
                timestampSec = times.getOrNull(row)?.takeIf { it.isFinite() },
                startsNewPull = lifted,
            ).also { lifted = false }
        }
        return WotExtraction(entries, missingWarmCoolant, missingBatteryVoltage)
    }

    /**
     * Subtract controller-domain additive I-limit [terms] (%) from actuator-domain [measuredActuatorDuty] (%)
     * by inverting through [kfldrl], subtracting in controller domain, and mapping forward again.
     *
     * Outside [kfldrl]'s outer breakpoints the curve extends piecewise-linearly with slope 1 so an identity
     * [kfldrl] matches direct subtraction at every duty and sign. Falls back to direct subtraction when
     * [kfldrl] has fewer than 2 duty points.
     */
    private fun subtractControllerTermsThroughKfldrl(
        kfldrl: Map3d,
        rpm: Double,
        measuredActuatorDuty: Double,
        terms: Double,
    ): Double {
        if (terms == 0.0) return measuredActuatorDuty
        if (kfldrl.xAxis.size < 2 || kfldrl.yAxis.isEmpty() || kfldrl.zAxis.isEmpty()) {
            return (measuredActuatorDuty - terms).coerceIn(0.0, 100.0)
        }
        val rpmIdx = Index.getInsertIndex(kfldrl.yAxis.toList(), rpm).coerceIn(0, kfldrl.zAxis.lastIndex)
        val outRow = kfldrl.zAxis[rpmIdx]
        val inAxis = kfldrl.xAxis
        if (outRow.size != inAxis.size || outRow.size < 2) {
            return (measuredActuatorDuty - terms).coerceIn(0.0, 100.0)
        }
        val controllerDuty = invertDutyWithUnitEnds(inAxis, outRow, measuredActuatorDuty)
        val shiftedController = controllerDuty - terms
        return forwardDutyWithUnitEnds(inAxis, outRow, shiftedController).coerceIn(0.0, 100.0)
    }

    private fun invertDutyWithUnitEnds(inAxis: Array<Double>, outRow: Array<Double>, y: Double): Double {
        if (y < outRow.first()) return inAxis.first() + (y - outRow.first())
        if (y > outRow.last()) return inAxis.last() + (y - outRow.last())
        for (i in 0 until outRow.size - 1) {
            val y0 = outRow[i]
            val y1 = outRow[i + 1]
            if (y1 > y0 && y in y0..y1) {
                val t = (y - y0) / (y1 - y0)
                return inAxis[i] + t * (inAxis[i + 1] - inAxis[i])
            }
        }
        val flatIdx = outRow.indexOfFirst { it == y }
        return if (flatIdx >= 0) inAxis[flatIdx] else y
    }

    private fun forwardDutyWithUnitEnds(inAxis: Array<Double>, outRow: Array<Double>, x: Double): Double {
        if (x < inAxis.first()) return outRow.first() + (x - inAxis.first())
        if (x > inAxis.last()) return outRow.last() + (x - inAxis.last())
        for (i in 0 until inAxis.size - 1) {
            val x0 = inAxis[i]
            val x1 = inAxis[i + 1]
            if (x1 > x0 && x in x0..x1) {
                val t = (x - x0) / (x1 - x0)
                return outRow[i] + t * (outRow[i + 1] - outRow[i])
            }
        }
        val flatIdx = inAxis.indexOfFirst { it == x }
        return if (flatIdx >= 0) outRow[flatIdx] else x
    }
}
